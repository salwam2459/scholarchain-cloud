package scholarchain.tests.storage

import java.io.{ByteArrayInputStream, InputStream}
import java.security.MessageDigest

import scala.collection.mutable

import scholarchain.core.ExportTable
import scholarchain.storage.ports.*
import scholarchain.storage.retry.{Jitter, Sleeper}

/**
 * Independent in-process fakes of the SDK-free storage ports (owner: test-engineer).
 *
 * They are written from the port contracts in `scholarchain.storage.ports` only, not from the
 * storage module's own test fakes, so the suites here check the storage logic against a second
 * reading of each contract. Every fake counts its calls and can inject faults per operation:
 *
 *   - `failNext(op, errors*)`: the next calls of `op` fail with these errors, in order;
 *   - `failAlways(op, error)`: every call of `op` fails until `heal(op)`;
 *   - lost responses (`loseResponses`): the write is applied, then a transient error is returned,
 *     as when the response of a successful call is lost on the network.
 *
 * Nothing here touches the network, Docker, or any AWS service.
 */
trait FaultScript {
  private val queued = mutable.Map.empty[String, mutable.Queue[StorageError]]
  private val always = mutable.Map.empty[String, StorageError]
  val calls: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  def failNext(op: String, errors: StorageError*): Unit =
    queued.getOrElseUpdate(op, mutable.Queue.empty) ++= errors

  def failAlways(op: String, error: StorageError): Unit = always(op) = error
  def heal(op: String): Unit = { always -= op; queued -= op }

  def count(op: String): Int = calls.count(_ == op)

  /** Records the call and returns the injected fault, if any. */
  protected def enter(op: String): Option[StorageError] = synchronized {
    calls += op
    always.get(op).orElse(queued.get(op).filter(_.nonEmpty).map(_.dequeue()))
  }
}

object FakeHash {
  def sha256(bytes: Array[Byte]): String =
    "sha256:" + MessageDigest
      .getInstance("SHA-256")
      .digest(bytes)
      .map(b => f"${b & 0xff}%02x")
      .mkString
}

// ---------------------------------------------------------------------------- ObjectStore

/** One object held by [[FakeObjectStore]]: body and lower-cased user metadata. */
final case class StoredObject(body: Array[Byte], metadata: Map[String, String])

/** A create-only object store with S3 conditional-PUT and checksum semantics. */
class FakeObjectStore extends ObjectStore with FaultScript {

  val objects: mutable.LinkedHashMap[ObjectLocation, StoredObject] = mutable.LinkedHashMap.empty
  private val uploads = mutable.Map.empty[String, (ObjectLocation, Map[String, String])]
  private val parts = mutable.Map.empty[String, mutable.Map[Int, Array[Byte]]]
  val aborted: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty
  private var uploadCounter = 0
  var lostPutResponses = 0

  /** Count of mutating calls that changed the store (creates and completed uploads). */
  var mutations = 0

  def body(loc: ObjectLocation): Option[Array[Byte]] = objects.get(loc).map(_.body)

  /** Plants an object directly (as another writer or a console change would). */
  def plant(loc: ObjectLocation, body: Array[Byte], metadata: Map[String, String]): Unit =
    objects(loc) = StoredObject(body.clone(), metadata.map { case (k, v) => k.toLowerCase -> v })

  def head(location: ObjectLocation): Either[StorageError, Option[ObjectHead]] =
    enter("head").toLeft(
      objects
        .get(location)
        .map(s => ObjectHead(location, s.body.length.toLong, s.metadata))
    )

  def putIfAbsent(
      location: ObjectLocation,
      body: Array[Byte],
      sha256: String,
      metadata: Map[String, String]
  ): Either[StorageError, Unit] =
    enter("putIfAbsent") match {
      case Some(e) => Left(e)
      case None =>
        if (FakeHash.sha256(body) != sha256)
          Left(StorageError.Integrity("PutObject", "checksum mismatch"))
        else if (objects.contains(location))
          Left(StorageError.PreconditionFailed("PutObject", "exists"))
        else {
          objects(location) =
            StoredObject(body.clone(), metadata.map { case (k, v) => k.toLowerCase -> v })
          mutations += 1
          if (lostPutResponses > 0) {
            lostPutResponses -= 1
            Left(StorageError.Transient("PutObject", "connection reset after write"))
          } else Right(())
        }
    }

