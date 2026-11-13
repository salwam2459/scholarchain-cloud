package scholarchain.storage.loaders

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scholarchain.core._
import scholarchain.storage.config.{ItemKeyScanSettings, StorageLoaderSettings}
import scholarchain.storage.items._
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt
import scholarchain.storage.serving.{ServingRowLoader, ServingTableLoad}

/**
 * The rule that decides whether a suggested DynamoDB item key identifies one row.
 *
 * `spark-load-manifest-v1` (no `duplicateItemKeys`): Spark declares, per exported table,
 * `keyColumns` that are unique within each value of the partition column (`ExportJob.describe`
 * counts distinct keys per `window`), `uniqueKey`, and the measured `duplicateKeys`. So the
 * declared unique key is `keyColumns` plus `partitionColumn`. An item key (partition key column,
 * sort key column) identifies one row only if it covers every column of that declared key; then two
 * rows can never map to one item. Anything else is refused: the loader never drops or overwrites
 * colliding rows.
 *
 * `spark-load-manifest-v2` (the mapping carries `duplicateItemKeys`): the writer measured the item
 * key itself over the whole table, so an item key may be a derived column (for example
 * `comparisonWindowKey`) that does not appear among the declared key columns. The mapping is
 * accepted only when `duplicateItemKeys` is 0 (core already refuses a positive count); the loader
 * then re-checks every row's item key ([[ItemKeyScan]]) and does not rely on the count alone.
 *
 * In both versions the table must declare a unique key with no duplicates, and key columns must
 * have a type a DynamoDB key can hold exactly (strings and integers).
 */
object ItemKeyCoverage {
  val KeyColumnTypes: Set[String] = Set("string", "tinyint", "smallint", "int", "bigint")

  def check(m: DynamoDbItemMapping): Either[String, Unit] = {
    val t = m.table
    val declared = (t.keyColumns :+ t.partitionColumn).distinct
    val covered = Set(m.partitionKeyColumn, m.sortKeyColumn)
    val measured = Option(m.duplicateItemKeys).flatten
    val missing = if (measured.isDefined) Vector.empty else declared.filterNot(covered.contains)
    val types = t.columns.map(c => c.name -> c.columnType).toMap
    val badTypes = Vector(m.partitionKeyColumn, m.sortKeyColumn).collect {
      case c if !types.get(c).exists(KeyColumnTypes.contains) =>
        s"$c (${types.getOrElse(c, "absent")})"
    }
    if (!t.uniqueKey)
      Left(s"table '${t.table}' declares no unique key, so no item key can identify its rows")
    else if (t.duplicateKeys != 0L)
      Left(s"table '${t.table}' reports ${t.duplicateKeys} duplicate keys")
    else if (measured.exists(_ != 0L))
      Left(
        s"table '${t.table}' reports ${measured.get} rows sharing an item key " +
          s"(${m.partitionKeyColumn}, ${m.sortKeyColumn})"
      )
    else if (missing.nonEmpty)
      Left(
        s"item key (${m.partitionKeyColumn}, ${m.sortKeyColumn}) of table '${t.table}' does not " +
          s"cover its declared unique key (${declared.mkString(", ")}); missing: " +
          missing.mkString(", ")
      )
    else if (badTypes.nonEmpty)
      Left(
        s"item key columns of table '${t.table}' have unsupported types: ${badTypes.mkString(", ")}"
      )
    else Right(())
  }
}

/**
 * The item-key check of a `spark-load-manifest-v2` table: every row of every window (read through
 * `rowSource`, in production the JSON Lines copy) must have a non-empty string or integer partition
 * key and sort key, and no two rows of the table may share the pair. The first problem refuses the
 * whole mapping; nothing is dropped or overwritten. At most `settings.maxRowsPerTable` keys are
 * held in memory: a larger table is refused before any row is read.
 */
