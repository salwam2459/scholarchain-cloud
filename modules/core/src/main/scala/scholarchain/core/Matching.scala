package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

import SortedKeyCodecs._

/**
 * One auditable entity-resolution decision (docs/course/spec.md, "Entity linkage policy").
 *
 * `decisionId` must equal [[MatchDecisionId.of]](sourceId, targetId, policyVersion, runId).
 * `confidence` is in [0, 1]; `features` values are finite and their keys are written in ascending
 * order on the wire. `runId` identifies the run attempt, so two attempts with identical inputs give
 * different decision IDs. `decidedAt` is an ISO-8601 UTC instant (it is recorded, but it is not
 * part of any ID). `modelVersion` and `promptVersion` are set when an LLM adjudicated. `runId` must
 * equal `provenance.runId`. The thresholds that map confidence to an outcome are entity-resolution
 * policy and live in configuration, not here.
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
          StableId.isWellFormed(d.decisionId) && (d.sourceId ne null) && (d.targetId ne null) &&
            (d.policyVersion ne null)
        )(
          recomputedId(
            s"$path.decisionId",
            d.decisionId,
            MatchDecisionId.of(d.sourceId, d.targetId, d.policyVersion, d.runId)
          )
        ) ++
        when((d.provenance ne null) && d.provenance.runId != d.runId)(
          error(s"$path.runId", ValidationCode.InvalidValue, "runId differs from provenance.runId")
        ) ++
        provenance(s"$path.provenance", d.provenance)
  }
}
