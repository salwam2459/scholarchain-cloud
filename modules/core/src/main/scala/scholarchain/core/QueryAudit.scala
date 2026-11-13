package scholarchain.core

import scholarchain.core.config.RuntimeBounds
import upickle.default.{macroRW, ReadWriter}

/**
 * The audited resolution of one requested researcher name (component of [[QueryAudit]]).
 *
 * The name itself is not repeated: resolution `i` belongs to `plan.researcherNames(i)`.
 * `researcherId` is set exactly when `status` is RESOLVED. `candidateIds` are distinct researcher
 * IDs (non-empty for AMBIGUOUS). `reasons` are producer codes (core tokens) that explain the
 * status; AMBIGUOUS and ABSTAINED state at least one.
 */
final case class NameResolutionAudit(
    status: NameResolutionStatus,
    researcherId: Option[String],
    candidateIds: Vector[String],
    reasons: Vector[String]
)

object NameResolutionAudit {
  implicit val rw: ReadWriter[NameResolutionAudit] = macroRW

  implicit val validator: Validator[NameResolutionAudit] =
    Validator.instance[NameResolutionAudit] { (r, path) =>
      import Checks._
      val researcher = IdNamespace.researcherNamespaces
      val status = r.status
      present(s"$path.status", status) ++
        optionalStableId(s"$path.researcherId", r.researcherId, researcher) ++
        each(s"$path.candidateIds", r.candidateIds)((id, at) => stableId(at, id, researcher)) ++
        distinct(s"$path.candidateIds", r.candidateIds) ++
        each(s"$path.reasons", r.reasons)((c, at) => token(at, c)) ++
        when(
          (status ne null) && (r.researcherId ne null) &&
            (status == NameResolutionStatus.Resolved) != r.researcherId.isDefined
        )(
          error(
            s"$path.researcherId",
            ValidationCode.InvalidValue,
            s"a researcher ID is set exactly when the status is " +
              s"${NameResolutionStatus.Resolved.wire} (status ${status.wire})"
          )
        ) ++
        when(
          status == NameResolutionStatus.Ambiguous && (r.candidateIds ne null) &&
            r.candidateIds.isEmpty
        )(
          error(
            s"$path.candidateIds",
            ValidationCode.MissingField,
            "an AMBIGUOUS resolution keeps its candidates"
          )
        ) ++
        when(
          (status ne null) && status != NameResolutionStatus.Resolved && (r.reasons ne null) &&
            r.reasons.isEmpty
        )(
          error(s"$path.reasons", ValidationCode.MissingField, s"a ${status.wire} needs a reason")
        )
    }
}

/**
 * Token counts of one model stage (component of [[QueryAudit]]). `attempts` is the number of model
 * calls (0 when the stage did not call a model, in which case every count is 0 or absent).
 * `estimatedPromptTokens` is the producer's estimate summed over the attempts; the reported counts
 * are what the model client returned, summed, and absent when any attempt did not report one.
 */
final case class StageTokenUsage(
    stage: String,
    attempts: Int,
    estimatedPromptTokens: Long,
    reportedInputTokens: Option[Long],
    reportedOutputTokens: Option[Long]
)

object StageTokenUsage {
  implicit val rw: ReadWriter[StageTokenUsage] = macroRW

  implicit val validator: Validator[StageTokenUsage] = Validator.instance[StageTokenUsage] {
    (t, path) =>
      import Checks._
      def reported(field: String, v: Option[Long]): Errors =
        if (v eq null) present(s"$path.$field", v)
        else v.fold(none)(n => atLeast(s"$path.$field", n, 0L))
      token(s"$path.stage", t.stage) ++
        atLeast(s"$path.attempts", t.attempts.toLong, 0L) ++
        atLeast(s"$path.estimatedPromptTokens", t.estimatedPromptTokens, 0L) ++
        reported("reportedInputTokens", t.reportedInputTokens) ++
        reported("reportedOutputTokens", t.reportedOutputTokens) ++
        when(
          t.attempts == 0 && (t.estimatedPromptTokens != 0L ||
            (t.reportedInputTokens ne null) && t.reportedInputTokens.isDefined ||
            (t.reportedOutputTokens ne null) && t.reportedOutputTokens.isDefined)
        )(
          error(
            s"$path.attempts",
            ValidationCode.InvalidValue,
            "a stage with no model attempt has no token counts"
          )
        )
  }
}

