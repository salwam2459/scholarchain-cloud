package scholarchain.storage.fakes

import java.nio.charset.StandardCharsets

import scala.collection.mutable

import com.typesafe.config.ConfigFactory
import org.scalatest.Tag
import scholarchain.core._
import scholarchain.core.config.VectorIndexNames
import scholarchain.storage.config.{S3Buckets, StorageLoaderSettings}
import scholarchain.storage.objects.ObjectProvenance
import scholarchain.storage.retry.{Jitter, Retrier, RetryPolicy, Sleeper}

/** Tests that need real AWS. Excluded from every `sbt check` run (build.sbt `-l`). */
object RequiresAws extends Tag("scholarchain.tags.RequiresAws")

/** Records requested delays instead of sleeping. */
final class RecordingSleeper extends Sleeper {
  val delays: mutable.Buffer[Long] = mutable.Buffer.empty
  def sleep(millis: Long): Unit = delays += millis
}

/** Always draws the ceiling (deterministic, and the worst case of full jitter). */
object CeilingJitter extends Jitter {
  def draw(ceilingMillis: Long): Long = ceilingMillis
}

object TestSupport {

  /** A complete settings HOCON; `overrides` are appended (later keys win). */
  def settingsHocon(overrides: String = ""): String =
    s"""scholarchain.storage-loader {
       |  settings-version = 1
       |  retry { max-attempts = 3, base-delay-ms = 100, max-delay-ms = 1000 }
       |  s3 {
       |    root-prefix = "scholarchain/test"
       |    single-put-max-bytes = 64
       |    multipart-part-bytes = 16
       |    min-part-bytes = 16
       |    max-parts = 1000
       |    max-object-bytes = 16000
       |    max-key-bytes = 1024
       |    max-metadata-bytes = 2048
       |    max-manifest-bytes = 1000000
       |  }
       |  dynamodb {
       |    tables {
       |      run-ledger = "RunLedger"
       |      entity-link-cache = "EntityLinkCache"
       |      query-session = "QuerySession"
       |      evidence-bundle = "EvidenceBundle"
       |      artifact-registry = "ArtifactRegistry"
       |    }
       |    query-session-ttl-seconds = 3600
       |    max-item-bytes = 20000
       |    max-partition-key-bytes = 2048
       |    max-sort-key-bytes = 1024
       |    batch-write-max-items = 4
       |    batch-write-max-bytes = 80000
       |    ledger-buffer-max-items = 50
       |    query-page-limit = 10
       |    max-manifest-bytes = 1000000
       |  }
       |  neptune {
       |    load-role-arn = "arn:aws:iam::000000000000:role/test-neptune-load"
       |    format = "opencypher"
       |    mode = "AUTO"
       |    fail-on-error = true
       |    parallelism = "MEDIUM"
       |    update-single-cardinality-properties = false
       |    queue-request = true
       |    windows = ["2001-2002", "2003-2004", "2001-2004"]
       |    metrics-window = "2001-2004"
       |    coauthor-support-table = "coauthor-edge-support"
       |    poll-interval-ms = 50
       |    max-polls = 5
       |    errors-per-page = 10
       |    max-rows-per-table = 1000
       |    max-rows-per-file = 3
       |    max-property-value-bytes = 512
       |    max-path-depth = 3
       |    max-result-limit = 25
       |  }
       |  s3vectors {
       |    windows = ["2001-2002", "2003-2004"]
       |    columns { document-type = "summaryKind", subject-id = "subjectId", source-version = "summaryVersion" }
       |    batch-size = 2
       |    max-vectors-per-put = 500
       |    max-request-bytes = 20000
       |    max-get-keys = 100
       |    max-key-bytes = 1024
       |    min-dimension = 1
       |    max-dimension = 4096
       |    max-metadata-bytes = 2048
       |    max-filterable-metadata-bytes = 1024
       |    max-metadata-keys = 50
       |    max-non-filterable-keys = 10
       |    max-list-values = 8
       |    max-value-bytes = 512
       |    max-text-bytes = 4096
       |    max-top-k = 5
       |    max-rows-per-table = 1000
       |    indexes {
       |      researcher-profile-v1 { document-types = ["RESEARCHER_PROFILE"] }
       |      collaboration-community-v1 { document-types = ["COMMUNITY"] }
       |      paper-abstract-v1 { document-types = ["WORK"] }
       |      collaboration-path-v1 { document-types = ["COLLABORATION_PATH"] }
       |      topic-institution-summary-v1 { document-types = ["TOPIC_INSTITUTION_SUMMARY"] }
       |    }
       |  }
       |}
       |scholarchain.storage-loader.s3vectors.indexes {
       |  researcher-profile-v1 = $${vectorIndexDefaults} $${scholarchain.storage-loader.s3vectors.indexes.researcher-profile-v1}
       |  collaboration-community-v1 = $${vectorIndexDefaults} $${scholarchain.storage-loader.s3vectors.indexes.collaboration-community-v1}
       |  paper-abstract-v1 = $${vectorIndexDefaults} $${scholarchain.storage-loader.s3vectors.indexes.paper-abstract-v1}
       |  collaboration-path-v1 = $${vectorIndexDefaults} $${scholarchain.storage-loader.s3vectors.indexes.collaboration-path-v1}
       |  topic-institution-summary-v1 = $${vectorIndexDefaults} $${scholarchain.storage-loader.s3vectors.indexes.topic-institution-summary-v1}
       |}
       |vectorIndexDefaults {
       |  dimension = 4
       |  distance-metric = "cosine"
       |  data-type = "float32"
       |  non-filterable-keys = ["schema", "textKey", "textSha256", "modelVersion", "runId", "snapshot", "sourceKey", "sourceVersion", "chunkId"]
       |}
       |$overrides
       |""".stripMargin