final case class ItemKeyScan(rowSource: ExportRowSource, settings: ItemKeyScanSettings) {

  /** None when every row has a distinct, valid item key. */
  def check(run: RunDirectory, m: DynamoDbItemMapping): Option[(RejectReason, String)] = {
    val t = m.table
    val bound = settings.maxRowsPerTable
    if (t.rows > bound.toLong)
      Some(
        (
          RejectReason.TooLarge,
          s"table '${t.table}' has ${t.rows} rows, above item-key-scan.max-rows-per-table $bound"
        )
      )
    else {
      val seen = scala.collection.mutable.HashMap.empty[(String, String), String]
      def keyOf(c: CellValue): Option[String] = c match {
        case CellValue.Text(s) if (s ne null) && s.nonEmpty => Some(s"S:$s")
        case CellValue.Integral(n)                          => Some(s"N:$n")
        case _                                              => None
      }
      def shown(k: String): String = if (k.length > 160) k.take(160) + "..." else k
      val windows = t.rowsByWindow.toVector.sortBy(_._1).filter(_._2 > 0L)
      windows.iterator
        .map { case (w, expected) =>
          rowSource.rows(run, t, w, bound) match {
            case Left(e) =>
              Some((ExportFileCheck.rowSourceReason(e), s"${t.table}/window=$w: ${e.describe}"))
            case Right(rs) if rs.size.toLong != expected =>
              Some(
                (
                  RejectReason.SourceUnreadable,
                  s"${t.table}/window=$w: read ${rs.size} rows, the manifest declares $expected"
                )
              )
            case Right(rs) =>
              rs.iterator.zipWithIndex
                .map { case (row, i) =>
                  val at = s"window=$w row ${i + 1}"
                  (keyOf(row.at(m.partitionKeyColumn)), keyOf(row.at(m.sortKeyColumn))) match {
                    case (Some(pk), Some(sk)) =>
                      seen.put((pk, sk), at) match {
                        case None => None
                        case Some(first) =>
                          Some(
                            (
                              RejectReason.NonUniqueItemKey,
                              s"table '${t.table}': $first and $at share the item key " +
                                s"(${m.partitionKeyColumn} ${shown(pk)}, " +
                                s"${m.sortKeyColumn} ${shown(sk)}), although the manifest " +
                                "reports duplicateItemKeys 0"
                            )
                          )
                      }
                    case _ =>
                      Some(
                        (
                          RejectReason.InvalidRecord,
                          s"table '${t.table}' $at: ${m.partitionKeyColumn} or " +
                            s"${m.sortKeyColumn} is null, empty, or not a string or integer"
                        )
                      )
                  }
                }
                .collectFirst { case Some(p) => p }
          }
        }
        .collectFirst { case Some(p) => p }
    }
  }
}

/** The overall result of one DynamoDB manifest load. */
final case class ItemLoadReport(
    runId: Option[String],
    status: StagingStatus,
    outcomes: Vector[ItemWriteOutcome],
    refusal: Vector[String],
    ledgerErrors: Vector[String],
    rows: Vector[ServingTableLoad] = Vector.empty
) {

  /** Every rejected or conflicting serving item write (or refused serving table). */
  def rowFailures: Vector[ItemWriteOutcome] = rows.flatMap(_.failures)

  def created: Vector[ItemWriteOutcome.Created] = outcomes.collect {
    case c: ItemWriteOutcome.Created => c
  }
  def unchanged: Vector[ItemWriteOutcome.Unchanged] = outcomes.collect {
    case u: ItemWriteOutcome.Unchanged => u
  }
  def conflicts: Vector[ItemWriteOutcome.Conflict] = outcomes.collect {
    case c: ItemWriteOutcome.Conflict => c
  }
  def rejected: Vector[ItemWriteOutcome.Rejected] = outcomes.collect {
    case r: ItemWriteOutcome.Rejected => r
  }
}

