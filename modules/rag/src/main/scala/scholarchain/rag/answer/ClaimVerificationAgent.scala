package scholarchain.rag.answer

import scholarchain.core.{
  CommunityId,
  EvidenceType,
  IdNamespace,
  MetricValue,
  Sha256,
  StableId,
  TimeWindow,
  VerificationStatus
}
import scholarchain.rag.agents.VerificationSettings
import scholarchain.rag.evidence.{AssembledEvidence, DeterministicEvidence, EvidenceCategory}
import scholarchain.rag.resolver.ResolutionStatus

/** The check of one assertion: its status, the items that support or contradict it, and why. */
final case class AssertionCheck(
    index: Int,
    kind: String,
    status: VerificationStatus,
    code: String,
    supportingIds: Vector[String],
    conflictingIds: Vector[String]
)

/**
 * The verification of one draft claim. `codes` are closed-vocabulary codes
 * ([[ClaimVerificationAgent.Codes]]); `textSha256` binds the exact draft text checked (the text
 * itself is not repeated here).
 */
final case class ClaimCheck(
    claimId: String,
    status: VerificationStatus,
    codes: Vector[String],
    assertions: Vector[AssertionCheck],
    citedDeterministic: Vector[String],
    citedSemantic: Vector[String],
    citedNotInBundle: Vector[String],
    uncoveredNumbers: Vector[String],
    textSha256: String
)

final case class VerificationReport(
    version: String,
    queryId: String,
    bundleId: String,
    claims: Vector[ClaimCheck]
) {
  def count(s: VerificationStatus): Int = claims.count(_.status == s)
  def statusOf(claimId: String): Option[VerificationStatus] =
    claims.find(_.claimId == claimId).map(_.status)
}

