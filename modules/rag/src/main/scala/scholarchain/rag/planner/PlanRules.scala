package scholarchain.rag.planner

import java.util.regex.{Matcher, Pattern}

import scala.collection.mutable

import scholarchain.core.{CollaborationMetric, QueryIntent, TimeWindow}

/** A deterministic extraction: the proposal and notes on what the rules could not decide. */
final case class RulesExtraction(proposal: PlanProposal, notes: Vector[String])

/**
 * Deterministic planner rules `plan-rules-v1`: the fallback used when the model gives no valid
 * proposal within the retry bound, and the behavior of the fake planner model. Pure, no model.
 *
 * The rules read fixed English cue phrases. They never interpret the question as code, and a value
 * they extract still has to pass [[PlanPolicy]] (shape and grounding) like a model's.
 *
 *   - Windows: `YYYY-YYYY` (also with `–`, `to`, `through`, `until`, `and`) and single years
 *     (`YYYY-YYYY` of one year), years 1900 to 2099, in order of appearance. Two or more windows
 *     make a TEMPORAL_COMPARISON; one is the filter window. A temporal cue ("over time", "changed",
 *     "trend", ...) with no window asks for TEMPORAL_COMPARISON over all analysis windows.
 *   - Names: double-quoted spans not preceded by a topic, venue, or institution cue, and runs of 2
 *     to 5 capitalized tokens (optional lowercase particle, optional four-digit dblp homonym
 *     number) after a name cue (`between X and Y`, `from X to Y`, `coauthors of X`, `worked with
 *     X`, `X's`, ...). Leading and trailing question words are dropped; spans that overlap an
 *     institution are not names.
 *   - Institutions: capitalized runs that contain an institution word (University, Institute,
 *     College, Laboratory, School, Center, ...), optionally followed by `of ...`.
 *   - Venues: an all-caps acronym after `in`, `published in`, `papers at`, `venue`, ..., or a
 *     quoted span after a venue cue.
 *   - Topics: up to 6 words after `about`, `working on`, `research on`, `in the area of`, ...,
 *     stopping at punctuation, a year, or a stop word; or a quoted span after a topic cue. A topic
 *     that overlaps a name is dropped.
 *   - Metrics: fixed phrases, most specific first; a matched span is not reused by a less specific
 *     phrase. "most distinct coauthors" is DISTINCT_COAUTHOR_COUNT (C_r); "strongest repeated
 *     collaboration" is WEIGHTED_DEGREE (W_r, the sum of joint publication counts); bridges are
 *     BRIDGE_SCORE.
 *   - RESEARCHER_RANKING: a ranking cue (top, rank, most, highest, strongest, ...) and exactly one
 *     metric that no other intent implies. Several such metrics leave the metric unset with the
 *     note `RULES_RANKING_METRIC_AMBIGUOUS`; the policy then refuses (no composite is invented).
 */
object PlanRules {
  val Version = "plan-rules-v1"

  private def ci(p: String): Pattern =
    Pattern.compile(p, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)

  private def found(p: Pattern, text: String): Boolean = p.matcher(text).find()

  // ---- intent cues

