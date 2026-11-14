package scholarchain.services.api.query

import java.time.Clock

import scholarchain.services.api.*
import scholarchain.services.api.http.IdGenerator
import scholarchain.services.api.jobs.*
import scholarchain.storage.ports.{IdempotencyClaim, IdempotencyEntry}

/** What a `POST /v1/query` produced. `replayed` is true for an Idempotency-Key replay. */
sealed trait Submission {
  def replayed: Boolean
}

object Submission {

  /** A synchronous query that finished with an answer or an abstention. */
  final case class Answered(response: QueryResponse, replayed: Boolean) extends Submission

  /** An asynchronous query that was accepted (or a replay of one). */
  final case class Accepted(reference: JobReference, replayed: Boolean) extends Submission
}

/**
 * The Query API's application logic: admission, idempotency, and starting the Graph-RAG workflow on
 * the bounded executor. Routes call [[submit]] and render its result; nothing here knows HTTP.
 *
 * Idempotency-Key bindings and job records live in storage's durable job registry, shared by every
 * service task ([[RegistryJobs]]), so a retry that lands on another task replays there. Steps of
 * one submission:
 *
 *   1. The request is validated ([[QueryRequestParser]]); an open workflow circuit refuses it.
 *   1. An executor slot is reserved ([[JobRunner.reserve]]) before anything is written. Without a
 *      free slot a request is 429 CAPACITY_EXCEEDED and writes nothing, except that a keyed request
 *      whose key is already bound to the same request is still replayed (a replay runs nothing).
 *   1. With an Idempotency-Key, the key is claimed in the registry for (request fingerprint, new
 *      query ID). The same fingerprint already bound replays that job (no second workflow run, on
 *      whichever task); a different fingerprint is 409 IDEMPOTENCY_KEY_REUSED.
 *   1. The job record is created as QUEUED and the run is submitted on the slot. A failure to
 *      create it gives the key back (so a retry runs as an original). A replayed key whose job
 *      record does not exist (its first request stopped between the claim and the create) creates
 *      that job under the bound ID and runs it; the conditional create lets exactly one request do
 *      so, and every other one replays the job it created.
 *   1. SYNC waits for the job up to its deadline; ASYNC returns the job reference at once.
 *
 * Registry failures are typed: 504 TIMEOUT, 503 DOWNSTREAM_UNAVAILABLE (with Retry-After when the
 * registry is throttled), 503 CIRCUIT_OPEN, 502 DOWNSTREAM_FAILURE; a generated job ID that is
 * already taken is 500 INTERNAL and leaves the existing job untouched.
 */
