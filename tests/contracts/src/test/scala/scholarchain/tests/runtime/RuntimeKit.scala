package scholarchain.tests.runtime

import java.io.{InputStream, OutputStream}
import java.net.{InetSocketAddress, Socket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.Duration

import scala.collection.mutable

import scholarchain.services.runtime.{ApiBackends, LoaderBackends}
import scholarchain.storage.bedrock.TitanModelBinding
import scholarchain.storage.config.{BedrockLimits, JobRegistrySettings}
import scholarchain.storage.jobs.InMemoryJobRegistry
import scholarchain.storage.ports.*
import scholarchain.tests.storage.FakeObjectStore

/**
 * Shared harness of the Phase 13 runtime suites (owner: test-engineer): the packaged deployment
 * template of the services image (`modules/services/src/universal/conf/scholarchain.conf`, read
 * only), a complete dummy task environment for it, recording fakes of every networked port, and
 * small HTTP helpers (a JDK client and a raw socket for slow or partial requests).
 *
 * The fakes are written here from the port traits, not copied from the services module's own test
 * support, so the suites read each contract a second time. Nothing reaches AWS: every value below
 * is a synthetic placeholder (the API key is a dummy canary, never a credential).
 */
object RuntimeKit {

  /** The packaged template, located from the sbt working directory (root, or a forked suite). */
  val Template: Path = {
    val rel = "modules/services/src/universal/conf/scholarchain.conf"
    Vector(Paths.get(rel), Paths.get("../..", rel))
      .find(p => Files.isRegularFile(p))
      .getOrElse(
        throw new AssertionError(s"template not found from ${Paths.get("").toAbsolutePath}")
      )
      .toAbsolutePath
      .normalize
  }

  lazy val TemplateText: String = Files.readString(Template, StandardCharsets.UTF_8)

  /** Dummy API key canary (an approved local placeholder; at least 32 characters). */
  val ApiKeyValue = "p13-adv-dummy-api-key-canary-0000000000000000"

  val RunIdValue: String = "run:v1:" + ("ab" * 32)
  val OtherRunId: String = "run:v1:" + ("cd" * 32)
  val Window = "2020-2026"

  /** Every variable a services task sets (dummy values; nothing here is contacted). */
  val Env: Map[String, String] = Map(
    "SCHOLARCHAIN_CONFIG_FILE" -> Template.toString,
    "SCHOLARCHAIN_ENVIRONMENT" -> "test",
    "SCHOLARCHAIN_AWS_REGION" -> "us-east-1",
    "SCHOLARCHAIN_RAW_BUCKET" -> "p13-raw-bucket",
    "SCHOLARCHAIN_SAMPLE_BUCKET" -> "p13-raw-bucket",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "p13-curated-bucket",
    "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "https://neptune.p13.invalid:8182",
    "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX" -> "p13-",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "p13-vector-bucket",
    "SCHOLARCHAIN_VECTOR_INDEX_RESEARCHER_PROFILE_V1" -> "researcher-profile-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_COMMUNITY_V1" -> "collaboration-community-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_PAPER_ABSTRACT_V1" -> "paper-abstract-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_PATH_V1" -> "collaboration-path-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_TOPIC_INSTITUTION_SUMMARY_V1" -> "topic-institution-summary-v1",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "p13-dummy-embedding-model",
    "SCHOLARCHAIN_API_KEY" -> ApiKeyValue,
    "SCHOLARCHAIN_API_PORT" -> "0",
    "SCHOLARCHAIN_GRAPH_WINDOW" -> Window,
    "SCHOLARCHAIN_SERVING_RUN_ID" -> RunIdValue,
    "SCHOLARCHAIN_SERVING_SNAPSHOT" -> "p13-snapshot",
    "SCHOLARCHAIN_S3_ROOT_PREFIX" -> "scholarchain/p13",
    "SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN" -> "arn:aws:iam::000000000000:role/p13-dummy-load"
  )

  /** Writes a deployment file that includes the template, then `text`; returns its path. */
  def overlay(text: String): Path = {
    val dir = Files.createTempDirectory("p13-conf")
    val p = dir.resolve("deployment.conf")
    Files.writeString(
      p,
      s"include file(\"${Template.toString.replace('\\', '/')}\")\n$text\n",
      StandardCharsets.UTF_8
    )
    p
  }

  /** Writes `text` as a whole deployment file (no include); returns its path. */
  def standalone(text: String): Path = {
    val p = Files.createTempDirectory("p13-conf").resolve("deployment.conf")
    Files.writeString(p, text, StandardCharsets.UTF_8)
    p
  }

  // ------------------------------------------------------------------ recording fakes

  /** A lenient in-memory item store that records every operation (reads and writes apart). */
  final class RecordingItemStore extends ItemStore {
    val ops: mutable.Buffer[String] = mutable.Buffer.empty
    private val data = mutable.Map.empty[(String, String, String), Item]
    def writes: Vector[String] = synchronized(
      ops.filter(o => o.startsWith("putIf") || o.startsWith("updateIf") || o.startsWith("batch"))
    ).toVector
    private def rec(s: String): Unit = synchronized { ops += s; () }
    def get(table: String, key: ItemKey): Either[StorageError, Option[Item]] = {
      rec(s"get:$table")
      Right(synchronized(data.get((table, key.partitionValue, key.sortValue))))
    }
    def putIf(table: String, item: Item, condition: Condition): Either[StorageError, Unit] = {
      rec(s"putIf:$table")
      Right(())
    }
    def updateIf(
        table: String,
        key: ItemKey,
        set: Map[String, AttributeValue],
        condition: Condition
    ): Either[StorageError, Unit] = { rec(s"updateIf:$table"); Right(()) }
    def batchPut(table: String, items: Vector[Item]): Either[StorageError, Vector[Item]] = {
      rec(s"batchPut:$table"); Right(Vector.empty)
    }
    def query(
        table: String,
        schema: KeySchema,
        partitionValue: String,
        sortPrefix: Option[String],
        limit: Int,
        startAfter: Option[ItemKey]
    ): Either[StorageError, ItemPage] = {
      rec(s"query:$table"); Right(ItemPage(Vector.empty, None))
    }
  }

  /** Object-store operations of [[FakeObjectStore]] that change nothing. */
  val ObjectReads: Set[String] = Set("head", "read", "openStream", "HeadObject", "GetObject")

  /** A bulk loader that refuses every call and records it. */
  final class RecordingBulkLoader extends GraphBulkLoader {
    val ops: mutable.Buffer[String] = mutable.Buffer.empty
    def start(request: BulkLoadRequest): Either[StorageError, String] = {
      ops += "start"; Left(StorageError.Permanent("StartLoaderJob", "not in tests"))
    }
    def status(
        loadId: String,
        includeErrors: Boolean,
        errorsPerPage: Int
    ): Either[StorageError, LoadJobStatus] = {
      ops += "status"; Left(StorageError.Permanent("GetLoaderJobStatus", "not in tests"))
    }
  }

  /** Loader backends that record which networked port was obtained, and every call on it. */
  final class RecordingLoaderBackends(val objectStore: FakeObjectStore = new FakeObjectStore)
      extends LoaderBackends {
    val obtained: mutable.Buffer[String] = mutable.Buffer.empty
    val itemStore = new RecordingItemStore
    val bulk = new RecordingBulkLoader
    def items(region: String): ItemStore = { obtained += "items"; itemStore }
    def objects(region: String): ObjectStore = { obtained += "objects"; objectStore }
    def bulkLoader(endpoint: String, region: String): GraphBulkLoader = {
      obtained += "bulkLoader"; bulk
    }

    /** Every store mutation observed (items, objects, Neptune bulk load). */
    def mutations: Vector[String] =
      itemStore.writes ++
        objectStore.calls.filterNot(ObjectReads.contains).map("objects:" + _).toVector ++
        bulk.ops.map("bulk:" + _).toVector
  }

  /** A graph store with no rows. */
  final class EmptyGraph extends OpenCypherExecutor {
    def execute(query: String, parameters: ujson.Obj): Either[StorageError, ujson.Value] =
      Right(ujson.Obj("results" -> ujson.Arr()))
  }

  /** In-memory API backends; `obtained` names each port built. */
  final class KitApiBackends extends ApiBackends {
    val obtained: mutable.Buffer[String] = mutable.Buffer.empty
    val itemStore = new RecordingItemStore
    def items(region: String, apiCallTimeoutMillis: Long): ItemStore = {
      obtained += "items"; itemStore
    }
    def graph(endpoint: String, region: String, apiCallTimeoutMillis: Long): OpenCypherExecutor = {
      obtained += "graph"; new EmptyGraph
    }
    def objects(region: String): ObjectStore = { obtained += "objects"; new FakeObjectStore }
    def vectorSearch(region: String, vectorBucket: String): VectorSearchExecutor = {
      obtained += "vectorSearch"
      (_: String, _: Vector[Float], _: Int, _: Option[ujson.Obj]) => Right(Vector.empty)
    }
    def titan(
        binding: TitanModelBinding,
        limits: BedrockLimits
    ): Either[Vector[String], EmbeddingPort] = {
      obtained += "titan"
      Right(new EmbeddingPort {
        def modelVersion: String = binding.modelVersion
        def dimensions: Int = binding.dimensions
        def embed(input: String): Either[StorageError, EmbeddingResult] =
          Left(StorageError.Permanent("InvokeModel", "no model in tests"))
      })
    }
    def jobRegistry(settings: JobRegistrySettings, region: String): JobRegistry = {
      obtained += "jobRegistry"
      InMemoryJobRegistry(settings)
    }
  }

  // ------------------------------------------------------------------ HTTP helpers

  private lazy val client: HttpClient =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  /** One request through the JDK client (20 s response timeout). */
  def http(
      port: Int,
      method: String,
      path: String,
      headers: Seq[(String, String)] = Seq.empty,
      body: Option[String] = None
  ): HttpResponse[String] = {
    val b = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .timeout(Duration.ofSeconds(20))
      .method(
        method,
        body.fold(HttpRequest.BodyPublishers.noBody())(s =>
          HttpRequest.BodyPublishers.ofString(s, StandardCharsets.UTF_8)
        )
      )
    headers.foreach { case (k, v) => b.header(k, v) }
    client.send(b.build(), HttpResponse.BodyHandlers.ofString())
  }

  def header(r: HttpResponse[String], name: String): Option[String] =
    Option(r.headers.firstValue(name).orElse(null))

  /** A raw HTTP/1.1 connection, for partial, slow, or hand-built requests. */
  final class RawConnection(port: Int, readTimeoutMillis: Int) extends AutoCloseable {
    val socket = new Socket()
    socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
    socket.setSoTimeout(readTimeoutMillis)
    private val out: OutputStream = socket.getOutputStream
    private val in: InputStream = socket.getInputStream

    def send(text: String): Unit = { out.write(text.getBytes(StandardCharsets.UTF_8)); out.flush() }

    /**
     * Reads until the peer closes or the read timeout passes; Left when nothing was received before
     * the timeout, Right with everything read otherwise.
     */
    def readAll(): Either[String, String] = {
      val buf = new java.io.ByteArrayOutputStream()
      val chunk = new Array[Byte](8192)
      try {
        var n = in.read(chunk)
        while (n >= 0) { buf.write(chunk, 0, n); n = in.read(chunk) }
        Right(buf.toString(StandardCharsets.UTF_8))
      } catch {
        case _: java.net.SocketTimeoutException =>
          if (buf.size() == 0) Left("timed out with nothing received")
          else Right(buf.toString(StandardCharsets.UTF_8))
        case e: java.io.IOException =>
          if (buf.size() == 0) Left(s"closed: ${e.getClass.getSimpleName}")
          else Right(buf.toString(StandardCharsets.UTF_8))
      }
    }

    /**
     * Reads one response: the head up to the blank line, then `Content-Length` body bytes. It does
     * not wait for the peer to close the connection.
     */
    def readResponse(): Either[String, String] = {
      val buf = new java.io.ByteArrayOutputStream()
      def text = buf.toString(StandardCharsets.UTF_8)
      try {
        while (!text.contains("\r\n\r\n")) {
          val b = in.read()
          if (b < 0) return Left(s"closed before the head ended: '$text'")
          buf.write(b)
        }
        val length = "(?im)^content-length:\\s*([0-9]+)".r
          .findFirstMatchIn(text)
          .map(_.group(1).toInt)
          .getOrElse(0)
        (0 until length).foreach { _ =>
          val b = in.read()
          if (b >= 0) buf.write(b)
        }
        Right(text)
      } catch {
        case e: java.io.IOException => Left(s"${e.getClass.getSimpleName} after '$text'")
      }
    }

    def close(): Unit = socket.close()
  }

  /** The status code of a raw HTTP/1.1 response text. */
  def statusOf(raw: String): Option[Int] =
    raw.linesIterator.nextOption().flatMap(_.split(' ').lift(1)).flatMap(_.toIntOption)

  /** The body of a raw (non-chunked) HTTP/1.1 response text. */
  def bodyOf(raw: String): String = {
    val i = raw.indexOf("\r\n\r\n")
    if (i < 0) "" else raw.substring(i + 4)
  }

  /** True when a new TCP connection to `port` is refused (the listener is closed). */
  def connectionRefused(port: Int): Boolean =
    try {
      val s = new Socket()
      try { s.connect(new InetSocketAddress("127.0.0.1", port), 1000); false }
      finally s.close()
    } catch { case _: java.io.IOException => true }

  /**
   * Runs `body` with a ListAppender on the root logger and returns everything logged meanwhile.
   * Unlike `ApiKit.capturingLogs` it never changes a logger level, so it cannot disturb a suite
   * running in parallel that sets and restores levels around its own capture (LogRedactionSpec).
   */
  def appendedLogs[A](body: => A): (A, String) = {
    val ctx = scholarchain.tests.adversarial.api.ApiKit.loggerContext()
    val root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val appender =
      new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]()
    appender.setContext(ctx)
    appender.start()
    root.addAppender(appender)
    val result =
      try body
      finally { root.detachAppender(appender); () }
    val text = appender.list.toArray.toVector
      .collect { case e: ch.qos.logback.classic.spi.ILoggingEvent =>
        e.getLoggerName + " " + e.getFormattedMessage + " " + e.getMDCPropertyMap.toString +
          Option(e.getThrowableProxy).fold("")(t => s" ${t.getClassName}: ${t.getMessage}")
      }
      .mkString("\n")
    (result, text)
  }

  /** Polls `cond` every 20 ms for at most `millis`. */
  def eventually(millis: Long)(cond: => Boolean): Boolean = {
    val end = System.nanoTime() + millis * 1000000L
    var ok = cond
    while (!ok && System.nanoTime() < end) { Thread.sleep(20); ok = cond }
    ok
  }
}
