package scholarchain.storage.items

import java.security.SecureRandom
import java.time.{Clock, ZoneOffset}
import java.time.format.DateTimeFormatter

import scala.collection.mutable

import scholarchain.core.{RunId, Sha256, SourceType}
import scholarchain.storage.config.DynamoDbLimits
import scholarchain.storage.ports._
import scholarchain.storage.retry.Retrier

/**
 * The DynamoDB RunLedger table, the adapter of the [[LoadLedger]] port.
 *
 * Item layout (`run-ledger-item-v1`):
 *
 * | attribute                                              | type          | value                                                                                   |
 * |:-------------------------------------------------------|:--------------|:----------------------------------------------------------------------------------------|
 * | runId (pk)                                             | S             | the event's run ID, or [[RunLedgerTable.UnknownRun]] for a refused manifest             |
 * | eventKey (sk)                                          | S             | `<recordedAt>#<sessionId>#<sequence, 10 digits>`                                        |
 * | recordedAt                                             | S             | UTC instant, fixed width `yyyy-MM-ddTHH:mm:ss.SSSZ` (sorts as time)                     |
 * | sessionId, sequence                                    | S, N          | the ledger session (one loader invocation) and its counter                              |
 * | eventType, target, subject                             | S             | `MANIFEST_REFUSED`, `STORED`, `UNCHANGED`, `REJECTED`, `RETRIED`, `SUMMARY`, `FINISHED` |
 * | sha256, bytes                                          | S, N          | STORED and UNCHANGED                                                                    |
 * | reason, detail                                         | S             | REJECTED (reason is the RejectReason wire token)                                        |
 * | operation, attempt, delayMillis, error                 | S, N, N, S    | RETRIED                                                                                 |
 * | stored, unchanged, rejected, complete                  | N, N, N, BOOL | FINISHED                                                                                |
 * | counters                                               | S             | SUMMARY: JSON array of [name, number] pairs, in the producer's order                    |
 * | errors                                                 | S             | MANIFEST_REFUSED: JSON array of strings                                                 |
 * | fitError                                               | S             | only on a hash-reference (fallback) item, see "Item size"                               |
 * | sourceDataset, sourceRecordId, producer, schemaVersion | S             | provenance                                                                              |
 *
 * Provenance: `sourceDataset` is `SCHOLARCHAIN`, `sourceRecordId` is the event subject (the item
 * key, object key, or input path), `runId` is the loaded run, `producer` is the loader, and
 * `schemaVersion` is the item schema. A [[LoadEvent]] does not carry the snapshot; it is resolved
 * through the run's RunManifest (the run ID names it), the same rule core applies to load manifests
 * (ProvenancePolicy).
 *
 * Writes are batched (BatchWriteItem through [[BatchItemWriter]]). That is safe without conditions
 * because a sort key is never reused: it contains a random 128-bit session ID and a per-session
 * sequence number, so a put can only replace an earlier copy of itself. Events are buffered and
 * written when the buffer reaches `batch-write-max-items`, on every terminal event (`Finished`,
 * `ManifestRefused`), and on [[flush]]. Unwritten events stay buffered (never dropped) and are
 * retried by the next flush; when the buffer holds `ledger-buffer-max-items` events, `record`
 * refuses further events with an error the loader reports. The ledger's own retries are recorded as
 * `RETRIED` events in the same table.
 *
 * Item size. Every item is within `max-item-bytes` (UTF-8 bytes, as DynamoDB counts them):
 *   - Free text is capped by UTF-8 bytes, never inside a code point, and the cut is marked with the
 *     full length in characters and bytes and the SHA-256 of the full text. `detail`, `error`, and
 *     `errors` are capped at a quarter of `max-item-bytes` each (`errors` stays a valid JSON
 *     array). The subject is written twice (`subject` and `sourceRecordId`, identical), so it is
 *     capped at an eighth. Free text therefore takes at most half of an item.
 *   - If an item is still too large (for example a very long target, producer, operation, or hash
 *     value), a deterministic fallback item is written instead: every value longer than 128 bytes
 *     is replaced by a reference with its length and SHA-256, and `fitError` (S) says why. It reads
 *     back as the same event type.
 *   - If even the fallback cannot fit (a `max-item-bytes` below a few hundred bytes), `record`
 *     refuses the event with an error and does not buffer it, so no event can block the buffer.
 */
