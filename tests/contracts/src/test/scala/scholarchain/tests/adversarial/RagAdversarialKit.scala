package scholarchain.tests.adversarial

import scholarchain.core.*
import scholarchain.rag.agents.{SynthesisSettings, VerificationSettings}
import scholarchain.rag.embedding.SummaryContentProvider
import scholarchain.rag.evidence.*
import scholarchain.rag.render.PreparedDocument
import scholarchain.storage.ports.{CellValue, ExportRow, VectorSourceRow}
import scholarchain.tests.embedding.EmbeddingKit.Window
import scholarchain.tests.embedding.RagKit
import scholarchain.tests.storage.StorageKit

/**
 * Shared builders for the Phase 11 adversarial storage and RAG suites (chunk C, owner:
 * test-engineer). Everything is synthetic: researcher, work, and evidence IDs come from core's ID
 * functions over made-up keys; no bucket, account, endpoint, model ID, or secret is real.
 *
 * Evidence items are built only through core's public `EvidenceId.of` and validated with
 * `Wire.validate`, and deterministic evidence only through rag's public
 * `DeterministicEvidence.fromGraph`, so the suites see exactly what a graph agent could hand the
 * evidence builder.
 */
object RagAdversarialKit {

  def right[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalArgumentException(m), identity)

  // ---------------------------------------------------------------- rendering

  /** A storage `VectorSourceRow` for a Spark semantic-summary row (identity columns as Spark's). */
  def source(row: ExportRow, index: String, kind: String, subject: String): VectorSourceRow =
    VectorSourceRow(
      index,
      kind,
      subject,
      Window,
      row.at("summaryId") match {
        case CellValue.Text(t) => t
        case other             => throw new IllegalArgumentException(s"summaryId is $other")
      },
      "semantic-summary-v1",
      row.at("facts"),
      Map.empty
    )

  /** Renders one row through rag's production content provider. */
  def render(
      row: ExportRow,
      index: String,
      kind: String,
      subject: String,
      names: Map[String, String] = Map.empty,
      titles: Map[String, String] = Map.empty,
      ragExtra: String = ""
  ): Either[String, Vector[PreparedDocument]] =
    SummaryContentProvider
      .create(RagKit.rag(ragExtra), RagKit.labels(names, titles))
      .documents(source(row, index, kind, subject))

  // ---------------------------------------------------------------- agent settings

  /** Synthesis bounds written for these suites (one retry; generous prompt budget). */
  val Synthesis: SynthesisSettings = SynthesisSettings(
    promptResource = "scholarchain/rag/prompts/answer-synthesis-prompt-v1.txt",
    promptVersion = "answer-synthesis-prompt-v1",
    maxRetries = 1,
    maxPromptTokens = 100000,
    maxOutputTokens = 1000,
    maxResponseChars = 20000,
    bytesPerToken = 3,
    maxClaims = 5,
    maxClaimChars = 400,
    maxCitationsPerClaim = 5,
    maxAssertionsPerClaim = 4,
    maxItemTextChars = 200
  )

  val Verification: VerificationSettings = VerificationSettings(minRoundedDecimals = 2)

  // ---------------------------------------------------------------- evidence

  val TW: TimeWindow = StorageKit.TW

  /** One core-valid evidence item (fails loudly if core refuses it). */
  def item(
      tpe: EvidenceType,
      target: String,
      uri: String,
      metric: Option[CollaborationMetric] = None,
      value: Option[String] = None,
      window: Option[TimeWindow] = None,
      chunkId: Option[String] = None,
      text: Option[String] = None,
      workId: Option[String] = None,
      recordId: String = "adv-c-record"
  ): EvidenceItem = {
    val p = StorageKit.provenance(recordId = recordId)
    val hash = text.map(Sha256.contentHash)
    val id = right(
      EvidenceId.of(
        tpe,
        target,
        workId,
        uri,
        chunkId,
        None,
        metric,
        value,
        window,
        None,
        None,
        hash,
        p
      )
    )
    val i = EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      id,
      tpe,
      target,
      workId,
      uri,
      chunkId,
      None,
      metric,
      value,
      window,
      None,
      None,
      0.5,
      text,
      hash,
      p
    )
    Wire.validate(i).fold(e => throw new IllegalArgumentException(e.mkString("; ")), identity)
  }

  /** A stored researcher-level metric, as the metrics agent reads it from serving. */
  def metricItem(researcher: String, m: CollaborationMetric, value: String): EvidenceItem =
    item(
      EvidenceType.Metric,
      researcher,
      s"serving:researcher-collaboration-stats/metrics?researcherId=$researcher&window=2001-2002",
      metric = Some(m),
      value = Some(value),
      window = Some(TW),
      recordId = s"metric-${m.wire}-$researcher-$value"
    )

  /** A source record about a researcher (no work): category GRAPH_RECORD. */
  def recordItem(researcher: String): EvidenceItem =
    item(
      EvidenceType.SourceRecord,
      researcher,
      s"serving:researchers/record?researcherId=$researcher",
      recordId = s"record-$researcher"
    )

  /** A retrieved text chunk (semantic context): never deterministic. */
  def chunkItem(subject: String, text: String): EvidenceItem =
    item(
      EvidenceType.TextChunk,
      subject,
      "s3://adv-curated-bucket/adv/test/semantic-context/x.txt",
      chunkId = Some(
        right(
          ChunkId
            .of(subject, "semantic-summary-v1", "RESEARCHER_PROFILE", 0, Sha256.contentHash(text))
        )
      ),
      text = Some(text),
      recordId = s"chunk-$subject"
    )

  def deterministic(i: EvidenceItem): DeterministicEvidence =
    DeterministicEvidence
      .fromGraph(i, "adversarial-graph-agent-v1")
      .fold(
        e => throw new IllegalArgumentException(e),
        identity
      )

  /**
   * Assembled evidence over `det` (deterministic section) plus `extra` bundle items that are in the
   * bundle but in neither section (the semantic section can only be built by rag from a checked
   * context item, so it stays empty here).
   */
  def assembled(
      det: Vector[DeterministicEvidence],
      extra: Vector[EvidenceItem] = Vector.empty,
      identities: Vector[IdentityFact] = Vector.empty,
      gaps: Vector[StageGap] = Vector.empty,
      queryId: String = "q-adv-c"
  ): AssembledEvidence = {
    val items = det.map(_.item) ++ extra
    val bundle = StorageKit.bundle(queryId, items)
    AssembledEvidence(
      "evidence-assembly-v1",
      queryId,
      bundle,
      identities,
      det,
      Vector.empty,
      Vector.empty,
      gaps,
      0,
      BudgetUsage(20, items.size, 5, 0, 10000, 100),
      Vector.empty
    )
  }

  val D: CollaborationMetric = CollaborationMetric.DistinctCoauthorCount
}
