package scholarchain.rag.answer

import scala.collection.mutable

import scholarchain.core.{CollaborationMetric, IdNamespace, MetricValue, StableId, TimeWindow}
import scholarchain.rag.agents.SynthesisSettings
import scholarchain.rag.graph.GraphEvidence
import scholarchain.rag.llm.StrictJson

/**
 * One checkable statement a claim makes, in typed form. The claim text is what a reader sees; the
 * assertions are what [[ClaimVerificationAgent]] checks against the deterministic section of the
 * evidence bundle, and every number in the text must be one an assertion states and the evidence
 * holds. Windows are canonical `YYYY-YYYY` labels. A metric `value` is a canonical decimal
 * ([[MetricValue]]) compared exactly.
 */
sealed abstract class ClaimAssertion(val kind: String)

object ClaimAssertion {

  /** A requested name resolved to this researcher, whose stored display name is `displayName`. */
  final case class Identity(researcherId: String, displayName: String)
      extends ClaimAssertion("IDENTITY")

  /** This researcher is one candidate identity of a name that did not resolve. */
  final case class IdentityCandidate(researcherId: String, displayName: String)
      extends ClaimAssertion("IDENTITY_CANDIDATE")

  /** The stored value of `metric` for `targetId` (researcher or community ID) in `window`. */
  final case class Metric(
      targetId: String,
      metric: CollaborationMetric,
      window: TimeWindow,
      value: String
  ) extends ClaimAssertion("METRIC")

  /** The researcher's stored competition rank (1 + number strictly ahead) by `metric`. */
  final case class Rank(
      researcherId: String,
      metric: CollaborationMetric,
      window: TimeWindow,
      rank: Long
  ) extends ClaimAssertion("RANK")

  /** A stored shortest path with exactly these researchers, in this order. */
  final case class Path(researcherIds: Vector[String], window: TimeWindow)
      extends ClaimAssertion("PATH")

  /** A stored coauthor edge between the two researchers (and its joint count, when stated). */
  final case class CoauthorEdge(
      researcherIds: Vector[String],
      window: TimeWindow,
      jointPublicationCount: Option[Long]
  ) extends ClaimAssertion("COAUTHOR_EDGE")

  /** The researcher's stored membership in the community labelled `communityLabel`. */
  final case class CommunityMembership(
      researcherId: String,
      communityLabel: String,
      window: TimeWindow
  ) extends ClaimAssertion("COMMUNITY_MEMBERSHIP")

  /** A stored publication record (and its stored title, when stated). */
  final case class Publication(workId: String, title: Option[String])
      extends ClaimAssertion("PUBLICATION")

  /** Members of each assertion type, after `type` (all required, no others). */
  val Members: Vector[(String, Vector[String])] = Vector(
    "IDENTITY" -> Vector("researcherId", "displayName"),
    "IDENTITY_CANDIDATE" -> Vector("researcherId", "displayName"),
    "METRIC" -> Vector("targetId", "metric", "window", "value"),
    "RANK" -> Vector("researcherId", "metric", "window", "rank"),
    "PATH" -> Vector("researcherIds", "window"),
    "COAUTHOR_EDGE" -> Vector("researcherIds", "window", "jointPublicationCount"),
    "COMMUNITY_MEMBERSHIP" -> Vector("researcherId", "communityLabel", "window"),
    "PUBLICATION" -> Vector("workId", "title")
  )

  val Kinds: Vector[String] = Members.map(_._1)
}

/** One claim of a draft. `text` and `uncertainty` are model output: untrusted until verified. */
final case class DraftClaim(
    claimId: String,
    text: String,
    evidenceIds: Vector[String],
    assertions: Vector[ClaimAssertion],
    uncertainty: Option[String]
)

/** Where a draft came from. */
sealed abstract class DraftSource(val wire: String)

object DraftSource {

  /** The synthesis model's reply, schema-valid. */
  case object Model extends DraftSource("MODEL")

  /** The deterministic abstention rule (`answer-abstention-v1`); no model call was made. */
  case object Abstention extends DraftSource("DETERMINISTIC_ABSTENTION")
}

/** A schema-valid draft answer: claims only. There is no summary and no reasoning member. */
final case class AnswerDraft(claims: Vector[DraftClaim])

