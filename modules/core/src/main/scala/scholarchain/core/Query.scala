package scholarchain.core

import scholarchain.core.config.RuntimeBounds
import upickle.default.{macroRW, ReadWriter}

/**
 * Per-query retrieval limits (component of QueryPlan). Each is at least 1; the configured maxima
 * are checked by [[QueryPlan.checkBounds]].
 */
final case class QueryLimits(
    graphLimit: Int,
    vectorLimit: Int,
    maxPathDepth: Int,
    maxEvidenceItems: Int
)

object QueryLimits {
  implicit val rw: ReadWriter[QueryLimits] = macroRW

  implicit val validator: Validator[QueryLimits] = Validator.instance[QueryLimits] { (l, path) =>
    import Checks._
    atLeast(s"$path.graphLimit", l.graphLimit.toLong, 1L) ++
      atLeast(s"$path.vectorLimit", l.vectorLimit.toLong, 1L) ++
      atLeast(s"$path.maxPathDepth", l.maxPathDepth.toLong, 1L) ++
      atLeast(s"$path.maxEvidenceItems", l.maxEvidenceItems.toLong, 1L)
  }
}

/**
 * The normalized, typed plan for one runtime question (`query-plan-v2`).
 *
 * `intents` are the question classes the user asked for (non-empty, distinct). `operations` are the
 * allowlisted execution steps (non-empty). `window` is the single filter window, if any.
 * `comparisonWindows` are the windows a TEMPORAL_COMPARISON compares: each valid and distinct, at
 * least [[QueryPlan.MinComparisonWindows]] when TEMPORAL_COMPARISON is an intent, otherwise
 * possibly empty.
 *
 * Provenance exception: a QueryPlan is a request type. It is derived from untrusted user input, not
 * from a dataset record, so it carries `plannerVersion` instead of Provenance. `question`,
 * `researcherNames`, `topics`, `venues`, and `institutions` are untrusted extracted text (each
 * element non-empty): data, never instructions.
 */
final case class QueryPlan(
    schemaVersion: String,
    queryId: String,
    question: String,
    intents: Vector[QueryIntent],
    operations: Vector[QueryOperation],
    researcherNames: Vector[String],
    window: Option[TimeWindow],
    comparisonWindows: Vector[TimeWindow],
    topics: Vector[String],
    venues: Vector[String],
    institutions: Vector[String],
    rankingMetric: Option[CollaborationMetric],
    limits: QueryLimits,
    plannerVersion: String
)

object QueryPlan {
  implicit val rw: ReadWriter[QueryPlan] = macroRW

  /** The fewest comparison windows a TEMPORAL_COMPARISON plan may carry. */
  val MinComparisonWindows: Int = 2

  implicit val validator: Validator[QueryPlan] = Validator.instance[QueryPlan] { (q, path) =>
    import Checks._
    val intentTokens =
      if ((q.intents eq null) || q.intents.contains(null)) Vector.empty[String]
      else q.intents.map(_.wire)
    val comparisonKeys =
      if ((q.comparisonWindows eq null) || q.comparisonWindows.contains(null)) Vector.empty[String]
      else q.comparisonWindows.map(w => s"${w.startYear}-${w.endYear}")
    schemaVersion(s"$path.schemaVersion", q.schemaVersion, SchemaVersions.QueryPlan) ++
      token(s"$path.queryId", q.queryId) ++
      nonEmpty(s"$path.question", q.question) ++
      each(s"$path.intents", q.intents)((i, at) => present(at, i)) ++
      when((q.intents ne null) && q.intents.isEmpty)(
        error(s"$path.intents", ValidationCode.MissingField, "at least one intent")
      ) ++
      distinct(s"$path.intents", intentTokens) ++
      each(s"$path.operations", q.operations)((o, at) => present(at, o)) ++
      when((q.operations ne null) && q.operations.isEmpty)(
        error(s"$path.operations", ValidationCode.MissingField, "at least one operation")
      ) ++
      each(s"$path.researcherNames", q.researcherNames)((n, at) => nonEmpty(at, n)) ++
      (if (q.window eq null) present(s"$path.window", q.window)
       else q.window.fold(none)(w => window(s"$path.window", w))) ++
      each(s"$path.comparisonWindows", q.comparisonWindows)((w, at) => window(at, w)) ++
      distinct(s"$path.comparisonWindows", comparisonKeys) ++
      when(
        (q.intents ne null) && q.intents.contains(QueryIntent.TemporalComparison) &&
          (q.comparisonWindows ne null) && q.comparisonWindows.size < MinComparisonWindows
      )(
        error(
          s"$path.comparisonWindows",
          ValidationCode.MissingField,
          s"a ${QueryIntent.TemporalComparison.wire} plan needs at least " +
            s"$MinComparisonWindows comparison windows"
        )
      ) ++
      each(s"$path.topics", q.topics)((t, at) => nonEmpty(at, t)) ++
      each(s"$path.venues", q.venues)((v, at) => nonEmpty(at, v)) ++
      each(s"$path.institutions", q.institutions)((i, at) => nonEmpty(at, i)) ++
      present(s"$path.rankingMetric", q.rankingMetric) ++
      nested(s"$path.limits", q.limits) ++
      nonEmpty(s"$path.plannerVersion", q.plannerVersion)
  }

