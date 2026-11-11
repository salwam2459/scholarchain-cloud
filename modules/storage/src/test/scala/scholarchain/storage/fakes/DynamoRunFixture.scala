package scholarchain.storage.fakes

import scala.collection.mutable

import scholarchain.core._

/**
 * A synthetic Spark run with the DynamoDB load manifest Spark job 11 writes: the same eleven
 * tables, key columns, column types, and suggested item keys as `ExportJob.manifests` (and core's
 * `spark-manifests/dynamodb.json` fixture), with real file hashes. Three suggestions do not cover
 * their table's declared unique key: path-queries (benchmarkId, window) vs (queryId, window),
 * path-evidence (queryId, hopIndex) vs (hopId, window), and researcher-temporal-changes
 * (researcherId, comparisonId) vs (comparisonId, researcherId, window).
 */
object DynamoRunFixture {
  final case class Spec(
      table: String,
      keyColumns: Vector[String],
      columns: Vector[(String, String)],
      pk: String,
      sk: String
  )

  private val w = "window" -> "string"
  val Specs: Vector[Spec] = Vector(
    Spec(
      "researcher-collaboration-stats",
      Vector("researcherId"),
      Vector(
        "researcherId" -> "string",
        "publicationCount" -> "bigint",
        "distinctCoauthorCount" -> "bigint",
        w
      ),
      "researcherId",
      "window"
    ),
    Spec(
      "researcher-components",
      Vector("researcherId"),
      Vector("researcherId" -> "string", "componentId" -> "string", w),
      "researcherId",
      "window"
    ),
    Spec(
      "researcher-communities",
      Vector("researcherId"),
      Vector("researcherId" -> "string", "communityId" -> "string", w),
      "researcherId",
      "window"
    ),
    Spec(
      "researcher-bridge-metrics",
      Vector("researcherId"),
      Vector("researcherId" -> "string", "bridgeScore" -> "double", w),
      "researcherId",
      "window"
    ),
    Spec(
      "researcher-coreness",
      Vector("researcherId"),
      Vector("researcherId" -> "string", "coreness" -> "int", w),
      "researcherId",
      "window"
    ),
    Spec(
      "components",
      Vector("componentId"),
      Vector("componentId" -> "string", "size" -> "bigint", w),
      "componentId",
      "window"
    ),
    Spec(
      "communities",
      Vector("communityId"),
      Vector("communityId" -> "string", "size" -> "bigint", w),
      "communityId",
      "window"
    ),
    Spec(
      "path-queries",
      Vector("queryId"),
      Vector(
        "queryId" -> "string",
        "benchmarkId" -> "string",
        "status" -> "string",
        "distance" -> "int",
        w
      ),
      "benchmarkId",
      "window"
    ),
    Spec(
      "path-evidence",
      Vector("hopId"),
      Vector(
        "hopId" -> "string",
        "queryId" -> "string",
        "hopIndex" -> "int",
        "edgeId" -> "string",
        w
      ),
      "queryId",
      "hopIndex"
    ),
    Spec(
      "path-length-estimates",
      Vector("componentId"),
      Vector("componentId" -> "string", "meanPathLength" -> "double", w),
      "componentId",
      "window"
    ),
    Spec(
      "researcher-temporal-changes",
      Vector("comparisonId", "researcherId"),
      Vector(
        "comparisonId" -> "string",
        "researcherId" -> "string",
        "publicationCountDelta" -> "bigint",
        w
      ),
      "researcherId",
      "comparisonId"
    )
  )

  val NonUnique: Set[String] = Set("path-queries", "path-evidence", "researcher-temporal-changes")
  val Windows: Vector[String] = Vector("2001-2002", "2003-2004")

  final case class Built(
      files: Map[String, Array[Byte]],
      manifest: DynamoDbLoadManifest,
      runManifest: RunManifest
  ) {
    def directory(): InMemoryRunDirectory = {
      val m = mutable.LinkedHashMap.empty[String, Array[Byte]]
      files.foreach { case (k, v) => m(k) = v.clone() }
      m(LoadManifest.relativePath(LoadTarget.DynamoDb)) =
        TestSupport.utf8(upickle.default.write[LoadManifest](manifest, indent = 2))
      m(manifest.runManifest) = TestSupport.utf8(Wire.encode(runManifest) + "\n")
      new InMemoryRunDirectory(m)
    }
  }

  def mapping(spec: Spec, files: mutable.Map[String, Array[Byte]]): DynamoDbItemMapping = {
    val exportFiles = Windows.zipWithIndex.map { case (window, i) =>
      val bytes = TestSupport.utf8(s"${spec.table} rows $window")
      val p = SparkRunFixture.filePath(spec.table, window, i)
      files(p) = bytes
      ExportFile(p, bytes.length.toLong, TestSupport.sha(bytes))
    }
    val rowsByWindow = Windows.map(_ -> 1L).toMap
    DynamoDbItemMapping(
      ExportTable(
        table = spec.table,
        path = spec.table,
        format = "parquet",
        partitionColumn = "window",
        keyColumns = spec.keyColumns,
        uniqueKey = true,
        rows = rowsByWindow.values.sum,
        rowsByWindow = rowsByWindow,
        duplicateKeys = 0,
        columns = spec.columns.map { case (n, t) => ExportColumn(n, t) },
        fileCount = exportFiles.size.toLong,
        bytes = exportFiles.map(_.bytes).sum,
        checksum = ExportTable.checksumOf(exportFiles),
        files = exportFiles
      ),
      spec.pk,
      spec.sk
    )
  }

  def build(specs: Vector[Spec] = Specs): Built = {
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    val items = specs.map(mapping(_, files))
    val runManifest = SparkRunFixture.build().runManifest
    val manifest = DynamoDbLoadManifest(
      schemaVersion = "spark-load-manifest-v1",
      runId = SparkRunFixture.RunIdValue,
      snapshot = SparkRunFixture.Snapshot,
      stage = SparkRunFixture.Stage,
      codeVersion = SparkRunFixture.CodeVersion,
      windows = Windows,
      runDirectory =
        "the directory that holds this _reports folder; table paths are relative to it",
      runManifest = "_reports/run-manifest.json",
      reproductionManifest = "_reports/reproduction-manifest.json",
      note =
        "Item keys are suggestions derived from each table's unique key (partition key, sort key); " +
          "table names, capacity, and indexes belong to the storage stage.",
      items = items
    )
    Built(files.toMap, manifest, runManifest)
  }
}
