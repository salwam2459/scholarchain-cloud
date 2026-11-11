package scholarchain.storage.fakes

import java.io.{ByteArrayInputStream, InputStream}

import scala.collection.mutable

import scholarchain.core.Sha256
import scholarchain.storage.ports._

/**
 * An in-process [[ObjectStore]] with S3's create-only semantics: `If-None-Match: *` writes fail
 * with PreconditionFailed when the key exists, and bodies that do not hash to the declared checksum
 * fail with Integrity (S3 `BadDigest`). Faults can be queued per operation, and every call is
 * logged so tests can assert that a no-op reload made no write.
 */
class InMemoryObjectStore extends ObjectStore {
  final case class Stored(body: Array[Byte], metadata: Map[String, String])
  final case class Open(
      location: ObjectLocation,
      metadata: Map[String, String],
      parts: mutable.Map[Int, (Array[Byte], String)]
  )

  val objects: mutable.Map[ObjectLocation, Stored] = mutable.LinkedHashMap.empty
  val uploads: mutable.Map[String, Open] = mutable.LinkedHashMap.empty
  val aborted: mutable.Buffer[String] = mutable.Buffer.empty
  val calls: mutable.Buffer[String] = mutable.Buffer.empty
  private val faults = mutable.Map.empty[String, mutable.Queue[StorageError]]
  private var nextUpload = 0

  /** The next `times` calls of `operation` fail with `error` (before any effect). */
  def failNext(operation: String, error: StorageError, times: Int = 1): Unit =
    faults.getOrElseUpdate(operation, mutable.Queue.empty).enqueueAll(Vector.fill(times)(error))

  /** Places an object directly (for example a foreign object without ScholarChain metadata). */
  def seed(location: ObjectLocation, body: Array[Byte], metadata: Map[String, String]): Unit =
    objects(location) = Stored(body.clone(), metadata)

  def count(operation: String): Int = calls.count(_ == operation)

  def bodyOf(location: ObjectLocation): Option[Array[Byte]] =
    objects.get(location).map(_.body.clone())

  private def call[A](
      operation: String
  )(body: => Either[StorageError, A]): Either[StorageError, A] = {
    calls += operation
    faults.get(operation).filter(_.nonEmpty) match {
      case Some(q) => Left(q.dequeue())
      case None    => body
    }
  }

  private def hash(b: Array[Byte]) = "sha256:" + Sha256.hex(b)

  def head(location: ObjectLocation): Either[StorageError, Option[ObjectHead]] =
    call("HeadObject")(
      Right(objects.get(location).map(s => ObjectHead(location, s.body.length.toLong, s.metadata)))
    )

  def putIfAbsent(
      location: ObjectLocation,
      body: Array[Byte],
      sha256: String,
      metadata: Map[String, String]
  ) =
    call("PutObject") {
      if (hash(body) != sha256) Left(StorageError.Integrity("PutObject", "BadDigest"))
      else if (objects.contains(location)) Left(StorageError.PreconditionFailed("PutObject", "412"))
      else { objects(location) = Stored(body.clone(), metadata); Right(()) }
    }

  def createMultipartUpload(location: ObjectLocation, metadata: Map[String, String]) =
    call("CreateMultipartUpload") {
      nextUpload += 1
      val id = s"upload-$nextUpload"
      uploads(id) = Open(location, metadata, mutable.Map.empty)
      Right(MultipartUpload(location, id))
    }

  def uploadPart(upload: MultipartUpload, partNumber: Int, body: Array[Byte], sha256: String) =
    call("UploadPart") {
      uploads.get(upload.uploadId) match {
        case None => Left(StorageError.NotFound("UploadPart", "NoSuchUpload"))
        case Some(_) if hash(body) != sha256 =>
          Left(StorageError.Integrity("UploadPart", "BadDigest"))
        case Some(open) =>
          open.parts(partNumber) = (body.clone(), sha256)
          Right(UploadedPart(partNumber, s"etag-$partNumber", sha256))
      }
    }

  def completeMultipartUploadIfAbsent(upload: MultipartUpload, parts: Vector[UploadedPart]) =
    call("CompleteMultipartUpload") {
      uploads.get(upload.uploadId) match {
        case None => Left(StorageError.NotFound("CompleteMultipartUpload", "NoSuchUpload"))
        case Some(open) if objects.contains(open.location) =>
          Left(StorageError.PreconditionFailed("CompleteMultipartUpload", "412"))
        case Some(open) =>
          val body = parts.sortBy(_.partNumber).flatMap(p => open.parts(p.partNumber)._1).toArray
          objects(open.location) = Stored(body, open.metadata)
          uploads.remove(upload.uploadId)
          Right(())
      }
    }

  def abortMultipartUpload(upload: MultipartUpload) =
    call("AbortMultipartUpload") {
      aborted += upload.uploadId
      uploads.remove(upload.uploadId) match {
        case Some(_) => Right(())
        case None    => Left(StorageError.NotFound("AbortMultipartUpload", "NoSuchUpload"))
      }
    }

  def read(location: ObjectLocation, maxBytes: Long) =
    call("GetObject") {
      objects.get(location) match {
        case None => Right(None)
        case Some(s) if s.body.length.toLong > maxBytes =>
          Left(StorageError.Permanent("GetObject", "too large"))
        case Some(s) => Right(Some(s.body.clone()))
      }
    }

  def openStream(location: ObjectLocation): Either[StorageError, InputStream] =
    call("GetObject") {
      objects.get(location) match {
        case None    => Left(StorageError.NotFound("GetObject", "NoSuchKey"))
        case Some(s) => Right(new ByteArrayInputStream(s.body.clone()))
      }
    }
}

/** An in-memory ledger; `failWith` makes every record call fail. */
final class InMemoryLedger extends LoadLedger {
  val events: mutable.Buffer[LoadEvent] = mutable.Buffer.empty
  var failWith: Option[StorageError] = None
  def record(event: LoadEvent): Either[StorageError, Unit] =
    failWith match {
      case Some(e) => Left(e)
      case None    => events += event; Right(())
    }
}

/** A run directory held in memory: relative path to bytes. */
final class InMemoryRunDirectory(val files: mutable.Map[String, Array[Byte]]) extends RunDirectory {
  def describe: String = "memory:run"
  def source(relativePath: String): Either[StorageError, Option[ObjectSource]] =
    Right(files.get(relativePath).map(ObjectSource.bytes))
}
