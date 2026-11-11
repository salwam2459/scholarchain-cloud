package scholarchain.storage.loaders

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.config.ItemKeyScanSettings
import scholarchain.storage.fakes._
import scholarchain.storage.ports._

/**
 * The DynamoDB loader on `spark-load-manifest-v2` runs: Spark's v2 item keys, the measured
 * `duplicateItemKeys`, and the loader's own item-key scan over the JSON Lines rows.
 */
class DynamoDbV2LoaderSpec extends AnyFunSuite {
  private val Windows = Vector("2001-2002", "2003-2004")
  private def t(s: String): CellValue = CellValue.Text(s)

  final private case class Spec(
      table: String,
      keyColumns: Vector[String],
      columns: Vector[(String, String)],
      pk: String,
      sk: String,
      rows: String => Vector[ExportRow]
  )

  private def stats(w: String) = Vector("r1", "r2").map(r =>
    ExportRow(
      Map("researcherId" -> t(r), "publicationCount" -> CellValue.Integral(3), "window" -> t(w))
    )
  )
  private def changes(w: String) =
    Vector("c1", "c2").map(c =>
      ExportRow(
        Map(
          "comparisonId" -> t(c),
          "researcherId" -> t("r1"),
          "comparisonWindowKey" -> t(s"$c#$w"),
          "delta" -> CellValue.Integral(1),
          "window" -> t(w)
        )
      )
    )
  private def queries(w: String) =
    Vector(ExportRow(Map("queryId" -> t(s"q-$w"), "status" -> t("FOUND"), "window" -> t(w))))

  /** Spark's v2 item keys (ExportJob): metric tables, temporal changes, path queries. */
  private val Specs = Vector(
    Spec(
      "researcher-collaboration-stats",
      Vector("researcherId"),
      Vector("researcherId" -> "string", "publicationCount" -> "bigint", "window" -> "string"),
      "researcherId",
      "window",
      stats
    ),
    Spec(
      "researcher-temporal-changes",
      Vector("comparisonId", "researcherId"),
      Vector(
        "comparisonId" -> "string",
        "researcherId" -> "string",
        "comparisonWindowKey" -> "string",
        "delta" -> "bigint",
        "window" -> "string"
      ),
      "researcherId",
      "comparisonWindowKey",
      changes
    ),
    Spec(
      "path-queries",
      Vector("queryId"),
      Vector("queryId" -> "string", "status" -> "string", "window" -> "string"),
      "queryId",
      "window",
      queries
    )
  )

  final private case class Run(
      manifest: DynamoDbLoadManifest,
      files: Map[String, Array[Byte]],
      rows: Map[(String, String), Vector[ExportRow]]
  ) {
    def directory(): InMemoryRunDirectory = {
      val m = mutable.LinkedHashMap.empty[String, Array[Byte]]
      files.foreach { case (k, v) => m(k) = v.clone() }
      m(LoadManifest.relativePath(LoadTarget.DynamoDb)) =
        TestSupport.utf8(upickle.default.write[LoadManifest](manifest, indent = 2))
      m(manifest.runManifest) =
        TestSupport.utf8(Wire.encode(SparkRunFixture.build().runManifest) + "\n")
      new InMemoryRunDirectory(m)
    }
  }

