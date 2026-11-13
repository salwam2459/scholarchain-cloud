package scholarchain.rag.planner

import scala.collection.mutable

import scholarchain.core.{CollaborationMetric, QueryIntent, TimeWindow}
import scholarchain.core.normalization.TextNormalization
import scholarchain.rag.agents.PlannerSettings

/**
 * Planner policy `plan-policy-v1`: the checks every proposal must pass, whether it came from the
 * model or from [[PlanRules]], before [[PlanAllowlist]] turns it into a plan. A failing proposal
 * gives `Left` with `POLICY_*` codes (closed vocabulary, optionally qualified by a field name or a
 * window); a passing one is returned normalized.
 *
 * Text (anti-injection and anti-fabrication):
 *
 *   - Every researcher name, topic, venue, and institution must occur in the question as a whole
 *     token sequence after folding both (core `TextNormalization.normalizeTitle`: NFKC, no marks,
 *     lowercase, non-alphanumerics as spaces). A value the model invents, or text injected into its
 *     output, does not occur and is refused (`POLICY_TEXT_NOT_IN_QUESTION:<field>`).
 *   - A name is 1 to `max-name-tokens` tokens of letters (with `'`, `’`, `.`, `-` inside), at most
 *     `max-name-chars` code points, optionally followed by a four-digit dblp homonym number, and
 *     its name key (`TextNormalization.normalizeName`) is not empty. A filter value is letters,
 *     digits, spaces, and `' ’ . , & / + -`, at most `max-filter-value-chars`. Query syntax,
 *     quotes, brackets, `$`, `;`, `:`, `=`, `<`, `>`, and backticks can never pass
 *     (`POLICY_BAD_SHAPE:<field>`).
 *
 * Windows: each must be one of the configured analysis windows (`POLICY_WINDOW_NOT_AVAILABLE:<w>`).
 * A plan has either a filter window or comparison windows, not both.
 *
 * Intent requirements:
 *
 * | Intent               | Requirement                                                                                                  |
 * |:---------------------|:-------------------------------------------------------------------------------------------------------------|
 * | DIRECT_COAUTHORS     | at least one name                                                                                            |
 * | SHORTEST_PATH        | exactly two names                                                                                            |
 * | COMPONENT_LOOKUP     | at least one name                                                                                            |
 * | COMMUNITY_COMPARISON | at least one name (membership comes from the graph, never from vectors)                                      |
 * | TOPIC_FILTER         | at least one topic; topics only with this intent                                                             |
 * | INSTITUTION_FILTER   | at least one institution; institutions only with this intent                                                 |
 * | TEMPORAL_COMPARISON  | 0 comparison windows (all analysis windows are used, if at least 2) or at least 2; names or a ranking intent |
 * | RESEARCHER_RANKING   | a ranking metric (no default: no universal ranking formula)                                                  |
 * | BRIDGE_RANKING       | ranks by BRIDGE_SCORE (the selected bridge metric)                                                           |
 *
 * Without RESEARCHER_RANKING a ranking metric is allowed only when it is the metric another intent
 * implies (BRIDGE_SCORE for BRIDGE_RANKING, MAXIMUM_COAUTHORS_ON_ONE_PAPER for MAXIMUM_TEAM_SIZE);
 * BRIDGE_RANKING alone is normalized to BRIDGE_SCORE. A ranking metric must be researcher-level
 * ([[PlanProposal.RankableMetrics]]); a community-level metric is refused
 * (`POLICY_METRIC_NOT_RANKABLE`) whichever planner proposed it.
 */
object PlanPolicy {
  val Version = "plan-policy-v1"

  private val NameToken = "[\\p{L}][\\p{L}\\p{M}'’.\\-]*"
  private val NameShape =
    s"^$NameToken(?: $NameToken)*(?: [0-9]{4})?$$".r.pattern
  private val FilterShape = "^[\\p{L}\\p{N}][\\p{L}\\p{M}\\p{N}'’.,&/+\\- ]*$".r.pattern

  /** The metric an intent implies when it ranks (no other metric may stand in for it). */
  val ImpliedMetric: Map[QueryIntent, CollaborationMetric] = Map(
    QueryIntent.BridgeRanking -> CollaborationMetric.BridgeScore,
    QueryIntent.MaximumTeamSize -> CollaborationMetric.MaximumCoauthorsOnOnePaper
  )

  /** Whitespace collapsed to single spaces and trimmed (the form a value is checked in). */
  def tidy(v: String): String = TextNormalization.collapse(Option(v).getOrElse(""))

  private def codePoints(s: String): Int = s.codePointCount(0, s.length)

  /** True when `value` occurs in `question` as a whole folded token sequence. */
  def grounded(value: String, question: String): Boolean = {
    val v = TextNormalization.normalizeTitle(Option(value).getOrElse(""))
    val q = TextNormalization.normalizeTitle(Option(question).getOrElse(""))
    v.nonEmpty && (" " + q + " ").contains(" " + v + " ")
  }

  /** The name shape alone (no length bound). */
  def nameShaped(name: String): Boolean = NameShape.matcher(tidy(name)).matches()

  /** The filter-value shape alone (no length bound). */
  def filterShaped(value: String): Boolean = FilterShape.matcher(tidy(value)).matches()

  def nameShapeOk(name: String, s: PlannerSettings): Boolean = {
    val n = tidy(name)
    val tokens = n.split(' ').count(t => t.nonEmpty && !t.forall(_.isDigit))
    n.nonEmpty && codePoints(n) <= s.maxNameChars && tokens <= s.maxNameTokens &&
    NameShape.matcher(n).matches() && TextNormalization.normalizeName(n).nonEmpty
  }

