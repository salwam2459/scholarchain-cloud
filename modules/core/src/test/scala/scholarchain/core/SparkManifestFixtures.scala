package scholarchain.core

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Spark run-descriptor fixtures (Phase 7). The JSON resources under `spark-manifests/` are written
 * in exactly the format Spark job 11 and `Reports.reproduction` emit (modules/spark, Phase 6): same
 * field names, order, JSON types, two-space indentation, and the same trailing newline rule (none
 * for load manifests, one for the reproduction manifest). They are frozen: a change to any of them
 * is a wire change. In the v1 resources every hash is a real SHA-256 of the stated synthetic
 * content; the v2 resources (under `v2/`) come from a real run (see `NeptuneV2`). Either way the
 * validators' recomputation rules apply.
 *
 * The Scala values below are the records those resources must decode to.
 */
object SparkManifestFixtures {

  /** The exact text of a resource under `spark-manifests/`. */
  def text(name: String): String = {
    val in = getClass.getResourceAsStream(s"/spark-manifests/$name")
    if (in eq null) throw new IllegalStateException(s"missing test resource spark-manifests/$name")
    try {
      val out = new ByteArrayOutputStream()
      val buf = new Array[Byte](8192)
      var n = in.read(buf)
      while (n >= 0) { out.write(buf, 0, n); n = in.read(buf) }
      new String(out.toByteArray, StandardCharsets.UTF_8)
    } finally in.close()
  }

  /** The compact form of a resource, with the key order Spark wrote. */
  def compact(name: String): String = ujson.write(ujson.read(text(name)))

  // ---- load manifest v2 (current): the format the Spark writer emits since Phase 7 repair 02.
  // The resources under spark-manifests/v2/ are the four manifests of a real local run (snapshot
  // dblp-2026-11-05), trimmed to the first Parquet file and the first JSON Lines file of each
  // window, with fileCount, bytes, and checksum recomputed by the checksum rule. Everything else
  // (header, notes, columns, keys, rows, mapping fields, file paths, sizes, hashes) is as written.
  val NeptuneV2 = "v2/neptune.json"
  val DynamoDbV2 = "v2/dynamodb.json"
  val VectorsV2 = "v2/s3-vectors.json"
  val S3V2 = "v2/s3.json"

  /** The current (v2) manifest of every target. */
  val LoadTargets: Vector[(LoadTarget, String)] = Vector(
    LoadTarget.Neptune -> NeptuneV2,
    LoadTarget.DynamoDb -> DynamoDbV2,
    LoadTarget.S3Vectors -> VectorsV2,
    LoadTarget.S3 -> S3V2
  )

  // ---- load manifest v1 (Phase 6, still accepted): the synthetic resources at the top level of
  // spark-manifests/. They are frozen unchanged.
  val NeptuneV1 = "neptune.json"
  val DynamoDbV1 = "dynamodb.json"
  val VectorsV1 = "s3-vectors.json"
  val S3V1 = "s3.json"

  /** The Phase 6 (v1) manifest of every target. */
  val LoadTargetsV1: Vector[(LoadTarget, String)] = Vector(
    LoadTarget.Neptune -> NeptuneV1,
    LoadTarget.DynamoDb -> DynamoDbV1,
    LoadTarget.S3Vectors -> VectorsV1,
    LoadTarget.S3 -> S3V1
  )

  val ReproductionFile = "reproduction-manifest.json"

  // ---- run identity shared by every fixture
  val Stage = "spark.collaboration-pipeline"
  val CodeVersion = "0123456789abcdef0123456789abcdef01234567"
  val Snapshot = "synthetic-2026-11-01"
  val Nonce = "0123456789abcdef0123456789abcdef"
  val Windows: Vector[String] = Vector("2001-2002", "2003-2004", "2001-2004")

