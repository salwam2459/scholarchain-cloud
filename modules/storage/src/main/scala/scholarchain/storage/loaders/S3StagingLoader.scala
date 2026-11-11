package scholarchain.storage.loaders

import java.io.IOException
import java.nio.charset.StandardCharsets

import scholarchain.core.{LoadManifest, LoadTarget, RunManifest, S3LoadManifest, Sha256, Wire}
import scholarchain.storage.config.{S3Buckets, StorageLoaderSettings}
import scholarchain.storage.objects._
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/** The overall result of one staging load. */
sealed abstract class StagingStatus(val wire: String)

object StagingStatus {

  /** Every object was stored or unchanged, and the staging manifest is in place. */
  case object Complete extends StagingStatus("COMPLETE")

  /** At least one object was rejected; no staging manifest was written. A rerun is safe. */
  case object Incomplete extends StagingStatus("INCOMPLETE")

  /** The upstream descriptors failed decoding or validation; nothing was written. */
  case object Refused extends StagingStatus("REFUSED")
}

final case class StagingReport(
    runId: Option[String],
    status: StagingStatus,
    outcomes: Vector[WriteOutcome],
    stagingManifest: Option[WriteOutcome],
    refusal: Vector[String],
    ledgerErrors: Vector[String]
) {
  def stored: Vector[WriteOutcome.Stored] = outcomes.collect { case s: WriteOutcome.Stored => s }
  def unchanged: Vector[WriteOutcome.Unchanged] = outcomes.collect {
    case u: WriteOutcome.Unchanged => u
  }
  def rejected: Vector[WriteOutcome.Rejected] = outcomes.collect { case r: WriteOutcome.Rejected =>
    r
  }
}

/**
 * Stages one Spark run into the graph zone of ordinary S3 (load target `s3`).
 *
 * Steps:
 *
 *   1. Read `_reports/load-manifests/s3.json` from the run directory and decode it with core's
 *      `Wire.decode[LoadManifest]`, which validates it. A manifest that fails decoding or
 *      validation, or that is not the `s3` target, is refused before anything is written.
 *   2. Read the manifest's `runManifest` and decode it as a core [[RunManifest]] (validated). Its
 *      `runId`, `stage`, `codeVersion`, and `provenance.snapshot` must equal the load manifest's,
 *      or the load is refused. Its Provenance is the provenance of every staged object.
 *   3. Write every table file under the versioned key of [[ObjectLayout]] (zone `graph`, product =
 *      stage, schema = the load manifest's schema version), verifying each file's length and its
 *      Spark `ExportFile.sha256` before the write is committed. The three run descriptors (the load
 *      manifest, the run manifest, and the reproduction manifest) are copied beside the tables.
 *   4. Only when nothing was rejected, write the [[S3StagingManifest]] to the reports zone.
 *
 * Objects are written one at a time (no parallelism), so the load is bounded by the retry budget
 * and the configured object sizes. Every outcome, reject, and retry is recorded in the ledger.
 */
