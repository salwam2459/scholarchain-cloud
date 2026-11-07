package scholarchain.er.policy

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.MatchOutcome
import scholarchain.er.TestData
import scholarchain.er.features.{FeatureVector, ResearcherFeatures}

class ScoringSpec extends AnyFunSuite {
  import ResearcherFeatures._

  private val policy = TestData.policy
  private val s = policy.settings

  private def fv(values: (String, Double)*): FeatureVector = {
    val m = values.toMap
    FeatureVector(all.map(n => n -> m.get(n)), "test")
  }

  // ---- thresholds

  test("accept threshold is inclusive") {
    assert(Thresholds.classify(s.acceptThreshold, s) == MatchOutcome.Accepted)
    assert(Thresholds.classify(math.nextDown(s.acceptThreshold), s) == MatchOutcome.Unresolved)
    assert(Thresholds.classify(1.0, s) == MatchOutcome.Accepted)
  }

  test("reject threshold is inclusive") {
    assert(Thresholds.classify(s.rejectThreshold, s) == MatchOutcome.Rejected)
    assert(Thresholds.classify(math.nextUp(s.rejectThreshold), s) == MatchOutcome.Unresolved)
    assert(Thresholds.classify(0.0, s) == MatchOutcome.Rejected)
  }

  test("the LLM band is inclusive at both ends and lies inside the unresolved range") {
    assert(Thresholds.inLlmBand(s.llmBandMin, s))
    assert(Thresholds.inLlmBand(s.llmBandMax, s))
    assert(!Thresholds.inLlmBand(math.nextDown(s.llmBandMin), s))
    assert(!Thresholds.inLlmBand(math.nextUp(s.llmBandMax), s))
  }

  // ---- scoring

  test("no evidence leaves the prior; missing features are not counted as non-matches") {
    val b = Scoring.score(fv(), policy)
    assert(b.logOdds == policy.priorLogOdds)
    assert(b.contributions.isEmpty)
    assert(b.reliability == 1.0)
  }

  test("each feature adds match * f - nonMatch * (1 - f)") {
    val w = policy.weights(CoauthorOverlap)
    val b = Scoring.score(fv(CoauthorOverlap -> 0.5), policy)
    assert(
      b.contributions == Vector(CoauthorOverlap -> (w.matchWeight * 0.5 - w.nonMatchWeight * 0.5))
    )
    assert(math.abs(b.probability - 1.0 / (1.0 + math.exp(-b.logOdds))) < 1e-12)
  }

  test("source reliability shrinks the score toward 0.5") {
    val full = Scoring.score(fv(CoauthorOverlap -> 1.0, NameSimilarity -> 1.0), policy)
    val shrunk = Scoring.score(
      fv(CoauthorOverlap -> 1.0, NameSimilarity -> 1.0, SourceReliability -> 0.5),
      policy
    )
    assert(full.score > shrunk.score && shrunk.score > 0.5)
    assert(math.abs(shrunk.score - (0.5 + (full.probability - 0.5) * 0.5)) < 1e-12)
  }

  test("non-scored features (ORCID agreement) add no evidence") {
    assert(Scoring.score(fv(OrcidAgreement -> 1.0), policy).logOdds == policy.priorLogOdds)
  }

  test("an identical name alone stays unresolved (a matching name is not identity)") {
    val b = Scoring.score(
      fv(NameSimilarity -> 1.0, InitialsCompatibility -> 1.0, SourceReliability -> 1.0),
      policy
    )
    assert(Thresholds.classify(b.score, s) == MatchOutcome.Unresolved)
  }

  test("different first initials push a same-family pair to rejection") {
    val b = Scoring.score(fv(NameSimilarity -> 0.0, InitialsCompatibility -> 0.0), policy)
    assert(Thresholds.classify(b.score, s) == MatchOutcome.Rejected)
  }

  test("an identical name with two shared coauthors in the same venue is accepted") {
    val b = Scoring.score(
      fv(
        NameSimilarity -> 1.0,
        InitialsCompatibility -> 1.0,
        CoauthorOverlap -> 1.0,
        VenueCompatibility -> 1.0
      ),
      policy
    )
    assert(Thresholds.classify(b.score, s) == MatchOutcome.Accepted)
  }

  test("scoring is deterministic") {
    val v = fv(NameSimilarity -> 0.87, TitleSimilarity -> 0.3, YearProximity -> 0.6)
    assert(Scoring.score(v, policy) == Scoring.score(v, policy))
  }
}
