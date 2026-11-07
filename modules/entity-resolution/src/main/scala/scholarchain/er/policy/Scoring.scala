package scholarchain.er.policy

import scholarchain.core.MatchOutcome
import scholarchain.core.config.EntityResolutionSettings
import scholarchain.er.features.{FeatureVector, ResearcherFeatures}

/** The score of one candidate and how it was formed. */
final case class ScoreBreakdown(
    logOdds: Double,
    probability: Double,
    reliability: Double,
    score: Double,
    contributions: Vector[(String, Double)]
)

/**
 * The er-v1 scoring policy (a Fellegi-Sunter style log-odds sum).
 *
 * logOdds = prior + sum over available scored features of (match * f - nonMatch * (1 - f));
 * probability = 1 / (1 + exp(-logOdds)); score = 0.5 + (probability - 0.5) * reliability, where
 * reliability is `er.sourceReliability` (1.0 when unavailable is never used: the policy loader
 * requires a reliability for every source). An unavailable feature adds nothing, so missing
 * evidence leaves the score near the prior instead of counting as a non-match. `StrictMath` keeps
 * the result identical on every JVM.
 */
object Scoring {

  def score(features: FeatureVector, policy: ErPolicy): ScoreBreakdown = {
    val contributions = ResearcherFeatures.scored.flatMap { name =>
      for {
        f <- features.get(name)
        w <- policy.weights.get(name)
      } yield name -> (w.matchWeight * f - w.nonMatchWeight * (1.0 - f))
    }
    val logOdds = policy.priorLogOdds + contributions.map(_._2).sum
    val p = 1.0 / (1.0 + StrictMath.exp(-logOdds))
    val reliability = features.get(ResearcherFeatures.SourceReliability).getOrElse(1.0)
    ScoreBreakdown(logOdds, p, reliability, 0.5 + (p - 0.5) * reliability, contributions)
  }
}

/**
 * Threshold mapping (rules version `er-rules-v1`). Both thresholds are inclusive:
 *
 *   - ACCEPTED when score >= acceptThreshold;
 *   - REJECTED when score <= rejectThreshold;
 *   - UNRESOLVED otherwise (rejectThreshold < score < acceptThreshold).
 *
 * The loader requires rejectThreshold < acceptThreshold, so no score is both. An UNRESOLVED score
 * in [llmBandMin, llmBandMax] is eligible for later bounded adjudication.
 */
object Thresholds {

  def classify(score: Double, s: EntityResolutionSettings): MatchOutcome =
    if (score >= s.acceptThreshold) MatchOutcome.Accepted
    else if (score <= s.rejectThreshold) MatchOutcome.Rejected
    else MatchOutcome.Unresolved

  def inLlmBand(score: Double, s: EntityResolutionSettings): Boolean =
    score >= s.llmBandMin && score <= s.llmBandMax
}
