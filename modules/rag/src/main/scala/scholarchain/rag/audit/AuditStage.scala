package scholarchain.rag.audit

import scala.util.control.NonFatal

import scholarchain.core.*
import scholarchain.core.config.RuntimeBounds
import scholarchain.rag.agents.AuditSettings
import scholarchain.rag.answer.{SourceUriFacts, VerificationReport}
import scholarchain.rag.evidence.{AssembledEvidence, EvidenceCategory}
import scholarchain.rag.llm.AttemptRecord
import scholarchain.rag.resolver.{NameResolution, ResolutionStatus}
import scholarchain.storage.items.{EvidenceBundleTable, ItemWriteOutcome, QuerySessionTable}
import scholarchain.storage.ports.{AuditWriteOutcome, QueryAuditPort}
import scholarchain.storage.retry.RetryAttempt

/**
 * Builders of the components of core [[QueryAudit]] (`query-audit-v1`) from the rag stages' typed
 * outputs. None of them copies answer text, claim text, model output, or model reasoning: the
 * answer and each claim are bound by SHA-256 content hashes only.
 */
object QueryAuditParts {

  /**
   * Token counts of one model stage: summed estimates, and reported counts when every attempt had
   * one.
   */
  def tokens(stage: String, attempts: Vector[AttemptRecord]): StageTokenUsage = {
    def sum(f: AttemptRecord => Option[Long]): Option[Long] = {
      val vs = attempts.map(f)
      if (vs.isEmpty || vs.exists(_.isEmpty)) None else Some(vs.flatten.sum)
    }
    StageTokenUsage(
      stage,
      attempts.size,
      attempts.map(_.estimatedPromptTokens.toLong).sum,
      sum(_.usage.inputTokens),
      sum(_.usage.outputTokens)
    )
  }

  def resolutionStatus(s: ResolutionStatus): NameResolutionStatus = s match {
    case ResolutionStatus.Resolved  => NameResolutionStatus.Resolved
    case ResolutionStatus.Ambiguous => NameResolutionStatus.Ambiguous
    case ResolutionStatus.Abstained => NameResolutionStatus.Abstained
  }

  /** One name's resolution: status, resolved ID, every candidate ID (none chosen), reasons. */
  def resolution(n: NameResolution): NameResolutionAudit =
    NameResolutionAudit(
      resolutionStatus(n.status),
      n.researcherId,
      n.candidates.map(_.researcherId),
      n.reasons
    )

  def claims(report: VerificationReport): Vector[ClaimVerificationAudit] =
    report.claims.map(c => ClaimVerificationAudit(c.claimId, c.status, c.codes, c.textSha256))

  /**
   * The version facts of the deterministic graph items (`metricVersion` / `methodVersion` of their
   * source URIs; identity items carry none).
   */
  def metricVersions(e: AssembledEvidence): Vector[String] =
    e.deterministic
      .filterNot(d =>
        d.category == EvidenceCategory.IdentityResolved || d.category == EvidenceCategory.IdentityCandidate
      )
      .flatMap { d =>
        val f = SourceUriFacts.ofItem(d.item)
        f.param("metricVersion").toVector ++ f.param("methodVersion").toVector
      }
      .distinct
      .sorted

  /** The graph (Spark) run IDs of the deterministic items, in first-seen order. */
  def graphRunIds(e: AssembledEvidence): Vector[String] =
    e.deterministic.map(_.item.provenance.runId).distinct

  /** The semantic (embedding) run IDs of the semantic-context items, in first-seen order. */
  def semanticRunIds(e: AssembledEvidence): Vector[String] =
    e.semantic.map(_.item.provenance.runId).distinct

  /** The answer hash: core content hash of the response wire JSON (the hash storage records). */
  def answerHash(r: AnswerResponse): String = Sha256.contentHash(Wire.encode(r))
}

/** One item-table persistence step and its outcome class (the storage ItemWriteOutcome name). */
final case class PersistStep(step: String, outcome: String, detail: String)

/**
 * The outcome of the durable QueryAudit write. Only Recorded and Unchanged mean the audit is
 * stored; every other outcome is an audit failure the caller must surface (never dropped).
 */
sealed trait AuditWrite {
  def stored: Boolean
  def code: String
  def detail: String
}

object AuditWrite {

  /** No audit existed under the key; this query's audit is now stored. */
  final case class Recorded(contentSha256: String, bytes: Long) extends AuditWrite {
    val stored = true
    val code = "RECORDED"
    def detail: String = s"$contentSha256 ($bytes bytes)"
  }

