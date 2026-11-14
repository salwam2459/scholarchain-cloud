package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

import SortedKeyCodecs._

/**
 * One auditable entity-resolution decision (docs/course/spec.md, "Entity linkage policy").
 *
 * `decisionId` must equal [[MatchDecisionId.ofDecision]] of the record: the policy-stage formula
 * [[MatchDecisionId.of]](sourceId, targetId, policyVersion, runId) when `modelVersion` and
 * `promptVersion` are absent, and the adjudicated formula [[MatchDecisionId.adjudicated]](sourceId,
 * targetId, policyVersion, runId, modelVersion, promptVersion) when an LLM adjudicated (both set).
 * Exactly one of the two holds: setting only one of `modelVersion` and `promptVersion` is invalid.
 * `confidence` is in [0, 1]; `features` values are finite and their keys are written in ascending
 * order on the wire. `runId` identifies the run attempt, so two attempts with identical inputs give
 * different decision IDs. `decidedAt` is an ISO-8601 UTC instant (it is recorded, but it is not
 * part of any ID). `runId` must equal `provenance.runId`. The thresholds that map confidence to an
 * outcome are entity-resolution policy and live in configuration, not here.
 *
 * Versions: `match-decision-v2` is current. `match-decision-v1` (same JSON shape) is accepted only
 * for policy-stage decisions, whose ID formula did not change; a v1 record with `modelVersion` or
 * `promptVersion` set is rejected, because under v1 an adjudication carried its base decision's ID.
 */
final case class MatchDecision(
    schemaVersion: String,
    decisionId: String,
    sourceId: String,
    targetId: String,
    features: Map[String, Double],
    rulesFired: Vector[String],
    decision: MatchOutcome,
    confidence: Double,
    reasonCodes: Vector[String],
    policyVersion: String,
    modelVersion: Option[String],
    promptVersion: Option[String],
    decidedAt: String,
    runId: String,
    provenance: Provenance
)

object MatchDecision {
  implicit val rw: ReadWriter[MatchDecision] = macroRW

  implicit val validator: Validator[MatchDecision] = Validator.instance[MatchDecision] {
    (d, path) =>
      import Checks._
      schemaVersion(s"$path.schemaVersion", d.schemaVersion, SchemaVersions.MatchDecision) ++
        stableId(s"$path.decisionId", d.decisionId, Vector(IdNamespace.MatchDecision)) ++
        nonEmpty(s"$path.sourceId", d.sourceId) ++
        nonEmpty(s"$path.targetId", d.targetId) ++
        numberMap(s"$path.features", d.features) ++
        each(s"$path.rulesFired", d.rulesFired)((r, at) => nonEmpty(at, r)) ++
        present(s"$path.decision", d.decision) ++
        confidence(s"$path.confidence", d.confidence) ++
        each(s"$path.reasonCodes", d.reasonCodes)((r, at) => nonEmpty(at, r)) ++
        nonEmpty(s"$path.policyVersion", d.policyVersion) ++
        optionalNonEmpty(s"$path.modelVersion", d.modelVersion) ++
        optionalNonEmpty(s"$path.promptVersion", d.promptVersion) ++
        instant(s"$path.decidedAt", d.decidedAt) ++
        stableId(s"$path.runId", d.runId, Vector(IdNamespace.Run)) ++
        when(
          (d.modelVersion ne null) && (d.promptVersion ne null) &&
            d.modelVersion.isDefined != d.promptVersion.isDefined
        )(
          error(
            s"$path.promptVersion",
            ValidationCode.InvalidValue,
            "modelVersion and promptVersion must be set together (an LLM adjudication)"
          )
        ) ++
        when(
          d.schemaVersion == SchemaVersions.MatchDecisionV1 &&
            ((d.modelVersion ne null) && d.modelVersion.isDefined ||
              (d.promptVersion ne null) && d.promptVersion.isDefined)
        )(
          error(
            s"$path.schemaVersion",
            ValidationCode.UnsupportedSchemaVersion,
            s"an adjudicated MatchDecision must be ${SchemaVersions.MatchDecisionV2}; " +
              s"${SchemaVersions.MatchDecisionV1} is accepted only for policy-stage decisions"
          )
        ) ++
        when(
          StableId.isWellFormed(d.decisionId) && (d.sourceId ne null) && (d.targetId ne null) &&
            (d.policyVersion ne null) && (d.modelVersion ne null) && (d.promptVersion ne null) &&
            d.modelVersion.isDefined == d.promptVersion.isDefined
        )(
          recomputedId(s"$path.decisionId", d.decisionId, MatchDecisionId.ofDecision(d))
        ) ++
        when((d.provenance ne null) && d.provenance.runId != d.runId)(
          error(s"$path.runId", ValidationCode.InvalidValue, "runId differs from provenance.runId")
        ) ++
        provenance(s"$path.provenance", d.provenance)
  }
}
