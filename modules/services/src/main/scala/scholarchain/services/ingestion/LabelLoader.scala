package scholarchain.services.ingestion

import java.io.IOException
import java.nio.charset.StandardCharsets

import scala.collection.mutable

import scholarchain.core.{ExportTable, LoadManifest, LoadTarget, S3LoadManifest, Wire}
import scholarchain.rag.render.LabelIndex
import scholarchain.storage.ports.{CellValue, ExportRow, ExportRowScanner, RunDirectory}

/** The label index of one run and how many rows of each label table it holds. */
final case class LoadedLabels(index: LabelIndex, researchers: Int, works: Int, venues: Int)

/**
 * Builds rag's [[LabelIndex]] from the same Spark run: the `researchers`, `works`, and `venues`
 * tables of the run's ordinary-S3 load manifest (`_reports/load-manifests/s3.json`), read in the
 * selection windows through storage's verified JSON Lines row source. Only the label columns are
 * kept in memory. Every bound is configured.
 */
object LabelLoader {
  private val Columns = LabelIndex.Columns

  def load(
      run: RunDirectory,
      runId: String,
      windows: Vector[String],
      maxManifestBytes: Long,
      settings: LabelSettings,
      scanner: ExportRowScanner
  ): Either[Vector[String], LoadedLabels] = {
    val path = LoadManifest.relativePath(LoadTarget.S3)
    for {
      bytes <- RunFiles.readBounded(run, path, maxManifestBytes)
      manifest <- Wire
        .decode[LoadManifest](new String(bytes, StandardCharsets.UTF_8))
        .left
        .map(_.map(e => s"$path ${e.path}: ${e.code}: ${e.message}"))
        .flatMap {
          case m: S3LoadManifest => Right(m)
          case other =>
            Left(
              Vector(s"$path: target is '${other.target.wire}', expected '${LoadTarget.S3.wire}'")
            )
        }
      _ <-
        if (manifest.runId == runId) Right(())
        else
          Left(
            Vector(s"$path: run ${manifest.runId} differs from the vector manifest's run $runId")
          )
      _ <- {
        val unknown = windows.filterNot(manifest.windows.contains)
        if (unknown.isEmpty) Right(())
        else Left(Vector(s"$path: windows not in the manifest: ${unknown.mkString(", ")}"))
      }
      tables <- {
        val names =
          Vector(settings.researchersTable, settings.worksTable, settings.venuesTable)
        val found = names.map(n => n -> manifest.tables.find(_.table == n))
        val missing = found.collect { case (n, None) => n }
        if (missing.nonEmpty) Left(Vector(s"$path: no table ${missing.mkString(", ")}"))
        else Right(found.map(_._2.get))
      }
      researchers <- rows(
        run,
        tables(0),
        windows,
        settings,
        scanner,
        Vector(Columns.ResearcherId, Columns.DisplayName, Columns.Window)
      )
      works <- rows(
        run,
        tables(1),
        windows,
        settings,
        scanner,
        Vector(Columns.WorkId, Columns.Title, Columns.VenueId, Columns.Window)
      )
      venues <- rows(
        run,
        tables(2),
        windows,
        settings,
        scanner,
        Vector(Columns.VenueId, Columns.VenueName, Columns.Window)
      )
      index <- LabelIndex
        .build(researchers.iterator, works.iterator, venues.iterator, settings.maxEntries)
        .left
        .map(e => Vector(s"labels: $e"))
    } yield LoadedLabels(index, researchers.size, works.size, venues.size)
  }

  private def rows(
      run: RunDirectory,
      table: ExportTable,
      windows: Vector[String],
      settings: LabelSettings,
      scanner: ExportRowScanner,
      keep: Vector[String]
  ): Either[Vector[String], Vector[ExportRow]] = {
    val missing = keep.filterNot(c => table.columns.exists(_.name == c))
    if (missing.nonEmpty)
      Left(Vector(s"label table ${table.table}: no column ${missing.mkString(", ")}"))
    else {
      val out = mutable.ArrayBuffer.empty[ExportRow]
      val errors = windows.flatMap { w =>
        if (!table.rowsByWindow.contains(w)) None
        else {
          val got = mutable.ArrayBuffer.empty[ExportRow]
          scanner.scan(run, table, w, settings.maxRowsPerTable) { batch =>
            got ++= batch.map(r =>
              ExportRow(keep.map(c => c -> r.cells.getOrElse(c, CellValue.Null)).toMap)
            )
          } match {
            case Left(e)  => Some(s"label table ${table.table}/window=$w: ${e.describe}")
            case Right(_) => out ++= got; None
          }
        }
      }
      if (errors.nonEmpty) Left(errors) else Right(out.toVector)
    }
  }
}

/** Bounded reads of small run files (manifests). */
object RunFiles {

  def readBounded(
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
            val body = in.readNBytes(math.min(max, Int.MaxValue - 16L).toInt + 1)
            if (body.length.toLong > max) Left(Vector(s"$path: above s3.max-manifest-bytes"))
            else Right(body)
          } finally in.close()
        } catch {
          case e: IOException => Left(Vector(s"$path: ${e.getClass.getSimpleName}"))
        }
    }
}
