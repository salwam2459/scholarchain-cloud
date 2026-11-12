package scholarchain.tests.embedding

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable

import scholarchain.core.*
import scholarchain.rag.EmbeddingSettings
import scholarchain.rag.embedding.LocalHashingEmbedder
import scholarchain.services.ingestion.{IngestionApp, IngestionBackends, VectorBackend}
import scholarchain.storage.bedrock.TitanModelBinding
import scholarchain.storage.config.BedrockLimits
import scholarchain.storage.items.Tables
import scholarchain.storage.metrics.Ticker
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.VectorMetadataSchema
import scholarchain.tests.storage.{FakeItemStore, FakeObjectStore, FakeVectorStore}

/**
 * A synthetic Spark run directory for services' ingestion entry point (owner: test-engineer): the
 * `semantic-summaries`, `researchers`, `works`, and `venues` tables as JSON Lines copies (load
 * manifest v2), the run manifest, and the reproduction manifest, every hash real. All rows are
 * synthetic (window 2020-2026, the example configuration's window).
 */
object IngestionRunFixture {
  val Window = "2020-2026"
  val Stage = "spark.collaboration-pipeline"
  val CodeVersion = "fedcba9876543210fedcba9876543210fedcba98"
  val Snapshot = "emb-synthetic-2026-11"
  val Nonce = "00112233445566778899aabbccddeeff"
  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(m), identity)
  val Fingerprint: String =
    ok(
      RunFingerprint.of(
        Stage,
        CodeVersion,
        Sha256.contentHash("emb-in"),
        Sha256.contentHash("emb-cfg")
      )
    )
  val RunIdValue: String = ok(RunId.fromFingerprint(Fingerprint, Nonce))
  val Upstream: String =
    ok(RunId.of("hadoop.export", "c1", Sha256.contentHash("eh"), Sha256.contentHash("ehc"), Nonce))

  def rid(k: String): String = ok(ResearcherId.identity("identity-v1", s"svc-$k"))
  def wid(k: String): String = ok(WorkId.of(WorkIdNamespace.DblpKey, s"conf/svc/$k"))
  val Venue: String = ok(EntityKeyId.of(IdNamespace.Venue, "dblp-venue", "svc-v"))
  val Inst: String = ok(EntityKeyId.of(IdNamespace.Institution, "openalex-institution", "I-svc-1"))
  val Researchers: Vector[(String, String)] = Vector(
    rid("a") -> "Ingrid Solberg",
    rid("b") -> "Tomasz Wielicki",
    rid("c") -> "Amara Nwosu"
  )
  val Works: Vector[(String, String)] = Vector(
    wid("a") -> "Federated learning under label skew",
    wid("b") -> "Lock-free concurrent hash tables",
    wid("c") -> "Photonic interconnects for data centres"
  )
  val Community: String = s"community:$Window:${Researchers(0)._1}"
  val InstitutionName = "Solberg Institute of Applied Physics"

  def displayNames: Vector[String] = Researchers.map(_._2)

  private def ev(table: String, key: String, column: String, value: String): ujson.Obj =
    ujson.Obj(
      "table" -> table,
      "window" -> Window,
      "key" -> key,
      "column" -> column,
      "value" -> value
    )

  private def fact(
      name: String,
      value: String,
      untrusted: Boolean,
      table: String,
      key: String,
      column: String
  ) =
    ujson.Obj(
      "name" -> name,
      "value" -> value,
      "untrustedText" -> untrusted,
      "evidence" -> ujson.Arr(ev(table, key, column, value))
    )

  private def summary(
      id: String,
      kind: String,
      subject: String,
      facts: Vector[ujson.Obj]
  ): ujson.Obj =
    ujson.Obj(
      "summaryId" -> id,
      "summaryKind" -> kind,
      "subjectId" -> subject,
      "summaryVersion" -> "semantic-summary-v1",
      "facts" -> ujson.Arr.from(facts),
      "window" -> Window
    )

  def summaries: Vector[ujson.Obj] = {
    val profiles = Researchers.zip(Works).zipWithIndex.map { case (((r, n), (w, _)), i) =>
      summary(
        s"summary-r$i",
        "RESEARCHER_PROFILE",
        r,
        Vector(
          fact("displayName", n, true, "researchers", r, "displayName"),
          fact(
            "publicationCount",
            s"${10 + i}",
            false,
            "researcher-collaboration-stats",
            r,
            "publicationCount"
          ),
          fact(
            "maximumCoauthorsWorkIds",
            s"[$w]",
            false,
            "researcher-collaboration-stats",
            r,
            "maximumCoauthorsWorkIds"
          )
        )
      )
    }
    val (w0, t0) = Works(0)
    val work = summary(
      "summary-w0",
      "WORK",
      w0,
      Vector(
        fact("title", t0, true, "works", w0, "title"),
        fact("source", "DBLP", false, "works", w0, "source"),
        fact("venueName", "SVC", true, "venues", Venue, "name"),
        fact(
          "author[0].researcherId",
          Researchers(0)._1,
          false,
          "authored",
          s"${Researchers(0)._1}|$w0",
          "researcherId"
        ),
        fact(
          "author[1].researcherId",
          Researchers(1)._1,
          false,
          "authored",
          s"${Researchers(1)._1}|$w0",
          "researcherId"
        )
      )
    )
    val community = summary(
      "summary-c0",
      "COMMUNITY",
      Community,
      Vector(
        fact("communitySize", "2", false, "communities", Community, "communitySize"),
        fact(
          "representativeResearcherId",
          Researchers(0)._1,
          false,
          "communities",
          Community,
          "representativeResearcherId"
        ),
        fact(
          "member[0].researcherId",
          Researchers(1)._1,
          false,
          "researcher-communities",
          Researchers(1)._1,
          "communityId"
        )
      )
    )
    val inst = summary(
      "summary-i0",
      "INSTITUTION",
      Inst,
      Vector(
        fact("name", InstitutionName, true, "institutions", Inst, "name"),
        fact("sourceDataset", "OPENALEX", false, "institutions", Inst, "provenance.sourceDataset")
      )
    )
    profiles ++ Vector(work, community, inst)
  }

  private val FactsType =
    "array<struct<name:string,value:string,untrustedText:boolean,evidence:array<struct<table:string,window:string,key:string,column:string,value:string>>>>"

  private def tables: Vector[(String, String, Vector[ExportColumn], Vector[ujson.Obj])] = Vector(
    (
      "semantic-summaries",
      "summaryId",
      Vector(
        ExportColumn("summaryId", "string"),
        ExportColumn("summaryKind", "string"),
        ExportColumn("subjectId", "string"),
        ExportColumn("summaryVersion", "string"),
        ExportColumn("facts", FactsType),
        ExportColumn("window", "string")
      ),
      summaries
    ),
    (
      "researchers",
      "researcherId",
      Vector(
        ExportColumn("researcherId", "string"),
        ExportColumn("displayName", "string"),
        ExportColumn("window", "string")
      ),
      Researchers.map { case (r, n) =>
        ujson.Obj("researcherId" -> r, "displayName" -> n, "window" -> Window)
      }
    ),
    (
      "works",
      "workId",
      Vector(
        ExportColumn("workId", "string"),
        ExportColumn("title", "string"),
        ExportColumn("venueId", "string"),
        ExportColumn("window", "string")
      ),
      Works.map { case (w, t) =>
        ujson.Obj("workId" -> w, "title" -> t, "venueId" -> Venue, "window" -> Window)
      }
    ),
    (
      "venues",
      "venueId",
      Vector(
        ExportColumn("venueId", "string"),
        ExportColumn("name", "string"),
        ExportColumn("window", "string")
      ),
      Vector(ujson.Obj("venueId" -> Venue, "name" -> "SVC", "window" -> Window))
    )
  )

  /** Writes the run under `root` and returns it. */
  def write(root: Path): Path = {
    def put(rel: String, bytes: Array[Byte]): Unit = {
      val p = root.resolve(rel)
      Files.createDirectories(p.getParent)
      Files.write(p, bytes)
    }
    def sha(b: Array[Byte]) = "sha256:" + Sha256.hex(b)
    val built = tables.map { case (name, key, columns, rows) =>
      val body = rows.map(r => ujson.write(r) + "\n").mkString.getBytes(StandardCharsets.UTF_8)
      val jsonPath = s"jsonl/$name/window=$Window/part-00000-emb-c000.json"
      put(jsonPath, body)
      val parquetBody = s"$name synthetic parquet".getBytes(StandardCharsets.UTF_8)
      val parquetPath = s"$name/window=$Window/part-00000-emb.c000.snappy.parquet"
      put(parquetPath, parquetBody)
      val parquet = Vector(ExportFile(parquetPath, parquetBody.length.toLong, sha(parquetBody)))
      val n = rows.size.toLong
      ExportTable(
        table = name,
        path = name,
        format = "parquet",
        partitionColumn = "window",
        keyColumns = Vector(key),
        uniqueKey = true,
        rows = n,
        rowsByWindow = Map(Window -> n),
        duplicateKeys = 0,
        columns = columns,
        fileCount = 1,
        bytes = parquetBody.length.toLong,
        checksum = ExportTable.checksumOf(parquet),
        files = parquet,
        jsonLines = Some(
          JsonLinesCopy.of(
            s"jsonl/$name",
            n,
            Map(Window -> n),
            Vector(ExportFile(jsonPath, body.length.toLong, sha(body)))
          )
        )
      )
    }
    val h = (
      SchemaVersions.LoadManifestV2,
      RunIdValue,
      Snapshot,
      Stage,
      CodeVersion,
      Vector(Window),
      "the directory that holds this _reports folder; table paths are relative to it",
      "_reports/run-manifest.json",
      "_reports/reproduction-manifest.json",
      "synthetic Phase 8 contract-test manifest"
    )
    val vectors: LoadManifest = S3VectorsLoadManifest(
      h._1,
      h._2,
      h._3,
      h._4,
      h._5,
      h._6,
      h._7,
      h._8,
      h._9,
      h._10,
      Vector(
        VectorMapping(
          built(0),
          "summaryId",
          "facts",
          Vector("summaryKind", "subjectId", "window", "summaryVersion")
        )
      )
    )
    val objects: LoadManifest = S3LoadManifest(
      h._1,
      h._2,
      h._3,
      h._4,
      h._5,
      h._6,
      h._7,
      h._8,
      h._9,
      h._10,
      built.drop(1).map(S3ObjectMapping(_))
    )
    def encoded(m: LoadManifest): Array[Byte] =
      Wire
        .encodeValid[LoadManifest](m)
        .fold(e => throw new IllegalStateException(e.mkString("; ")), identity)
        .getBytes(StandardCharsets.UTF_8)
    put(LoadManifest.relativePath(LoadTarget.S3Vectors), encoded(vectors))
    put(LoadManifest.relativePath(LoadTarget.S3), encoded(objects))
    val runManifest = RunManifest(
      SchemaVersions.RunManifest.current,
      RunIdValue,
      Nonce,
      Fingerprint,
      Stage,
      CodeVersion,
      Sha256.contentHash("emb-in"),
      Sha256.contentHash("emb-cfg"),
      "2026-11-01T00:00:00Z",
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        Upstream,
        Snapshot,
        RunIdValue,
        Stage,
        Some("er-v1+identity-v1"),
        Vector(Upstream)
      )
    )
    put(
      "_reports/run-manifest.json",
      (Wire.encode(runManifest) + "\n").getBytes(StandardCharsets.UTF_8)
    )
    put(
      "_reports/reproduction-manifest.json",
      "{\"schemaVersion\": \"spark-reproduction-manifest-v1\"}\n".getBytes(StandardCharsets.UTF_8)
    )
    root
  }

  val IndexNames: Map[String, String] = Map(
    "researcher-profile-v1" -> "emb-svc-researcher-profile",
    "collaboration-community-v1" -> "emb-svc-collaboration-community",
    "paper-abstract-v1" -> "emb-svc-paper-abstract",
    "collaboration-path-v1" -> "emb-svc-collaboration-path",
    "topic-institution-summary-v1" -> "emb-svc-topic-institution-summary"
  )

  def specs: Vector[VectorIndexSpec] =
    IndexNames.values.toVector.sorted.map(n =>
      VectorIndexSpec(
        n,
        1024,
        DistanceMetric.Cosine,
        VectorDataType.Float32,
        VectorMetadataSchema.NonFilterableKeys
      )
    )
}

