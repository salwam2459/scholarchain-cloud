package scholarchain.storage.s3vectors

import java.io.{IOException, UncheckedIOException}

import scala.jdk.CollectionConverters._

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.{SdkClientException, SdkException}
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{
  GetIndexRequest,
  GetVectorsRequest,
  InternalServerException,
  NotFoundException,
  PutInputVector,
  PutVectorsRequest,
  QueryVectorsRequest,
  RequestTimeoutException,
  ServiceUnavailableException,
  TooManyRequestsException,
  VectorData
}

import scholarchain.storage.ports._

/**
 * The loader-side S3 Vectors adapter (AWS SDK for Java v2 `s3vectors`, synchronous client) for one
 * vector bucket (core setting `storage.vector-bucket`): [[VectorStore]] through `GetVectors`
 * (metadata only, no components) and `PutVectors`, and [[VectorIndexCatalog]] through `GetIndex`.
 * It never creates, deletes, or changes indexes or buckets (Terraform owns them) and has no delete.
 *
 * Retries: the client is built without SDK retries ([[S3Vectors.client]]), so the shared bounded
 * `Retrier` is the only retry layer and every retry reaches the run ledger.
 */
final class S3VectorsLoaderStore(client: S3VectorsClient, vectorBucket: String)
    extends VectorStore
    with VectorIndexCatalog {
  import S3Vectors._

  def get(indexName: String, keys: Vector[String]): Either[StorageError, Vector[ExistingVector]] =
    if (keys.isEmpty) Right(Vector.empty)
    else
      attempt("GetVectors") {
        val r = client.getVectors(
          GetVectorsRequest
            .builder()
            .vectorBucketName(vectorBucket)
            .indexName(indexName)
            .keys(keys.asJava)
            .returnData(java.lang.Boolean.FALSE)
            .returnMetadata(java.lang.Boolean.TRUE)
            .build()
        )
        if (!r.hasVectors) Vector.empty
        else
          r.vectors()
            .asScala
            .toVector
            .map(v => ExistingVector(v.key(), metadataOf(v.key(), v.metadata())))
      }

  def put(indexName: String, vectors: Vector[StoredVector]): Either[StorageError, Unit] =
    attempt("PutVectors") {
      client.putVectors(
        PutVectorsRequest
          .builder()
          .vectorBucketName(vectorBucket)
          .indexName(indexName)
          .vectors(
            vectors
              .map(v =>
                PutInputVector
                  .builder()
                  .key(v.key)
                  .data(dataOf(v.data))
                  .metadata(documentOf(v.metadata))
                  .build()
              )
              .asJava
          )
          .build()
      )
      ()
    }

  def describe(indexName: String): Either[StorageError, Option[VectorIndexSpec]] =
    attempt("GetIndex") {
      val i = client
        .getIndex(
          GetIndexRequest.builder().vectorBucketName(vectorBucket).indexName(indexName).build()
        )
        .index()
      val nonFilterable = Option(i.metadataConfiguration())
        .filter(_.hasNonFilterableMetadataKeys)
        .map(_.nonFilterableMetadataKeys().asScala.toSet)
        .getOrElse(Set.empty[String])
      val metric = DistanceMetric
        .fromWire(String.valueOf(i.distanceMetricAsString()))
        .toRight(s"unsupported distance metric ${i.distanceMetricAsString()}")
      val dataType = VectorDataType
        .fromWire(String.valueOf(i.dataTypeAsString()))
        .toRight(s"unsupported data type ${i.dataTypeAsString()}")
      (metric, dataType) match {
        case (Right(m), Right(d)) =>
          Some(VectorIndexSpec(i.indexName(), i.dimension().intValue(), m, d, nonFilterable))
        case (m, d) =>
          throw new UnsupportedValue(
            s"index $indexName: ${(m.left.toOption ++ d.left.toOption).mkString("; ")}"
          )
      }
    } match {
      case Left(_: StorageError.NotFound) => Right(None)
      case other                          => other
    }
}

/**
 * The runtime S3 Vectors adapter: `QueryVectors` only (with metadata and distance). Runtime
 * services receive it only wrapped in `scholarchain.storage.vectors.BoundedVectorQuery`, with a
 * role that allows only `s3vectors:QueryVectors` and `s3vectors:GetVectors` on the five indexes.
 */
final class S3VectorsSearch(client: S3VectorsClient, vectorBucket: String)
    extends VectorSearchExecutor {
  import S3Vectors._

  def search(
      indexName: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[ujson.Obj]
  ): Either[StorageError, Vector[RawVectorHit]] =
    attempt("QueryVectors") {
      val b = QueryVectorsRequest
        .builder()
        .vectorBucketName(vectorBucket)
        .indexName(indexName)
        .queryVector(dataOf(vector))
        .topK(Integer.valueOf(topK))
        .returnMetadata(java.lang.Boolean.TRUE)
        .returnDistance(java.lang.Boolean.TRUE)
      filter.foreach(f => b.filter(json(f)))
      val r = client.queryVectors(b.build())
      if (!r.hasVectors) Vector.empty
      else
        r.vectors()
          .asScala
          .toVector
          .map(v =>
            RawVectorHit(
              v.key(),
              Option(v.distance()).map(_.doubleValue()),
              metadataOf(v.key(), v.metadata())
            )
          )
    }
}