  /** Core's physical vector index names for the test environment (`storage.vector-indexes`). */
  val indexNames: VectorIndexNames = VectorIndexNames(
    researcherProfile = "test-researcher-profile-v1",
    collaborationCommunity = "test-collaboration-community-v1",
    paperAbstract = "test-paper-abstract-v1",
    collaborationPath = "test-collaboration-path-v1",
    topicInstitutionSummary = "test-topic-institution-summary-v1"
  )

  def settings(
      overrides: String = "",
      names: VectorIndexNames = indexNames
  ): StorageLoaderSettings =
    StorageLoaderSettings
      .fromConfig(ConfigFactory.parseString(settingsHocon(overrides)).resolve(), names)
      .fold(e => throw new IllegalStateException(e.mkString("; ")), identity)

  val buckets: S3Buckets = S3Buckets(raw = "test-raw-bucket", curated = "test-curated-bucket")

  def retrier(policy: RetryPolicy, sleeper: RecordingSleeper = new RecordingSleeper): Retrier =
    new Retrier(policy, sleeper, CeilingJitter)

  def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)

  def sha(b: Array[Byte]): String = "sha256:" + Sha256.hex(b)

  val RunIdValue: String =
    RunId
      .of(
        "spark.collaboration-pipeline",
        "codev1",
        Sha256.contentHash("in"),
        Sha256.contentHash("cfg"),
        "0123456789abcdef0123456789abcdef"
      )
      .fold(e => throw new IllegalStateException(e), identity)

  val provenance: ObjectProvenance = ObjectProvenance(
    SourceType.ScholarChain,
    "run:v1:upstream",
    "authored/window=2001-2002/part-00000.parquet",
    "synthetic-2026-11-01",
    RunIdValue,
    "spark.collaboration-pipeline",
    "spark-load-manifest-v1",
    Some("er-v1+identity-v1")
  )
}

/**
 * A synthetic Spark run directory in exactly the layout Spark job 11 writes: table files, the `s3`
 * load manifest, the run manifest, and the reproduction manifest. Every hash is real, so core's
 * validators accept it unless a test tampers with it.
 */
