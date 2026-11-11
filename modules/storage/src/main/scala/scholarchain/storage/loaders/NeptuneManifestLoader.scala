package scholarchain.storage.loaders

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.collection.mutable

import scholarchain.core._
import scholarchain.storage.config.{S3Buckets, StorageLoaderSettings}
import scholarchain.storage.graph._
import scholarchain.storage.items.{ArtifactEntry, ArtifactRegistryTable, ItemWriteOutcome}
import scholarchain.storage.objects._
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt, Sleeper}

/** What happened to one load part (`nodes` or `edges`). */
sealed trait LoadPartResult {
  def part: String
}

object LoadPartResult {

  /** The completion marker exists: this exact staged content was loaded before; no job ran. */
  final case class AlreadyLoaded(part: String, marker: ObjectLocation) extends LoadPartResult

  /** A job ran; `outcome` says how it ended. */
  final case class Ran(part: String, loadId: String, outcome: JobOutcome) extends LoadPartResult

  /** `StartLoaderJob` failed (permanently or after the retry budget). */
  final case class StartFailed(part: String, error: StorageError) extends LoadPartResult

  /** The part was not attempted, for the stated reason. */
  final case class NotAttempted(part: String, reason: String) extends LoadPartResult
}

/** The overall result of one Neptune manifest load. */
final case class GraphLoadReport(
    runId: Option[String],
    status: StagingStatus,
    nodes: Int,
    edges: Int,
    rejects: Vector[RowReject],
    staged: Vector[WriteOutcome],
    parts: Vector[LoadPartResult],
    registrations: Vector[ItemWriteOutcome],
    refusal: Vector[String],
    ledgerErrors: Vector[String]
)

/**
 * Loads one Spark run's Neptune load manifest (`_reports/load-manifests/neptune.json`) into Neptune
 * through the bulk loader.
 *
 * Steps:
 *
 *   1. Read and decode the Neptune manifest and its RunManifest (core validation; `runId`, `stage`,
 *      `codeVersion`, and snapshot must agree), and the run's S3 manifest for the coauthor support
 *      table (same `runId` and same `schemaVersion`). The configured windows must all be manifest
 *      windows. Any failure refuses the load.
 *   2. Verify every Parquet data file of every used table (presence, length, SHA-256), read the
 *      rows of each used partition through the [[ExportRowSource]] (bounded by
 *      `max-rows-per-table`), and check the row count against the manifest's `rowsByWindow`. With a
 *      `spark-load-manifest-v2` manifest the production row source
 *      (`scholarchain.storage.rows.JsonLinesRowSource`) reads each table's JSON Lines copy,
 *      including the coauthor-edge-support copy, and verifies those files itself before returning
 *      rows; a v1 manifest has no copies, so that source refuses its tables (each a
 *      `SOURCE_UNREADABLE` reject).
 *   3. Validate with [[GraphValidator]]; every refused row (and refused mapping) is recorded in the
 *      run ledger and never loaded.
 *   4. Render the accepted records as Neptune openCypher CSV ([[NeptuneCsv]]) and stage them,
 *      create-only, in the graph zone under
 *      `<stage>/snapshot=<s>/schema=neptune-opencypher-csv-v1/run=<r>/neptune/selection-<hex>/`,
 *      where `<hex>` hashes everything that decides the staged bytes (format version, manifest
 *      hashes, windows, metrics window, support table, file and value bounds).
 *   5. Load `nodes/` and then `edges/` (edges only after the node job completed). A part whose
 *      completion marker (`load-<part>.json`) exists is skipped; otherwise one `StartLoaderJob` is
 *      sent with the configured options and polled by [[LoadJobPoller]]; on completion the marker
 *      is written create-only.
 *   6. When everything completed with no reject, register every used table in ArtifactRegistry
 *      (target `neptune`).
 *
 * Idempotency: node and edge IDs are the exported core IDs; staged files are deterministic and
 * create-only (a rerun is Unchanged); completed parts are skipped by marker; a part that was loaded
 * but not marked (a crash between completion and marker) is loaded again with the same IDs, which
 * creates nothing new; and with mode AUTO an interrupted job of the same source is resumed.
 */
