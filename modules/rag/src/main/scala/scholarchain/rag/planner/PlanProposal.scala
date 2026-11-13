package scholarchain.rag.planner

import scala.collection.mutable

import scholarchain.core.{CollaborationMetric, QueryIntent, TimeWindow}
import scholarchain.rag.agents.PlannerSettings
import scholarchain.rag.llm.StrictJson

/**
 * What a planner (the model, or the deterministic rules) proposes for one question: the question
 * classes and the extracted values. It never contains operations, templates, query text, limits, or
 * cloud operations: those are derived only by [[PlanAllowlist]] from the intents.
 *
 * Every string is untrusted text that must occur in the question ([[PlanPolicy]] checks this).
 */
final case class PlanProposal(
    intents: Vector[QueryIntent],
    researcherNames: Vector[String],
    window: Option[TimeWindow],
    comparisonWindows: Vector[TimeWindow],
    topics: Vector[String],
    venues: Vector[String],
    institutions: Vector[String],
    rankingMetric: Option[CollaborationMetric]
)

/**
 * The strict model response schema `query-plan-proposal-v1`
 * (`prompts/schemas/query-plan-proposal-v1.schema.json`).
 *
 * The response, after leading and trailing whitespace, must be exactly one JSON object with exactly
 * these members (none missing, none other, none repeated at any depth):
 *
 * | Member              | Type                            | Rule                                      |
 * |:--------------------|:--------------------------------|:------------------------------------------|
 * | `schemaVersion`     | string                          | `query-plan-proposal-v1`                  |
 * | `intents`           | array of strings                | 1 to `max-intents`, distinct, QueryIntent |
 * | `researcherNames`   | array of strings                | 0 to `max-names`, distinct, non-empty     |
 * | `window`            | null or `{startYear, endYear}`  | integers, start <= end                    |
 * | `comparisonWindows` | array of `{startYear, endYear}` | 0 to `max-comparison-windows`, distinct   |
 * | `topics`            | array of strings                | 0 to `max-filter-values`, distinct        |
 * | `venues`            | array of strings                | 0 to `max-filter-values`, distinct        |
 * | `institutions`      | array of strings                | 0 to `max-filter-values`, distinct        |
 * | `rankingMetric`     | null or string                  | a researcher-level CollaborationMetric    |
 *
 * Anything else gives `Left` with `PROPOSAL_*` (or `RESPONSE_*`) codes. The policy checks (text
 * grounding, shapes, intent requirements) are [[PlanPolicy]]'s.
 */
object PlanProposal {
  val SchemaVersion = "query-plan-proposal-v1"

  val Members: Vector[String] = Vector(
    "schemaVersion",
    "intents",
    "researcherNames",
    "window",
    "comparisonWindows",
    "topics",
    "venues",
    "institutions",
    "rankingMetric"
  )

  val WindowMembers: Vector[String] = Vector("startYear", "endYear")

  /**
   * The metrics `rankingMetric` may name: the researcher-level ones (the schema's enum). A plan
   * ranks researchers, so a community-level measure is never a ranking metric.
   */
  val RankableMetrics: Vector[CollaborationMetric] = CollaborationMetric.researcherLevel

  val UnknownMember = "PROPOSAL_UNKNOWN_MEMBER"
  val MissingMember = "PROPOSAL_MISSING_MEMBER"
  val WrongType = "PROPOSAL_WRONG_TYPE"
  val WrongSchemaVersion = "PROPOSAL_WRONG_SCHEMA_VERSION"
  val UnknownIntent = "PROPOSAL_UNKNOWN_INTENT"
  val UnknownMetric = "PROPOSAL_UNKNOWN_METRIC"
  val NoIntent = "PROPOSAL_NO_INTENT"
  val TooManyItems = "PROPOSAL_TOO_MANY_ITEMS"
  val DuplicateItem = "PROPOSAL_DUPLICATE_ITEM"
  val EmptyText = "PROPOSAL_EMPTY_TEXT"
  val InvalidWindow = "PROPOSAL_INVALID_WINDOW"

  /** Years a window may name (four-digit years). */
  val MinYear = 1000
  val MaxYear = 9999

  def parse(text: String, s: PlannerSettings): Either[Vector[String], PlanProposal] =
    StrictJson.obj(text, s.maxResponseChars) match {
      case Left(p)        => Left(Vector(p.code))
      case Right(members) => fromMembers(members.toMap, s)
    }