/** Wall-clock milliseconds of one runtime stage (component of [[QueryAudit]]). */
final case class StageLatency(stage: String, millis: Long)

object StageLatency {
  implicit val rw: ReadWriter[StageLatency] = macroRW

  implicit val validator: Validator[StageLatency] = Validator.instance[StageLatency] { (s, path) =>
    import Checks._
    token(s"$path.stage", s.stage) ++ atLeast(s"$path.millis", s.millis, 0L)
  }
}

/**
 * The verification outcome of one drafted claim (component of [[QueryAudit]]). The claim text is
 * not stored: `textSha256` (`sha256:<64 lowercase hex>`) binds the exact text that was checked.
 * `codes` are the verifier's codes (core tokens).
 */
final case class ClaimVerificationAudit(
    claimId: String,
    status: VerificationStatus,
    codes: Vector[String],
    textSha256: String
)

object ClaimVerificationAudit {
  implicit val rw: ReadWriter[ClaimVerificationAudit] = macroRW

  implicit val validator: Validator[ClaimVerificationAudit] =
    Validator.instance[ClaimVerificationAudit] { (c, path) =>
      import Checks._
      token(s"$path.claimId", c.claimId) ++
        present(s"$path.status", c.status) ++
        each(s"$path.codes", c.codes)((x, at) => token(at, x)) ++
        (if (c.textSha256 eq null) present(s"$path.textSha256", c.textSha256)
         else contentHash(s"$path.textSha256", Some(c.textSha256)))
    }
}

/**
 * The durable audit record of one runtime query (`query-audit-v1`, Phase 9 audit stage). One record
 * is written for every query, including queries that end without a plan or without an evidence
 * bundle. Its key is (`sessionId`, `queryId`).
 *
 * Content rule: the record holds no answer text, no claim text, no model output, and no model
 * reasoning; answer and claims are bound only by SHA-256 content hashes. The only free text is the
 * untrusted user text inside `plan` (data, never instructions). It holds no secret.
 *
 * Provenance (mandatory, no exemption): `sourceDataset` is SCHOLARCHAIN and `sourceRecordId` is
 * `queryId`; `runId` is the `run:v1:` ID of the runtime query attempt and `snapshot` the serving
 * snapshot label, both supplied by the producer.
 *
 * Shape rules (checked by the validator):
 *
 *   - Without a plan, `plannerRefusal` is non-empty, there are no resolutions and no bundle, and
 *     the query abstained. With a plan, `plannerRefusal` is empty, `plan.queryId == queryId`, and
 *     there is one resolution per `plan.researcherNames` entry, in order.
 *   - `resolvedResearcherIds` equals the RESOLVED researcher IDs of `resolutions`, in order.
 *   - Without a bundle, `evidenceIds`, `metricVersions`, `graphRunIds`, `semanticRunIds`, and
 *     `claims` are empty and there is no answer. With one, `evidenceIds` is non-empty, distinct, at
 *     most `plan.limits.maxEvidenceItems`, and `evidenceBundleId` equals
 *     [[EvidenceBundleId.of]](queryId, evidenceIds).
 *   - `citedEvidenceIds` is a distinct subset of `evidenceIds` and is empty without an answer. Each
 *     run-ID list has at most as many entries as `evidenceIds`.
 *   - `overallStatus` and `answerSha256` are both set (there is an answer) or both absent. An
 *     answer needs a bundle. `claims` are only present with an answer. Claim IDs are distinct.
 *   - `abstained` holds exactly when `abstentionReasons` is non-empty; a query that did not abstain
 *     has an answer.
 *   - Version lists, token stages, and latency stages are distinct; every stage latency is at most
 *     `latencyMillis`.
 *
 * Configured bounds are checked by [[QueryAudit.checkBounds]].
 */