final class QueryService(
    settings: ApiSettings,
    jobs: RegistryJobs,
    runner: JobRunner,
    ids: IdGenerator,
    clock: Clock,
    guard: DownstreamGuard = DownstreamGuard.direct
) {
  private val parser = new QueryRequestParser(settings.query, settings.ids)
  private val IdempotencyKey = "[A-Za-z0-9][A-Za-z0-9._:-]*".r

  /** Checks an Idempotency-Key header value (None when absent). */
  def idempotencyKey(values: Vector[String]): Either[ApiError, Option[String]] = values match {
    case Vector() => Right(None)
    case Vector(k)
        if k.length <= settings.ids.maxIdempotencyKeyChars && IdempotencyKey.matches(k) =>
      Right(Some(k))
    case Vector(_) =>
      Left(
        ApiError(
          ErrorCode.InvalidHeader,
          s"Idempotency-Key must be a token of at most ${settings.ids.maxIdempotencyKeyChars} characters",
          Vector(FieldIssue("Idempotency-Key", "malformed"))
        )
      )
    case _ =>
      Left(
        ApiError(
          ErrorCode.InvalidHeader,
          "Idempotency-Key must be sent once",
          Vector(FieldIssue("Idempotency-Key", "repeated"))
        )
      )
  }

  def submit(body: Array[Byte], key: Option[String]): Either[ApiError, Submission] =
    parser.parse(body).flatMap { cmd =>
      guard.openFor(JobRunner.WorkflowDependency) match {
        // an open workflow circuit refuses new queries before a job exists (an idempotent replay
        // of a finished job is refused too: it is cheap to retry after Retry-After)
        case Some(ms) =>
          Left(DownstreamFailure.CircuitOpen(JobRunner.WorkflowDependency, ms).toApiError)
        case None => admit(cmd, key)
      }
    }

  private def admit(cmd: QueryCommand, key: Option[String]): Either[ApiError, Submission] =
    (runner.reserve(), key) match {
      case (None, None)    => Left(capacity)
      case (None, Some(k)) =>
        // no slot: a bound key is still replayed (it runs nothing); nothing is claimed
        jobs.lookup(k).flatMap {
          case Some(e) if e.fingerprint == cmd.fingerprint => replay(e, cmd, None)
          case Some(_)                                     => Left(RegistryJobs.KeyReused)
          case None                                        => Left(capacity)
        }
      case (Some(slot), None) => start(cmd, ids.queryId(), None, slot, adopting = false)
      case (Some(slot), Some(k)) =>
        val proposed = ids.queryId()
        jobs.claim(k, cmd.fingerprint, proposed) match {
          case Left(e) => slot.release(); Left(e)
          case Right(IdempotencyClaim.Created(e)) =>
            start(cmd, e.jobId, Some(e), slot, adopting = false)
          case Right(IdempotencyClaim.Replayed(e)) => replay(e, cmd, Some(slot))
        }
    }

  /**
   * Creates the job record of `jobId` and starts its run on `slot`. `adopting` is a replayed key
   * whose job record did not exist. When a keyed create finds the ID taken by a job of the same
   * request fingerprint (the other side of an adoption race), that job is replayed; any other taken
   * ID is 500 INTERNAL and the existing job is left untouched.
   */
  private def start(
      cmd: QueryCommand,
      jobId: String,
      entry: Option[IdempotencyEntry],
      slot: runner.Slot,
      adopting: Boolean
  ): Either[ApiError, Submission] = {
    val now = clock.instant()
    val job = JobRecord(
      jobId = jobId,
      queryId = jobId,
      sessionId = cmd.sessionId.getOrElse(ids.sessionId()),
      mode = cmd.mode,
      state = JobState.Queued,
      stage = JobStage.Queued,
      submittedAt = now,
      startedAt = None,
      finishedAt = None,
      deadlineAt = now.plusMillis(cmd.timeoutMillis),
      error = None,
      outcome = None,
      requestFingerprint = cmd.fingerprint
    )
    def refuse(e: ApiError): Either[ApiError, Submission] = {
      if (!adopting) entry.foreach(jobs.release)
      Left(e)
    }
    jobs.create(job) match {
      case Left(e) => slot.release(); refuse(e)
      case Right(JobCreated.Collision) =>
        slot.release()
        if (entry.isEmpty) refuse(Collided)
        else
          jobs.get(jobId) match {
            case Left(f) => Left(jobs.apiError(f))
            case Right(Some(j)) if j.requestFingerprint == cmd.fingerprint =>
              outcomeOf(j, replayed = true)
            case Right(_) => refuse(Collided)
          }
      case Right(JobCreated.Created) =>
        runner.submit(job, cmd.question, cmd.timeoutMillis, slot) match {
          case Left(()) =>
            // the executor is shutting down: the job is recorded as not run
            jobs.update(jobId)(j =>
              if (j.state.terminal) None
              else
                Some(
                  j.copy(
                    state = JobState.Failed,
                    finishedAt = Some(clock.instant()),
                    error = Some(JobError(ErrorCode.CapacityExceeded, NotStarted))
                  )
                )
            )
            Left(capacity.copy(jobId = Some(jobId)))
          case Right(()) => outcomeOf(job, replayed = false)
        }
    }
  }

  private val NotStarted = "the query could not be started; retry later"
  private val Collided =
    ApiError(ErrorCode.Internal, "a generated query ID is already in use; retry")

  private def capacity: ApiError =
    ApiError(
      ErrorCode.CapacityExceeded,
      "the query executor is full; retry later",
      retryAfterSeconds = Some(settings.query.capacityRetryAfterSeconds)
    )

  /**
   * Replays the job bound to `e`. A job record that does not exist yet is created and run here when
   * a slot is held (see [[start]]); without a slot that is 429 and the binding stays for the retry.
   */
  private def replay(
      e: IdempotencyEntry,
      cmd: QueryCommand,
      slot: Option[runner.Slot]
  ): Either[ApiError, Submission] =
    jobs.get(e.jobId) match {
      case Left(f) => slot.foreach(_.release()); Left(jobs.apiError(f))
      case Right(Some(j)) =>
        slot.foreach(_.release())
        // a job under the bound ID that another request created is never returned to this one
        if (j.requestFingerprint == e.fingerprint) outcomeOf(j, replayed = true)
        else Left(ReplayUnavailable)
      case Right(None) =>
        slot match {
          case None    => Left(capacity)
          case Some(s) => start(cmd, e.jobId, Some(e), s, adopting = true)
        }
    }

  private val ReplayUnavailable =
    ApiError(
      ErrorCode.IdempotencyReplayUnavailable,
      "the job of this Idempotency-Key cannot be replayed"
    )

  private def outcomeOf(job: JobRecord, replayed: Boolean): Either[ApiError, Submission] =
    job.mode match {
      case QueryMode.Async =>
        val current = jobs.get(job.jobId).toOption.flatten.getOrElse(job)
        Right(Submission.Accepted(QueryViews.reference(current), replayed))
      case QueryMode.Sync =>
        runner.await(job.jobId, job.deadlineAt).flatMap {
          case None =>
            Left(ApiError(ErrorCode.JobNotFound, "the query's job is no longer retained"))
          case Some(j) =>
            (j.state, j.outcome, j.error) match {
              case (JobState.Succeeded, Some(o), _) =>
                Right(Submission.Answered(QueryViews.response(j, o, o.answer), replayed))
              case (JobState.Failed, _, Some(e)) =>
                Left(
                  ApiError(
                    e.code,
                    e.message,
                    jobId = Some(j.jobId),
                    retryAfterSeconds = e.retryAfterSeconds
                  )
                )
              // the deadline passed and the job could not be marked (the registry did not answer)
              case _ =>
                Left(ApiError(ErrorCode.Timeout, JobRunner.TimeoutMessage, jobId = Some(j.jobId)))
            }
        }
    }
}

