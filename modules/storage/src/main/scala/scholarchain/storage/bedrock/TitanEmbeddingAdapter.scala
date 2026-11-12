package scholarchain.storage.bedrock

import java.io.{IOException, UncheckedIOException}
import java.time.Duration

import scala.util.Try

import software.amazon.awssdk.auth.credentials.{
  AwsCredentialsProvider,
  DefaultCredentialsProvider,
  ProfileCredentialsProvider
}
import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.exception.{SdkClientException, SdkException}
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeClient
import software.amazon.awssdk.services.bedrockruntime.model.{
  InternalServerException,
  InvokeModelRequest,
  ModelNotReadyException,
  ModelTimeoutException,
  ServiceUnavailableException,
  ThrottlingException
}

import scholarchain.storage.config.BedrockLimits
import scholarchain.storage.ports.{EmbeddingPort, EmbeddingResult, StorageError}

/**
 * The model the adapter calls: rag's model policy (`scholarchain.rag.embedding` and core's
 * `models.embedding-model-id`), handed over by the composition root. Nothing here is a default.
 *
 * @param credentialsProfile
 *   an AWS named profile, resolved by the SDK's profile provider; None for the SDK default
 *   credential chain (for example an ECS task role). This code never reads credential files.
 * @param modelVersion
 *   rag's `embedding-model-v1` string for exactly this model ID, dimensions, and normalization
 */
final case class TitanModelBinding(
    modelId: String,
    dimensions: Int,
    normalize: Boolean,
    region: String,
    credentialsProfile: Option[String],
    modelVersion: String
)

object TitanModelBinding {
  private val RegionName = "[a-z]{2}(-[a-z]+)+-[0-9]+".r
  private val Profile = "[A-Za-z0-9_.+=@-]{1,64}".r
  private val ModelId = "[A-Za-z0-9._:/@+-]+".r

  /**
   * Every problem of `b` against `limits` (empty when it is usable): a model ID token, an allowed
   * dimension, a Region name, a profile name, and a model version that names this model ID,
   * `dim=<dimensions>`, and the normalization (so a stored `modelVersion` always describes the
   * model that produced the vector).
   */
  def problems(b: TitanModelBinding, limits: BedrockLimits): Vector[String] =
    Vector(
      (b.modelId == null || !ModelId.matches(
        b.modelId
      )) -> s"model ID '${b.modelId}' is not a token",
      !limits.allowedDimensions.contains(b.dimensions) ->
        s"dimensions ${b.dimensions} is not one of bedrock.allowed-dimensions ${limits.allowedDimensions.toVector.sorted.mkString(", ")}",
      (b.region == null || !RegionName.matches(
        b.region
      )) -> s"'${b.region}' is not an AWS Region name",
      b.credentialsProfile.exists(p =>
        !Profile.matches(p)
      ) -> "the credentials profile name is malformed",
      !Option(b.modelVersion)
        .map(_.split("\\|", -1).toVector)
        .exists(parts =>
          parts.contains(b.modelId) && parts.contains(s"dim=${b.dimensions}") &&
            parts.contains(if (b.normalize) "normalized" else "unnormalized")
        ) ->
        s"model version '${b.modelVersion}' does not name model ${b.modelId}, dim=${b.dimensions}, and the normalization"
    ).collect { case (true, m) => m }
}

/**
 * The [[EmbeddingPort]] over Amazon Bedrock `InvokeModel` with Amazon Titan Text Embeddings V2.
 *
 * Request body (JSON): `{"inputText": <input>, "dimensions": <d>, "normalize": <bool>}`, content
 * type and accept `application/json`. Response: `embedding` (array of `d` numbers) and
 * `inputTextTokenCount` (integer); see [[Titan.parseResponse]].
 *
 * Errors ([[Titan.classify]]): throttling, service unavailable, internal errors, model timeouts, a
 * model that is not ready, other 5xx responses, and client I/O failures are transient (retried by
 * the caller's shared `Retrier`; the client has SDK retries disabled, so every retry is visible in
 * the run ledger); validation, access, missing-model, and quota errors are permanent; a response
 * that breaks the contract is Malformed. An input longer than `bedrock.max-input-chars` is refused
 * before any call.
 *
 * The input text is never logged and never part of an error: error details carry the HTTP status,
 * the AWS error code, and the request ID only.
 */
