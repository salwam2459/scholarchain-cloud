package scholarchain.storage.loaders

import scholarchain.core._
import scholarchain.storage.config.StorageLoaderSettings
import scholarchain.storage.items.{ArtifactEntry, ArtifactRegistryTable, ItemWriteOutcome}
import scholarchain.storage.ports._
import scholarchain.storage.vectors._

/** The overall result of one S3 Vectors manifest load. */
final case class VectorLoadReport(
    runId: Option[String],
    status: StagingStatus,
    rowRejects: Vector[VectorOutcome.Rejected],
    written: VectorWriteReport,
    registrations: Vector[ItemWriteOutcome],
    refusal: Vector[String],
    ledgerErrors: Vector[String]
)

/**
 * Loads one Spark run's S3 Vectors load manifest (`_reports/load-manifests/s3-vectors.json`).
 *
 * Steps:
 *
 *   1. Read and decode the manifest and its RunManifest (core validation; `runId`, `stage`,
 *      `codeVersion`, and snapshot must agree). The configured `s3vectors.windows` must be manifest
 *      windows, and every configured index must exist with exactly its configured definition
 *      ([[VectorChecks.verifyIndexes]]); indexes are never created here. Any failure refuses the
 *      load.
 *   2. For each mapping: the configured identity columns (`s3vectors.columns`) must be among its
 *      metadata columns (else the whole mapping is [[RejectReason.UnsupportedMapping]]); every data
 *      file is verified (presence, length, SHA-256); the rows of each configured window are read
 *      through the [[ExportRowSource]] (bounded by `max-rows-per-table`) and counted against
 *      `rowsByWindow`.
 *   3. Each row is routed by its document type to the one index that lists it, and handed to the
 *      [[VectorContentProvider]] (the embedding stage) for text and embedding. Rows with missing or
 *      malformed identity fields, an unrouted document type, or a provider refusal are rejected.
 *   4. The documents go to the [[VectorWriter]] (validation, duplicate keys, idempotency, text
 *      objects, batched PutVectors, run ledger).
 *   5. When nothing was rejected, every mapped table is registered in ArtifactRegistry (target
 *      `s3-vectors`), and `Finished` is recorded.
 *
 * Like the Neptune loader, this one reads rows only through [[ExportRowSource]]; the production
 * implementation (`scholarchain.storage.rows.JsonLinesRowSource`) reads the JSON Lines copies of a
 * `spark-load-manifest-v2` manifest and refuses v1 tables, which have no copy.
 */
