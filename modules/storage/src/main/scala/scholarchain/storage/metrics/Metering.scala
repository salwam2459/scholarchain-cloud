package scholarchain.storage.metrics

import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

import scala.collection.mutable

import scholarchain.storage.ports._
import scholarchain.storage.vectors.VectorMetadataSchema

/** A monotonic clock in nanoseconds. Tests inject a scripted one. */
trait Ticker {
  def nanos(): Long
}

object Ticker {
  val system: Ticker = () => System.nanoTime()

  def millisSince(ticker: Ticker, startNanos: Long): Long =
    math.max(0L, (ticker.nanos() - startNanos) / 1000000L)
}

/**
 * Counts the S3 Vectors requests that pass through: calls, vectors, and the estimated request bytes
 * of every PutVectors call (key bytes, 4 bytes per component, and the metadata estimate of
 * [[VectorMetadataSchema.sizes]]). Failed calls are counted too (they are billed requests).
 */
final class MeteredVectorStore(underlying: VectorStore) extends VectorStore {
  val putRequests = new AtomicLong
  val putVectors = new AtomicLong
  val putBytes = new AtomicLong
  val getRequests = new AtomicLong
  val getKeys = new AtomicLong

  def get(indexName: String, keys: Vector[String]): Either[StorageError, Vector[ExistingVector]] = {
    getRequests.incrementAndGet()
    getKeys.addAndGet(keys.size.toLong)
    underlying.get(indexName, keys)
  }

  def put(indexName: String, vectors: Vector[StoredVector]): Either[StorageError, Unit] = {
    putRequests.incrementAndGet()
    putVectors.addAndGet(vectors.size.toLong)
    putBytes.addAndGet(vectors.map(MeteredVectorStore.estimatedBytes).sum)
    underlying.put(indexName, vectors)
  }
}

object MeteredVectorStore {

  /** Estimated logical bytes of one vector: key, 4 per float32 component, and metadata. */
  def estimatedBytes(v: StoredVector): Long =
    v.key.length.toLong + 4L * v.data.size +
      VectorMetadataSchema.sizes(v.metadata, Set.empty)._1.toLong
}

/**
 * Counts ordinary S3 requests and bytes that pass through, and the objects this process created (a
 * successful conditional PUT or multipart completion).
 */
final class MeteredObjectStore(underlying: ObjectStore) extends ObjectStore {
  val headRequests = new AtomicLong
  val putRequests = new AtomicLong
  val multipartUploads = new AtomicLong
  val partRequests = new AtomicLong
  val completeRequests = new AtomicLong
  val readRequests = new AtomicLong
  val objectsCreated = new AtomicLong
  val bytesUploaded = new AtomicLong
  val bytesCreated = new AtomicLong
  val bytesRead = new AtomicLong
  private val pendingBytes = mutable.Map.empty[String, Long]

  def head(location: ObjectLocation): Either[StorageError, Option[ObjectHead]] = {
    headRequests.incrementAndGet()
    underlying.head(location)
  }

  def putIfAbsent(
      location: ObjectLocation,
      body: Array[Byte],
      sha256: String,
      metadata: Map[String, String]
  ): Either[StorageError, Unit] = {
    putRequests.incrementAndGet()
    bytesUploaded.addAndGet(body.length.toLong)
    val r = underlying.putIfAbsent(location, body, sha256, metadata)
    if (r.isRight) { objectsCreated.incrementAndGet(); bytesCreated.addAndGet(body.length.toLong) }
    r
  }

  def createMultipartUpload(
      location: ObjectLocation,
      metadata: Map[String, String]
  ): Either[StorageError, MultipartUpload] = {
    multipartUploads.incrementAndGet()
    underlying.createMultipartUpload(location, metadata)
  }

  def uploadPart(
      upload: MultipartUpload,
      partNumber: Int,
      body: Array[Byte],
      sha256: String
  ): Either[StorageError, UploadedPart] = {
    partRequests.incrementAndGet()
    bytesUploaded.addAndGet(body.length.toLong)
    val r = underlying.uploadPart(upload, partNumber, body, sha256)
    if (r.isRight) synchronized {
      pendingBytes(upload.uploadId) = pendingBytes.getOrElse(upload.uploadId, 0L) + body.length
    }
    r
  }

  def completeMultipartUploadIfAbsent(
      upload: MultipartUpload,
      parts: Vector[UploadedPart]
  ): Either[StorageError, Unit] = {
    completeRequests.incrementAndGet()
    val r = underlying.completeMultipartUploadIfAbsent(upload, parts)
    val n = synchronized(pendingBytes.remove(upload.uploadId).getOrElse(0L))
    if (r.isRight) { objectsCreated.incrementAndGet(); bytesCreated.addAndGet(n) }
    r
  }

  def abortMultipartUpload(upload: MultipartUpload): Either[StorageError, Unit] = {
    synchronized(pendingBytes.remove(upload.uploadId))
    underlying.abortMultipartUpload(upload)
  }

  def read(location: ObjectLocation, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] = {
    readRequests.incrementAndGet()
    val r = underlying.read(location, maxBytes)
    r.foreach(_.foreach(b => bytesRead.addAndGet(b.length.toLong)))
    r
  }

  def openStream(location: ObjectLocation): Either[StorageError, InputStream] = {
    readRequests.incrementAndGet()
    underlying.openStream(location)
  }

  /** Every request that S3 bills as a write-class request (PUT, POST, multipart calls). */
  def writeRequests: Long =
    putRequests.get + multipartUploads.get + partRequests.get + completeRequests.get
}

/**
 * Forwards every event to `underlying` and tallies rejects by reason and retries by operation, so
 * the run summary and the ledger agree by construction.
 */
final class CountingLedger(underlying: LoadLedger) extends LoadLedger {
  private val rejects = mutable.LinkedHashMap.empty[String, Long]
  private val retries = mutable.LinkedHashMap.empty[String, Long]
  private var recorded = 0L

  def record(event: LoadEvent): Either[StorageError, Unit] = {
    synchronized {
      recorded += 1
      event match {
        case r: LoadEvent.Rejected =>
          rejects(r.reason.wire) = rejects.getOrElse(r.reason.wire, 0L) + 1
        case r: LoadEvent.Retried =>
          retries(r.operation) = retries.getOrElse(r.operation, 0L) + 1
        case _ => ()
      }
    }
    underlying.record(event)
  }

  override def flush(): Either[StorageError, Unit] = underlying.flush()

  def rejectsByReason: Map[String, Long] = synchronized(rejects.toMap)
  def retriesByOperation: Map[String, Long] = synchronized(retries.toMap)
  def events: Long = synchronized(recorded)
}

/** Latency statistics of a sample set (nearest-rank percentiles), in milliseconds. */
final case class LatencyStats(
    count: Int,
    minMillis: Double,
    p50Millis: Double,
    p95Millis: Double,
    maxMillis: Double
)

object LatencyStats {
  implicit val rw: upickle.default.ReadWriter[LatencyStats] = upickle.default.macroRW

  def of(samples: Vector[Double]): LatencyStats =
    if (samples.isEmpty) LatencyStats(0, 0, 0, 0, 0)
    else {
      val s = samples.sorted
      def rank(p: Double): Double = s(math.max(0, math.ceil(p * s.size).toInt - 1))
      LatencyStats(s.size, s.head, rank(0.50), rank(0.95), s.last)
    }
}
