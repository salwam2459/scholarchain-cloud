package scholarchain.tests.embedding

import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.collection.mutable

import com.typesafe.config.{Config, ConfigFactory}
import scholarchain.storage.config.{
  EmbeddingIngestionSettings,
  EmbeddingQueueSettings,
  StorageLoaderSettings
}
import scholarchain.storage.embedding.{EmbeddingQueue, EmbeddingQueuePorts, EmbeddingRunSummary}
import scholarchain.storage.metrics.Ticker
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{Retrier, RetryPolicy}
import scholarchain.storage.vectors.VectorMetadataSchema
import scholarchain.tests.storage.*

/**
 * Settings, fakes, and a harness for the Phase 8 embedding and S3 Vectors suites (owner:
 * test-engineer). Everything is synthetic and in process: no network, no AWS, no Docker.
 *
 * The settings HOCON is written here for these suites (not copied from any module's tests), and the
 * fakes are written from the port contracts only, so a defect in a module's own fakes cannot hide a
 * defect in the code under test. The storage fakes of the Phase 7 suites
 * (`scholarchain.tests.storage`) are reused because they are themselves independent of the modules.
 */
object EmbeddingKit {

  val Window: String = StorageKit.Window
  val ModelV1 = "emb-test-model|v1"
  val ModelV2 = "emb-test-model|v2"

  /** The document types rag renders, per logical index (Phase 8 decision: INSTITUTION only). */
  val RagDocTypes: Map[String, String] = Map(
    "researcher-profile-v1" -> "RESEARCHER_PROFILE",
    "collaboration-community-v1" -> "COMMUNITY",
    "paper-abstract-v1" -> "WORK",
    "collaboration-path-v1" -> "COLLABORATION_PATH",
    "topic-institution-summary-v1" -> "INSTITUTION"
  )

  private def indexBlock(logical: String, dimension: Int, docTypes: Vector[String]): String = {
    val nonFilterable =
      VectorMetadataSchema.NonFilterableKeys.toVector.sorted.map(k => s"\"$k\"").mkString(", ")
    val types = docTypes.map(t => s"\"$t\"").mkString(", ")
    s"""      $logical { dimension = $dimension, distance-metric = "cosine", data-type = "float32",
       |        non-filterable-keys = [$nonFilterable], document-types = [$types] }""".stripMargin
  }

  /**
   * The complete storage-loader HOCON of these suites, with the embedding-queue and bedrock
   * sections. `routing` overrides the document types of an index; `extra` is appended (HOCON: later
   * keys win).
   */
  def storageHocon(
      dimension: Int,
      extra: String = "",
      routing: Map[String, Vector[String]] = Map.empty
  ): String = {
    val blocks = RagDocTypes.keys.toVector.sorted
      .map(l => indexBlock(l, dimension, routing.getOrElse(l, Vector(RagDocTypes(l)))))
      .mkString("\n")
    s"""scholarchain.storage-loader {
       |  settings-version = 1
       |  retry { max-attempts = 3, base-delay-ms = 10, max-delay-ms = 25 }
       |  s3 {
       |    root-prefix = "emb/test"
       |    single-put-max-bytes = 65536
       |    multipart-part-bytes = 65536
       |    min-part-bytes = 65536
       |    max-parts = 100
       |    max-object-bytes = 6553600
       |    max-key-bytes = 1024
       |    max-metadata-bytes = 2048
       |    max-manifest-bytes = 1000000
       |  }
       |  dynamodb {
       |    tables {
       |      run-ledger = "emb-RunLedger"
       |      entity-link-cache = "emb-EntityLinkCache"
       |      query-session = "emb-QuerySession"
       |      evidence-bundle = "emb-EvidenceBundle"
       |      artifact-registry = "emb-ArtifactRegistry"
       |    }
       |    query-session-ttl-seconds = 7200
       |    max-item-bytes = 20000
       |    max-partition-key-bytes = 2048
       |    max-sort-key-bytes = 1024
       |    batch-write-max-items = 3
       |    batch-write-max-bytes = 60000
       |    ledger-buffer-max-items = 40
       |    query-page-limit = 10
       |    max-manifest-bytes = 1000000
       |  }
       |  neptune {
       |    load-role-arn = "arn:aws:iam::000000000000:role/emb-neptune-load"
       |    format = "opencypher"
       |    mode = "AUTO"
       |    fail-on-error = true
       |    parallelism = "LOW"
       |    update-single-cardinality-properties = false
       |    queue-request = true
       |    windows = ["$Window"]
       |    metrics-window = "$Window"
       |    coauthor-support-table = "coauthor-edge-support"
       |    poll-interval-ms = 0
       |    max-polls = 3
       |    errors-per-page = 4
       |    max-rows-per-table = 100
       |    max-rows-per-file = 2
       |    max-property-value-bytes = 256
       |    max-path-depth = 3
       |    max-result-limit = 20
       |  }
       |  s3vectors {
       |    windows = ["$Window"]
       |    columns { document-type = "summaryKind", subject-id = "subjectId", source-version = "summaryVersion" }
       |    batch-size = 2
       |    max-vectors-per-put = 500
       |    max-request-bytes = 400000
       |    max-get-keys = 100
       |    max-key-bytes = 1024
       |    min-dimension = 1
       |    max-dimension = 4096
       |    max-metadata-bytes = 40960
       |    max-filterable-metadata-bytes = 2048
       |    max-metadata-keys = 50
       |    max-non-filterable-keys = 10
       |    max-list-values = 8
       |    max-value-bytes = 1024
       |    max-text-bytes = 32768
       |    max-top-k = 10
       |    max-rows-per-table = 1000
       |    indexes {
       |$blocks
       |    }
       |  }
       |  embedding-queue {
       |    max-items-per-run = 1000
       |    embed-batch-size = 2
       |    concurrency = 1
       |    time-budget-seconds = 3600
       |    summary-max-records = 50
       |    selection {
       |      windows = ["$Window"]
       |      seed = "emb-seed-v1"
       |      max-items = 1000
       |      per-index-max-items {
       |        researcher-profile-v1 = 100
       |        collaboration-community-v1 = 100
       |        paper-abstract-v1 = 100
       |        collaboration-path-v1 = 100
       |        topic-institution-summary-v1 = 100
       |      }
       |    }
       |  }
       |  bedrock {
       |    max-input-chars = 50000
       |    allowed-dimensions = [$dimension]
       |    api-call-timeout-ms = 1000
       |    api-call-attempt-timeout-ms = 500
       |    retry { max-attempts = 3, base-delay-ms = 1, max-delay-ms = 2 }
       |  }
       |}
       |$extra
       |""".stripMargin
  }

