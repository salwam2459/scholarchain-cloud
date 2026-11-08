package scholarchain.er.policy

import java.util.Locale

import scholarchain.core.{
  MatchDecision,
  MatchDecisionId,
  MatchOutcome,
  Provenance,
  SchemaVersions,
  SourceType,
  Wire
}
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.er.context.EntityContext
import scholarchain.er.features.{FeatureVector, PairView, ResearcherFeatures}
import scholarchain.er.identifiers.{ExactIds, IdComparison, IdFamily, IdScheme}

/** The evidence path that produced a decision (metrics are reported per path). */
sealed abstract class MatchPath(val token: String)
object MatchPath {
  case object ExactId extends MatchPath("exact-id")
  case object DeterministicBibliographic extends MatchPath("deterministic-bibliographic")
  case object Probabilistic extends MatchPath("probabilistic")

  /** Work candidates without exact-ID evidence: er-v1 does not model work resolution. */
  case object NotModeled extends MatchPath("not-modeled")

  /**
   * A probabilistic UNRESOLVED researcher pair in the LLM band that was sent to LLM adjudication
   * (`scholarchain.er.adjudication.Adjudicator`), whatever the adjudicated outcome.
   */
  case object LlmAdjudicated extends MatchPath("llm-adjudicated")

  val all: Vector[MatchPath] =
    Vector(ExactId, DeterministicBibliographic, Probabilistic, LlmAdjudicated, NotModeled)

  /** The rule every LLM-adjudicated decision carries (it marks the path). */
  val LlmAdjudicatedRule = "llm-adjudication.adjudicated"

  /**
   * The path of a written decision, recovered from its `rulesFired` (core MatchDecision has no path
   * field). None when the rules match no path of [[DecisionEngine]] or the adjudicator.
   */
  def fromRulesFired(rules: Vector[String]): Option[MatchPath] =
    if (rules.contains(LlmAdjudicatedRule)) Some(LlmAdjudicated)
    else if (rules.contains("work.exact-id-only")) {
      if (rules.exists(_.startsWith("exact-id."))) Some(ExactId) else Some(NotModeled)
    } else if (rules.contains("probabilistic.score")) Some(Probabilistic)
    else if (rules.exists(_.startsWith("deterministic."))) Some(DeterministicBibliographic)
    else if (rules.exists(r => r.startsWith("exact-id.") || r.startsWith("source-id.")))
      Some(ExactId)
    else None
}

/** The run identity stamped on every decision. `decidedAt` is the run's decision instant. */
final case class RunStamp(runId: String, decidedAt: String)

/** One validated decision with the metadata needed for per-path reporting. */
final case class Decided(
    decision: MatchDecision,
    kind: MatchCandidateKind,
    path: MatchPath,
    llmBandEligible: Boolean
)

/**
 * Decision rules, version [[ErPolicy.RulesVersion]] (`er-rules-v1`), applied in the order of the
 * evidence hierarchy. The first rule that applies decides.
 *
 * Researcher (mention) candidates:
 *
 *   1. Authoritative ID conflict (ORCID differs): CONFLICT. Never merged, whatever the other
 *      evidence says; the reason codes say whether non-ID evidence supported a merge.
 *   1. Authoritative ID agreement (same ORCID): ACCEPTED, unless the first initials differ, which
 *      is a CONFLICT (`EXACT_ID_NAME_CONTRADICTION`).
 *   1. Source ID agreement (OpenAlex author, Semantic Scholar author, or dblp person key) with no
 *      source ID disagreement and no first-initial contradiction: ACCEPTED.
 *   1. Deterministic bibliographic: two sources, the same work (equal title key and equal year),
 *      equal family name, compatible initials, and a compatible author sequence (with context:
 *      equal position and team size; without: J06 `coauthorJaccard` at least the configured
 *      minimum): ACCEPTED.
 *   1. Probabilistic: [[Scoring]] then [[Thresholds]]. A score at or above the accept threshold is
 *      UNRESOLVED instead of ACCEPTED when any source ID disagrees
 *      (`SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT`): a score never overrules a source's split.
 *
 * Work candidates (scope decision 1: work resolution stays exact-ID matching): authoritative ID
 * (DOI, arXiv) conflict gives CONFLICT, any ID agreement gives ACCEPTED, anything else gives
 * UNRESOLVED with `WORK_NOT_MODELED`.
 *
 * Confidence is the match score: the rule's configured confidence for an accepting rule, the
 * probabilistic score otherwise (for a CONFLICT it is the score of the non-ID evidence), and
 * `no-score-confidence` when there is no score. Decisions are pure functions of the candidate, the
 * context, the policy, and the run stamp.
 */
