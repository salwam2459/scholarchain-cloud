package scholarchain.services.api.jobs

import java.time.Clock
import java.util.concurrent.{
  CompletableFuture,
  ConcurrentHashMap,
  Executors,
  Future,
  LinkedBlockingQueue,
  RejectedExecutionException,
  ScheduledExecutorService,
  ScheduledFuture,
  Semaphore,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeoutException,
  TimeUnit
}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import scholarchain.services.api.{
  ApiError,
  DownstreamFailure,
  DownstreamGuard,
  ErrorCode,
  JobSettings
}
import scholarchain.services.api.query.QueryWorkflow

/**
 * The bounded executor of Graph-RAG workflow runs of this service task.
 *
 *   - Admission is a slot: at most `jobs.worker-threads + jobs.queue-capacity` runs are held at
 *     once (running or waiting for a worker). [[reserve]] takes a slot before any registry write,
 *     so a full executor refuses a query (the caller answers 429) without leaving a job or a key
 *     behind. A slot is given back when its run ends, when its queued run is cancelled, or when the
 *     caller does not start a run after all.
 *   - Every job has a deadline (its mode's configured timeout, or the request's lower
 *     `timeoutMillis`). At the deadline an unfinished job becomes FAILED with TIMEOUT. A queued job
 *     is then never started; a running workflow is not interrupted (it may be inside a conditional
 *     store write), and its late outcome is discarded, because terminal states never change.
 *   - The workflow call goes through the [[DownstreamGuard]] (dependency `graph-rag-workflow`).
 *
 * Job state lives in the shared job registry ([[RegistryJobs]]), not here: state transitions are
 * compare-and-set registry writes (QUEUED to RUNNING at worker start, RUNNING to SUCCEEDED or
 * FAILED at worker end, QUEUED or RUNNING to FAILED at the deadline). This class holds only the
 * waiters of the runs it executes, so a synchronous caller on this task is woken when its run ends;
 * a caller on another task polls the registry every `jobs.poll-interval-millis` until the job is
 * terminal or its deadline passes.
 */