final class RunLedgerTable(
    store: ItemStore,
    tableName: String,
    retrier: Retrier,
    limits: DynamoDbLimits,
    clock: Clock,
    val sessionId: String,
    producer: String
) extends LoadLedger {
  import RunLedgerTable._

  require(SessionPattern.matches(sessionId), s"session ID must match $SessionPattern")
  require(producer.nonEmpty, "producer must be non-empty")

  private val writer = new BatchItemWriter(store, retrier, limits)
  private val buffer = mutable.ArrayBuffer.empty[Item]
  private var sequence = 0L
  private val definition = Tables.RunLedger

  /** Events recorded but not yet written. */
  def pending: Int = synchronized(buffer.size)

  def record(event: LoadEvent): Either[StorageError, Unit] = synchronized {
    if (buffer.size >= limits.ledgerBufferMaxItems)
      Left(
        StorageError.Permanent(
          "RecordLoadEvent",
          s"${buffer.size} ledger events are unwritten (ledger-buffer-max-items); event refused"
        )
      )
    else
      itemOf(event).flatMap { item =>
        buffer += item
        val terminal = event match {
          case _: LoadEvent.Finished | _: LoadEvent.ManifestRefused => true
          case _                                                    => false
        }
        if (terminal || buffer.size >= limits.batchWriteMaxItems) flush() else Right(())
      }
  }

  override def flush(): Either[StorageError, Unit] = synchronized {
    var rounds = 0
    var failure: Option[StorageError] = None
    while (failure.isEmpty && buffer.nonEmpty && rounds < retrier.policy.maxAttempts) {
      rounds += 1
      val batch = buffer.toVector
      buffer.clear()
      val retries = Vector.newBuilder[LoadEvent]
      val result = writer.putAll(
        tableName,
        definition.keys,
        batch,
        a =>
          retries += LoadEvent.Retried(
            batch.headOption
              .flatMap(_.string(definition.keys.partitionKey))
              .map(runIdOfKey)
              .getOrElse(""),
            Target,
            tableName,
            a.operation,
            a.attempt,
            a.delayMillis,
            a.error.describe
          )
      )
      buffer ++= result.unprocessed
      val retryItems = retries.result().map(itemOf)
      retryItems.foreach(_.foreach(buffer += _))
      failure = result.error.orElse(retryItems.collectFirst { case Left(e) => e })
    }
    failure match {
      case Some(e) => Left(e)
      case None if buffer.nonEmpty =>
        Left(
          StorageError.Transient(
            "FlushRunLedger",
            s"${buffer.size} ledger event(s) still unwritten after $rounds round(s)"
          )
        )
      case None => Right(())
    }
  }

  /**
   * The ledger item of `event`, guaranteed to be within `max-item-bytes`, or the reason no item of
   * this event can fit (then the event is refused and never buffered, so it cannot block the
   * buffer).
   *
   * First the full layout with capped free text. If that is still too large (long target, producer,
   * operation, or hash fields, or a `max-item-bytes` so small that the minimum caps do not fit),
   * the fallback layout replaces every free-text value longer than [[ReferenceKeepBytes]] with a
   * hash reference and records why in `fitError`. Both are deterministic functions of the event.
   */
  private def itemOf(event: LoadEvent): Either[StorageError, Item] = {
    sequence += 1
    val recordedAt = Timestamp.format(clock.instant())
    val eventKey = s"$recordedAt#$sessionId#${f"$sequence%010d"}"
    val max = limits.maxItemBytes.toLong
    val textCap = math.max(MinCapBytes, limits.maxItemBytes / 4)
    val subjectCap = math.max(MinCapBytes, limits.maxItemBytes / 8)
    val full = layout(
      event,
      recordedAt,
      eventKey,
      text = capped(_, textCap),
      subject = capped(_, subjectCap),
      short = identity,
      errors = cappedJsonArray(_, textCap)
    )
    val fullBytes = ItemContent.estimatedBytes(full)
    if (fullBytes <= max) Right(full)
    else {
      val minimal = layout(
        event,
        recordedAt,
        eventKey,
        text = reference,
        subject = reference,
        short = reference,
        errors = e => upickle.default.write(Vector(reference(upickle.default.write(e))))
      )
      val fitted = Item(
        minimal.attributes + (FitError -> AttributeValue.S(
          s"item of $fullBytes bytes above max-item-bytes $max; long values replaced by hash references"
        ))
      )
      val fittedBytes = ItemContent.estimatedBytes(fitted)
      if (fittedBytes <= max) Right(fitted)
      else
        Left(
          StorageError.Permanent(
            "RecordLoadEvent",
            s"even the hash-reference ledger item is $fittedBytes bytes, above max-item-bytes $max; event refused"
          )
        )
    }
  }

  private def layout(
      event: LoadEvent,
      recordedAt: String,
      eventKey: String,
      text: String => String,
      subject: String => String,
      short: String => String,
      errors: Vector[String] => String
  ): Item = {
    val S = AttributeValue.S
    val subjectValue = subject(event.subject)
    val common = Map(
      definition.keys.partitionKey -> S(keyOfRunId(event.runId)),
      definition.keys.sortKey -> S(eventKey),
      "recordedAt" -> S(recordedAt),
      "sessionId" -> S(sessionId),
      "sequence" -> AttributeValue.long(sequence),
      "target" -> S(short(event.target)),
      "subject" -> S(subjectValue),
      Attr.SourceDataset -> S(SourceType.ScholarChain.wire),
      Attr.SourceRecordId -> S(subjectValue),
      Attr.Producer -> S(short(producer)),
      Attr.SchemaVersion -> S(definition.itemSchemaVersion)
    )
    val specific: Map[String, AttributeValue] = event match {
      case LoadEvent.ManifestRefused(_, _, _, es) =>
        Map(EventType -> S(ManifestRefusedType), "errors" -> S(errors(es)))
      case LoadEvent.Stored(_, _, _, sha, n) =>
        Map(
          EventType -> S(StoredType),
          "sha256" -> S(short(sha)),
          "bytes" -> AttributeValue.long(n)
        )
      case LoadEvent.Unchanged(_, _, _, sha, n) =>
        Map(
          EventType -> S(UnchangedType),
          "sha256" -> S(short(sha)),
          "bytes" -> AttributeValue.long(n)
        )
      case LoadEvent.Rejected(_, _, _, reason, detail) =>
        Map(
          EventType -> S(RejectedType),
          "reason" -> S(reason.wire),
          "detail" -> S(text(detail))
        )
      case LoadEvent.Retried(_, _, _, op, attempt, delay, error) =>
        Map(
          EventType -> S(RetriedType),
          "operation" -> S(short(op)),
          "attempt" -> AttributeValue.long(attempt.toLong),
          "delayMillis" -> AttributeValue.long(delay),
          "error" -> S(text(error))
        )
      case LoadEvent.Finished(_, _, _, stored, unchanged, rejected, complete) =>
        Map(
          EventType -> S(FinishedType),
          "stored" -> AttributeValue.long(stored.toLong),
          "unchanged" -> AttributeValue.long(unchanged.toLong),
          "rejected" -> AttributeValue.long(rejected.toLong),
          "complete" -> AttributeValue.Bool(complete)
        )
      case LoadEvent.Summary(_, _, _, counters) =>
        Map(EventType -> S(SummaryType), "counters" -> S(short(upickle.default.write(counters))))
    }
    Item(common ++ specific)
  }
}

