package scholarchain.storage.serving

import scholarchain.core._
import scholarchain.storage.config.{ServingLoadSettings, ServingTableNames}
import scholarchain.storage.items._
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt
import scholarchain.storage.serving.ServingTables._

/** The row load of one (table, window): counts and whether its catalog record exists. */
final case class ServingWindowLoad(
    sparkTable: String,
    window: String,
    rows: Long,
    created: Int,
    unchanged: Int,
    rejected: Int,
    conflicts: Int,
    cataloged: Boolean
) {
  def complete: Boolean = rejected == 0 && conflicts == 0 && cataloged
}

/** The row load of one served table: one entry per manifest window, and every failed write. */
final case class ServingTableLoad(
    sparkTable: String,
    windows: Vector[ServingWindowLoad],
    failures: Vector[ItemWriteOutcome]
) {
  def complete: Boolean = failures.isEmpty && windows.forall(_.complete)
}

/**
 * Loads the rows of a served Spark table (see [[ServingTables.served]]) into the serving tables.
 *
 * For every window of the manifest (a window without rows too, so an empty window is still marked
 * loaded):
 *
 *   1. the partition's rows are read through the row source (in production the verified JSON Lines
 *      copy; at most `serving.load.max-rows-per-window`, else the window is TOO_LARGE), and their
 *      number must equal the manifest's count;
 *   2. each row becomes its items ([[ServingCodec.items]]); a row that does not encode (wrong
 *      window, invalid provenance, provenance of another run, a key component with `#`, an
 *      unstorable number) is rejected, never repaired;
 *   3. each item is written with a conditional create ([[ConditionalItemWriter.create]]): an
 *      identical stored item is Unchanged, a different one is a Conflict and is left as it was;
 *   4. only when every item of the window was created or unchanged, the ServingCatalog record
 *      `(runId, <table>#<window>)` is created (conditionally, with the row count and the table and
 *      JSON Lines checksums), which is what readers require before serving the window.
 *
 * Why single-item conditional puts and not BatchWriteItem: BatchWriteItem cannot carry a condition,
 * so a batch could overwrite a different item under the same key. Every store call runs under the
 * shared bounded retry policy; every retry, reject, and conflict is recorded in the run ledger, and
 * one `Summary` event per window carries the counts.
 */