/**
 * Loads one Spark run's DynamoDB load manifest (`_reports/load-manifests/dynamodb.json`).
 *
 * Scope: every mapping is registered in ArtifactRegistry, with its validated item key, after it is
 * verified (Phase 7). Phase 9 (human decision H2, reversing the Phase 7 decision that no metric
 * cache is implemented): when `servingRows` is configured, the rows of every served table
 * (`scholarchain.storage.serving.ServingTables.served`: the five `-flat` researcher metric tables,
 * the rankings, communities, components, cross-community edges, and the coauthor edge support) are
 * also loaded into the serving tables by [[ServingRowLoader]], after the table's registration was
 * created or found unchanged. Other tables (path and temporal tables) stay registration-only.
 *
 * Steps:
 *
 *   1. Read and decode the manifest with core's `Wire.decode[LoadManifest]` (validated); it must be
 *      the `dynamodb` target. Read and decode its RunManifest; `runId`, `stage`, `codeVersion`, and
 *      the snapshot must agree. Any failure refuses the whole load before anything is written.
 *   2. For each mapping: refuse it ([[RejectReason.NonUniqueItemKey]]) unless [[ItemKeyCoverage]]
 *      accepts its item key; verify every Parquet data file's presence, length, and SHA-256 against
 *      the manifest (streamed); for a `spark-load-manifest-v2` manifest, also read every row
 *      through `keyScan` and refuse the mapping on the first duplicate or invalid item key
 *      ([[ItemKeyScan]]), so `duplicateItemKeys = 0` is checked, not trusted; then register it with
 *      a conditional create. A v2 manifest without a configured `keyScan` is refused mapping by
 *      mapping (`UNSUPPORTED_MAPPING`): its item keys cannot be checked.
 *   3. For a served table with `servingRows`, load its rows (see [[ServingRowLoader]]); every
 *      failed item write fails the load (`Incomplete`) and leaves that window uncataloged.
 *   4. Record every outcome, reject, and retry in the ledger, then `Finished`.
 *
 * Reloading the same run is idempotent: every registration and every serving item is Unchanged and
 * nothing is written.
 */