/**
 * ClaimVerificationAgent (`claim-verification-v2`). Deterministic: no model call, no store call. It
 * checks every draft claim against the assembled evidence of its query.
 *
 * Only the deterministic section can verify a fact: every assertion is looked up in
 * `AssembledEvidence.deterministic` (identity, metric, path, community, edge, record, and
 * publication evidence from the stores). Semantic context (TEXT_CHUNK) never verifies an assertion,
 * a number, a path, or an identity; citing it only shows that descriptive context exists.
 *
 * Assertion rules (support must be among the claim's cited items; a contradiction anywhere in the
 * deterministic section counts):
 *
 *   - IDENTITY: a cited IDENTITY_RESOLVED item for the researcher whose stored display name equals
 *     the asserted one (whitespace collapsed) is VERIFIED; another stored name is CONFLICTING; a
 *     researcher that is only a candidate of an unresolved name is UNSUPPORTED
 *     (IDENTITY_NOT_RESOLVED).
 *   - IDENTITY_CANDIDATE: the same against IDENTITY_CANDIDATE items.
 *   - METRIC: a cited METRIC item with the target, metric, and window whose exact value equals the
 *     asserted value (`BigDecimal.compareTo`) is VERIFIED; any METRIC item with the same target,
 *     metric, and window and another value makes it CONFLICTING.
 *   - RANK: against ranking-position METRIC items (`competitionRank` in the source URI), the same
 *     way.
 *   - PATH: a cited GRAPH_PATH item with exactly the researchers, in order, and the window. Every
 *     hop must have a COAUTHOR_EDGE item between its two researchers in the window in the bundle
 *     (VERIFIED), else PARTIALLY_SUPPORTED (PATH_HOP_EDGE_MISSING). A GRAPH_PATH between the same
 *     endpoints with another number of hops makes it CONFLICTING.
 *   - COAUTHOR_EDGE: a cited COAUTHOR_EDGE item with the two endpoints and window, with the
 *     asserted joint publication count when one is given; another stored count is CONFLICTING.
 *   - COMMUNITY_MEMBERSHIP: a cited COMMUNITY item placing the researcher in the label in the
 *     window; another label for the researcher in the window is CONFLICTING.
 *   - PUBLICATION: a cited SOURCE_RECORD item for the work; an asserted title must equal the stored
 *     title (CONFLICTING otherwise; UNSUPPORTED when no title is stored).
 *
 * Any assertion naming a researcher who is a candidate of an unresolved name (and not resolved
 * elsewhere in the query) is UNSUPPORTED (IDENTITY_NOT_RESOLVED), except IDENTITY_CANDIDATE.
 *
 * Numbers (rule `claim-numbers-v2`, [[TextNumbers]], fail closed): every numeric-looking token and
 * number word in the claim text and its uncertainty must be read as an exact value stated by an
 * assertion of the claim that is VERIFIED or PARTIALLY_SUPPORTED: its value, rank, hop count, edge
 * joint count and first and last years, window years, community size, identity confidence, mention
 * count, or publication year. A token the scanner rejects (`42k`, `1990s`, `3x`, `85%`, `hundreds`)
 * is never covered. Before numbers are read, every occurrence of a stored string those assertions
 * vouch for (the stored display names of the researchers they name, an asserted identity name, an
 * asserted publication title) is removed from the text, so `Ada Three` is not the number 3, while a
 * `3` or `three` outside the name still has to be covered. A stored non-integral value may be
 * written rounded ([[TextNumbers.covers]], `min-rounded-decimals`).
 *
 * Text binding (rule `claim-binding-v1`): the text and uncertainty may name only what the claim's
 * supported (VERIFIED or PARTIALLY_SUPPORTED) assertions name.
 *
 *   - Researcher mentions: a known researcher is one with a stored display name in the bundle
 *     (identity items, and the candidates of every requested name). Every occurrence of a known
 *     name (case-insensitive, whole words, any whitespace between its words; longest names first)
 *     must belong to a researcher of a supported assertion (a name shared by several researchers is
 *     bound when any of them is); else MENTION_NOT_BOUND.
 *   - Stable IDs ([[TextIds]]): a researcher ID must be a researcher of a supported assertion, a
 *     community ID the community of a supported membership (`CommunityId.of(label, window)`) or
 *     metric target, a work ID the work of a supported publication, an evidence ID one the claim
 *     cites; an ID of any other namespace is never bound. Else MENTION_NOT_BOUND.
 *   - Paths: for every supported PATH, the researcher mentions of the text (names and IDs, in text
 *     order) must contain every researcher of the path in path order; else PATH_HOPS_NOT_NAMED.
 *   - Ordering words ([[ClaimWording]]): a comparative or superlative is never VERIFIED
 *     (COMPARISON_NOT_VERIFIED), except `shortest` beside a supported PATH and a top-of-ranking
 *     word beside a supported RANK at competition rank 1.
 *
 * Known limit of binding: a name that is not the stored name of any researcher in the bundle cannot
 * be recognized as a name. This is why the final answer never shows the draft text of a VERIFIED
 * claim: [[AnswerComposer]] renders it from the verified assertions.
 *
 * Claim status, in order:
 *
 *   1. text or uncertainty fails [[ClaimTextSafety]]: UNSUPPORTED (TEXT_UNSAFE);
 *   1. a cited evidence ID is not in the bundle: UNSUPPORTED (CITATION_NOT_IN_BUNDLE);
 *   1. nothing is cited: UNSUPPORTED (NO_CITATION);
 *   1. an assertion is CONFLICTING: CONFLICTING;
 *   1. a number is not covered or the text fails binding: UNSUPPORTED (NUMBER_NOT_IN_EVIDENCE,
 *      MENTION_NOT_BOUND, PATH_HOPS_NOT_NAMED, COMPARISON_NOT_VERIFIED; every failing code);
 *   1. with assertions: all VERIFIED is VERIFIED; none VERIFIED or PARTIALLY_SUPPORTED is
 *      UNSUPPORTED; otherwise PARTIALLY_SUPPORTED;
 *   1. without assertions (a descriptive claim): PARTIALLY_SUPPORTED (UNCHECKED_DESCRIPTION; only
 *      that the cited items exist was checked), so retrieved text can never yield VERIFIED.
 */
final class ClaimVerificationAgent(settings: VerificationSettings) {
  import ClaimVerificationAgent.*