  /** Loaded storage and embedding-queue settings of one test environment. */
  final case class Env(
      dimension: Int,
      config: Config,
      storage: StorageLoaderSettings,
      ingestion: EmbeddingIngestionSettings
  )

  def loadEnv(
      dimension: Int = 3,
      extra: String = "",
      routing: Map[String, Vector[String]] = Map.empty
  ): Either[Vector[String], Env] = {
    val c = ConfigFactory.parseString(storageHocon(dimension, extra, routing)).resolve()
    for {
      s <- StorageLoaderSettings.fromConfig(c, StorageKit.vectorIndexNames())
      q <- EmbeddingQueueSettings.fromConfig(c, s)
    } yield Env(dimension, c, s, q)
  }

  def env(dimension: Int = 3, extra: String = ""): Env =
    loadEnv(dimension, extra).fold(e => throw new IllegalStateException(e.mkString("\n")), identity)

  def utf8(s: String): Array[Byte] = s.getBytes(StandardCharsets.UTF_8)
  def text(b: Array[Byte]): String = new String(b, StandardCharsets.UTF_8)

  /** SHA-256 written here (not core's), `sha256:<hex>`. */
  def sha(b: Array[Byte]): String =
    "sha256:" + MessageDigest.getInstance("SHA-256").digest(b).map(x => f"${x & 0xff}%02x").mkString

  /** The storage metadata size estimate, written from its documented rule, not from the code. */
  def metadataBytes(m: Map[String, MetadataValue], keys: Set[String]): Int =
    m.toVector.collect {
      case (k, v) if keys.contains(k) =>
        utf8(k).length + (v match {
          case MetadataValue.Str(s)      => utf8(s).length
          case MetadataValue.Num(_)      => 8
          case MetadataValue.Bool(_)     => 1
          case MetadataValue.StrList(vs) => vs.map(utf8(_).length).sum
        })
    }.sum

  def str(m: Map[String, MetadataValue], k: String): String = m.get(k) match {
    case Some(MetadataValue.Str(s)) => s
    case other                      => throw new AssertionError(s"metadata $k is $other")
  }

  def list(m: Map[String, MetadataValue], k: String): Vector[String] = m.get(k) match {
    case Some(MetadataValue.StrList(vs)) => vs
    case None                            => Vector.empty
    case other                           => throw new AssertionError(s"metadata $k is $other")
  }
}

/**
 * A deterministic embedding port written for these suites. The vector is derived from the SHA-256
 * of the input (every component positive, so never zero), the reported tokens are the input's
 * whitespace-separated word count. `fail` decides, per call, whether the call fails.
 */