/** A temporary run directory and a deployment file that includes services' example. */
final class IngestionEnv(extraConfig: String = "", localModel: Boolean = true) {
  val root: Path = Files.createTempDirectory("scholarchain-emb-contract")
  val runDir: Path = IngestionRunFixture.write(Files.createDirectories(root.resolve("run")))
  val configFile: Path = root.resolve("deployment.conf")
  private val model =
    if (localModel)
      s"""  models.embedding-model-id = "${LocalHashingEmbedder.ModelId}"
         |  rag.embedding.provider = "local-hashing"
         |  rag.embedding.credentials-profile = "default-chain"
         |""".stripMargin
    else ""
  val hocon: String =
    s"""include classpath("scholarchain/services/embedding-ingestion-example.conf")
       |scholarchain {
       |  environment = "test"
       |  storage {
       |    raw-bucket = "emb-svc-raw"
       |    curated-bucket = "emb-svc-curated"
       |    dynamodb-table-prefix = "emb-"
       |    vector-bucket = "emb-svc-vectors"
       |    vector-indexes {
       |${IngestionRunFixture.IndexNames
        .map { case (l, p) => s"""      $l = "$p"""" }
        .mkString("\n")}
       |    }
       |  }
       |$model
       |  storage-loader.s3.root-prefix = "scholarchain/emb-test"
       |  ingestion.run-directory = "${runDir.toString.replace("\\", "/")}"
       |}
       |$extraConfig
       |""".stripMargin
  Files.write(configFile, hocon.getBytes(StandardCharsets.UTF_8))
  val env: Map[String, String] = Map("SCHOLARCHAIN_CONFIG_FILE" -> configFile.toString)

