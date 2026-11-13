package scholarchain.services.api.query

import java.time.Clock

import scholarchain.services.api.*
import scholarchain.services.api.http.IdGenerator
import scholarchain.services.api.jobs.*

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
 * Steps of one submission:
 *
 *   1. The request is validated ([[QueryRequestParser]]).
 *   1. A new query ID (= job ID) and, unless the request names one, a new session ID are created,
 *      and the job is added to the registry as QUEUED.
 *   1. With an Idempotency-Key, the key's record (key, request fingerprint, job ID) is stored
 *      atomically. If the key was already recorded: the same fingerprint replays the original job
 *      (no second workflow run); a different fingerprint is 409 IDEMPOTENCY_KEY_REUSED. A key whose
 *      job is no longer retained is 409 IDEMPOTENCY_REPLAY_UNAVAILABLE.
 *   1. The job is submitted. A full executor or registry is 429 CAPACITY_EXCEEDED, and the job and
 *      key record are removed, so a retry with the same key runs.
 *   1. SYNC waits for the job up to its deadline; ASYNC returns the job reference at once.
 */
final class QueryService(
    settings: ApiSettings,
    jobs: JobStore,
    idempotency: IdempotencyStore,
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

  private def admit(cmd: QueryCommand, key: Option[String]): Either[ApiError, Submission] = {
    val now = clock.instant()
    val queryId = ids.queryId()
    val job = JobRecord(
      jobId = queryId,
      queryId = queryId,
      sessionId = cmd.sessionId.getOrElse(ids.sessionId()),
      mode = cmd.mode,
      state = JobState.Queued,
      stage = JobStage.Queued,
      submittedAt = now,
      startedAt = None,
      finishedAt = None,
      deadlineAt = now.plusMillis(cmd.timeoutMillis),
      error = None,
      outcome = None
    )
    if (!jobs.add(job, now)) Left(capacity("the job registry is full"))
    else {
      runner.register(job.jobId)
      val record = key.map(k => IdempotencyRecord(k, cmd.fingerprint, job.jobId, now))
      record.map(r => idempotency.putIfAbsent(r, now)) match {
        case Some(Left(())) =>
          abandon(job, None)
          Left(capacity("the idempotency registry is full"))
        case Some(Right(Some(existing))) =>
          abandon(job, None)
          if (existing.fingerprint != cmd.fingerprint)
            Left(
              ApiError(
                ErrorCode.IdempotencyKeyReused,
                "this Idempotency-Key was used with a different request"
              )
            )
          else replay(existing.jobId)
        case _ =>
          runner.submit(job, cmd.question, cmd.timeoutMillis) match {
            case Left(()) =>
              abandon(job, record)
              Left(capacity("the query executor is full"))
            case Right(()) => outcomeOf(job, replayed = false)
          }
      }
    }
  }

  private def abandon(job: JobRecord, record: Option[IdempotencyRecord]): Unit = {
    runner.discard(job.jobId)
    jobs.remove(job.jobId)
    record.foreach(idempotency.remove)
  }

  private def capacity(what: String): ApiError =
    ApiError(
      ErrorCode.CapacityExceeded,
      s"$what; retry later",
      retryAfterSeconds = Some(settings.query.capacityRetryAfterSeconds)
    )

  private def replay(jobId: String): Either[ApiError, Submission] =
    jobs.get(jobId) match {
      case None =>
        Left(
          ApiError(
            ErrorCode.IdempotencyReplayUnavailable,
            "the job of this Idempotency-Key is no longer retained"
          )
        )
      case Some(j) => outcomeOf(j, replayed = true)
    }

  private def outcomeOf(job: JobRecord, replayed: Boolean): Either[ApiError, Submission] =
    job.mode match {
      case QueryMode.Async =>
        val current = jobs.get(job.jobId).getOrElse(job)
        Right(Submission.Accepted(QueryViews.reference(current), replayed))
      case QueryMode.Sync =>
        val waitMillis = java.time.Duration.between(clock.instant(), job.deadlineAt).toMillis
        def finished(j: JobRecord): Option[Either[ApiError, Submission]] =
          (j.state, j.outcome, j.error) match {
            case (JobState.Succeeded, Some(o), _) =>
              Some(Right(Submission.Answered(QueryViews.response(j, o, o.answer), replayed)))
            case (JobState.Failed, _, Some(e)) =>
              Some(
                Left(
                  ApiError(
                    e.code,
                    e.message,
                    jobId = Some(j.jobId),
                    retryAfterSeconds = e.retryAfterSeconds
                  )
                )
              )
            case _ => None
          }
        runner.await(job.jobId, waitMillis) match {
          case None =>
            Left(ApiError(ErrorCode.JobNotFound, "the query's job is no longer retained"))
          case Some(j) =>
            finished(j).getOrElse {
              // The wait lasted until the deadline (it may wake a moment early), so the job is
              // expired here: the 504 and the job's FAILED/TIMEOUT state always agree. If it
              // finished in that same moment, its result is returned instead.
              runner.expire(j.jobId)
              jobs
                .get(j.jobId)
                .flatMap(finished)
                .getOrElse(
                  Left(ApiError(ErrorCode.Timeout, JobRunner.TimeoutMessage, jobId = Some(j.jobId)))
                )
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