  def verify(claims: Vector[DraftClaim], evidence: AssembledEvidence): VerificationReport = {
    val det = evidence.deterministic
    val detById = det.map(d => d.evidenceId -> d).toMap
    val semIds = evidence.semantic.map(_.evidenceId).toSet
    val resolved = evidence.identities
      .filter(_.status == ResolutionStatus.Resolved)
      .flatMap(_.researcherId)
      .toSet
    val unresolved =
      evidence.identities
        .filter(_.status != ResolutionStatus.Resolved)
        .flatMap(_.candidates.map(_.researcherId))
        .toSet -- resolved
    val names = knownNames(evidence)
    VerificationReport(
      Version,
      evidence.queryId,
      evidence.bundle.bundleId,
      claims.map(c => check(c, det, detById, semIds, unresolved, names))
    )
  }

  /**
   * The stored display names of the bundle's researchers (identity items and the candidates of
   * every requested name), each with every researcher that has it and its whole-word pattern,
   * longest name first.
   */
  private def knownNames(e: AssembledEvidence): Vector[KnownName] = {
    val pairs = e.deterministic
      .filter(d =>
        d.category == EvidenceCategory.IdentityResolved || d.category == EvidenceCategory.IdentityCandidate
      )
      .flatMap(d => d.item.text.map(n => collapse(n) -> d.item.targetId)) ++
      e.identities.flatMap(_.candidates.map(c => collapse(c.displayName) -> c.researcherId))
    pairs
      .filter(_._1.nonEmpty)
      .groupBy(_._1)
      .toVector
      .map { case (n, rs) =>
        val words = n.split(' ').toVector.map(java.util.regex.Pattern.quote)
        KnownName(
          n,
          rs.map(_._2).toSet,
          ("(?iu)(?<![\\p{L}\\p{N}])" + words.mkString("\\s+") + "(?![\\p{L}\\p{N}])").r
        )
      }
      .sortBy(k => (-k.name.length, k.name))
  }

  /** Rule `claim-binding-v1`: the codes of the text's unbound mentions, hops, and wording. */
  private def bindingCodes(
      text: String,
      c: DraftClaim,
      supported: Vector[ClaimAssertion],
      names: Vector[KnownName]
  ): Vector[String] = {
    val researchers = supported.flatMap(researchersOf).toSet
    val communities = supported.flatMap {
      case ClaimAssertion.CommunityMembership(_, l, w) => CommunityId.of(l, w).toOption.toVector
      case ClaimAssertion.Metric(t, _, _, _)
          if StableId.isWellFormed(t, Vector(IdNamespace.Community)) =>
        Vector(t)
      case _ => Vector.empty
    }.toSet
    val works = supported.collect { case ClaimAssertion.Publication(w, _) => w }.toSet
    val ids = TextIds.in(text)
    def isResearcherId(id: String) =
      StableId.namespaceOf(id).exists(IdNamespace.researcherNamespaces.contains)
    def idBound(id: String): Boolean = StableId.namespaceOf(id) match {
      case Some(ns) if IdNamespace.researcherNamespaces.contains(ns) => researchers.contains(id)
      case Some(IdNamespace.Community)                               => communities.contains(id)
      case Some(IdNamespace.Work)                                    => works.contains(id)
      case Some(IdNamespace.Evidence)                                => c.evidenceIds.contains(id)
      case _                                                         => false
    }
    var masked = TextIds.mask(text, ids.map(a => a.start -> a.end))
    val nameHits = names.flatMap { k =>
      val hits = k.pattern.findAllMatchIn(masked).map(m => (m.start, m.end)).toVector
      masked = TextIds.mask(masked, hits)
      hits.map(h => h._1 -> k.researchers)
    }
    val mentions =
      (ids.filter(a => isResearcherId(a.id)).map(a => a.start -> Set(a.id)) ++ nameHits)
        .sortBy(_._1)
    val unbound = ids.exists(a => !idBound(a.id)) ||
      nameHits.exists { case (_, rs) => !rs.exists(researchers.contains) }
    val hopsNamed = supported.forall {
      case ClaimAssertion.Path(rs, _) =>
        mentions.foldLeft(0) { case (i, (_, set)) =>
          if (i < rs.size && set.contains(rs(i))) i + 1 else i
        } == rs.size
      case _ => true
    }
    val hasPath = supported.exists(_.isInstanceOf[ClaimAssertion.Path])
    val topRank = supported.exists {
      case ClaimAssertion.Rank(_, _, _, r) => r == 1L
      case _                               => false
    }
    val wording = ClaimWording
      .in(text)
      .filterNot(w =>
        (w == "shortest" && hasPath) || (topRank && ClaimWording.TopWords.contains(w))
      )
    Vector(
      unbound -> MentionNotBound,
      !hopsNamed -> PathHopsNotNamed,
      wording.nonEmpty -> ComparisonNotVerified
    ).collect { case (true, code) => code }
  }

