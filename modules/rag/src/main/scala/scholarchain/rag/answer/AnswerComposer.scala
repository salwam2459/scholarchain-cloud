package scholarchain.rag.answer

import scholarchain.core.*
import scholarchain.rag.evidence.{AssembledEvidence, EvidenceCategory, IdentityFact, StageGap}

/** The final answer of one query. */
sealed trait FinalAnswer {
  def queryId: String
  def summary: String
  def abstained: Boolean
  def abstentionReasons: Vector[String]
}

object FinalAnswer {

  /**
   * An answer over an evidence bundle: a core-valid `answer-response-v1` whose every cited evidence
   * ID is in the bundle (core `AnswerResponse.checkAgainst`). `removedClaimIds` are the draft
   * claims that are not shown (UNSUPPORTED or CONFLICTING).
   */
  final case class WithBundle(
      response: AnswerResponse,
      abstained: Boolean,
      abstentionReasons: Vector[String],
      removedClaimIds: Vector[String]
  ) extends FinalAnswer {
    def queryId: String = response.queryId
    def summary: String = response.summary
  }

  /**
   * An abstention with no evidence bundle (the plan or the evidence stage refused, or nothing was
   * found). There is no core AnswerResponse, because a response must point at a bundle.
   */
  final case class WithoutBundle(
      queryId: String,
      summary: String,
      abstentionReasons: Vector[String],
      identities: Vector[IdentityFact],
      gapCodes: Vector[String]
  ) extends FinalAnswer {
    def abstained: Boolean = true
  }
}

/**
 * Verified-claim rendering (`verified-claim-rendering-v1`): the text a VERIFIED claim shows,
 * written deterministically from its typed assertions and the stored facts that verified them, so a
 * VERIFIED label never certifies model wording the verifier could not bind (for example a name that
 * is not stored anywhere in the bundle). One fixed sentence per assertion, in order:
 *
 *   - IDENTITY: `The requested name resolves to <name> (<id>).`
 *   - IDENTITY_CANDIDATE: `Candidate identity (not chosen): "<name>" (<id>)`, with `, identity
 *     confidence <c>` when the supporting item stores one.
 *   - METRIC: `<who> has stored <METRIC> <value> in <window>.`
 *   - RANK: `<who> has stored rank <rank> by <METRIC> in <window>.`
 *   - PATH: `<first> reaches <last> in <n> hop(s) in <window>: <a> → ... → <z>.`
 *   - COAUTHOR_EDGE: `<a> and <b> have a stored coauthor edge in <window>`, with ` with <j> joint
 *     publications` when asserted.
 *   - COMMUNITY_MEMBERSHIP: `<who> belongs to community <CommunityId> in <window>.`
 *   - PUBLICATION: `<work ID> is a stored publication record`, with `; its stored title matches the
 *     claim` when a title was asserted (the title, untrusted source text, is not repeated).
 *
 * `<who>` is the researcher's single stored display name from the bundle's identity items when it
 * has exactly one and that name passes [[ClaimTextSafety]], else `researcher <id>`; a community
 * target is `Community <id>`. Values and windows are the asserted (verified) ones, exactly.
 */
object VerifiedClaimRendering {
  val Version = "verified-claim-rendering-v1"

  private def label(w: TimeWindow): String = s"${w.startYear}-${w.endYear}"

