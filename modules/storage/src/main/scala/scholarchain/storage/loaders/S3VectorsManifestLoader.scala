package scholarchain.storage.loaders

import java.io.IOException
import java.nio.charset.StandardCharsets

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
      for {
        lm <- readBounded(run, manifestPath)
        m <- Wire
          .decode[LoadManifest](utf8(lm))
          .left
          .map(_.map(e => s"$manifestPath ${e.path}: ${e.code}: ${e.message}"))
          .flatMap {
            case v: S3VectorsLoadManifest => Right(v)
            case other =>
              Left(Vector(s"$manifestPath: target is '${other.target.wire}', expected '$Target'"))
          }
        rm <- readBounded(run, m.runManifest)
        runManifest <- Wire
          .decode[RunManifest](utf8(rm))
          .left
          .map(_.map(e => s"${m.runManifest} ${e.path}: ${e.code}: ${e.message}"))
        _ <- crossCheck(m, runManifest)
        _ <- {
          val unknown = vectors.windows.filterNot(m.windows.contains)
          if (unknown.isEmpty) Right(())
          else
            Left(
              Vector(s"configured s3vectors.windows not in the manifest: ${unknown.mkString(", ")}")
            )
        }
        _ <- {
          val problems = VectorChecks.verifyIndexes(catalog, vectors)
          if (problems.isEmpty) Right(()) else Left(problems)
        }
      } yield (m, lm, runManifest, rm)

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
      case Right((m, lmBytes, runManifest, rmBytes)) =>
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
    val cols = vectors.columns
    val roles = Vector(cols.documentType, cols.subjectId, cols.sourceVersion)
    val missing =
      roles.filterNot(c => mapping.metadataColumns.contains(c) || c == mapping.vectorKeyColumn)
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
  ): Vector[VectorDocument] = {
    val t = mapping.table
    val cols = vectors.columns
    def text(c: String): Option[String] = row.at(c) match {
      case CellValue.Text(s) if s != null && s.trim.nonEmpty => Some(s)
      case _                                                 => None
    }
    val key = text(mapping.vectorKeyColumn)
    val subject = s"${t.table}/window=$window/${key.getOrElse(s"row-$ordinal")}"
    def reject(reason: RejectReason, detail: String): Vector[VectorDocument] = {
      rejects += VectorOutcome.Rejected(subject, reason, detail)
      Vector.empty
    }
    val fields = Vector(
      mapping.vectorKeyColumn -> key,
      cols.documentType -> text(cols.documentType),
      cols.subjectId -> text(cols.subjectId),
      cols.sourceVersion -> text(cols.sourceVersion)
    )
    val absent = fields.collect { case (c, None) => c }
    val partitionValue = row.at(t.partitionColumn)
    if (absent.nonEmpty)
      reject(RejectReason.InvalidMetadata, s"missing or non-text ${absent.distinct.mkString(", ")}")
    else if (partitionValue != CellValue.Null && partitionValue != CellValue.Text(window))
      reject(
        RejectReason.InvalidRecord,
        s"${t.partitionColumn} is $partitionValue in partition $window"
      )
    else {
      val documentType = text(cols.documentType).get
      (vectors.indexForDocumentType(documentType), TimeWindow.parse(window)) match {
        case (None, _) =>
          reject(
            RejectReason.InvalidRecord,
            s"no configured index holds document type '$documentType'"
          )
        case (_, Left(e)) => reject(RejectReason.InvalidRecord, e)
        case (Some(idx), Right(tw)) =>
          val source = VectorSourceRow(
            idx.logicalName,
            documentType,
            text(cols.subjectId).get,
            window,
            key.get,
            text(cols.sourceVersion).get,
            row.at(mapping.contentColumn),
            mapping.metadataColumns.map(c => c -> row.at(c)).toMap
          )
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
                  documentType,
                  source.subjectId,
                  tw,
                  source.sourceKey,
                  source.sourceVersion,
                  s"${t.path}/${t.partitionColumn}=$window",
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
  }

  private def crossCheck(m: S3VectorsLoadManifest, r: RunManifest): Either[Vector[String], Unit] = {
    val errors =
      Vector(
        ("runId", m.runId, r.runId),
        ("stage", m.stage, r.stage),
        ("codeVersion", m.codeVersion, r.codeVersion),
        ("snapshot", m.snapshot, r.provenance.snapshot)
      ).collect {
        case (field, a, b) if a != b =>
          s"${m.runManifest}: $field '$b' differs from the load manifest's '$a'"
      }
    if (errors.isEmpty) Right(()) else Left(errors)
  }

  private def readBounded(run: RunDirectory, path: String): Either[Vector[String], Array[Byte]] = {
    val max = settings.s3.maxManifestBytes
    run.source(path) match {
      case Left(e)     => Left(Vector(s"$path: ${e.describe}"))
      case Right(None) => Left(Vector(s"$path: missing from ${run.describe}"))
      case Right(Some(src)) if src.length > max =>
        Left(Vector(s"$path: ${src.length} bytes, above s3.max-manifest-bytes $max"))
      case Right(Some(src)) =>
        try {
          val in = src.openStream()
          try {
            val body = in.readNBytes(max.toInt + 1)
            if (body.length.toLong > max) Left(Vector(s"$path: above s3.max-manifest-bytes"))
            else Right(body)
          } finally in.close()
        } catch {
          case e: IOException =>
            Left(Vector(s"$path: ${e.getClass.getSimpleName}: ${e.getMessage}"))
        }
    }
  }

  private def utf8(bytes: Array[Byte]): String = new String(bytes, StandardCharsets.UTF_8)
}