  private def check(
      c: DraftClaim,
      det: Vector[DeterministicEvidence],
      detById: Map[String, DeterministicEvidence],
      semIds: Set[String],
      unresolved: Set[String],
      names: Vector[KnownName]
  ): ClaimCheck = {
    val citedDet = c.evidenceIds.filter(detById.contains)
    val citedSem = c.evidenceIds.filter(semIds.contains)
    val missing = c.evidenceIds.filterNot(id => detById.contains(id) || semIds.contains(id))
    val cited = citedDet.map(detById)
    val checks = c.assertions.zipWithIndex.map { case (a, i) =>
      assertion(a, i, cited, det, unresolved)
    }
    val supported = checks
      .zip(c.assertions)
      .filter { case (ch, _) =>
        ch.status == VerificationStatus.Verified || ch.status == VerificationStatus.PartiallySupported
      }
    val covered = supported.flatMap { case (ch, a) => coveredNumbers(a, ch, detById) }
    // stored names and titles the supported assertions vouch for are not read for numbers
    val vouched = supported
      .flatMap { case (_, a) =>
        researchersOf(a).flatMap(r => storedNames(det, r)) ++ (a match {
          case ClaimAssertion.Identity(_, n)          => Vector(n)
          case ClaimAssertion.IdentityCandidate(_, n) => Vector(n)
          case ClaimAssertion.Publication(_, t)       => t.toVector
          case _                                      => Vector.empty
        })
      }
      .filter(_.trim.nonEmpty)
      .distinct
      .sortBy(n => -n.length)
    val text = c.text + c.uncertainty.fold("")(u => "\n" + u)
    val numberText = vouched.foldLeft(text)((t, n) => t.replace(n, " "))
    val uncovered = TextNumbers.in(numberText).filterNot { n =>
      n.value
        .exists(v => covered.exists(s => TextNumbers.covers(s, v, settings.minRoundedDecimals)))
    }
    val unsafe = (ClaimTextSafety.problems(c.text) ++ c.uncertainty.toVector.flatMap(
      ClaimTextSafety.problems
    )).distinct
    val textCodes = (if (uncovered.nonEmpty) Vector(NumberNotInEvidence) else Vector.empty) ++
      bindingCodes(text, c, supported.map(_._2), names)
    val statuses = checks.map(_.status)
    val (status, codes) =
      if (unsafe.nonEmpty)
        (VerificationStatus.Unsupported, Vector(TextUnsafe) ++ unsafe.map(u => s"$TextUnsafe:$u"))
      else if (missing.nonEmpty) (VerificationStatus.Unsupported, Vector(CitationNotInBundle))
      else if (c.evidenceIds.isEmpty) (VerificationStatus.Unsupported, Vector(NoCitation))
      else if (statuses.contains(VerificationStatus.Conflicting))
        (
          VerificationStatus.Conflicting,
          checks.filter(_.status == VerificationStatus.Conflicting).map(_.code).distinct
        )
      else if (textCodes.nonEmpty)
        (
          VerificationStatus.Unsupported,
          (textCodes ++ checks.filter(_.status != VerificationStatus.Verified).map(_.code)).distinct
        )
      else if (checks.isEmpty) (VerificationStatus.PartiallySupported, Vector(UncheckedDescription))
      else if (statuses.forall(_ == VerificationStatus.Verified))
        (VerificationStatus.Verified, Vector.empty)
      else if (
        statuses.exists(s =>
          s == VerificationStatus.Verified || s == VerificationStatus.PartiallySupported
        )
      )
        (
          VerificationStatus.PartiallySupported,
          checks.filter(_.status != VerificationStatus.Verified).map(_.code).distinct
        )
      else (VerificationStatus.Unsupported, checks.map(_.code).distinct)
    ClaimCheck(
      c.claimId,
      status,
      codes,
      checks,
      citedDet,
      citedSem,
      missing,
      uncovered.map(_.text),
      Sha256.contentHash(text)
    )
  }