object SparkRunFixture {
  val Stage = "spark.collaboration-pipeline"
  val CodeVersion = "0123456789abcdef0123456789abcdef01234567"
  val Snapshot = "synthetic-2026-11-01"
  val Nonce = "0123456789abcdef0123456789abcdef"
  val InputDigest: String = Sha256.contentHash("synthetic input manifest")
  val ConfigDigest: String = Sha256.contentHash("synthetic settings")
  val Fingerprint: String =
    RunFingerprint
      .of(Stage, CodeVersion, InputDigest, ConfigDigest)
      .fold(e => throw new IllegalStateException(e), identity)
  val RunIdValue: String = RunId
    .fromFingerprint(Fingerprint, Nonce)
    .fold(e => throw new IllegalStateException(e), identity)
  val UpstreamRunId: String =
    RunId
      .of("hadoop.export", "c1", Sha256.contentHash("h"), Sha256.contentHash("hc"), Nonce)
      .fold(e => throw new IllegalStateException(e), identity)

  /** Table name -> (window -> file bodies). The bodies stand in for Parquet bytes. */
  val Tables: Vector[(String, Vector[(String, String)])] = Vector(
    "authored" -> Vector(
      "2001-2002" -> "authored rows 2001-2002",
      "2003-2004" -> "authored rows 2003-2004 with a body longer than the single put bound of 64 bytes ......"
    ),
    "coauthor-edges" -> Vector("2001-2002" -> "coauthor edge rows")
  )

  def filePath(table: String, window: String, i: Int): String =
    s"$table/window=$window/part-0000$i-00000000-0000-0000-0000-000000000000.c000.snappy.parquet"

  final case class Built(
      files: Map[String, Array[Byte]],
      manifest: S3LoadManifest,
      runManifest: RunManifest
  ) {
    def directory(): InMemoryRunDirectory = {
      val m = mutable.LinkedHashMap.empty[String, Array[Byte]]
      files.foreach { case (k, v) => m(k) = v.clone() }
      m(LoadManifest.relativePath(LoadTarget.S3)) =
        TestSupport.utf8(upickle.default.write[LoadManifest](manifest, indent = 2))
      m(manifest.runManifest) = TestSupport.utf8(Wire.encode(runManifest) + "\n")
      m(manifest.reproductionManifest) =
        TestSupport.utf8("{\"schemaVersion\": \"spark-reproduction-manifest-v1\"}\n")
      new InMemoryRunDirectory(m)
    }
  }

  def build(): Built = {
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    val tables = Tables.map { case (table, parts) =>
      val exportFiles = parts.zipWithIndex
        .map { case ((window, body), i) =>
          val bytes = TestSupport.utf8(body)
          val p = filePath(table, window, i)
          files(p) = bytes
          ExportFile(p, bytes.length.toLong, TestSupport.sha(bytes))
        }
        .sortBy(_.path)
      val rowsByWindow =
        parts.map(_._1).groupBy(identity).map { case (w, ws) => w -> ws.size.toLong * 2 }
      S3ObjectMapping(
        ExportTable(
          table = table,
          path = table,
          format = "parquet",
          partitionColumn = "window",
          keyColumns = Vector("id"),
          uniqueKey = true,
          rows = rowsByWindow.values.sum,
          rowsByWindow = rowsByWindow,
          duplicateKeys = 0,
          columns = Vector(ExportColumn("id", "string"), ExportColumn("window", "string")),
          fileCount = exportFiles.size.toLong,
          bytes = exportFiles.map(_.bytes).sum,
          checksum = ExportTable.checksumOf(exportFiles),
          files = exportFiles
        )
      )
    }
    val manifest = S3LoadManifest(
      schemaVersion = "spark-load-manifest-v1",
      runId = RunIdValue,
      snapshot = Snapshot,
      stage = Stage,
      codeVersion = CodeVersion,
      windows = Vector("2001-2002", "2003-2004"),
      runDirectory =
        "the directory that holds this _reports folder; table paths are relative to it",
      runManifest = "_reports/run-manifest.json",
      reproductionManifest = "_reports/reproduction-manifest.json",
      note = "Every table of the run, copied as is.",
      objects = tables
    )
    val runManifest = RunManifest(
      SchemaVersions.RunManifest.current,
      RunIdValue,
      Nonce,
      Fingerprint,
      Stage,
      CodeVersion,
      InputDigest,
      ConfigDigest,
      "2026-11-01T00:00:00Z",
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        UpstreamRunId,
        Snapshot,
        RunIdValue,
        Stage,
        Some("er-v1+identity-v1"),
        Vector(UpstreamRunId)
      )
    )
    Built(files.toMap, manifest, runManifest)
  }
}
