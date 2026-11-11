package scholarchain.storage.objects

import java.io.{InputStream, IOException}
import java.security.MessageDigest

import scholarchain.core.Sha256
import scholarchain.storage.config.S3Limits
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/** The result of writing one versioned object. */
sealed trait WriteOutcome {
  def location: ObjectLocation
}

object WriteOutcome {

  /** The object did not exist and was created by this call. */
  final case class Stored(location: ObjectLocation, sha256: String, bytes: Long)
      extends WriteOutcome

  /** The same content (same hash and length) already existed; nothing was written. */
  final case class Unchanged(location: ObjectLocation, sha256: String, bytes: Long)
      extends WriteOutcome

  final case class Rejected(location: ObjectLocation, reason: RejectReason, detail: String)
      extends WriteOutcome
}

/**
 * Writes create-only, versioned objects with provenance metadata.
 *
 * Idempotency strategy (both mechanisms are used):
 *
 *   1. Hash comparison first: `HEAD` the key. When an object exists, its `sc-content-sha256` and
 *      `sc-content-length` metadata are compared with the new content. Equal means the write is a
 *      no-op ([[WriteOutcome.Unchanged]]) and the source is not even read when its hash is known in
 *      advance. Different (or missing ScholarChain metadata) is a [[RejectReason.KeyConflict]]: a
 *      versioned key is never overwritten.
 *   2. Conditional create: the write itself is `PUT` (or `CompleteMultipartUpload`) with
 *      `If-None-Match: *`, so a concurrent writer that wins the race between HEAD and PUT cannot be
 *      overwritten. On HTTP 412 the existing object is compared as in 1. The same path makes a
 *      retried PUT whose first response was lost resolve to Unchanged.
 *
 * Integrity: the body hash is computed while reading and compared with the producer's declared hash
 * (for example Spark's `ExportFile.sha256`) before the write is committed. The hash is also sent to
 * the store as the request checksum, so the store rejects a body corrupted in transit. A multipart
 * upload whose total hash does not match is aborted, never completed.
 *
 * Every store call runs under the shared [[Retrier]] (transient errors only, bounded attempts).
 */
final class VersionedObjectWriter(store: ObjectStore, retrier: Retrier, limits: S3Limits) {

  def write(
      location: ObjectLocation,
      source: ObjectSource,
      expectedSha256: Option[String],
      expectedLength: Option[Long],
      provenance: ObjectProvenance,
      onRetry: RetryAttempt => Unit
  ): WriteOutcome = {
    def reject(reason: RejectReason, detail: String) =
      WriteOutcome.Rejected(location, reason, detail)
    val length = source.length
    val keyBytes = location.key.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
    // Metadata is checked with the final hash later; this checks the provenance part early.
    val probe = ObjectMetadata.encode(StoredMetadata(Sha256.contentHash(""), length, provenance))
    val metadataErrors = ObjectMetadata.check(probe, limits.maxMetadataBytes)
    if (keyBytes > limits.maxKeyBytes)
      reject(RejectReason.InvalidKey, s"key is $keyBytes bytes, above ${limits.maxKeyBytes}")
    else if (metadataErrors.nonEmpty)
      reject(RejectReason.InvalidMetadata, metadataErrors.mkString("; "))
    else if (expectedSha256.exists(h => !Sha256.isContentHash(h)))
      reject(
        RejectReason.HashMismatch,
        s"declared hash is not a content hash: '${expectedSha256.get}'"
      )
    else if (expectedLength.exists(_ != length))
      reject(
        RejectReason.LengthMismatch,
        s"declared ${expectedLength.get} bytes, source has $length"
      )
    else if (length > limits.maxObjectBytes)
      reject(
        RejectReason.TooLarge,
        s"$length bytes, above max-object-bytes ${limits.maxObjectBytes}"
      )
    else
      retrier.run("HeadObject", onRetry)(store.head(location)) match {
        case Left(e) => reject(RejectReason.StoreFailure, e.describe)
        case Right(Some(existing)) =>
          expectedSha256 match {
            case Some(h) => compareExisting(existing, h, length)
            case None =>
              hashOf(source) match {
                case Left(detail) => reject(RejectReason.SourceUnreadable, detail)
                case Right((h, n)) =>
                  if (n != length)
                    reject(RejectReason.LengthMismatch, s"declared $length bytes, read $n")
                  else compareExisting(existing, h, n)
              }
          }
        case Right(None) =>
          if (length <= limits.singlePutMaxBytes)
            putSingle(location, source, expectedSha256, provenance, onRetry)
          else putMultipart(location, source, expectedSha256, provenance, onRetry)
      }
  }