  /** The identical audit was already stored (an idempotent retry); nothing was written. */
  final case class Unchanged(contentSha256: String) extends AuditWrite {
    val stored = true
    val code = "UNCHANGED"
    def detail: String = contentSha256
  }

  /**
   * A different audit is stored under (sessionId, queryId); it was kept, this one is not stored.
   */
  final case class Conflict(existingSha256: Option[String], newSha256: String, detail: String)
      extends AuditWrite {
    val stored = false
    val code = "AUDIT_CONFLICT"
  }

  /** The store refused the audit before writing (INVALID_RECORD, INVALID_KEY, or TOO_LARGE). */
  final case class Refused(reason: String, detail: String) extends AuditWrite {
    val stored = false
    val code = s"AUDIT_REFUSED:$reason"
  }

  /**
   * The audit failed core validation or the runtime bounds before any store call; it was not sent
   * (a producer defect).
   */
  final case class Invalid(errors: Vector[String]) extends AuditWrite {
    val stored = false
    val code = "AUDIT_INVALID"
    def detail: String = errors.mkString("; ")
  }

  /** Every bounded store attempt failed; whether the audit is stored is unknown. */
  final case class StoreFailed(attempts: Int, error: String) extends AuditWrite {
    val stored = false
    val code = "AUDIT_STORE_FAILED"
    def detail: String = s"after $attempts attempt(s): $error"
  }
}

/**
 * What the audit stage stored.
 *
 * @param steps
 *   the QuerySession and EvidenceBundle item writes (empty when the query has no plan or no bundle)
 * @param retries
 *   storage retries observed during the item writes
 * @param auditAttempts
 *   `QueryAuditPort.record` calls made (0 when the audit was invalid and not sent)
 * @param audit
 *   the durable QueryAudit write outcome
 */
final case class AuditPersistence(
    steps: Vector[PersistStep],
    retries: Int,
    auditAttempts: Int,
    audit: AuditWrite
) {

  /** The QueryAudit failure to report with the answer, if the audit is not stored. */
  def auditFailure: Option[String] =
    if (audit.stored) None else Some(s"${audit.code}: ${audit.detail}")

  /**
   * Every write succeeded: the audit is stored and every item step is Created/Updated/Unchanged.
   */
  def complete: Boolean = audit.stored && steps.forall(s => AuditStage.Success.contains(s.outcome))
}

/**
 * The audit stage (`query-audit-stage-v2`). For every query outcome (planner refused, identity
 * ambiguous or abstained, evidence empty or refused, answered) the pipeline builds one core
 * [[QueryAudit]]; this stage persists it:
 *
 *   1. With a plan and a bundle, the item writes of Phase 9 Chunk D, unchanged:
 *      `QuerySessionTable.create`, `EvidenceBundleTable.put`, and with an answer
 *      `EvidenceBundleTable.attachAnswer` and `QuerySessionTable.recordAnswer`.
 *   1. Always, the durable audit: the record is checked with core `Wire.validate` and
 *      `QueryAudit.checkBounds` (the configured runtime bounds) and, only if both pass, written
 *      through [[QueryAuditPort.record]] (write-once, no TTL).
 *
 * Audit outcomes are explicit ([[AuditWrite]]): Recorded and Unchanged (an identical audit already
 * stored, as for a retried query) are success; Conflict (a different audit under the key, kept),
 * Refused (store bounds), Invalid (not sent), and StoreFailed (after `max-store-attempts` calls,
 * each with the port's own transient retries; an exception from the port counts as a failed
 * attempt) are failures that the pipeline result reports with the answer. Nothing is dropped.
 */
