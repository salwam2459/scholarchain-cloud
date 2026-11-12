package scholarchain.storage.bedrock

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite
import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient
import software.amazon.awssdk.services.bedrockruntime.model.{
  BedrockRuntimeException,
  InvokeModelRequest,
  InvokeModelResponse,
  ModelTimeoutException,
  ThrottlingException,
  ValidationException
}

import scholarchain.storage.config.BedrockLimits
import scholarchain.storage.fakes.{CeilingJitter, RecordingSleeper}
import scholarchain.storage.ports.StorageError
import scholarchain.storage.retry.{Retrier, RetryAttempt, RetryPolicy}

/** A scripted Bedrock Runtime client: each InvokeModel call takes the next scripted step. */
final class ScriptedBedrockClient extends BedrockRuntimeClient {
  val requests: mutable.Buffer[InvokeModelRequest] = mutable.Buffer.empty
  val steps: mutable.Queue[Either[Exception, String]] = mutable.Queue.empty
  override def invokeModel(r: InvokeModelRequest): InvokeModelResponse = {
    requests += r
    steps.dequeue() match {
      case Left(e) => throw e
      case Right(body) =>
        InvokeModelResponse
          .builder()
          .contentType("application/json")
          .body(SdkBytes.fromUtf8String(body))
          .build()
    }
  }
  def serviceName(): String = "bedrock"
  def close(): Unit = ()
}

class TitanEmbeddingAdapterSpec extends AnyFunSuite {

  private val Version =
    "embedding-model-v1|bedrock|amazon.titan-embed-text-v2:0|dim=4|normalized|embedding-input-v1"
  private val binding =
    TitanModelBinding(
      "amazon.titan-embed-text-v2:0",
      4,
      normalize = true,
      "us-east-1",
      Some("scholarchain"),
      Version
    )
  private val limits =
    BedrockLimits(50, Set(4, 256, 512, 1024), 60000L, 30000L, RetryPolicy(3, 100L, 1000L))
  private val Secret = "UNPUBLISHED ABSTRACT TEXT"

  private def response(values: Seq[Double], tokens: Any = 7): String =
    s"""{"embedding":[${values.mkString(",")}],"inputTextTokenCount":$tokens}"""

  private def throttle(): ThrottlingException =
    ThrottlingException
      .builder()
      .statusCode(429)
      .requestId("req-throttle")
      .awsErrorDetails(
        AwsErrorDetails
          .builder()
          .errorCode("ThrottlingException")
          .errorMessage(s"slow down $Secret")
          .build()
      )
      .build()
      .asInstanceOf[ThrottlingException]

  private def env(): (ScriptedBedrockClient, TitanEmbeddingAdapter) = {
    val c = new ScriptedBedrockClient
    (c, new TitanEmbeddingAdapter(c, binding, limits))
  }

  test("the request is Titan V2 JSON with the configured model, dimensions, and normalization") {
    val (client, adapter) = env()
    client.steps += Right(response(Seq(0.5, -0.5, 0.5, -0.5)))
    assert(adapter.embed("graph mining").isRight)
    val r = client.requests.head
    assert(r.modelId() == "amazon.titan-embed-text-v2:0")
    assert(r.contentType() == "application/json" && r.accept() == "application/json")
    val body = ujson.read(r.body().asUtf8String())
    assert(body.obj.keySet == Set("inputText", "dimensions", "normalize"))
    assert(body("inputText").str == "graph mining")
    assert(body("dimensions").num == 4 && body("normalize").bool)
    assert(adapter.modelVersion == Version && adapter.dimensions == 4)
  }

  test("the response gives the vector and the reported input token count") {
    val (client, adapter) = env()
    client.steps += Right(response(Seq(0.1, 0.2, 0.3, 0.4), 12))
    val r = adapter.embed("x").toOption.get
    assert(r.vector == Vector(0.1f, 0.2f, 0.3f, 0.4f))
    assert(r.inputTokens == 12L)
  }

