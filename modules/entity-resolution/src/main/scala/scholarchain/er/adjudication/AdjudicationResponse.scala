package scholarchain.er.adjudication

import scala.collection.mutable
import scala.util.{Failure, Success, Try}

import upickle.core.{ObjVisitor, Visitor}

/** The three outcomes an adjudicator may return. */
sealed abstract class LlmOutcome(val wire: String)
object LlmOutcome {
  case object Accept extends LlmOutcome("accept")
  case object Reject extends LlmOutcome("reject")
  case object Abstain extends LlmOutcome("abstain")
  val values: Vector[LlmOutcome] = Vector(Accept, Reject, Abstain)
  def fromWire(s: String): Option[LlmOutcome] = values.find(_.wire == s)
}

/** A response that passed every check of [[AdjudicationResponse.parse]]. */
final case class LlmVerdict(
    outcome: LlmOutcome,
    confidence: Double,
    candidateIds: Vector[String],
    citedFields: Vector[String],
    citedIdentifiers: Vector[String],
    reasonCodes: Vector[String]
)

/**
 * The strict response schema `er-adjudication-response-v1`.
 *
 * The response text, after leading and trailing whitespace, must be exactly one JSON object with
 * exactly these seven members (no other, none missing, none twice):
 *
 * | Member             | Type                      | Rule                                                                                        |
 * |:-------------------|:--------------------------|:--------------------------------------------------------------------------------------------|
 * | `schemaVersion`    | string                    | equals `er-adjudication-response-v1`                                                        |
 * | `candidateIds`     | array of 2 strings        | equals the request's `[sourceId, targetId]`, in order                                       |
 * | `outcome`          | string                    | `accept`, `reject`, or `abstain` (lowercase, exact)                                         |
 * | `confidence`       | number                    | finite, in [0, 1]                                                                           |
 * | `citedFields`      | array of distinct strings | each a field name of the request; at least one unless `abstain`; at most `max-cited-fields` |
 * | `citedIdentifiers` | array of distinct strings | each in the request's `identifiers`; at most `max-cited-identifiers`                        |
 * | `reasonCodes`      | array of distinct strings | 1 to `max-reason-codes`, each from [[ReasonCodes]]                                          |
 *
 * Anything else (longer than `max-response-chars`, not JSON, trailing text, a code fence, wrong
 * types, unknown values) gives `Left` with one or more `LLM_RESPONSE_*` codes. The caller treats a
 * `Left` as abstain, never as accept.
 */
object AdjudicationResponse {
  val SchemaVersion = "er-adjudication-response-v1"

  /** The closed vocabulary of model reason codes (part of the response schema version). */
  val ReasonCodes: Vector[String] = Vector(
    "NAME_MATCH",
    "NAME_MISMATCH",
    "INITIALS_COMPATIBLE",
    "INITIALS_CONFLICT",
    "COAUTHOR_OVERLAP",
    "NO_COAUTHOR_OVERLAP",
    "SAME_VENUE",
    "DIFFERENT_VENUE",
    "TOPIC_SIMILAR",
    "TOPIC_DIFFERENT",
    "YEAR_COMPATIBLE",
    "YEAR_IMPLAUSIBLE",
    "IDENTIFIER_AGREES",
    "IDENTIFIER_DISAGREES",
    "INSUFFICIENT_EVIDENCE",
    "CONFLICTING_EVIDENCE"
  )

  val Members: Vector[String] = Vector(
    "schemaVersion",
    "candidateIds",
    "outcome",
    "confidence",
    "citedFields",
    "citedIdentifiers",
    "reasonCodes"
  )

  // Invalid-response codes (recorded as reason codes of the resulting decision).
  val TooLong = "LLM_RESPONSE_TOO_LONG"
  val NotJson = "LLM_RESPONSE_NOT_JSON"
  val NotObject = "LLM_RESPONSE_NOT_OBJECT"
  val DuplicateMember = "LLM_RESPONSE_DUPLICATE_MEMBER"
  val UnknownMember = "LLM_RESPONSE_UNKNOWN_MEMBER"
  val MissingMember = "LLM_RESPONSE_MISSING_MEMBER"
  val WrongType = "LLM_RESPONSE_WRONG_TYPE"
  val WrongSchemaVersion = "LLM_RESPONSE_WRONG_SCHEMA_VERSION"
  val UnknownOutcome = "LLM_RESPONSE_UNKNOWN_OUTCOME"
  val ConfidenceOutOfRange = "LLM_RESPONSE_CONFIDENCE_OUT_OF_RANGE"
  val UnknownCandidateId = "LLM_RESPONSE_UNKNOWN_CANDIDATE_ID"
  val UnknownIdentifier = "LLM_RESPONSE_UNKNOWN_IDENTIFIER"
  val UnknownCitedField = "LLM_RESPONSE_UNKNOWN_CITED_FIELD"
  val NoCitedField = "LLM_RESPONSE_NO_CITED_FIELD"
  val UnknownReasonCode = "LLM_RESPONSE_UNKNOWN_REASON_CODE"
  val NoReasonCode = "LLM_RESPONSE_NO_REASON_CODE"
  val TooManyItems = "LLM_RESPONSE_TOO_MANY_ITEMS"
  val DuplicateItem = "LLM_RESPONSE_DUPLICATE_ITEM"

