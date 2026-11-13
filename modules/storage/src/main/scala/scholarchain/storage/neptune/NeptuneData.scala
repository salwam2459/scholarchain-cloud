package scholarchain.storage.neptune

import java.io.{IOException, UncheckedIOException}
import java.net.URI

import scala.jdk.CollectionConverters._

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.{SdkClientException, SdkException}
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.neptunedata.NeptunedataClient
import software.amazon.awssdk.services.neptunedata.model.{
  ExecuteOpenCypherQueryRequest,
  GetLoaderJobStatusRequest,
  StartLoaderJobRequest
}

import scholarchain.storage.ports._

/**
 * The Neptune adapters (AWS SDK for Java v2 `neptunedata`, synchronous client). This is the only
 * file that imports the Neptune SDK.
 *
 *   - [[NeptuneBulkLoader]] implements the loader port with `StartLoaderJob` and
 *     `GetLoaderJobStatus`. It is given only to the storage loader.
 *   - [[NeptuneOpenCypherExecutor]] implements the executor seam with `ExecuteOpenCypherQuery`
 *     (query text plus a JSON parameters string). Runtime services receive it only wrapped in
 *     `AllowlistedGraphReader`, and should be given a client whose IAM role allows only
 *     `neptune-db:connect` and `neptune-db:ReadDataViaQuery`.
 *   - Retries: the client is built without SDK retries ([[NeptuneData.client]]), so the shared
 *     bounded `Retrier` is the only retry layer and every retry reaches the run ledger.
 */
final class NeptuneBulkLoader(client: NeptunedataClient) extends GraphBulkLoader {
  import NeptuneData._

  def start(r: BulkLoadRequest): Either[StorageError, String] =
    attempt("StartLoaderJob") {
      val response = client.startLoaderJob(
        StartLoaderJobRequest
          .builder()
          .source(r.source)
          .format(r.format)
          .s3BucketRegion(r.s3BucketRegion)
          .iamRoleArn(r.iamRoleArn)
          .mode(r.mode)
          .failOnError(java.lang.Boolean.valueOf(r.failOnError))
          .parallelism(r.parallelism)
          .updateSingleCardinalityProperties(
            java.lang.Boolean.valueOf(r.updateSingleCardinalityProperties)
          )
          .queueRequest(java.lang.Boolean.valueOf(r.queueRequest))
          .userProvidedEdgeIds(java.lang.Boolean.valueOf(r.userProvidedEdgeIds))
          .build()
      )
      Option(response.payload()).flatMap(p => Option(p.get("loadId"))).filter(_.nonEmpty)
    }.flatMap(_.toRight(StorageError.Permanent("StartLoaderJob", "response has no loadId")))

  def status(
      loadId: String,
      includeErrors: Boolean,
      errorsPerPage: Int
  ): Either[StorageError, LoadJobStatus] =
    attempt("GetLoaderJobStatus") {
      val b = GetLoaderJobStatusRequest
        .builder()
        .loadId(loadId)
        .details(java.lang.Boolean.FALSE)
        .errors(java.lang.Boolean.valueOf(includeErrors))
      if (includeErrors)
        b.page(Integer.valueOf(1)).errorsPerPage(Integer.valueOf(math.max(1, errorsPerPage)))
      json(client.getLoaderJobStatus(b.build()).payload())
    }.flatMap(p => statusOf(loadId, p))
}

final class NeptuneOpenCypherExecutor(client: NeptunedataClient) extends OpenCypherExecutor {
  import NeptuneData._

  def execute(query: String, parameters: ujson.Obj): Either[StorageError, ujson.Value] =
    attempt("ExecuteOpenCypherQuery") {
      json(
        client
          .executeOpenCypherQuery(
            ExecuteOpenCypherQueryRequest
              .builder()
              .openCypherQuery(query)
              .parameters(ujson.write(parameters))
              .build()
          )
          .results()
      )
    }
}

object NeptuneData {

