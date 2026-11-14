package scholarchain.services.api.jobs

import java.time.{Clock, Instant}
import java.util.concurrent.atomic.AtomicInteger

import scala.util.Try

import upickle.default.{read, write}

import scholarchain.core.AnswerResponse
import scholarchain.services.api.{
  ApiError,
  DownstreamFailure,
  DownstreamGuard,
  ErrorCode,
  QueryMode
}
import scholarchain.services.api.query.WorkflowOutcome
import scholarchain.storage.ports.{
  IdempotencyClaim,
  IdempotencyEntry,
  JobCreate,
  JobRegistry,
  JobStatus,
  RegistryError,
  StoredJob
}

/** The lifecycle of a query job. SUCCEEDED and FAILED are terminal and never change. */
sealed abstract class JobState(val wire: String, val terminal: Boolean, val status: JobStatus)

object JobState {
  case object Queued extends JobState("QUEUED", false, JobStatus.Queued)
  case object Running extends JobState("RUNNING", false, JobStatus.Running)
  case object Succeeded extends JobState("SUCCEEDED", true, JobStatus.Succeeded)
  case object Failed extends JobState("FAILED", true, JobStatus.Failed)

  val values: Vector[JobState] = Vector(Queued, Running, Succeeded, Failed)
  def fromWire(s: String): Option[JobState] = values.find(_.wire == s)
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
    outcome: Option[WorkflowOutcome],
    requestFingerprint: String
) {
  def stagesCompleted: Vector[String] = outcome.map(_.stagesExecuted).getOrElse(Vector.empty)

  /** The same job, FAILED with TIMEOUT at `now` (the deadline passed before it finished). */
  def timedOut(now: Instant): JobRecord =
    copy(
      state = JobState.Failed,
      finishedAt = Some(now),
      error = Some(JobError(ErrorCode.Timeout, JobRecord.TimeoutMessage))
    )
}

object JobRecord {
  val TimeoutMessage = "the query did not finish within its deadline"
}

/**
 * The job record as the job registry stores it: the registry's opaque `payload` is this JSON
 * (`api-job-record-v1`). It holds the job's lifecycle and the workflow's API-facing outcome (the
 * verified answer, abstention reasons, stage names, audit state): no prompt, no model output other
 * than the verified answer, no request headers, no Idempotency-Key, and no reasoning.
 */
object JobRecordCodec {
  val Schema = "api-job-record-v1"

  private def instant(i: Instant): ujson.Value = ujson.Str(i.toString)
  private def opt[A](a: Option[A])(f: A => ujson.Value): ujson.Value =
    a.fold[ujson.Value](ujson.Null)(f)

  def encode(j: JobRecord): String =
    ujson.write(
      ujson.Obj(
        "schemaVersion" -> Schema,
        "jobId" -> j.jobId,
        "queryId" -> j.queryId,
        "sessionId" -> j.sessionId,
        "mode" -> j.mode.wire,
        "state" -> j.state.wire,
        "requestFingerprint" -> j.requestFingerprint,
        "stage" -> j.stage,
        "submittedAt" -> instant(j.submittedAt),
        "startedAt" -> opt(j.startedAt)(instant),
        "finishedAt" -> opt(j.finishedAt)(instant),
        "deadlineAt" -> instant(j.deadlineAt),
        "error" -> opt(j.error)(e =>
          ujson.Obj(
            "code" -> e.code.wire,
            "message" -> e.message,
            "retryAfterSeconds" -> opt(e.retryAfterSeconds)(n => ujson.Num(n.toDouble))
          )
        ),
        "outcome" -> opt(j.outcome)(o =>
          ujson.Obj(
            "queryId" -> o.queryId,
            "summary" -> o.summary,
            "answer" -> opt(o.answer)(a => ujson.read(write(a))),
            "abstained" -> o.abstained,
            "abstentionReasons" -> ujson.Arr.from(o.abstentionReasons.map(ujson.Str(_))),
            "stagesExecuted" -> ujson.Arr.from(o.stagesExecuted.map(ujson.Str(_))),
            "auditStored" -> o.auditStored,
            "auditFailureCode" -> opt(o.auditFailureCode)(ujson.Str(_))
          )
        )
      )
    )

