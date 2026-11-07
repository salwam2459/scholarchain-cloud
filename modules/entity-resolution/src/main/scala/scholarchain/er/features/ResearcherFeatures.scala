package scholarchain.er.features

import scholarchain.core.SourceType
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.context.{Affiliations, EntityContext, MentionView, WorkView}
import scholarchain.er.identifiers.{IdComparison, IdFamily, IdScheme}
import scholarchain.er.normalization.ErNormalization.ParsedName

/** Numeric parameters of the feature definitions (read from the versioned policy file). */
final case class FeatureParams(
    yearHorizon: Int,
    coauthorSaturation: Int,
    nameAbbreviationDiscount: Double,
    sourceReliability: Map[SourceType, Double]
)

/**
 * One computed feature vector: every feature of [[ResearcherFeatures.all]] in that order, with
 * `None` when the feature is unavailable for the pair (unavailable features contribute nothing to
 * the score). `derivation` names where the values came from (`context` or `j06`).
 */
final case class FeatureVector(values: Vector[(String, Option[Double])], derivation: String) {
  def get(name: String): Option[Double] = values.collectFirst { case (`name`, v) => v }.flatten
  def available: Vector[(String, Double)] = values.collect { case (n, Some(v)) => n -> v }
  def unavailable: Vector[String] = values.collect { case (n, None) => n }
}

/** Both mentions and both works of a candidate, when the context holds them. */
final case class PairView(a: MentionView, b: MentionView, workA: WorkView, workB: WorkView)

object PairView {
  def of(c: MatchCandidate, ctx: EntityContext): Option[PairView] =
    for {
      a <- ctx.mentions.get(c.entityA)
      b <- ctx.mentions.get(c.entityB)
      wa <- ctx.works.get(c.workA)
      wb <- ctx.works.get(c.workB)
    } yield PairView(a, b, wa, wb)
}

/**
 * Researcher (author-mention pair) features, version [[ResearcherFeatures.Version]]. Every value is
 * in [0, 1], where 1 supports "same researcher". Definitions (also in
 * `modules/entity-resolution/docs/er-v1-policy.md`):
 *
 *   - `er.nameSimilarity`: names in `Given Family` order. min(JW(family A, family B), given), where
 *     given = JW(first given name A, first given name B), or, when either first given token is an
 *     initial, `nameAbbreviationDiscount` if the initials are equal and 0 otherwise; a name without
 *     a given part uses JW(family) times the discount. Without context: J06 `nameJaroWinkler`.
 *   - `er.initialsCompatibility`: 1.0 equal initial sequences; 0.8 the shorter sequence is a
 *     subsequence of the longer with the same first initial; 0.2 same first initial otherwise; 0.0
 *     different first initials. Unavailable when either side has no given name. Without context:
 *     J06 `firstInitialEqual`.
 *   - `er.authorOrderSimilarity`: 1 - |rA - rB| with r = (position - 1) / (team size - 1) (0 for a
 *     single author). Context only.
 *   - `er.coauthorOverlap`: min(J06 `coauthorOverlap`, `coauthorSaturation`) /
 *     `coauthorSaturation`. Unavailable when the context shows either team has one author.
 *   - `er.affiliationCompatibility`: 1 when the two ORCID-profile affiliation sets share an
 *     institution ID or a normalized organization name, 0 when both are known and disjoint.
 *   - `er.orcidAgreement`: 1 equal ORCID iDs, 0 different. Recorded; decided by the exact-ID rules,
 *     not scored.
 *   - `er.externalIdAgreement`: non-authoritative person IDs (OpenAlex author, Semantic Scholar
 *     author, dblp person key): 1 all shared schemes agree, 0 all disagree, 0.5 mixed.
 *   - `er.orcidProfileListsWork`: one mention has an ORCID profile and the other has none: 1 when
 *     the profile lists the other mention's work DOI, 0 when that DOI is known and not listed.
 *   - `er.titleSimilarity`: token Jaccard of the two works' title keys (markup stripped). Without
 *     context: J06 `titleTokenJaccard`.
 *   - `er.yearProximity`: max(0, 1 - |year gap| / `yearHorizon`); unavailable without both years.
 *   - `er.venueCompatibility`: 1 same venue ID, 0 different; unavailable without both venues.
 *   - `er.citationNeighborhood`: Jaccard of the works' cited-work sets; unavailable when no
 *     citation data is supplied (no Phase 4 contract carries references).
 *   - `er.sourceReliability`: min of the configured reliabilities of the two sources. It shrinks
 *     the probability toward 0.5 instead of adding evidence.
 */
object ResearcherFeatures {
  val Version = "er-features-v1"

