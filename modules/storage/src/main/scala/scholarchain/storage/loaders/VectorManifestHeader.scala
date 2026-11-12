package scholarchain.storage.loaders

import java.io.IOException
import java.nio.charset.StandardCharsets

import scholarchain.core._
import scholarchain.storage.config.{StorageLoaderSettings, VectorIndexSettings}
import scholarchain.storage.ports._
import scholarchain.storage.vectors.{VectorChecks, VectorOutcome}

/**
 * The verified header of one Spark run's S3 Vectors load manifest: the manifest and its
 * RunManifest, with their exact bytes (their hashes are provenance).
 */
final case class VectorManifestHeader(
    manifest: S3VectorsLoadManifest,
    manifestBytes: Array[Byte],
    runManifest: RunManifest,
    runManifestBytes: Array[Byte]
) {
  def manifestSha256: String = "sha256:" + Sha256.hex(manifestBytes)
  def runManifestSha256: String = "sha256:" + Sha256.hex(runManifestBytes)
}

object VectorManifestHeader {

  /**
   * Reads and decodes `_reports/load-manifests/s3-vectors.json` and its RunManifest (core
   * validation; `runId`, `stage`, `codeVersion`, and snapshot must agree), checks that `windows`
   * (configured under `windowsKey`) are manifest windows, and that every configured index exists
   * with exactly its configured definition. Indexes are never created. Left lists every problem.
   */
  def read(
      run: RunDirectory,
      settings: StorageLoaderSettings,
      catalog: VectorIndexCatalog,
      windows: Vector[String],
      windowsKey: String
  ): Either[Vector[String], VectorManifestHeader] = {
    val manifestPath = LoadManifest.relativePath(LoadTarget.S3Vectors)
    for {
      lm <- readBounded(run, manifestPath, settings.s3.maxManifestBytes)
      m <- Wire
        .decode[LoadManifest](utf8(lm))
        .left
        .map(_.map(e => s"$manifestPath ${e.path}: ${e.code}: ${e.message}"))
        .flatMap {
          case v: S3VectorsLoadManifest => Right(v)
          case other =>
            Left(
              Vector(
                s"$manifestPath: target is '${other.target.wire}', expected '${LoadTarget.S3Vectors.wire}'"
              )
            )
        }
      rm <- readBounded(run, m.runManifest, settings.s3.maxManifestBytes)
      runManifest <- Wire
        .decode[RunManifest](utf8(rm))
        .left
        .map(_.map(e => s"${m.runManifest} ${e.path}: ${e.code}: ${e.message}"))
      _ <- crossCheck(m, runManifest)
      _ <- {
        val unknown = windows.filterNot(m.windows.contains)
        if (unknown.isEmpty) Right(())
        else Left(Vector(s"configured $windowsKey not in the manifest: ${unknown.mkString(", ")}"))
      }
      _ <- {
        val problems = VectorChecks.verifyIndexes(catalog, settings.s3vectors)
        if (problems.isEmpty) Right(()) else Left(problems)
      }
    } yield VectorManifestHeader(m, lm, runManifest, rm)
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

  private def readBounded(
      run: RunDirectory,
      path: String,
      max: Long
  ): Either[Vector[String], Array[Byte]] =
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

  private def utf8(bytes: Array[Byte]): String = new String(bytes, StandardCharsets.UTF_8)
}

/** One exported row with its routing resolved: the index, the parsed window, and the source. */
final case class IdentifiedRow(
    index: VectorIndexSettings,
    window: TimeWindow,
    source: VectorSourceRow,
    sourceRef: String
)

/** Row identity and routing rules shared by the S3 Vectors loader and the embedding queue. */
object VectorRows {

  /** The configured identity columns that are neither metadata columns nor the key column. */
  def missingColumns(mapping: VectorMapping, settings: StorageLoaderSettings): Vector[String] = {
    val cols = settings.s3vectors.columns
    Vector(cols.documentType, cols.subjectId, cols.sourceVersion)
      .filterNot(c => mapping.metadataColumns.contains(c) || c == mapping.vectorKeyColumn)
  }

  /**
   * The identity of one row of `mapping` in partition `window`: the key, document type, subject,
   * and source version must be non-empty text; the partition column (when present) must hold the
   * window; the document type must be routed to exactly one configured index. Left is the reject.
   */
  def identify(
      mapping: VectorMapping,
      window: String,
      row: ExportRow,
      ordinal: Int,
      settings: StorageLoaderSettings
  ): Either[VectorOutcome.Rejected, IdentifiedRow] = {
    val t = mapping.table
    val cols = settings.s3vectors.columns
    def text(c: String): Option[String] = row.at(c) match {
      case CellValue.Text(s) if s != null && s.trim.nonEmpty => Some(s)
      case _                                                 => None
    }
    val key = text(mapping.vectorKeyColumn)
    val subject = s"${t.table}/window=$window/${key.getOrElse(s"row-$ordinal")}"
    def reject(reason: RejectReason, detail: String) =
      Left(VectorOutcome.Rejected(subject, reason, detail))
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
      (settings.s3vectors.indexForDocumentType(documentType), TimeWindow.parse(window)) match {
        case (None, _) =>
          reject(
            RejectReason.InvalidRecord,
            s"no configured index holds document type '$documentType'"
          )
        case (_, Left(e)) => reject(RejectReason.InvalidRecord, e)
        case (Some(idx), Right(tw)) =>
          Right(
            IdentifiedRow(
              idx,
              tw,
              VectorSourceRow(
                idx.logicalName,
                documentType,
                text(cols.subjectId).get,
                window,
                key.get,
                text(cols.sourceVersion).get,
                row.at(mapping.contentColumn),
                mapping.metadataColumns.map(c => c -> row.at(c)).toMap
              ),
              s"${t.path}/${t.partitionColumn}=$window"
            )
          )
      }
    }
  }
}
