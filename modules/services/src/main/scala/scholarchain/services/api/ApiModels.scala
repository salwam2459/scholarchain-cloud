package scholarchain.services.api

import upickle.default.{macroRW, ReadWriter}

import scholarchain.core.AnswerResponse

/**
 * The JSON contracts of the HTTP API. Each response carries its own `schemaVersion`; a field change
 * is a new version. Records embedded from core (the `answer-response-v1` AnswerResponse) keep their
 * core wire form. The reference examples are under
 * `modules/services/src/test/resources/scholarchain/services/api/examples/` and are checked by the
 * contract tests.
 */
object ApiSchemas {
  val QueryResponse = "query-response-v1"
  val JobReference = "job-reference-v1"
  val JobStatus = "job-status-v1"
  val Error = "api-error-v1"

  /**
   * The request schema `query-request-v1` (see
   * [[scholarchain.services.api.query.QueryRequestParser]]).
   */
  val QueryRequest = "query-request-v1"
}

/** Links to the job of a query and to its result. */
final case class JobLinks(self: String, result: String)

object JobLinks {
  implicit val rw: ReadWriter[JobLinks] = macroRW

  def of(jobId: String): JobLinks = JobLinks(Paths.job(jobId), Paths.jobResult(jobId))
}

/** The versioned paths of the API (path-based versioning: every business route is under `/v1`). */
object Paths {
  val Version = "/v1"
  val Query = s"$Version/query"
  val Job = s"$Version/jobs/{jobId}"
  val JobResult = s"$Version/jobs/{jobId}/result"
  val Evidence = s"$Version/evidence/{evidenceId}"
  val GraphNode = s"$Version/graph/nodes/{nodeId}"
  val Neighbors = s"$Version/graph/nodes/{nodeId}/neighbors"
  val Explain = s"$Version/explain/{queryId}"

  def explain(queryId: String): String = s"$Version/explain/$queryId"

  def node(nodeId: String): String = s"$Version/graph/nodes/$nodeId"
  def neighbors(nodeId: String): String = s"$Version/graph/nodes/$nodeId/neighbors"

  def job(jobId: String): String = s"$Version/jobs/$jobId"
  def jobResult(jobId: String): String = s"$Version/jobs/$jobId/result"
}

/**
 * Whether the query's durable audit was stored. `failureCode` is the audit stage's closed code (for
 * example `AUDIT_STORE_FAILED`) when it was not; store messages are never returned.
 */
final case class AuditState(stored: Boolean, failureCode: Option[String])

object AuditState {
  implicit val rw: ReadWriter[AuditState] = macroRW
}

/**
 * The answer of one query (`query-response-v1`), returned by a synchronous `POST /v1/query` and by
 * `GET /v1/jobs/{jobId}/result`.
 *
 * @param status
 *   `ANSWERED`, or `ABSTAINED` when the workflow abstained (with or without an evidence bundle)
 * @param answer
 *   the core AnswerResponse over the query's evidence bundle, or null when the workflow abstained
 *   before any bundle existed
 * @param abstentionReasons
 *   closed-vocabulary codes of the abstention, empty when answered
 */
final case class QueryResponse(
    schemaVersion: String,
    queryId: String,
    sessionId: String,
    jobId: String,
    mode: String,
    status: String,
    summary: String,
    answer: Option[AnswerResponse],
    abstentionReasons: Vector[String],
    audit: AuditState,
    links: JobLinks
)

object QueryResponse {
  implicit val rw: ReadWriter[QueryResponse] = macroRW

  val Answered = "ANSWERED"
  val Abstained = "ABSTAINED"
}

/** The job reference an asynchronous `POST /v1/query` returns with 202 (`job-reference-v1`). */
final case class JobReference(
    schemaVersion: String,
    jobId: String,
    queryId: String,
    sessionId: String,
    mode: String,
    state: String,
    submittedAt: String,
    deadlineAt: String,
    links: JobLinks
)

object JobReference {
  implicit val rw: ReadWriter[JobReference] = macroRW
}

/**
 * A job failure as reported by the Jobs API: a closed error code, a fixed sentence, and the retry
 * hint in seconds when the failure has one (CIRCUIT_OPEN), else null.
 */
final case class JobErrorView(code: String, message: String, retryAfterSeconds: Option[Long])

object JobErrorView {
  implicit val rw: ReadWriter[JobErrorView] = macroRW
}

/**
 * The state of one job (`job-status-v1`): `GET /v1/jobs/{jobId}`.
 *
 * @param state
 *   `QUEUED`, `RUNNING`, `SUCCEEDED`, or `FAILED`
 * @param stage
 *   where the job is (`queued`, `graph-rag-workflow`, `completed`), or where it stopped
 * @param stagesCompleted
 *   the workflow stages that ran, in order (known once the workflow returned)
 * @param error
 *   set exactly when `state` is `FAILED`
 */
final case class JobStatusView(
    schemaVersion: String,
    jobId: String,
    queryId: String,
    sessionId: String,
    mode: String,
    state: String,
    stage: String,
    stagesCompleted: Vector[String],
    submittedAt: String,
    startedAt: Option[String],
    finishedAt: Option[String],
    deadlineAt: String,
    error: Option[JobErrorView],
    links: JobLinks
)

object JobStatusView {
  implicit val rw: ReadWriter[JobStatusView] = macroRW
}

final case class ErrorDetail(field: String, issue: String)

object ErrorDetail {
  implicit val rw: ReadWriter[ErrorDetail] = macroRW
}

/** The body of every error response. `traceId` and `requestId` are always present. */
final case class ErrorBody(
    schemaVersion: String,
    code: String,
    status: Int,
    message: String,
    requestId: String,
    traceId: String,
    jobId: Option[String],
    details: Vector[ErrorDetail]
)

object ErrorBody {
  implicit val rw: ReadWriter[ErrorBody] = macroRW
}

final case class ErrorEnvelope(error: ErrorBody)

object ErrorEnvelope {
  implicit val rw: ReadWriter[ErrorEnvelope] = macroRW

  def of(e: ApiError, requestId: String, traceId: String): ErrorEnvelope =
    ErrorEnvelope(
      ErrorBody(
        ApiSchemas.Error,
        e.code.wire,
        e.code.status,
        e.message,
        requestId,
        traceId,
        e.jobId,
        e.details.map(d => ErrorDetail(d.field, d.issue))
      )
    )
}