  def render(
      assertions: Vector[ClaimAssertion],
      check: ClaimCheck,
      e: AssembledEvidence
  ): String = {
    val det = e.deterministic
    val byId = det.map(d => d.evidenceId -> d.item).toMap
    def stored(r: String): Vector[String] =
      det
        .filter(d =>
          (d.category == EvidenceCategory.IdentityResolved || d.category == EvidenceCategory.IdentityCandidate) &&
            d.item.targetId == r
        )
        .flatMap(_.item.text)
        .map(_.trim.replaceAll("\\s+", " "))
        .filter(_.nonEmpty)
        .distinct
    def who(r: String): String =
      if (StableId.isWellFormed(r, Vector(IdNamespace.Community))) s"Community $r"
      else
        stored(r) match {
          case Vector(n) if ClaimTextSafety.problems(n).isEmpty => n
          case _                                                => s"researcher $r"
        }
    def safeName(n: String, r: String): String =
      if (ClaimTextSafety.problems(n).isEmpty && n.trim.nonEmpty) n.trim else s"researcher $r"
    assertions.zipWithIndex
      .map { case (a, i) =>
        val support = check.assertions.find(_.index == i).toVector.flatMap(_.supportingIds)
        a match {
          case ClaimAssertion.Identity(r, n) =>
            s"The requested name resolves to ${safeName(n, r)} ($r)."
          case ClaimAssertion.IdentityCandidate(r, n) =>
            val conf = support
              .flatMap(byId.get)
              .flatMap(i => SourceUriFacts.ofItem(i).param("identityConfidence"))
              .headOption
            s"""Candidate identity (not chosen): "${safeName(n, r)}" ($r)""" +
              conf.fold("")(c => s", identity confidence $c") + "."
          case ClaimAssertion.Metric(t, m, w, v) =>
            s"${who(t)} has stored ${m.wire} $v in ${label(w)}."
          case ClaimAssertion.Rank(r, m, w, k) =>
            s"${who(r)} has stored rank $k by ${m.wire} in ${label(w)}."
          case ClaimAssertion.Path(rs, w) =>
            val n = rs.size - 1
            s"${who(rs.head)} reaches ${who(rs.last)} in $n ${if (n == 1) "hop" else "hops"} in ${label(w)}: ${rs.map(who).mkString(" → ")}."
          case ClaimAssertion.CoauthorEdge(rs, w, j) =>
            s"${rs.map(who).mkString(" and ")} have a stored coauthor edge in ${label(w)}" +
              j.fold("")(x => s" with $x joint publications") + "."
          case ClaimAssertion.CommunityMembership(r, l, w) =>
            val key = CommunityId.of(l, w).fold(_ => "with the cited label", identity)
            s"${who(r)} belongs to community $key in ${label(w)}."
          case ClaimAssertion.Publication(work, t) =>
            s"$work is a stored publication record" +
              t.fold("")(_ => "; its stored title matches the claim") + "."
        }
      }
      .mkString(" ")
  }
}

/**
 * AnswerComposer (`answer-composition-v2`): turns a verified draft into the final answer. Rule for
 * what is shown:
 *
 *   - VERIFIED claims are kept, and their text is rendered from their verified assertions
 *     ([[VerifiedClaimRendering]]); the draft's wording and uncertainty are not shown for them. A
 *     VERIFIED check of a claim without assertions (which the verifier never produces) is shown as
 *     PARTIALLY_SUPPORTED (UNCHECKED_DESCRIPTION), never as VERIFIED.
 *   - PARTIALLY_SUPPORTED claims are kept, weakened and labeled: the summary line starts with
 *     `[Partially supported: <reasons>]` and the claim's uncertainty names what was not verified.
 *   - UNSUPPORTED and CONFLICTING claims are removed: their text never appears. The response keeps
 *     an explicitly labeled placeholder claim (`Not shown: claim <id> was <STATUS> (<reason>).`)
 *     with the claim's in-bundle citations, so the audit trail shows what was removed and why.
 *
 * Summary (fixed sentences plus kept claim text): the abstention notice when abstaining, the kept
 * claims, the removed-claim notice, definitions of the collaboration measures present in the bundle
 * (breadth, intensity, team size, connectivity, bridge importance) and the ranking basis (the
 * plan's stored metric; never a composite), the missing-evidence codes, and a truncation notice.
 *
 * Overall status: UNSUPPORTED when abstaining or when no claim is kept; else CONFLICTING when any
 * claim conflicts; else VERIFIED when every claim is VERIFIED; else PARTIALLY_SUPPORTED.
 */
object AnswerComposer {
  val Version = "answer-composition-v2"
  val GlossaryVersion = "metric-glossary-v1"

  private val V = VerificationStatus.Verified
  private val P = VerificationStatus.PartiallySupported

