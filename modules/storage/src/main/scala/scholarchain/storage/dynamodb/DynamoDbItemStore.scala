package scholarchain.storage.dynamodb

import java.io.{IOException, UncheckedIOException}
import java.util.{Map => JMap}

import scala.jdk.CollectionConverters._

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.exception.{
  ApiCallTimeoutException,
  SdkClientException,
  SdkException
}
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue => SdkValue,
  BatchWriteItemRequest,
  ConditionalCheckFailedException,
  GetItemRequest,
  InternalServerErrorException,
  ItemCollectionSizeLimitExceededException,
  ProvisionedThroughputExceededException,
  PutItemRequest,
  PutRequest,
  QueryRequest,
  RequestLimitExceededException,
  ResourceNotFoundException,
  UpdateItemRequest,
  WriteRequest
}

import scholarchain.storage.items.{Expressions, RenderedExpression}
import scholarchain.storage.ports._

/**
 * The DynamoDB adapter of the [[ItemStore]] port (AWS SDK for Java v2, synchronous client).
 *
 *   - Conditions and updates are rendered by [[Expressions]] to expressions with placeholder names
 *     and values; `ConditionalCheckFailedException` is [[StorageError.PreconditionFailed]].
 *   - Reads (`GetItem`, `Query`) are strongly consistent, so a read after a failed condition sees
 *     the item that made it fail.
 *   - Retries: the client is built without SDK retries ([[DynamoDbItemStore.client]]), so the
 *     shared bounded `Retrier` is the only retry layer and every retry reaches the run ledger.
 *     `BatchWriteItem` UnprocessedItems are returned to the caller, never retried here.
 */
final class DynamoDbItemStore(client: DynamoDbClient) extends ItemStore {
  import DynamoDbItemStore._

  def get(table: String, key: ItemKey): Either[StorageError, Option[Item]] =
    attempt("GetItem") {
      val r = client.getItem(
        GetItemRequest
          .builder()
          .tableName(table)
          .key(toSdk(key.attributes))
          .consistentRead(java.lang.Boolean.TRUE)
          .build()
      )
      if (r.hasItem && !r.item().isEmpty) Some(fromSdk(r.item())) else None
    }

  def putIf(table: String, item: Item, condition: Condition): Either[StorageError, Unit] =
    attempt("PutItem") {
      val c = Expressions.condition(condition)
      val b = PutItemRequest
        .builder()
        .tableName(table)
        .item(toSdk(item.attributes))
        .conditionExpression(c.expression)
      placeholders(c)(b.expressionAttributeNames(_), b.expressionAttributeValues(_))
      client.putItem(b.build())
      ()
    }

  def updateIf(
      table: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit] =
    if (set.isEmpty) Left(StorageError.Permanent("UpdateItem", "an update must set an attribute"))
    else
      attempt("UpdateItem") {
        val u = Expressions.update(set)
        val c = Expressions.condition(condition)
        val b = UpdateItemRequest
          .builder()
          .tableName(table)
          .key(toSdk(key.attributes))
          .updateExpression(u.expression)
          .conditionExpression(c.expression)
        placeholders(u, c)(b.expressionAttributeNames(_), b.expressionAttributeValues(_))
        client.updateItem(b.build())
        ()
      }

  def batchPut(table: String, items: Vector[Item]): Either[StorageError, Vector[Item]] =
    if (items.isEmpty) Right(Vector.empty)
    else
      attempt("BatchWriteItem") {
        val requests = items.map(i =>
          WriteRequest
            .builder()
            .putRequest(PutRequest.builder().item(toSdk(i.attributes)).build())
            .build()
        )
        val r = client.batchWriteItem(
          BatchWriteItemRequest.builder().requestItems(Map(table -> requests.asJava).asJava).build()
        )
        if (!r.hasUnprocessedItems) Vector.empty
        else
          Option(r.unprocessedItems().get(table))
            .map(
              _.asScala.toVector.flatMap(w => Option(w.putRequest()).map(p => fromSdk(p.item())))
            )
            .getOrElse(Vector.empty)
      }

  def query(
      table: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage] =
    if (limit < 1) Left(StorageError.Permanent("Query", s"limit must be >= 1, got $limit"))
    else
      attempt("Query") {
        val k = Expressions.keyCondition(schema, partitionValue, sortPrefix)
        val b = QueryRequest
          .builder()
          .tableName(table)
          .keyConditionExpression(k.expression)
          .limit(Integer.valueOf(limit))
          .consistentRead(java.lang.Boolean.TRUE)
        placeholders(k)(b.expressionAttributeNames(_), b.expressionAttributeValues(_))
        startAfter.foreach(s => b.exclusiveStartKey(toSdk(s.attributes)))
        val r = client.query(b.build())
        val items = r.items().asScala.toVector.map(fromSdk)
        val last =
          if (r.hasLastEvaluatedKey && !r.lastEvaluatedKey().isEmpty)
            ItemKey.of(schema, fromSdk(r.lastEvaluatedKey()))
          else None
        ItemPage(items, last)
      }
}

object DynamoDbItemStore {

