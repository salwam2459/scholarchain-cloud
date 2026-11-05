package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * An inclusive year window (component; it carries no provenance of its own). Valid when
 * `startYear <= endYear`. Windows are configuration (`scholarchain.graph.windows`), never
 * hardcoded.
 */
final case class TimeWindow(startYear: Int, endYear: Int) {
  def isValid: Boolean = startYear <= endYear
  def contains(year: Int): Boolean = startYear <= year && year <= endYear
}

object TimeWindow {
  implicit val rw: ReadWriter[TimeWindow] = macroRW

  implicit val validator: Validator[TimeWindow] =
    Validator.instance[TimeWindow]((w, path) => Checks.window(path, w))

  /** Parses `YYYY-YYYY` (inclusive), rejecting a start year after the end year. */
  def parse(text: String): Either[String, TimeWindow] = {
    val m = "\\s*(-?[0-9]{1,9})\\s*-\\s*(-?[0-9]{1,9})\\s*".r.pattern.matcher(
      if (text == null) "" else text
    )
    if (!m.matches()) Left(s"not a window of the form YYYY-YYYY: $text")
    else {
      val w = TimeWindow(m.group(1).toInt, m.group(2).toInt)
      if (w.isValid) Right(w) else Left(s"window start year is after end year: $text")
    }
  }
}

/**
 * The resolved author team of one work. `memberResearcherIds` are distinct researcher IDs in author
 * order; `authorCount` is the number of author slots on the work (it can exceed the member count
 * when some mentions are unresolved).
 */
final case class PublicationTeam(
    schemaVersion: String,
    workId: String,
    year: Option[Int],
    memberResearcherIds: Vector[String],
    authorCount: Int,
    provenance: Provenance
)

object PublicationTeam {
  implicit val rw: ReadWriter[PublicationTeam] = macroRW

  implicit val validator: Validator[PublicationTeam] = Validator.instance[PublicationTeam] {
    (t, path) =>
      import Checks._
      schemaVersion(s"$path.schemaVersion", t.schemaVersion, SchemaVersions.PublicationTeam) ++
        stableId(s"$path.workId", t.workId, Vector(IdNamespace.Work)) ++
        present(s"$path.year", t.year) ++
        each(s"$path.memberResearcherIds", t.memberResearcherIds)((r, at) =>
          stableId(at, r, IdNamespace.researcherNamespaces)
        ) ++
        distinct(s"$path.memberResearcherIds", t.memberResearcherIds) ++
        atLeast(s"$path.authorCount", t.authorCount.toLong, 1L) ++
        when((t.memberResearcherIds ne null) && t.memberResearcherIds.size > t.authorCount)(
          error(
            s"$path.authorCount",
            ValidationCode.InvalidValue,
            "authorCount is smaller than the number of members"
          )
        ) ++
        provenance(s"$path.provenance", t.provenance)
  }
}

/**
 * One undirected coauthor pair induced by one work (before consolidation). The pair is in canonical
 * order (`researcherA` sorts strictly before `researcherB`); `positionA` and `positionB` are the
 * 1-based author positions of A and B on the work and move with them when the pair is reordered.
 * `teamSize` is the number of authors on the work.
 */
final case class CoauthorPairCandidate(
    schemaVersion: String,
    researcherA: String,
    researcherB: String,
    workId: String,
    year: Int,
    positionA: Int,
    positionB: Int,
    teamSize: Int,
    provenance: Provenance
)

object CoauthorPairCandidate {
  implicit val rw: ReadWriter[CoauthorPairCandidate] = macroRW

  /**
   * Builds a candidate from two (researcher, position) slots in any order, applying the pair
   * canonicalization rule.
   */
  def canonical(
      first: (String, Int),
      second: (String, Int),
      workId: String,
      year: Int,
      teamSize: Int,
      provenance: Provenance
  ): Either[String, CoauthorPairCandidate] =
    CoauthorPair.canonical(first._1, second._1).map { case (a, _) =>
      val (lo, hi) = if (a == first._1) (first, second) else (second, first)
      CoauthorPairCandidate(
        SchemaVersions.CoauthorPairCandidate.current,
        lo._1,
        hi._1,
        workId,
        year,
        lo._2,
        hi._2,
        teamSize,
        provenance
      )
    }