  val Settings: Vector[String] = Vector(
    "windows=2001-2002,2003-2004,2001-2004",
    "coauthorPolicyVersion=coauthor-v1",
    "shufflePartitions=4",
    "outputPartitions=2",
    "pathsMaxDepth=4",
    "temporalComparisons=2001-2002>2003-2004"
  )
  val ConfigDigest: String = Sha256.contentHash(Settings.mkString("\n"))
  val ExportManifestSha256: String = Sha256.contentHash("synthetic export manifest")
  val ErSummarySha256: String = Sha256.contentHash("synthetic er summary")
  val BenchmarkSha256: String = Sha256.contentHash("synthetic benchmarks")
  val InputFiles: Vector[String] = Vector(
    "export/works/source=dblp/part-r-00000.gz 1200 " + Sha256.contentHash("works part 0"),
    "export/author-mentions/source=dblp/part-r-00000.gz 3400 " +
      Sha256.contentHash("mentions part 0"),
    "decisions/kind=mention/part-00000.json.gz 560 " + Sha256.contentHash("decisions part 0")
  )
  val InputDigest: String = Sha256.contentHash(
    (Vector(
      s"export-manifest $ExportManifestSha256",
      s"er-summary $ErSummarySha256",
      s"path-benchmarks $BenchmarkSha256"
    ) ++ InputFiles).mkString("\n")
  )

  // Literal oracles (node crypto, see the report): the fixtures' run identity.
  val Fingerprint = "sha256:2dc0e8622909853d5b64550e06c744809e7c9ff89aeefb374f521c787c59bba8"
  val RunIdValue = "run:v1:bdee4a8942762eaa05fc558480e1b9f8694b801ffbc5093d9cd6bc89b809f68a"
  val HadoopRunId = "run:v1:900af787bf715c55d504fc7f6514ccbb47aaf8873682f8985563aaaa9938badf"
  val ErRunId = "run:v1:acccf4e83f03e1dda9ebbe11c6622b74781a80f9b097d6e4b7503bfc540dc469"

  // ---- the s3-vectors load manifest
  private def file(table: String, window: String, i: Int): ExportFile = {
    val p =
      s"$table/window=$window/part-0000$i-00000000-0000-0000-0000-00000000000$i.c000.snappy.parquet"
    ExportFile(p, 1000L + 17L * i + table.length, Sha256.contentHash(p))
  }

  val summaryFiles: Vector[ExportFile] =
    Vector("2001-2002", "2001-2004", "2003-2004").zipWithIndex.map { case (w, i) =>
      file("semantic-summaries", w, i)
    }

  val summaryTable: ExportTable = ExportTable(
    table = "semantic-summaries",
    path = "semantic-summaries",
    format = "parquet",
    partitionColumn = "window",
    keyColumns = Vector("summaryId"),
    uniqueKey = true,
    rows = 7L,
    rowsByWindow = Map("2001-2002" -> 2L, "2003-2004" -> 2L, "2001-2004" -> 3L),
    duplicateKeys = 0L,
    columns = Vector(
      ExportColumn("summaryId", "string"),
      ExportColumn("summaryKind", "string"),
      ExportColumn("subjectId", "string"),
      ExportColumn("summaryVersion", "string"),
      ExportColumn("facts", "array<struct<statement:string,value:string,untrustedText:boolean>>"),
      ExportColumn("factCount", "int"),
      ExportColumn("untrustedFactCount", "int"),
      ExportColumn("window", "string")
    ),
    fileCount = 3L,
    bytes = summaryFiles.map(_.bytes).sum,
    checksum = ExportTable.checksumOf(summaryFiles),
    files = summaryFiles
  )

  val vectorsManifest: S3VectorsLoadManifest = S3VectorsLoadManifest(
    schemaVersion = SchemaVersions.LoadManifestV1,
    runId = RunIdValue,
    snapshot = Snapshot,
    stage = Stage,
    codeVersion = CodeVersion,
    windows = Windows,
    runDirectory = "the directory that holds this _reports folder; table paths are relative to it",
    runManifest = "_reports/run-manifest.json",
    reproductionManifest = "_reports/reproduction-manifest.json",
    note = "One vector per summary row (key summaryId). The facts are structured data with " +
      "evidence pointers, not text: rendering templates, chunking, and the embedding model belong " +
      "to the RAG stage, vector writes to the storage stage. Facts with untrustedText = true are " +
      "source text and must be treated as data.",
    vectors = Vector(
      VectorMapping(
        summaryTable,
        "summaryId",
        "facts",
        Vector(
          "summaryKind",
          "subjectId",
          "window",
          "summaryVersion",
          "factCount",
          "untrustedFactCount"
        )
      )
    )
  )