/** Renders job records and workflow outcomes into the API contracts. */
object QueryViews {
  def reference(j: JobRecord): JobReference =
    JobReference(
      ApiSchemas.JobReference,
      j.jobId,
      j.queryId,
      j.sessionId,
      j.mode.wire,
      j.state.wire,
      j.submittedAt.toString,
      j.deadlineAt.toString,
      JobLinks.of(j.jobId)
    )

  def response(
      j: JobRecord,
      o: WorkflowOutcome,
      answer: Option[scholarchain.core.AnswerResponse]
  ): QueryResponse =
    QueryResponse(
      ApiSchemas.QueryResponse,
      j.queryId,
      j.sessionId,
      j.jobId,
      j.mode.wire,
      if (o.abstained) QueryResponse.Abstained else QueryResponse.Answered,
      answer.map(_.summary).getOrElse(o.summary),
      answer,
      o.abstentionReasons,
      AuditState(o.auditStored, o.auditFailureCode),
      JobLinks.of(j.jobId)
    )

  def status(j: JobRecord): JobStatusView =
    JobStatusView(
      ApiSchemas.JobStatus,
      j.jobId,
      j.queryId,
      j.sessionId,
      j.mode.wire,
      j.state.wire,
      j.stage,
      j.stagesCompleted,
      j.submittedAt.toString,
      j.startedAt.map(_.toString),
      j.finishedAt.map(_.toString),
      j.deadlineAt.toString,
      j.error.map(e => JobErrorView(e.code.wire, e.message, e.retryAfterSeconds)),
      JobLinks.of(j.jobId)
    )
}