object S3Vectors {

  /**
   * A synchronous s3vectors client in `region` with the URL-connection HTTP client and SDK retries
   * disabled. Credentials come from the SDK default provider chain.
   */
  def client(region: String): S3VectorsClient =
    S3VectorsClient
      .builder()
      .region(Region.of(region))
      .httpClient(UrlConnectionHttpClient.create())
      .overrideConfiguration(
        ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry()).build()
      )
      .build()

  final private[s3vectors] class UnsupportedValue(message: String) extends RuntimeException(message)

  /**
   * Maps an exception to a [[StorageError]]: throttling, service unavailable, internal errors,
   * request timeouts, other 5xx responses, and client I/O failures are transient; a missing bucket,
   * index, or key is NotFound; validation, access, quota, KMS, and conflict errors are permanent.
   */
  def classify(operation: String, t: Throwable): StorageError = t match {
    case e @ (_: TooManyRequestsException | _: ServiceUnavailableException |
        _: InternalServerException | _: RequestTimeoutException) =>
      StorageError.Transient(operation, message(e.asInstanceOf[AwsServiceException]))
    case e: NotFoundException => StorageError.NotFound(operation, message(e))
    case e: AwsServiceException =>
      if (e.statusCode() >= 500 || e.isThrottlingException)
        StorageError.Transient(operation, message(e))
      else StorageError.Permanent(operation, message(e))
    case e: SdkClientException =>
      if (hasIoCause(e) || e.retryable())
        StorageError.Transient(operation, s"client: ${e.getMessage}")
      else StorageError.Permanent(operation, s"client: ${e.getMessage}")
    case e: SdkException         => StorageError.Permanent(operation, e.getMessage)
    case e: UnsupportedValue     => StorageError.Permanent(operation, e.getMessage)
    case e: IOException          => StorageError.Transient(operation, e.toString)
    case e: UncheckedIOException => StorageError.Transient(operation, e.toString)
    case e => StorageError.Permanent(operation, s"${e.getClass.getSimpleName}: ${e.getMessage}")
  }

  def dataOf(v: Vector[Float]): VectorData =
    VectorData.builder().float32(v.map(f => java.lang.Float.valueOf(f)).asJava).build()

  def documentOf(m: Map[String, MetadataValue]): Document =
    Document.fromMap(m.map { case (k, v) => k -> documentOf(v) }.asJava)

  def documentOf(v: MetadataValue): Document = v match {
    case MetadataValue.Str(s)      => Document.fromString(s)
    case MetadataValue.Num(n)      => Document.fromNumber(n)
    case MetadataValue.Bool(b)     => Document.fromBoolean(b)
    case MetadataValue.StrList(vs) => Document.fromList(vs.map(s => Document.fromString(s)).asJava)
  }

  /**
   * Metadata as port values. A value of a type the schema never writes (a float, a nested map, a
   * list of non-strings, null) fails the call instead of being coerced.
   */
  def metadataOf(key: String, d: Document): Map[String, MetadataValue] =
    if (d == null || d.isNull) Map.empty
    else if (!d.isMap) throw new UnsupportedValue(s"vector $key: metadata is not an object")
    else
      d.asMap().asScala.toMap.map { case (k, v) =>
        k -> valueOf(v).getOrElse(
          throw new UnsupportedValue(s"vector $key: metadata $k has an unsupported value")
        )
      }

  def valueOf(d: Document): Option[MetadataValue] =
    if (d == null || d.isNull) None
    else if (d.isString) Some(MetadataValue.Str(d.asString()))
    else if (d.isBoolean) Some(MetadataValue.Bool(d.asBoolean()))
    else if (d.isNumber) {
      val n = d.asNumber().bigDecimalValue()
      scala.util.Try(n.longValueExact()).toOption.map(MetadataValue.Num(_))
    } else if (d.isList) {
      val items = d.asList().asScala.toVector
      if (items.forall(i => i != null && i.isString))
        Some(MetadataValue.StrList(items.map(_.asString())))
      else None
    } else None

  /** A rendered filter (JSON) as an SDK document; whole numbers become integral numbers. */
  def json(v: ujson.Value): Document = v match {
    case ujson.Obj(m)  => Document.fromMap(m.map { case (k, x) => k -> json(x) }.toMap.asJava)
    case ujson.Arr(xs) => Document.fromList(xs.map(json).asJava)
    case ujson.Str(s)  => Document.fromString(s)
    case ujson.Num(n) if n.isWhole && math.abs(n) < 9.0e15 => Document.fromNumber(n.toLong)
    case ujson.Num(n)                                      => Document.fromNumber(n)
    case ujson.Bool(b)                                     => Document.fromBoolean(b)
    case ujson.Null                                        => Document.fromNull()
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

  private[s3vectors] def attempt[A](operation: String)(body: => A): Either[StorageError, A] =
    try Right(body)
    catch { case e: Exception => Left(classify(operation, e)) }
}