final class ScriptedEmbeddingPort(var modelVersion: String, val dimensions: Int)
    extends EmbeddingPort {
  val inputs: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
  var fail: String => Option[StorageError] = _ => None
  var beforeCall: String => Unit = _ => ()
  var reportedTokens = 0L
  var successes = 0
  var failures = 0

  def calls: Int = synchronized(inputs.size)

  def vectorOf(input: String): Vector[Float] = {
    val h = MessageDigest.getInstance("SHA-256").digest(EmbeddingKit.utf8(input))
    Vector.tabulate(dimensions)(i => ((h(i % h.length) & 0xff) + 1).toFloat / 257f)
  }

  def tokensOf(input: String): Long = input.split("\\s+").count(_.nonEmpty).toLong

  def embed(input: String): Either[StorageError, EmbeddingResult] = {
    beforeCall(input)
    synchronized {
      inputs += input
      fail(input) match {
        case Some(e) => failures += 1; Left(e)
        case None =>
          successes += 1
          val t = tokensOf(input)
          reportedTokens += t
          Right(EmbeddingResult(vectorOf(input), t))
      }
    }
  }
}

/**
 * A text provider written for these suites: renders the `facts` cell of the Phase 7 synthetic
 * summary rows (`fact` strings) to one text per row. The embedding input is a pure function of the
 * text, as the port contract requires.
 */
final class FactTextProvider extends VectorTextProvider {
  var textOf: Map[String, String] = Map.empty
  var refuse: Set[String] = Set.empty
  val prepared: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  def facts(row: VectorSourceRow): Vector[String] = row.content match {
    case CellValue.Items(vs) =>
      vs.collect { case CellValue.Struct(f) =>
        f.values.collect { case CellValue.Text(t) => t }
      }.flatten
    case _ => Vector.empty
  }

  def textFor(row: VectorSourceRow): String =
    textOf.getOrElse(
      row.sourceKey,
      s"${row.documentType} ${row.subjectId}: ${facts(row).mkString("; ")}"
    )

  def prepare(row: VectorSourceRow): Either[String, Vector[PreparedText]] = {
    prepared += row.sourceKey
    if (refuse.contains(row.sourceKey)) Left("refused by the test provider")
    else {
      val t = textFor(row)
      val researchers =
        if (row.documentType == "RESEARCHER_PROFILE") Vector(row.subjectId) else Vector.empty
      Right(
        Vector(
          PreparedText(
            None,
            t,
            "emb-render-v1",
            s"input of: $t",
            FilterAttributes(researchers, Vector.empty, Vector.empty, Vector.empty, Vector("DBLP"))
          )
        )
      )
    }
  }
}

/** A clock the test moves by hand; `step` nanoseconds pass on every reading. */
final class ManualTicker(var step: Long = 0L) extends Ticker {
  var now = 0L
  def advanceMillis(ms: Long): Unit = synchronized(now += ms * 1000000L)
  def nanos(): Long = synchronized { now += step; now }
}

/** Thrown by the crash wrappers: the process "dies" at that point. */
final class SimulatedCrash(where: String) extends RuntimeException(s"simulated crash $where")

/**
 * An object store that applies or refuses writes as the wrapped store does, and can crash the
 * process right after a matching write was applied (`crashAfter`) or right before it
 * (`crashBefore`). Each predicate fires once per configured count.
 */
class CrashingObjectStore(u: ObjectStore) extends ObjectStore {
  var crashAfter: ObjectLocation => Boolean = _ => false
  var crashBefore: ObjectLocation => Boolean = _ => false
  var armed = true

  def head(l: ObjectLocation): Either[StorageError, Option[ObjectHead]] = u.head(l)
  def putIfAbsent(
      l: ObjectLocation,
      b: Array[Byte],
      s: String,
      m: Map[String, String]
  ): Either[StorageError, Unit] = {
    if (armed && crashBefore(l)) { armed = false; throw new SimulatedCrash(s"before PUT $l") }
    val r = u.putIfAbsent(l, b, s, m)
    if (armed && r.isRight && crashAfter(l)) {
      armed = false; throw new SimulatedCrash(s"after PUT $l")
    }
    r
  }
  def createMultipartUpload(l: ObjectLocation, m: Map[String, String]) =
    u.createMultipartUpload(l, m)
  def uploadPart(up: MultipartUpload, n: Int, b: Array[Byte], s: String) =
    u.uploadPart(up, n, b, s)
  def completeMultipartUploadIfAbsent(up: MultipartUpload, ps: Vector[UploadedPart]) =
    u.completeMultipartUploadIfAbsent(up, ps)
  def abortMultipartUpload(up: MultipartUpload) = u.abortMultipartUpload(up)
  def read(l: ObjectLocation, max: Long): Either[StorageError, Option[Array[Byte]]] =
    u.read(l, max)
  def openStream(l: ObjectLocation): Either[StorageError, InputStream] = u.openStream(l)
}