  /** `rowsOf` overrides the rows written to the JSON Lines copies (the manifest still says 0). */
  private def build(
      rowsOf: (Spec, String) => Vector[ExportRow] = (s, w) => s.rows(w),
      version: String = SchemaVersions.LoadManifestV2
  ): Run = {
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    val rows = Specs.flatMap(s => Windows.map(w => (s.table, w) -> rowsOf(s, w))).toMap
    val items = Specs.map { s =>
      val counts = Windows.map(w => w -> rows((s.table, w)).size.toLong).toMap
      val parquet = Windows.zipWithIndex.map { case (w, i) =>
        val b = TestSupport.utf8(s"${s.table} parquet $w")
        val p = SparkRunFixture.filePath(s.table, w, i)
        files(p) = b
        ExportFile(p, b.length.toLong, TestSupport.sha(b))
      }
      val table = ExportTable(
        s.table,
        s.table,
        "parquet",
        "window",
        s.keyColumns,
        uniqueKey = true,
        counts.values.sum,
        counts,
        0L,
        s.columns.map { case (n, ty) => ExportColumn(n, ty) },
        parquet.size.toLong,
        parquet.map(_.bytes).sum,
        ExportTable.checksumOf(parquet),
        parquet
      )
      val v2 = version == SchemaVersions.LoadManifestV2
      DynamoDbItemMapping(
        if (v2) JsonLinesFixtures.withCopy(table, rows, files) else table,
        s.pk,
        s.sk,
        if (v2) Some(0L) else None
      )
    }
    val manifest = DynamoDbLoadManifest(
      version,
      SparkRunFixture.RunIdValue,
      SparkRunFixture.Snapshot,
      SparkRunFixture.Stage,
      SparkRunFixture.CodeVersion,
      Windows,
      "the directory that holds this _reports folder",
      "_reports/run-manifest.json",
      "_reports/reproduction-manifest.json",
      "Item keys with measured uniqueness.",
      items
    )
    assert(LoadManifest.validator.errors(manifest).isEmpty, LoadManifest.validator.errors(manifest))
    Run(manifest, files.toMap, rows)
  }

  final private class Env(
      scan: Boolean = true,
      maxRows: Int = 100,
      source: Option[ExportRowSource] = None
  ) {
    val dynamo = new DynamoEnv()
    val ledger = new InMemoryLedger
    val reader = new JsonLinesFixtures.Reader()
    val rowSource: ExportRowSource = source.getOrElse(reader.source)
    val loader = new DynamoDbManifestLoader(
      dynamo.registry,
      dynamo.names.artifactRegistry,
      dynamo.settings,
      ledger,
      if (scan) Some(ItemKeyScan(rowSource, ItemKeyScanSettings(maxRows))) else None
    )
    def registered: Set[String] =
      dynamo.store.items(dynamo.names.artifactRegistry).flatMap(_.string("tableName")).toSet
  }

  test("v2 item keys, including the derived comparisonWindowKey, are checked and registered") {
    val run = build()
    val env = new Env
    val report = env.loader.load(run.directory())
    assert(report.status == StagingStatus.Complete, report.rejected.map(_.detail))
    assert(env.registered == Specs.map(_.table).toSet)
    val e = env.dynamo.registry
      .get(SparkRunFixture.RunIdValue, LoadTarget.DynamoDb, "researcher-temporal-changes")
      .toOption
      .flatten
      .get
    assert(e.itemKey.contains(("researcherId", "comparisonWindowKey")))
    // Idempotent and conditional: a reload changes nothing.
    val again = env.loader.load(run.directory())
    assert(
      again.status == StagingStatus.Complete && again.unchanged.size == Specs.size && again.created.isEmpty
    )
  }

  test("a duplicate item key in the rows is refused although the manifest reports 0") {
    val run = build((s, w) =>
      if (s.table == "researcher-temporal-changes" && w == "2003-2004")
        s.rows(w).map(r => ExportRow(r.cells + ("comparisonWindowKey" -> t("c1#2003-2004"))))
      else s.rows(w)
    )
    val env = new Env
    val report = env.loader.load(run.directory())
    assert(report.status == StagingStatus.Incomplete)
    assert(report.rejected.size == 1)
    val r = report.rejected.head
    assert(
      r.reason == RejectReason.NonUniqueItemKey && r.key.sortValue == "dynamodb#researcher-temporal-changes"
    )
    assert(
      r.detail.contains("window=2003-2004 row 1 and window=2003-2004 row 2 share the item key"),
      r.detail
    )
    assert(r.detail.contains("duplicateItemKeys 0"))
    assert(!env.registered.contains("researcher-temporal-changes"))
    assert(env.registered == Set("researcher-collaboration-stats", "path-queries"))
    assert(env.ledger.events.exists {
      case x: LoadEvent.Rejected => x.reason == RejectReason.NonUniqueItemKey; case _ => false
    })
  }

