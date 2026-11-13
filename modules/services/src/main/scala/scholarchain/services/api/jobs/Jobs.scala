package scholarchain.services.api.jobs

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

import scala.jdk.CollectionConverters.*

import scholarchain.services.api.{ErrorCode, QueryMode}
import scholarchain.services.api.query.WorkflowOutcome

/** The lifecycle of a query job. SUCCEEDED and FAILED are terminal and never change. */
sealed abstract class JobState(val wire: String, val terminal: Boolean)

object JobState {
  case object Queued extends JobState("QUEUED", false)
  case object Running extends JobState("RUNNING", false)
  case object Succeeded extends JobState("SUCCEEDED", true)
  case object Failed extends JobState("FAILED", true)

  val values: Vector[JobState] = Vector(Queued, Running, Succeeded, Failed)
}

/** Where a job is. */
object JobStage {
  val Queued = "queued"
  val Workflow = "graph-rag-workflow"
  val Completed = "completed"
}

/**
 * Why a job failed: one of the typed error codes, a fixed, caller-safe sentence, and the retry hint
 * of a failure that has one (CIRCUIT_OPEN), so every response about the job can send Retry-After.
 */
final case class JobError(code: ErrorCode, message: String, retryAfterSeconds: Option[Long] = None)

/**
 * One query job. Every query (synchronous or not) is a job, so a synchronous query that times out
 * can still be inspected. The job ID is the query ID.
 */
final case class JobRecord(
    jobId: String,
    queryId: String,
    sessionId: String,
    mode: QueryMode,
    state: JobState,
    stage: String,
    submittedAt: Instant,
    startedAt: Option[Instant],
    finishedAt: Option[Instant],
    deadlineAt: Instant,
    error: Option[JobError],
    outcome: Option[WorkflowOutcome]
) {
  def stagesCompleted: Vector[String] = outcome.map(_.stagesExecuted).getOrElse(Vector.empty)
}

/**
 * The job registry port. `update` applies `f` atomically to the current record and stores its
 * result (None leaves the record as it is), so state transitions are compare-and-set.
 */
trait JobStore {

  /** Adds a new job; false when the registry is full (after evicting what retention allows). */
  def add(job: JobRecord, now: Instant): Boolean
  def get(jobId: String): Option[JobRecord]
  def update(jobId: String)(f: JobRecord => Option[JobRecord]): Option[JobRecord]
  def remove(jobId: String): Unit
}

/**
 * The bounded in-process job registry: at most `maxRetained` records. A finished job is kept for
 * `retentionSeconds` after it finished; when the registry is full, expired finished jobs are
 * dropped first, then the oldest finished ones. Active jobs are never dropped (the executor bounds
 * them below `maxRetained`).
 *
 * Durable query state is not here: the workflow's audit stage writes the QuerySession,
 * EvidenceBundle, and QueryAudit items, and finished results are read back from EvidenceBundle.
 * This registry holds only the transient lifecycle (queued, running, timestamps, errors) of the
 * jobs of this service task.
 */
final class InMemoryJobStore(maxRetained: Int, retentionSeconds: Long) extends JobStore {
  private val jobs = new ConcurrentHashMap[String, JobRecord]()

  def add(job: JobRecord, now: Instant): Boolean = synchronized {
    if (jobs.size >= maxRetained) evict(now)
    if (jobs.size >= maxRetained || jobs.containsKey(job.jobId)) false
    else { jobs.put(job.jobId, job); true }
  }

  def get(jobId: String): Option[JobRecord] = Option(jobs.get(jobId))

  def update(jobId: String)(f: JobRecord => Option[JobRecord]): Option[JobRecord] =
    Option(jobs.computeIfPresent(jobId, (_, j) => f(j).getOrElse(j)))

  def remove(jobId: String): Unit = { jobs.remove(jobId); () }

  def size: Int = jobs.size

  private def evict(now: Instant): Unit = {
    val finished = jobs.values.asScala.toVector.filter(_.state.terminal)
    val expired =
      finished.filter(_.finishedAt.exists(_.plusSeconds(retentionSeconds).isBefore(now)))
    expired.foreach(j => jobs.remove(j.jobId))
    if (jobs.size >= maxRetained)
      finished
        .filterNot(expired.contains)
        .sortBy(_.finishedAt.getOrElse(Instant.MIN))
        .take(jobs.size - maxRetained + 1)
        .foreach(j => jobs.remove(j.jobId))
  }
}

/**
 * One Idempotency-Key record: the fingerprint of the normalized request it was first used with and
 * the job that request created.
 */
final case class IdempotencyRecord(
    key: String,
    fingerprint: String,
    jobId: String,
    createdAt: Instant
)

/** The Idempotency-Key registry port. */
trait IdempotencyStore {

  /**
   * Stores `record` unless its key is already recorded; returns the existing record if it is
   * (Right(None) when stored, Left(()) when the registry is full).
   */
  def putIfAbsent(record: IdempotencyRecord, now: Instant): Either[Unit, Option[IdempotencyRecord]]

  /** Removes the record only if it is still the given one (a refused submission is not kept). */
  def remove(record: IdempotencyRecord): Unit
}

/**
 * The bounded in-process Idempotency-Key registry: at most `maxRecords`, each kept for
 * `retentionSeconds` (at most the job retention, so a replay finds its job). Like the job registry,
 * it covers the requests of this service task.
 */
final class InMemoryIdempotencyStore(maxRecords: Int, retentionSeconds: Long)
    extends IdempotencyStore {
  private val records = new ConcurrentHashMap[String, IdempotencyRecord]()

  private def live(r: IdempotencyRecord, now: Instant): Boolean =
    !r.createdAt.plusSeconds(retentionSeconds).isBefore(now)

  def putIfAbsent(
      record: IdempotencyRecord,
      now: Instant
  ): Either[Unit, Option[IdempotencyRecord]] = synchronized {
    Option(records.get(record.key)) match {
      case Some(existing) if live(existing, now) => Right(Some(existing))
      case _ =>
        if (records.size >= maxRecords)
          records.values.asScala.toVector
            .filterNot(live(_, now))
            .foreach(r => records.remove(r.key))
        if (records.size >= maxRecords && !records.containsKey(record.key)) Left(())
        else { records.put(record.key, record); Right(None) }
    }
  }

  def remove(record: IdempotencyRecord): Unit = { records.remove(record.key, record); () }

  def size: Int = records.size
}