final class AuditStage(
    sessions: QuerySessionTable,
    bundles: EvidenceBundleTable,
    audits: QueryAuditPort,
    settings: AuditSettings,
    bounds: RuntimeBounds
) {
  import AuditStage.*

  /**
   * The audit record's provenance: SCHOLARCHAIN, source record = queryId, the configured serving
   * run ID and snapshot, this stage as producer and policy, derived from the bundle when there is
   * one.
   */
  def provenance(queryId: String, evidenceBundleId: Option[String]): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      queryId,
      settings.snapshot,
      settings.runId,
      Producer,
      Some(Version),
      evidenceBundleId.toVector
    )

  def persist(
      audit: QueryAudit,
      bundle: Option[EvidenceBundle],
      response: Option[AnswerResponse]
  ): AuditPersistence = {
    var retries = 0
    val onRetry: RetryAttempt => Unit = _ => retries += 1
    val steps = Vector.newBuilder[PersistStep]
    def note(step: String, o: ItemWriteOutcome): ItemWriteOutcome = {
      val detail = o match {
        case ItemWriteOutcome.Rejected(_, _, reason, d) => s"${reason.toString}: $d"
        case ItemWriteOutcome.Conflict(_, _, _, _, d)   => d
        case _                                          => ""
      }
      steps += PersistStep(step, o.getClass.getSimpleName, detail)
      o
    }
    (audit.plan, bundle) match {
      case (Some(plan), Some(b)) =>
        val created = note(
          "query-session.create",
          sessions.create(audit.sessionId, plan, b.provenance, onRetry)
        )
        note("evidence-bundle.put", bundles.put(b, onRetry))
        response.foreach { r =>
          note("evidence-bundle.attach-answer", bundles.attachAnswer(r, onRetry))
          val version = created match {
            case _: ItemWriteOutcome.Created => Right(1L)
            case _ =>
              sessions.get(audit.sessionId, plan.queryId) match {
                case Right(Some(s)) => Right(s.version)
                case Right(None)    => Left("no stored session item")
                case Left(e)        => Left(e.describe)
              }
          }
          version match {
            case Right(v) =>
              note(
                "query-session.record-answer",
                sessions.recordAnswer(
                  audit.sessionId,
                  plan.queryId,
                  v,
                  r.evidenceBundleId,
                  QueryAuditParts.answerHash(r),
                  onRetry
                )
              )
            case Left(why) =>
              steps += PersistStep("query-session.record-answer", "NotAttempted", why)
          }
        }
      case _ => ()
    }
    val (attempts, write) = recordAudit(audit)
    AuditPersistence(steps.result(), retries, attempts, write)
  }

  /** Validates, bound-checks, and writes the audit (bounded attempts on store errors). */
  private def recordAudit(audit: QueryAudit): (Int, AuditWrite) = {
    val invalid = Wire.validate(audit) match {
      case Left(errors) => errors
      case Right(a)     => QueryAudit.checkBounds(a, bounds)
    }
    if (invalid.nonEmpty)
      (0, AuditWrite.Invalid(invalid.map(e => s"${e.path}: ${e.message}")))
    else {
      def attempt(n: Int): (Int, AuditWrite) = {
        val result =
          try audits.record(audit).left.map(_.describe)
          catch { case NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}") }
        result match {
          case Right(o) => (n, outcome(o))
          case Left(error) =>
            if (n < settings.maxStoreAttempts) attempt(n + 1)
            else (n, AuditWrite.StoreFailed(n, error))
        }
      }
      attempt(1)
    }
  }
}

object AuditStage {
  val Version = "query-audit-stage-v2"
  val Producer = "rag.query-audit-stage"

  val Success: Set[String] = Set("Created", "Updated", "Unchanged")

  def outcome(o: AuditWriteOutcome): AuditWrite = o match {
    case AuditWriteOutcome.Recorded(_, _, sha, bytes) => AuditWrite.Recorded(sha, bytes)
    case AuditWriteOutcome.Unchanged(_, _, sha)       => AuditWrite.Unchanged(sha)
    case AuditWriteOutcome.Conflict(_, _, existing, sha, detail) =>
      AuditWrite.Conflict(existing, sha, detail)
    case AuditWriteOutcome.Refused(_, _, reason, detail) => AuditWrite.Refused(reason.wire, detail)
  }

  /**
   * Each audit field the Phase 9 spec lists (item 10) and the stored attribute that holds it. All
   * are in the durable QueryAudit item (`record`, core `query-audit-v1`); none expires.
   */
  val PersistedFields: Vector[(String, String)] = Vector(
    "queryPlan" -> "QueryAudit.record.plan",
    "resolvedResearcherIds" -> "QueryAudit.record.resolvedResearcherIds (+ resolutions)",
    "evidenceIds" -> "QueryAudit.record.evidenceIds (+ evidenceBundleId attribute)",
    "metricVersions" -> "QueryAudit.record.metricVersions",
    "graphRunIds" -> "QueryAudit.record.graphRunIds (+ semanticRunIds)",
    "promptVersions" -> "QueryAudit.record.promptVersions (+ promptTemplateHashes)",
    "modelVersions" -> "QueryAudit.record.modelVersions",
    "tokens" -> "QueryAudit.record.tokens",
    "latencyMillis" -> "QueryAudit.record.latencyMillis (+ stageLatencyMillis, latencyMillis attribute)",
    "verificationResult" -> "QueryAudit.record.overallStatus and claims",
    "answerSha256" -> "QueryAudit.record.answerSha256 (+ answerSha256 attribute)"
  )
}