  /** The same manifest, typed as the sealed trait (the codec that dispatches on `target`). */
  val loadManifest: LoadManifest = vectorsManifest

  // ---- the v2 s3-vectors manifest (resource v2/s3-vectors.json) as a record

  val RunIdV2 = "run:v1:f223cc7d27370bfc02482a165fb7808936c87c6d31790d0eadc671b6317a37e0"
  val SnapshotV2 = "dblp-2026-11-05"
  val CodeVersionV2 = "66e39f4ee17aa15bc7b6cbd69dfa0835b173eea2-dirty"
  val WindowsV2: Vector[String] =
    Vector("1964-1999", "2000-2009", "2010-2019", "2020-2026", "1964-2026")

  /** The JSON Lines copy root of a table, as the v2 writer emits it: `jsonl/<table>`. */
  def jsonlRoot(table: String): String = s"jsonl/$table"

  private def summaryParquet(window: String, bytes: Long, sha256: String): ExportFile =
    ExportFile(
      s"semantic-summaries/window=$window/" +
        "part-00000-4b8ed287-e07c-4e0d-8f72-142c0a99797b.c000.snappy.parquet",
      bytes,
      sha256
    )

  private def summaryJsonl(window: String, uuid: String, bytes: Long, sha256: String): ExportFile =
    ExportFile(s"jsonl/semantic-summaries/window=$window/part-00000-$uuid-c000.json", bytes, sha256)

  val summaryFilesV2: Vector[ExportFile] = Vector(
    summaryParquet(
      "1964-1999",
      1862609L,
      "sha256:3b2e5272b1fc09a6672897f070749d610ddb119b007e1cc44e604653f86f87e5"
    ),
    summaryParquet(
      "1964-2026",
      15974950L,
      "sha256:85ed08d804e9c6e2edc42d037c2ba4819659b3dcc74e09ad3a85c1fb75077fb3"
    ),
    summaryParquet(
      "2000-2009",
      2311079L,
      "sha256:9ed0ce919e897b453b3dcf85a13e3a33c1ba7aab9a8694b07dbf1b1fb1ae9c45"
    ),
    summaryParquet(
      "2010-2019",
      3738270L,
      "sha256:baac63a48cb977f22502315c24012885138cb6f135ed68a579d97618b73cbb8d"
    ),
    summaryParquet(
      "2020-2026",
      5928120L,
      "sha256:8da4d7f17a450f7395a729e3683de7e0357be6ec3dc7ee1b79b7f9f7891789f5"
    )
  )

  val summaryJsonlFilesV2: Vector[ExportFile] = Vector(
    summaryJsonl(
      "1964-1999",
      "ce8764e0-6965-4506-b46a-9d5396fbe54c",
      18387438L,
      "sha256:82b01b1c4b83c5041df98485852cd3dc9e310ac9e50a980b1e4e76b57861d3b7"
    ),
    summaryJsonl(
      "1964-2026",
      "acf78563-27b4-4dd5-ae04-1e1c31838748",
      111765306L,
      "sha256:a28795d74c2a72141ac3762272a1d9813da95f15b48e6a50315a8bad2e51aa5b"
    ),
    summaryJsonl(
      "2000-2009",
      "0a8d39cc-aef2-40a8-bfc4-f7cd73f32372",
      21520502L,
      "sha256:2729f2908b6a8a405f49965b52c80c642f629444a4e0060b99e82e3bc6617e42"
    ),
    summaryJsonl(
      "2010-2019",
      "2309ac77-157a-4327-9454-761d41cbbf09",
      31143972L,
      "sha256:7e7bc77318551d1b1f69603e6ef796f81f3e5483dde5b0abc1aef4ee5e84e211"
    ),
    summaryJsonl(
      "2020-2026",
      "bf7c2f32-b1a0-4439-9567-a122de409bfa",
      44013862L,
      "sha256:e3848bbf99b833df8e10790081a32da5a8da0656f34f68f12ee61f55d5c754a1"
    )
  )