  def createMultipartUpload(
      location: ObjectLocation,
      metadata: Map[String, String]
  ): Either[StorageError, MultipartUpload] =
    enter("createMultipartUpload") match {
      case Some(e) => Left(e)
      case None =>
        uploadCounter += 1
        val id = s"upload-$uploadCounter"
        uploads(id) = (location, metadata.map { case (k, v) => k.toLowerCase -> v })
        parts(id) = mutable.Map.empty
        Right(MultipartUpload(location, id))
    }

  def uploadPart(
      upload: MultipartUpload,
      partNumber: Int,
      body: Array[Byte],
      sha256: String
  ): Either[StorageError, UploadedPart] =
    enter("uploadPart") match {
      case Some(e) => Left(e)
      case None if !uploads.contains(upload.uploadId) =>
        Left(StorageError.NotFound("UploadPart", "no such upload"))
      case None if FakeHash.sha256(body) != sha256 =>
        Left(StorageError.Integrity("UploadPart", "checksum mismatch"))
      case None =>
        parts(upload.uploadId)(partNumber) = body.clone()
        Right(UploadedPart(partNumber, s"etag-$partNumber", sha256))
    }

  def completeMultipartUploadIfAbsent(
      upload: MultipartUpload,
      ps: Vector[UploadedPart]
  ): Either[StorageError, Unit] =
    enter("completeMultipartUpload") match {
      case Some(e) => Left(e)
      case None =>
        uploads.get(upload.uploadId) match {
          case None => Left(StorageError.NotFound("CompleteMultipartUpload", "no such upload"))
          case Some(_) if objects.contains(upload.location) =>
            Left(StorageError.PreconditionFailed("CompleteMultipartUpload", "exists"))
          case Some((loc, md)) =>
            val bytes = ps.sortBy(_.partNumber).flatMap(p => parts(upload.uploadId)(p.partNumber))
            objects(loc) = StoredObject(bytes.toArray, md)
            uploads -= upload.uploadId
            mutations += 1
            Right(())
        }
    }

  def abortMultipartUpload(upload: MultipartUpload): Either[StorageError, Unit] =
    enter("abortMultipartUpload") match {
      case Some(e) => Left(e)
      case None =>
        aborted += upload.uploadId
        uploads -= upload.uploadId
        parts -= upload.uploadId
        Right(())
    }

  def openUploads: Int = uploads.size

  def read(location: ObjectLocation, maxBytes: Long): Either[StorageError, Option[Array[Byte]]] =
    enter("read") match {
      case Some(e) => Left(e)
      case None =>
        objects.get(location) match {
          case Some(s) if s.body.length > maxBytes =>
            Left(StorageError.Permanent("GetObject", "too large"))
          case other => Right(other.map(_.body.clone()))
        }
    }

  def openStream(location: ObjectLocation): Either[StorageError, InputStream] =
    enter("openStream") match {
      case Some(e) => Left(e)
      case None =>
        objects
          .get(location)
          .map(s => new ByteArrayInputStream(s.body.clone()): InputStream)
          .toRight(StorageError.NotFound("GetObject", location.toString))
    }
}

// ---------------------------------------------------------------------------- ItemStore

/**
 * A key-value store with DynamoDB conditional-write semantics. Conditions are evaluated by this
 * fake's own evaluator (not the port's helper), so a wrong condition shape is caught here.
 */
class FakeItemStore(schemas: Map[String, KeySchema]) extends ItemStore with FaultScript {
  val tables: mutable.Map[String, mutable.TreeMap[(String, String), Item]] = mutable.Map.empty
  val conditions: mutable.ArrayBuffer[(String, String, Condition)] = mutable.ArrayBuffer.empty
  val batches: mutable.ArrayBuffer[(String, Vector[Item])] = mutable.ArrayBuffer.empty