  /**
   * A synchronous DynamoDB client for `region` with the URL-connection HTTP client and SDK retries
   * disabled (the shared `Retrier` owns retries). Credentials come from the SDK default provider
   * chain; none is configured here.
   */
  def client(region: String): DynamoDbClient =
    DynamoDbClient
      .builder()
      .region(Region.of(region))
      .httpClient(UrlConnectionHttpClient.create())
      .overrideConfiguration(
        ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry()).build()
      )
      .build()

  /**
   * The same client for runtime reads, with an SDK API-call timeout (`serving.read.timeout-ms`).
   */
  def client(region: String, apiCallTimeoutMillis: Long): DynamoDbClient =
    DynamoDbClient
      .builder()
      .region(Region.of(region))
      .httpClient(UrlConnectionHttpClient.create())
      .overrideConfiguration(
        ClientOverrideConfiguration
          .builder()
          .retryStrategy(AwsRetryStrategy.doNotRetry())
          .apiCallTimeout(java.time.Duration.ofMillis(apiCallTimeoutMillis))
          .build()
      )
      .build()

  final private class UnsupportedAttribute(message: String) extends RuntimeException(message)

  /** Error codes that signal throttling or a transient server condition. UNVERIFIED (report). */
  val TransientCodes: Set[String] = Set(
    "ProvisionedThroughputExceededException",
    "RequestLimitExceeded",
    "ThrottlingException",
    "InternalServerError",
    "ServiceUnavailable",
    "TransactionConflictException"
  )

  /**
   * Maps an exception to a [[StorageError]]: a failed condition is PreconditionFailed; throttling,
   * capacity, 5xx, and client I/O failures are transient; a missing table, an oversized item
   * collection, validation errors, and access errors are permanent.
   */
  def classify(operation: String, t: Throwable): StorageError = t match {
    case e: ConditionalCheckFailedException =>
      StorageError.PreconditionFailed(operation, message(e))
    case e @ (_: ProvisionedThroughputExceededException | _: RequestLimitExceededException |
        _: InternalServerErrorException) =>
      StorageError.Transient(operation, message(e.asInstanceOf[AwsServiceException]))
    case e: ResourceNotFoundException => StorageError.Permanent(operation, message(e))
    case e: ItemCollectionSizeLimitExceededException =>
      StorageError.Permanent(operation, message(e))
    case e: AwsServiceException =>
      val code = Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("")
      if (code == "ConditionalCheckFailedException")
        StorageError.PreconditionFailed(operation, message(e))
      else if (TransientCodes.contains(code) || e.statusCode() >= 500 || e.isThrottlingException)
        StorageError.Transient(operation, message(e))
      else StorageError.Permanent(operation, message(e))
    case e: ApiCallTimeoutException =>
      // Classified as any client exception is; the message names the timeout so a caller with a
      // typed Timeout (the job registry) can recognize it.
      val m = s"client: ApiCallTimeoutException: ${e.getMessage}"
      if (hasIoCause(e) || e.retryable()) StorageError.Transient(operation, m)
      else StorageError.Permanent(operation, m)
    case e: SdkClientException =>
      if (hasIoCause(e) || e.retryable())
        StorageError.Transient(operation, s"client: ${e.getMessage}")
      else StorageError.Permanent(operation, s"client: ${e.getMessage}")
    case e: SdkException         => StorageError.Permanent(operation, e.getMessage)
    case e: UnsupportedAttribute => StorageError.Permanent(operation, e.getMessage)
    case e: IOException          => StorageError.Transient(operation, e.toString)
    case e: UncheckedIOException => StorageError.Transient(operation, e.toString)
    case e => StorageError.Permanent(operation, s"${e.getClass.getSimpleName}: ${e.getMessage}")
  }

  def toSdk(v: AttributeValue): SdkValue = v match {
    case AttributeValue.S(s)    => SdkValue.builder().s(s).build()
    case AttributeValue.N(n)    => SdkValue.builder().n(n).build()
    case AttributeValue.Bool(b) => SdkValue.builder().bool(java.lang.Boolean.valueOf(b)).build()
  }

  def toSdk(attributes: Map[String, AttributeValue]): JMap[String, SdkValue] =
    attributes.map { case (k, v) => k -> toSdk(v) }.asJava

  /** The port value of an SDK value; types the ScholarChain tables never write are refused. */
  def fromSdk(v: SdkValue): Either[String, AttributeValue] =
    if (v.s() != null) Right(AttributeValue.S(v.s()))
    else if (v.n() != null) Right(AttributeValue.N(v.n()))
    else if (v.bool() != null) Right(AttributeValue.Bool(v.bool().booleanValue()))
    else Left(s"unsupported attribute type ${v.`type`()}")

  def fromSdk(item: JMap[String, SdkValue]): Item =
    Item(item.asScala.toMap.map { case (k, v) =>
      k -> fromSdk(v).fold(e => throw new UnsupportedAttribute(s"$k: $e"), identity)
    })

  private def placeholders(parts: RenderedExpression*)(
      setNames: JMap[String, String] => Any,
      setValues: JMap[String, SdkValue] => Any
  ): Unit = {
    val (names, values) = Expressions.placeholders(parts: _*)
    if (names.nonEmpty) setNames(names.asJava)
    if (values.nonEmpty) setValues(toSdk(values))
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

  private def attempt[A](operation: String)(body: => A): Either[StorageError, A] =
    try Right(body)
    catch { case e: Exception => Left(classify(operation, e)) }
}