  private val IntentCues: Vector[(QueryIntent, Vector[Pattern])] = Vector(
    QueryIntent.ShortestPath -> Vector(
      ci("\\bshortest\\b[^?.!]*\\bpaths?\\b"),
      ci("\\bpaths?\\s+(?:between|from)\\b"),
      ci("\\bdegrees?\\s+of\\s+separation\\b"),
      ci("\\b(?:connected|linked)\\s+(?:to|with)\\b"),
      ci("\\bchain\\s+of\\s+(?:co-?authors|collaborators)\\b")
    ),
    QueryIntent.DirectCoauthors -> Vector(
      ci("\\bco-?authors?\\s+of\\b"),
      ci("\\bcollaborators?\\s+of\\b"),
      ci("\\b(?:co-?authored|collaborated|worked|published)\\s+with\\b"),
      ci("\\bdirect\\s+(?:co-?authors|collaborators)\\b"),
      ci(
        "\\bhow\\s+many\\s+(?:distinct\\s+|different\\s+|unique\\s+)?(?:co-?authors|collaborators)\\b"
      )
    ),
    QueryIntent.MaximumTeamSize -> Vector(
      ci("\\b(?:largest|biggest|maximum|max)\\s+(?:author\\s+)?team"),
      ci(
        "\\bmost\\s+(?:co-?)?authors\\s+on\\s+(?:a|one|any|a\\s+single)\\s+(?:paper|publication)\\b"
      )
    ),
    QueryIntent.ComponentLookup -> Vector(ci("\\bcomponents?\\b")),
    QueryIntent.CommunityComparison -> Vector(ci("\\bcommunit(?:y|ies)\\b")),
    QueryIntent.BridgeRanking -> Vector(
      ci("\\bbridg(?:e|es|ing)\\b"),
      ci("\\bbrokers?\\b|\\bbrokerage\\b"),
      ci("\\bbetweenness\\b"),
      ci("\\bstructural\\s+holes?\\b")
    ),
    QueryIntent.SemanticExplanation -> Vector(
      ci("\\b(?:explain|why|describe|summari[sz]e)\\b"),
      ci("\\btell\\s+me\\s+about\\b"),
      ci("\\bresearch\\s+(?:focus|interests?|areas?|topics?)\\b"),
      ci("\\bwhat\\s+(?:does|do|did)\\b[^?.!]*\\bwork\\s+on\\b")
    )
  )

  private val RankingCue = ci(
    "\\b(?:top|rank|ranks|ranking|ranked|most|highest|leading|greatest|strongest)\\b"
  )

  private val TemporalCue = ci(
    "\\b(?:over\\s+time|changed?|changes|trends?|evolv(?:e|ed|ing)|across\\s+(?:the\\s+)?(?:windows|periods))\\b"
  )

  // ---- metric phrases, most specific first

  private val MetricCues: Vector[(CollaborationMetric, Pattern)] = Vector(
    CollaborationMetric.MaximumCoauthorsOnOnePaper ->
      ci("\\b(?:largest|biggest|maximum|max)\\s+(?:author\\s+)?team(?:\\s+size)?\\b"),
    CollaborationMetric.MaximumCoauthorsOnOnePaper ->
      ci(
        "\\bmost\\s+(?:co-?)?authors\\s+on\\s+(?:a|one|any|a\\s+single)\\s+(?:paper|publication)\\b"
      ),
    CollaborationMetric.AverageCoauthorsPerPaper ->
      ci(
        "\\baverage\\s+(?:team\\s+size|number\\s+of\\s+(?:co-?)?authors|co-?authors\\s+per\\s+paper)\\b"
      ),
    CollaborationMetric.TotalCoauthorOccurrences ->
      ci("\\b(?:total\\s+)?co-?author(?:ship)?\\s+occurrences\\b"),
    CollaborationMetric.TotalCoauthorOccurrences ->
      ci("\\btotal\\s+(?:number\\s+of\\s+)?co-?authorships\\b"),
    CollaborationMetric.WeightedDegree ->
      ci("\\b(?:strongest|most)\\s+(?:repeated\\s+)?collaborations?\\b"),
    CollaborationMetric.WeightedDegree -> ci("\\brepeated\\s+collaborations?\\b"),
    CollaborationMetric.WeightedDegree -> ci("\\bcollaboration\\s+intensity\\b"),
    CollaborationMetric.WeightedDegree -> ci("\\bweighted\\s+degree\\b"),
    CollaborationMetric.DistinctCoauthorCount ->
      ci("\\b(?:distinct|different|unique)\\s+(?:co-?authors|collaborators)\\b"),
    CollaborationMetric.DistinctCoauthorCount ->
      ci("\\b(?:most|number\\s+of|how\\s+many)\\s+(?:co-?authors|collaborators)\\b"),
    CollaborationMetric.DistinctCoauthorCount -> ci("\\bcollaboration\\s+breadth\\b"),
    CollaborationMetric.PublicationCount ->
      ci("\\b(?:most|number\\s+of|how\\s+many)\\s+(?:publications|papers)\\b"),
    CollaborationMetric.PublicationCount -> ci("\\bmost\\s+(?:prolific|productive)\\b"),
    CollaborationMetric.PublicationCount -> ci("\\bpublication\\s+count\\b"),
    CollaborationMetric.Coreness -> ci("\\bcoreness\\b|\\bk-?core\\b|\\bcore\\s+number\\b"),
    CollaborationMetric.ComponentSize ->
      ci("\\b(?:largest|biggest)\\s+(?:connected\\s+)?component\\b"),
    CollaborationMetric.ComponentSize -> ci("\\bcomponent\\s+size\\b"),
    CollaborationMetric.BridgeScore ->
      ci("\\bbridg(?:e|es|ing)\\b|\\bbrokers?\\b|\\bbrokerage\\b|\\bbetweenness\\b")
  )