/** A vector store that crashes the process right after its `crashAfterPuts`-th applied put. */
final class CrashingVectorStore(u: VectorStore) extends VectorStore {
  var crashAfterPuts: Int = -1
  private var puts = 0
  def get(i: String, keys: Vector[String]): Either[StorageError, Vector[ExistingVector]] =
    u.get(i, keys)
  def put(i: String, vs: Vector[StoredVector]): Either[StorageError, Unit] = {
    val r = u.put(i, vs)
    if (r.isRight) {
      puts += 1
      if (puts == crashAfterPuts) throw new SimulatedCrash(s"after PutVectors #$puts")
    }
    r
  }
}

/**
 * One environment of fakes behind the embedding queue: a Phase 7 synthetic Spark run whose
 * `semantic-summaries` table holds `summaries`, the independent object, vector, and ledger fakes,
 * the scripted embedding port, and a text provider. Stores survive across [[run]] calls, so a test
 * can run, crash, and rerun against the same state.
 */
final class QueueHarness(
    val env: EmbeddingKit.Env,
    summaries: Vector[ExportRow],
    model: String = EmbeddingKit.ModelV1
) {
  var built: SyntheticRun.Built = build(summaries)
  val objects = new FakeObjectStore
  val vectors = new FakeVectorStore(env.storage.s3vectors.indexes.map(_.spec))
  val ledger = new FakeLedger
  var ledgerPort: LoadLedger = ledger
  val sleeper = new NoSleep
  var port = new ScriptedEmbeddingPort(model, env.dimension)
  var embedding: () => EmbeddingPort = () => port
  var texts: VectorTextProvider = new FactTextProvider
  var objectPort: ObjectStore = objects
  var vectorPort: VectorStore = vectors
  var ticker: ManualTicker = new ManualTicker
  var scanner: () => ExportRowScanner = () => ExportRowScanner.whole(built.rowSource())

  def build(rows: Vector[ExportRow]): SyntheticRun.Built =
    SyntheticRun.build(SyntheticRun.defaultRows + ("semantic-summaries" -> rows))

  def replaceSummaries(rows: Vector[ExportRow]): Unit = built = build(rows)

  def fact: FactTextProvider = texts.asInstanceOf[FactTextProvider]

  def queue(e: EmbeddingKit.Env = env): EmbeddingQueue =
    new EmbeddingQueue(
      EmbeddingQueuePorts(
        vectorPort,
        vectors,
        objectPort,
        scanner(),
        texts,
        embedding(),
        ledgerPort
      ),
      StorageKit.Buckets,
      e.storage,
      e.ingestion,
      new Retrier(e.storage.retry, sleeper, FullJitter),
      new Retrier(e.ingestion.bedrock.retry, sleeper, FullJitter),
      ticker
    )

  def run(e: EmbeddingKit.Env = env): EmbeddingRunSummary = queue(e).run(built.directory())

  def textObjects: Vector[(ObjectLocation, Array[Byte])] =
    objects.objects.toVector.collect {
      case (l, o) if l.key.contains("/semantic-context/") => l -> o.body
    }

  def checkpointObjects: Vector[ObjectLocation] =
    objects.objects.keys.toVector.filter(_.key.contains("/storage.embedding-queue/"))

  /** Every stored vector: physical index, key, components, metadata, sorted. */
  def vectorState: Vector[(String, String, Vector[Float], Map[String, MetadataValue])] =
    vectors.indexes.toVector
      .flatMap { case (i, m) => m.values.map(v => (i, v.key, v.data, v.metadata)) }
      .sortBy(v => (v._1, v._2))

  def textState: Vector[(String, Vector[Byte])] =
    textObjects.map { case (l, b) => (l.toString, b.toVector) }.sortBy(_._1)

  def storedVectors: Vector[StoredVector] = vectors.allStored
}

object QueueHarness {

  /** A Phase 7 synthetic summary row (`fact` struct content). */
  def row(id: String, kind: String, subject: String, fact: String): ExportRow =
    SyntheticRun.summaryRow(id, kind, subject, fact)

  /** `n` researcher profile rows for distinct synthetic researchers. */
  def profiles(n: Int, prefix: String = "summary-p"): Vector[ExportRow] =
    (0 until n).toVector.map { i =>
      val id = scholarchain.core.ResearcherId
        .identity("identity-v1", s"emb-anchor-$prefix-$i")
        .fold(e => throw new IllegalStateException(e), identity)
      row(s"$prefix$i", "RESEARCHER_PROFILE", id, s"profile fact number $i about topic $i")
    }

  def retrier(attempts: Int = 3): Retrier =
    new Retrier(RetryPolicy(attempts, 1L, 2L), new NoSleep, FullJitter)
}
