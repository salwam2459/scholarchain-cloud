package scholarchain.storage.neptune

import java.io.IOException

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.core.document.Document
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.neptunedata.model.{
  BadRequestException,
  NeptunedataException,
  ReadOnlyViolationException,
  ThrottlingException
}

import scholarchain.storage.ports.LoadErrorEntry

/** Error classification and payload parsing of the Neptune adapters. No network access. */
class NeptuneDataSpec extends AnyFunSuite {
  private def details(code: String) =
    AwsErrorDetails.builder().errorCode(code).errorMessage("m").build()

  private def kind(t: Throwable): String = NeptuneData.classify("op", t).getClass.getSimpleName

  test("throttling, 5xx, transient codes, and client I/O failures are transient") {
    val throttled =
      ThrottlingException
        .builder()
        .statusCode(429)
        .awsErrorDetails(details("ThrottlingException"))
        .build()
    assert(kind(throttled) == "Transient")
    val server =
      NeptunedataException
        .builder()
        .statusCode(500)
        .awsErrorDetails(details("InternalFailureException"))
        .build()
    assert(kind(server) == "Transient")
    val io = SdkClientException.builder().message("reset").cause(new IOException("reset")).build()
    assert(kind(io) == "Transient")
  }

  test("bad requests and read-only violations are permanent, never retried") {
    val bad = BadRequestException
      .builder()
      .statusCode(400)
      .awsErrorDetails(details("BadRequestException"))
      .build()
    assert(kind(bad) == "Permanent")
    val ro = ReadOnlyViolationException
      .builder()
      .statusCode(400)
      .awsErrorDetails(details("ReadOnlyViolationException"))
      .build()
    assert(kind(ro) == "Permanent")
  }

  test("the loader status payload is parsed, including the error log") {
    val payload = ujson.read(
      """{"overallStatus": {"status": "LOAD_FAILED", "totalRecords": 12, "parsingErrors": 1,
        |  "datatypeMismatchErrors": 0, "insertErrors": 2},
        | "errors": {"errorLogs": [{"errorCode": "PARSING_ERROR", "errorMessage": "bad",
        |  "fileName": "s3://b/k.csv", "recordNum": 3}]}}""".stripMargin
    )
    val s = NeptuneData.statusOf("id-1", payload).fold(e => fail(e.describe), identity)
    assert(s.status == "LOAD_FAILED" && s.totalRecords == 12 && s.insertErrors == 2)
    assert(s.errors == Vector(LoadErrorEntry("PARSING_ERROR", "bad", "s3://b/k.csv", 3)))
    assert(NeptuneData.statusOf("id-1", ujson.Obj("other" -> 1)).isLeft)
  }

  test("SDK documents convert to JSON") {
    val d = Document
      .mapBuilder()
      .putString("s", "x")
      .putNumber("n", 3)
      .putBoolean("b", true)
      .putNull("z")
      .putList("l", java.util.List.of(Document.fromString("a")))
      .build()
    assert(
      NeptuneData.json(d) ==
        ujson.Obj("b" -> true, "l" -> ujson.Arr("a"), "n" -> 3, "s" -> "x", "z" -> ujson.Null)
    )
  }
}