final class TitanEmbeddingAdapter(
    client: BedrockRuntimeClient,
    binding: TitanModelBinding,
    limits: BedrockLimits
) extends EmbeddingPort {
  require(
    TitanModelBinding.problems(binding, limits).isEmpty,
    TitanModelBinding.problems(binding, limits).mkString("; ")
  )

  def modelVersion: String = binding.modelVersion
  def dimensions: Int = binding.dimensions

  def embed(input: String): Either[StorageError, EmbeddingResult] = {
    val chars = Option(input).map(s => s.codePointCount(0, s.length)).getOrElse(0)
    if (input == null || input.trim.isEmpty)
      Left(StorageError.Permanent(Titan.Operation, "the embedding input is empty"))
    else if (chars > limits.maxInputChars)
      Left(
        StorageError.Permanent(
          Titan.Operation,
          s"the embedding input has $chars characters, above bedrock.max-input-chars ${limits.maxInputChars}"
        )
      )
    else
      try {
        val response = client.invokeModel(
          InvokeModelRequest
            .builder()
            .modelId(binding.modelId)
            .contentType("application/json")
            .accept("application/json")
            .body(
              SdkBytes.fromUtf8String(
                Titan.requestBody(input, binding.dimensions, binding.normalize)
              )
            )
            .build()
        )
        Titan.parseResponse(response.body().asUtf8String(), binding.dimensions)
      } catch { case e: Exception => Left(Titan.classify(Titan.Operation, e)) }
  }
}

object TitanEmbeddingAdapter {

  /** The adapter with a fresh client, or every problem of the binding. */
  def create(
      binding: TitanModelBinding,
      limits: BedrockLimits
  ): Either[Vector[String], TitanEmbeddingAdapter] = {
    val problems = TitanModelBinding.problems(binding, limits)
    if (problems.nonEmpty) Left(problems)
    else Right(new TitanEmbeddingAdapter(Titan.client(binding, limits), binding, limits))
  }
}

/** Titan V2 wire format, error classification, and the client builder. */
object Titan {
  val Operation = "InvokeModel"

  def requestBody(input: String, dimensions: Int, normalize: Boolean): String =
    ujson.write(
      ujson.Obj(
        "inputText" -> ujson.Str(input),
        "dimensions" -> ujson.Num(dimensions.toDouble),
        "normalize" -> ujson.Bool(normalize)
      )
    )

  /**
   * The embedding and token count of a Titan V2 response body. Malformed (never retried) when the
   * body is not a JSON object, `embedding` is missing, not an array of finite numbers, or does not
   * have exactly `dimensions` components, or `inputTextTokenCount` is missing or not a non-negative
   * integer.
   */
  def parseResponse(body: String, dimensions: Int): Either[StorageError, EmbeddingResult] = {
    def malformed(why: String) = Left(StorageError.Malformed(Operation, s"Titan response: $why"))
    Try(ujson.read(body)).toOption match {
      case Some(o: ujson.Obj) =>
        val embedding = o.value.get("embedding") match {
          case Some(ujson.Arr(items)) =>
            val nums = items.collect { case ujson.Num(n) => n }
            if (nums.size != items.size) Left("embedding has a non-numeric component")
            else if (nums.exists(n => n.isNaN || n.isInfinite))
              Left("embedding has a non-finite component")
            else if (nums.size != dimensions)
              Left(s"dimension mismatch: ${nums.size} components, configured $dimensions")
            else {
              val floats = nums.map(_.toFloat).toVector
              if (floats.exists(f => f.isNaN || f.isInfinite))
                Left("embedding exceeds the float32 range")
              else Right(floats)
            }
          case Some(_) => Left("embedding is not an array")
          case None    => Left("no embedding")
        }
        val tokens = o.value.get("inputTextTokenCount") match {
          case Some(ujson.Num(n)) if n >= 0 && n.isWhole && n <= Long.MaxValue.toDouble =>
            Right(n.toLong)
          case Some(_) => Left("inputTextTokenCount is not a non-negative integer")
          case None    => Left("no inputTextTokenCount")
        }
        (embedding, tokens) match {
          case (Right(v), Right(t)) => Right(EmbeddingResult(v, t))
          case (Left(e), _)         => malformed(e)
          case (_, Left(e))         => malformed(e)
        }
      case Some(_) => malformed("not a JSON object")
      case None    => malformed("not JSON")
    }
  }

