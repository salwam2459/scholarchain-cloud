package scholarchain.services.api.http

import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.UUID

import scholarchain.services.api.{ApiError, ErrorEnvelope}

/**
 * One HTTP request, independent of the server library. Header names are lower case; a header sent
 * more than once keeps every value in order. `path` is the raw (undecoded) path without the query
 * string. `bodyOverLimit` is set by the transport when the body was longer than the configured
 * bound and was not read (the body is then empty). `query` is the raw (undecoded) query string
 * without `?`, empty when there is none.
 */
final case class ApiRequest(
    method: String,
    path: String,
    headers: Map[String, Vector[String]],
    body: Array[Byte],
    bodyOverLimit: Boolean = false,
    query: String = ""
) {
  def header(name: String): Vector[String] = headers.getOrElse(name.toLowerCase, Vector.empty)
}

object ApiRequest {

  /**
   * A request from a target that may carry a query string (`/v1/x?a=1`). The body string becomes
   * bytes losslessly ([[scholarchain.services.api.Utf16.losslessBytes]]): an unpaired surrogate is
   * kept as bytes no strict UTF-8 decoder accepts, never replaced by `?`.
   */
  def apply(
      method: String,
      target: String,
      headers: Seq[(String, String)],
      body: String
  ): ApiRequest = {
    val (path, query) = target.indexOf('?') match {
      case -1 => (target, "")
      case i  => (target.take(i), target.drop(i + 1))
    }
    ApiRequest(
      method,
      path,
      headers.groupMap(_._1.toLowerCase)(_._2).map { case (k, v) => k -> v.toVector },
      scholarchain.services.api.Utf16.losslessBytes(body),
      query = query
    )
  }
}

/**
 * Query-string parameters. Names and values are percent-decoded as UTF-8; a parameter may appear
 * once. A malformed escape, a repeated name, or a name outside `allowed` is a field issue.
 */
object QueryParams {
  import java.net.URLDecoder

  def parse(
      raw: String,
      allowed: Set[String]
  ): Either[Vector[scholarchain.services.api.FieldIssue], Map[String, String]] =
    if (raw.isEmpty) Right(Map.empty)
    else {
      val pairs = raw.split("&", -1).toVector.filter(_.nonEmpty).map { p =>
        val (k, v) = p.indexOf('=') match {
          case -1 => (p, "")
          case i  => (p.take(i), p.drop(i + 1))
        }
        try
          Right(
            (
              URLDecoder.decode(k, StandardCharsets.UTF_8),
              URLDecoder.decode(v, StandardCharsets.UTF_8)
            )
          )
        catch {
          case _: IllegalArgumentException =>
            Left(scholarchain.services.api.FieldIssue(s"query.$k", "malformed percent-encoding"))
        }
      }
      val bad = pairs.collect { case Left(i) => i }
      val ok = pairs.collect { case Right(kv) => kv }
      val unknown = ok
        .map(_._1)
        .distinct
        .filterNot(allowed.contains)
        .sorted
        .map(k => scholarchain.services.api.FieldIssue(s"query.$k", "unknown parameter"))
      val repeated = ok
        .groupBy(_._1)
        .collect {
          case (k, vs) if vs.size > 1 =>
            scholarchain.services.api.FieldIssue(s"query.$k", "repeated parameter")
        }
        .toVector
        .sortBy(_.field)
      val issues = bad ++ unknown ++ repeated
      if (issues.nonEmpty) Left(issues) else Right(ok.toMap)
    }

  def encode(v: String): String = java.net.URLEncoder.encode(v, StandardCharsets.UTF_8)
}

/** One HTTP response: status, headers, and a JSON body (empty for none). */
final case class ApiResponse(status: Int, headers: Vector[(String, String)], body: String) {
  def header(name: String): Option[String] =
    headers.collectFirst { case (k, v) if k.equalsIgnoreCase(name) => v }
  def withHeader(name: String, value: String): ApiResponse =
    copy(headers = headers.filterNot(_._1.equalsIgnoreCase(name)) :+ (name -> value))
}

object ApiResponse {
  val JsonType = "application/json; charset=utf-8"

  def json(status: Int, body: String, headers: (String, String)*): ApiResponse =
    ApiResponse(status, ("Content-Type" -> JsonType) +: headers.toVector, body)

  /** The typed error response: status from the code, and the trace and request IDs in the body. */
  def error(e: ApiError, ctx: RequestContext): ApiResponse = {
    val base =
      json(e.code.status, upickle.default.write(ErrorEnvelope.of(e, ctx.requestId, ctx.traceId)))
    val retry = e.retryAfterSeconds.fold(base)(s => base.withHeader("Retry-After", s.toString))
    if (e.allow.isEmpty) retry else retry.withHeader("Allow", e.allow.mkString(", "))
  }
}

/** The request and trace IDs of one request; both are echoed in every response and error body. */
final case class RequestContext(requestId: String, traceId: String)

/** Identifier sources, injected so tests are deterministic. */
trait IdGenerator {
  def requestId(): String
  def traceId(): String
  def queryId(): String
  def sessionId(): String
}

object IdGenerator {

  /** Random IDs: UUIDs for request, query, and session IDs; 128 random bits for trace IDs. */
  val random: IdGenerator = new IdGenerator {
    private val rnd = new SecureRandom()
    def requestId(): String = s"req-${UUID.randomUUID()}"
    def traceId(): String = {
      val b = new Array[Byte](16)
      rnd.nextBytes(b)
      val hex = b.map(x => f"${x & 0xff}%02x").mkString
      if (hex.forall(_ == '0')) traceId() else hex
    }
    def queryId(): String = s"q-${UUID.randomUUID()}"
    def sessionId(): String = s"s-${UUID.randomUUID()}"
  }
}

/**
 * Request and trace ID handling. A caller's `X-Request-Id` is kept when it is a safe token within
 * `max-request-id-chars`; otherwise one is generated. The trace ID is the trace-id of a valid W3C
 * `traceparent` header (32 lower-case hex digits, not all zero), otherwise a new random one. Both
 * are returned as `X-Request-Id` and `X-Trace-Id`.
 */
object RequestIds {
  val RequestIdHeader = "X-Request-Id"
  val TraceIdHeader = "X-Trace-Id"
  val TraceParentHeader = "traceparent"

  private val SafeToken = "[A-Za-z0-9][A-Za-z0-9._:-]*".r
  private val TraceParent = "([0-9a-f]{2})-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})".r

  def context(req: ApiRequest, maxRequestIdChars: Int, ids: IdGenerator): RequestContext = {
    val requestId = req.header(RequestIdHeader) match {
      case Vector(v) if v.length <= maxRequestIdChars && SafeToken.matches(v) => v
      case _                                                                  => ids.requestId()
    }
    val traceId = req.header(TraceParentHeader) match {
      case Vector(TraceParent(version, trace, parent, _))
          if version != "ff" && !trace.forall(_ == '0') && !parent.forall(_ == '0') =>
        trace
      case _ => ids.traceId()
    }
    RequestContext(requestId, traceId)
  }
}