  /**
   * The record of a stored job, or why it cannot be read (a closed reason, never the payload). The
   * payload must name the stored job's ID and status, so a payload never describes another job.
   */
  def decode(s: StoredJob): Either[String, JobRecord] =
    Try {
      val v = ujson.read(s.payload)
      def str(o: ujson.Value, k: String) = o(k).str
      def optStr(o: ujson.Value, k: String) = o.obj.get(k).flatMap(_.strOpt)
      def inst(o: ujson.Value, k: String) = Instant.parse(str(o, k))
      def optInst(o: ujson.Value, k: String) = optStr(o, k).map(Instant.parse)
      def strings(o: ujson.Value, k: String) = o(k).arr.toVector.map(_.str)
      require(str(v, "schemaVersion") == Schema, "schema")
      val state = JobState.fromWire(str(v, "state")).getOrElse(sys.error("state"))
      val mode = QueryMode.fromWire(str(v, "mode")).getOrElse(sys.error("mode"))
      val error = v.obj.get("error").filterNot(_.isNull).map { e =>
        JobError(
          ErrorCode.fromWire(str(e, "code")).getOrElse(sys.error("code")),
          str(e, "message"),
          e.obj.get("retryAfterSeconds").flatMap(_.numOpt).map(_.toLong)
        )
      }
      val outcome = v.obj.get("outcome").filterNot(_.isNull).map { o =>
        WorkflowOutcome(
          str(o, "queryId"),
          str(o, "summary"),
          o.obj.get("answer").filterNot(_.isNull).map(a => read[AnswerResponse](a)),
          o("abstained").bool,
          strings(o, "abstentionReasons"),
          strings(o, "stagesExecuted"),
          o("auditStored").bool,
          optStr(o, "auditFailureCode")
        )
      }
      val j = JobRecord(
        str(v, "jobId"),
        str(v, "queryId"),
        str(v, "sessionId"),
        mode,
        state,
        str(v, "stage"),
        inst(v, "submittedAt"),
        optInst(v, "startedAt"),
        optInst(v, "finishedAt"),
        inst(v, "deadlineAt"),
        error,
        outcome,
        str(v, "requestFingerprint")
      )
      require(j.jobId == s.jobId && j.state.status == s.status, "identity")
      j
    }.toEither.left.map(_ => "MalformedJobRecord")
}

/** A job as read from the registry, with the registry version its next transition must name. */
final case class VersionedJob(job: JobRecord, version: Long)

/** How creating a job record ended. */
sealed trait JobCreated

object JobCreated {

  /** The record was written by this call (or by its own earlier attempt whose answer was lost). */
  case object Created extends JobCreated

  /** Another record already has this job ID: nothing was written. */
  case object Collision extends JobCreated
}

/**
 * The services' view of storage's durable [[JobRegistry]] (Idempotency-Key bindings and job
 * records, one DynamoDB table shared by every service task). It serializes [[JobRecord]]s into the
 * registry's payload, makes every registry call through the [[DownstreamGuard]] (dependency
 * `job-registry`: circuit breaker; the registry holds its own deadline, call pool, and bounded
 * retries), and turns registry errors into [[DownstreamFailure]]s and closed results:
 *
 *   - `Timeout` is `TimedOut` (504), `Throttled` is `Unavailable` (503 with Retry-After),
 *     `StoreFailure` and an unreadable record are `Failed` (502). These count against the circuit.
 *   - `Conflict`, `NotFound`, and `InvalidRequest` are answers about the request, not failures of
 *     the registry: they are returned as values and never count against the circuit.
 *
 * Every task reads and writes the same records, so a retried Idempotency-Key replays on any task
 * and `GET /v1/jobs/{id}` works on any task. Nothing here is held in process memory.
 */
