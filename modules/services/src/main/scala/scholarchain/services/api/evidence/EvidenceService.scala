package scholarchain.services.api.evidence

import scholarchain.core.{IdNamespace, StableId}
import scholarchain.services.api.*
import scholarchain.storage.ports.{CollaborationReadError, EvidenceLookupPort, StoredEvidenceItem}

/**
 * The Evidence API's application logic: `GET /v1/evidence/{evidenceId}` reads the stored item
 * through storage's [[EvidenceLookupPort]] (dependency `evidence-lookup` in the guard) and renders
 * its provenance, source record, source URI, graph path or text pointer, and compact supporting
 * content. Nothing is rebuilt or inferred: every field is the stored, audited item's.
 *
 *   - An ID that is not a core `evidence:v1:` ID is 404 EVIDENCE_NOT_FOUND without a store call
 *     (the same rule as JOB_NOT_FOUND: an ill-formed ID cannot name anything).
 *   - No citing bundle is 404 EVIDENCE_NOT_FOUND.
 *   - Store failure 503 or 502, timeout 504, malformed stored data 502 (through the guard).
 */
final class EvidenceService(
    port: EvidenceLookupPort,
    guard: DownstreamGuard,
    settings: EvidenceApiSettings
) {
  import EvidenceService.*

  private val notFound = ApiError(ErrorCode.EvidenceNotFound, "no stored evidence has this ID")

  def evidence(evidenceId: String): Either[ApiError, EvidenceResponse] =
    if (!StableId.isWellFormed(evidenceId, Vector(IdNamespace.Evidence))) Left(notFound)
    else
      guard
        .call(Dependency)(DownstreamFailure.ofRead(Dependency, port.evidence(evidenceId)))
        .left
        .map(_.toApiError)
        .flatMap {
          case Right(Some(s)) => Right(render(s))
          case Right(None)    => Left(notFound)
          // the ID was checked above, so the port refusing it is a contract break
          case Left(_: CollaborationReadError) =>
            Left(DownstreamFailure.Failed(Dependency, "InvalidParameters").toApiError)
        }

  private def render(s: StoredEvidenceItem): EvidenceResponse = {
    val i = s.item
    val (content, cut) = i.text match {
      case None => (None, false)
      case Some(t) =>
        val n = t.codePointCount(0, t.length)
        if (n <= settings.maxContentChars) (Some(t), false)
        else (Some(t.substring(0, t.offsetByCodePoints(0, settings.maxContentChars))), true)
    }
    EvidenceResponse(
      schemaVersion = GraphSchemas.Evidence,
      evidenceId = i.evidenceId,
      evidenceType = i.evidenceType.wire,
      targetId = i.targetId,
      workId = i.workId,
      sourceUri = i.sourceUri,
      sourceRecord = SourceRecordView.of(i.provenance),
      provenance = i.provenance,
      graphPath = i.graphPath,
      textPointer =
        if (i.chunkId.isEmpty && i.textHash.isEmpty) None
        else Some(TextPointer(i.chunkId, i.textHash)),
      metric = i.metric.map(_.wire),
      value = i.value,
      window = i.window,
      communityId = i.communityId,
      relatedCommunityId = i.relatedCommunityId,
      content = content,
      contentTruncated = cut,
      citedIn = s.citedIn.items.map(r => CitationView(r.queryId, r.bundleId)),
      citedInTruncated = s.citedIn.truncated
    )
  }
}

object EvidenceService {
  val Dependency = "evidence-lookup"
}