  def run(backends: IngestionBackends, args: String*): (Int, Vector[String]) = {
    val out = mutable.ArrayBuffer.empty[String]
    val code =
      new IngestionApp(env, backends, l => { out += l; () }, Ticker.system).run(args.toVector)
    (code, out.toVector)
  }
}

/** Backends written for these suites: in-memory stores, the local-hashing model; calls recorded. */
final class ContractBackends(forbidden: Boolean = false) extends IngestionBackends {
  val calls: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
  val memObjects = new FakeObjectStore
  val memVectors = new FakeVectorStore(IngestionRunFixture.specs)
  val memItems = new FakeItemStore(Map("emb-RunLedger" -> Tables.RunLedger.keys))
  private def enter(what: String): Unit = {
    calls += what
    if (forbidden) throw new IllegalStateException(s"$what must not be constructed")
  }
  def embedding(
      s: EmbeddingSettings,
      b: TitanModelBinding,
      l: BedrockLimits
  ): Either[Vector[String], EmbeddingPort] = {
    enter("embedding")
    LocalHashingEmbedder.fromSettings(s).left.map(Vector(_))
  }
  def objectStore(region: String): ObjectStore = { enter("objectStore"); memObjects }
  def vectors(region: String, vectorBucket: String): VectorBackend = {
    enter("vectors")
    VectorBackend(memVectors, memVectors, new RagKit.BruteForceSearch(memVectors))
  }
  def items(region: String): ItemStore = { enter("items"); memItems }
}

object Output {

  /** The key=value pairs of the DONE line; the line must be the last one. */
  def done(lines: Vector[String]): Map[String, String] = {
    val last = lines.last
    assert(last.startsWith("DONE "), s"the last line is not a DONE line: $last")
    last
      .drop(5)
      .split(" ")
      .toVector
      .map { kv =>
        val i = kv.indexOf('=')
        kv.take(i) -> kv.drop(i + 1)
      }
      .toMap
  }

  def json(lines: Vector[String], kind: String): ujson.Value =
    lines
      .filter(_.startsWith("{"))
      .map(ujson.read(_))
      .find(_.obj.get("kind").exists(_.str == kind))
      .get

  /** The `EmbeddingRunSummary` JSON line (it has no `kind`). */
  def runSummary(lines: Vector[String]): ujson.Value =
    lines
      .filter(_.startsWith("{"))
      .map(ujson.read(_))
      .find(o => !o.obj.contains("kind") && o.obj.contains("planId"))
      .get
}