/**
 * The strict model response schema `answer-draft-v1`
 * (`prompts/schemas/answer-draft-v1.schema.json`).
 *
 * The reply, after leading and trailing whitespace, must be exactly one JSON object with exactly
 * the members `schemaVersion` (`answer-draft-v1`) and `claims` (1 to `max-claims`). Each claim has
 * exactly `claimId` (a token of at most 64 characters, distinct), `text` (non-empty, at most
 * `max-claim-chars` code points), `evidenceIds` (distinct well-formed evidence IDs, at most
 * `max-citations-per-claim`), `assertions` (at most `max-assertions-per-claim`, members per
 * [[ClaimAssertion.Members]]), and `uncertainty` (null or text as long as `text` may be). No member
 * is repeated at any depth, and there is no free-text summary or reasoning member: a reply with one
 * is rejected (`DRAFT_UNKNOWN_MEMBER`) and retried within the bound.
 *
 * Well-formed evidence IDs that are not in the bundle pass the schema: the verifier, not the
 * parser, judges citations.
 */
object AnswerDraftSchema {
  val SchemaVersion = "answer-draft-v1"

  val Members: Vector[String] = Vector("schemaVersion", "claims")
  val ClaimMembers: Vector[String] =
    Vector("claimId", "text", "evidenceIds", "assertions", "uncertainty")

  val UnknownMember = "DRAFT_UNKNOWN_MEMBER"
  val MissingMember = "DRAFT_MISSING_MEMBER"
  val WrongType = "DRAFT_WRONG_TYPE"
  val WrongSchemaVersion = "DRAFT_WRONG_SCHEMA_VERSION"
  val NoClaims = "DRAFT_NO_CLAIMS"
  val TooManyClaims = "DRAFT_TOO_MANY_CLAIMS"
  val InvalidClaimId = "DRAFT_INVALID_CLAIM_ID"
  val DuplicateClaimId = "DRAFT_DUPLICATE_CLAIM_ID"
  val EmptyText = "DRAFT_EMPTY_TEXT"
  val TextTooLong = "DRAFT_TEXT_TOO_LONG"
  val TooManyCitations = "DRAFT_TOO_MANY_CITATIONS"
  val DuplicateCitation = "DRAFT_DUPLICATE_CITATION"
  val MalformedEvidenceId = "DRAFT_MALFORMED_EVIDENCE_ID"
  val TooManyAssertions = "DRAFT_TOO_MANY_ASSERTIONS"
  val UnknownAssertion = "DRAFT_UNKNOWN_ASSERTION"
  val UnknownMetric = "DRAFT_UNKNOWN_METRIC"
  val InvalidWindow = "DRAFT_INVALID_WINDOW"
  val InvalidValue = "DRAFT_INVALID_VALUE"
  val MalformedId = "DRAFT_MALFORMED_ID"

  private val ClaimIdShape = "[A-Za-z0-9][A-Za-z0-9._-]{0,63}".r.pattern

  def isClaimId(s: String): Boolean = s != null && ClaimIdShape.matcher(s).matches()

  private def cps(s: String): Int = s.codePointCount(0, s.length)

  def parse(text: String, s: SynthesisSettings): Either[Vector[String], AnswerDraft] =
    StrictJson.obj(text, s.maxResponseChars) match {
      case Left(p)        => Left(Vector(p.code))
      case Right(members) => fromMembers(members.toMap, s)
    }

