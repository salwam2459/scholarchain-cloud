package scholarchain.storage.ports

import java.io.{ByteArrayInputStream, InputStream}

/** A bucket and an object key. Bucket names come from configuration, never from code. */
final case class ObjectLocation(bucket: String, key: String) {
  override def toString: String = s"$bucket/$key"
}

/** The stored length and user metadata of an existing object (metadata keys are lower case). */
final case class ObjectHead(
    location: ObjectLocation,
    contentLength: Long,
    metadata: Map[String, String]
)

/**
 * A readable body of known length. `openStream` may be called more than once (each call starts at
 * byte 0); it may throw `java.io.IOException`.
 */
trait ObjectSource {
  def length: Long
  def openStream(): InputStream
}

object ObjectSource {
  def bytes(content: Array[Byte]): ObjectSource = new ObjectSource {
    private val copy = content.clone()
    def length: Long = copy.length.toLong
    def openStream(): InputStream = new ByteArrayInputStream(copy)
  }
}

/** An open multipart upload. */
final case class MultipartUpload(location: ObjectLocation, uploadId: String)

/** One uploaded part: its 1-based number, the store's entity tag, and its content hash. */
final case class UploadedPart(partNumber: Int, eTag: String, sha256: String)

/**
 * The ordinary object store port (S3 semantics, no SDK types). All content hashes are core content
 * hashes, `sha256:<64 lowercase hex>`; adapters convert them to the store's checksum encoding.
 *
 * Writes are create-only: there is no unconditional overwrite and no delete in this port. Cleanup
 * of stored objects is a human-approved operation outside the application (CLAUDE.md, data
 * destruction).
 */
trait ObjectStore {

  /** The object's length and metadata, or None when it does not exist. */
  def head(location: ObjectLocation): Either[StorageError, Option[ObjectHead]]

  /**
   * Creates the object only if no object exists under the key (conditional PUT, `If-None-Match:
   * *`). Returns [[StorageError.PreconditionFailed]] when an object exists, and
   * [[StorageError.Integrity]] when `body` does not hash to `sha256`.
   */
  def putIfAbsent(
      location: ObjectLocation,
      body: Array[Byte],
      sha256: String,
      metadata: Map[String, String]
  ): Either[StorageError, Unit]

  def createMultipartUpload(
      location: ObjectLocation,
      metadata: Map[String, String]
  ): Either[StorageError, MultipartUpload]

  /** Uploads one part; [[StorageError.Integrity]] when `body` does not hash to `sha256`. */
  def uploadPart(
      upload: MultipartUpload,
      partNumber: Int,
      body: Array[Byte],
      sha256: String
  ): Either[StorageError, UploadedPart]

  /**
   * Completes the upload only if no object exists under the key (`If-None-Match: *`). Returns
   * [[StorageError.PreconditionFailed]] when an object exists.
   */
  def completeMultipartUploadIfAbsent(
      upload: MultipartUpload,
      parts: Vector[UploadedPart]
  ): Either[StorageError, Unit]

  /** Abandons an open upload so that its parts are not retained. */
  def abortMultipartUpload(upload: MultipartUpload): Either[StorageError, Unit]

  /**
   * The whole object, or None when it does not exist. An object longer than `maxBytes` is refused
   * with [[StorageError.Permanent]] instead of being read into memory.
   */
  def read(location: ObjectLocation, maxBytes: Long): Either[StorageError, Option[Array[Byte]]]

  /** A stream over the object body. The caller closes it. */
  def openStream(location: ObjectLocation): Either[StorageError, InputStream]
}