final class ServingRowLoader(
    writer: ConditionalItemWriter,
    rowSource: ExportRowSource,
    tables: ServingTableNames,
    settings: ServingLoadSettings
) {

  def isServed(table: String): Boolean = served.contains(table)

  def load(
      run: RunDirectory,
      manifest: DynamoDbLoadManifest,
      runManifest: RunManifest,
      mapping: DynamoDbItemMapping,
      log: LoadEvent => Unit,
      onRetry: String => RetryAttempt => Unit
  ): Either[ItemWriteOutcome.Rejected, ServingTableLoad] = {
    val t = served(mapping.table.table)
    val table = mapping.table
    val runId = manifest.runId
    val catalogName = nameOf(ServingCatalog, tables)
    def whole(reason: RejectReason, detail: String) =
      ItemWriteOutcome.Rejected(
        catalogName,
        ItemKey(Keys, runId, catalogPrefix(table.table)),
        reason,
        detail
      )
    val problems = ServingCodec.mappingProblems(t, table)
    if (problems.nonEmpty) Left(whole(RejectReason.UnsupportedMapping, problems.mkString("; ")))
    else {
      val loads =
        manifest.windows.map(w => loadWindow(run, t, table, runId, runManifest, w, log, onRetry))
      Right(ServingTableLoad(table.table, loads.map(_._1), loads.flatMap(_._2)))
    }
  }

  private def loadWindow(
      run: RunDirectory,
      t: ServedTable,
      table: ExportTable,
      runId: String,
      runManifest: RunManifest,
      w: String,
      log: LoadEvent => Unit,
      onRetry: String => RetryAttempt => Unit
  ): (ServingWindowLoad, Vector[ItemWriteOutcome]) = {
    val expected = table.rowsByWindow.getOrElse(w, 0L)
    val catalogName = nameOf(ServingCatalog, tables)
    val catalogKey = ItemKey(Keys, runId, catalogSk(table.table, w))
    def windowReject(reason: RejectReason, detail: String) = {
      val r = ItemWriteOutcome.Rejected(
        catalogName,
        catalogKey,
        reason,
        s"${table.table}/window=$w: $detail"
      )
      log(ItemWriteOutcome.eventOf(runId, LoadTarget.DynamoDb.wire, r))
      (ServingWindowLoad(table.table, w, expected, 0, 0, 1, 0, cataloged = false), Vector(r))
    }
    val rows: Either[(RejectReason, String), Vector[ExportRow]] =
      if (expected > settings.maxRowsPerWindow.toLong)
        Left(
          (
            RejectReason.TooLarge,
            s"$expected rows, above serving.load.max-rows-per-window ${settings.maxRowsPerWindow}"
          )
        )
      else if (expected == 0L) Right(Vector.empty)
      else
        rowSource.rows(run, table, w, settings.maxRowsPerWindow) match {
          case Left(e) => Left((RejectReason.SourceUnreadable, e.describe))
          case Right(rs) if rs.size.toLong != expected =>
            Left(
              (
                RejectReason.SourceUnreadable,
                s"read ${rs.size} rows, the manifest declares $expected"
              )
            )
          case Right(rs) => Right(rs)
        }
    rows match {
      case Left((reason, detail)) => windowReject(reason, detail)
      case Right(rs) =>
        var created = 0
        var unchanged = 0
        val failures = Vector.newBuilder[ItemWriteOutcome]
        rs.zipWithIndex.foreach { case (row, i) =>
          ServingCodec.items(t, table, runId, w, row) match {
            case Left((reason, detail)) =>
              val r = ItemWriteOutcome.Rejected(
                catalogName,
                catalogKey,
                reason,
                s"${table.table}/window=$w row ${i + 1}: $detail"
              )
              log(ItemWriteOutcome.eventOf(runId, LoadTarget.DynamoDb.wire, r))
              failures += r
            case Right(items) =>
              items.foreach { case (definition, item) =>
                val name = nameOf(definition, tables)
                val subject = s"$name/${item.string(Pk).getOrElse("")}"
                writer.create(
                  name,
                  definition,
                  item,
                  ServingCodec.contentNames(item),
                  onRetry(subject)
                ) match {
                  case _: ItemWriteOutcome.Created   => created += 1
                  case _: ItemWriteOutcome.Unchanged => unchanged += 1
                  case other =>
                    log(ItemWriteOutcome.eventOf(runId, LoadTarget.DynamoDb.wire, other))
                    failures += other
                }
              }
          }
        }
        val failed = failures.result()
        val rejected = failed.count(_.isInstanceOf[ItemWriteOutcome.Rejected])
        val conflicts = failed.count(_.isInstanceOf[ItemWriteOutcome.Conflict])
        val catalog =
          if (failed.nonEmpty) None
          else
            Some(
              writeCatalog(
                table,
                runId,
                runManifest,
                w,
                rs.size.toLong,
                created + unchanged,
                onRetry
              )
            )
        catalog.foreach(o => log(ItemWriteOutcome.eventOf(runId, LoadTarget.DynamoDb.wire, o)))
        val catalogFailure = catalog.collect {
          case o @ (_: ItemWriteOutcome.Rejected | _: ItemWriteOutcome.Conflict) => o
        }
        log(
          LoadEvent.Summary(
            runId,
            LoadTarget.DynamoDb.wire,
            s"${table.table}/window=$w",
            Vector(
              "rows" -> rs.size.toLong,
              "itemsCreated" -> created.toLong,
              "itemsUnchanged" -> unchanged.toLong,
              "rejected" -> rejected.toLong,
              "conflicts" -> conflicts.toLong,
              "cataloged" -> (if (catalog.nonEmpty && catalogFailure.isEmpty) 1L else 0L)
            )
          )
        )
        (
          ServingWindowLoad(
            table.table,
            w,
            rs.size.toLong,
            created,
            unchanged,
            rejected + catalogFailure.count(_.isInstanceOf[ItemWriteOutcome.Rejected]),
            conflicts + catalogFailure.count(_.isInstanceOf[ItemWriteOutcome.Conflict]),
            cataloged = catalog.nonEmpty && catalogFailure.isEmpty
          ),
          failed ++ catalogFailure
        )
    }
  }

  private def writeCatalog(
      table: ExportTable,
      runId: String,
      runManifest: RunManifest,
      w: String,
      rows: Long,
      items: Int,
      onRetry: String => RetryAttempt => Unit
  ): ItemWriteOutcome = {
    val name = nameOf(ServingCatalog, tables)
    val item = Item(
      Map(
        Pk -> AttributeValue.S(runId),
        Sk -> AttributeValue.S(catalogSk(table.table, w)),
        Attr.SchemaVersion -> AttributeValue.S(CatalogSchemaVersion),
        SourceTable -> AttributeValue.S(table.table),
        Window -> AttributeValue.S(w),
        Rows -> AttributeValue.long(rows),
        Items -> AttributeValue.long(items.toLong),
        TableChecksum -> AttributeValue.S(table.checksum)
      ) ++ table.jsonLines.map(j => JsonLinesChecksum -> AttributeValue.S(j.checksum)) ++
        ItemProvenance.fromCore(runManifest.provenance).attributes
    )
    writer.create(
      name,
      ServingCatalog,
      item,
      ServingCodec.contentNames(item),
      onRetry(s"$name/$runId")
    )
  }
}