  private def compareExisting(existing: ObjectHead, sha256: String, length: Long): WriteOutcome =
    ObjectMetadata.decode(existing.metadata) match {
      case Left(errors) =>
        WriteOutcome.Rejected(
          existing.location,
          RejectReason.KeyConflict,
          s"an object without valid ScholarChain metadata exists under the key: ${errors.mkString("; ")}"
        )
      case Right(m)
          if m.sha256 == sha256 && m.contentLength == length && existing.contentLength == length =>
        WriteOutcome.Unchanged(existing.location, sha256, length)
      case Right(m) =>
        WriteOutcome.Rejected(
          existing.location,
          RejectReason.KeyConflict,
          s"existing content ${m.sha256} (${m.contentLength} bytes) differs from new content $sha256 ($length bytes)"
        )
    }

  /** After a 412 (or a lost completion), the key holds something; decide by comparing it. */
  private def resolveExisting(
      location: ObjectLocation,
      sha256: String,
      length: Long,
      onRetry: RetryAttempt => Unit
  ) =
    retrier.run("HeadObject", onRetry)(store.head(location)) match {
      case Right(Some(existing)) => compareExisting(existing, sha256, length)
      case Right(None) =>
        WriteOutcome.Rejected(
          location,
          RejectReason.StoreFailure,
          "conditional write failed but no object exists"
        )
      case Left(e) => WriteOutcome.Rejected(location, RejectReason.StoreFailure, e.describe)
    }

  private def putSingle(
      location: ObjectLocation,
      source: ObjectSource,
      expected: Option[String],
      provenance: ObjectProvenance,
      onRetry: RetryAttempt => Unit
  ): WriteOutcome =
    readAll(source) match {
      case Left(detail) => WriteOutcome.Rejected(location, RejectReason.SourceUnreadable, detail)
      case Right(body) if body.length.toLong != source.length =>
        WriteOutcome.Rejected(
          location,
          RejectReason.LengthMismatch,
          s"declared ${source.length} bytes, read ${body.length}"
        )
      case Right(body) =>
        val sha = "sha256:" + Sha256.hex(body)
        if (expected.exists(_ != sha))
          WriteOutcome.Rejected(
            location,
            RejectReason.HashMismatch,
            s"declared ${expected.get}, content hashes to $sha"
          )
        else {
          val metadata = ObjectMetadata.encode(StoredMetadata(sha, body.length.toLong, provenance))
          retrier.run("PutObject", onRetry)(
            store.putIfAbsent(location, body, sha, metadata)
          ) match {
            case Right(()) => WriteOutcome.Stored(location, sha, body.length.toLong)
            case Left(_: StorageError.PreconditionFailed) =>
              resolveExisting(location, sha, body.length.toLong, onRetry)
            case Left(e: StorageError.Integrity) =>
              WriteOutcome.Rejected(location, RejectReason.HashMismatch, e.describe)
            case Left(e) => WriteOutcome.Rejected(location, RejectReason.StoreFailure, e.describe)
          }
        }
    }

  private def putMultipart(
      location: ObjectLocation,
      source: ObjectSource,
      expected: Option[String],
      provenance: ObjectProvenance,
      onRetry: RetryAttempt => Unit
  ): WriteOutcome = {
    val partBytes = limits.multipartPartBytes
    val partCount = (source.length + partBytes - 1) / partBytes
    if (partCount > limits.maxParts.toLong)
      return WriteOutcome.Rejected(
        location,
        RejectReason.TooLarge,
        s"${source.length} bytes need $partCount parts of $partBytes, above max-parts ${limits.maxParts}"
      )
    // The final hash is unknown until every part is read, so the upload's metadata cannot carry it.
    // S3 metadata is fixed at CreateMultipartUpload; the declared hash is used when present and the
    // upload is aborted if the content disagrees. Without a declared hash the source is hashed first.
    val declared: Either[String, String] = expected match {
      case Some(h) => Right(h)
      case None    => hashOf(source).map(_._1)
    }
    declared match {
      case Left(detail) => WriteOutcome.Rejected(location, RejectReason.SourceUnreadable, detail)
      case Right(sha) =>
        val metadata = ObjectMetadata.encode(StoredMetadata(sha, source.length, provenance))
        retrier.run("CreateMultipartUpload", onRetry)(
          store.createMultipartUpload(location, metadata)
        ) match {
          case Left(e) => WriteOutcome.Rejected(location, RejectReason.StoreFailure, e.describe)
          case Right(upload) =>
            val result = uploadParts(upload, source, partBytes, onRetry) match {
              case Left(rejected) => rejected
              case Right((parts, computed, read)) =>
                if (read != source.length)
                  WriteOutcome.Rejected(
                    location,
                    RejectReason.LengthMismatch,
                    s"declared ${source.length} bytes, read $read"
                  )
                else if (computed != sha)
                  WriteOutcome.Rejected(
                    location,
                    RejectReason.HashMismatch,
                    s"declared $sha, content hashes to $computed"
                  )
                else
                  retrier.run("CompleteMultipartUpload", onRetry)(
                    store.completeMultipartUploadIfAbsent(upload, parts)
                  ) match {
                    case Right(()) => WriteOutcome.Stored(location, sha, read)
                    case Left(_: StorageError.PreconditionFailed) |
                        Left(_: StorageError.NotFound) =>
                      resolveExisting(location, sha, read, onRetry)
                    case Left(e) =>
                      WriteOutcome.Rejected(location, RejectReason.StoreFailure, e.describe)
                  }
            }
            result match {
              case _: WriteOutcome.Stored => result
              case other                  =>
                // Never leave parts behind; a failed abort is reported with the outcome.
                retrier.run("AbortMultipartUpload", onRetry)(
                  store.abortMultipartUpload(upload)
                ) match {
                  case Right(()) | Left(_: StorageError.NotFound) => other
                  case Left(e) =>
                    other match {
                      case r: WriteOutcome.Rejected =>
                        r.copy(detail = s"${r.detail}; abort failed: ${e.describe}")
                      case kept => kept
                    }
                }
            }
        }
    }
  }

