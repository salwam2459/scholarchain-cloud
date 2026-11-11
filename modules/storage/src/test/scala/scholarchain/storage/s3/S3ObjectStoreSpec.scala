package scholarchain.storage.s3

import java.io.IOException

import org.scalatest.funsuite.AnyFunSuite

import software.amazon.awssdk.awscore.exception.AwsErrorDetails
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.s3.model.S3Exception

import scholarchain.core.Sha256
import scholarchain.storage.ports.StorageError

/** Error classification and checksum encoding of the S3 adapter. No network access. */
class S3ObjectStoreSpec extends AnyFunSuite {

  private def s3(status: Int, code: String): Throwable =
    S3Exception
      .builder()
      .statusCode(status)
      .awsErrorDetails(AwsErrorDetails.builder().errorCode(code).errorMessage("m").build())
      .message("m")
      .build()

  private def kind(t: Throwable): String = S3ObjectStore.classify("op", t).getClass.getSimpleName

  test("a failed If-None-Match precondition is PreconditionFailed, not a retry") {
    assert(kind(s3(412, "PreconditionFailed")) == "PreconditionFailed")
  }

  test("throttling, 5xx, and conditional-write conflicts are transient") {
    Vector(
      503 -> "SlowDown",
      500 -> "InternalError",
      409 -> "ConditionalRequestConflict",
      429 -> "TooManyRequests",
      400 -> "RequestTimeout"
    )
      .foreach { case (s, c) => assert(kind(s3(s, c)) == "Transient", (s, c)) }
    assert(
      kind(
        SdkClientException.builder().message("io").cause(new IOException("reset")).build()
      ) == "Transient"
    )
  }

  test("checksum mismatches are integrity errors; 404 is not found; access errors are permanent") {
    assert(kind(s3(400, "BadDigest")) == "Integrity")
    assert(kind(s3(404, "NoSuchKey")) == "NotFound")
    assert(kind(s3(404, "NoSuchUpload")) == "NotFound")
    assert(kind(s3(403, "AccessDenied")) == "Permanent")
    assert(kind(s3(400, "InvalidRequest")) == "Permanent")
    assert(kind(new IllegalStateException("bug")) == "Permanent")
    assert(
      StorageError.Transient("a", "b").transient && !StorageError.Permanent("a", "b").transient
    )
  }

  test("content hashes are sent as base64 SHA-256 checksums") {
    // SHA-256 of the empty string, base64 (RFC 4648).
    assert(
      S3ObjectStore.checksumOf(Sha256.contentHash("")) == Right(
        "47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="
      )
    )
    assert(S3ObjectStore.checksumOf("sha256:xyz").isLeft)
  }
}