  test("a dimension mismatch or a broken response is Malformed and never retried") {
    val cases = Vector(
      response(Seq(0.1, 0.2, 0.3)) -> "dimension mismatch: 3 components, configured 4",
      """{"embedding":[0.1,0.2,0.3,0.4]}""" -> "no inputTextTokenCount",
      response(Seq(0.1, 0.2, 0.3, 0.4), "\"7\"") -> "inputTextTokenCount is not",
      """{"embedding":[0.1,"a",0.3,0.4],"inputTextTokenCount":1}""" -> "non-numeric",
      """{"embedding":[1e300,0,0,0],"inputTextTokenCount":1}""" -> "float32 range",
      "[1,2]" -> "not a JSON object",
      "not json" -> "not JSON"
    )
    cases.foreach { case (body, why) =>
      val (client, adapter) = env()
      client.steps += Right(body)
      adapter.embed("x") match {
        case Left(e: StorageError.Malformed) =>
          assert(e.message.contains(why), body); assert(!e.transient)
        case other => fail(s"$body: $other")
      }
    }
  }

  test("throttling is transient: the shared Retrier retries it with full jitter, bounded") {
    val (client, adapter) = env()
    client.steps ++= Vector(
      Left(throttle()),
      Left(throttle()),
      Right(response(Seq(1.0, 0.0, 0.0, 0.0)))
    )
    val sleeper = new RecordingSleeper
    val retries = mutable.Buffer.empty[RetryAttempt]
    val retrier = new Retrier(limits.retry, sleeper, CeilingJitter)
    assert(retrier.run("InvokeModel", a => retries += a)(adapter.embed("x")).isRight)
    assert(retries.map(_.attempt) == Seq(1, 2))
    assert(sleeper.delays == Seq(100L, 200L))
    assert(client.requests.size == 3)

    val (c2, a2) = env()
    c2.steps ++= Vector.fill(3)(Left(throttle()))
    retrier.run("InvokeModel", _ => ())(a2.embed("x")) match {
      case Left(StorageError.RetriesExhausted("InvokeModel", 3, last)) =>
        assert(
          last.transient && last.message.contains(
            "HTTP 429 ThrottlingException (request req-throttle)"
          )
        )
        assert(!last.describe.contains(Secret))
      case other => fail(other.toString)
    }
  }

  test("5xx responses, model timeouts, and client I/O failures are transient") {
    val server = BedrockRuntimeException
      .builder()
      .statusCode(503)
      .awsErrorDetails(AwsErrorDetails.builder().errorCode("ServiceUnavailable").build())
      .build()
    val timeout = ModelTimeoutException.builder().statusCode(408).build()
    val io = SdkClientException.builder().cause(new java.io.IOException("reset")).build()
    Vector[Exception](server, timeout, io).foreach { e =>
      assert(Titan.classify("InvokeModel", e).transient, e.getClass.getSimpleName)
    }
  }

  test("a validation error is permanent, not retried, and never echoes the input text") {
    val (client, adapter) = env()
    client.steps += Left(
      ValidationException
        .builder()
        .statusCode(400)
        .awsErrorDetails(
          AwsErrorDetails
            .builder()
            .errorCode("ValidationException")
            .errorMessage(s"bad input: $Secret")
            .build()
        )
        .build()
    )
    val retrier = new Retrier(limits.retry, new RecordingSleeper, CeilingJitter)
    retrier.run("InvokeModel", _ => fail("a permanent error must not be retried"))(
      adapter.embed(Secret)
    ) match {
      case Left(e: StorageError.Permanent) =>
        assert(e.message == "HTTP 400 ValidationException")
        assert(!e.describe.contains(Secret))
      case other => fail(other.toString)
    }
    assert(client.requests.size == 1)
  }

  test("an empty or over-long input is refused before any call") {
    val (client, adapter) = env()
    assert(adapter.embed("   ").left.exists(!_.transient))
    adapter.embed("x" * 51) match {
      case Left(e: StorageError.Permanent) =>
        assert(e.message.contains("above bedrock.max-input-chars 50"))
      case other => fail(other.toString)
    }
    assert(client.requests.isEmpty)
  }

  test("a binding must use an allowed dimension and a model version that names its model") {
    assert(TitanModelBinding.problems(binding, limits).isEmpty)
    assert(
      TitanModelBinding
        .problems(binding.copy(dimensions = 300), limits)
        .exists(_.contains("not one of bedrock.allowed-dimensions"))
    )
    assert(
      TitanModelBinding
        .problems(binding.copy(normalize = false), limits)
        .exists(_.contains("does not name model"))
    )
    assert(TitanModelBinding.problems(binding.copy(region = "nowhere"), limits).nonEmpty)
    assert(
      TitanModelBinding
        .problems(binding.copy(credentialsProfile = Some("bad name")), limits)
        .nonEmpty
    )
    assert(TitanEmbeddingAdapter.create(binding.copy(dimensions = 300), limits).isLeft)
  }
}
