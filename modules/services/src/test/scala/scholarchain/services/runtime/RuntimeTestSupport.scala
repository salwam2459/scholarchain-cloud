package scholarchain.services.runtime

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path, Paths}
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable

import scholarchain.services.api.MemoryItemStore
import scholarchain.services.ingestion.MemObjects
import scholarchain.storage.bedrock.TitanModelBinding
import scholarchain.storage.config.{BedrockLimits, JobRegistrySettings}
import scholarchain.storage.jobs.InMemoryJobRegistry
import scholarchain.storage.ports._

/** The packaged deployment template, a complete test environment for it, and fake backends. */
object RuntimeTestSupport {

  /** The template as packaged (`modules/services/src/universal/conf/scholarchain.conf`). */
  val Template: Path = {
    val candidates = Vector(
      Paths.get("modules", "services", "src", "universal", "conf", "scholarchain.conf"),
      Paths.get("src", "universal", "conf", "scholarchain.conf")
    )
    candidates
      .find(p => Files.isRegularFile(p))
      .getOrElse(
        throw new AssertionError(s"template not found from ${Paths.get("").toAbsolutePath}")
      )
      .toAbsolutePath
  }

  val ApiKeyValue = "test-only-api-key-value-0123456789abcdef"
  val RunIdValue: String = "run:v1:" + ("ab" * 32)
  val Window = "2020-2026"

  /** Every variable a task of the deployment sets (dummy values; no AWS is contacted). */
  val Env: Map[String, String] = Map(
    "SCHOLARCHAIN_CONFIG_FILE" -> Template.toString,
    "SCHOLARCHAIN_ENVIRONMENT" -> "test",
    "SCHOLARCHAIN_AWS_REGION" -> "us-east-1",
    "SCHOLARCHAIN_RAW_BUCKET" -> "test-raw-bucket",
    "SCHOLARCHAIN_SAMPLE_BUCKET" -> "test-raw-bucket",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "test-curated-bucket",
    "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "https://neptune.test.invalid:8182",
    "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX" -> "test-",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "test-vector-bucket",
    "SCHOLARCHAIN_VECTOR_INDEX_RESEARCHER_PROFILE_V1" -> "researcher-profile-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_COMMUNITY_V1" -> "collaboration-community-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_PAPER_ABSTRACT_V1" -> "paper-abstract-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_PATH_V1" -> "collaboration-path-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_TOPIC_INSTITUTION_SUMMARY_V1" -> "topic-institution-summary-v1",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "amazon.titan-embed-text-v2:0",
    "SCHOLARCHAIN_API_KEY" -> ApiKeyValue,
    "SCHOLARCHAIN_API_PORT" -> "0",
    "SCHOLARCHAIN_GRAPH_WINDOW" -> Window,
    "SCHOLARCHAIN_SERVING_RUN_ID" -> RunIdValue,
    "SCHOLARCHAIN_SERVING_SNAPSHOT" -> "dblp-2026-01",
    "SCHOLARCHAIN_S3_ROOT_PREFIX" -> "scholarchain/test",
    "SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN" -> "arn:aws:iam::123456789012:role/test-neptune-load"
  )

  /** Writes `text` (a HOCON file including the template) and returns its path. */
  def overlay(dir: Path, text: String): Path = {
    val p = dir.resolve("deployment.conf")
    Files.writeString(
      p,
      s"include file(\"${Template.toString.replace('\\', '/')}\")\n$text\n"
    )
    p
  }

  def http(port: Int, path: String, headers: (String, String)*): HttpResponse[String] = {
    val b = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .timeout(Duration.ofSeconds(20))
      .GET()
    headers.foreach { case (k, v) => b.header(k, v) }
    HttpClient
      .newBuilder()
      .connectTimeout(Duration.ofSeconds(5))
      .build()
      .send(b.build(), HttpResponse.BodyHandlers.ofString())
  }
}

/** A graph store that has no rows at all. */
final class EmptyGraph extends OpenCypherExecutor {
  val calls = new AtomicInteger
  def execute(query: String, parameters: ujson.Obj): Either[StorageError, ujson.Value] = {
    calls.incrementAndGet()
    Right(ujson.Obj("results" -> ujson.Arr()))
  }
}

/** In-memory API backends; `calls` names each port obtained. */
final class FakeApiBackends extends ApiBackends {
  val calls: mutable.Buffer[String] = mutable.Buffer.empty
  val items = new MemoryItemStore(Map.empty)
  val graphStore = new EmptyGraph
  def items(region: String, apiCallTimeoutMillis: Long): ItemStore = { calls += "items"; items }
  def graph(endpoint: String, region: String, apiCallTimeoutMillis: Long): OpenCypherExecutor = {
    calls += "graph"; graphStore
  }
  def objects(region: String): ObjectStore = { calls += "objects"; new MemObjects }
  def vectorSearch(region: String, vectorBucket: String): VectorSearchExecutor = {
    calls += "vectorSearch"
    (_: String, _: Vector[Float], _: Int, _: Option[ujson.Obj]) => Right(Vector.empty)
  }
  def titan(
      binding: TitanModelBinding,
      limits: BedrockLimits
  ): Either[Vector[String], EmbeddingPort] = {
    calls += "titan"
    Right(new EmbeddingPort {
      def modelVersion: String = binding.modelVersion
      def dimensions: Int = binding.dimensions
      def embed(input: String): Either[StorageError, EmbeddingResult] =
        Left(StorageError.Permanent("InvokeModel", "no model in tests"))
    })
  }
  def jobRegistry(settings: JobRegistrySettings, region: String): JobRegistry = {
    calls += s"jobRegistry:${settings.table}"
    InMemoryJobRegistry(settings)
  }
}

/** Loader backends that record which port was built and build nothing networked. */
final class RecordingLoaderBackends extends LoaderBackends {
  val calls: mutable.Buffer[String] = mutable.Buffer.empty
  def items(region: String): ItemStore = { calls += "items"; new MemoryItemStore(Map.empty) }
  def objects(region: String): ObjectStore = { calls += "objects"; new MemObjects }
  def bulkLoader(endpoint: String, region: String): GraphBulkLoader = {
    calls += "bulkLoader"
    throw new AssertionError("no bulk loader in this test")
  }
}