final class DynamoDbManifestLoader(
    registry: ArtifactRegistryTable,
    registryTableName: String,
    settings: StorageLoaderSettings,
    ledger: LoadLedger,
    keyScan: Option[ItemKeyScan] = None,
    servingRows: Option[ServingRowLoader] = None
) {
  val Target: String = LoadTarget.DynamoDb.wire
  private val limits = settings.dynamodb

  def load(run: RunDirectory): ItemLoadReport = {
    val ledgerErrors = Vector.newBuilder[String]
    def log(e: LoadEvent): Unit = ledger.record(e).left.foreach(err => ledgerErrors += err.describe)

    val manifestPath = LoadManifest.relativePath(LoadTarget.DynamoDb)
    val header =
      for {
        lm <- readBounded(run, manifestPath)
        manifest <- Wire
          .decode[LoadManifest](utf8(lm))
          .left
          .map(_.map(e => s"$manifestPath ${e.path}: ${e.code}: ${e.message}"))
        m <- manifest match {
          case d: DynamoDbLoadManifest => Right(d)
          case other =>
            Left(Vector(s"$manifestPath: target is '${other.target.wire}', expected '$Target'"))
        }
        rm <- readBounded(run, m.runManifest)
        runManifest <- Wire
          .decode[RunManifest](utf8(rm))
          .left
          .map(_.map(e => s"${m.runManifest} ${e.path}: ${e.code}: ${e.message}"))
        _ <- crossCheck(m, runManifest)
      } yield (m, lm, runManifest, rm)

    header match {
      case Left(errors) =>
        log(LoadEvent.ManifestRefused("", Target, s"${run.describe}/$manifestPath", errors))
        ItemLoadReport(None, StagingStatus.Refused, Vector.empty, errors, ledgerErrors.result())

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
        val outcomes = m.items.map { mapping =>
          val key = ItemKey(
            Tables.ArtifactRegistry.keys,
            runId,
            ArtifactRegistryTable.artifactKey(LoadTarget.DynamoDb, mapping.table.table)
          )
          def reject(reason: RejectReason, detail: String) =
            ItemWriteOutcome.Rejected(registryTableName, key, reason, detail)
          val outcome = ItemKeyCoverage.check(mapping) match {
            case Left(detail) => reject(RejectReason.NonUniqueItemKey, detail)
            case Right(()) =>
              val rowProblem: () => Option[(RejectReason, String)] = () =>
                if (!LoadManifestChecks.isV2(m)) None
                else
                  keyScan match {
                    case None =>
                      Some(
                        (
                          RejectReason.UnsupportedMapping,
                          s"a ${SchemaVersions.LoadManifestV2} mapping needs the item-key scan " +
                            "(a row source), and none is configured"
                        )
                      )
                    case Some(scan) => scan.check(run, mapping)
                  }
              verifyFiles(run, mapping.table).orElse(rowProblem()) match {
                case Some((reason, detail)) => reject(reason, detail)
                case None =>
                  registry.register(
                    ArtifactEntry(
                      runId,
                      LoadTarget.DynamoDb,
                      mapping.table,
                      Some((mapping.partitionKeyColumn, mapping.sortKeyColumn)),
                      m.stage,
                      m.codeVersion,
                      m.snapshot,
                      m.schemaVersion,
                      "sha256:" + Sha256.hex(lmBytes),
                      "sha256:" + Sha256.hex(rmBytes),
                      runManifest.provenance
                    ),
                    onRetry(s"$registryTableName/${key.describe}")
                  )
              }
          }
          log(ItemWriteOutcome.eventOf(runId, Target, outcome))
          val rows = (outcome, servingRows) match {
            case (_: ItemWriteOutcome.Created | _: ItemWriteOutcome.Unchanged, Some(loader))
                if loader.isServed(mapping.table.table) =>
              loader.load(run, m, runManifest, mapping, log, onRetry) match {
                case Right(r) => Some(r)
                case Left(refused) =>
                  log(ItemWriteOutcome.eventOf(runId, Target, refused))
                  Some(ServingTableLoad(mapping.table.table, Vector.empty, Vector(refused)))
              }
            case _ => None
          }
          (outcome, rows)
        }
        val rowLoads = outcomes.flatMap(_._2)
        val registrations = outcomes.map(_._1)
        val failed = registrations.count {
          case _: ItemWriteOutcome.Rejected | _: ItemWriteOutcome.Conflict => true
          case _                                                           => false
        } + rowLoads.map(_.failures.size).sum
        log(
          LoadEvent.Finished(
            runId,
            Target,
            run.describe,
            stored = registrations.count(_.isInstanceOf[ItemWriteOutcome.Created]) +
              rowLoads.flatMap(_.windows).map(_.created).sum,
            unchanged = registrations.count(_.isInstanceOf[ItemWriteOutcome.Unchanged]) +
              rowLoads.flatMap(_.windows).map(_.unchanged).sum,
            rejected = failed,
            complete = failed == 0
          )
        )
        ledger.flush().left.foreach(err => ledgerErrors += err.describe)
        val errors = ledgerErrors.result()
        ItemLoadReport(
          Some(runId),
          if (failed == 0 && errors.isEmpty) StagingStatus.Complete else StagingStatus.Incomplete,
          registrations,
          Vector.empty,
          errors,
          rowLoads
        )
    }
  }

  /** None when every file of the table is present with the declared length and hash. */
  private def verifyFiles(run: RunDirectory, t: ExportTable): Option[(RejectReason, String)] =
    t.files.iterator
      .map { f =>
        run.source(f.path) match {
          case Left(e) => Some((RejectReason.SourceUnreadable, s"${f.path}: ${e.describe}"))
          case Right(None) =>
            Some((RejectReason.SourceMissing, s"${run.describe}/${f.path} does not exist"))
          case Right(Some(src)) if src.length != f.bytes =>
            Some(
              (
                RejectReason.LengthMismatch,
                s"${f.path}: declared ${f.bytes} bytes, has ${src.length}"
              )
            )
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

  private def crossCheck(m: DynamoDbLoadManifest, r: RunManifest): Either[Vector[String], Unit] = {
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
          Vector(
            s"$path: ${src.length} bytes, above dynamodb.max-manifest-bytes ${limits.maxManifestBytes}"
          )
        )
      case Right(Some(src)) =>
        try {
          val in = src.openStream()
          try {
            val body = in.readNBytes(limits.maxManifestBytes.toInt + 1)
            if (body.length.toLong > limits.maxManifestBytes)
              Left(Vector(s"$path: above dynamodb.max-manifest-bytes"))
            else Right(body)
          } finally in.close()
        } catch {
          case e: IOException =>
            Left(Vector(s"$path: ${e.getClass.getSimpleName}: ${e.getMessage}"))
        }
    }

  private def utf8(bytes: Array[Byte]): String = new String(bytes, StandardCharsets.UTF_8)
}
