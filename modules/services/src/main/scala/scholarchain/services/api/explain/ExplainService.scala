package scholarchain.services.api.explain

import upickle.default.{macroRW, ReadWriter}

import scholarchain.core.*
import scholarchain.services.api.*
import scholarchain.services.api.jobs.StoredBundles
import scholarchain.storage.ports.{AuditLookupError, QueryAuditLookupPort, StoredQueryAudit}

/** The stored retrieval or relevance score of one evidence item of the query's bundle. */
final case class EvidenceScoreView(evidenceId: String, evidenceType: String, score: Double)

object EvidenceScoreView {
  implicit val rw: ReadWriter[EvidenceScoreView] = macroRW
}

/** Counters of the query: latency, model token usage per stage, and evidence and claim counts. */
final case class CountersView(
    latencyMillis: Long,
    tokens: Vector[StageTokenUsage],
    evidenceItems: Int,
    citedEvidenceItems: Int,
    claims: Int
)

object CountersView {
  implicit val rw: ReadWriter[CountersView] = macroRW
}

/**
 * The verification outcome: the overall status (null without an answer), each claim's status and
 * verifier codes (claims are bound by `textSha256`; their text is not stored or returned), and the
 * abstention, if any.
 */
final case class VerificationView(
    overallStatus: Option[String],
    claims: Vector[ClaimVerificationAudit],
    abstained: Boolean,
    abstentionReasons: Vector[String]
)

object VerificationView {
  implicit val rw: ReadWriter[VerificationView] = macroRW
}

final case class ExplainLinks(self: String)

object ExplainLinks {
  implicit val rw: ReadWriter[ExplainLinks] = macroRW
}

/**
 * The audit explanation of one query (`explain-v1`): `GET /v1/explain/{queryId}`. Every field is
 * read from the durable records: the core QueryAudit (`query-audit-v1`) and, for `scores`, the
 * evidence bundle it names. It holds no answer or claim text, no prompt, no model output, and no
 * model reasoning (the audit stores none of them; answer and claims are bound by hashes). The plan
 * carries the user's question and extracted names: untrusted user text, data only.
 *
 * @param plan
 *   the core QueryPlan, or null when the planner refused (then `plannerRefusal` lists why)
 * @param stagesExecuted
 *   the workflow stages that ran, in order, with their wall-clock milliseconds
 * @param scores
 *   the stored `score` of each evidence item, in `evidenceIds` order (empty without a bundle)
 * @param scoresAvailable
 *   false when the audit names a bundle that is not stored (its write failed); `scores` is then
 *   empty
 */
final case class ExplainResponse(
    schemaVersion: String,
    queryId: String,
    sessionId: String,
    plan: Option[QueryPlan],
    plannerRefusal: Vector[String],
    stagesExecuted: Vector[StageLatency],
    stageVersions: Vector[String],
    promptVersions: Vector[String],
    promptTemplateHashes: Vector[String],
    modelVersions: Vector[String],
    evidenceBundleId: Option[String],
    evidenceIds: Vector[String],
    citedEvidenceIds: Vector[String],
    scores: Vector[EvidenceScoreView],
    scoresAvailable: Boolean,
    counters: CountersView,
    verification: VerificationView,
    answerSha256: Option[String],
    recordedAt: String,
    auditContentSha256: String,
    provenance: Provenance,
    links: ExplainLinks
)

object ExplainResponse {
  implicit val rw: ReadWriter[ExplainResponse] = macroRW
  val Schema = "explain-v1"
}

/**
 * The Explain API's application logic. The audit is found by query ID through storage's
 * [[QueryAuditLookupPort]] (guard dependency `query-audit-lookup`); the scores through the
 * EvidenceBundle read (guard dependency `evidence-bundle-store`).
 *
 *   - A query ID that is not a safe token within `ids.max-job-id-chars` (query IDs are job IDs) is
 *     404 QUERY_NOT_FOUND without a store call; so is an ID with no recorded audit.
 *   - An ID with audits in two sessions is 409 QUERY_AMBIGUOUS (never guessed; the session IDs are
 *     not returned).
 *   - A store failure is 503 or 502, a malformed stored audit 502. A stored bundle whose items do
 *     not match the audit's evidence IDs is 502 (inconsistent records are refused, not merged).
 */