  implicit val validator: Validator[CoauthorPairCandidate] =
    Validator.instance[CoauthorPairCandidate] { (c, path) =>
      import Checks._
      schemaVersion(
        s"$path.schemaVersion",
        c.schemaVersion,
        SchemaVersions.CoauthorPairCandidate
      ) ++
        stableId(s"$path.researcherA", c.researcherA, IdNamespace.researcherNamespaces) ++
        stableId(s"$path.researcherB", c.researcherB, IdNamespace.researcherNamespaces) ++
        canonicalPair(s"$path.researcherB", c.researcherA, c.researcherB) ++
        stableId(s"$path.workId", c.workId, Vector(IdNamespace.Work)) ++
        atLeast(s"$path.teamSize", c.teamSize.toLong, 2L) ++
        atLeast(s"$path.positionA", c.positionA.toLong, 1L) ++
        atLeast(s"$path.positionB", c.positionB.toLong, 1L) ++
        when(c.positionA == c.positionB)(
          error(s"$path.positionB", ValidationCode.InvalidValue, "positions must differ")
        ) ++
        when(c.positionA > c.teamSize || c.positionB > c.teamSize)(
          error(s"$path.teamSize", ValidationCode.InvalidValue, "a position exceeds teamSize")
        ) ++
        provenance(s"$path.provenance", c.provenance)
    }
}

/**
 * A consolidated undirected coauthorship edge for one graph window and policy version.
 *
 * `edgeId` must equal [[CoauthorEdgeId.of]](researcherA, researcherB, window, policyVersion).
 * `firstCollaborationYear <= lastCollaborationYear`, both inside `window`. `representativeWorkIds`
 * is a bounded, non-empty, distinct sample of supporting works (at most `jointPublicationCount` of
 * them).
 */
final case class CoauthorEdge(
    schemaVersion: String,
    edgeId: String,
    researcherA: String,
    researcherB: String,
    window: TimeWindow,
    policyVersion: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Vector[String],
    provenance: Provenance
)

object CoauthorEdge {
  implicit val rw: ReadWriter[CoauthorEdge] = macroRW

  implicit val validator: Validator[CoauthorEdge] = Validator.instance[CoauthorEdge] { (e, path) =>
    import Checks._
    val windowErrors = window(s"$path.window", e.window)
    val yearErrors =
      when(e.firstCollaborationYear > e.lastCollaborationYear)(
        error(
          s"$path.firstCollaborationYear",
          ValidationCode.InvalidWindow,
          "firstCollaborationYear is after lastCollaborationYear"
        )
      ) ++
        when(
          windowErrors.isEmpty &&
            (!e.window.contains(e.firstCollaborationYear) ||
              !e.window.contains(e.lastCollaborationYear))
        )(
          error(
            s"$path.window",
            ValidationCode.InvalidWindow,
            "collaboration years fall outside the window"
          )
        )
    schemaVersion(s"$path.schemaVersion", e.schemaVersion, SchemaVersions.CoauthorEdge) ++
      stableId(s"$path.edgeId", e.edgeId, Vector(IdNamespace.CoauthorEdge)) ++
      stableId(s"$path.researcherA", e.researcherA, IdNamespace.researcherNamespaces) ++
      stableId(s"$path.researcherB", e.researcherB, IdNamespace.researcherNamespaces) ++
      canonicalPair(s"$path.researcherB", e.researcherA, e.researcherB) ++
      windowErrors ++
      nonEmpty(s"$path.policyVersion", e.policyVersion) ++
      when(
        StableId.isWellFormed(e.edgeId) && windowErrors.isEmpty &&
          CoauthorPair.isCanonical(e.researcherA, e.researcherB)
      )(
        recomputedId(
          s"$path.edgeId",
          e.edgeId,
          CoauthorEdgeId.of(e.researcherA, e.researcherB, e.window, e.policyVersion)
        )
      ) ++
      atLeast(s"$path.jointPublicationCount", e.jointPublicationCount, 1L) ++
      yearErrors ++
      each(s"$path.representativeWorkIds", e.representativeWorkIds)((w, at) =>
        stableId(at, w, Vector(IdNamespace.Work))
      ) ++
      distinct(s"$path.representativeWorkIds", e.representativeWorkIds) ++
      when(
        (e.representativeWorkIds ne null) &&
          (e.representativeWorkIds.isEmpty ||
            e.representativeWorkIds.size.toLong > e.jointPublicationCount)
      )(
        error(
          s"$path.representativeWorkIds",
          ValidationCode.InvalidValue,
          "must hold 1..jointPublicationCount work IDs"
        )
      ) ++
      provenance(s"$path.provenance", e.provenance)
  }
}