  private def fromMembers(
      m: Map[String, ujson.Value],
      s: SynthesisSettings
  ): Either[Vector[String], AnswerDraft] = {
    val errors = mutable.LinkedHashSet.empty[String]
    def exact(obj: collection.Map[String, ujson.Value], members: Vector[String]): Unit = {
      if (obj.keySet.exists(k => !members.contains(k))) errors += UnknownMember
      if (members.exists(k => !obj.contains(k))) errors += MissingMember
    }
    exact(m, Members)
    m.get("schemaVersion") match {
      case Some(ujson.Str(v)) => if (v != SchemaVersion) errors += WrongSchemaVersion
      case Some(_)            => errors += WrongType
      case None               => ()
    }

    def str(v: Option[ujson.Value]): Option[String] = v match {
      case Some(ujson.Str(x)) => Some(x)
      case Some(_)            => errors += WrongType; None
      case None               => None
    }
    def window(v: Option[ujson.Value]): Option[TimeWindow] =
      str(v).flatMap { label =>
        GraphEvidence.window(label) match {
          case Right(w) => Some(w)
          case Left(_)  => errors += InvalidWindow; None
        }
      }
    def metric(v: Option[ujson.Value]): Option[CollaborationMetric] =
      str(v).flatMap { t =>
        val x = CollaborationMetric.fromWire(t)
        if (x.isEmpty) errors += UnknownMetric
        x
      }
    def id(v: Option[ujson.Value], namespaces: Vector[String]): Option[String] =
      str(v).flatMap { x =>
        if (StableId.isWellFormed(x, namespaces)) Some(x) else { errors += MalformedId; None }
      }
    def ids(v: Option[ujson.Value], namespaces: Vector[String]): Option[Vector[String]] =
      v match {
        case Some(ujson.Arr(items)) =>
          val out = items.toVector.flatMap(i => id(Some(i), namespaces))
          if (out.size != items.size) None else Some(out)
        case Some(_) => errors += WrongType; None
        case None    => None
      }
    def count(v: Option[ujson.Value]): Option[Long] = v match {
      case Some(ujson.Num(d)) if d.isWhole && d >= 0 && d <= 9.0e15 => Some(d.toLong)
      case Some(ujson.Num(_))                                       => errors += InvalidValue; None
      case Some(_)                                                  => errors += WrongType; None
      case None                                                     => None
    }
    def boundedText(v: String): String = {
      if (v.trim.isEmpty) errors += EmptyText
      if (cps(v) > s.maxClaimChars) errors += TextTooLong
      v
    }

    val researchers = IdNamespace.researcherNamespaces

    def assertion(v: ujson.Value): Option[ClaimAssertion] = v match {
      case ujson.Obj(a) =>
        a.get("type") match {
          case Some(ujson.Str(kind)) =>
            ClaimAssertion.Members.find(_._1 == kind) match {
              case None => errors += UnknownAssertion; None
              case Some((_, ms)) =>
                exact(a, "type" +: ms)
                kind match {
                  case "IDENTITY" =>
                    for {
                      r <- id(a.get("researcherId"), researchers)
                      n <- str(a.get("displayName")).map(boundedText)
                    } yield ClaimAssertion.Identity(r, n)
                  case "IDENTITY_CANDIDATE" =>
                    for {
                      r <- id(a.get("researcherId"), researchers)
                      n <- str(a.get("displayName")).map(boundedText)
                    } yield ClaimAssertion.IdentityCandidate(r, n)
                  case "METRIC" =>
                    for {
                      t <- id(a.get("targetId"), researchers :+ IdNamespace.Community)
                      x <- metric(a.get("metric"))
                      w <- window(a.get("window"))
                      value <- str(a.get("value")).flatMap { vv =>
                        if (MetricValue.isCanonical(vv)) Some(vv)
                        else { errors += InvalidValue; None }
                      }
                    } yield ClaimAssertion.Metric(t, x, w, value)
                  case "RANK" =>
                    for {
                      r <- id(a.get("researcherId"), researchers)
                      x <- metric(a.get("metric"))
                      w <- window(a.get("window"))
                      n <- count(a.get("rank"))
                      ok <- if (n >= 1) Some(n) else { errors += InvalidValue; None }
                    } yield ClaimAssertion.Rank(r, x, w, ok)
                  case "PATH" =>
                    for {
                      rs <- ids(a.get("researcherIds"), researchers)
                      ok <-
                        if (rs.size >= 2 && rs.distinct.size == rs.size) Some(rs)
                        else { errors += InvalidValue; None }
                      w <- window(a.get("window"))
                    } yield ClaimAssertion.Path(ok, w)
                  case "COAUTHOR_EDGE" =>
                    for {
                      rs <- ids(a.get("researcherIds"), researchers)
                      ok <-
                        if (rs.size == 2 && rs.distinct.size == 2) Some(rs)
                        else { errors += InvalidValue; None }
                      w <- window(a.get("window"))
                      joint <- a.get("jointPublicationCount") match {
                        case Some(ujson.Null) => Some(None)
                        case other            => count(other).map(Some(_))
                      }
                    } yield ClaimAssertion.CoauthorEdge(ok, w, joint)
                  case "COMMUNITY_MEMBERSHIP" =>
                    for {
                      r <- id(a.get("researcherId"), researchers)
                      label <- str(a.get("communityLabel")).map(boundedText)
                      w <- window(a.get("window"))
                    } yield ClaimAssertion.CommunityMembership(r, label, w)
                  case "PUBLICATION" =>
                    for {
                      wk <- id(a.get("workId"), Vector(IdNamespace.Work))
                      title <- a.get("title") match {
                        case Some(ujson.Null) => Some(None)
                        case other            => str(other).map(t => Some(boundedText(t)))
                      }
                    } yield ClaimAssertion.Publication(wk, title)
                }
            }
          case Some(_) => errors += WrongType; None
          case None    => errors += MissingMember; None
        }
      case _ => errors += WrongType; None
    }

    def claim(v: ujson.Value): Option[DraftClaim] = v match {
      case ujson.Obj(c) =>
        exact(c, ClaimMembers)
        val claimId = str(c.get("claimId")).flatMap { x =>
          if (isClaimId(x)) Some(x) else { errors += InvalidClaimId; None }
        }
        val text = str(c.get("text")).map(boundedText)
        val evidence = c.get("evidenceIds") match {
          case Some(ujson.Arr(items)) =>
            val out = items.toVector.flatMap {
              case ujson.Str(x) if StableId.isWellFormed(x, Vector(IdNamespace.Evidence)) =>
                Some(x)
              case ujson.Str(_) => errors += MalformedEvidenceId; None
              case _            => errors += WrongType; None
            }
            if (out.size > s.maxCitationsPerClaim) errors += TooManyCitations
            if (out.distinct.size != out.size) errors += DuplicateCitation
            Some(out)
          case Some(_) => errors += WrongType; None
          case None    => None
        }
        val assertions = c.get("assertions") match {
          case Some(ujson.Arr(items)) =>
            if (items.size > s.maxAssertionsPerClaim) errors += TooManyAssertions
            val out = items.toVector.flatMap(assertion)
            if (out.size != items.size) None else Some(out)
          case Some(_) => errors += WrongType; None
          case None    => None
        }
        val uncertainty = c.get("uncertainty") match {
          case Some(ujson.Null) | None => Some(None)
          case other                   => str(other).map(u => Some(boundedText(u)))
        }
        for {
          i <- claimId
          t <- text
          e <- evidence
          a <- assertions
          u <- uncertainty
        } yield DraftClaim(i, t, e, a, u)
      case _ => errors += WrongType; None
    }

    val claims = m.get("claims") match {
      case Some(ujson.Arr(items)) =>
        if (items.isEmpty) errors += NoClaims
        if (items.size > s.maxClaims) errors += TooManyClaims
        val out = items.toVector.flatMap(claim)
        if (out.map(_.claimId).distinct.size != out.size) errors += DuplicateClaimId
        out
      case Some(_) => errors += WrongType; Vector.empty
      case None    => Vector.empty
    }
    if (errors.nonEmpty) Left(errors.toVector) else Right(AnswerDraft(claims))
  }