object DecisionEngine {
  val Producer = "entity-resolution.decide"

  private def code(s: IdScheme): String = s.token.toUpperCase(Locale.ROOT).replace('-', '_')

  private def j06(c: MatchCandidate, name: String): Option[Double] = c.featureMap.get(name)
  private def j06Flag(c: MatchCandidate, name: String): Boolean = j06(c, name).contains(1.0)

  /**
   * Removes from the agreements every scheme that also disagrees (a contradiction is a conflict).
   */
  private def conflictSafe(ids: IdComparison): IdComparison =
    IdComparison(ids.agreements.filterNot(ids.disagreements.contains), ids.disagreements)

  /** J06 flags of one authoritative scheme (both known, equal) as an IdComparison. */
  private def fromFlags(c: MatchCandidate, both: String, equal: String, s: IdScheme): IdComparison =
    if (!j06Flag(c, both)) IdComparison.none
    else if (j06Flag(c, equal)) IdComparison(Vector(s), Vector.empty)
    else IdComparison(Vector.empty, Vector(s))

  def personIds(c: MatchCandidate, ctx: EntityContext): IdComparison = {
    val context = (for {
      a <- ctx.mentions.get(c.entityA)
      b <- ctx.mentions.get(c.entityB)
    } yield ExactIds.compare(a.ids, b.ids, IdFamily.Person)).getOrElse(IdComparison.none)
    conflictSafe(context.merge(fromFlags(c, "orcidBothKnown", "orcidEqual", IdScheme.Orcid)))
  }

  def workIds(c: MatchCandidate, ctx: EntityContext): IdComparison = {
    val context = (for {
      a <- ctx.works.get(c.entityA)
      b <- ctx.works.get(c.entityB)
    } yield ExactIds.compare(a.ids, b.ids, IdFamily.Work)).getOrElse(IdComparison.none)
    conflictSafe(context.merge(fromFlags(c, "doiBothKnown", "doiEqual", IdScheme.Doi)))
  }

  /** Rule 4 (deterministic bibliographic) for a mention candidate. */
  def sameWorkSameAuthor(
      c: MatchCandidate,
      ctx: EntityContext,
      features: FeatureVector,
      ids: IdComparison,
      policy: ErPolicy
  ): Boolean = {
    val crossSource = c.sourceA != c.sourceB
    val initialsOk = features.get(ResearcherFeatures.InitialsCompatibility).forall(_ > 0.0)
    val namePresent = features.get(ResearcherFeatures.NameSimilarity).isDefined
    val bibliographic = PairView.of(c, ctx) match {
      case Some(p) =>
        p.a.name.family.nonEmpty && p.a.name.family == p.b.name.family &&
        p.workA.titleKey.nonEmpty && p.workA.titleKey == p.workB.titleKey &&
        p.workA.year.isDefined && p.workA.year == p.workB.year &&
        p.a.position == p.b.position && p.workA.teamSize == p.workB.teamSize
      case None =>
        j06Flag(c, "lastNameEqual") && j06(c, "titleTokenJaccard").contains(1.0) &&
        j06Flag(c, "yearKnown") && j06(c, "yearGap").contains(0.0) &&
        j06(c, "coauthorJaccard").exists(_ >= policy.deterministicMinCoauthorJaccard)
    }
    crossSource && ids.sourceDisagreements.isEmpty && initialsOk && namePresent && bibliographic
  }

  final private case class Outcome(
      decision: MatchOutcome,
      path: MatchPath,
      confidence: Double,
      rules: Vector[String],
      reasons: Vector[String],
      llmBand: Boolean
  )