  private def win(w: TimeWindow): Vector[java.math.BigDecimal] =
    Vector(w.startYear, w.endYear).map(y => java.math.BigDecimal.valueOf(y.toLong))

  private def num(s: String): Option[java.math.BigDecimal] = MetricValue.parse(s)

  private def longs(f: SourceUriFacts, keys: String*): Vector[java.math.BigDecimal] =
    keys.toVector.flatMap(k => f.long(k)).map(java.math.BigDecimal.valueOf)

  /** The numbers an assertion (with its supporting items) states. */
  private def coveredNumbers(
      a: ClaimAssertion,
      ch: AssertionCheck,
      detById: Map[String, DeterministicEvidence]
  ): Vector[java.math.BigDecimal] = {
    val support = ch.supportingIds.flatMap(detById.get).map(_.item)
    a match {
      case ClaimAssertion.Identity(_, _) =>
        support.flatMap(i => longs(SourceUriFacts.ofItem(i), "mentionCount"))
      case ClaimAssertion.IdentityCandidate(_, _) =>
        support.flatMap { i =>
          SourceUriFacts.ofItem(i).param("identityConfidence").flatMap(num).toVector
        }
      case ClaimAssertion.Metric(_, _, w, v) => num(v).toVector ++ win(w)
      case ClaimAssertion.Rank(_, _, w, r) =>
        Vector(java.math.BigDecimal.valueOf(r)) ++ win(w) ++ support.flatMap(_.value.flatMap(num))
      case ClaimAssertion.Path(rs, w) =>
        Vector(java.math.BigDecimal.valueOf((rs.size - 1).toLong)) ++ win(w)
      case ClaimAssertion.CoauthorEdge(_, w, j) =>
        j.toVector.map(java.math.BigDecimal.valueOf) ++ win(w) ++
          support.flatMap(i =>
            longs(
              SourceUriFacts.ofItem(i),
              "jointPublicationCount",
              "firstCollaborationYear",
              "lastCollaborationYear"
            )
          )
      case ClaimAssertion.CommunityMembership(_, _, w) =>
        win(w) ++ support.flatMap(i => longs(SourceUriFacts.ofItem(i), "communitySize"))
      case ClaimAssertion.Publication(_, _) =>
        support.flatMap(i => longs(SourceUriFacts.ofItem(i), "year")) ++
          support.flatMap(_.window.toVector.flatMap(win))
    }
  }

  /** The researchers an assertion names. */
  private def researchersOf(a: ClaimAssertion): Vector[String] = a match {
    case ClaimAssertion.Identity(r, _)               => Vector(r)
    case ClaimAssertion.IdentityCandidate(r, _)      => Vector(r)
    case ClaimAssertion.Metric(t, _, _, _)           => Vector(t)
    case ClaimAssertion.Rank(r, _, _, _)             => Vector(r)
    case ClaimAssertion.Path(rs, _)                  => rs
    case ClaimAssertion.CoauthorEdge(rs, _, _)       => rs
    case ClaimAssertion.CommunityMembership(r, _, _) => Vector(r)
    case ClaimAssertion.Publication(_, _)            => Vector.empty
  }

  /** The stored display names of a researcher (its identity items' text). */
  private def storedNames(det: Vector[DeterministicEvidence], r: String): Vector[String] =
    det
      .filter(d =>
        (d.category == EvidenceCategory.IdentityResolved || d.category == EvidenceCategory.IdentityCandidate) &&
          d.item.targetId == r
      )
      .flatMap(_.item.text)

