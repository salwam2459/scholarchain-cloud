package scholarchain.storage.dynamodb

import java.io.IOException

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue => SdkValue,
  ConditionalCheckFailedException,
  DynamoDbException,
  ProvisionedThroughputExceededException,
  ResourceNotFoundException
}

import scholarchain.storage.ports.{AttributeValue, Item}

/** Error classification and attribute conversion of the DynamoDB adapter. No network access. */
class DynamoDbItemStoreSpec extends AnyFunSuite {

  private def details(code: String) =
    AwsErrorDetails.builder().errorCode(code).errorMessage("m").build()

  private def generic(status: Int, code: String): Throwable =
    DynamoDbException
      .builder()
      .statusCode(status)
      .awsErrorDetails(details(code))
      .message("m")
      .build()

  private def kind(t: Throwable): String =
    DynamoDbItemStore.classify("op", t).getClass.getSimpleName

  test("a failed condition expression is PreconditionFailed, never retried") {
    val e = ConditionalCheckFailedException
      .builder()
      .statusCode(400)
      .awsErrorDetails(details("ConditionalCheckFailedException"))
      .message("m")
      .build()
    assert(kind(e) == "PreconditionFailed")
    assert(kind(generic(400, "ConditionalCheckFailedException")) == "PreconditionFailed")
  }

  test("throttling, capacity, and server errors are transient; client I/O failures are transient") {
    val capacity = ProvisionedThroughputExceededException
      .builder()
      .statusCode(400)
      .awsErrorDetails(details("ProvisionedThroughputExceededException"))
      .message("m")
      .build()
    assert(kind(capacity) == "Transient")
    Vector(
      400 -> "ThrottlingException",
      400 -> "RequestLimitExceeded",
      500 -> "InternalServerError",
      503 -> "ServiceUnavailable"
    ).foreach { case (s, c) => assert(kind(generic(s, c)) == "Transient", (s, c)) }
    assert(
      kind(SdkClientException.builder().message("io").cause(new IOException("reset")).build()) ==
        "Transient"
    )
  }

  test("a missing table, validation errors, and access errors are permanent") {
    val missing = ResourceNotFoundException
      .builder()
      .statusCode(400)
      .awsErrorDetails(details("ResourceNotFoundException"))
      .message("m")
      .build()
    assert(kind(missing) == "Permanent")
    assert(kind(generic(400, "ValidationException")) == "Permanent")
    assert(kind(generic(400, "AccessDeniedException")) == "Permanent")
    assert(kind(new IllegalStateException("bug")) == "Permanent")
  }

  test("port attribute values round-trip through SDK values; other SDK types are refused") {
    val item = Item(
      Map(
        "s" -> AttributeValue.S("text"),
        "n" -> AttributeValue.N("42"),
        "b" -> AttributeValue.Bool(true),
        "f" -> AttributeValue.Bool(false)
      )
    )
    assert(DynamoDbItemStore.fromSdk(DynamoDbItemStore.toSdk(item.attributes)) == item)
    assert(DynamoDbItemStore.fromSdk(SdkValue.builder().nul(java.lang.Boolean.TRUE).build()).isLeft)
  }
}