  val NameSimilarity = "er.nameSimilarity"
  val InitialsCompatibility = "er.initialsCompatibility"
  val AuthorOrderSimilarity = "er.authorOrderSimilarity"
  val CoauthorOverlap = "er.coauthorOverlap"
  val AffiliationCompatibility = "er.affiliationCompatibility"
  val OrcidAgreement = "er.orcidAgreement"
  val ExternalIdAgreement = "er.externalIdAgreement"
  val OrcidProfileListsWork = "er.orcidProfileListsWork"
  val TitleSimilarity = "er.titleSimilarity"
  val YearProximity = "er.yearProximity"
  val VenueCompatibility = "er.venueCompatibility"
  val CitationNeighborhood = "er.citationNeighborhood"
  val SourceReliability = "er.sourceReliability"

  val all: Vector[String] = Vector(
    NameSimilarity,
    InitialsCompatibility,
    AuthorOrderSimilarity,
    CoauthorOverlap,
    AffiliationCompatibility,
    OrcidAgreement,
    ExternalIdAgreement,
    OrcidProfileListsWork,
    TitleSimilarity,
    YearProximity,
    VenueCompatibility,
    CitationNeighborhood,
    SourceReliability
  )

  /** Features that add log-odds evidence (each needs a weight in the policy file). */
  val scored: Vector[String] = all.filterNot(n => n == OrcidAgreement || n == SourceReliability)

  // ---- feature functions (pure)

  def nameSimilarity(a: ParsedName, b: ParsedName, abbreviationDiscount: Double): Option[Double] =
    if (a.isEmpty || b.isEmpty) None
    else {
      val family = Similarity.jaroWinkler(a.family, b.family)
      val givenNames =
        if (a.givenNames.isEmpty || b.givenNames.isEmpty) family * abbreviationDiscount
        else if (a.firstGivenIsInitial || b.firstGivenIsInitial) {
          if (a.givenNames.head.charAt(0) == b.givenNames.head.charAt(0)) abbreviationDiscount
          else 0.0
        } else Similarity.jaroWinkler(a.givenNames.head, b.givenNames.head)
      Some(math.min(family, givenNames))
    }

  private def isSubsequence(short: String, long: String): Boolean = {
    var i = 0
    long.foreach(c => if (i < short.length && short.charAt(i) == c) i += 1)
    i == short.length
  }

  def initialsCompatibility(a: ParsedName, b: ParsedName): Option[Double] =
    if (a.givenNames.isEmpty || b.givenNames.isEmpty) None
    else {
      val ia = a.initials
      val ib = b.initials
      if (ia.charAt(0) != ib.charAt(0)) Some(0.0)
      else if (ia == ib) Some(1.0)
      else {
        val (s, l) = if (ia.length <= ib.length) (ia, ib) else (ib, ia)
        Some(if (isSubsequence(s, l)) 0.8 else 0.2)
      }
    }

  def authorOrderSimilarity(posA: Int, teamA: Int, posB: Int, teamB: Int): Option[Double] =
    if (posA < 1 || posB < 1 || teamA < posA || teamB < posB) None
    else {
      def rel(p: Int, n: Int): Double = if (n <= 1) 0.0 else (p - 1).toDouble / (n - 1)
      Some(1.0 - math.abs(rel(posA, teamA) - rel(posB, teamB)))
    }

  def coauthorOverlap(sharedCoauthors: Double, saturation: Int): Option[Double] =
    if (sharedCoauthors < 0 || saturation < 1) None
    else Some(math.min(sharedCoauthors, saturation.toDouble) / saturation)

  def affiliationCompatibility(a: Option[Affiliations], b: Option[Affiliations]): Option[Double] =
    for {
      x <- a.filterNot(_.isEmpty)
      y <- b.filterNot(_.isEmpty)
    } yield {
      val shared = x.institutionIds.intersect(y.institutionIds).nonEmpty ||
        x.organizationKeys.intersect(y.organizationKeys).nonEmpty
      if (shared) 1.0 else 0.0
    }

  def orcidAgreement(ids: IdComparison): Option[Double] =
    if (ids.disagreements.contains(IdScheme.Orcid)) Some(0.0)
    else if (ids.agreements.contains(IdScheme.Orcid)) Some(1.0)
    else None

  def externalIdAgreement(ids: IdComparison): Option[Double] = {
    def person(v: Vector[IdScheme]) = v.filter(s => s.family == IdFamily.Person && !s.authoritative)
    val agree = person(ids.agreements).nonEmpty
    val disagree = person(ids.disagreements).nonEmpty
    if (agree && disagree) Some(0.5)
    else if (agree) Some(1.0)
    else if (disagree) Some(0.0)
    else None
  }

  def orcidProfileListsWork(
      profileDois: Set[String],
      otherWorkDoi: Option[String]
  ): Option[Double] =
    otherWorkDoi.map(d => if (profileDois.contains(d)) 1.0 else 0.0)

  def titleSimilarity(a: Set[String], b: Set[String]): Option[Double] =
    if (a.isEmpty || b.isEmpty) None else Similarity.jaccard(a, b)