  /**
   * A synchronous neptunedata client for the cluster endpoint (`https://<host>:<port>`, core
   * setting `storage.neptune-endpoint`) in `region`, with the URL-connection HTTP client and SDK
   * retries disabled. Credentials come from the SDK default provider chain; requests are SigV4
   * signed, so the cluster must have IAM database authentication enabled.
   */
  def client(endpoint: String, region: String): NeptunedataClient =
    NeptunedataClient
      .builder()
      .region(Region.of(region))
      .endpointOverride(URI.create(endpoint))
      .httpClient(UrlConnectionHttpClient.create())
      .overrideConfiguration(
        ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry()).build()
      )
      .build()

  /**
   * The same client for runtime reads, with an SDK API-call timeout (the configured
   * `serving.read.timeout-ms`), so a call abandoned by `ReadDeadline` also ends on its own.
   */
  def client(endpoint: String, region: String, apiCallTimeoutMillis: Long): NeptunedataClient =
    NeptunedataClient
      .builder()
      .region(Region.of(region))
      .endpointOverride(URI.create(endpoint))
      .httpClient(UrlConnectionHttpClient.create())
      .overrideConfiguration(
        ClientOverrideConfiguration
          .builder()
          .retryStrategy(AwsRetryStrategy.doNotRetry())
          .apiCallTimeout(java.time.Duration.ofMillis(apiCallTimeoutMillis))
          .build()
      )
      .build()

  /** Error codes that signal throttling or a transient server condition. UNVERIFIED (report). */
  val TransientCodes: Set[String] = Set(
    "ThrottlingException",
    "TooManyRequestsException",
    "InternalFailureException",
    "ServerShutdownException",
    "ConcurrentModificationException",
    "ClientTimeoutException",
    "MemoryLimitExceededException"
  )

  /**
   * Maps an exception to a [[StorageError]]: throttling, 5xx, the transient codes above, and client
   * I/O failures are transient; everything else (bad requests, malformed queries, access denied,
   * read-only violations, missing load IDs) is permanent.
   */
  def classify(operation: String, t: Throwable): StorageError = t match {
    case e: AwsServiceException =>
      val code = Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("")
      if (TransientCodes.contains(code) || e.statusCode() >= 500 || e.isThrottlingException)
        StorageError.Transient(operation, message(e))
      else StorageError.Permanent(operation, message(e))
    case e: SdkClientException =>
      if (hasIoCause(e) || e.retryable())
        StorageError.Transient(operation, s"client: ${e.getMessage}")
      else StorageError.Permanent(operation, s"client: ${e.getMessage}")
    case e: SdkException         => StorageError.Permanent(operation, e.getMessage)
    case e: IOException          => StorageError.Transient(operation, e.toString)
    case e: UncheckedIOException => StorageError.Transient(operation, e.toString)
    case e => StorageError.Permanent(operation, s"${e.getClass.getSimpleName}: ${e.getMessage}")
  }

  /** An SDK document as JSON (numbers become doubles; a null document is JSON null). */
  def json(d: Document): ujson.Value =
    if (d == null || d.isNull) ujson.Null
    else if (d.isBoolean) ujson.Bool(d.asBoolean())
    else if (d.isNumber) ujson.Num(d.asNumber().doubleValue())
    else if (d.isString) ujson.Str(d.asString())
    else if (d.isList) ujson.Arr.from(d.asList().asScala.map(json))
    else ujson.Obj.from(d.asMap().asScala.toVector.sortBy(_._1).map { case (k, v) => k -> json(v) })

  /**
   * The loader status payload (`overallStatus` and, when requested, `errors.errorLogs`) as a
   * [[LoadJobStatus]]. A payload without `overallStatus.status` is a permanent error.
   */
  def statusOf(loadId: String, payload: ujson.Value): Either[StorageError, LoadJobStatus] = {
    def field(v: ujson.Value, k: String): Option[ujson.Value] = v match {
      case ujson.Obj(m) => m.get(k)
      case _            => None
    }
    def long(v: Option[ujson.Value]): Long = v match {
      case Some(ujson.Num(n)) => n.toLong
      case Some(ujson.Str(s)) => s.toLongOption.getOrElse(0L)
      case _                  => 0L
    }
    def str(v: Option[ujson.Value]): String = v match {
      case Some(ujson.Str(s)) => s
      case Some(ujson.Num(n)) => n.toLong.toString
      case _                  => ""
    }
    val overall = field(payload, "overallStatus")
    overall.flatMap(o => field(o, "status")) match {
      case Some(ujson.Str(status)) if status.nonEmpty =>
        val o = overall.get
        val logs = field(payload, "errors").flatMap(e => field(e, "errorLogs")) match {
          case Some(ujson.Arr(items)) =>
            items.toVector.map(i =>
              LoadErrorEntry(
                str(field(i, "errorCode")),
                str(field(i, "errorMessage")),
                str(field(i, "fileName")),
                long(field(i, "recordNum"))
              )
            )
          case _ => Vector.empty
        }
        Right(
          LoadJobStatus(
            loadId,
            status,
            long(field(o, "totalRecords")),
            long(field(o, "parsingErrors")),
            long(field(o, "datatypeMismatchErrors")),
            long(field(o, "insertErrors")),
            logs
          )
        )
      case _ =>
        Left(StorageError.Permanent("GetLoaderJobStatus", "payload has no overallStatus.status"))
    }
  }

  private def message(e: AwsServiceException): String = {
    val code = Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("")
    val text =
      Option(e.awsErrorDetails()).flatMap(d => Option(d.errorMessage())).getOrElse(e.getMessage)
    s"HTTP ${e.statusCode()} $code: $text"
  }

  private def hasIoCause(t: Throwable): Boolean = {
    var c = t.getCause
    var depth = 0
    while (c != null && depth < 8) {
      if (c.isInstanceOf[IOException]) return true
      c = c.getCause; depth += 1
    }
    false
  }

  private[neptune] def attempt[A](operation: String)(body: => A): Either[StorageError, A] =
    try Right(body)
    catch { case e: Exception => Left(classify(operation, e)) }
}
