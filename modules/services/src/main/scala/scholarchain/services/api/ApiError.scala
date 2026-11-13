package scholarchain.services.api

/**
 * How a query runs: the HTTP call waits for the answer (SYNC) or returns a job reference (ASYNC).
 */
sealed abstract class QueryMode(val wire: String)

object QueryMode {
  case object Sync extends QueryMode("SYNC")
  case object Async extends QueryMode("ASYNC")

  val values: Vector[QueryMode] = Vector(Sync, Async)
  def fromWire(s: String): Option[QueryMode] = values.find(_.wire == s)
}

/**
 * The typed error model (`api-error-v1`). Every error code has exactly one HTTP status; routes and
 * services return codes, never raw statuses, so the mapping below is the whole status policy.
 */
sealed abstract class ErrorCode(val wire: String, val status: Int)

object ErrorCode {

  /** The body is not well-formed JSON (or not UTF-8). */
  case object InvalidJson extends ErrorCode("INVALID_JSON", 400)

  /** The JSON is well-formed but breaks the request schema (missing, mistyped, unknown fields). */
  case object InvalidRequest extends ErrorCode("INVALID_REQUEST", 400)

  /** A request header (for example Idempotency-Key) is malformed or repeated. */
  case object InvalidHeader extends ErrorCode("INVALID_HEADER", 400)

  /** The API key is missing or wrong. */
  case object Unauthorized extends ErrorCode("UNAUTHORIZED", 401)

  /** The caller is authenticated but not allowed this operation. */
  case object Forbidden extends ErrorCode("FORBIDDEN", 403)

  /** No route has this path. */
  case object NotFound extends ErrorCode("NOT_FOUND", 404)

  /** No job has this ID (never existed, malformed, or no longer retained). */
  case object JobNotFound extends ErrorCode("JOB_NOT_FOUND", 404)

  /** No stored bundle cites this evidence ID (or the ID is not a core evidence ID). */
  case object EvidenceNotFound extends ErrorCode("EVIDENCE_NOT_FOUND", 404)

  /** The graph has no node with this ID (or the ID is not a core stable ID). */
  case object NodeNotFound extends ErrorCode("NODE_NOT_FOUND", 404)

  /** A neighborhood cursor that does not decode, or belongs to other query parameters. */
  case object InvalidCursor extends ErrorCode("INVALID_CURSOR", 400)

  /** A well-formed node ID of a node type the graph exploration API has no view for. */
  case object UnsupportedNodeType extends ErrorCode("UNSUPPORTED_NODE_TYPE", 422)

  /**
   * The neighborhood is within every request bound but too large to expand exactly within the
   * store's configured fanout or expansion bound (nothing partial is returned).
   */
  case object NeighborhoodTooLarge extends ErrorCode("NEIGHBORHOOD_TOO_LARGE", 422)

  /**
   * No durable audit is recorded under this query ID (or the ID is malformed, or the audit was
   * recorded before query pointers existed).
   */
  case object QueryNotFound extends ErrorCode("QUERY_NOT_FOUND", 404)

  /**
   * The query ID has durable audits in more than one session. The API never guesses which one is
   * meant. 409, not 502: the store answered correctly; the conflict is in the state of the resource
   * the ID names. It is not a dependency failure, so it never counts against a circuit.
   */
  case object QueryAmbiguous extends ErrorCode("QUERY_AMBIGUOUS", 409)

  /** The path exists but not for this method. */
  case object MethodNotAllowed extends ErrorCode("METHOD_NOT_ALLOWED", 405)

  /** The Idempotency-Key was used before with a different request body. */
  case object IdempotencyKeyReused extends ErrorCode("IDEMPOTENCY_KEY_REUSED", 409)

  /** The Idempotency-Key is known, but its job is no longer retained, so it cannot be replayed. */
  case object IdempotencyReplayUnavailable extends ErrorCode("IDEMPOTENCY_REPLAY_UNAVAILABLE", 409)

  /** The job has no result yet (QUEUED or RUNNING). */
  case object JobNotFinished extends ErrorCode("JOB_NOT_FINISHED", 409)

  /** The job ended without a result (see the job's error). */
  case object JobFailed extends ErrorCode("JOB_FAILED", 409)

  /** The body is larger than `server.max-request-bytes`. */
  case object PayloadTooLarge extends ErrorCode("PAYLOAD_TOO_LARGE", 413)

  /** A body was sent with a Content-Type other than application/json. */
  case object UnsupportedMediaType extends ErrorCode("UNSUPPORTED_MEDIA_TYPE", 415)

  /** The request asks for a query constraint the API does not support, or outside its bound. */
  case object UnsupportedConstraint extends ErrorCode("UNSUPPORTED_CONSTRAINT", 422)

  /** The bounded executor or a bounded registry is full; retry later. */
  case object CapacityExceeded extends ErrorCode("CAPACITY_EXCEEDED", 429)

  /** A downstream dependency failed (a non-retryable error or an exception). */
  case object DownstreamFailure extends ErrorCode("DOWNSTREAM_FAILURE", 502)

  /**
   * A downstream dependency is unavailable (transient failure, retries exhausted, circuit open).
   */
  case object DownstreamUnavailable extends ErrorCode("DOWNSTREAM_UNAVAILABLE", 503)

  /**
   * A dependency's circuit breaker is open: the call was refused without being made. Sent with
   * Retry-After (the time until the breaker lets a trial call through).
   */
  case object CircuitOpen extends ErrorCode("CIRCUIT_OPEN", 503)

  /** The operation did not finish within its configured deadline. */
  case object Timeout extends ErrorCode("TIMEOUT", 504)

  /** An unexpected failure inside the service. */
  case object Internal extends ErrorCode("INTERNAL", 500)

  val values: Vector[ErrorCode] = Vector(
    InvalidJson,
    InvalidRequest,
    InvalidHeader,
    Unauthorized,
    Forbidden,
    NotFound,
    JobNotFound,
    EvidenceNotFound,
    NodeNotFound,
    InvalidCursor,
    UnsupportedNodeType,
    NeighborhoodTooLarge,
    QueryNotFound,
    QueryAmbiguous,
    MethodNotAllowed,
    IdempotencyKeyReused,
    IdempotencyReplayUnavailable,
    JobNotFinished,
    JobFailed,
    PayloadTooLarge,
    UnsupportedMediaType,
    UnsupportedConstraint,
    CapacityExceeded,
    DownstreamFailure,
    DownstreamUnavailable,
    CircuitOpen,
    Timeout,
    Internal
  )

  def fromWire(s: String): Option[ErrorCode] = values.find(_.wire == s)
}

/** One field-level problem of a rejected request: a JSON path and what is wrong with it. */
final case class FieldIssue(field: String, issue: String)

/**
 * A typed API failure. `message` is a fixed, caller-safe sentence: it never holds secrets,
 * credentials, stack traces, store messages, or model output. `jobId` points at the job a failure
 * belongs to (for example a timed-out synchronous query). `retryAfterSeconds` sets Retry-After.
 */
final case class ApiError(
    code: ErrorCode,
    message: String,
    details: Vector[FieldIssue] = Vector.empty,
    jobId: Option[String] = None,
    retryAfterSeconds: Option[Long] = None,
    allow: Vector[String] = Vector.empty
)