  // ---- windows and counts

  private val Year = "(19[0-9]{2}|20[0-9]{2})"
  private val YearRange =
    ci(s"\\b$Year\\s*(?:-|–|—|\\bto\\b|\\bthrough\\b|\\buntil\\b|\\band\\b)\\s*$Year\\b")
  private val SingleYear = Pattern.compile(s"\\b$Year\\b")
  private val TopN = ci("\\btop[ -]?([0-9]{1,6})\\b")

  // ---- text values

  private val Tok = "\\p{Lu}[\\p{L}\\p{M}'’\\-.]*"
  private val Particle = "(?:van|von|de|der|den|da|di|du|del|la|le|bin|al|dos|das)"
  private val Name = s"($Tok(?:\\s+(?:$Particle\\s+)?$Tok){1,4}(?:\\s+[0-9]{4})?)"

  private val NameCues: Vector[Pattern] = Vector(
    Pattern.compile(s"\\b(?i:between)\\s+$Name\\s+(?i:and)\\s+$Name"),
    Pattern.compile(s"\\b(?i:from)\\s+$Name\\s+(?i:to)\\s+$Name"),
    Pattern.compile(s"\\b(?i:compare)\\s+$Name\\s+(?i:and|with|to)\\s+$Name"),
    Pattern.compile(
      s"$Name\\s+(?i:connected|linked|related)\\s+(?i:to|with)\\s+$Name"
    ),
    Pattern.compile(
      s"\\b(?i:co-?authors?|collaborators?|co-?authored\\s+with|collaborated\\s+with|worked\\s+with|" +
        s"published\\s+with|of|for|does|did|has|have|is|was|about|by)\\s+$Name"
    ),
    Pattern.compile(s"$Name(?:'s|’s)"),
    Pattern.compile(s"$Name\\s+(?i:and|or|versus|vs\\.?)\\s+$Name")
  )

  private val StopWords: Set[String] = Set(
    "who",
    "which",
    "what",
    "how",
    "where",
    "when",
    "why",
    "the",
    "a",
    "an",
    "is",
    "are",
    "was",
    "were",
    "did",
    "do",
    "does",
    "has",
    "have",
    "show",
    "list",
    "find",
    "give",
    "tell",
    "compare",
    "rank",
    "explain",
    "describe",
    "and",
    "or",
    "of",
    "in",
    "at",
    "on",
    "to",
    "for",
    "from",
    "with",
    "between",
    "by",
    "top",
    "most",
    "researcher",
    "researchers",
    "author",
    "authors",
    "coauthors",
    "collaborators",
    "community",
    "communities",
    "bridge",
    "bridges",
    "paper",
    "papers",
    "please",
    "ignore",
    "match",
    "return",
    "delete",
    "create",
    "merge",
    "call",
    "system",
    "user",
    "assistant"
  )