  private def uploadParts(
      upload: MultipartUpload,
      source: ObjectSource,
      partBytes: Long,
      onRetry: RetryAttempt => Unit
  ): Either[WriteOutcome.Rejected, (Vector[UploadedPart], String, Long)] = {
    val location = upload.location
    val total = MessageDigest.getInstance("SHA-256")
    val parts = Vector.newBuilder[UploadedPart]
    var read = 0L
    var number = 0
    var failure: Option[WriteOutcome.Rejected] = None
    try {
      val in = source.openStream()
      try {
        var done = false
        while (!done && failure.isEmpty) {
          val chunk = readUpTo(in, partBytes.toInt)
          if (chunk.isEmpty) done = true
          else {
            number += 1
            read += chunk.length
            total.update(chunk)
            if (read > source.length) {
              failure = Some(
                WriteOutcome.Rejected(
                  location,
                  RejectReason.LengthMismatch,
                  s"source is longer than ${source.length} bytes"
                )
              )
            } else {
              val sha = "sha256:" + Sha256.hex(chunk)
              retrier.run("UploadPart", onRetry)(
                store.uploadPart(upload, number, chunk, sha)
              ) match {
                case Right(p) => parts += p
                case Left(e: StorageError.Integrity) =>
                  failure = Some(
                    WriteOutcome.Rejected(location, RejectReason.HashMismatch, e.describe)
                  )
                case Left(e) =>
                  failure = Some(
                    WriteOutcome.Rejected(location, RejectReason.StoreFailure, e.describe)
                  )
              }
            }
          }
        }
      } finally in.close()
    } catch {
      case e: IOException =>
        failure = Some(
          WriteOutcome.Rejected(
            location,
            RejectReason.SourceUnreadable,
            s"${e.getClass.getSimpleName}: ${e.getMessage}"
          )
        )
    }
    failure.toLeft((parts.result(), "sha256:" + hexOf(total.digest()), read))
  }

  /** Reads at most `source.length + 1` bytes so that a source longer than declared is detected. */
  private def readAll(source: ObjectSource): Either[String, Array[Byte]] =
    try {
      val in = source.openStream()
      try Right(readUpTo(in, math.min(Int.MaxValue.toLong - 8, source.length + 1).toInt))
      finally in.close()
    } catch { case e: IOException => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}") }

  private def hashOf(source: ObjectSource): Either[String, (String, Long)] =
    try {
      val digest = MessageDigest.getInstance("SHA-256")
      val in = source.openStream()
      var n = 0L
      try {
        val buf = new Array[Byte](1 << 16)
        var r = in.read(buf)
        while (r >= 0) { if (r > 0) { digest.update(buf, 0, r); n += r }; r = in.read(buf) }
      } finally in.close()
      Right(("sha256:" + hexOf(digest.digest()), n))
    } catch { case e: IOException => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}") }

  private def readUpTo(in: InputStream, max: Int): Array[Byte] = {
    val out = new java.io.ByteArrayOutputStream(math.min(max, 1 << 20))
    val buf = new Array[Byte](math.min(max, 1 << 16).max(1))
    var remaining = max
    var r = 0
    while (remaining > 0 && { r = in.read(buf, 0, math.min(buf.length, remaining)); r >= 0 }) {
      out.write(buf, 0, r); remaining -= r
    }
    out.toByteArray
  }

  private def hexOf(digest: Array[Byte]): String = digest.map(b => f"${b & 0xff}%02x").mkString
}