  final private class DuplicateKey extends RuntimeException("duplicate member")

  /** Builds a uJson value but fails on a repeated member name of the top-level object. */
  final private class TopLevelNoDuplicates
      extends Visitor.Delegate[ujson.Value, ujson.Value](ujson.Value) {
    override def visitObject(
        length: Int,
        jsonableKeys: Boolean,
        index: Int
    ): ObjVisitor[ujson.Value, ujson.Value] = {
      val inner = ujson.Value.visitObject(length, jsonableKeys, index)
      new ObjVisitor[ujson.Value, ujson.Value] {
        private val seen = mutable.HashSet.empty[String]
        def visitKey(index: Int): Visitor[?, ?] = inner.visitKey(index)
        def visitKeyValue(v: Any): Unit = {
          if (!seen.add(v.toString)) throw new DuplicateKey
          inner.visitKeyValue(v)
        }
        def subVisitor: Visitor[?, ?] = inner.subVisitor
        def visitValue(v: ujson.Value, index: Int): Unit = inner.visitValue(v, index)
        def visitEnd(index: Int): ujson.Value = inner.visitEnd(index)
      }
    }
  }

  def parse(
      text: String,
      request: AdjudicationRequest,
      config: AdjudicationConfig
  ): Either[Vector[String], LlmVerdict] =
    if (text == null) Left(Vector(NotJson))
    else if (text.length > config.maxResponseChars) Left(Vector(TooLong))
    else
      Try(ujson.Readable.fromString(text.trim).transform(new TopLevelNoDuplicates)) match {
        case Failure(_: DuplicateKey) => Left(Vector(DuplicateMember))
        case Failure(_)               => Left(Vector(NotJson))
        case Success(obj: ujson.Obj)  => members(obj.value.toMap, request, config)
        case Success(_)               => Left(Vector(NotObject))
      }

  private def members(
      m: Map[String, ujson.Value],
      request: AdjudicationRequest,
      config: AdjudicationConfig
  ): Either[Vector[String], LlmVerdict] = {
    val errors = mutable.LinkedHashSet.empty[String]
    if (m.keySet.exists(k => !Members.contains(k))) errors += UnknownMember
    if (Members.exists(k => !m.contains(k))) errors += MissingMember

    def string(k: String): Option[String] = m.get(k).flatMap {
      case ujson.Str(s) => Some(s)
      case _            => errors += WrongType; None
    }
    def strings(k: String, max: Int): Option[Vector[String]] = m.get(k).flatMap {
      case ujson.Arr(items) =>
        val out = items.toVector.collect { case ujson.Str(s) => s }
        if (out.size != items.size) { errors += WrongType; None }
        else {
          if (out.size > max) errors += TooManyItems
          if (out.distinct.size != out.size) errors += DuplicateItem
          Some(out)
        }
      case _ => errors += WrongType; None
    }

    val schema = string("schemaVersion")
    schema.foreach(s => if (s != SchemaVersion) errors += WrongSchemaVersion)
    val ids = m.get("candidateIds").flatMap {
      case ujson.Arr(items) =>
        val out = items.toVector.collect { case ujson.Str(s) => s }
        if (out.size != items.size) { errors += WrongType; None }
        else Some(out)
      case _ => errors += WrongType; None
    }
    ids.foreach(v => if (v != request.candidateIds) errors += UnknownCandidateId)
    val outcome = string("outcome").flatMap { s =>
      val o = LlmOutcome.fromWire(s)
      if (o.isEmpty) errors += UnknownOutcome
      o
    }
    val confidence = m.get("confidence").flatMap {
      case ujson.Num(d) =>
        if (d.isNaN || d.isInfinite || d < 0.0 || d > 1.0) { errors += ConfidenceOutOfRange; None }
        else Some(d)
      case _ => errors += WrongType; None
    }
    val names = request.fieldNames.toSet
    val cited = strings("citedFields", config.maxCitedFields)
    cited.foreach { v =>
      if (v.exists(f => !names.contains(f))) errors += UnknownCitedField
      if (v.isEmpty && outcome.exists(_ != LlmOutcome.Abstain)) errors += NoCitedField
    }
    val known = request.identifiers.toSet
    val citedIds = strings("citedIdentifiers", config.maxCitedIdentifiers)
    citedIds.foreach(v => if (v.exists(i => !known.contains(i))) errors += UnknownIdentifier)
    val reasons = strings("reasonCodes", config.maxReasonCodes)
    reasons.foreach { v =>
      if (v.isEmpty) errors += NoReasonCode
      if (v.exists(r => !ReasonCodes.contains(r))) errors += UnknownReasonCode
    }
    val result = for {
      i <- ids
      o <- outcome
      c <- confidence
      f <- cited
      ci <- citedIds
      r <- reasons
    } yield LlmVerdict(o, c, i, f, ci, r)
    result match {
      case Some(v) if errors.isEmpty => Right(v)
      case _ => Left(if (errors.isEmpty) Vector(WrongType) else errors.toVector)
    }
  }
}