  private def collapse(s: String): String = Option(s).getOrElse("").trim.replaceAll("\\s+", " ")

  private def assertion(
      a: ClaimAssertion,
      index: Int,
      cited: Vector[DeterministicEvidence],
      det: Vector[DeterministicEvidence],
      unresolved: Set[String]
  ): AssertionCheck = {
    def out(
        s: VerificationStatus,
        code: String,
        sup: Vector[DeterministicEvidence] = Vector.empty,
        con: Vector[DeterministicEvidence] = Vector.empty
    ) =
      AssertionCheck(index, a.kind, s, code, sup.map(_.evidenceId), con.map(_.evidenceId))
    val V = VerificationStatus.Verified
    val U = VerificationStatus.Unsupported
    val C = VerificationStatus.Conflicting
    val P = VerificationStatus.PartiallySupported

    val namesUnresolved: Boolean = a match {
      case ClaimAssertion.IdentityCandidate(_, _)      => false
      case ClaimAssertion.Identity(r, _)               => unresolved.contains(r)
      case ClaimAssertion.Metric(t, _, _, _)           => unresolved.contains(t)
      case ClaimAssertion.Rank(r, _, _, _)             => unresolved.contains(r)
      case ClaimAssertion.Path(rs, _)                  => rs.exists(unresolved.contains)
      case ClaimAssertion.CoauthorEdge(rs, _, _)       => rs.exists(unresolved.contains)
      case ClaimAssertion.CommunityMembership(r, _, _) => unresolved.contains(r)
      case ClaimAssertion.Publication(_, _)            => false
    }
    if (namesUnresolved) out(U, IdentityNotResolved)
    else
      a match {
        case ClaimAssertion.Identity(r, n) =>
          identity(r, n, EvidenceCategory.IdentityResolved, cited, det, out)
        case ClaimAssertion.IdentityCandidate(r, n) =>
          identity(r, n, EvidenceCategory.IdentityCandidate, cited, det, out)
        case ClaimAssertion.Metric(t, m, w, v) =>
          def about(d: DeterministicEvidence) = {
            val i = d.item
            i.evidenceType == EvidenceType.Metric && i.targetId == t && i.metric.contains(
              m
            ) && i.window.contains(w)
          }
          val want = num(v)
          def same(d: DeterministicEvidence) =
            d.item.value.flatMap(num).zip(want).exists { case (x, y) => x.compareTo(y) == 0 }
          val other = det.filter(d => about(d) && !same(d))
          val sup = cited.filter(d => about(d) && same(d))
          if (other.nonEmpty) out(C, MetricValueConflict, sup, other)
          else if (sup.nonEmpty) out(V, Ok, sup)
          else if (det.exists(about)) out(U, SupportNotCited)
          else out(U, NotInEvidence)
        case ClaimAssertion.Rank(r, m, w, rank) =>
          def about(d: DeterministicEvidence) = {
            val i = d.item
            i.evidenceType == EvidenceType.Metric && i.targetId == r && i.metric.contains(m) &&
            i.window.contains(w) && SourceUriFacts.isRanking(i)
          }
          def same(d: DeterministicEvidence) =
            SourceUriFacts.ofItem(d.item).long("competitionRank").contains(rank)
          val other = det.filter(d => about(d) && !same(d))
          val sup = cited.filter(d => about(d) && same(d))
          if (other.nonEmpty) out(C, RankConflict, sup, other)
          else if (sup.nonEmpty) out(V, Ok, sup)
          else if (det.exists(about)) out(U, SupportNotCited)
          else out(U, NotInEvidence)
        case ClaimAssertion.Path(rs, w) =>
          def isPath(d: DeterministicEvidence) =
            d.item.evidenceType == EvidenceType.GraphPath && d.item.window.contains(w)
          val ends = Set(rs.head, rs.last)
          val other = det.filter(d =>
            isPath(d) && d.item.graphPath
              .exists(p => p.size >= 2 && Set(p.head, p.last) == ends && p.size != rs.size)
          )
          val sup = cited.filter(d => isPath(d) && d.item.graphPath.contains(rs))
          val hops = rs.zip(rs.tail)
          def hopEdge(x: String, y: String) =
            det.exists(d =>
              d.item.evidenceType == EvidenceType.CoauthorEdge && d.item.window.contains(w) &&
                SourceUriFacts.edgeEndpoints(d.item).contains(Set(x, y))
            )
          if (other.nonEmpty) out(C, PathLengthConflict, sup, other)
          else if (sup.isEmpty)
            out(
              U,
              if (det.exists(d => isPath(d) && d.item.graphPath.contains(rs))) SupportNotCited
              else NotInEvidence
            )
          else if (hops.forall { case (x, y) => hopEdge(x, y) }) out(V, Ok, sup)
          else out(P, PathHopEdgeMissing, sup)
        case ClaimAssertion.CoauthorEdge(rs, w, joint) =>
          def about(d: DeterministicEvidence) =
            d.item.evidenceType == EvidenceType.CoauthorEdge && d.item.window.contains(w) &&
              SourceUriFacts.edgeEndpoints(d.item).contains(rs.toSet)
          def same(d: DeterministicEvidence) =
            joint
              .forall(j => SourceUriFacts.ofItem(d.item).long("jointPublicationCount").contains(j))
          val other = det.filter(d => about(d) && !same(d))
          val sup = cited.filter(d => about(d) && same(d))
          if (other.nonEmpty) out(C, EdgeCountConflict, sup, other)
          else if (sup.nonEmpty) out(V, Ok, sup)
          else if (det.exists(about)) out(U, SupportNotCited)
          else out(U, NotInEvidence)
        case ClaimAssertion.CommunityMembership(r, label, w) =>
          def about(d: DeterministicEvidence) =
            d.item.evidenceType == EvidenceType.Community && d.item.targetId == r && d.item.window
              .contains(w)
          val other = det.filter(d => about(d) && !d.item.communityId.contains(label))
          val sup = cited.filter(d => about(d) && d.item.communityId.contains(label))
          if (other.nonEmpty) out(C, CommunityConflict, sup, other)
          else if (sup.nonEmpty) out(V, Ok, sup)
          else if (det.exists(d => about(d) && d.item.communityId.contains(label)))
            out(U, SupportNotCited)
          else out(U, NotInEvidence)
        case ClaimAssertion.Publication(work, title) =>
          def about(d: DeterministicEvidence) =
            d.item.evidenceType == EvidenceType.SourceRecord && d.item.workId.contains(work)
          val all = det.filter(about)
          val sup = cited.filter(about)
          title match {
            case None =>
              if (sup.nonEmpty) out(V, Ok, sup)
              else if (all.nonEmpty) out(U, SupportNotCited)
              else out(U, NotInEvidence)
            case Some(t) =>
              val titled = all.filter(_.item.text.isDefined)
              val other = titled.filter(d => !d.item.text.map(collapse).contains(collapse(t)))
              val same = sup.filter(d => d.item.text.map(collapse).contains(collapse(t)))
              if (other.nonEmpty) out(C, TitleConflict, same, other)
              else if (same.nonEmpty) out(V, Ok, same)
              else if (sup.nonEmpty) out(U, TitleNotInEvidence)
              else if (all.nonEmpty) out(U, SupportNotCited)
              else out(U, NotInEvidence)
          }
      }
  }