  def decide(
      c: MatchCandidate,
      ctx: EntityContext,
      policy: ErPolicy,
      stamp: RunStamp
  ): Either[Vector[String], Decided] =
    c.kind match {
      case MatchCandidateKind.Mention =>
        val ids = personIds(c, ctx)
        val fv = ResearcherFeatures.extract(c, ctx, ids, policy.features)
        val sb = Scoring.score(fv, policy)
        val o = decideMention(c, ctx, policy, ids, fv, sb)
        val unavailable = fv.unavailable
          .filter(ResearcherFeatures.scored.contains)
          .map(n => "FEATURE_UNAVAILABLE_" + n.stripPrefix("er.").toUpperCase(Locale.ROOT))
        val features = j06Features(c) ++ fv.available.toMap ++ Map(
          "er.logOdds" -> sb.logOdds,
          "er.probability" -> sb.probability,
          "er.score" -> sb.score
        )
        build(
          c,
          policy,
          stamp,
          o.copy(
            rules = s"features.${fv.derivation}" +: o.rules,
            reasons = o.reasons ++ unavailable
          ),
          features
        )
      case MatchCandidateKind.Work =>
        build(c, policy, stamp, decideWork(c, ctx, policy), j06Features(c))
      case null => Left(Vector("candidate kind is missing"))
    }

  private def j06Features(c: MatchCandidate): Map[String, Double] =
    c.features.map { case (k, v) => ("j06." + k) -> v }.toMap

  private def decideMention(
      c: MatchCandidate,
      ctx: EntityContext,
      policy: ErPolicy,
      ids: IdComparison,
      fv: FeatureVector,
      sb: ScoreBreakdown
  ): Outcome = {
    val s = policy.settings
    val firstInitialsDiffer = fv.get(ResearcherFeatures.InitialsCompatibility).contains(0.0)
    val sourceDisagreeReasons = ids.sourceDisagreements.map(x => s"SOURCE_ID_DISAGREES_${code(x)}")
    if (ids.hasAuthoritativeConflict) {
      val supported = ids.agreements.nonEmpty || sb.score >= s.acceptThreshold
      Outcome(
        MatchOutcome.Conflict,
        MatchPath.ExactId,
        sb.score,
        ids.authoritativeDisagreements.map(x => s"exact-id.${x.token}.conflict"),
        Vector("AUTHORITATIVE_ID_CONFLICT") ++
          ids.authoritativeDisagreements.map(x => s"ID_CONFLICT_${code(x)}") ++
          ids.agreements.map(x => s"ID_AGREES_${code(x)}") :+
          (if (supported) "CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE"
           else "CONFLICT_NOT_SUPPORTED_BY_OTHER_EVIDENCE"),
        llmBand = false
      )
    } else if (ids.authoritativeAgreements.nonEmpty) {
      val agreeRules = ids.authoritativeAgreements.map(x => s"exact-id.${x.token}.agree")
      if (firstInitialsDiffer)
        Outcome(
          MatchOutcome.Conflict,
          MatchPath.ExactId,
          sb.score,
          agreeRules :+ "exact-id.name-contradiction",
          Vector("EXACT_ID_NAME_CONTRADICTION", "FIRST_INITIALS_DIFFER"),
          llmBand = false
        )
      else
        Outcome(
          MatchOutcome.Accepted,
          MatchPath.ExactId,
          policy.exactIdConfidence,
          agreeRules,
          ids.authoritativeAgreements
            .map(x => s"EXACT_ID_MATCH_${code(x)}") ++ sourceDisagreeReasons,
          llmBand = false
        )
    } else if (
      ids.sourceAgreements.nonEmpty && ids.sourceDisagreements.isEmpty && !firstInitialsDiffer
    )
      Outcome(
        MatchOutcome.Accepted,
        MatchPath.ExactId,
        policy.sourceIdConfidence,
        ids.sourceAgreements.map(x => s"source-id.${x.token}.agree"),
        ids.sourceAgreements.map(x => s"SOURCE_ID_MATCH_${code(x)}"),
        llmBand = false
      )
    else if (sameWorkSameAuthor(c, ctx, fv, ids, policy))
      Outcome(
        MatchOutcome.Accepted,
        MatchPath.DeterministicBibliographic,
        policy.deterministicConfidence,
        Vector("deterministic.same-work-same-author"),
        Vector("SAME_WORK_SAME_AUTHOR_SLOT"),
        llmBand = false
      )
    else {
      val byScore = Thresholds.classify(sb.score, s)
      // SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT: a source that separated the two people (different
      // dblp homonym numbers, different OpenAlex author IDs) is never overruled by a score: the
      // pair stays UNRESOLVED. Added in Phase 5 chunk A3 after looking at the system outputs of
      // the first real run, before any human review existed; no human-reviewed data was used.
      // Reason and evidence: docs/er-v1-policy.md, rule 5 guard.
      val blocked = byScore == MatchOutcome.Accepted && ids.sourceDisagreements.nonEmpty
      val outcome = if (blocked) MatchOutcome.Unresolved else byScore
      val band = outcome == MatchOutcome.Unresolved && Thresholds.inLlmBand(sb.score, s)
      val (rule, reason) = byScore match {
        case MatchOutcome.Accepted => ("threshold.accept", "SCORE_AT_OR_ABOVE_ACCEPT")
        case MatchOutcome.Rejected => ("threshold.reject", "SCORE_AT_OR_BELOW_REJECT")
        case _                     => ("threshold.unresolved", "SCORE_BETWEEN_THRESHOLDS")
      }
      val blockRule = if (blocked) Vector("source-id.disagreement.blocks-accept") else Vector()
      val blockReason = if (blocked) Vector("SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT") else Vector()
      Outcome(
        outcome,
        MatchPath.Probabilistic,
        sb.score,
        Vector("probabilistic.score", rule) ++ blockRule ++
          (if (band) Vector("llm-band.eligible") else Vector()),
        Vector(reason) ++ blockReason ++ (if (band) Vector("LLM_BAND_ELIGIBLE") else Vector()) ++
          (if (ids.sourceAgreements.nonEmpty) Vector("SOURCE_ID_AGREEMENT_NOT_DECISIVE")
           else Vector()) ++
          (if (firstInitialsDiffer) Vector("FIRST_INITIALS_DIFFER") else Vector()) ++
          sourceDisagreeReasons,
        band
      )
    }
  }