final class RegistryJobs(
    registry: JobRegistry,
    guard: DownstreamGuard,
    clock: Clock,
    throttledRetryAfterSeconds: Long
) {
  import RegistryJobs.*

  private val created = new AtomicInteger()

  /** Job records created through this instance (a diagnostic for tests and metrics). */
  def size: Int = created.get

  private def guarded[A](
      r: => Either[RegistryError, A]
  ): Either[DownstreamFailure, Either[RegistryError, A]] =
    guard.call(Dependency)(r match {
      case Left(_: RegistryError.Timeout) => Left(DownstreamFailure.TimedOut(Dependency, "Timeout"))
      case Left(_: RegistryError.Throttled) =>
        Left(DownstreamFailure.Unavailable(Dependency, "Throttled", retryable = false))
      case Left(_: RegistryError.StoreFailure) =>
        Left(DownstreamFailure.Failed(Dependency, "StoreFailure"))
      case other => Right(other)
    })

  /** The typed API error of a registry failure (no registry message, no internals). */
  def apiError(f: DownstreamFailure, jobId: Option[String] = None): ApiError = {
    val e = f.toApiError.copy(jobId = jobId)
    f match {
      case u: DownstreamFailure.Unavailable if u.reason == "Throttled" =>
        e.copy(retryAfterSeconds = Some(throttledRetryAfterSeconds))
      case _ => e
    }
  }

  private def internal(op: String): ApiError =
    ApiError(ErrorCode.Internal, s"the job registry refused the $op request")

  private def malformed: DownstreamFailure = DownstreamFailure.Failed(Dependency, "Malformed")

  // ---- Idempotency-Key bindings

  /**
   * Claims `key` for (`fingerprint`, `jobId`): Right(Created) binds it to this request, which then
   * runs; Right(Replayed) names the job an earlier request with the same fingerprint created; a key
   * bound to another fingerprint is 409 IDEMPOTENCY_KEY_REUSED.
   */
  def claim(key: String, fingerprint: String, jobId: String): Either[ApiError, IdempotencyClaim] =
    guarded(registry.claim(key, fingerprint, jobId, clock.instant())) match {
      case Left(f)                                => Left(apiError(f))
      case Right(Right(c))                        => Right(c)
      case Right(Left(_: RegistryError.Conflict)) => Left(KeyReused)
      case Right(Left(_))                         => Left(internal("claim"))
    }

  /** The live binding of `key`, if any (a read; it never binds the key). */
  def lookup(key: String): Either[ApiError, Option[IdempotencyEntry]] =
    guarded(registry.lookup(key, clock.instant())) match {
      case Left(f)         => Left(apiError(f))
      case Right(Right(e)) => Right(e)
      case Right(Left(_))  => Left(internal("lookup"))
    }

  /**
   * Gives a binding back after its request was refused before any workflow ran, so a retry runs as
   * an original. Best effort: a binding that cannot be released stays, and a retry then finds no
   * job under it and starts that job itself (see QueryService).
   */
  def release(entry: IdempotencyEntry): Boolean =
    guarded(registry.release(entry, clock.instant())) match {
      case Right(Right(released)) => released
      case _                      => false
    }

  // ---- job records

  /** Creates the record of a new QUEUED job. */
  def create(job: JobRecord): Either[ApiError, JobCreated] =
    guarded(
      registry.createJob(job.jobId, job.state.status, JobRecordCodec.encode(job), clock.instant())
    ) match {
      case Left(f) => Left(apiError(f, Some(job.jobId)))
      case Right(Right(_: JobCreate.Created)) | Right(Right(_: JobCreate.AlreadyExists)) =>
        created.incrementAndGet()
        Right(JobCreated.Created)
      case Right(Left(_: RegistryError.Conflict)) => Right(JobCreated.Collision)
      case Right(Left(_))                         => Left(internal("create"))
    }

  private def readVersioned(jobId: String): Either[DownstreamFailure, Option[VersionedJob]] =
    guarded(registry.getJob(jobId, clock.instant())) match {
      case Left(f)            => Left(f)
      case Right(Right(None)) => Right(None)
      case Right(Right(Some(s))) =>
        JobRecordCodec
          .decode(s)
          .fold(_ => Left(malformed), j => Right(Some(VersionedJob(j, s.version))))
      case Right(Left(_)) => Left(DownstreamFailure.Failed(Dependency, "InvalidRequest"))
    }

  /** The stored job, exactly as recorded. */
  def get(jobId: String): Either[DownstreamFailure, Option[JobRecord]] =
    readVersioned(jobId).map(_.map(_.job))

  /**
   * The stored job, with an overdue job expired first: a job that is not terminal at or after its
   * deadline is moved to FAILED with TIMEOUT (compare-and-set, so a concurrent finish wins or loses
   * cleanly). This makes a job whose task stopped (for example a replaced ECS task) end on any task
   * that reads it, instead of staying RUNNING until the record expires.
   */
  def current(jobId: String): Either[DownstreamFailure, Option[JobRecord]] =
    get(jobId).flatMap {
      case Some(j) if !j.state.terminal && !clock.instant().isBefore(j.deadlineAt) => expire(jobId)
      case other                                                                   => Right(other)
    }

  /** Moves an unfinished job to FAILED with TIMEOUT (no effect on a terminal job). */
  def expire(jobId: String): Either[DownstreamFailure, Option[JobRecord]] = {
    val now = clock.instant()
    update(jobId)(j => if (j.state.terminal) None else Some(j.timedOut(now)))
  }

  /**
   * Applies `f` to the stored job and records its result as one compare-and-set transition (None
   * leaves the job as it is and returns it). A concurrent transition makes the round start again
   * from the new record; a registry timeout too (its outcome is unknown, and the re-read shows
   * whether it landed). At most [[MaxRounds]] rounds. Right(None) when no live job has this ID.
   */
  def update(
      jobId: String
  )(f: JobRecord => Option[JobRecord]): Either[DownstreamFailure, Option[JobRecord]] = {
    def round(n: Int): Either[DownstreamFailure, Option[JobRecord]] =
      readVersioned(jobId).flatMap {
        case None => Right(None)
        case Some(VersionedJob(j, version)) =>
          f(j) match {
            case None => Right(Some(j))
            case Some(next) =>
              val payload = JobRecordCodec.encode(next)
              guarded(
                registry.transition(jobId, version, next.state.status, payload, clock.instant())
              ) match {
                case Right(Right(_))                                         => Right(Some(next))
                case Right(Left(_: RegistryError.Conflict)) if n < MaxRounds => round(n + 1)
                case Right(Left(_: RegistryError.Conflict)) =>
                  Left(DownstreamFailure.Failed(Dependency, "Contended"))
                case Right(Left(_: RegistryError.NotFound)) => Right(None)
                case Right(Left(_: RegistryError.InvalidRequest)) =>
                  Left(DownstreamFailure.Failed(Dependency, "InvalidRequest"))
                case Right(Left(_)) => Left(DownstreamFailure.Failed(Dependency, "Unexpected"))
                case Left(_: DownstreamFailure.TimedOut) if n < MaxRounds => round(n + 1)
                case Left(other)                                          => Left(other)
              }
          }
      }
    round(1)
  }
}

object RegistryJobs {

  /** The guard dependency of every job-registry call. */
  val Dependency = "job-registry"

  /** Read-and-transition rounds of one [[RegistryJobs.update]]. */
  val MaxRounds = 4

  val KeyReused: ApiError =
    ApiError(
      ErrorCode.IdempotencyKeyReused,
      "this Idempotency-Key was used with a different request"
    )
}