final class S3StagingLoader(
    store: ObjectStore,
    buckets: S3Buckets,
    settings: StorageLoaderSettings,
    ledger: LoadLedger,
    retrier: Retrier
) {
  val Target: String = LoadTarget.S3.wire
  private val limits = settings.s3
  private val writer = new VersionedObjectWriter(store, retrier, limits)

  def stage(run: RunDirectory): StagingReport = {
    val ledgerErrors = Vector.newBuilder[String]
    def log(e: LoadEvent): Unit = ledger.record(e).left.foreach(err => ledgerErrors += err.describe)

    val manifestPath = LoadManifest.relativePath(LoadTarget.S3)
    val header: Either[Vector[String], (S3LoadManifest, Array[Byte], RunManifest, Array[Byte])] =
      for {
        lm <- readBounded(run, manifestPath)
        manifest <- Wire
          .decode[LoadManifest](utf8(lm))
          .left
          .map(_.map(e => s"$manifestPath ${e.path}: ${e.code}: ${e.message}"))
        s3 <- manifest match {
          case m: S3LoadManifest => Right(m)
          case other =>
            Left(Vector(s"$manifestPath: target is '${other.target.wire}', expected '$Target'"))
        }
        rm <- readBounded(run, s3.runManifest)
        runManifest <- Wire
          .decode[RunManifest](utf8(rm))
          .left
          .map(_.map(e => s"${s3.runManifest} ${e.path}: ${e.code}: ${e.message}"))
        _ <- crossCheck(s3, runManifest)
      } yield (s3, lm, runManifest, rm)

    header match {
      case Left(errors) =>
        log(LoadEvent.ManifestRefused("", Target, s"${run.describe}/$manifestPath", errors))
        StagingReport(
          None,
          StagingStatus.Refused,
          Vector.empty,
          None,
          errors,
          ledgerErrors.result()
        )

      case Right((m, lmBytes, runManifest, rmBytes)) =>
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
        val prov = runManifest.provenance
        def provenanceFor(sourceRef: String, producer: String, schema: String) =
          ObjectProvenance(
            prov.sourceDataset,
            prov.sourceRecordId,
            sourceRef,
            m.snapshot,
            runId,
            producer,
            schema,
            prov.policyVersion
          )

        val inputs = planInputs(m, lmBytes, rmBytes)
        val outcomes = inputs.map { in =>
          val key =
            VersionedKey(S3Zone.Graph, m.stage, m.snapshot, m.schemaVersion, runId, in.sourceRef)
          val fallback = ObjectLocation(S3Zone.bucketFor(S3Zone.Graph, buckets), in.sourceRef)
          val outcome =
            ObjectLayout.location(limits.rootPrefix, buckets, key, limits.maxKeyBytes) match {
              case Left(reason) => WriteOutcome.Rejected(fallback, RejectReason.InvalidKey, reason)
              case Right(location) =>
                in.source(run) match {
                  case Left(e) =>
                    WriteOutcome.Rejected(location, RejectReason.SourceUnreadable, e.describe)
                  case Right(None) =>
                    WriteOutcome.Rejected(
                      location,
                      RejectReason.SourceMissing,
                      s"${run.describe}/${in.sourceRef} does not exist"
                    )
                  case Right(Some(source)) =>
                    writer.write(
                      location,
                      source,
                      in.sha256,
                      in.bytes,
                      provenanceFor(in.sourceRef, m.stage, m.schemaVersion),
                      onRetry(location.key)
                    )
                }
            }
          log(eventOf(runId, outcome))
          in -> outcome
        }

        val rejected = outcomes.count(_._2.isInstanceOf[WriteOutcome.Rejected])
        val stagingManifest =
          if (rejected > 0) None
          else {
            val objects = outcomes
              .collect {
                case (in, WriteOutcome.Stored(loc, sha, n)) =>
                  StagedObject(S3Zone.Graph.segment, loc.key, in.sourceRef, in.table, n, sha)
                case (in, WriteOutcome.Unchanged(loc, sha, n)) =>
                  StagedObject(S3Zone.Graph.segment, loc.key, in.sourceRef, in.table, n, sha)
              }
              .sortBy(_.key)
            val record = S3StagingManifest(
              S3StagingManifest.SchemaVersion,
              ObjectLayout.LayoutVersion,
              runId,
              m.snapshot,
              m.stage,
              m.codeVersion,
              m.schemaVersion,
              "sha256:" + Sha256.hex(lmBytes),
              "sha256:" + Sha256.hex(rmBytes),
              prov,
              objects
            )
            val body =
              (upickle.default.write(record, indent = 2) + "\n").getBytes(StandardCharsets.UTF_8)
            val key = VersionedKey(
              S3Zone.Reports,
              S3StagingManifest.Product,
              m.snapshot,
              S3StagingManifest.SchemaVersion,
              runId,
              S3StagingManifest.FileName
            )
            val outcome =
              ObjectLayout.location(limits.rootPrefix, buckets, key, limits.maxKeyBytes) match {
                case Left(reason) =>
                  WriteOutcome.Rejected(
                    ObjectLocation(
                      S3Zone.bucketFor(S3Zone.Reports, buckets),
                      S3StagingManifest.FileName
                    ),
                    RejectReason.InvalidKey,
                    reason
                  )
                case Right(location) =>
                  writer.write(
                    location,
                    ObjectSource.bytes(body),
                    None,
                    Some(body.length.toLong),
                    provenanceFor(
                      manifestPath,
                      S3StagingManifest.Product,
                      S3StagingManifest.SchemaVersion
                    ),
                    onRetry(location.key)
                  )
              }
            log(eventOf(runId, outcome))
            Some(outcome)
          }

        val all = outcomes.map(_._2)
        val complete =
          rejected == 0 && stagingManifest.exists(!_.isInstanceOf[WriteOutcome.Rejected])
        log(
          LoadEvent.Finished(
            runId,
            Target,
            run.describe,
            stored = all.count(_.isInstanceOf[WriteOutcome.Stored]),
            unchanged = all.count(_.isInstanceOf[WriteOutcome.Unchanged]),
            rejected = rejected + stagingManifest.count(_.isInstanceOf[WriteOutcome.Rejected]),
            complete = complete
          )
        )
        val errors = ledgerErrors.result()
        StagingReport(
          Some(runId),
          if (complete && errors.isEmpty) StagingStatus.Complete else StagingStatus.Incomplete,
          all,
          stagingManifest,
          Vector.empty,
          errors
        )
    }
  }

  /** One file to stage: where it is in the run, what it should hash to, and how to open it. */
  final private case class Input(
      sourceRef: String,
      table: Option[String],
      sha256: Option[String],
      bytes: Option[Long],
      source: RunDirectory => Either[StorageError, Option[ObjectSource]]
  )

  private def planInputs(
      m: S3LoadManifest,
      lmBytes: Array[Byte],
      rmBytes: Array[Byte]
  ): Vector[Input] = {
    def inMemory(ref: String, body: Array[Byte]) =
      Input(
        ref,
        None,
        Some("sha256:" + Sha256.hex(body)),
        Some(body.length.toLong),
        _ => Right(Some(ObjectSource.bytes(body)))
      )
    val files = m.objects.flatMap { o =>
      o.table.files.map(f =>
        Input(f.path, Some(o.table.table), Some(f.sha256), Some(f.bytes), run => run.source(f.path))
      )
    }
    val descriptors = Vector(
      inMemory(LoadManifest.relativePath(LoadTarget.S3), lmBytes),
      inMemory(m.runManifest, rmBytes),
      Input(m.reproductionManifest, None, None, None, run => run.source(m.reproductionManifest))
    )
    // A path listed twice is staged once (the first entry wins; a table file never collides with a
    // descriptor because descriptors live under _reports/).
    (files ++ descriptors).foldLeft(Vector.empty[Input]) { (acc, in) =>
      if (acc.exists(_.sourceRef == in.sourceRef)) acc else acc :+ in
    }
  }

  private def crossCheck(m: S3LoadManifest, r: RunManifest): Either[Vector[String], Unit] = {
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

  private def readBounded(run: RunDirectory, path: String): Either[Vector[String], Array[Byte]] =
    run.source(path) match {
      case Left(e)     => Left(Vector(s"$path: ${e.describe}"))
      case Right(None) => Left(Vector(s"$path: missing from ${run.describe}"))
      case Right(Some(src)) if src.length > limits.maxManifestBytes =>
        Left(
          Vector(s"$path: ${src.length} bytes, above max-manifest-bytes ${limits.maxManifestBytes}")
        )
      case Right(Some(src)) =>
        try {
          val in = src.openStream()
          try {
            val body = in.readNBytes(limits.maxManifestBytes.toInt + 1)
            if (body.length.toLong > limits.maxManifestBytes)
              Left(Vector(s"$path: above max-manifest-bytes"))
            else Right(body)
          } finally in.close()
        } catch {
          case e: IOException =>
            Left(Vector(s"$path: ${e.getClass.getSimpleName}: ${e.getMessage}"))
        }
    }

  private def utf8(bytes: Array[Byte]): String = new String(bytes, StandardCharsets.UTF_8)

  private def eventOf(runId: String, o: WriteOutcome): LoadEvent = o match {
    case WriteOutcome.Stored(l, sha, n)    => LoadEvent.Stored(runId, Target, l.key, sha, n)
    case WriteOutcome.Unchanged(l, sha, n) => LoadEvent.Unchanged(runId, Target, l.key, sha, n)
    case WriteOutcome.Rejected(l, reason, detail) =>
      LoadEvent.Rejected(runId, Target, l.key, reason, detail)
  }
}
