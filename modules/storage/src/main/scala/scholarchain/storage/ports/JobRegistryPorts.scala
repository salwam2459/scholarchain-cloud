package scholarchain.storage.ports

import java.time.Instant

/**
 * A typed failure of one job-registry call (idempotency records and job records).
 *
 *   - [[RegistryError.Conflict]]: the stored record contradicts the call (an Idempotency-Key reused
 *     with another request fingerprint, a job ID already used for another job, a stale version, or
 *     a transition from a terminal state or backwards). The stored record is unchanged. Final.
 *   - [[RegistryError.Timeout]]: the call did not finish within the configured `timeout-ms`. The
 *     outcome is unknown (a conditional write may still land); repeating the same call is safe,
 *     because every write is conditional and a repeated identical write resolves to its stored
 *     result.
 *   - [[RegistryError.Throttled]]: the store throttled the call for the whole bounded retry budget,
 *     or this registry's own call capacity (`max-queued-calls`) is exhausted. Retry later.
 *   - [[RegistryError.StoreFailure]]: any other store failure (access denied, missing table, an
 *     unreadable stored record, a transient failure that persisted for the whole retry budget).
 *   - [[RegistryError.InvalidRequest]]: the arguments were refused before any store call.
 *   - [[RegistryError.NotFound]]: a transition or release named a record that does not exist (or
 *     has expired).
 */
sealed trait RegistryError {
  def operation: String
  def message: String
  def describe: String = s"${getClass.getSimpleName}($operation): $message"
}

object RegistryError {
  final case class Conflict(operation: String, message: String) extends RegistryError
  final case class Timeout(operation: String, millis: Long) extends RegistryError {
    def message: String = s"no result within $millis ms (outcome unknown; the call may be repeated)"
  }
  final case class Throttled(operation: String, message: String) extends RegistryError
  final case class StoreFailure(operation: String, message: String) extends RegistryError
  final case class InvalidRequest(operation: String, message: String) extends RegistryError
  final case class NotFound(operation: String, message: String) extends RegistryError
}

/**
 * One Idempotency-Key binding: the key, the fingerprint of the request first sent with it, and the
 * job that request created. `expiresAt` is `createdAt` plus the configured
 * `idempotency-retention-seconds`; an expired or released binding no longer binds the key.
 */
final case class IdempotencyEntry(
    key: String,
    fingerprint: String,
    jobId: String,
    createdAt: Instant,
    expiresAt: Instant
)

/** The result of claiming an Idempotency-Key. */
sealed trait IdempotencyClaim {
  def entry: IdempotencyEntry
}

object IdempotencyClaim {

  /** This call bound the key to its fingerprint and job: the caller runs the workflow. */
  final case class Created(entry: IdempotencyEntry) extends IdempotencyClaim

  /**
   * The key was already bound to the same fingerprint (a retried request, possibly served by
   * another task): the caller must not run the workflow again and replays `entry.jobId`.
   */
  final case class Replayed(entry: IdempotencyEntry) extends IdempotencyClaim
}

/**
 * The durable Idempotency-Key registry. Keys are shared by every service task, so a retried request
 * replays its job on any task.
 */
trait IdempotencyRegistry {

  /**
   * Binds `key` to (`fingerprint`, `jobId`) unless a live binding exists. A live binding with the
   * same fingerprint is [[IdempotencyClaim.Replayed]] (whatever `jobId` this call proposed); one
   * with another fingerprint is [[RegistryError.Conflict]]. Concurrent claims of one key resolve to
   * exactly one Created; every other claim sees that binding. An expired or released binding is
   * taken over, conditioned on the exact binding observed.
   */
  def claim(
      key: String,
      fingerprint: String,
      jobId: String,
      now: Instant
  ): Either[RegistryError, IdempotencyClaim]

  /** The live binding of `key`, or None (never bound, expired, or released). */
  def lookup(key: String, now: Instant): Either[RegistryError, Option[IdempotencyEntry]]

  /**
   * Releases `entry` so the key can be claimed again (a submission that was refused before its
   * workflow ran). It applies only while the key is still bound to `entry.jobId` and
   * `entry.fingerprint`: Right(true) when released (or already released by this entry),
   * Right(false) when the key is now bound to something else (left as it is). No item is deleted.
   */
  def release(entry: IdempotencyEntry, now: Instant): Either[RegistryError, Boolean]
}

/** The lifecycle state of a stored job. SUCCEEDED and FAILED are terminal and never change. */
sealed abstract class JobStatus(val wire: String, val rank: Int) {
  def terminal: Boolean = rank == 2
}

object JobStatus {
  case object Queued extends JobStatus("QUEUED", 0)
  case object Running extends JobStatus("RUNNING", 1)
  case object Succeeded extends JobStatus("SUCCEEDED", 2)
  case object Failed extends JobStatus("FAILED", 2)

  val values: Vector[JobStatus] = Vector(Queued, Running, Succeeded, Failed)

  def fromWire(s: String): Option[JobStatus] = values.find(_.wire == s)

  /**
   * True when a job may move from `from` to `to`: never from a terminal state, never backwards
   * (RUNNING to QUEUED), and a non-terminal state may be rewritten with a new payload (for example
   * a new stage while RUNNING).
   */
  def allowed(from: JobStatus, to: JobStatus): Boolean = !from.terminal && to.rank >= from.rank
}

/**
 * One stored job record. `payload` is the caller's own serialized job view (opaque to storage,
 * bounded by `max-payload-bytes`); `version` starts at 1 and grows by one with every applied
 * transition, so transitions are compare-and-set. `expiresAt` is the last write time plus the
 * configured `job-retention-seconds`.
 */
final case class StoredJob(
    jobId: String,
    status: JobStatus,
    version: Long,
    payload: String,
    payloadSha256: String,
    createdAt: Instant,
    updatedAt: Instant,
    expiresAt: Instant
)

/** The result of creating a job record. */
sealed trait JobCreate {
  def job: StoredJob
}

object JobCreate {

  /** This call created the record. */
  final case class Created(job: StoredJob) extends JobCreate

  /**
   * A record with this ID, at version 1, with the same status and payload already exists (a
   * repeated create, for example after a lost response): nothing was written.
   */
  final case class AlreadyExists(job: StoredJob) extends JobCreate
}

/** The durable job-record registry, shared by every service task. */
trait JobRecordRegistry {

  /** Creates job `jobId` at version 1 with `status` (normally QUEUED) and `payload`. */
  def createJob(
      jobId: String,
      status: JobStatus,
      payload: String,
      now: Instant
  ): Either[RegistryError, JobCreate]

  /** The live record of `jobId`, or None (never created or expired). */
  def getJob(jobId: String, now: Instant): Either[RegistryError, Option[StoredJob]]

  /**
   * Moves job `jobId` from version `expectedVersion` to `to` with `payload` (see
   * [[JobStatus.allowed]]). Applied only while the stored version is still `expectedVersion`, so of
   * two concurrent transitions from one version exactly one applies; the other is Conflict. A
   * repeat of a transition that was already applied (same target status and payload at
   * `expectedVersion + 1`) returns the stored record.
   */
  def transition(
      jobId: String,
      expectedVersion: Long,
      to: JobStatus,
      payload: String,
      now: Instant
  ): Either[RegistryError, StoredJob]
}

/** Both registries, as one DynamoDB table serves them. */
trait JobRegistry extends IdempotencyRegistry with JobRecordRegistry