final class S3VectorsManifestLoader(
    writer: VectorWriter,
    catalog: VectorIndexCatalog,
    rowSource: ExportRowSource,
    provider: VectorContentProvider,
    registry: ArtifactRegistryTable,
    settings: StorageLoaderSettings,
    ledger: LoadLedger
) {
  val Target: String = LoadTarget.S3Vectors.wire
  val Producer = "storage.s3-vectors-loader"
  private val vectors = settings.s3vectors

  def load(run: RunDirectory): VectorLoadReport = {
    val ledgerErrors = Vector.newBuilder[String]
    def log(e: LoadEvent): Unit = ledger.record(e).left.foreach(err => ledgerErrors += err.describe)
    val manifestPath = LoadManifest.relativePath(LoadTarget.S3Vectors)

    val header =
      VectorManifestHeader.read(run, settings, catalog, vectors.windows, "s3vectors.windows")

    header match {
      case Left(errors) =>
        log(LoadEvent.ManifestRefused("", Target, s"${run.describe}/$manifestPath", errors))
        ledger.flush().left.foreach(err => ledgerErrors += err.describe)
        VectorLoadReport(
          None,
          StagingStatus.Refused,
          Vector.empty,
          VectorWriteReport(Vector.empty, Vector.empty),
          Vector.empty,
          errors,
          ledgerErrors.result()
        )
      case Right(h) =>
        val (m, lmBytes, runManifest, rmBytes) =
          (h.manifest, h.manifestBytes, h.runManifest, h.runManifestBytes)
        val runId = m.runId
        val rowRejects = Vector.newBuilder[VectorOutcome.Rejected]
        val documents = m.vectors.flatMap(mapping => documentsOf(run, mapping, rowRejects))
        val rejectedRows = rowRejects.result()
        rejectedRows.foreach(r =>
          log(LoadEvent.Rejected(runId, Target, r.subject, r.reason, r.detail))
        )
        val context = VectorLoadContext(
          runId,
          m.snapshot,
          Producer,
          runManifest.provenance.sourceDataset,
          runManifest.provenance.policyVersion
        )
        val written = writer.write(context, documents)
        ledgerErrors ++= written.ledgerErrors
        val clean = rejectedRows.isEmpty && written.rejected.isEmpty
        val registrations =
          if (!clean) Vector.empty
          else
            m.tables.sortBy(_.table).map { t =>
              val o = registry.register(
                ArtifactEntry(
                  runId,
                  LoadTarget.S3Vectors,
                  t,
                  None,
                  m.stage,
                  m.codeVersion,
                  m.snapshot,
                  m.schemaVersion,
                  "sha256:" + Sha256.hex(lmBytes),
                  "sha256:" + Sha256.hex(rmBytes),
                  runManifest.provenance
                ),
                a =>
                  log(
                    LoadEvent.Retried(
                      runId,
                      Target,
                      s"artifact-registry/${t.table}",
                      a.operation,
                      a.attempt,
                      a.delayMillis,
                      a.error.describe
                    )
                  )
              )
              log(ItemWriteOutcome.eventOf(runId, Target, o))
              o
            }
        val registrationsOk = registrations.forall {
          case _: ItemWriteOutcome.Created | _: ItemWriteOutcome.Unchanged => true
          case _                                                           => false
        }
        val rejected = rejectedRows.size + written.rejected.size +
          registrations.count(r =>
            !r.isInstanceOf[ItemWriteOutcome.Created] && !r.isInstanceOf[ItemWriteOutcome.Unchanged]
          )
        val complete = clean && registrationsOk
        log(
          LoadEvent.Finished(
            runId,
            Target,
            run.describe,
            stored = written.stored,
            unchanged = written.unchanged,
            rejected = rejected,
            complete = complete
          )
        )
        ledger.flush().left.foreach(err => ledgerErrors += err.describe)
        val errors = ledgerErrors.result()
        VectorLoadReport(
          Some(runId),
          if (complete && errors.isEmpty) StagingStatus.Complete else StagingStatus.Incomplete,
          rejectedRows,
          written,
          registrations,
          Vector.empty,
          errors
        )
    }
  }

  /** The documents of one mapping; every refused row or mapping is added to `rejects`. */
  private def documentsOf(
      run: RunDirectory,
      mapping: VectorMapping,
      rejects: scala.collection.mutable.Builder[VectorOutcome.Rejected, Vector[
        VectorOutcome.Rejected
      ]]
  ): Vector[VectorDocument] = {
    val t = mapping.table
    val missing = VectorRows.missingColumns(mapping, settings)
    if (missing.nonEmpty) {
      rejects += VectorOutcome.Rejected(
        t.table,
        RejectReason.UnsupportedMapping,
        s"configured s3vectors.columns ${missing.mkString(", ")} are not metadata columns of ${t.table}"
      )
      Vector.empty
    } else
      ExportFileCheck.verify(run, t) match {
        case Some((reason, detail)) =>
          rejects += VectorOutcome.Rejected(t.table, reason, detail)
          Vector.empty
        case None =>
          vectors.windows.flatMap { w =>
            val part = s"${t.table}/window=$w"
            rowSource.rows(run, t, w, vectors.maxRowsPerTable) match {
              case Left(e) =>
                rejects += VectorOutcome.Rejected(
                  part,
                  ExportFileCheck.rowSourceReason(e),
                  e.describe
                )
                Vector.empty
              case Right(rs) if rs.size.toLong != t.rowsByWindow.getOrElse(w, 0L) =>
                rejects += VectorOutcome.Rejected(
                  part,
                  RejectReason.SourceUnreadable,
                  s"read ${rs.size} rows, the manifest declares ${t.rowsByWindow.getOrElse(w, 0L)}"
                )
                Vector.empty
              case Right(rs) =>
                rs.zipWithIndex.flatMap { case (r, i) => rowDocuments(mapping, w, r, i, rejects) }
            }
          }
      }
  }

  private def rowDocuments(
      mapping: VectorMapping,
      window: String,
      row: ExportRow,
      ordinal: Int,
      rejects: scala.collection.mutable.Builder[VectorOutcome.Rejected, Vector[
        VectorOutcome.Rejected
      ]]
  ): Vector[VectorDocument] =
    VectorRows.identify(mapping, window, row, ordinal, settings) match {
      case Left(rejected) =>
        rejects += rejected
        Vector.empty
      case Right(IdentifiedRow(idx, tw, source, sourceRef)) =>
        val subject = s"${mapping.table.table}/window=$window/${source.sourceKey}"
        def reject(reason: RejectReason, detail: String): Vector[VectorDocument] = {
          rejects += VectorOutcome.Rejected(subject, reason, detail)
          Vector.empty
        }
        provider.render(source) match {
          case Left(why) =>
            reject(RejectReason.InvalidRecord, s"the content provider refused the row: $why")
          case Right(chunks) if chunks.isEmpty =>
            reject(RejectReason.InvalidRecord, "the content provider returned no chunk")
          case Right(chunks) if chunks.size > 1 && chunks.exists(_.chunkId.isEmpty) =>
            reject(
              RejectReason.InvalidRecord,
              s"${chunks.size} chunks, not every one has a chunk ID"
            )
          case Right(chunks) =>
            chunks.map(c =>
              VectorDocument(
                idx.logicalName,
                source.documentType,
                source.subjectId,
                tw,
                source.sourceKey,
                source.sourceVersion,
                sourceRef,
                c.chunkId,
                c.text,
                c.textFormatVersion,
                c.embedding,
                c.modelVersion,
                c.attributes
              )
            )
        }
    }
}