  private val InstitutionWords =
    "(?:University|Universität|Université|Universidad|Università|Universiteit|Institute|Institut|" +
      "College|Laboratory|Laboratories|Lab|Labs|School|Center|Centre|Academy|Polytechnic|Hospital)"
  private val Institution = Pattern.compile(
    s"((?:$Tok\\s+){0,4}$InstitutionWords(?![\\p{L}])(?:\\s+(?:of|for|at|de|and)\\s+$Tok(?:\\s+$Tok){0,3})?)"
  )

  private val Acronym = "(\\p{Lu}[\\p{Lu}\\p{N}&\\-]{1,15})(?![\\p{L}\\p{N}])"
  private val VenueCue = Pattern.compile(
    "\\b(?i:published\\s+in|appeared\\s+in|papers\\s+in|papers\\s+at|publications\\s+in|" +
      s"publications\\s+at|venue|conference|journal|in)\\s+$Acronym"
  )

  private val TopicCue = ci(
    "\\b(?:about|on\\s+the\\s+topic\\s+of|in\\s+the\\s+(?:area|field)\\s+of|working\\s+on|works\\s+on|" +
      "work\\s+on|research\\s+on|papers\\s+on|publications\\s+on|related\\s+to|focused\\s+on|" +
      "speciali[sz](?:e|es|ing)\\s+in|topic)\\s+"
  )
  private val TopicStop: Set[String] = Set(
    "in",
    "at",
    "from",
    "between",
    "during",
    "since",
    "with",
    "for",
    "by",
    "who",
    "which",
    "that",
    "published",
    "and",
    "or",
    "than",
    "to",
    "the",
    "researchers",
    "researcher",
    "papers",
    "have",
    "has",
    "had",
    "is",
    "are",
    "was",
    "were",
    "do",
    "does",
    "did"
  )
  private val MaxTopicWords = 6

  private val Quoted = Pattern.compile("[\"“]([^\"“”]{1,200})[\"”]")
  private val QuoteTopicCue = ci("(?:topic|about|on|field|area|subject)\\s*$")
  private val QuoteVenueCue = ci("(?:venue|conference|journal|published\\s+in|in)\\s*$")
  private val QuoteInstitutionCue = ci("(?:institution|affiliated\\s+with|at|from)\\s*$")

  final private case class Span(start: Int, end: Int, text: String) {
    def overlaps(o: Span): Boolean = start < o.end && o.start < end
  }

  private def spans(m: Matcher, groups: Vector[Int]): Vector[Span] = {
    val out = Vector.newBuilder[Span]
    while (m.find())
      groups.foreach { g =>
        if (g <= m.groupCount() && m.group(g) != null) out += Span(m.start(g), m.end(g), m.group(g))
      }
    out.result()
  }

  /** Drops leading and trailing stop words of a capitalized run (offsets kept). */
  private def trimStop(s: Span): Option[Span] = {
    val words = s.text.split("\\s+").toVector
    val lead = words.takeWhile(w => StopWords.contains(w.toLowerCase(java.util.Locale.ROOT)))
    val rest = words.drop(lead.size)
    val trail =
      rest.reverse.takeWhile(w => StopWords.contains(w.toLowerCase(java.util.Locale.ROOT)))
    val kept = rest.dropRight(trail.size) match {
      case ws if ws.nonEmpty =>
        val last = ws.last
        val noPossessive =
          if (last.endsWith("'s") || last.endsWith("’s")) last.dropRight(2) else last
        val noStop =
          if (noPossessive.length > 2 && noPossessive.endsWith(".")) noPossessive.dropRight(1)
          else noPossessive
        ws.dropRight(1) :+ noStop
      case ws => ws
    }
    if (kept.isEmpty || kept.last.isEmpty) None
    else {
      val text = kept.mkString(" ")
      val offset = s.text.indexOf(kept.head)
      Some(Span(s.start + offset, s.start + offset + text.length, text))
    }
  }

