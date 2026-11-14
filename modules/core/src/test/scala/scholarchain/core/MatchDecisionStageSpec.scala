package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

/**
 * Phase 11 (repair 01, finding R2): a policy decision and the LLM adjudication that supersedes it
 * in the same run must not share a decision ID (and so an EntityLinkCache key). The
 * match-decision-v2 ID binds the decision stage plus the adjudication's model and prompt versions.
 */
class MatchDecisionStageSpec extends AnyFunSuite {
  import Fixtures._

  private val Model = "synthetic-model-1"
  private val Prompt = "er-adjudication-prompt-1"

  private def errors(d: MatchDecision): Vector[ValidationError] = MatchDecision.validator.errors(d)

  private def codes(d: MatchDecision): Set[ValidationCode] = errors(d).map(_.code).toSet

  test("R2: a base UNRESOLVED and its adjudicated ACCEPTED decision get different IDs") {
    val base = matchDecision.copy(decision = MatchOutcome.Unresolved, confidence = 0.6)
    assert(errors(base).isEmpty, errors(base))
    val adjudicated = adjudicatedDecision
    assert(adjudicated.sourceId == base.sourceId && adjudicated.targetId == base.targetId)
    assert(adjudicated.policyVersion == base.policyVersion && adjudicated.runId == base.runId)
    assert(errors(adjudicated).isEmpty, errors(adjudicated))
    assert(adjudicated.decisionId != base.decisionId)
  }

  test("R2: the policy-stage formula is the v1 formula, unchanged") {
    assert(
      ok(MatchDecisionId.of(mention1.mentionId, researcherA, ErPolicy, runId)) ==
        "match-decision:v1:adb44b0713f0e94aafead90469520d32aae1c6dad88bd7595ea2f5e163ed318f"
    )
    assert(MatchDecisionId.ofDecision(matchDecision) == Right(matchDecision.decisionId))
  }

  test("R2: the adjudicated ID matches the printf | sha256sum oracle") {
    // printf 'match-decision\x1fv1\x1f<mention1>\x1f<researcherA>\x1fer-policy-1\x1f<runId>
    //   \x1fllm-adjudication\x1fsynthetic-model-1\x1fer-adjudication-prompt-1' | sha256sum
    val id = ok(
      MatchDecisionId.adjudicated(mention1.mentionId, researcherA, ErPolicy, runId, Model, Prompt)
    )
    assert(
      id == "match-decision:v1:9d0a0a1d9c553597475c686431b2e62dc554970f738698bf5dd7d9e378f83bf0"
    )
    assert(MatchDecisionId.ofDecision(adjudicatedDecision) == Right(id))
  }

  test("R2: the adjudicated ID binds the model version and the prompt version") {
    val base = ok(
      MatchDecisionId.adjudicated(mention1.mentionId, researcherA, ErPolicy, runId, Model, Prompt)
    )
    val otherModel =
      ok(
        MatchDecisionId.adjudicated(mention1.mentionId, researcherA, ErPolicy, runId, "m2", Prompt)
      )
    val otherPrompt =
      ok(MatchDecisionId.adjudicated(mention1.mentionId, researcherA, ErPolicy, runId, Model, "p2"))
    val otherRun =
      ok(
        MatchDecisionId.adjudicated(
          mention1.mentionId,
          researcherA,
          ErPolicy,
          runId2,
          Model,
          Prompt
        )
      )
    assert(Set(base, otherModel, otherPrompt, otherRun).size == 4)
    assert(StableId.isWellFormed(base, Vector(IdNamespace.MatchDecision)))
  }

  test("R2: an adjudicated decision carrying its base decision's ID is rejected") {
    val stale = adjudicatedDecision.copy(decisionId = matchDecision.decisionId)
    assert(codes(stale).contains(ValidationCode.IdMismatch), errors(stale))
    val wire = Wire.decode[MatchDecision](Wire.encode(stale))
    assert(wire.left.toOption.exists(_.exists(_.code == ValidationCode.IdMismatch)))
  }

  test("R2: a policy decision carrying an adjudicated ID is rejected") {
    val swapped = matchDecision.copy(decisionId = adjudicatedDecision.decisionId)
    assert(codes(swapped).contains(ValidationCode.IdMismatch), errors(swapped))
  }

  test("R2: modelVersion and promptVersion must be set together") {
    val onlyModel = adjudicatedDecision.copy(promptVersion = None)
    val onlyPrompt = adjudicatedDecision.copy(modelVersion = None)
    Vector(onlyModel, onlyPrompt).foreach { d =>
      assert(codes(d).contains(ValidationCode.InvalidValue), errors(d))
      assert(MatchDecisionId.ofDecision(d).isLeft)
    }
    assert(
      MatchDecisionId
        .adjudicated(mention1.mentionId, researcherA, ErPolicy, runId, " ", Prompt)
        .isLeft
    )
    assert(
      MatchDecisionId
        .adjudicated(mention1.mentionId, researcherA, ErPolicy, runId, Model, "")
        .isLeft
    )
  }

  test("R2: v2 is current; v1 is accepted for policy-stage decisions only") {
    assert(SchemaVersions.MatchDecision.current == "match-decision-v2")
    assert(SchemaVersions.MatchDecision.accepted == Set("match-decision-v1", "match-decision-v2"))
    val v1Policy = matchDecision.copy(schemaVersion = SchemaVersions.MatchDecisionV1)
    assert(errors(v1Policy).isEmpty, errors(v1Policy))
    val v1Adjudicated = adjudicatedDecision.copy(schemaVersion = SchemaVersions.MatchDecisionV1)
    assert(codes(v1Adjudicated).contains(ValidationCode.UnsupportedSchemaVersion))
    // A v1 adjudicated record as written before v2 (it carries its base decision's ID).
    val legacy = v1Adjudicated.copy(decisionId = matchDecision.decisionId)
    assert(codes(legacy).contains(ValidationCode.UnsupportedSchemaVersion), errors(legacy))
    assert(
      codes(matchDecision.copy(schemaVersion = "match-decision-v3"))
        .contains(ValidationCode.UnsupportedSchemaVersion)
    )
  }
}