final class JobRunner(
    settings: JobSettings,
    jobs: RegistryJobs,
    workflow: QueryWorkflow,
    guard: DownstreamGuard,
    clock: Clock,
    sleep: Long => Unit = ms => Thread.sleep(ms)
) extends AutoCloseable {
  import JobRunner.*

  private val log = LoggerFactory.getLogger(classOf[JobRunner])

  private def factory(prefix: String): ThreadFactory = {
    val n = new AtomicInteger()
    (r: Runnable) => {
      val t = new Thread(r, s"$prefix-${n.incrementAndGet()}")
      t.setDaemon(true)
      t
    }
  }

  private val capacity = settings.workerThreads + settings.queueCapacity
  private val slots = new Semaphore(capacity)

  // The queue is bounded by the slots: at most `capacity` runs are ever submitted at once.
  private val pool = new ThreadPoolExecutor(
    settings.workerThreads,
    settings.workerThreads,
    0L,
    TimeUnit.MILLISECONDS,
    new LinkedBlockingQueue[Runnable](),
    factory("query-worker"),
    new ThreadPoolExecutor.AbortPolicy()
  )
  private val timer: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor(factory("query-deadline"))

  /**
   * One admission slot; [[release]] gives it back once (later calls do nothing). The slot of a run
   * is given back by the run itself when it ends, or by `abandon` when its queued task was
   * cancelled before it started: whichever of `start` and `abandon` comes first decides.
   */
  final class Slot private[JobRunner] () {
    private val held = new AtomicBoolean(true)
    private val decided = new AtomicBoolean(false)
    def release(): Unit = if (held.compareAndSet(true, false)) slots.release()
    private[JobRunner] def start(): Boolean = decided.compareAndSet(false, true)
    private[JobRunner] def abandon(): Unit = if (decided.compareAndSet(false, true)) release()
  }

  /** A free admission slot, or None when the executor is full. */
  def reserve(): Option[Slot] = if (slots.tryAcquire()) Some(new Slot) else None

  /** The waiters of an unfinished job, its queued or running task, and its deadline timer. */
  final private class Active {
    val completion = new CompletableFuture[Either[ApiError, JobRecord]]()
    @volatile var task: Option[Future[?]] = None
    @volatile var deadline: Option[ScheduledFuture[?]] = None
    @volatile var slot: Option[Slot] = None
    def release(): Unit = {
      deadline.foreach(_.cancel(false))
      task.foreach(_.cancel(false)) // a queued run never starts; a running one is not interrupted
      slot.foreach(_.abandon()) // a run that never started gives its slot back here
    }
  }
  private val active = new ConcurrentHashMap[String, Active]()

  /**
   * Registers the waiters of a job before its record is published (created in the registry), so
   * [[await]] on this task always has a completion to wait on.
   */
  def register(jobId: String): Unit = { active.computeIfAbsent(jobId, _ => new Active); () }

  /** Drops a registered job that will not run; its waiters return at once. */
  def discard(jobId: String): Unit =
    Option(active.remove(jobId)).foreach { a =>
      a.release()
      a.completion.complete(Left(ApiError(ErrorCode.JobNotFound, "the job was not started")))
      ()
    }

  /**
   * Starts the job (already created in the registry as QUEUED and registered) on `slot`. Left when
   * the executor refuses the task (it is shutting down); the job is then discarded and the slot
   * given back.
   */
  def submit(
      job: JobRecord,
      question: String,
      timeoutMillis: Long,
      slot: Slot
  ): Either[Unit, Unit] = {
    val a = active.computeIfAbsent(job.jobId, _ => new Active)
    a.slot = Some(slot)
    val task =
      try Some(pool.submit((() => work(job, question, slot)): Runnable))
      catch { case _: RejectedExecutionException => None }
    task match {
      case None =>
        discard(job.jobId)
        slot.release()
        Left(())
      case Some(t) =>
        a.task = Some(t)
        a.deadline = Some(
          timer.schedule((() => expire(job.jobId)): Runnable, timeoutMillis, TimeUnit.MILLISECONDS)
        )
        // the job may have finished before its task and timer were recorded
        if (!active.containsKey(job.jobId)) a.release()
        Right(())
    }
  }

  /**
   * The job once it is terminal, or as it is when its deadline (`deadlineAt`) passed, whichever is
   * first. A wait that reaches the deadline expires the job (on any task), so a synchronous caller
   * never waits past its deadline and its 504 agrees with the job's FAILED/TIMEOUT state. A job run
   * by this task is awaited on its completion; any other job is polled in the registry. Right(None)
   * when no job has this ID.
   */
  def await(jobId: String, deadlineAt: java.time.Instant): Either[ApiError, Option[JobRecord]] = {
    def remaining = java.time.Duration.between(clock.instant(), deadlineAt).toMillis
    def read(f: => Either[DownstreamFailure, Option[JobRecord]]) =
      f.left.map(jobs.apiError(_, Some(jobId)))
    def atDeadline: Either[ApiError, Option[JobRecord]] = read(jobs.expire(jobId)).map { r =>
      r.filter(_.state.terminal).foreach(finish)
      r
    }
    Option(active.get(jobId)) match {
      case Some(a) =>
        try
          a.completion.get(math.max(0L, remaining), TimeUnit.MILLISECONDS) match {
            case Right(j) => Right(Some(j))
            case Left(e)  =>
              // the run's state could not be recorded: the registry may still know better
              read(jobs.get(jobId)) match {
                case Right(Some(j)) if j.state.terminal => Right(Some(j))
                case _                                  => Left(e)
              }
          }
        catch {
          case _: TimeoutException => atDeadline
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            read(jobs.get(jobId))
          case _: java.util.concurrent.ExecutionException => read(jobs.get(jobId))
        }
      case None =>
        def poll(): Either[ApiError, Option[JobRecord]] =
          read(jobs.get(jobId)) match {
            case Right(Some(j)) if !j.state.terminal =>
              val left = remaining
              if (left <= 0) atDeadline
              else {
                sleep(math.min(left, settings.pollIntervalMillis))
                if (Thread.currentThread().isInterrupted) read(jobs.get(jobId)) else poll()
              }
            case other => other
          }
        try poll()
        catch {
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            read(jobs.get(jobId))
        }
    }
  }

  private def work(job: JobRecord, question: String, slot: Slot): Unit =
    if (slot.start()) try {
      val started = jobs.update(job.jobId) { j =>
        if (j.state == JobState.Queued)
          Some(
            j.copy(
              state = JobState.Running,
              stage = JobStage.Workflow,
              startedAt = Some(clock.instant())
            )
          )
        else None
      }
      started match {
        case Right(Some(j)) if j.state == JobState.Running => run(j, question)
        case Right(Some(j)) if j.state.terminal            => finish(j) // expired while queued
        case Right(_) =>
          fail(job.jobId, ApiError(ErrorCode.JobNotFound, "the query's job is no longer retained"))
        case Left(f) =>
          log.warn(s"job registry failure at start job=${job.jobId} reason=${f.reason}")
          fail(job.jobId, jobs.apiError(f, Some(job.jobId)))
      }
    } finally slot.release()

  private def run(job: JobRecord, question: String): Unit = {
    val result =
      try
        guard.call(
          WorkflowDependency,
          Some(math.max(1L, java.time.Duration.between(clock.instant(), job.deadlineAt).toMillis))
        )(
          Right(workflow.run(job.sessionId, job.queryId, question))
        )
      catch {
        case NonFatal(e) => Left(DownstreamFailure.Failed(WorkflowDependency, e.getClass.getName))
      }
    val now = clock.instant()
    def ended(j: JobRecord): JobRecord = result match {
      case Right(outcome) =>
        j.copy(
          state = JobState.Succeeded,
          stage = JobStage.Completed,
          finishedAt = Some(now),
          outcome = Some(outcome)
        )
      case Left(f) =>
        val e = f.toApiError
        j.copy(
          state = JobState.Failed,
          finishedAt = Some(now),
          error = Some(JobError(e.code, e.message, e.retryAfterSeconds))
        )
    }
    result.left.foreach(f =>
      log.warn(s"workflow failure job=${job.jobId} dependency=${f.dependency} reason=${f.reason}")
    )
    jobs.update(job.jobId)(j => if (j.state != JobState.Running) None else Some(ended(j))) match {
      case Right(Some(j)) if j.state.terminal => finish(j)
      case Right(_) =>
        fail(job.jobId, ApiError(ErrorCode.JobNotFound, "the query's job is no longer retained"))
      case Left(f) if f.reason == "InvalidRequest" =>
        // the outcome cannot be stored (for example larger than the registry's payload bound): the
        // job ends FAILED with INTERNAL instead of staying RUNNING
        log.warn(s"job registry refused the outcome job=${job.jobId}")
        jobs.update(job.jobId)(j =>
          if (j.state != JobState.Running) None
          else
            Some(
              j.copy(
                state = JobState.Failed,
                finishedAt = Some(now),
                error = Some(JobError(ErrorCode.Internal, OutcomeNotRecorded))
              )
            )
        ) match {
          case Right(Some(j)) if j.state.terminal => finish(j)
          case _ => fail(job.jobId, ApiError(ErrorCode.Internal, OutcomeNotRecorded))
        }
      case Left(f) =>
        log.warn(s"job registry failure at finish job=${job.jobId} reason=${f.reason}")
        fail(job.jobId, jobs.apiError(f, Some(job.jobId)))
    }
  }

  /** Marks an unfinished job FAILED with TIMEOUT (no effect on a terminal job). */
  def expire(jobId: String): Unit =
    jobs.expire(jobId) match {
      case Right(Some(j)) if j.state.terminal => finish(j)
      case Right(_)                           => ()
      case Left(f) => log.warn(s"job registry failure at deadline job=$jobId reason=${f.reason}")
    }

  /** Completes the waiters of a terminal job and releases its executor entries. */
  private def finish(j: JobRecord): Unit =
    Option(active.remove(j.jobId)).foreach { a =>
      a.release()
      a.completion.complete(Right(j))
      ()
    }

  /** Completes the waiters of a job whose state could not be recorded. */
  private def fail(jobId: String, e: ApiError): Unit =
    Option(active.remove(jobId)).foreach { a =>
      a.release()
      a.completion.complete(Left(e))
      ()
    }

  /** Runs executing now. */
  def activeRuns: Int = pool.getActiveCount

  /** Runs waiting for a worker. */
  def queuedRuns: Int = pool.getQueue.size

  /** True when every admission slot is held: a new query would be refused. */
  def saturated: Boolean = slots.availablePermits() == 0

  def close(): Unit = {
    pool.shutdownNow()
    timer.shutdownNow()
    ()
  }
}

object JobRunner {
  val WorkflowDependency = "graph-rag-workflow"
  val TimeoutMessage: String = JobRecord.TimeoutMessage
  val OutcomeNotRecorded = "the query's outcome could not be recorded"
}