  private def decideWork(c: MatchCandidate, ctx: EntityContext, policy: ErPolicy): Outcome = {
    val ids = workIds(c, ctx)
    val base = Vector("work.exact-id-only")
    if (ids.hasAuthoritativeConflict)
      Outcome(
        MatchOutcome.Conflict,
        MatchPath.ExactId,
        policy.noScoreConfidence,
        base ++ ids.authoritativeDisagreements.map(x => s"exact-id.${x.token}.conflict"),
        Vector("AUTHORITATIVE_ID_CONFLICT") ++
          ids.authoritativeDisagreements.map(x => s"ID_CONFLICT_${code(x)}") ++
          ids.agreements.map(x => s"ID_AGREES_${code(x)}"),
        llmBand = false
      )
    else if (ids.agreements.nonEmpty) {
      val authoritative = ids.authoritativeAgreements.nonEmpty
      Outcome(
        MatchOutcome.Accepted,
        MatchPath.ExactId,
        if (authoritative) policy.exactIdConfidence else policy.sourceIdConfidence,
        base ++ ids.agreements.map(x => s"exact-id.${x.token}.agree"),
        ids.agreements.map(x => s"EXACT_ID_MATCH_${code(x)}"),
        llmBand = false
      )
    } else
      Outcome(
        MatchOutcome.Unresolved,
        MatchPath.NotModeled,
        policy.noScoreConfidence,
        base,
        Vector("WORK_NOT_MODELED", "NO_SCORE"),
        llmBand = false
      )
  }

  private def build(
      c: MatchCandidate,
      policy: ErPolicy,
      stamp: RunStamp,
      o: Outcome,
      features: Map[String, Double]
  ): Either[Vector[String], Decided] =
    for {
      id <- MatchDecisionId
        .of(c.entityA, c.entityB, policy.policyVersion, stamp.runId)
        .left
        .map(Vector(_))
      provenance = Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        c.candidateKey,
        c.provenance.snapshot,
        stamp.runId,
        Producer,
        Some(policy.provenanceVersion),
        Vector(c.entityA, c.entityB, c.workA, c.workB).distinct
      )
      decision = MatchDecision(
        SchemaVersions.MatchDecision.current,
        id,
        c.entityA,
        c.entityB,
        features,
        o.rules,
        o.decision,
        o.confidence,
        o.reasons,
        policy.policyVersion,
        None,
        None,
        stamp.decidedAt,
        stamp.runId,
        provenance
      )
      valid <- Wire.validate(decision).left.map(_.map(e => s"${e.path}: ${e.code} ${e.message}"))
    } yield Decided(valid, c.kind, o.path, o.llmBand)
}