  def filterShapeOk(value: String, s: PlannerSettings): Boolean = {
    val v = tidy(value)
    v.nonEmpty && codePoints(v) <= s.maxFilterValueChars && FilterShape.matcher(v).matches()
  }

  def windowLabel(w: TimeWindow): String = s"${w.startYear}-${w.endYear}"

  def check(
      p: PlanProposal,
      question: String,
      s: PlannerSettings
  ): Either[Vector[String], PlanProposal] = {
    val errors = mutable.LinkedHashSet.empty[String]
    val intents = p.intents.distinct
    def has(i: QueryIntent) = intents.contains(i)

    if (intents.isEmpty) errors += "POLICY_NO_INTENT"
    if (intents.size > s.maxIntents) errors += "POLICY_TOO_MANY_INTENTS"

    def texts(field: String, vs: Vector[String], max: Int, shape: String => Boolean) = {
      val t = vs.map(tidy)
      if (t.size > max) errors += s"POLICY_TOO_MANY_VALUES:$field"
      if (t.distinct.size != t.size) errors += s"POLICY_DUPLICATE_VALUE:$field"
      if (t.exists(v => !shape(v))) errors += s"POLICY_BAD_SHAPE:$field"
      if (t.exists(v => !grounded(v, question))) errors += s"POLICY_TEXT_NOT_IN_QUESTION:$field"
      t
    }
    val names = texts("researcherNames", p.researcherNames, s.maxNames, nameShapeOk(_, s))
    val topics = texts("topics", p.topics, s.maxFilterValues, filterShapeOk(_, s))
    val venues = texts("venues", p.venues, s.maxFilterValues, filterShapeOk(_, s))
    val institutions =
      texts("institutions", p.institutions, s.maxFilterValues, filterShapeOk(_, s))

    val available = s.availableWindows.toSet
    (p.window.toVector ++ p.comparisonWindows).foreach { w =>
      if (!w.isValid) errors += s"POLICY_INVALID_WINDOW:${windowLabel(w)}"
      else if (!available.contains(w)) errors += s"POLICY_WINDOW_NOT_AVAILABLE:${windowLabel(w)}"
    }
    if (p.comparisonWindows.distinct.size != p.comparisonWindows.size)
      errors += "POLICY_DUPLICATE_VALUE:comparisonWindows"
    if (p.comparisonWindows.size > s.maxComparisonWindows)
      errors += "POLICY_TOO_MANY_VALUES:comparisonWindows"
    if (p.window.isDefined && p.comparisonWindows.nonEmpty)
      errors += "POLICY_WINDOW_AND_COMPARISON_WINDOWS"

    if (has(QueryIntent.DirectCoauthors) && names.isEmpty)
      errors += "POLICY_NAMES_REQUIRED:DIRECT_COAUTHORS"
    if (has(QueryIntent.ComponentLookup) && names.isEmpty)
      errors += "POLICY_NAMES_REQUIRED:COMPONENT_LOOKUP"
    if (has(QueryIntent.CommunityComparison) && names.isEmpty)
      errors += "POLICY_NAMES_REQUIRED:COMMUNITY_COMPARISON"
    if (has(QueryIntent.ShortestPath) && names.size != 2)
      errors += "POLICY_TWO_NAMES_REQUIRED:SHORTEST_PATH"
    if (has(QueryIntent.TopicFilter) != topics.nonEmpty)
      errors += "POLICY_TOPIC_FILTER_MISMATCH"
    if (has(QueryIntent.InstitutionFilter) != institutions.nonEmpty)
      errors += "POLICY_INSTITUTION_FILTER_MISMATCH"

    val temporal = has(QueryIntent.TemporalComparison)
    val comparison =
      if (!temporal) {
        if (p.comparisonWindows.nonEmpty) errors += "POLICY_COMPARISON_WINDOWS_WITHOUT_INTENT"
        p.comparisonWindows
      } else if (p.comparisonWindows.isEmpty) {
        if (s.availableWindows.size < 2) errors += "POLICY_COMPARISON_WINDOWS_UNAVAILABLE"
        s.availableWindows.take(s.maxComparisonWindows)
      } else {
        if (p.comparisonWindows.size < 2) errors += "POLICY_TWO_COMPARISON_WINDOWS_REQUIRED"
        p.comparisonWindows
      }
    if (
      temporal && names.isEmpty &&
      !has(QueryIntent.ResearcherRanking) && !has(QueryIntent.BridgeRanking)
    )
      errors += "POLICY_TEMPORAL_COMPARISON_SUBJECT_REQUIRED"

    if (p.rankingMetric.exists(m => !PlanProposal.RankableMetrics.contains(m)))
      errors += "POLICY_METRIC_NOT_RANKABLE"

    val metric =
      if (has(QueryIntent.ResearcherRanking)) {
        if (p.rankingMetric.isEmpty) errors += "POLICY_RANKING_METRIC_UNSPECIFIED"
        p.rankingMetric
      } else {
        val implied = intents.flatMap(ImpliedMetric.get)
        p.rankingMetric match {
          case Some(m) if !implied.contains(m) =>
            errors += "POLICY_METRIC_WITHOUT_RANKING_INTENT"; None
          case Some(m)                                => Some(m)
          case None if has(QueryIntent.BridgeRanking) => Some(CollaborationMetric.BridgeScore)
          case None                                   => None
        }
      }

    if (errors.nonEmpty) Left(errors.toVector)
    else
      Right(
        PlanProposal(intents, names, p.window, comparison, topics, venues, institutions, metric)
      )
  }
}