  private def identity(
      r: String,
      name: String,
      category: EvidenceCategory,
      cited: Vector[DeterministicEvidence],
      det: Vector[DeterministicEvidence],
      out: (
          VerificationStatus,
          String,
          Vector[DeterministicEvidence],
          Vector[DeterministicEvidence]
      ) => AssertionCheck
  ): AssertionCheck = {
    def about(d: DeterministicEvidence) = d.category == category && d.item.targetId == r
    def same(d: DeterministicEvidence) = d.item.text.map(collapse).contains(collapse(name))
    val other = det.filter(d => about(d) && !same(d))
    val sup = cited.filter(d => about(d) && same(d))
    if (other.nonEmpty) out(VerificationStatus.Conflicting, IdentityNameConflict, sup, other)
    else if (sup.nonEmpty) out(VerificationStatus.Verified, Ok, sup, Vector.empty)
    else if (
      category == EvidenceCategory.IdentityResolved && det
        .exists(d => d.category == EvidenceCategory.IdentityCandidate && d.item.targetId == r)
    )
      out(VerificationStatus.Unsupported, IdentityNotResolved, Vector.empty, Vector.empty)
    else if (det.exists(about))
      out(VerificationStatus.Unsupported, SupportNotCited, Vector.empty, Vector.empty)
    else out(VerificationStatus.Unsupported, NotInEvidence, Vector.empty, Vector.empty)
  }
}