  private def reasonsText(codes: Vector[String]): String =
    codes.map(ClaimVerificationAgent.describe).distinct.mkString("; ")

  /** Definitions of the measures present (rule `metric-glossary-v1`). */
  def glossary(e: AssembledEvidence, plan: QueryPlan): Vector[String] = {
    val items = e.deterministic.map(_.item)
    val metrics = items.flatMap(_.metric).toSet
    import CollaborationMetric.*
    val concepts = Vector(
      metrics.contains(DistinctCoauthorCount) ->
        "Collaboration breadth (DISTINCT_COAUTHOR_COUNT, C_r) counts distinct coauthors.",
      (metrics.contains(WeightedDegree) || metrics.contains(TotalCoauthorOccurrences)) ->
        "Collaboration intensity (WEIGHTED_DEGREE, W_r, the sum of joint publication counts, and TOTAL_COAUTHOR_OCCURRENCES) measures repeated collaboration, which is not the same as having many different coauthors.",
      (metrics.contains(MaximumCoauthorsOnOnePaper) || metrics.contains(
        AverageCoauthorsPerPaper
      )) ->
        "Team size (MAXIMUM_COAUTHORS_ON_ONE_PAPER, AVERAGE_COAUTHORS_PER_PAPER) describes the author teams of single papers, not how many different people a researcher works with.",
      (metrics.contains(ComponentSize) || items.exists(_.evidenceType == EvidenceType.GraphPath)) ->
        "Connectivity (COMPONENT_SIZE and shortest coauthor paths) says who can be reached through chains of coauthors, not how often they collaborate.",
      (metrics.contains(BridgeScore) || items.exists(_.evidenceType == EvidenceType.Community)) ->
        "Bridge importance (BRIDGE_SCORE, the stored structural bridge measure) is high when a researcher's coauthors span communities; it is not the same as a high direct degree."
    ).collect { case (true, s) => s }
    val basis = plan.rankingMetric match {
      case Some(m) =>
        Vector(
          s"Ranking basis: the stored ${m.wire} value computed by Spark; no composite score is used."
        )
      case None if plan.intents.contains(QueryIntent.BridgeRanking) =>
        Vector(
          "Ranking basis: the stored BRIDGE_SCORE; direct degree (DISTINCT_COAUTHOR_COUNT) is reported beside it and never combined with it."
        )
      case None => Vector.empty
    }
    concepts ++ basis
  }

  def gapLines(gaps: Vector[StageGap]): Vector[String] = {
    val codes = gaps.map(g => s"${g.missing.code} (${g.missing.operation})").distinct
    if (codes.isEmpty) Vector.empty else Vector(s"Missing evidence: ${codes.mkString(", ")}.")
  }

