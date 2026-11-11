package scholarchain.storage.items

import scholarchain.core.{ExportTable, LoadTarget, Provenance, Wire}
import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.RetryAttempt

/**
 * One registered artifact: an exported table of a run, as one load target sees it.
 *
 * @param table
 *   the core ExportTable description (files, hashes, row counts, key columns), verified by the
 *   loader before registration
 * @param itemKey
 *   for the DynamoDB target, the validated (partition key column, sort key column) of the table's
 *   items
 * @param provenance
 *   the producing run's Provenance (from its validated RunManifest)
 */
final case class ArtifactEntry(
    runId: String,
    target: LoadTarget,
    table: ExportTable,
    itemKey: Option[(String, String)],
    stage: String,
    codeVersion: String,
    snapshot: String,
    loadManifestSchemaVersion: String,
    loadManifestSha256: String,
    runManifestSha256: String,
    provenance: Provenance
)

/**
 * The ArtifactRegistry table. See [[Tables]] for the access patterns.
 *
 * Item layout (`artifact-registry-item-v1`): `runId` (pk), `artifactKey` (sk, `<target>#<table>`),
 * `target`, `tableName`, `exportTable` (core ExportTable JSON), `tableChecksum`, `rows` (N),
 * `bytes` (N), `itemPartitionKeyColumn` and `itemSortKeyColumn` (DynamoDB target only), `stage`,
 * `codeVersion`, `loadManifestSchemaVersion`, `loadManifestSha256`, `runManifestSha256`,
 * `provenanceRecord` (the Provenance wire JSON) with the flattened provenance attributes,
 * `schemaVersion`, and `contentSha256`. Every attribute is content. No TTL.
 *
 * Writes are conditional creates: reloading the same run is Unchanged, and a different description
 * of the same table under the same run is a Conflict (never overwritten).
 */
final class ArtifactRegistryTable(
    store: ItemStore,
    tableName: String,
    writer: ConditionalItemWriter,
    limits: DynamoDbLimits
) {
  import ArtifactRegistryTable._

  private val definition = Tables.ArtifactRegistry
  private val keys = definition.keys

  def register(entry: ArtifactEntry, onRetry: RetryAttempt => Unit): ItemWriteOutcome =
    itemOf(entry) match {
      case Left((key, reason, detail)) => ItemWriteOutcome.Rejected(tableName, key, reason, detail)
      case Right(item) =>
        writer.create(tableName, definition, item, item.attributes.keySet, onRetry)
    }

  def get(
      runId: String,
      target: LoadTarget,
      table: String
  ): Either[StorageError, Option[ArtifactEntry]] =
    store.get(tableName, ItemKey(keys, runId, artifactKey(target, table))).flatMap {
      case None => Right(None)
      case Some(item) =>
        entryOf(item).map(Some(_)).left.map(EntityLinkCacheTable.corrupt(tableName))
    }

  /** The artifacts of one run (optionally one target), one bounded page; true when more exist. */
  def list(
      runId: String,
      target: Option[LoadTarget]
  ): Either[StorageError, (Vector[ArtifactEntry], Boolean)] =
    store
      .query(
        tableName,
        keys,
        runId,
        target.map(t => s"${t.wire}${Attr.KeySeparator}"),
        limits.queryPageLimit,
        None
      )
      .flatMap { page =>
        val decoded = page.items.map(entryOf)
        decoded.collectFirst { case Left(e) => e } match {
          case Some(e) => Left(EntityLinkCacheTable.corrupt(tableName)(e))
          case None    => Right((decoded.collect { case Right(a) => a }, page.lastKey.isDefined))
        }
      }
}

object ArtifactRegistryTable {
  val ExportTableAttr = "exportTable"
  val ProvenanceRecord = "provenanceRecord"

  def artifactKey(target: LoadTarget, table: String): String =
    s"${target.wire}${Attr.KeySeparator}$table"

  def itemOf(e: ArtifactEntry): Either[(ItemKey, RejectReason, String), Item] = {
    val keys = Tables.ArtifactRegistry.keys
    val key = ItemKey(keys, e.runId, artifactKey(e.target, e.table.table))
    val tableErrors = ExportTable.validator.errorsAt(e.table, "$.table")
    val provErrors = Provenance.validator.errorsAt(e.provenance, "$.provenance")
    if (e.table.table.contains(Attr.KeySeparator))
      Left((key, RejectReason.InvalidKey, s"table name contains '${Attr.KeySeparator}'"))
    else if (tableErrors.nonEmpty || provErrors.nonEmpty)
      Left(
        (
          key,
          RejectReason.InvalidRecord,
          (tableErrors ++ provErrors).map(x => s"${x.path}: ${x.message}").mkString("; ")
        )
      )
    else if (e.provenance.runId != e.runId || e.provenance.snapshot != e.snapshot)
      Left(
        (
          key,
          RejectReason.InvalidRecord,
          "provenance runId and snapshot must equal the artifact's run and snapshot"
        )
      )
    else {
      val S = AttributeValue.S
      Right(
        Item(
          key.attributes ++ Map(
            "target" -> S(e.target.wire),
            "tableName" -> S(e.table.table),
            ExportTableAttr -> S(upickle.default.write(e.table)),
            "tableChecksum" -> S(e.table.checksum),
            "rows" -> AttributeValue.long(e.table.rows),
            "bytes" -> AttributeValue.long(e.table.bytes),
            "stage" -> S(e.stage),
            "codeVersion" -> S(e.codeVersion),
            "loadManifestSchemaVersion" -> S(e.loadManifestSchemaVersion),
            "loadManifestSha256" -> S(e.loadManifestSha256),
            "runManifestSha256" -> S(e.runManifestSha256),
            ProvenanceRecord -> S(Wire.encode(e.provenance)),
            Attr.SchemaVersion -> S(Tables.ArtifactRegistry.itemSchemaVersion)
          ) ++ e.itemKey.toVector.flatMap { case (pk, sk) =>
            Vector("itemPartitionKeyColumn" -> S(pk), "itemSortKeyColumn" -> S(sk))
          } ++ ItemProvenance.fromCore(e.provenance).attributes
        )
      )
    }
  }

  def entryOf(item: Item): Either[String, ArtifactEntry] = {
    val keys = Tables.ArtifactRegistry.keys
    def s(n: String) = item.string(n).toRight(s"$n missing")
    for {
      runId <- s(keys.partitionKey)
      t <- s("target")
      target <- LoadTarget.fromWire(t).toRight(s"unknown target $t")
      tableJson <- s(ExportTableAttr)
      table <- scala.util
        .Try(upickle.default.read[ExportTable](tableJson))
        .toEither
        .left
        .map(_.getMessage)
      _ <-
        if (item.string(keys.sortKey).contains(artifactKey(target, table.table))) Right(())
        else Left("the stored table does not match the item key")
      provJson <- s(ProvenanceRecord)
      prov <- Wire.decode[Provenance](provJson).left.map(_.map(_.message).mkString("; "))
      stage <- s("stage")
      code <- s("codeVersion")
      snapshot <- s(Attr.Snapshot)
      lmSchema <- s("loadManifestSchemaVersion")
      lm <- s("loadManifestSha256")
      rm <- s("runManifestSha256")
    } yield ArtifactEntry(
      runId,
      target,
      table,
      for (pk <- item.string("itemPartitionKeyColumn"); sk <- item.string("itemSortKeyColumn"))
        yield (pk, sk),
      stage,
      code,
      snapshot,
      lmSchema,
      lm,
      rm,
      prov
    )
  }
}