final case class QueryAudit(
    schemaVersion: String,
    sessionId: String,
    queryId: String,
    plan: Option[QueryPlan],
    plannerRefusal: Vector[String],
    resolutions: Vector[NameResolutionAudit],
    resolvedResearcherIds: Vector[String],
    evidenceBundleId: Option[String],
    evidenceIds: Vector[String],
    citedEvidenceIds: Vector[String],
    metricVersions: Vector[String],
    graphRunIds: Vector[String],
    semanticRunIds: Vector[String],
    promptVersions: Vector[String],
    promptTemplateHashes: Vector[String],
    modelVersions: Vector[String],
    stageVersions: Vector[String],
    tokens: Vector[StageTokenUsage],
    latencyMillis: Long,
    stageLatencyMillis: Vector[StageLatency],
    overallStatus: Option[VerificationStatus],
    claims: Vector[ClaimVerificationAudit],
    abstained: Boolean,
    abstentionReasons: Vector[String],
    answerSha256: Option[String],
    provenance: Provenance
)

object QueryAudit {
  implicit val rw: ReadWriter[QueryAudit] = macroRW

  private def nullFree[A <: AnyRef](v: Vector[A]): Boolean = (v ne null) && !v.contains(null)

  implicit val validator: Validator[QueryAudit] = Validator.instance[QueryAudit] { (a, path) =>
    import Checks._
    val evidenceNs = Vector(IdNamespace.Evidence)
    val runNs = Vector(IdNamespace.Run)

    def nonEmptyList(field: String, v: Vector[String]): Errors =
      each(s"$path.$field", v)((x, at) => nonEmpty(at, x)) ++ distinct(s"$path.$field", v)
    def mustBeEmpty(field: String, size: Int, why: String): Errors =
      when(size > 0)(error(s"$path.$field", ValidationCode.InvalidValue, why))

    val fieldErrors =
      schemaVersion(s"$path.schemaVersion", a.schemaVersion, SchemaVersions.QueryAudit) ++
        token(s"$path.sessionId", a.sessionId) ++
        token(s"$path.queryId", a.queryId) ++
        (if (a.plan eq null) present(s"$path.plan", a.plan)
         else a.plan.fold(none)(p => nested(s"$path.plan", p))) ++
        each(s"$path.plannerRefusal", a.plannerRefusal)((c, at) => token(at, c)) ++
        each(s"$path.resolutions", a.resolutions)((r, at) => nested(at, r)) ++
        each(s"$path.resolvedResearcherIds", a.resolvedResearcherIds)((id, at) =>
          stableId(at, id, IdNamespace.researcherNamespaces)
        ) ++
        optionalStableId(
          s"$path.evidenceBundleId",
          a.evidenceBundleId,
          Vector(IdNamespace.EvidenceBundle)
        ) ++
        each(s"$path.evidenceIds", a.evidenceIds)((id, at) => stableId(at, id, evidenceNs)) ++
        distinct(s"$path.evidenceIds", a.evidenceIds) ++
        each(s"$path.citedEvidenceIds", a.citedEvidenceIds)((id, at) =>
          stableId(at, id, evidenceNs)
        ) ++
        distinct(s"$path.citedEvidenceIds", a.citedEvidenceIds) ++
        nonEmptyList("metricVersions", a.metricVersions) ++
        each(s"$path.graphRunIds", a.graphRunIds)((id, at) => stableId(at, id, runNs)) ++
        distinct(s"$path.graphRunIds", a.graphRunIds) ++
        each(s"$path.semanticRunIds", a.semanticRunIds)((id, at) => stableId(at, id, runNs)) ++
        distinct(s"$path.semanticRunIds", a.semanticRunIds) ++
        nonEmptyList("promptVersions", a.promptVersions) ++
        each(s"$path.promptTemplateHashes", a.promptTemplateHashes)((h, at) =>
          if (h eq null) present(at, h) else contentHash(at, Some(h))
        ) ++
        distinct(s"$path.promptTemplateHashes", a.promptTemplateHashes) ++
        nonEmptyList("modelVersions", a.modelVersions) ++
        nonEmptyList("stageVersions", a.stageVersions) ++
        each(s"$path.tokens", a.tokens)((t, at) => nested(at, t)) ++
        distinct(
          s"$path.tokens",
          if (nullFree(a.tokens)) a.tokens.map(_.stage) else Vector.empty
        ) ++
        atLeast(s"$path.latencyMillis", a.latencyMillis, 0L) ++
        each(s"$path.stageLatencyMillis", a.stageLatencyMillis)((s, at) => nested(at, s)) ++
        distinct(
          s"$path.stageLatencyMillis",
          if (nullFree(a.stageLatencyMillis)) a.stageLatencyMillis.map(_.stage) else Vector.empty
        ) ++
        present(s"$path.overallStatus", a.overallStatus) ++
        each(s"$path.claims", a.claims)((c, at) => nested(at, c)) ++
        distinct(
          s"$path.claims",
          if (nullFree(a.claims)) a.claims.map(_.claimId) else Vector.empty
        ) ++
        each(s"$path.abstentionReasons", a.abstentionReasons)((c, at) => token(at, c)) ++
        contentHash(s"$path.answerSha256", a.answerSha256) ++
        provenance(s"$path.provenance", a.provenance)

    // Cross-field rules run only on a record whose fields are present (null fields are already
    // reported above).
    val shapeErrors =
      if (
        (a.plan eq null) || !nullFree(a.plannerRefusal) || !nullFree(a.resolutions) ||
        !nullFree(a.resolvedResearcherIds) || (a.evidenceBundleId eq null) ||
        !nullFree(a.evidenceIds) || !nullFree(a.citedEvidenceIds) ||
        !nullFree(a.metricVersions) || !nullFree(a.graphRunIds) || !nullFree(a.semanticRunIds) ||
        !nullFree(a.stageLatencyMillis) || (a.overallStatus eq null) || !nullFree(a.claims) ||
        !nullFree(a.abstentionReasons) || (a.answerSha256 eq null) || (a.queryId eq null)
      ) none
      else {
        val hasAnswer = a.answerSha256.isDefined
        val hasBundle = a.evidenceBundleId.isDefined
        val noBundle = "must be empty without an evidence bundle"
        val planErrors = a.plan match {
          case None =>
            when(a.plannerRefusal.isEmpty)(
              error(
                s"$path.plannerRefusal",
                ValidationCode.MissingField,
                "a query without a plan states the planner's refusal"
              )
            ) ++
              mustBeEmpty("resolutions", a.resolutions.size, "must be empty without a plan") ++
              when(hasBundle)(
                error(
                  s"$path.evidenceBundleId",
                  ValidationCode.InvalidValue,
                  "an evidence bundle needs a plan"
                )
              ) ++
              when(!a.abstained)(
                error(s"$path.abstained", ValidationCode.InvalidValue, "a refused plan abstains")
              )
          case Some(p) =>
            mustBeEmpty(
              "plannerRefusal",
              a.plannerRefusal.size,
              "a planned query has no planner refusal"
            ) ++
              when(p.queryId != a.queryId)(
                error(s"$path.plan.queryId", ValidationCode.InvalidValue, "differs from queryId")
              ) ++
              when((p.researcherNames ne null) && a.resolutions.size != p.researcherNames.size)(
                error(
                  s"$path.resolutions",
                  ValidationCode.InvalidValue,
                  s"${a.resolutions.size} resolutions for ${p.researcherNames.size} plan names"
                )
              ) ++
              when((p.limits ne null) && a.evidenceIds.size > p.limits.maxEvidenceItems)(
                error(
                  s"$path.evidenceIds",
                  ValidationCode.InvalidValue,
                  s"${a.evidenceIds.size} exceeds the plan's maxEvidenceItems " +
                    s"${p.limits.maxEvidenceItems}"
                )
              )
        }
        val resolvedIds =
          if (a.resolutions.exists(_.researcherId eq null)) a.resolvedResearcherIds
          else a.resolutions.flatMap(_.researcherId)
        val resolutionErrors =
          when(a.resolvedResearcherIds != resolvedIds)(
            error(
              s"$path.resolvedResearcherIds",
              ValidationCode.InvalidValue,
              "must equal the RESOLVED researcher IDs of resolutions, in order"
            )
          )
        val bundleErrors = a.evidenceBundleId match {
          case None =>
            mustBeEmpty("evidenceIds", a.evidenceIds.size, noBundle) ++
              mustBeEmpty("metricVersions", a.metricVersions.size, noBundle) ++
              mustBeEmpty("graphRunIds", a.graphRunIds.size, noBundle) ++
              mustBeEmpty("semanticRunIds", a.semanticRunIds.size, noBundle) ++
              mustBeEmpty("claims", a.claims.size, noBundle) ++
              when(hasAnswer)(
                error(
                  s"$path.answerSha256",
                  ValidationCode.InvalidValue,
                  "an answer needs a bundle"
                )
              )
          case Some(bid) =>
            when(a.evidenceIds.isEmpty)(
              error(s"$path.evidenceIds", ValidationCode.MissingField, "a bundle has evidence")
            ) ++
              when(
                StableId.isWellFormed(bid, Vector(IdNamespace.EvidenceBundle)) &&
                  a.evidenceIds.nonEmpty &&
                  a.evidenceIds.forall(StableId.isWellFormed(_, evidenceNs))
              )(
                recomputedId(
                  s"$path.evidenceBundleId",
                  bid,
                  EvidenceBundleId.of(a.queryId, a.evidenceIds)
                )
              )
        }
        val inBundle = a.evidenceIds.toSet
        val citationErrors =
          a.citedEvidenceIds.zipWithIndex.flatMap { case (id, i) =>
            when(!inBundle.contains(id))(
              error(
                s"$path.citedEvidenceIds[$i]",
                ValidationCode.InvalidValue,
                s"cited evidence $id is not in evidenceIds"
              )
            )
          } ++
            when(!hasAnswer)(
              mustBeEmpty(
                "citedEvidenceIds",
                a.citedEvidenceIds.size,
                "must be empty without an answer"
              ) ++
                mustBeEmpty("claims", a.claims.size, "must be empty without an answer")
            ) ++
            when(a.graphRunIds.size > a.evidenceIds.size)(
              error(s"$path.graphRunIds", ValidationCode.InvalidValue, "more runs than evidence")
            ) ++
            when(a.semanticRunIds.size > a.evidenceIds.size)(
              error(s"$path.semanticRunIds", ValidationCode.InvalidValue, "more runs than evidence")
            )
        val answerErrors =
          when(a.overallStatus.isDefined != hasAnswer)(
            error(
              s"$path.overallStatus",
              ValidationCode.InvalidValue,
              "overallStatus and answerSha256 are both set or both absent"
            )
          ) ++
            when(a.abstained != a.abstentionReasons.nonEmpty)(
              error(
                s"$path.abstentionReasons",
                ValidationCode.InvalidValue,
                if (a.abstained) "an abstention states its reasons"
                else "a query that did not abstain has no abstention reasons"
              )
            ) ++
            when(!a.abstained && !hasAnswer)(
              error(
                s"$path.answerSha256",
                ValidationCode.MissingField,
                "a query that did not abstain has an answer"
              )
            )
        val latencyErrors =
          a.stageLatencyMillis.zipWithIndex.flatMap { case (s, i) =>
            when(s.millis > a.latencyMillis)(
              error(
                s"$path.stageLatencyMillis[$i].millis",
                ValidationCode.InvalidValue,
                s"${s.millis} exceeds latencyMillis ${a.latencyMillis}"
              )
            )
          }
        val provenanceErrors =
          if (a.provenance eq null) none
          else
            when(a.provenance.sourceDataset != SourceType.ScholarChain)(
              error(
                s"$path.provenance.sourceDataset",
                ValidationCode.InvalidValue,
                s"an audit record's source dataset is ${SourceType.ScholarChain.wire}"
              )
            ) ++
              when(a.provenance.sourceRecordId != a.queryId)(
                error(
                  s"$path.provenance.sourceRecordId",
                  ValidationCode.InvalidValue,
                  "an audit record's source record ID is its queryId"
                )
              )
        planErrors ++ resolutionErrors ++ bundleErrors ++ citationErrors ++ answerErrors ++
          latencyErrors ++ provenanceErrors
      }
    fieldErrors ++ shapeErrors
  }

  /**
   * Rejects an audit record above the configured runtime bounds: the plan's own limits
   * ([[QueryPlan.checkBounds]]) and the evidence count (`maxEvidenceItems`).
   */
  def checkBounds(audit: QueryAudit, bounds: RuntimeBounds): Vector[ValidationError] = {
    import Checks._
    val planErrors =
      if (audit.plan eq null) none
      else
        audit.plan.fold(none)(p =>
          QueryPlan.checkBounds(p, bounds).map(e => e.copy(path = "$.plan" + e.path.drop(1)))
        )
    planErrors ++
      when((audit.evidenceIds ne null) && audit.evidenceIds.size > bounds.maxEvidenceItems)(
        error(
          "$.evidenceIds",
          ValidationCode.InvalidValue,
          s"${audit.evidenceIds.size} exceeds the bound ${bounds.maxEvidenceItems}"
        )
      )
  }
}