  private def capitalizedTokens(text: String): Int =
    text.split("\\s+").count(w => w.nonEmpty && Character.isUpperCase(w.codePointAt(0)))

  /** The requested result count of a `top N` question, when the question has one. */
  def requestedCount(question: String): Option[Int] = {
    val m = TopN.matcher(Option(question).getOrElse(""))
    if (m.find()) m.group(1).toIntOption.filter(_ >= 1) else None
  }

  def windows(question: String): Vector[TimeWindow] = {
    val used = mutable.ArrayBuffer.empty[(Int, Int)]
    val found = mutable.ArrayBuffer.empty[(Int, TimeWindow)]
    val r = YearRange.matcher(question)
    while (r.find()) {
      found += r.start() -> TimeWindow(r.group(1).toInt, r.group(2).toInt)
      used += r.start() -> r.end()
    }
    val y = SingleYear.matcher(question)
    while (y.find())
      if (!used.exists { case (a, b) => y.start() >= a && y.start() < b }) {
        val v = y.group(1).toInt
        found += y.start() -> TimeWindow(v, v)
      }
    found.sortBy(_._1).map(_._2).toVector.distinct
  }

  def extract(question: String): RulesExtraction = {
    val q = Option(question).getOrElse("")
    val notes = Vector.newBuilder[String]

    // institutions first: their spans are never names
    val institutionSpans =
      spans(Institution.matcher(q), Vector(1))
        .flatMap(trimStop)
        .filter(s => capitalizedTokens(s.text) >= 1)

    // quoted spans, classified by the cue before them
    val quoted = spans(Quoted.matcher(q), Vector(1))
    val quotedNames = Vector.newBuilder[Span]
    val quotedTopics = Vector.newBuilder[Span]
    val quotedVenues = Vector.newBuilder[Span]
    val quotedInstitutions = Vector.newBuilder[Span]
    quoted.foreach { s =>
      val before = q.substring(math.max(0, s.start - 1 - 30), math.max(0, s.start - 1))
      // a quoted span is proposed only when it already has the shape the policy requires; a
      // quoted name must also look like a person name (two or more capitalized tokens)
      if (found(QuoteTopicCue, before)) { if (PlanPolicy.filterShaped(s.text)) quotedTopics += s }
      else if (found(QuoteVenueCue, before)) {
        if (PlanPolicy.filterShaped(s.text)) quotedVenues += s
      } else if (found(QuoteInstitutionCue, before)) {
        if (PlanPolicy.filterShaped(s.text)) quotedInstitutions += s
      } else if (PlanPolicy.nameShaped(s.text) && capitalizedTokens(s.text) >= 2) quotedNames += s
    }
    val quotedSpans = quoted

    val cuedNames = NameCues
      .flatMap(p => spans(p.matcher(q), Vector(1, 2)))
      .flatMap(trimStop)
      .filter(s => capitalizedTokens(s.text) >= 2)
      .filterNot(s => institutionSpans.exists(_.overlaps(s)))
      .filterNot(s => quotedSpans.exists(_.overlaps(s)))
    val nameSpans = (quotedNames.result() ++ cuedNames)
      .sortBy(_.start)
      .foldLeft(Vector.empty[Span])((acc, s) => if (acc.exists(_.overlaps(s))) acc else acc :+ s)

    val institutions =
      (quotedInstitutions.result() ++ institutionSpans.filterNot(s =>
        quotedSpans.exists(_.overlaps(s))
      )).sortBy(_.start).map(_.text).distinct

    val venueSpans = quotedVenues.result() ++ spans(VenueCue.matcher(q), Vector(1))
      .filterNot(s => nameSpans.exists(_.overlaps(s)) || institutionSpans.exists(_.overlaps(s)))
    val venues = venueSpans.sortBy(_.start).map(_.text).distinct

    val topicSpans = {
      val m = TopicCue.matcher(q)
      val out = Vector.newBuilder[Span]
      while (m.find()) {
        val start = m.end()
        val rest = q.substring(start)
        val words = rest.split(" ", -1).toVector
        val kept = words
          .takeWhile(w =>
            w.nonEmpty && !w.head.isDigit && w.head != '"' && w.head != '“' &&
              !TopicStop.contains(w.toLowerCase(java.util.Locale.ROOT))
          )
          .take(MaxTopicWords)
        // stop at the first word that ends with punctuation (keep the word without it)
        val upTo = kept.indexWhere(w => "?.,;:!".contains(w.last))
        val chosen =
          if (upTo >= 0) kept.take(upTo) :+ kept(upTo).dropRight(1) else kept
        val text = chosen.filter(_.nonEmpty).mkString(" ")
        if (text.nonEmpty) out += Span(start, start + text.length, text)
      }
      quotedTopics.result() ++ out.result()
    }
    val topics = topicSpans
      .filterNot(s => nameSpans.exists(_.overlaps(s)) || institutionSpans.exists(_.overlaps(s)))
      .filterNot(s => venueSpans.exists(_.overlaps(s)))
      .sortBy(_.start)
      .map(_.text)
      .distinct

    // metrics: most specific phrase first; a matched span is blanked for the rest
    val blanked = new StringBuilder(q)
    val metrics = mutable.LinkedHashSet.empty[CollaborationMetric]
    MetricCues.foreach { case (metric, p) =>
      val m = p.matcher(blanked.toString)
      while (m.find()) {
        metrics += metric
        (m.start() until m.end()).foreach(i => blanked.setCharAt(i, ' '))
      }
    }

    val ws = windows(q)
    val intents = mutable.LinkedHashSet.empty[QueryIntent]
    IntentCues.foreach { case (intent, ps) => if (ps.exists(found(_, q))) intents += intent }
    if (ws.size >= 2 || found(TemporalCue, q)) intents += QueryIntent.TemporalComparison
    if (topics.nonEmpty) intents += QueryIntent.TopicFilter
    if (institutions.nonEmpty) intents += QueryIntent.InstitutionFilter

    val implied = intents.toVector.flatMap(PlanPolicy.ImpliedMetric.get).toSet
    val rankable = metrics.toVector.filterNot(implied.contains)
    val rankingMetric =
      if (!found(RankingCue, q)) None
      else if (rankable.size == 1) {
        intents += QueryIntent.ResearcherRanking
        rankable.headOption
      } else if (rankable.size > 1) {
        intents += QueryIntent.ResearcherRanking
        notes += "RULES_RANKING_METRIC_AMBIGUOUS"
        None
      } else if (intents.isEmpty) {
        intents += QueryIntent.ResearcherRanking
        None
      } else None

    val bridgeMetric =
      if (intents.contains(QueryIntent.BridgeRanking) && rankingMetric.isEmpty)
        Some(CollaborationMetric.BridgeScore)
      else rankingMetric

    if (intents.isEmpty) notes += "RULES_NO_SUPPORTED_INTENT"

    // a temporal question compares its windows (one window then fails the policy's two-window
    // rule; none means every analysis window); any other question has at most one filter window
    val temporal = intents.contains(QueryIntent.TemporalComparison)
    val orderedIntents = QueryIntent.values.filter(intents.contains)
    RulesExtraction(
      PlanProposal(
        orderedIntents,
        nameSpans.map(_.text).distinct,
        if (temporal) None else ws.headOption,
        if (temporal) ws else Vector.empty,
        topics,
        venues,
        institutions,
        bridgeMetric
      ),
      notes.result()
    )
  }
}