  /** Successful item mutations (puts, updates, and batch puts of processed items). */
  var mutations = 0

  /** Writes that are applied but whose response is "lost" (a transient error is returned). */
  var lostPutResponses = 0
  var lostUpdateResponses = 0

  /**
   * Decides, per batch call (1-based call number), which sent items the store leaves unprocessed.
   */
  var unprocessed: (Int, Vector[Item]) => Vector[Item] = (_, _) => Vector.empty
  private var batchCalls = 0

  def table(name: String): mutable.TreeMap[(String, String), Item] =
    tables.getOrElseUpdate(name, mutable.TreeMap.empty)

  def items(name: String): Vector[Item] = table(name).values.toVector

  private def schema(name: String): KeySchema =
    schemas.getOrElse(name, throw new IllegalArgumentException(s"no schema for table $name"))

  private def keyOf(name: String, item: Item): Option[(String, String)] = {
    val s = schema(name)
    for {
      p <- item.attributes.get(s.partitionKey).collect { case AttributeValue.S(v) => v }
      k <- item.attributes.get(s.sortKey).collect { case AttributeValue.S(v) => v }
    } yield (p, k)
  }

  /** This fake's own reading of DynamoDB condition semantics. */
  def evaluate(c: Condition, stored: Option[Item]): Boolean = {
    val a = stored.fold(Map.empty[String, AttributeValue])(_.attributes)
    c match {
      case Condition.AttributeNotExists(n) => !a.contains(n)
      case Condition.AttributeExists(n)    => a.contains(n)
      case Condition.Equals(n, v)          => a.get(n).contains(v)
      case Condition.And(l, r)             => evaluate(l, stored) && evaluate(r, stored)
    }
  }

  /** Overwrites an item directly (simulates a concurrent writer or out-of-band corruption). */
  def plant(name: String, item: Item): Unit =
    table(name)(keyOf(name, item).getOrElse(sys.error("planted item has no key"))) = item

  def get(name: String, key: ItemKey): Either[StorageError, Option[Item]] =
    enter("get").toLeft(table(name).get((key.partitionValue, key.sortValue)))

  def putIf(name: String, item: Item, condition: Condition): Either[StorageError, Unit] =
    enter("putIf") match {
      case Some(e) => Left(e)
      case None =>
        keyOf(name, item) match {
          case None => Left(StorageError.Permanent("PutItem", "missing key attributes"))
          case Some(k) =>
            conditions += (("putIf", name, condition))
            if (!evaluate(condition, table(name).get(k)))
              Left(StorageError.PreconditionFailed("PutItem", "ConditionalCheckFailed"))
            else {
              table(name)(k) = item
              mutations += 1
              if (lostPutResponses > 0) {
                lostPutResponses -= 1
                Left(StorageError.Transient("PutItem", "response lost"))
              } else Right(())
            }
        }
    }

  def updateIf(
      name: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ): Either[StorageError, Unit] =
    enter("updateIf") match {
      case Some(e) => Left(e)
      case None =>
        val k = (key.partitionValue, key.sortValue)
        conditions += (("updateIf", name, condition))
        val stored = table(name).get(k)
        if (!evaluate(condition, stored))
          Left(StorageError.PreconditionFailed("UpdateItem", "ConditionalCheckFailed"))
        else {
          // UpdateItem on a missing key creates the item; the key attributes come from the key.
          val base = stored.getOrElse(Item(key.attributes))
          table(name)(k) = base ++ set
          mutations += 1
          if (lostUpdateResponses > 0) {
            lostUpdateResponses -= 1
            Left(StorageError.Transient("UpdateItem", "response lost"))
          } else Right(())
        }
    }

  def batchPut(name: String, items: Vector[Item]): Either[StorageError, Vector[Item]] =
    enter("batchPut") match {
      case Some(e) => Left(e)
      case None =>
        batchCalls += 1
        batches += ((name, items))
        val left = unprocessed(batchCalls, items)
        items.filterNot(i => left.exists(_ eq i)).foreach { i =>
          table(name)(keyOf(name, i).getOrElse(sys.error("batch item has no key"))) = i
          mutations += 1
        }
        Right(left)
    }