  test("a duplicate across windows is found too: the scan covers the whole table") {
    // A sort key without the window collides across windows (each window alone is unique).
    val run = build((s, w) =>
      if (s.table == "researcher-temporal-changes")
        s.rows(w)
          .map(r =>
            ExportRow(r.cells + ("comparisonWindowKey" -> t(r.at("comparisonId") match {
              case CellValue.Text(c) => s"$c#fixed"; case _ => "?"
            })))
          )
      else s.rows(w)
    )
    val env = new Env
    val report = env.loader.load(run.directory())
    val r = report.rejected.find(_.key.sortValue == "dynamodb#researcher-temporal-changes").get
    assert(r.reason == RejectReason.NonUniqueItemKey, r.detail)
    assert(r.detail.contains("window=2001-2002 row 1 and window=2003-2004 row 1"), r.detail)
  }

  test("a null or empty key value is refused") {
    val run = build((s, w) =>
      if (s.table == "path-queries" && w == "2001-2002")
        s.rows(w).map(r => ExportRow(r.cells + ("queryId" -> CellValue.Null)))
      else s.rows(w)
    )
    val report = new Env().loader.load(run.directory())
    val r = report.rejected.find(_.key.sortValue == "dynamodb#path-queries").get
    assert(r.reason == RejectReason.InvalidRecord && r.detail.contains("queryId or window is null"))
  }

  test("a v2 manifest without a configured key scan is refused, mapping by mapping") {
    val env = new Env(scan = false)
    val report = env.loader.load(build().directory())
    assert(report.rejected.size == Specs.size)
    assert(report.rejected.forall(_.reason == RejectReason.UnsupportedMapping))
    assert(env.registered.isEmpty)
  }

  test("a table above item-key-scan.max-rows-per-table is refused before any row is read") {
    val source = new InMemoryRowSource(build().rows)
    val env = new Env(maxRows = 3, source = Some(source))
    val report = env.loader.load(build().directory())
    val big = report.rejected.filter(_.reason == RejectReason.TooLarge).map(_.key.sortValue).toSet
    assert(
      big == Set("dynamodb#researcher-collaboration-stats", "dynamodb#researcher-temporal-changes")
    )
    assert(!source.reads.exists(r => r._1 != "path-queries"))
    assert(env.registered == Set("path-queries"))
  }

  test("a tampered JSON Lines copy refuses the mapping") {
    val run = build()
    val dir = run.directory()
    val f = run.manifest.items.head.table.jsonLines.get.files.head
    val body = dir.files(f.path).clone()
    body(1) = 'X'.toByte
    dir.files(f.path) = body
    val report = new Env().loader.load(dir)
    val r = report.rejected.find(_.key.sortValue == "dynamodb#researcher-collaboration-stats").get
    assert(r.reason == RejectReason.SourceUnreadable && r.detail.contains("Integrity"), r.detail)
  }

  test("a v1 manifest keeps the v1 rule and needs no key scan") {
    val env = new Env(scan = false)
    val report = env.loader.load(build(version = SchemaVersions.LoadManifestV1).directory())
    // v1: (researcherId, comparisonWindowKey) does not cover the declared key, so it is refused.
    assert(
      report.rejected.map(r => (r.key.sortValue, r.reason)) == Vector(
        "dynamodb#researcher-temporal-changes" -> RejectReason.NonUniqueItemKey
      )
    )
    assert(env.registered == Set("researcher-collaboration-stats", "path-queries"))
  }

  test("ItemKeyCoverage: a measured duplicateItemKeys must be 0; v1 still needs coverage") {
    val m = build().manifest.items.find(_.table.table == "researcher-temporal-changes").get
    assert(ItemKeyCoverage.check(m) == Right(()))
    assert(
      ItemKeyCoverage
        .check(m.copy(duplicateItemKeys = Some(2L)))
        .left
        .exists(_.contains("2 rows sharing"))
    )
    assert(
      ItemKeyCoverage
        .check(m.copy(duplicateItemKeys = None))
        .left
        .exists(_.contains("missing: comparisonId, window"))
    )
  }
}