object RunLedgerTable {

  /**
   * The partition used for events that have no run ID (a manifest refused before its run was
   * known).
   */
  val UnknownRun = "unknown-run"

  val Target = "dynamodb"
  val EventType = "eventType"
  val ManifestRefusedType = "MANIFEST_REFUSED"
  val StoredType = "STORED"
  val UnchangedType = "UNCHANGED"
  val RejectedType = "REJECTED"
  val RetriedType = "RETRIED"
  val FinishedType = "FINISHED"
  val SummaryType = "SUMMARY"

  val SessionPattern = "[0-9a-f]{32}".r

  /** Fixed-width UTC timestamps, so the sort key orders by time. */
  val Timestamp: DateTimeFormatter =
    DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

  private val random = new SecureRandom()

  /** A fresh random 128-bit session ID (32 lowercase hex). */
  def newSessionId(): String = {
    val b = new Array[Byte](16)
    random.nextBytes(b)
    b.map(x => f"${x & 0xff}%02x").mkString
  }

  def keyOfRunId(runId: String): String =
    if (RunId.isWellFormed(runId)) runId else UnknownRun

  def runIdOfKey(key: String): String = if (key == UnknownRun) "" else key

  /** The attribute that explains a hash-reference (fallback) item. */
  val FitError = "fitError"

  /** The smallest cap, so that a cut value still holds its marker. */
  val MinCapBytes = 160

  /** In a hash-reference item, values of at most this many UTF-8 bytes are kept as they are. */
  val ReferenceKeepBytes = 128

  /** The UTF-8 length of `text` (an unpaired surrogate counts as 3, at least its encoded size). */
  def utf8Bytes(text: String): Long = {
    var i = 0
    var n = 0L
    while (i < text.length) {
      val cp = text.codePointAt(i)
      n += utf8Width(cp)
      i += Character.charCount(cp)
    }
    n
  }

  private def utf8Width(cp: Int): Int =
    if (cp < 0x80) 1 else if (cp < 0x800) 2 else if (cp < 0x10000) 3 else 4

  /** The longest prefix of `text` of at most `maxBytes` UTF-8 bytes that ends on a code point. */
  def utf8Prefix(text: String, maxBytes: Long): String = {
    var i = 0
    var n = 0L
    var stop = false
    while (!stop && i < text.length) {
      val cp = text.codePointAt(i)
      val w = utf8Width(cp)
      if (n + w > maxBytes) stop = true
      else {
        n += w
        i += Character.charCount(cp)
      }
    }
    text.substring(0, i)
  }