/**
 * Spark-computed collaboration measures for one researcher in one window (docs/course/spec.md,
 * "What must be measured"): P_r `publicationCount`, C_r `distinctCoauthorCount`, T_r
 * `totalCoauthorOccurrences`, A_r `averageCoauthorsPerPaper`, M_r `maximumCoauthorsOnOnePaper`, W_r
 * `weightedDegree`. `bridgeMeasure` names the bridge measure (from configuration) and is set
 * exactly when `bridgeScore` is set. `metricVersion` versions the metric definitions.
 */
final case class ResearcherMetrics(
    schemaVersion: String,
    researcherId: String,
    window: TimeWindow,
    metricVersion: String,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    totalCoauthorOccurrences: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    weightedDegree: Double,
    componentId: String,
    componentSize: Long,
    communityId: Option[String],
    bridgeMeasure: Option[String],
    bridgeScore: Option[Double],
    coreness: Option[Int],
    provenance: Provenance
)

object ResearcherMetrics {
  implicit val rw: ReadWriter[ResearcherMetrics] = macroRW

  implicit val validator: Validator[ResearcherMetrics] = Validator.instance[ResearcherMetrics] {
    (m, path) =>
      import Checks._
      schemaVersion(s"$path.schemaVersion", m.schemaVersion, SchemaVersions.ResearcherMetrics) ++
        stableId(s"$path.researcherId", m.researcherId, IdNamespace.researcherNamespaces) ++
        window(s"$path.window", m.window) ++
        nonEmpty(s"$path.metricVersion", m.metricVersion) ++
        atLeast(s"$path.publicationCount", m.publicationCount, 0L) ++
        atLeast(s"$path.distinctCoauthorCount", m.distinctCoauthorCount, 0L) ++
        atLeast(s"$path.totalCoauthorOccurrences", m.totalCoauthorOccurrences, 0L) ++
        finiteNonNegative(s"$path.averageCoauthorsPerPaper", m.averageCoauthorsPerPaper) ++
        atLeast(s"$path.maximumCoauthorsOnOnePaper", m.maximumCoauthorsOnOnePaper, 0L) ++
        finiteNonNegative(s"$path.weightedDegree", m.weightedDegree) ++
        when(m.distinctCoauthorCount > m.totalCoauthorOccurrences)(
          error(
            s"$path.distinctCoauthorCount",
            ValidationCode.InvalidValue,
            "distinct coauthors exceed total coauthor occurrences"
          )
        ) ++
        when(m.maximumCoauthorsOnOnePaper > m.totalCoauthorOccurrences)(
          error(
            s"$path.maximumCoauthorsOnOnePaper",
            ValidationCode.InvalidValue,
            "maximum coauthors on one paper exceeds total coauthor occurrences"
          )
        ) ++
        nonEmpty(s"$path.componentId", m.componentId) ++
        atLeast(s"$path.componentSize", m.componentSize, 1L) ++
        optionalNonEmpty(s"$path.communityId", m.communityId) ++
        optionalNonEmpty(s"$path.bridgeMeasure", m.bridgeMeasure) ++
        present(s"$path.bridgeScore", m.bridgeScore) ++
        when((m.bridgeScore ne null) && m.bridgeScore.exists(d => d.isNaN || d.isInfinite))(
          error(s"$path.bridgeScore", ValidationCode.InvalidValue, "bridgeScore is not finite")
        ) ++
        when(
          (m.bridgeScore ne null) && (m.bridgeMeasure ne null) &&
            m.bridgeScore.isDefined != m.bridgeMeasure.isDefined
        )(
          error(
            s"$path.bridgeMeasure",
            ValidationCode.InvalidValue,
            "bridgeMeasure and bridgeScore must be set together"
          )
        ) ++
        present(s"$path.coreness", m.coreness) ++
        when((m.coreness ne null) && m.coreness.exists(_ < 0))(
          error(s"$path.coreness", ValidationCode.InvalidValue, "coreness is negative")
        ) ++
        provenance(s"$path.provenance", m.provenance)
  }
}
