package scholarchain.storage.s3

import java.io.{InputStream, IOException, UncheckedIOException}
import java.util.Base64

import scala.jdk.CollectionConverters._

import software.amazon.awssdk.awscore.exception.AwsServiceException
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration
import software.amazon.awssdk.core.exception.{SdkClientException, SdkException}
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model._

import scholarchain.storage.ports.{MultipartUpload => PortUpload, _}

/**
 * The ordinary S3 adapter of the [[ObjectStore]] port (AWS SDK for Java v2, synchronous client).
 *
 *   - Create-only writes: `PutObject` and `CompleteMultipartUpload` carry `If-None-Match: *`.
 *   - Integrity: `PutObject` and `UploadPart` carry the SHA-256 checksum (`x-amz-checksum-sha256`)
 *     of the body, and the upload is created with checksum algorithm SHA256, so S3 rejects a body
 *     that does not match (`BadDigest`, mapped to [[StorageError.Integrity]]).
 *   - Retries: the client is built without SDK retries ([[S3ObjectStore.client]]), so the shared
 *     bounded `Retrier` is the only retry layer and every retry reaches the run ledger.
 */
final class S3ObjectStore(client: S3Client) extends ObjectStore {
  import S3ObjectStore._

  def head(location: ObjectLocation): Either[StorageError, Option[ObjectHead]] =
    attempt("HeadObject") {
      val r = client.headObject(
        HeadObjectRequest.builder().bucket(location.bucket).key(location.key).build()
      )
      Some(ObjectHead(location, r.contentLength(), r.metadata().asScala.toMap))
    } match {
      case Left(_: StorageError.NotFound) => Right(None)
      case other                          => other
    }

  def putIfAbsent(
      location: ObjectLocation,
      body: Array[Byte],
      sha256: String,
      metadata: Map[String, String]
  ): Either[StorageError, Unit] =
    checksum(sha256, "PutObject").flatMap { c =>
      attempt("PutObject") {
        client.putObject(
          PutObjectRequest
            .builder()
            .bucket(location.bucket)
            .key(location.key)
            .ifNoneMatch("*")
            .contentLength(body.length.toLong)
            .checksumSHA256(c)
            .metadata(metadata.asJava)
            .build(),
          RequestBody.fromBytes(body)
        )
        ()
      }
    }

  def createMultipartUpload(
      location: ObjectLocation,
      metadata: Map[String, String]
  ): Either[StorageError, PortUpload] =
    attempt("CreateMultipartUpload") {
      val r = client.createMultipartUpload(
        CreateMultipartUploadRequest
          .builder()
          .bucket(location.bucket)
          .key(location.key)
          .checksumAlgorithm(ChecksumAlgorithm.SHA256)
          .metadata(metadata.asJava)
          .build()
      )
      PortUpload(location, r.uploadId())
    }

  def uploadPart(
      upload: PortUpload,
      partNumber: Int,
      body: Array[Byte],
      sha256: String
  ): Either[StorageError, UploadedPart] =
    checksum(sha256, "UploadPart").flatMap { c =>
      attempt("UploadPart") {
        val r = client.uploadPart(
          UploadPartRequest
            .builder()
            .bucket(upload.location.bucket)
            .key(upload.location.key)
            .uploadId(upload.uploadId)
            .partNumber(partNumber)
            .contentLength(body.length.toLong)
            .checksumSHA256(c)
            .build(),
          RequestBody.fromBytes(body)
        )
        UploadedPart(partNumber, r.eTag(), sha256)
      }
    }

  def completeMultipartUploadIfAbsent(
      upload: PortUpload,
      parts: Vector[UploadedPart]
  ): Either[StorageError, Unit] = {
    val completed = parts.map { p =>
      checksum(p.sha256, "CompleteMultipartUpload").map(c =>
        CompletedPart.builder().partNumber(p.partNumber).eTag(p.eTag).checksumSHA256(c).build()
      )
    }
    completed.collectFirst { case Left(e) => e } match {
      case Some(e) => Left(e)
      case None =>
        attempt("CompleteMultipartUpload") {
          client.completeMultipartUpload(
            CompleteMultipartUploadRequest
              .builder()
              .bucket(upload.location.bucket)
              .key(upload.location.key)
              .uploadId(upload.uploadId)
              .ifNoneMatch("*")
              .multipartUpload(
                CompletedMultipartUpload
                  .builder()
                  .parts(completed.collect { case Right(p) => p }.asJava)
                  .build()
              )
              .build()
          )
          ()
        }
    }
  }

  def abortMultipartUpload(upload: PortUpload): Either[StorageError, Unit] =
    attempt("AbortMultipartUpload") {
      client.abortMultipartUpload(
        AbortMultipartUploadRequest
          .builder()
          .bucket(upload.location.bucket)
          .key(upload.location.key)
          .uploadId(upload.uploadId)
          .build()
      )
      ()
    }