  def compose(
      plan: QueryPlan,
      evidence: AssembledEvidence,
      draft: AnswerDraft,
      abstentionReasons: Vector[String],
      report: VerificationReport,
      promptVersions: Vector[String],
      modelVersions: Vector[String]
  ): FinalAnswer.WithBundle = {
    val inBundle = evidence.bundle.items.map(_.evidenceId).toSet
    val checks = report.claims.map { c =>
      val unchecked =
        c.status == V && !draft.claims.exists(d => d.claimId == c.claimId && d.assertions.nonEmpty)
      c.claimId -> (if (unchecked)
                      c.copy(
                        status = P,
                        codes = Vector(ClaimVerificationAgent.UncheckedDescription)
                      )
                    else c)
    }.toMap
    val claims = draft.claims.flatMap { c =>
      checks.get(c.claimId).map { ch =>
        val cites = c.evidenceIds.filter(inBundle.contains)
        ch.status match {
          case V =>
            c -> AnswerClaim(
              SchemaVersions.AnswerClaim.current,
              c.claimId,
              VerifiedClaimRendering.render(c.assertions, ch, evidence),
              cites,
              V,
              None
            )
          case P =>
            val note = s"Verification: ${reasonsText(ch.codes)}."
            c -> AnswerClaim(
              SchemaVersions.AnswerClaim.current,
              c.claimId,
              c.text,
              cites,
              P,
              Some(c.uncertainty.fold(note)(u => s"$u $note"))
            )
          case other =>
            val why = reasonsText(ch.codes)
            c -> AnswerClaim(
              SchemaVersions.AnswerClaim.current,
              c.claimId,
              s"Not shown: claim ${c.claimId} was ${other.wire} ($why).",
              cites,
              other,
              Some(s"Removed by verification: $why.")
            )
        }
      }
    }
    val kept = claims.filter { case (_, a) =>
      a.verificationStatus == V || a.verificationStatus == P
    }
    val removed = claims.filterNot(kept.contains).map(_._2)
    val noGrounded = abstentionReasons.isEmpty && kept.isEmpty
    val reasons = if (noGrounded) Vector(AbstentionReason.NoGroundedClaim) else abstentionReasons
    val abstained = reasons.nonEmpty
    val lines = Vector.newBuilder[String]
    if (abstained) lines += s"Abstained: ${reasons.map(AbstentionReason.describe).mkString("; ")}."
    kept.foreach { case (c, a) =>
      if (a.verificationStatus == V) lines += a.text
      else lines += s"[Partially supported: ${reasonsText(checks(c.claimId).codes)}] ${c.text}"
    }
    if (removed.nonEmpty)
      lines += s"Not shown (failed verification): ${removed.map(r => s"${r.claimId} (${r.verificationStatus.wire})").mkString(", ")}."
    if (kept.nonEmpty) lines ++= glossary(evidence, plan)
    lines ++= gapLines(evidence.gaps)
    if (evidence.bundle.truncated)
      lines += "The evidence bundle was cut by its configured bounds; some evidence was left out."
    val statuses = claims.map(_._2.verificationStatus)
    val overall =
      if (abstained || kept.isEmpty) VerificationStatus.Unsupported
      else if (statuses.contains(VerificationStatus.Conflicting)) VerificationStatus.Conflicting
      else if (statuses.forall(_ == V)) V
      else P
    val response = AnswerResponse(
      SchemaVersions.AnswerResponse.current,
      evidence.queryId,
      lines.result().mkString("\n"),
      claims.map(_._2),
      evidence.bundle.bundleId,
      overall,
      promptVersions,
      modelVersions
    )
    FinalAnswer.WithBundle(response, abstained, reasons, removed.map(_.claimId))
  }

  /** The answer when the model gave no valid draft: no claims, an abstention notice. */
  def noDraft(
      plan: QueryPlan,
      evidence: AssembledEvidence,
      reasons: Vector[String],
      promptVersions: Vector[String],
      modelVersions: Vector[String]
  ): FinalAnswer.WithBundle = {
    val shown = reasons.filter(AbstentionReason.all.contains)
    val lines = Vector(s"Abstained: ${shown.map(AbstentionReason.describe).mkString("; ")}.") ++
      gapLines(evidence.gaps)
    FinalAnswer.WithBundle(
      AnswerResponse(
        SchemaVersions.AnswerResponse.current,
        evidence.queryId,
        lines.mkString("\n"),
        Vector.empty,
        evidence.bundle.bundleId,
        VerificationStatus.Unsupported,
        promptVersions,
        modelVersions
      ),
      abstained = true,
      reasons,
      Vector.empty
    )
  }

  /** The abstention when there is no bundle. Candidate names are not repeated in the text. */
  def withoutBundle(
      queryId: String,
      reasons: Vector[String],
      identities: Vector[IdentityFact],
      gaps: Vector[StageGap]
  ): FinalAnswer.WithoutBundle = {
    val lines = Vector(
      s"Abstained: ${reasons.filter(AbstentionReason.all.contains).map(AbstentionReason.describe).mkString("; ")}."
    ) ++
      gapLines(gaps)
    FinalAnswer.WithoutBundle(
      queryId,
      lines.mkString("\n"),
      reasons,
      identities,
      gaps.map(_.missing.code).distinct
    )
  }
}