final class ExplainService(
    audits: QueryAuditLookupPort,
    bundles: StoredBundles,
    guard: DownstreamGuard,
    maxQueryIdChars: Int
) {
  import ExplainService.*

  private val notFound = ApiError(ErrorCode.QueryNotFound, "no audit is recorded for this query")

  def explain(queryId: String): Either[ApiError, ExplainResponse] =
    if (queryId.length > maxQueryIdChars || !QueryId.matches(queryId)) Left(notFound)
    else
      guard
        .call(AuditDependency)(audits.getByQueryId(queryId) match {
          case Left(AuditLookupError.Store(e)) =>
            Left(DownstreamFailure.ofStorage(AuditDependency, e))
          case other => Right(other)
        })
        .left
        .map(_.toApiError)
        .flatMap {
          case Right(Some(stored)) => withScores(stored)
          case Right(None)         => Left(notFound)
          case Left(_: AuditLookupError.AmbiguousQuery) =>
            Left(
              ApiError(
                ErrorCode.QueryAmbiguous,
                "this query ID has audits in more than one session; none is chosen"
              )
            )
          case Left(_) => Left(notFound) // InvalidQueryId: the ID cannot name an audit
        }

  private def withScores(s: StoredQueryAudit): Either[ApiError, ExplainResponse] = {
    val a = s.audit
    a.evidenceBundleId match {
      case None => Right(render(s, Vector.empty, available = true))
      case Some(bundleId) =>
        guard
          .call(BundleDependency)(
            bundles
              .bundle(a.queryId, bundleId)
              .left
              .map(DownstreamFailure.ofStorage(BundleDependency, _))
              .flatMap {
                case None => Right(None)
                case Some(b) =>
                  val byId = b.items.map(i => i.evidenceId -> i).toMap
                  if (
                    b.bundleId != bundleId || b.queryId != a.queryId ||
                    b.items.size != a.evidenceIds.size || !a.evidenceIds.forall(byId.contains)
                  )
                    Left(DownstreamFailure.Failed(BundleDependency, "BundleMismatch"))
                  else
                    Right(
                      Some(
                        a.evidenceIds.map { id =>
                          val i = byId(id)
                          EvidenceScoreView(id, i.evidenceType.wire, i.score)
                        }
                      )
                    )
              }
          )
          .left
          .map(_.toApiError)
          .map {
            case Some(scores) => render(s, scores, available = true)
            case None         => render(s, Vector.empty, available = false)
          }
    }
  }

  private def render(
      s: StoredQueryAudit,
      scores: Vector[EvidenceScoreView],
      available: Boolean
  ): ExplainResponse = {
    val a = s.audit
    ExplainResponse(
      schemaVersion = ExplainResponse.Schema,
      queryId = a.queryId,
      sessionId = a.sessionId,
      plan = a.plan,
      plannerRefusal = a.plannerRefusal,
      stagesExecuted = a.stageLatencyMillis,
      stageVersions = a.stageVersions,
      promptVersions = a.promptVersions,
      promptTemplateHashes = a.promptTemplateHashes,
      modelVersions = a.modelVersions,
      evidenceBundleId = a.evidenceBundleId,
      evidenceIds = a.evidenceIds,
      citedEvidenceIds = a.citedEvidenceIds,
      scores = scores,
      scoresAvailable = available,
      counters = CountersView(
        a.latencyMillis,
        a.tokens,
        a.evidenceIds.size,
        a.citedEvidenceIds.size,
        a.claims.size
      ),
      verification = VerificationView(
        a.overallStatus.map(_.wire),
        a.claims,
        a.abstained,
        a.abstentionReasons
      ),
      answerSha256 = a.answerSha256,
      recordedAt = s.recordedAt,
      auditContentSha256 = s.contentSha256,
      provenance = a.provenance,
      links = ExplainLinks(Paths.explain(a.queryId))
    )
  }
}

object ExplainService {
  val AuditDependency = "query-audit-lookup"
  val BundleDependency = "evidence-bundle-store"
  private val QueryId = "[A-Za-z0-9][A-Za-z0-9._:-]*".r
}