  /**
   * Cuts `text` to at most `maxBytes` UTF-8 bytes, never inside a code point (a surrogate pair is
   * kept or dropped whole), and marks the cut with the full length in characters and UTF-8 bytes
   * and the SHA-256 of the full text. The marker is ASCII and at most about 130 bytes; when
   * `maxBytes` is smaller than the marker the result is the marker alone (the caller's item-size
   * check then applies).
   */
  def capped(text: String, maxBytes: Int): String = {
    val bytes = utf8Bytes(text)
    if (bytes <= maxBytes.toLong) text
    else {
      val marker =
        s"...[truncated ${text.length} chars, ${Sha256.contentHash(text)}, $bytes utf-8 bytes]"
      utf8Prefix(text, math.max(0L, maxBytes.toLong - marker.length)) + marker
    }
  }

  /** A deterministic reference to `text`: the value itself when short, else length and hash. */
  def reference(text: String): String =
    if (utf8Bytes(text) <= ReferenceKeepBytes.toLong) text
    else
      s"[omitted ${text.length} chars, ${utf8Bytes(text)} utf-8 bytes, ${Sha256.contentHash(text)}]"

  /**
   * The JSON array of `errors` in at most `maxBytes` UTF-8 bytes, still a valid JSON array of
   * strings (so [[eventOf]] reads it back). When the full array is too long, leading errors are
   * kept (each cut to a quarter of the budget) while they fit, followed by one marker string with
   * the error count, the full JSON length, and its SHA-256.
   */
  def cappedJsonArray(errors: Vector[String], maxBytes: Int): String = {
    val json = upickle.default.write(errors)
    if (utf8Bytes(json) <= maxBytes.toLong) json
    else {
      val marker =
        s"...[truncated ${errors.size} errors, ${json.length} chars, ${Sha256.contentHash(json)}]"
      val each = math.max(MinCapBytes, maxBytes / 4)
      var size = utf8Bytes(upickle.default.write(Vector(marker)))
      val kept = Vector.newBuilder[String]
      var stop = false
      errors.iterator.takeWhile(_ => !stop).foreach { e =>
        val c = capped(e, each)
        val add = utf8Bytes(upickle.default.write(c)) + 1
        if (size + add <= maxBytes.toLong) {
          kept += c
          size += add
        } else stop = true
      }
      upickle.default.write(kept.result() :+ marker)
    }
  }

  /** Reads a ledger item back into its event (the inverse of the item layout above). */
  def eventOf(item: Item): Either[String, LoadEvent] = {
    def s(n: String) = item.string(n).toRight(s"$n missing")
    def l(n: String) = item.long(n).toRight(s"$n missing")
    for {
      pk <- s(Tables.RunLedger.keys.partitionKey)
      runId = runIdOfKey(pk)
      target <- s("target")
      subject <- s("subject")
      kind <- s(EventType)
      event <- kind match {
        case ManifestRefusedType =>
          s("errors").flatMap(e =>
            scala.util
              .Try(upickle.default.read[Vector[String]](e))
              .toEither
              .left
              .map(_.getMessage)
              .map(LoadEvent.ManifestRefused(runId, target, subject, _))
          )
        case StoredType =>
          for (sha <- s("sha256"); n <- l("bytes"))
            yield LoadEvent.Stored(runId, target, subject, sha, n)
        case UnchangedType =>
          for (sha <- s("sha256"); n <- l("bytes"))
            yield LoadEvent.Unchanged(runId, target, subject, sha, n)
        case RejectedType =>
          for {
            r <- s("reason")
            reason <- RejectReason.values.find(_.wire == r).toRight(s"unknown reason $r")
            detail <- s("detail")
          } yield LoadEvent.Rejected(runId, target, subject, reason, detail)
        case RetriedType =>
          for {
            op <- s("operation")
            attempt <- l("attempt")
            delay <- l("delayMillis")
            error <- s("error")
          } yield LoadEvent.Retried(runId, target, subject, op, attempt.toInt, delay, error)
        case FinishedType =>
          for {
            st <- l("stored")
            un <- l("unchanged")
            rj <- l("rejected")
            c <- item.bool("complete").toRight("complete missing")
          } yield LoadEvent.Finished(runId, target, subject, st.toInt, un.toInt, rj.toInt, c)
        case SummaryType =>
          s("counters").flatMap(c =>
            scala.util
              .Try(upickle.default.read[Vector[(String, Long)]](c))
              .toEither
              .left
              .map(_.getMessage)
              .map(LoadEvent.Summary(runId, target, subject, _))
          )
        case other => Left(s"unknown event type $other")
      }
    } yield event
  }
}