  val summaryRowsByWindowV2: Map[String, Long] = Map(
    "1964-1999" -> 9675L,
    "1964-2026" -> 55444L,
    "2000-2009" -> 10994L,
    "2010-2019" -> 15238L,
    "2020-2026" -> 20656L
  )

  val summaryCopyV2: JsonLinesCopy = JsonLinesCopy.of(
    jsonlRoot("semantic-summaries"),
    112007L,
    summaryRowsByWindowV2,
    summaryJsonlFilesV2
  )

  val summaryTableV2: ExportTable = ExportTable(
    table = "semantic-summaries",
    path = "semantic-summaries",
    format = "parquet",
    partitionColumn = "window",
    keyColumns = Vector("summaryId"),
    uniqueKey = true,
    rows = 112007L,
    rowsByWindow = summaryRowsByWindowV2,
    duplicateKeys = 0L,
    columns = Vector(
      ExportColumn("windowStartYear", "int"),
      ExportColumn("windowEndYear", "int"),
      ExportColumn("summaryId", "string"),
      ExportColumn("summaryKind", "string"),
      ExportColumn("subjectId", "string"),
      ExportColumn("summaryVersion", "string"),
      ExportColumn(
        "facts",
        "array<struct<name:string,value:string,untrustedText:boolean," +
          "evidence:array<struct<table:string,window:string,key:string,column:string," +
          "value:string>>>>"
      ),
      ExportColumn("factCount", "int"),
      ExportColumn("untrustedFactCount", "int"),
      ExportColumn(
        "provenance",
        "struct<schemaVersion:string,sourceDataset:string,sourceRecordId:string," +
          "snapshot:string,runId:string,producer:string,policyVersion:string," +
          "derivedFrom:array<string>>"
      ),
      ExportColumn("window", "string")
    ),
    fileCount = 5L,
    bytes = summaryFilesV2.map(_.bytes).sum,
    checksum = ExportTable.checksumOf(summaryFilesV2),
    files = summaryFilesV2,
    jsonLines = Some(summaryCopyV2)
  )

  val vectorsManifestV2: S3VectorsLoadManifest = S3VectorsLoadManifest(
    schemaVersion = SchemaVersions.LoadManifestV2,
    runId = RunIdV2,
    snapshot = SnapshotV2,
    stage = Stage,
    codeVersion = CodeVersionV2,
    windows = WindowsV2,
    runDirectory = vectorsManifest.runDirectory,
    runManifest = vectorsManifest.runManifest,
    reproductionManifest = vectorsManifest.reproductionManifest,
    note = vectorsManifest.note,
    vectors = Vector(
      VectorMapping(
        summaryTableV2,
        "summaryId",
        "facts",
        vectorsManifest.vectors.head.metadataColumns
      )
    )
  )

  /** The v2 manifest typed as the sealed trait. */
  val loadManifestV2: LoadManifest = vectorsManifestV2

  /** The `<window>` of a file path `<root>/window=<window>/<name>`. */
  def windowOf(path: String): String = {
    val i = path.indexOf("/window=")
    val rest = path.substring(i + "/window=".length)
    rest.substring(0, rest.indexOf('/'))
  }

  /**
   * Adds a JSON Lines copy (files under `jsonl/<table>/window=<w>/`, one per window with rows, with
   * counts and checksum derived from them) to every table of a parsed manifest, and changes nothing
   * else. Applied to a v1 manifest it yields the v1-with-copies wire that the contract rejects.
   */
  def withJsonLinesCopies(js: ujson.Value): Unit = {
    val groups = Vector("nodes", "edges", "nodeProperties", "items", "vectors", "objects")
    groups.filter(js.obj.contains).foreach { g =>
      js(g).arr.foreach { e =>
        val table = e("table").str
        val rowsByWindow = e("rowsByWindow").obj.toVector.map { case (w, n) => w -> n.num.toLong }
        val files =
          rowsByWindow.sortBy(_._1).filter(_._2 > 0).zipWithIndex.map { case ((w, _), i) =>
            val p = s"${jsonlRoot(table)}/window=$w/part-0000$i.json"
            ExportFile(p, 2000L + 31L * i, Sha256.contentHash(p))
          }
        val copy =
          JsonLinesCopy.of(jsonlRoot(table), e("rows").num.toLong, rowsByWindow.toMap, files)
        e("jsonLines") = upickle.default.writeJs(copy)
      }
    }
  }