  def yearProximity(yearGap: Int, horizon: Int): Option[Double] =
    if (yearGap < 0 || horizon < 1) None
    else Some(math.max(0.0, 1.0 - yearGap.toDouble / horizon))

  def venueCompatibility(a: Option[String], b: Option[String]): Option[Double] =
    for (x <- a; y <- b) yield if (x == y) 1.0 else 0.0

  def citationNeighborhood(a: Option[Set[String]], b: Option[Set[String]]): Option[Double] =
    for (x <- a; y <- b; v <- Similarity.jaccard(x, y)) yield v

  /** Min of the two reliabilities; a source missing from the map gives None (policy error). */
  def sourceReliability(
      a: SourceType,
      b: SourceType,
      table: Map[SourceType, Double]
  ): Option[Double] =
    for (x <- table.get(a); y <- table.get(b)) yield math.min(x, y)

  // ---- extraction

  private def j06(c: MatchCandidate, name: String): Option[Double] = c.featureMap.get(name)

  private def j06Flag(c: MatchCandidate, name: String): Boolean = j06(c, name).contains(1.0)

  /** ORCID profile evidence in one direction (profile of `owner`, work of `other`). */
  private def profileListing(
      ctx: EntityContext,
      owner: MentionView,
      other: MentionView,
      otherWork: WorkView
  ): Option[Double] =
    if (other.orcid.isDefined) None
    else ctx.profileOf(owner).flatMap(p => orcidProfileListsWork(p.workDois.toSet, otherWork.doi))

  def extract(
      c: MatchCandidate,
      ctx: EntityContext,
      ids: IdComparison,
      params: FeatureParams
  ): FeatureVector = {
    val pair = PairView.of(c, ctx)
    val values: Map[String, Option[Double]] = pair match {
      case Some(p) =>
        val gap = for (x <- p.workA.year; y <- p.workB.year) yield math.abs(x - y)
        Map(
          NameSimilarity -> nameSimilarity(p.a.name, p.b.name, params.nameAbbreviationDiscount),
          InitialsCompatibility -> initialsCompatibility(p.a.name, p.b.name),
          AuthorOrderSimilarity ->
            authorOrderSimilarity(p.a.position, p.workA.teamSize, p.b.position, p.workB.teamSize),
          CoauthorOverlap ->
            (if (p.workA.teamSize < 2 || p.workB.teamSize < 2) None
             else j06(c, "coauthorOverlap").flatMap(coauthorOverlap(_, params.coauthorSaturation))),
          AffiliationCompatibility ->
            affiliationCompatibility(ctx.affiliationsOf(p.a), ctx.affiliationsOf(p.b)),
          OrcidProfileListsWork -> {
            val both = Vector(
              profileListing(ctx, p.a, p.b, p.workB),
              profileListing(ctx, p.b, p.a, p.workA)
            ).flatten
            if (both.isEmpty) None else Some(both.max)
          },
          TitleSimilarity -> titleSimilarity(p.workA.titleTokens, p.workB.titleTokens),
          YearProximity -> gap.flatMap(yearProximity(_, params.yearHorizon)),
          VenueCompatibility -> venueCompatibility(p.workA.venueId, p.workB.venueId),
          CitationNeighborhood ->
            citationNeighborhood(
              ctx.citations.get(p.workA.workId),
              ctx.citations.get(p.workB.workId)
            )
        )
      case None =>
        Map(
          NameSimilarity -> j06(c, "nameJaroWinkler"),
          InitialsCompatibility -> j06(c, "firstInitialEqual").map(v => if (v >= 1.0) 1.0 else 0.0),
          AuthorOrderSimilarity -> None,
          CoauthorOverlap -> j06(c, "coauthorOverlap").flatMap(
            coauthorOverlap(_, params.coauthorSaturation)
          ),
          AffiliationCompatibility -> None,
          OrcidProfileListsWork -> None,
          TitleSimilarity -> j06(c, "titleTokenJaccard"),
          YearProximity ->
            (if (j06Flag(c, "yearKnown"))
               j06(c, "yearGap")
                 .flatMap(g => yearProximity(math.round(g).toInt, params.yearHorizon))
             else None),
          VenueCompatibility ->
            (if (j06Flag(c, "venueKnown")) j06(c, "sameVenue").map(v => if (v >= 1.0) 1.0 else 0.0)
             else None),
          CitationNeighborhood -> None
        )
    }
    val common: Map[String, Option[Double]] = Map(
      OrcidAgreement -> orcidAgreement(ids),
      ExternalIdAgreement -> externalIdAgreement(ids),
      SourceReliability -> sourceReliability(c.sourceA, c.sourceB, params.sourceReliability)
    )
    val merged = values ++ common
    FeatureVector(
      all.map(n => n -> merged.getOrElse(n, None)),
      if (pair.isDefined) "context" else "j06"
    )
  }
}