  def query(
      name: String,
      schema: KeySchema,
      partitionValue: String,
      sortPrefix: Option[String],
      limit: Int,
      startAfter: Option[ItemKey]
  ): Either[StorageError, ItemPage] =
    enter("query") match {
      case Some(e) => Left(e)
      case None =>
        val all = table(name).toVector
          .filter { case ((p, s), _) =>
            p == partitionValue && sortPrefix.forall(s.startsWith) &&
            startAfter.forall(a => s > a.sortValue)
          }
        val page = all.take(limit)
        val last =
          if (all.size > limit) page.lastOption.map { case ((p, s), _) => ItemKey(schema, p, s) }
          else None
        Right(ItemPage(page.map(_._2), last))
    }
}

// ---------------------------------------------------------------------------- Vectors

/** A vector store (PutVectors replaces, GetVectors reads metadata), catalog, and search seam. */
class FakeVectorStore(specs: Vector[VectorIndexSpec])
    extends VectorStore
    with VectorIndexCatalog
    with VectorSearchExecutor
    with FaultScript {
  val indexes: mutable.Map[String, mutable.LinkedHashMap[String, StoredVector]] =
    mutable.Map.empty
  val putBatches: mutable.ArrayBuffer[(String, Vector[StoredVector])] = mutable.ArrayBuffer.empty
  var catalog: Map[String, VectorIndexSpec] = specs.map(s => s.name -> s).toMap
  var searchResult: Vector[RawVectorHit] = Vector.empty
  val searches: mutable.ArrayBuffer[(String, Vector[Float], Int, Option[ujson.Obj])] =
    mutable.ArrayBuffer.empty

  def index(name: String): mutable.LinkedHashMap[String, StoredVector] =
    indexes.getOrElseUpdate(name, mutable.LinkedHashMap.empty)

  def allStored: Vector[StoredVector] = indexes.values.flatMap(_.values).toVector

  def get(indexName: String, keys: Vector[String]): Either[StorageError, Vector[ExistingVector]] =
    enter("get") match {
      case Some(e) => Left(e)
      case None =>
        Right(keys.flatMap(k => index(indexName).get(k).map(v => ExistingVector(k, v.metadata))))
    }

  def put(indexName: String, vectors: Vector[StoredVector]): Either[StorageError, Unit] =
    enter("put") match {
      case Some(e) => Left(e)
      case None =>
        putBatches += ((indexName, vectors))
        vectors.foreach(v => index(indexName)(v.key) = v)
        Right(())
    }

  def describe(indexName: String): Either[StorageError, Option[VectorIndexSpec]] =
    enter("describe").toLeft(catalog.get(indexName))

  def search(
      indexName: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[ujson.Obj]
  ): Either[StorageError, Vector[RawVectorHit]] =
    enter("search") match {
      case Some(e) => Left(e)
      case None =>
        searches += ((indexName, vector, topK, filter))
        Right(searchResult)
    }
}

// ---------------------------------------------------------------------------- Ledger, run, rows

/** An in-memory run ledger that keeps every event in order; it can be made to fail. */
final class FakeLedger extends LoadLedger {
  val events: mutable.ArrayBuffer[LoadEvent] = mutable.ArrayBuffer.empty
  var failing: Option[StorageError] = None

  def record(event: LoadEvent): Either[StorageError, Unit] =
    failing match {
      case Some(e) => Left(e)
      case None    => events += event; Right(())
    }

  def stored: Vector[LoadEvent.Stored] = events.collect { case e: LoadEvent.Stored => e }.toVector
  def unchanged: Vector[LoadEvent.Unchanged] =
    events.collect { case e: LoadEvent.Unchanged => e }.toVector
  def rejected: Vector[LoadEvent.Rejected] =
    events.collect { case e: LoadEvent.Rejected => e }.toVector
  def retried: Vector[LoadEvent.Retried] =
    events.collect { case e: LoadEvent.Retried => e }.toVector
  def refused: Vector[LoadEvent.ManifestRefused] =
    events.collect { case e: LoadEvent.ManifestRefused => e }.toVector
  def finished: Vector[LoadEvent.Finished] =
    events.collect { case e: LoadEvent.Finished => e }.toVector
  def clear(): Unit = events.clear()
}

