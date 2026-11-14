package scholarchain.services.api.query

import scala.util.control.NonFatal

import scholarchain.core.Sha256
import scholarchain.services.api.{
  ApiError,
  ErrorCode,
  FieldIssue,
  IdSettings,
  QueryMode,
  QuerySettings,
  Utf16
}

/**
 * A validated `POST /v1/query` request.
 *
 * @param sessionId
 *   the caller's session, or None (the service then starts a new one)
 * @param timeoutMillis
 *   the deadline this query runs under: the mode's configured timeout, or the request's lower
 *   `constraints.timeoutMillis`
 */
final case class QueryCommand(
    question: String,
    mode: QueryMode,
    sessionId: Option[String],
    timeoutMillis: Long
) {

  /**
   * The Idempotency-Key fingerprint: SHA-256 over the normalized fields (so whitespace and key
   * order of the body do not matter, but every field value does).
   *
   * The encoding is lossless: the normalized JSON is encoded by a strict UTF-8 encoder that fails
   * rather than substitutes (`getBytes(UTF_8)` turns every unpaired surrogate into `?`), so two
   * different commands never share a fingerprint. For well-formed text the bytes, and so the
   * fingerprint, are the same as `Sha256.contentHash`. The parser refuses unpaired surrogates, so
   * the failure branch is unreachable for a parsed command.
   */
  def fingerprint: String = {
    val normalized = ujson.write(
      ujson.Obj(
        "question" -> question,
        "mode" -> mode.wire,
        "sessionId" -> sessionId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
        "timeoutMillis" -> ujson.Num(timeoutMillis.toDouble)
      )
    )
    Utf16.strictUtf8(normalized) match {
      case Right(bytes) => "sha256:" + Sha256.hex(bytes)
      case Left(why)    => throw new IllegalStateException(s"query fingerprint: $why")
    }
  }
}

/**
 * The request schema `query-request-v1`:
 *
 * {{{
 * {
 *   "question": "Who are the coauthors of \"Ada One\"?",   // required, 1..max-question-chars
 *   "mode": "SYNC" | "ASYNC",                              // optional, default query.default-mode
 *   "sessionId": "s-123",                                   // optional token, <= max-session-id-chars
 *   "constraints": { "timeoutMillis": 5000 }                // optional
 * }
 * }}}
 *
 * Errors: a body that is not UTF-8 JSON is 400 INVALID_JSON; a body that is not an object, has an
 * unknown, missing, or mistyped field, or a string field holding an unpaired UTF-16 surrogate (a
 * JSON escape such as a lone high surrogate, which has no UTF-8 form) is 400 INVALID_REQUEST naming
 * the field; a constraint the API does not support, or a supported constraint outside its bound, is
 * 422 UNSUPPORTED_CONSTRAINT. Query limits (path depth, result counts, evidence items) are not
 * request constraints: they come only from configuration and the allowlisted plan, so asking for
 * them is refused, never silently ignored. The only supported constraint is `timeoutMillis`, an
 * integer in 1..the mode's configured timeout. Every problem found is listed in `details`.
 */
final class QueryRequestParser(query: QuerySettings, ids: IdSettings) {
  import QueryRequestParser.*

  def parse(body: Array[Byte]): Either[ApiError, QueryCommand] =
    decodeUtf8(body).flatMap(readJson).flatMap(validate)

  private def decodeUtf8(body: Array[Byte]): Either[ApiError, String] =
    Utf16
      .strictDecode(body)
      .left
      .map(_ => ApiError(ErrorCode.InvalidJson, "the request body is not valid UTF-8"))

  private def readJson(text: String): Either[ApiError, ujson.Value] =
    if (text.trim.isEmpty) Left(ApiError(ErrorCode.InvalidJson, "the request body is empty"))
    else
      try Right(ujson.read(text))
      catch {
        case _: StackOverflowError =>
          Left(ApiError(ErrorCode.InvalidJson, "the request body is not well-formed JSON"))
        case NonFatal(_) =>
          Left(ApiError(ErrorCode.InvalidJson, "the request body is not well-formed JSON"))
      }