  // ---- writing (the deterministic fake model and the abstention rule use the same form)

  def assertionJson(a: ClaimAssertion): ujson.Obj = {
    def w(t: TimeWindow) = ujson.Str(s"${t.startYear}-${t.endYear}")
    def arr(v: Vector[String]) = ujson.Arr.from(v.map(ujson.Str(_)))
    val body: Vector[(String, ujson.Value)] = a match {
      case ClaimAssertion.Identity(r, n) =>
        Vector("researcherId" -> ujson.Str(r), "displayName" -> ujson.Str(n))
      case ClaimAssertion.IdentityCandidate(r, n) =>
        Vector("researcherId" -> ujson.Str(r), "displayName" -> ujson.Str(n))
      case ClaimAssertion.Metric(t, x, win, v) =>
        Vector(
          "targetId" -> ujson.Str(t),
          "metric" -> ujson.Str(x.wire),
          "window" -> w(win),
          "value" -> ujson.Str(v)
        )
      case ClaimAssertion.Rank(r, x, win, n) =>
        Vector(
          "researcherId" -> ujson.Str(r),
          "metric" -> ujson.Str(x.wire),
          "window" -> w(win),
          "rank" -> ujson.Num(n.toDouble)
        )
      case ClaimAssertion.Path(rs, win) => Vector("researcherIds" -> arr(rs), "window" -> w(win))
      case ClaimAssertion.CoauthorEdge(rs, win, j) =>
        Vector(
          "researcherIds" -> arr(rs),
          "window" -> w(win),
          "jointPublicationCount" -> j.fold[ujson.Value](ujson.Null)(n => ujson.Num(n.toDouble))
        )
      case ClaimAssertion.CommunityMembership(r, l, win) =>
        Vector("researcherId" -> ujson.Str(r), "communityLabel" -> ujson.Str(l), "window" -> w(win))
      case ClaimAssertion.Publication(wk, t) =>
        Vector("workId" -> ujson.Str(wk), "title" -> t.fold[ujson.Value](ujson.Null)(ujson.Str(_)))
    }
    ujson.Obj.from(("type" -> ujson.Str(a.kind)) +: body)
  }

  def claimJson(c: DraftClaim): ujson.Obj =
    ujson.Obj(
      "claimId" -> c.claimId,
      "text" -> c.text,
      "evidenceIds" -> ujson.Arr.from(c.evidenceIds.map(ujson.Str(_))),
      "assertions" -> ujson.Arr.from(c.assertions.map(assertionJson)),
      "uncertainty" -> c.uncertainty.fold[ujson.Value](ujson.Null)(ujson.Str(_))
    )

  def toJson(d: AnswerDraft): ujson.Obj =
    ujson.Obj(
      "schemaVersion" -> SchemaVersion,
      "claims" -> ujson.Arr.from(d.claims.map(claimJson))
    )
}