  /** Maps an exception to a [[StorageError]] whose message never contains the input text. */
  def classify(operation: String, t: Throwable): StorageError = t match {
    case e @ (_: ThrottlingException | _: ServiceUnavailableException | _: InternalServerException |
        _: ModelTimeoutException | _: ModelNotReadyException) =>
      StorageError.Transient(operation, describe(e.asInstanceOf[AwsServiceException]))
    case e: AwsServiceException =>
      if (e.statusCode() >= 500 || e.isThrottlingException)
        StorageError.Transient(operation, describe(e))
      else StorageError.Permanent(operation, describe(e))
    case e: SdkClientException =>
      if (hasIoCause(e) || e.retryable())
        StorageError.Transient(operation, s"client: ${e.getClass.getSimpleName}")
      else StorageError.Permanent(operation, s"client: ${e.getClass.getSimpleName}")
    case e: SdkException         => StorageError.Permanent(operation, e.getClass.getSimpleName)
    case e: IOException          => StorageError.Transient(operation, e.getClass.getSimpleName)
    case e: UncheckedIOException => StorageError.Transient(operation, e.getClass.getSimpleName)
    case e                       => StorageError.Permanent(operation, e.getClass.getSimpleName)
  }

  /** HTTP status, AWS error code, and request ID; never the service message (it may echo input). */
  def describe(e: AwsServiceException): String = {
    val code = Option(e.awsErrorDetails())
      .flatMap(d => Option(d.errorCode()))
      .getOrElse(e.getClass.getSimpleName)
    val request = Option(e.requestId()).filter(_.nonEmpty).fold("")(r => s" (request $r)")
    s"HTTP ${e.statusCode()} $code$request"
  }

  /** The credentials provider: the named profile when configured, else the default chain. */
  def credentials(profile: Option[String]): AwsCredentialsProvider =
    profile match {
      case Some(p) => ProfileCredentialsProvider.builder().profileName(p).build()
      case None    => DefaultCredentialsProvider.builder().build()
    }

  /**
   * A synchronous Bedrock Runtime client in the binding's Region with the URL-connection HTTP
   * client, the configured call and attempt timeouts, and SDK retries disabled.
   */
  def client(binding: TitanModelBinding, limits: BedrockLimits): BedrockRuntimeClient =
    BedrockRuntimeClient
      .builder()
      .region(Region.of(binding.region))
      .credentialsProvider(credentials(binding.credentialsProfile))
      .httpClient(UrlConnectionHttpClient.create())
      .overrideConfiguration(
        ClientOverrideConfiguration
          .builder()
          .retryStrategy(AwsRetryStrategy.doNotRetry())
          .apiCallTimeout(Duration.ofMillis(limits.apiCallTimeoutMillis))
          .apiCallAttemptTimeout(Duration.ofMillis(limits.apiCallAttemptTimeoutMillis))
          .build()
      )
      .build()

  private def hasIoCause(t: Throwable): Boolean = {
    var c = t.getCause
    var depth = 0
    while (c != null && depth < 8) {
      if (c.isInstanceOf[IOException]) return true
      c = c.getCause; depth += 1
    }
    false
  }
}
