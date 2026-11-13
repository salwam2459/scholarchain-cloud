package scholarchain.services.api.jobs

import java.time.Clock
import java.util.concurrent.{
  ArrayBlockingQueue,
  CompletableFuture,
  ConcurrentHashMap,
  Executors,
  Future,
  RejectedExecutionException,
  ScheduledExecutorService,
  ScheduledFuture,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeoutException,
  TimeUnit
}
import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import scholarchain.services.api.{DownstreamFailure, DownstreamGuard, ErrorCode, JobSettings}
import scholarchain.services.api.query.QueryWorkflow

/**
 * The bounded executor of Graph-RAG workflow runs.
 *
 *   - At most `jobs.worker-threads` runs execute at once and at most `jobs.queue-capacity` wait; a
 *     submission beyond that is refused (the caller answers 429), never queued without bound.
 *   - Every job has a deadline (its mode's configured timeout, or the request's lower
 *     `timeoutMillis`). At the deadline an unfinished job becomes FAILED with TIMEOUT. A queued job
 *     is then never started; a running workflow is not interrupted (it may be inside a conditional
 *     store write), and its late outcome is discarded, because terminal states never change.
 *   - The workflow call goes through the [[DownstreamGuard]] (dependency `graph-rag-workflow`), so
 *     retries and circuit breaking apply to it once configured.
 *
 * State transitions are compare-and-set on the [[JobStore]]: QUEUED to RUNNING (worker start),
 * RUNNING to SUCCEEDED or FAILED (worker end), QUEUED or RUNNING to FAILED (deadline).
 */
final class JobRunner(
    settings: JobSettings,
    store: JobStore,
    workflow: QueryWorkflow,
    guard: DownstreamGuard,
    clock: Clock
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

  private val pool = new ThreadPoolExecutor(
    settings.workerThreads,
    settings.workerThreads,
    0L,
    TimeUnit.MILLISECONDS,
    new ArrayBlockingQueue[Runnable](settings.queueCapacity),
    factory("query-worker"),
    new ThreadPoolExecutor.AbortPolicy()
  )
  private val timer: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor(factory("query-deadline"))

  /** The waiters of an unfinished job, its queued or running task, and its deadline timer. */
  final private class Active {
    val completion = new CompletableFuture[JobRecord]()
    @volatile var task: Option[Future[?]] = None
    @volatile var deadline: Option[ScheduledFuture[?]] = None
    def release(): Unit = {
      deadline.foreach(_.cancel(false))
      task.foreach(_.cancel(false)) // a queued run never starts; a running one is not interrupted
    }
  }
  private val active = new ConcurrentHashMap[String, Active]()

  /**
   * Registers the waiters of a job that was just added to the store, before it is published to
   * anyone else (for example through an Idempotency-Key record), so [[await]] on an unfinished job
   * always has a completion to wait on.
   */
  def register(jobId: String): Unit = { active.computeIfAbsent(jobId, _ => new Active); () }

  /** Drops a registered job that will not run; its waiters return at once. */
  def discard(jobId: String): Unit =
    Option(active.remove(jobId)).foreach { a =>
      a.release()
      a.completion.completeExceptionally(new IllegalStateException("not submitted"))
      ()
    }

  /**
   * Starts the job (already added to the store as QUEUED and registered) with its question. Left
   * when the executor is full; the job is then discarded and the caller removes it from the store.
   */
  def submit(job: JobRecord, question: String, timeoutMillis: Long): Either[Unit, Unit] = {
    val a = active.computeIfAbsent(job.jobId, _ => new Active)
    val task =
      try Some(pool.submit((() => work(job, question)): Runnable))
      catch { case _: RejectedExecutionException => None }
    task match {
      case None =>
        discard(job.jobId)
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
   * Waits until the job is terminal or `waitMillis` passed, whichever is first. A wait that reaches
   * the job's deadline expires the job, so a synchronous caller never waits past its deadline.
   */
  def await(jobId: String, waitMillis: Long): Option[JobRecord] =
    Option(active.get(jobId)) match {
      case None => store.get(jobId)
      case Some(a) =>
        try Some(a.completion.get(math.max(0L, waitMillis), TimeUnit.MILLISECONDS))
        catch {
          case _: TimeoutException =>
            val now = clock.instant()
            store.get(jobId) match {
              case Some(j) if !j.state.terminal && !now.isBefore(j.deadlineAt) =>
                expire(jobId)
                store.get(jobId)
              case other => other
            }
          case _: InterruptedException =>
            Thread.currentThread().interrupt()
            store.get(jobId)
          case _: java.util.concurrent.ExecutionException => store.get(jobId)
        }
    }

  private def work(job: JobRecord, question: String): Unit = {
    val started = store.update(job.jobId) { j =>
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
    if (started.exists(_.state == JobState.Running)) {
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
      val ended = store.update(job.jobId) { j =>
        if (j.state != JobState.Running) None
        else
          result match {
            case Right(outcome) =>
              Some(
                j.copy(
                  state = JobState.Succeeded,
                  stage = JobStage.Completed,
                  finishedAt = Some(now),
                  outcome = Some(outcome)
                )
              )
            case Left(f) =>
              log.warn(
                s"workflow failure job=${j.jobId} dependency=${f.dependency} reason=${f.reason}"
              )
              val e = f.toApiError
              Some(
                j.copy(
                  state = JobState.Failed,
                  finishedAt = Some(now),
                  error = Some(JobError(e.code, e.message, e.retryAfterSeconds))
                )
              )
          }
      }
      ended.filter(_.state.terminal).foreach(finish)
    }
  }

  /** Marks an unfinished job FAILED with TIMEOUT (no effect on a terminal job). */
  def expire(jobId: String): Unit = {
    val now = clock.instant()
    val ended = store.update(jobId) { j =>
      if (j.state.terminal) None
      else
        Some(
          j.copy(
            state = JobState.Failed,
            finishedAt = Some(now),
            error = Some(JobError(ErrorCode.Timeout, TimeoutMessage))
          )
        )
    }
    ended.filter(_.state.terminal).foreach(finish)
  }

  /** Completes the waiters of a terminal job and releases its executor entries. */
  private def finish(j: JobRecord): Unit =
    Option(active.remove(j.jobId)).foreach { a =>
      a.release()
      a.completion.complete(j)
      ()
    }

  /** Runs executing now. */
  def activeRuns: Int = pool.getActiveCount

  /** Runs waiting for a worker. */
  def queuedRuns: Int = pool.getQueue.size

  /** True when every worker is busy and the queue is full: a new query would be refused. */
  def saturated: Boolean =
    pool.getQueue.remainingCapacity == 0 && pool.getActiveCount >= settings.workerThreads

  def close(): Unit = {
    pool.shutdownNow()
    timer.shutdownNow()
    ()
  }
}

object JobRunner {
  val WorkflowDependency = "graph-rag-workflow"
  val TimeoutMessage = "the query did not finish within its deadline"
}