object ClaimVerificationAgent {
  val Version = "claim-verification-v2"

  val Ok = "OK"
  val TextUnsafe = "TEXT_UNSAFE"
  val CitationNotInBundle = "CITATION_NOT_IN_BUNDLE"
  val NoCitation = "NO_CITATION"
  val NumberNotInEvidence = "NUMBER_NOT_IN_EVIDENCE"
  val UncheckedDescription = "UNCHECKED_DESCRIPTION"
  val IdentityNotResolved = "IDENTITY_NOT_RESOLVED"
  val IdentityNameConflict = "IDENTITY_NAME_CONFLICT"
  val MetricValueConflict = "METRIC_VALUE_CONFLICT"
  val RankConflict = "RANK_CONFLICT"
  val PathLengthConflict = "PATH_LENGTH_CONFLICT"
  val PathHopEdgeMissing = "PATH_HOP_EDGE_MISSING"
  val EdgeCountConflict = "EDGE_COUNT_CONFLICT"
  val CommunityConflict = "COMMUNITY_CONFLICT"
  val TitleConflict = "TITLE_CONFLICT"
  val TitleNotInEvidence = "TITLE_NOT_IN_EVIDENCE"
  val SupportNotCited = "SUPPORT_NOT_CITED"
  val NotInEvidence = "NOT_IN_EVIDENCE"
  val MentionNotBound = "MENTION_NOT_BOUND"
  val PathHopsNotNamed = "PATH_HOPS_NOT_NAMED"
  val ComparisonNotVerified = "COMPARISON_NOT_VERIFIED"

  /** A stored display name, the researchers that have it, and its whole-word pattern. */
  final case class KnownName(
      name: String,
      researchers: Set[String],
      pattern: scala.util.matching.Regex
  )

  /** Every code with the fixed sentence the final answer shows for it. */
  val Codes: Vector[(String, String)] = Vector(
    TextUnsafe -> "the text contains markup, a link, template braces, or control characters",
    CitationNotInBundle -> "it cites evidence that is not in the evidence bundle",
    NoCitation -> "it cites no evidence",
    NumberNotInEvidence -> "it states a number that no cited evidence holds",
    MentionNotBound -> "it names a researcher or ID that none of its supported assertions is about",
    PathHopsNotNamed -> "its text does not name the path's researchers in path order",
    ComparisonNotVerified -> "it states a comparison or ordering that no assertion verifies",
    UncheckedDescription -> "it is descriptive text; only the existence of the cited items was checked, not the statement",
    IdentityNotResolved -> "it relies on a researcher identity that was not resolved",
    IdentityNameConflict -> "the stored name differs",
    MetricValueConflict -> "the stored value differs",
    RankConflict -> "the stored rank differs",
    PathLengthConflict -> "the stored shortest path has another length",
    PathHopEdgeMissing -> "a hop's coauthor edge is not in the bundle",
    EdgeCountConflict -> "the stored joint publication count differs",
    CommunityConflict -> "the stored community differs",
    TitleConflict -> "the stored title differs",
    TitleNotInEvidence -> "no stored title is cited",
    SupportNotCited -> "the supporting evidence is in the bundle but not cited",
    NotInEvidence -> "no deterministic evidence states it"
  )

  def describe(code: String): String =
    Codes.find(c => code == c._1 || code.startsWith(c._1 + ":")).map(_._2).getOrElse("unverified")
}
