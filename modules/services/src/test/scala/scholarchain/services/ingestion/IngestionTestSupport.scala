package scholarchain.services.ingestion

import java.io.{ByteArrayInputStream, InputStream}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.collection.mutable

import scholarchain.core._
import scholarchain.rag.EmbeddingSettings
import scholarchain.rag.embedding.LocalHashingEmbedder
import scholarchain.storage.bedrock.TitanModelBinding
import scholarchain.storage.config.BedrockLimits
import scholarchain.storage.metrics.Ticker
import scholarchain.storage.ports._

/**
 * A synthetic Spark run directory around real rows of run 9f597a61 (window 2020-2026): the
 * semantic-summary and label tables as JSON Lines copies, the `s3-vectors` and `s3` load manifests
 * (v2), the run manifest, and the reproduction manifest, every hash real.
 */
object SparkRunFixture {
  val Dir = "scholarchain/services/fixtures/spark-run-9f597a61-2020-2026"
  val Window = "2020-2026"
  val Stage = "spark.collaboration-pipeline"
  val CodeVersion = "0123456789abcdef0123456789abcdef01234567"
  val Snapshot = "dblp-2026-11-05"
  val Nonce = "0123456789abcdef0123456789abcdef"
  private def ok[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalStateException(m), identity)
  val Fingerprint: String =
    ok(RunFingerprint.of(Stage, CodeVersion, Sha256.contentHash("in"), Sha256.contentHash("cfg")))
  val RunIdValue: String = ok(RunId.fromFingerprint(Fingerprint, Nonce))
  val UpstreamRunId: String =
    ok(RunId.of("hadoop.export", "c1", Sha256.contentHash("h"), Sha256.contentHash("hc"), Nonce))

  def resource(name: String): Array[Byte] = {
    val in = Option(getClass.getClassLoader.getResourceAsStream(s"$Dir/$name"))
      .getOrElse(throw new IllegalStateException(s"missing test resource $Dir/$name"))
    try in.readAllBytes()
    finally in.close()
  }

  def lines(name: String): Vector[String] =
    new String(resource(name), StandardCharsets.UTF_8).split("\n").toVector.filter(_.nonEmpty)

  private val FactsType =
    "array<struct<name:string,value:string,untrustedText:boolean,evidence:array<struct<table:string,window:string,key:string,column:string,value:string>>>>"

  /** (table, file, key column, columns) */
  private val Tables: Vector[(String, String, String, Vector[ExportColumn])] = Vector(
    (
      "semantic-summaries",
      "semantic-summaries.jsonl",
      "summaryId",
      Vector(
        ExportColumn("summaryId", "string"),
        ExportColumn("summaryKind", "string"),
        ExportColumn("subjectId", "string"),
        ExportColumn("summaryVersion", "string"),
        ExportColumn("facts", FactsType),
        ExportColumn("factCount", "int"),
        ExportColumn("untrustedFactCount", "int"),
        ExportColumn("window", "string")
      )
    ),
    (
      "researchers",
      "researchers.jsonl",
      "researcherId",
      Vector(
        ExportColumn("researcherId", "string"),
        ExportColumn("displayName", "string"),
        ExportColumn("window", "string")
      )
    ),
    (
      "works",
      "works.jsonl",
      "workId",
      Vector(
        ExportColumn("workId", "string"),
        ExportColumn("title", "string"),
        ExportColumn("venueId", "string"),
        ExportColumn("year", "int"),
        ExportColumn("window", "string")
      )
    ),
    (
      "venues",
      "venues.jsonl",
      "venueId",
      Vector(
        ExportColumn("venueId", "string"),
        ExportColumn("name", "string"),
        ExportColumn("window", "string")
      )
    )
  )