/** A run directory backed by a map of relative path to bytes. */
final class MapRunDirectory(initial: Map[String, Array[Byte]]) extends RunDirectory {
  val files: mutable.LinkedHashMap[String, Array[Byte]] =
    mutable.LinkedHashMap.from(initial.map { case (k, v) => k -> v.clone() })
  val reads: mutable.ArrayBuffer[String] = mutable.ArrayBuffer.empty

  def describe: String = "map-run"

  def source(relativePath: String): Either[StorageError, Option[ObjectSource]] =
    if (!RunDirectory.isSafeRelativePath(relativePath))
      Left(StorageError.Permanent("ReadRunFile", s"unsafe path $relativePath"))
    else {
      reads += relativePath
      Right(files.get(relativePath).map(ObjectSource.bytes))
    }
}

/** Rows per (table, window); enforces the `maxRows` contract of the port. */
final class FakeRowSource(rowsOf: Map[(String, String), Vector[ExportRow]])
    extends ExportRowSource
    with FaultScript {
  def rows(
      run: RunDirectory,
      table: ExportTable,
      window: String,
      maxRows: Int
  ): Either[StorageError, Vector[ExportRow]] =
    enter("rows") match {
      case Some(e) => Left(e)
      case None =>
        val rs = rowsOf.getOrElse((table.table, window), Vector.empty)
        if (rs.size > maxRows) Left(StorageError.Permanent("ReadRows", "too many rows"))
        else Right(rs)
    }
}

/** A bulk loader that answers status calls from a script (last status repeats). */
final class FakeBulkLoader extends GraphBulkLoader with FaultScript {
  val requests: mutable.ArrayBuffer[BulkLoadRequest] = mutable.ArrayBuffer.empty
  var statuses: Vector[String] = Vector("LOAD_COMPLETED")
  var errorLog: Vector[LoadErrorEntry] = Vector.empty
  private val polled = mutable.Map.empty[String, Int]

  def start(request: BulkLoadRequest): Either[StorageError, String] =
    enter("start") match {
      case Some(e) => Left(e)
      case None =>
        requests += request
        Right(s"load-${requests.size}")
    }

  def status(
      loadId: String,
      includeErrors: Boolean,
      errorsPerPage: Int
  ): Either[StorageError, LoadJobStatus] =
    enter("status") match {
      case Some(e) => Left(e)
      case None =>
        val n = polled.getOrElse(loadId, 0)
        if (!includeErrors) polled(loadId) = n + 1
        val s = statuses(math.min(n, statuses.size - 1))
        Right(
          LoadJobStatus(
            loadId,
            s,
            10L,
            0L,
            0L,
            if (s == "LOAD_COMPLETED") 0L else 1L,
            if (includeErrors) errorLog.take(errorsPerPage) else Vector.empty
          )
        )
    }
}

/** Records every executed statement; returns a scripted result. */
final class RecordingCypherExecutor extends OpenCypherExecutor {
  val executed: mutable.ArrayBuffer[(String, ujson.Obj)] = mutable.ArrayBuffer.empty
  var result: ujson.Value = ujson.Obj("results" -> ujson.Arr())

  def execute(query: String, parameters: ujson.Obj): Either[StorageError, ujson.Value] = {
    executed += ((query, parameters))
    Right(result)
  }
}

/** Records requested delays instead of sleeping. */
final class NoSleep extends Sleeper {
  val delays: mutable.ArrayBuffer[Long] = mutable.ArrayBuffer.empty
  def sleep(millis: Long): Unit = delays += millis
}

/** Always draws the full ceiling (the worst case of full jitter). */
object FullJitter extends Jitter {
  def draw(ceilingMillis: Long): Long = ceilingMillis
}