  private def fromMembers(
      m: Map[String, ujson.Value],
      s: PlannerSettings
  ): Either[Vector[String], PlanProposal] = {
    val errors = mutable.LinkedHashSet.empty[String]
    if (m.keySet.exists(k => !Members.contains(k))) errors += UnknownMember
    if (Members.exists(k => !m.contains(k))) errors += MissingMember

    def strings(k: String, max: Int): Vector[String] = m.get (k) match {
      case Some (ujson.Arr (items)) =>
      val out = items.toVector.collect { case ujson.Str (v) => v }
      if (out.size != items.size) { errors += WrongType; Vector.empty } else {
        if (out.size > max) errors += TooManyItems
        if (out.distinct.size != out.size) errors += DuplicateItem
        if (out.exists (_.trim.isEmpty)) errors += EmptyText
        out
      }
      case Some (_) =>
      errors += WrongType; Vector.empty
      case None => Vector.empty
    }

    def year(v: ujson.Value): Option[Int] = v match {
      case ujson.Num(d) if d.isWhole && d >= MinYear && d <= MaxYear => Some(d.toInt)
      case ujson.Num(_) => errors += InvalidWindow; None
      case _            => errors += WrongType; None
    }

    def window(v: ujson.Value): Option[TimeWindow] = v match {
      case ujson.Obj (w) =>
      if (w.keySet.exists(k => !WindowMembers.contains(k))) errors += UnknownMember
      if (WindowMembers.exists(k => !w.contains(k))) errors += MissingMember
      for {
        a <- w.get ("startYear").flatMap (year)
        b <- w.get ("endYear").flatMap (year)
        tw = TimeWindow (a, b)
        ok <- if (tw.isValid) Some (tw)
        else { errors += InvalidWindow; None }
      } yield ok
      case _ =>
      errors += WrongType; None
    }

    m.get("schemaVersion") match {
      case Some(ujson.Str(v)) => if (v != SchemaVersion) errors += WrongSchemaVersion
      case Some(_)            => errors += WrongType
      case None               => ()
    }
    val intentTokens = strings("intents", s.maxIntents)
    val intents = intentTokens.flatMap { t =>
      val i = QueryIntent.fromWire(t)
      if (i.isEmpty) errors += UnknownIntent
      i
    }
    if (m.contains("intents") && intentTokens.isEmpty) errors += NoIntent
    val names = strings("researcherNames", s.maxNames)
    val win = m.get("window") match {
      case Some(ujson.Null) | None => None
      case Some(v)                 => window(v)
    }
    val comparison = m.get("comparisonWindows") match {
      case Some(ujson.Arr(items)) =>
        if (items.size > s.maxComparisonWindows) errors += TooManyItems
        val ws = items.toVector.flatMap(window)
        if (ws.distinct.size != ws.size) errors += DuplicateItem
        ws
      case Some(_) => errors += WrongType; Vector.empty
      case None    => Vector.empty
    }
    val topics = strings("topics", s.maxFilterValues)
    val venues = strings("venues", s.maxFilterValues)
    val institutions = strings("institutions", s.maxFilterValues)
    val metric = m.get("rankingMetric") match {
      case Some(ujson.Null) | None => None
      case Some(ujson.Str(t))      =>
        // Only researcher-level metrics rank researchers: a community-level token (for example
        // COMMUNITY_SIZE) is outside the schema's enum and is as unknown here as any other token.
        val x = CollaborationMetric.fromWire(t).filter(RankableMetrics.contains)
        if (x.isEmpty) errors += UnknownMetric
        x
      case Some(_) => errors += WrongType; None
    }
    if (errors.nonEmpty) Left(errors.toVector)
    else
      Right(PlanProposal(intents, names, win, comparison, topics, venues, institutions, metric))
  }

  private def windowJson(w: TimeWindow): ujson.Obj =
    ujson.Obj("startYear" -> w.startYear, "endYear" -> w.endYear)

  /** The schema-conformant JSON of a proposal (used by the deterministic fake model). */
  def toJson(p: PlanProposal): ujson.Obj = {
    def arr(v: Vector[String]) = ujson.Arr.from(v.map(ujson.Str(_)))
    ujson.Obj(
      "schemaVersion" -> SchemaVersion,
      "intents" -> ujson.Arr.from(p.intents.map(i => ujson.Str(i.wire))),
      "researcherNames" -> arr(p.researcherNames),
      "window" -> p.window.fold[ujson.Value](ujson.Null)(windowJson),
      "comparisonWindows" -> ujson.Arr.from(p.comparisonWindows.map(windowJson)),
      "topics" -> arr(p.topics),
      "venues" -> arr(p.venues),
      "institutions" -> arr(p.institutions),
      "rankingMetric" -> p.rankingMetric.fold[ujson.Value](ujson.Null)(x => ujson.Str(x.wire))
    )
  }
}