  /** Writes the run under `root` (which must exist) and returns `root`. */
  def write(root: Path, summaryFilter: String => Boolean = _ => true): Path = {
    def put(rel: String, bytes: Array[Byte]): Unit = {
      val p = root.resolve(rel)
      Files.createDirectories(p.getParent)
      Files.write(p, bytes)
    }
    def sha(b: Array[Byte]) = "sha256:" + Sha256.hex(b)
    val tables = Tables.map { case (name, file, key, columns) =>
      val kept =
        if (name == "semantic-summaries") lines(file).filter(summaryFilter) else lines(file)
      val body = kept.map(_ + "\n").mkString.getBytes(StandardCharsets.UTF_8)
      val jsonPath = s"jsonl/$name/window=$Window/part-00000-fixture-c000.json"
      put(jsonPath, body)
      val parquetBody = s"$name parquet bytes".getBytes(StandardCharsets.UTF_8)
      val parquetPath = s"$name/window=$Window/part-00000-fixture.c000.snappy.parquet"
      put(parquetPath, parquetBody)
      val parquet = Vector(ExportFile(parquetPath, parquetBody.length.toLong, sha(parquetBody)))
      val n = kept.size.toLong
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
    def header[A](
        f: (
            String,
            String,
            String,
            String,
            String,
            Vector[String],
            String,
            String,
            String,
            String
        ) => A
    ): A =
      f(
        SchemaVersions.LoadManifestV2,
        RunIdValue,
        Snapshot,
        Stage,
        CodeVersion,
        Vector(Window),
        "the directory that holds this _reports folder; table paths are relative to it",
        "_reports/run-manifest.json",
        "_reports/reproduction-manifest.json",
        "synthetic fixture manifest"
      )
    val vectors: LoadManifest = header(
      S3VectorsLoadManifest(
        _,
        _,
        _,
        _,
        _,
        _,
        _,
        _,
        _,
        _,
        Vector(
          VectorMapping(
            tables(0),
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
    )
    val objects: LoadManifest = header(
      S3LoadManifest(_, _, _, _, _, _, _, _, _, _, tables.drop(1).map(S3ObjectMapping(_)))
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
      Sha256.contentHash("in"),
      Sha256.contentHash("cfg"),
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

  /** Researcher display names of the label fixture (they appear in rendered texts). */
  def displayNames: Vector[String] =
    lines("researchers.jsonl").map(l => ujson.read(l)("displayName").str)
}

/** Physical index names of the test environment. */
object TestIndexes {
  val Names: Map[String, String] = Map(
    "researcher-profile-v1" -> "test-researcher-profile",
    "collaboration-community-v1" -> "test-collaboration-community",
    "paper-abstract-v1" -> "test-paper-abstract",
    "collaboration-path-v1" -> "test-collaboration-path",
    "topic-institution-summary-v1" -> "test-topic-institution-summary"
  )
}

/** A test environment: a temporary run directory and a config file built on the example. */
final class TestEnv(extraConfig: String = "", summaryFilter: String => Boolean = _ => true) {
  val root: Path = Files.createTempDirectory("scholarchain-services-ingestion")
  val runDir: Path =
    SparkRunFixture.write(Files.createDirectories(root.resolve("run")), summaryFilter)
  val configFile: Path = root.resolve("deployment.conf")

  val hocon: String =
    s"""include classpath("scholarchain/services/embedding-ingestion-example.conf")
       |scholarchain {
       |  environment = "test"
       |  storage {
       |    raw-bucket = "test-raw-bucket"
       |    curated-bucket = "test-curated-bucket"
       |    dynamodb-table-prefix = "test-"
       |    vector-bucket = "test-vector-bucket"
       |    vector-indexes {
       |${TestIndexes.Names.map { case (l, p) => s"""      $l = "$p"""" }.mkString("\n")}
       |    }
       |  }
       |  models.embedding-model-id = "${LocalHashingEmbedder.ModelId}"
       |  storage-loader.s3.root-prefix = "scholarchain/test"
       |  rag.embedding.provider = "local-hashing"
       |  rag.embedding.credentials-profile = "default-chain"
       |  ingestion.run-directory = "${runDir.toString.replace("\\", "/")}"
       |}
       |$extraConfig
       |""".stripMargin
  Files.write(configFile, hocon.getBytes(StandardCharsets.UTF_8))

  val env: Map[String, String] = Map("SCHOLARCHAIN_CONFIG_FILE" -> configFile.toString)

  def app(backends: IngestionBackends, out: mutable.Buffer[String]): IngestionApp =
    new IngestionApp(env, backends, line => { out += line; () }, Ticker.system)

  def run(backends: IngestionBackends, args: String*): (Int, Vector[String]) = {
    val out = mutable.ArrayBuffer.empty[String]
    val code = app(backends, out).run(args.toVector)
    (code, out.toVector)
  }
}

object Output {

  /** The key=value pairs of the DONE line (the last line). */
  def done(lines: Vector[String]): Map[String, String] = {
    val last = lines.last
    assert(last.startsWith("DONE "), s"last line is not a DONE line: $last")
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
}

/** Backends that must never be used: every call is counted and refused. */
final class ForbiddenBackends extends IngestionBackends {
  val calls = mutable.ArrayBuffer.empty[String]
  private def no(what: String): Nothing = {
    calls += what
    throw new IllegalStateException(s"$what must not be constructed")
  }
  def embedding(s: EmbeddingSettings, b: TitanModelBinding, l: BedrockLimits) = no("embedding")
  def objectStore(region: String): ObjectStore = no("objectStore")
  def vectors(region: String, vectorBucket: String): VectorBackend = no("vectors")
  def items(region: String): ItemStore = no("items")
}

/** In-process backends: the local-hashing embedder, and in-memory S3, S3 Vectors, and DynamoDB. */
final class MemoryBackends(indexSpecs: Vector[VectorIndexSpec]) extends IngestionBackends {
  val objects = new MemObjects
  val vectors = new MemVectors(indexSpecs)
  val items = new MemItems
  val calls = mutable.ArrayBuffer.empty[String]
  def embedding(s: EmbeddingSettings, b: TitanModelBinding, l: BedrockLimits) = {
    calls += "embedding"
    LocalHashingEmbedder.fromSettings(s).left.map(Vector(_))
  }
  def objectStore(region: String): ObjectStore = { calls += "objectStore"; objects }
  def vectors(region: String, vectorBucket: String): VectorBackend = {
    calls += "vectors"; VectorBackend(vectors, vectors, vectors)
  }
  def items(region: String): ItemStore = { calls += "items"; items }
}

object MemoryBackends {

  /** The five test indexes as the example configuration defines them (Terraform's job in AWS). */
  def specs: Vector[VectorIndexSpec] =
    TestIndexes.Names.values.toVector.sorted.map(n =>
      VectorIndexSpec(
        n,
        1024,
        DistanceMetric.Cosine,
        VectorDataType.Float32,
        Set(
          "schema",
          "textKey",
          "textSha256",
          "modelVersion",
          "runId",
          "snapshot",
          "sourceKey",
          "sourceVersion",
          "chunkId"
        )
      )
    )
}

/** Create-only object store (S3 semantics of the port). */
final class MemObjects extends ObjectStore {
  final case class Obj(body: Array[Byte], metadata: Map[String, String])
  val objects = mutable.LinkedHashMap.empty[ObjectLocation, Obj]
  def head(location: ObjectLocation): Either[StorageError, Option[ObjectHead]] = synchronized {
    Right(objects.get(location).map(o => ObjectHead(location, o.body.length.toLong, o.metadata)))
  }
  def putIfAbsent(
      location: ObjectLocation,
      body: Array[Byte],
      sha256: String,
      metadata: Map[String, String]
  ): Either[StorageError, Unit] = synchronized {
    if ("sha256:" + Sha256.hex(body) != sha256)
      Left(StorageError.Integrity("PutObject", "BadDigest"))
    else if (objects.contains(location)) Left(StorageError.PreconditionFailed("PutObject", "412"))
    else {
      objects(location) = Obj(body.clone(), metadata.map { case (k, v) => k.toLowerCase -> v })
      Right(())
    }
  }
  private def unsupported = Left(StorageError.Permanent("Multipart", "not used by these tests"))
  def createMultipartUpload(l: ObjectLocation, m: Map[String, String]) = unsupported
  def uploadPart(u: MultipartUpload, n: Int, b: Array[Byte], s: String) = unsupported
  def completeMultipartUploadIfAbsent(u: MultipartUpload, p: Vector[UploadedPart]) = unsupported
  def abortMultipartUpload(u: MultipartUpload) = unsupported
  def read(location: ObjectLocation, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
    synchronized {
      objects.get(location) match {
        case Some(o) if o.body.length > maxBytes =>
          Left(StorageError.Permanent("GetObject", "too large"))
        case other => Right(other.map(_.body.clone()))
      }
    }
  def openStream(location: ObjectLocation): Either[StorageError, InputStream] = synchronized {
    objects.get(location) match {
      case Some(o) => Right(new ByteArrayInputStream(o.body.clone()))
      case None    => Left(StorageError.NotFound("GetObject", location.toString))
    }
  }
  def texts: Vector[(ObjectLocation, String)] = synchronized {
    objects.toVector.collect {
      case (l, o) if l.key.contains("/semantic-context/") =>
        l -> new String(o.body, StandardCharsets.UTF_8)
    }
  }
  def replace(location: ObjectLocation, body: Array[Byte]): Unit = synchronized {
    objects(location) = objects(location).copy(body = body)
  }
}

/** An exact in-memory S3 Vectors bucket (store, catalog, and cosine search with filters). */
final class MemVectors(specs: Vector[VectorIndexSpec])
    extends VectorStore
    with VectorIndexCatalog
    with VectorSearchExecutor {
  val data = mutable.LinkedHashMap.empty[String, mutable.LinkedHashMap[String, StoredVector]]
  specs.foreach(s => data(s.name) = mutable.LinkedHashMap.empty)
  var puts = 0
  def count: Int = synchronized(data.values.map(_.size).sum)

  def describe(indexName: String): Either[StorageError, Option[VectorIndexSpec]] =
    Right(specs.find(_.name == indexName))

  def get(indexName: String, keys: Vector[String]): Either[StorageError, Vector[ExistingVector]] =
    synchronized {
      data.get(indexName) match {
        case None => Left(StorageError.NotFound("GetVectors", indexName))
        case Some(vs) =>
          Right(keys.flatMap(k => vs.get(k).map(v => ExistingVector(v.key, v.metadata))))
      }
    }

  def put(indexName: String, vectors: Vector[StoredVector]): Either[StorageError, Unit] =
    synchronized {
      puts += 1
      data.get(indexName) match {
        case None     => Left(StorageError.NotFound("PutVectors", indexName))
        case Some(vs) => vectors.foreach(v => vs(v.key) = v); Right(())
      }
    }

  def search(
      indexName: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[ujson.Obj]
  ): Either[StorageError, Vector[RawVectorHit]] = synchronized {
    data.get(indexName) match {
      case None => Left(StorageError.NotFound("QueryVectors", indexName))
      case Some(vs) =>
        Right(
          vs.values.toVector
            .filter(v => filter.forall(f => MemVectors.matches(f, v.metadata)))
            .map(v =>
              RawVectorHit(v.key, Some(1.0 - MemVectors.cosine(vector, v.data)), v.metadata)
            )
            .sortBy(h => (h.distance.get, h.key))
            .take(topK)
        )
    }
  }
}

object MemVectors {
  def cosine(a: Vector[Float], b: Vector[Float]): Double = {
    val dot = a.zip(b).map { case (x, y) => x.toDouble * y }.sum
    def n(v: Vector[Float]) = math.sqrt(v.map(x => x.toDouble * x).sum)
    dot / (n(a) * n(b))
  }

  def matches(f: ujson.Value, m: Map[String, MetadataValue]): Boolean = f match {
    case ujson.Obj(fs) if fs.contains("$and") => fs("$and").arr.forall(matches(_, m))
    case ujson.Obj(fs) =>
      fs.forall { case (key, cond) =>
        cond.obj.forall {
          case ("$eq", ujson.Str(s)) => m.get(key).contains(MetadataValue.Str(s))
          case ("$in", ujson.Arr(items)) =>
            val wanted = items.collect { case ujson.Str(s) => s }.toSet
            m.get(key) match {
              case Some(MetadataValue.Str(s))      => wanted.contains(s)
              case Some(MetadataValue.StrList(vs)) => vs.exists(wanted.contains)
              case _                               => false
            }
          case ("$gte", ujson.Num(n)) =>
            m.get(key).exists { case MetadataValue.Num(x) => x >= n; case _ => false }
          case ("$lte", ujson.Num(n)) =>
            m.get(key).exists { case MetadataValue.Num(x) => x <= n; case _ => false }
          case _ => false
        }
      }
    case _ => false
  }
}

/** An in-memory DynamoDB with what the RunLedger uses (BatchWriteItem). */
final class MemItems extends ItemStore {
  val written = mutable.ArrayBuffer.empty[(String, Item)]
  private def no = Left(StorageError.Permanent("ItemStore", "not used by these tests"))
  def get(table: String, key: ItemKey): Either[StorageError, Option[Item]] = no
  def putIf(table: String, item: Item, condition: Condition): Either[StorageError, Unit] = no
  def updateIf(
      table: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit] = no
  def batchPut(table: String, items: Vector[Item]): Either[StorageError, Vector[Item]] =
    synchronized { written ++= items.map(table -> _); Right(Vector.empty) }
  def query(
      table: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage] = no
}