  def read(location: ObjectLocation, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
    attempt("GetObject") {
      val in = client.getObject(
        GetObjectRequest.builder().bucket(location.bucket).key(location.key).build()
      )
      try {
        val length = in.response().contentLength()
        if (length != null && length.longValue() > maxBytes) {
          in.abort()
          throw new ObjectTooLarge(s"${location} is $length bytes, above $maxBytes")
        }
        val body = in.readNBytes(math.min(maxBytes + 1, Int.MaxValue.toLong - 16).toInt)
        if (body.length.toLong > maxBytes)
          throw new ObjectTooLarge(s"$location is above $maxBytes bytes")
        Some(body)
      } finally in.close()
    } match {
      case Left(_: StorageError.NotFound) => Right(None)
      case other                          => other
    }

  def openStream(location: ObjectLocation): Either[StorageError, InputStream] =
    attempt("GetObject") {
      client.getObject(
        GetObjectRequest.builder().bucket(location.bucket).key(location.key).build()
      ): InputStream
    }
}

object S3ObjectStore {

  /**
   * A synchronous S3 client for `region` with the URL-connection HTTP client and SDK retries
   * disabled (the shared `Retrier` owns retries). Credentials come from the SDK default provider
   * chain; none is configured here.
   */
  def client(region: String): S3Client =
    S3Client
      .builder()
      .region(Region.of(region))
      .httpClient(UrlConnectionHttpClient.create())
      .overrideConfiguration(
        ClientOverrideConfiguration.builder().retryStrategy(AwsRetryStrategy.doNotRetry()).build()
      )
      .build()

  final private class ObjectTooLarge(message: String) extends RuntimeException(message)

  /**
   * HTTP status codes treated as transient (timeouts, conditional-write conflicts, throttling,
   * server errors). UNVERIFIED against current S3 documentation in Phase 7 chunk A (see the
   * report).
   */
  val TransientStatus: Set[Int] = Set(408, 409, 429, 500, 502, 503, 504)

  /** S3 error codes that signal throttling or a transient server condition. */
  val TransientCodes: Set[String] =
    Set(
      "SlowDown",
      "RequestTimeout",
      "RequestTimeTooSkewed",
      "InternalError",
      "ServiceUnavailable",
      "ConditionalRequestConflict"
    )

  /** S3 error codes that signal a checksum mismatch of the request body. */
  val IntegrityCodes: Set[String] = Set("BadDigest", "InvalidDigest", "XAmzContentSHA256Mismatch")

  /**
   * Maps an exception to a [[StorageError]]. 412 is a failed `If-None-Match` precondition; 404 (or
   * `NoSuchKey`, `NoSuchUpload`) is not found; 409 `ConditionalRequestConflict` (a concurrent
   * conditional write), throttling, and 5xx are transient; client-side I/O failures are transient.
   */
  def classify(operation: String, t: Throwable): StorageError = t match {
    case e: AwsServiceException =>
      val code = Option(e.awsErrorDetails()).flatMap(d => Option(d.errorCode())).getOrElse("")
      val status = e.statusCode()
      val message =
        s"HTTP $status $code: ${Option(e.awsErrorDetails()).flatMap(d => Option(d.errorMessage())).getOrElse(e.getMessage)}"
      if (status == 412 || code == "PreconditionFailed")
        StorageError.PreconditionFailed(operation, message)
      else if (IntegrityCodes.contains(code)) StorageError.Integrity(operation, message)
      else if (status == 404 || code == "NoSuchKey" || code == "NoSuchUpload" || code == "NotFound")
        StorageError.NotFound(operation, message)
      else if (
        TransientStatus.contains(status) || TransientCodes.contains(code) || e.isThrottlingException
      )
        StorageError.Transient(operation, message)
      else StorageError.Permanent(operation, message)
    case e: SdkClientException =>
      if (hasIoCause(e) || e.retryable())
        StorageError.Transient(operation, s"client: ${e.getMessage}")
      else StorageError.Permanent(operation, s"client: ${e.getMessage}")
    case e: SdkException   => StorageError.Permanent(operation, e.getMessage)
    case e: ObjectTooLarge => StorageError.Permanent(operation, e.getMessage)
    case e: IOException =>
      StorageError.Transient(operation, s"${e.getClass.getSimpleName}: ${e.getMessage}")
    case e: UncheckedIOException =>
      StorageError.Transient(operation, s"${e.getClass.getSimpleName}: ${e.getMessage}")
    case e => StorageError.Permanent(operation, s"${e.getClass.getSimpleName}: ${e.getMessage}")
  }

  /** The base64 SHA-256 digest S3 expects, from a core content hash. */
  def checksumOf(sha256: String): Either[String, String] =
    if (!scholarchain.core.Sha256.isContentHash(sha256)) Left(s"not a content hash: '$sha256'")
    else {
      val hex = sha256.stripPrefix("sha256:")
      val bytes = hex.grouped(2).map(h => Integer.parseInt(h, 16).toByte).toArray
      Right(Base64.getEncoder.encodeToString(bytes))
    }

  private def checksum(sha256: String, operation: String): Either[StorageError, String] =
    checksumOf(sha256).left.map(StorageError.Permanent(operation, _))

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