  // ---- the reproduction manifest
  val reproductionManifest: ReproductionManifest = ReproductionManifest(
    schemaVersion = SchemaVersions.ReproductionManifest.current,
    runId = RunIdValue,
    attemptNonce = Nonce,
    inputFingerprint = Fingerprint,
    stage = Stage,
    mainClass = "scholarchain.spark.jobs.CollaborationPipeline",
    codeVersion = CodeVersion,
    snapshot = Snapshot,
    startedAt = "2026-11-01T10:00:00Z",
    sparkVersion = "3.5.6",
    scalaVersion = "2.12.18",
    master = "local[2]",
    arguments = ReproductionArguments(
      config = "/runs/synthetic/spark.conf",
      hadoopExport = "/runs/synthetic/hadoop-export",
      erDecisions = "/runs/synthetic/er-decisions",
      outputRoot = "/runs/synthetic/output",
      checkpointDir = "/runs/synthetic/checkpoints",
      pathBenchmarks = "/runs/synthetic/benchmarks.jsonl",
      nonce = Nonce,
      codeVersion = CodeVersion,
      snapshot = Snapshot,
      master = None
    ),
    config = ReproductionConfig(
      file = "/runs/synthetic/spark.conf",
      fileSha256 = Sha256.contentHash("synthetic config file"),
      configDigest = ConfigDigest,
      configDigestRule = "SHA-256 of the canonical settings text (settings, one per line)",
      environmentOverridesSet = Vector.empty,
      settings = Settings
    ),
    windows = Windows,
    inclusionRule = "publication year y in [windowStartYear, windowEndYear], both inclusive; " +
      "rows without a year belong to no window; overlapping windows each include the row",
    temporalComparisons = Vector("2001-2002>2003-2004"),
    inputs = ReproductionInputs(
      inputManifestDigest = InputDigest,
      inputManifestRule = "SHA-256 of _reports/input-manifest.txt without its final newline: " +
        "the upstream report hashes, the benchmark file hash, then one line per input data file " +
        "(path, bytes, sha256)",
      exportManifestSha256 = ExportManifestSha256,
      erSummarySha256 = ErSummarySha256,
      pathBenchmarks =
        ReproductionBenchmarks("/runs/synthetic/benchmarks.jsonl", BenchmarkSha256, 3L),
      upstreamRuns = UpstreamRuns(HadoopRunId, ErRunId),
      fileCount = 3L,
      files = InputFiles
    ),
    spark = ReproductionSparkSettings(4, 2, "true", "/runs/synthetic/checkpoints"),
    outputs = ReproductionOutputs(
      tables = Vector(
        "researchers",
        "works",
        "authored",
        "preserved-mentions",
        "venues",
        "topics",
        "institutions",
        "coauthor-edges",
        "coauthor-edge-support",
        "dropped-self-pairs",
        "researcher-collaboration-stats",
        "researcher-components",
        "components",
        "researcher-communities",
        "communities",
        "cross-community-edges",
        "researcher-bridge-metrics",
        "researcher-coreness",
        "path-queries",
        "path-evidence",
        "path-length-estimates",
        "researcher-temporal-changes",
        "integrity-violations",
        "semantic-summaries"
      ),
      loadManifests = Vector(
        "_reports/load-manifests/dynamodb.json",
        "_reports/load-manifests/neptune.json",
        "_reports/load-manifests/s3.json",
        "_reports/load-manifests/s3-vectors.json"
      ),
      reports = Vector(
        "_reports/run-manifest.json",
        "_reports/summary.json",
        "_reports/input-manifest.txt",
        "_reports/settings.txt",
        "_reports/plans/",
        "_reports/identity-violations/",
        "_reports/input-rejects/"
      )
    ),
    rerun = "Run mainClass with the same arguments and a new --nonce (a run directory is never " +
      "overwritten). Identical inputs, config, and code version give the same inputFingerprint, " +
      "a new runId, and identical table contents apart from provenance.runId."
  )
}