  private def validate(v: ujson.Value): Either[ApiError, QueryCommand] = v match {
    case ujson.Obj(fields) =>
      val schema = Vector.newBuilder[FieldIssue]
      val unsupported = Vector.newBuilder[FieldIssue]
      fields.keys.filterNot(Fields.contains).toVector.sorted.foreach { k =>
        schema += FieldIssue(s"$$.${Utf16.printable(k)}", "unknown field")
      }
      val question = fields.get("question") match {
        case None => schema += FieldIssue("$.question", "required"); None
        case Some(ujson.Str(q)) if !Utf16.isWellFormed(q) =>
          schema += FieldIssue("$.question", UnpairedSurrogate); None
        case Some(ujson.Str(q)) if q.trim.isEmpty =>
          schema += FieldIssue("$.question", "must not be blank"); None
        case Some(ujson.Str(q)) if q.codePointCount(0, q.length) > query.maxQuestionChars =>
          schema += FieldIssue("$.question", s"longer than ${query.maxQuestionChars} characters")
          None
        case Some(ujson.Str(q)) => Some(q)
        case Some(_)            => schema += FieldIssue("$.question", "must be a string"); None
      }
      val mode = fields.get("mode") match {
        case None => Some(query.defaultMode)
        case Some(ujson.Str(m)) if !Utf16.isWellFormed(m) =>
          schema += FieldIssue("$.mode", UnpairedSurrogate); None
        case Some(ujson.Str(m)) =>
          val found = QueryMode.fromWire(m)
          if (found.isEmpty)
            schema += FieldIssue(
              "$.mode",
              s"must be one of ${QueryMode.values.map(_.wire).mkString(", ")}"
            )
          found
        case Some(_) => schema += FieldIssue("$.mode", "must be a string"); None
      }
      val sessionId = fields.get("sessionId") match {
        case None | Some(ujson.Null) => None
        case Some(ujson.Str(s)) if !Utf16.isWellFormed(s) =>
          schema += FieldIssue("$.sessionId", UnpairedSurrogate); None
        case Some(ujson.Str(s)) if s.length <= ids.maxSessionIdChars && SessionId.matches(s) =>
          Some(s)
        case Some(ujson.Str(_)) =>
          schema += FieldIssue(
            "$.sessionId",
            s"must be a token of at most ${ids.maxSessionIdChars} characters ([A-Za-z0-9][A-Za-z0-9._:-]*)"
          )
          None
        case Some(_) => schema += FieldIssue("$.sessionId", "must be a string"); None
      }
      val ceiling = mode.map(query.timeoutFor).getOrElse(query.syncTimeoutMillis)
      val timeout: Option[Long] = fields.get("constraints") match {
        case None | Some(ujson.Null) => None
        case Some(ujson.Obj(cs)) =>
          cs.keys.filterNot(SupportedConstraints.contains).toVector.sorted.foreach { k =>
            unsupported += FieldIssue(
              s"$$.constraints.${Utf16.printable(k)}",
              s"not a supported constraint (supported: ${SupportedConstraints.mkString(", ")})"
            )
          }
          cs.get(TimeoutMillis) match {
            case None => None
            case Some(ujson.Num(n)) if n.isWhole && n >= 1 && n <= ceiling.toDouble =>
              Some(n.toLong)
            case Some(ujson.Num(n)) if n.isWhole =>
              unsupported += FieldIssue(
                s"$$.constraints.$TimeoutMillis",
                s"must be in 1..$ceiling for this mode"
              )
              None
            case Some(_) =>
              schema += FieldIssue(s"$$.constraints.$TimeoutMillis", "must be an integer")
              None
          }
        case Some(_) => schema += FieldIssue("$.constraints", "must be an object"); None
      }
      val s = schema.result()
      val u = unsupported.result()
      if (s.nonEmpty)
        Left(
          ApiError(ErrorCode.InvalidRequest, "the request does not match query-request-v1", s ++ u)
        )
      else if (u.nonEmpty)
        Left(
          ApiError(
            ErrorCode.UnsupportedConstraint,
            "the request asks for a query constraint the API does not support",
            u
          )
        )
      else Right(QueryCommand(question.get, mode.get, sessionId, timeout.getOrElse(ceiling)))
    case _ =>
      Left(
        ApiError(
          ErrorCode.InvalidRequest,
          "the request does not match query-request-v1",
          Vector(FieldIssue("$", "must be a JSON object"))
        )
      )
  }
}

object QueryRequestParser {
  val TimeoutMillis = "timeoutMillis"
  val Fields: Set[String] = Set("question", "mode", "sessionId", "constraints")
  val SupportedConstraints: Vector[String] = Vector(TimeoutMillis)

  /** The issue for a string field holding text with no UTF-8 form (an unpaired surrogate). */
  val UnpairedSurrogate = "must be well-formed Unicode (no unpaired UTF-16 surrogate)"

  private val SessionId = "[A-Za-z0-9][A-Za-z0-9._:-]*".r
}