final class NeptuneManifestLoader(
    writer: VersionedObjectWriter,
    objectStore: ObjectStore,
    buckets: S3Buckets,
    bulkLoader: GraphBulkLoader,
    rowSource: ExportRowSource,
    registry: ArtifactRegistryTable,
    settings: StorageLoaderSettings,
    region: String,
    retrier: Retrier,
    sleeper: Sleeper,
    ledger: LoadLedger
) {
  val Target: String = LoadTarget.Neptune.wire
  val Producer = "storage.neptune-loader"
  private val neptune = settings.neptune
  private val poller = new LoadJobPoller(bulkLoader, retrier, sleeper, neptune)

  def load(run: RunDirectory): GraphLoadReport = {
    val ledgerErrors = Vector.newBuilder[String]
    def log(e: LoadEvent): Unit = ledger.record(e).left.foreach(err => ledgerErrors += err.describe)

    val manifestPath = LoadManifest.relativePath(LoadTarget.Neptune)
    val s3Path = LoadManifest.relativePath(LoadTarget.S3)
    val header =
      for {
        lm <- readBounded(run, manifestPath)
        m <- decode(manifestPath, lm).flatMap {
          case n: NeptuneLoadManifest => Right(n)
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
          val unknown = neptune.windows.filterNot(m.windows.contains)
          if (unknown.isEmpty) Right(())
          else
            Left(
              Vector(s"configured neptune.windows not in the manifest: ${unknown.mkString(", ")}")
            )
        }
        s3 <- readSupport(run, s3Path, m)
      } yield (m, lm, runManifest, rm, s3)

    header match {
      case Left(errors) =>
        log(LoadEvent.ManifestRefused("", Target, s"${run.describe}/$manifestPath", errors))
        GraphLoadReport(
          None,
          StagingStatus.Refused,
          0,
          0,
          Vector.empty,
          Vector.empty,
          Vector.empty,
          Vector.empty,
          errors,
          ledgerErrors.result()
        )
      case Right((m, lmBytes, runManifest, rmBytes, support)) =>
        val runId = m.runId
        def onRetry(subject: String)(a: RetryAttempt): Unit =
          log(
            LoadEvent.Retried(
              runId,
              Target,
              subject,
              a.operation,
              a.attempt,
              a.delayMillis,
              a.error.describe
            )
          )
        val readRejects = Vector.newBuilder[RowReject]
        val rows = readRows(run, m, support.map(_._1), readRejects)
        val batch = new GraphValidator(neptune, runManifest.provenance).validate(
          m,
          (t, w) => rows.get((t.table, w)).flatten,
          support.map(_._1)
        )
        val rejects = readRejects.result() ++ batch.rejects
        rejects.foreach(r => log(LoadEvent.Rejected(runId, Target, r.subject, r.reason, r.detail)))

        val selection = selectionHash(lmBytes, rmBytes, support.map(_._2))
        val prefix = ObjectLayout.runPrefix(
          settings.s3.rootPrefix,
          S3Zone.Graph,
          m.stage,
          m.snapshot,
          NeptuneCsv.FormatVersion,
          runId
        )
        val provenance = ObjectProvenance(
          SourceType.ScholarChain,
          runId,
          manifestPath,
          m.snapshot,
          runId,
          Producer,
          NeptuneCsv.FormatVersion,
          runManifest.provenance.policyVersion
        )
        def location(name: String): Either[String, ObjectLocation] =
          ObjectLayout.location(
            settings.s3.rootPrefix,
            buckets,
            VersionedKey(
              S3Zone.Graph,
              m.stage,
              m.snapshot,
              NeptuneCsv.FormatVersion,
              runId,
              s"neptune/selection-$selection/$name"
            ),
            settings.s3.maxKeyBytes
          )
        def stage(name: String, body: Array[Byte]): WriteOutcome =
          location(name) match {
            case Left(e) =>
              WriteOutcome.Rejected(
                ObjectLocation(buckets.curated, name),
                RejectReason.InvalidKey,
                e
              )
            case Right(loc) =>
              writer.write(
                loc,
                ObjectSource.bytes(body),
                Some("sha256:" + Sha256.hex(body)),
                Some(body.length.toLong),
                provenance,
                onRetry(loc.toString)
              )
          }
        val nodeFiles = NeptuneCsv.nodeFiles(batch.nodes, neptune.maxRowsPerFile)
        val edgeFiles = NeptuneCsv.edgeFiles(batch.edges, neptune.maxRowsPerFile)
        val staged =
          nodeFiles.map { case (n, f) => stage(s"nodes/$n", f.body) } ++
            edgeFiles.map { case (n, f) => stage(s"edges/$n", f.body) }
        staged.foreach(o => log(eventOf(runId, o)))
        val stagingOk = staged.forall(!_.isInstanceOf[WriteOutcome.Rejected]) && prefix.isRight

        def runPart(part: String, hasFiles: Boolean, previousOk: Boolean): LoadPartResult =
          if (!stagingOk) LoadPartResult.NotAttempted(part, "staging was incomplete")
          else if (!previousOk) LoadPartResult.NotAttempted(part, "the node load did not complete")
          else if (!hasFiles) LoadPartResult.NotAttempted(part, "no accepted records")
          else
            location(s"load-$part.json") match {
              case Left(e) => LoadPartResult.NotAttempted(part, e)
              case Right(marker) =>
                retrier.run("HeadObject", onRetry(marker.toString))(
                  objectStore.head(marker)
                ) match {
                  case Left(e)        => LoadPartResult.StartFailed(part, e)
                  case Right(Some(_)) => LoadPartResult.AlreadyLoaded(part, marker)
                  case Right(None) =>
                    val source =
                      s"s3://${buckets.curated}/${prefix.toOption.get}neptune/selection-$selection/$part/"
                    val request = BulkLoadRequest(
                      source = source,
                      format = neptune.loader.format,
                      s3BucketRegion = region,
                      iamRoleArn = neptune.loader.loadRoleArn,
                      mode = neptune.loader.mode,
                      failOnError = neptune.loader.failOnError,
                      parallelism = neptune.loader.parallelism,
                      updateSingleCardinalityProperties =
                        neptune.loader.updateSingleCardinalityProperties,
                      queueRequest = neptune.loader.queueRequest,
                      userProvidedEdgeIds = true
                    )
                    retrier.run("StartLoaderJob", onRetry(source))(
                      bulkLoader.start(request)
                    ) match {
                      case Left(e) => LoadPartResult.StartFailed(part, e)
                      case Right(loadId) =>
                        val outcome = poller.await(loadId, onRetry(s"$source#$loadId"))
                        outcome match {
                          case JobOutcome.Completed(s, _) =>
                            val body = utf8Bytes(
                              ujson.write(
                                ujson.Obj(
                                  "schemaVersion" -> "neptune-load-marker-v1",
                                  "loadId" -> loadId,
                                  "source" -> source,
                                  "status" -> s.status,
                                  "totalRecords" -> ujson.Num(s.totalRecords.toDouble)
                                ),
                                indent = 2
                              ) + "\n"
                            )
                            val w = writer.write(
                              marker,
                              ObjectSource.bytes(body),
                              Some("sha256:" + Sha256.hex(body)),
                              Some(body.length.toLong),
                              provenance,
                              onRetry(marker.toString)
                            )
                            log(eventOf(runId, w))
                          case _ => ()
                        }
                        LoadPartResult.Ran(part, loadId, outcome)
                    }
                }
            }

        val nodePart = runPart("nodes", nodeFiles.nonEmpty, previousOk = true)
        val nodesOk = completed(nodePart)
        val edgePart = runPart("edges", edgeFiles.nonEmpty, previousOk = nodesOk)
        val parts = Vector(nodePart, edgePart)
        parts.foreach(p => partEvent(runId, p).foreach(log))

        val loaded = nodesOk && (completed(edgePart) || edgeFiles.isEmpty)
        val clean = rejects.isEmpty && stagingOk && loaded
        val registrations =
          if (!clean) Vector.empty
          else
            (m.tables ++ support.map(_._1).toVector)
              .groupBy(_.table)
              .toVector
              .sortBy(_._1)
              .map { case (_, ts) =>
                val o = registry.register(
                  ArtifactEntry(
                    runId,
                    LoadTarget.Neptune,
                    ts.head,
                    None,
                    m.stage,
                    m.codeVersion,
                    m.snapshot,
                    m.schemaVersion,
                    "sha256:" + Sha256.hex(lmBytes),
                    "sha256:" + Sha256.hex(rmBytes),
                    runManifest.provenance
                  ),
                  onRetry(s"artifact-registry/${ts.head.table}")
                )
                log(ItemWriteOutcome.eventOf(runId, Target, o))
                o
              }
        val registrationsOk = registrations.forall {
          case _: ItemWriteOutcome.Created | _: ItemWriteOutcome.Unchanged => true
          case _                                                           => false
        }
        val failedParts = parts.count {
          case _: LoadPartResult.AlreadyLoaded => false
          case p: LoadPartResult.Ran           => !completed(p)
          case LoadPartResult.NotAttempted("edges", _) if edgeFiles.isEmpty && nodesOk => false
          case _                                                                       => true
        }
        val rejected =
          rejects.size + staged.count(_.isInstanceOf[WriteOutcome.Rejected]) + failedParts +
            registrations.count(r =>
              !r.isInstanceOf[ItemWriteOutcome.Created] &&
                !r.isInstanceOf[ItemWriteOutcome.Unchanged]
            )
        val complete = clean && registrationsOk
        log(
          LoadEvent.Finished(
            runId,
            Target,
            run.describe,
            stored = staged.count(_.isInstanceOf[WriteOutcome.Stored]),
            unchanged = staged.count(_.isInstanceOf[WriteOutcome.Unchanged]),
            rejected = rejected,
            complete = complete
          )
        )
        ledger.flush().left.foreach(err => ledgerErrors += err.describe)
        val errors = ledgerErrors.result()
        GraphLoadReport(
          Some(runId),
          if (complete && errors.isEmpty) StagingStatus.Complete else StagingStatus.Incomplete,
          batch.nodes.size,
          batch.edges.size,
          rejects,
          staged,
          parts,
          registrations,
          Vector.empty,
          errors
        )
    }
  }

  private def completed(p: LoadPartResult): Boolean = p match {
    case _: LoadPartResult.AlreadyLoaded                   => true
    case LoadPartResult.Ran(_, _, _: JobOutcome.Completed) => true
    case _                                                 => false
  }

  private def partEvent(runId: String, p: LoadPartResult): Option[LoadEvent] = {
    def rejected(subject: String, reason: RejectReason, detail: String) =
      Some(LoadEvent.Rejected(runId, Target, subject, reason, detail))
    p match {
      case LoadPartResult.Ran(part, id, JobOutcome.Failed(s, polls, logProblem)) =>
        val log = s.errors
          .map(e => s"${e.errorCode} ${e.fileName}#${e.recordNum}: ${e.errorMessage}")
          .mkString(" | ")
        rejected(
          s"$part#$id",
          RejectReason.StoreFailure,
          s"load job ended ${s.status} after $polls polls (records ${s.totalRecords}, parsing " +
            s"errors ${s.parsingErrors}, type errors ${s.datatypeMismatchErrors}, insert errors " +
            s"${s.insertErrors}); error log: ${if (log.isEmpty) "none" else log}" +
            logProblem.fold("")(e => s"; error log unavailable: $e")
        )
      case LoadPartResult.Ran(part, id, JobOutcome.NotFinished(_, last, polls)) =>
        rejected(
          s"$part#$id",
          RejectReason.LoadNotFinished,
          s"still $last after $polls polls (neptune.max-polls); the job may still be running"
        )
      case LoadPartResult.Ran(part, id, JobOutcome.StatusUnavailable(_, e, polls)) =>
        rejected(
          s"$part#$id",
          RejectReason.StoreFailure,
          s"status unavailable after $polls polls: ${e.describe}"
        )
      case LoadPartResult.StartFailed(part, e) =>
        rejected(part, RejectReason.StoreFailure, e.describe)
      case _ => None
    }
  }

  /** The tables and partitions the validator needs, read and checked once each. */
  private def readRows(
      run: RunDirectory,
      m: NeptuneLoadManifest,
      support: Option[ExportTable],
      rejects: mutable.Builder[RowReject, Vector[RowReject]]
  ): Map[(String, String), Option[Vector[ExportRow]]] = {
    val wanted: Vector[(ExportTable, Vector[String])] =
      m.nodes.map(n => n.table -> neptune.windows) ++
        m.edges.map(e => e.table -> neptune.windows) ++
        m.nodeProperties.map(p => p.table -> Vector(neptune.metricsWindow)) ++
        support.toVector.map(t => t -> neptune.windows)
    val out = mutable.LinkedHashMap.empty[(String, String), Option[Vector[ExportRow]]]
    val verified = mutable.Map.empty[String, Boolean]
    wanted.foreach { case (t, windows) =>
      val ok = verified.getOrElseUpdate(
        t.table,
        ExportFileCheck.verify(run, t) match {
          case Some((reason, detail)) => rejects += RowReject(t.table, reason, detail); false
          case None                   => true
        }
      )
      windows.foreach { w =>
        if (!out.contains((t.table, w))) {
          out((t.table, w)) =
            if (!ok) None
            else
              rowSource.rows(run, t, w, neptune.maxRowsPerTable) match {
                case Left(e) =>
                  rejects += RowReject(
                    s"${t.table}/window=$w",
                    ExportFileCheck.rowSourceReason(e),
                    e.describe
                  )
                  None
                case Right(rs) =>
                  val expected = t.rowsByWindow.getOrElse(w, 0L)
                  if (rs.size.toLong != expected) {
                    rejects += RowReject(
                      s"${t.table}/window=$w",
                      RejectReason.SourceUnreadable,
                      s"read ${rs.size} rows, the manifest declares $expected"
                    )
                    None
                  } else Some(rs)
              }
        }
      }
    }
    out.toMap
  }

  /** The support table from the run's S3 manifest (None when that manifest does not list it). */
  private def readSupport(
      run: RunDirectory,
      path: String,
      m: NeptuneLoadManifest
  ): Either[Vector[String], Option[(ExportTable, Array[Byte])]] =
    run.source(path) match {
      case Right(None) => Right(None)
      case _ =>
        for {
          bytes <- readBounded(run, path)
          s3 <- decode(path, bytes).flatMap {
            case s: S3LoadManifest => Right(s)
            case other => Left(Vector(s"$path: target is '${other.target.wire}', expected 's3'"))
          }
          _ <-
            if (s3.runId == m.runId) Right(())
            else Left(Vector(s"$path: runId '${s3.runId}' differs from the Neptune manifest's"))
          _ <-
            if (s3.schemaVersion == m.schemaVersion) Right(())
            else
              Left(
                Vector(
                  s"$path: schemaVersion '${s3.schemaVersion}' differs from the Neptune " +
                    s"manifest's '${m.schemaVersion}'"
                )
              )
        } yield s3.objects
          .map(_.table)
          .find(_.table == neptune.coauthorSupportTable)
          .map(_ -> bytes)
    }

  private def selectionHash(lm: Array[Byte], rm: Array[Byte], s3: Option[Array[Byte]]): String =
    Sha256.hexOfUtf8(
      Vector(
        NeptuneCsv.FormatVersion,
        "sha256:" + Sha256.hex(lm),
        "sha256:" + Sha256.hex(rm),
        s3.fold("no-s3-manifest")(b => "sha256:" + Sha256.hex(b)),
        neptune.windows.mkString(","),
        neptune.metricsWindow,
        neptune.coauthorSupportTable,
        neptune.maxRowsPerFile.toString,
        neptune.maxPropertyValueBytes.toString
      ).mkString("\n")
    )

  private def eventOf(runId: String, o: WriteOutcome): LoadEvent = o match {
    case WriteOutcome.Stored(l, sha, n)    => LoadEvent.Stored(runId, Target, l.toString, sha, n)
    case WriteOutcome.Unchanged(l, sha, n) => LoadEvent.Unchanged(runId, Target, l.toString, sha, n)
    case WriteOutcome.Rejected(l, reason, detail) =>
      LoadEvent.Rejected(runId, Target, l.toString, reason, detail)
  }

  private def decode(path: String, bytes: Array[Byte]): Either[Vector[String], LoadManifest] =
    Wire
      .decode[LoadManifest](utf8(bytes))
      .left
      .map(_.map(e => s"$path ${e.path}: ${e.code}: ${e.message}"))

  private def crossCheck(m: NeptuneLoadManifest, r: RunManifest): Either[Vector[String], Unit] = {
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
  private def utf8Bytes(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)
}

/** Verifies an exported table's files against the manifest: presence, length, and SHA-256. */
object ExportFileCheck {

  /**
   * The reject reason for a failed row-source read: a missing file is `SOURCE_MISSING`; every other
   * failure (integrity, format, bound, store) is `SOURCE_UNREADABLE`, with the typed error in the
   * reject's detail.
   */
  def rowSourceReason(e: StorageError): RejectReason = e match {
    case _: StorageError.NotFound => RejectReason.SourceMissing
    case _                        => RejectReason.SourceUnreadable
  }

  /** None when every file is present with the declared length and hash. */
  def verify(run: RunDirectory, t: ExportTable): Option[(RejectReason, String)] =
    t.files.iterator
      .map { f =>
        run.source(f.path) match {
          case Left(e) => Some((RejectReason.SourceUnreadable, s"${f.path}: ${e.describe}"))
          case Right(None) =>
            Some((RejectReason.SourceMissing, s"${run.describe}/${f.path} does not exist"))
          case Right(Some(src)) =>
            hashOf(src) match {
              case Left(detail) => Some((RejectReason.SourceUnreadable, s"${f.path}: $detail"))
              case Right((_, n)) if n != f.bytes =>
                Some(
                  (RejectReason.LengthMismatch, s"${f.path}: declared ${f.bytes} bytes, read $n")
                )
              case Right((sha, _)) if sha != f.sha256 =>
                Some((RejectReason.HashMismatch, s"${f.path}: declared ${f.sha256}, content $sha"))
              case Right(_) => None
            }
        }
      }
      .collectFirst { case Some(r) => r }

  private def hashOf(source: ObjectSource): Either[String, (String, Long)] =
    try {
      val digest = MessageDigest.getInstance("SHA-256")
      val in = source.openStream()
      var n = 0L
      try {
        val buf = new Array[Byte](1 << 16)
        var r = in.read(buf)
        while (r >= 0) { if (r > 0) { digest.update(buf, 0, r); n += r }; r = in.read(buf) }
      } finally in.close()
      Right(("sha256:" + digest.digest().map(b => f"${b & 0xff}%02x").mkString, n))
    } catch { case e: IOException => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}") }
}