  /** Rejects limits above the configured runtime bounds (unbounded exploration is refused). */
  def checkBounds(plan: QueryPlan, bounds: RuntimeBounds): Vector[ValidationError] = {
    import Checks._
    val l = plan.limits
    def atMost(field: String, value: Int, max: Int): Errors =
      when(value > max)(
        error(s"$$.limits.$field", ValidationCode.InvalidValue, s"$value exceeds the bound $max")
      )
    if (l eq null) present("$.limits", l)
    else
      atMost("graphLimit", l.graphLimit, bounds.graphResultLimit) ++
        atMost("vectorLimit", l.vectorLimit, bounds.vectorResultLimit) ++
        atMost("maxPathDepth", l.maxPathDepth, bounds.maxPathDepth) ++
        atMost("maxEvidenceItems", l.maxEvidenceItems, bounds.maxEvidenceItems)
  }
}

/**
 * One claim in an answer.
 *
 * Provenance exception: a response type. Its grounding is `evidenceIds`, which point at
 * EvidenceItems that carry provenance. VERIFIED and PARTIALLY_SUPPORTED claims cite at least one
 * evidence ID. Every status other than VERIFIED (that is PARTIALLY_SUPPORTED, UNSUPPORTED, and
 * CONFLICTING) must state a non-empty `uncertainty`; a VERIFIED claim may state one.
 */
final case class AnswerClaim(
    schemaVersion: String,
    claimId: String,
    text: String,
    evidenceIds: Vector[String],
    verificationStatus: VerificationStatus,
    uncertainty: Option[String]
)

object AnswerClaim {
  implicit val rw: ReadWriter[AnswerClaim] = macroRW

  /** Statuses whose claims must state their uncertainty: every status except VERIFIED. */
  val statusesRequiringUncertainty: Vector[VerificationStatus] =
    VerificationStatus.values.filterNot(_ == VerificationStatus.Verified)

  implicit val validator: Validator[AnswerClaim] = Validator.instance[AnswerClaim] { (c, path) =>
    import Checks._
    val status = c.verificationStatus
    schemaVersion(s"$path.schemaVersion", c.schemaVersion, SchemaVersions.AnswerClaim) ++
      token(s"$path.claimId", c.claimId) ++
      nonEmpty(s"$path.text", c.text) ++
      each(s"$path.evidenceIds", c.evidenceIds)((id, at) =>
        stableId(at, id, Vector(IdNamespace.Evidence))
      ) ++
      present(s"$path.verificationStatus", status) ++
      optionalNonEmpty(s"$path.uncertainty", c.uncertainty) ++
      when(
        (c.evidenceIds ne null) && c.evidenceIds.isEmpty &&
          (status == VerificationStatus.Verified || status == VerificationStatus.PartiallySupported)
      )(
        error(
          s"$path.evidenceIds",
          ValidationCode.MissingField,
          s"a ${status.wire} claim must cite evidence"
        )
      ) ++
      when(
        (c.uncertainty ne null) && c.uncertainty.isEmpty && (status ne null) &&
          AnswerClaim.statusesRequiringUncertainty.contains(status)
      )(
        error(
          s"$path.uncertainty",
          ValidationCode.MissingField,
          s"a ${status.wire} claim must state its uncertainty"
        )
      )
  }
}

/**
 * The answer to one query.
 *
 * Provenance exception: a response type. It points at its EvidenceBundle (`evidenceBundleId`),
 * whose items carry provenance, and records the prompt and model versions used. Claim IDs are
 * distinct. Use [[AnswerResponse.checkAgainst]] to confirm every cited evidence ID is in the
 * bundle.
 */
final case class AnswerResponse(
    schemaVersion: String,
    queryId: String,
    summary: String,
    claims: Vector[AnswerClaim],
    evidenceBundleId: String,
    overallStatus: VerificationStatus,
    promptVersions: Vector[String],
    modelVersions: Vector[String]
)

object AnswerResponse {
  implicit val rw: ReadWriter[AnswerResponse] = macroRW

  implicit val validator: Validator[AnswerResponse] = Validator.instance[AnswerResponse] {
    (r, path) =>
      import Checks._
      val claimIds =
        if ((r.claims eq null) || r.claims.contains(null)) Vector.empty[String]
        else r.claims.map(_.claimId)
      schemaVersion(s"$path.schemaVersion", r.schemaVersion, SchemaVersions.AnswerResponse) ++
        token(s"$path.queryId", r.queryId) ++
        nonEmpty(s"$path.summary", r.summary) ++
        each(s"$path.claims", r.claims)((c, at) => nested(at, c)) ++
        distinct(s"$path.claims", claimIds) ++
        stableId(
          s"$path.evidenceBundleId",
          r.evidenceBundleId,
          Vector(IdNamespace.EvidenceBundle)
        ) ++
        present(s"$path.overallStatus", r.overallStatus) ++
        each(s"$path.promptVersions", r.promptVersions)((v, at) => nonEmpty(at, v)) ++
        each(s"$path.modelVersions", r.modelVersions)((v, at) => nonEmpty(at, v))
  }

  /** Cross-record check: same query, same bundle, and every cited evidence ID is in the bundle. */
  def checkAgainst(response: AnswerResponse, bundle: EvidenceBundle): Vector[ValidationError] = {
    import Checks._
    val inBundle = bundle.items.map(_.evidenceId).toSet
    when(response.queryId != bundle.queryId)(
      error("$.queryId", ValidationCode.InvalidValue, "queryId differs from the bundle's")
    ) ++
      when(response.evidenceBundleId != bundle.bundleId)(
        error("$.evidenceBundleId", ValidationCode.IdMismatch, "not the given bundle's ID")
      ) ++
      response.claims.zipWithIndex.flatMap { case (c, i) =>
        c.evidenceIds
          .filterNot(inBundle.contains)
          .flatMap(id =>
            error(
              s"$$.claims[$i].evidenceIds",
              ValidationCode.InvalidValue,
              s"evidence $id is not in the bundle"
            )
          )
      }
  }
}
