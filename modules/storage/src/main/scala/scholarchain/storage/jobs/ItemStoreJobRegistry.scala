package scholarchain.storage.jobs

import java.nio.charset.StandardCharsets
import java.time.Instant

import scala.util.Try

import scholarchain.core.Sha256
import scholarchain.storage.config.JobRegistrySettings
import scholarchain.storage.items.ItemContent
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/**
 * The durable [[JobRegistry]] over an [[ItemStore]] (DynamoDB semantics: single-item conditional
 * writes are atomic, reads are strongly consistent). With
 * [[scholarchain.storage.dynamodb.DynamoDbItemStore]] it is the DynamoDB adapter
 * ([[DynamoDbJobRegistry]]); with the in-process store of [[InMemoryJobRegistry]] it is the fake.
 * Both run this code, so they have the same semantics.
 *
 * Table (one table, `job-registry.table`; key attributes are both strings):
 *
 *   - J1, claim or look up an Idempotency-Key: GetItem / conditional PutItem on pk
 *     `idempotency#<hex SHA-256 of the UTF-8 key>`, sk `idempotency`. The raw key is never stored
 *     (it is client text); its hash bounds the key size.
 *   - J2, read a job: GetItem on pk `job#<jobId>`, sk `job`.
 *   - J3, transition a job: UpdateItem on the J2 key, conditioned on `version` and `status`.
 *   - No Query, no Scan, no secondary index, no BatchWriteItem, no DeleteItem.
 *   - TTL attribute `expiresAt` (Number, epoch seconds). Both item kinds are disposable runtime
 *     state: the durable record of a query (QuerySession, EvidenceBundle, QueryAudit) is written by
 *     the workflow elsewhere. DynamoDB deletes expired items lazily, so every read here treats an
 *     item with `expiresAt` <= now as absent.
 *
 * Idempotency items: `pk`, `sk`, `recordType` = `IDEMPOTENCY`, `schemaVersion` =
 * [[IdempotencySchema]], `fingerprint`, `jobId`, `bindingState` (`ACTIVE` or `RELEASED`),
 * `createdAt` (ISO-8601), `expiresAt`. Job items: `pk`, `sk`, `recordType` = `JOB`, `schemaVersion` =
 * [[JobSchema]], `jobId`, `status`, `version` (N), `payload`, `payloadSha256`, `createdAt`,
 * `updatedAt`, `expiresAt`.
 *
 * Idempotency and concurrency:
 *
 *   - A claim is `PutItem` with `attribute_not_exists(pk)`: of concurrent claims exactly one
 *     succeeds. A loser reads the binding (strongly consistent): same fingerprint is Replayed, a
 *     different one Conflict. A binding that carries this call's own job ID and fingerprint is this
 *     call's own earlier write whose response was lost, so it is Created. An expired or released
 *     binding is taken over by `PutItem` conditioned on the observed `jobId`, `bindingState`, and
 *     `expiresAt`, so of concurrent takeovers exactly one wins; the others re-read and see it.
 *   - A job create is `PutItem` with `attribute_not_exists(pk)`; a repeat with the same status and
 *     payload is AlreadyExists, anything else Conflict.
 *   - A transition is `UpdateItem` conditioned on `version = expected AND status = observed`, and
 *     sets `version = expected + 1`; a terminal status is never left and a status never moves back.
 *     A repeat of an applied transition returns the stored record.
 *   - Every store call runs under the bounded [[Retrier]] (transient failures and throttling only),
 *     and every registry call under the [[RegistryDeadline]] (`timeout-ms`). Rounds of
 *     read-after-conflict are bounded by [[MaxRounds]].
 */
final class ItemStoreJobRegistry(
    store: ItemStore,
    settings: JobRegistrySettings,
    retrier: Retrier,
    deadline: RegistryDeadline,
    onRetry: RetryAttempt => Unit = _ => ()
) extends JobRegistry
    with AutoCloseable {
  import ItemStoreJobRegistry._

  private val table = settings.table
  private type R[A] = Either[RegistryError, A]

  // ---- Idempotency-Key bindings

  def claim(key: String, fingerprint: String, jobId: String, now: Instant): R[IdempotencyClaim] =
    deadline.run("claim") {
      for {
        _ <- validId("claim", "Idempotency-Key", key)
        _ <- validId("claim", "fingerprint", fingerprint)
        _ <- validId("claim", "jobId", jobId)
        _ <- validNow("claim", now)
        exp <- expiry("claim", now, settings.idempotencyRetentionSeconds)
        out <- claimRounds(key, fingerprint, jobId, now, exp)
      } yield out
    }

  private def claimRounds(
      key: String,
      fp: String,
      jobId: String,
      now: Instant,
      exp: Instant
  ): R[IdempotencyClaim] = {
    val entry =
      IdempotencyEntry(key, fp, jobId, now, exp)
    val item = idempotencyItem(entry, Active)
    val k = idempotencyKey(key)
    def round(n: Int, condition: Condition): R[IdempotencyClaim] =
      if (n > MaxRounds)
        Left(RegistryError.StoreFailure("claim", s"no stable binding after $MaxRounds rounds"))
      else
        call("PutItem")(store.putIf(table, item, condition)) match {
          case Right(())                                => Right(IdempotencyClaim.Created(entry))
          case Left(_: StorageError.PreconditionFailed) => resolve(n)
          case Left(e)                                  => Left(failure("claim", e))
        }
    def resolve(n: Int): R[IdempotencyClaim] =
      read("claim", k).flatMap {
        case None => round(n + 1, Condition.AttributeNotExists(Pk))
        case Some(stored) =>
          decodeBinding(stored).left.map(unreadable("claim")).flatMap { b =>
            if (b.state == Active && b.live(now)) {
              if (b.fingerprint == fp && b.jobId == jobId)
                Right(IdempotencyClaim.Created(b.entry(key)))
              else if (b.fingerprint == fp) Right(IdempotencyClaim.Replayed(b.entry(key)))
              else
                Left(
                  RegistryError.Conflict(
                    "claim",
                    "the Idempotency-Key is bound to a different request fingerprint"
                  )
                )
            } else round(n + 1, takeoverCondition(b))
          }
      }
    round(1, Condition.AttributeNotExists(Pk))
  }

  def lookup(key: String, now: Instant): R[Option[IdempotencyEntry]] =
    deadline.run("lookup") {
      for {
        _ <- validId("lookup", "Idempotency-Key", key)
        _ <- validNow("lookup", now)
        stored <- read("lookup", idempotencyKey(key))
        b <- stored.fold[R[Option[Binding]]](Right(None))(i =>
          decodeBinding(i).map(Some(_)).left.map(unreadable("lookup"))
        )
      } yield b.filter(x => x.state == Active && x.live(now)).map(_.entry(key))
    }

  def release(entry: IdempotencyEntry, now: Instant): R[Boolean] =
    deadline.run("release") {
      if (entry == null) Left(RegistryError.InvalidRequest("release", "entry is null"))
      else
        for {
          _ <- validId("release", "Idempotency-Key", entry.key)
          _ <- validId("release", "fingerprint", entry.fingerprint)
          _ <- validId("release", "jobId", entry.jobId)
          _ <- validNow("release", now)
          k = idempotencyKey(entry.key)
          cond = Condition.And(
            Condition.And(
              Condition.Equals(JobIdAttr, AttributeValue.S(entry.jobId)),
              Condition.Equals(Fingerprint, AttributeValue.S(entry.fingerprint))
            ),
            Condition.Equals(BindingState, AttributeValue.S(Active))
          )
          out <- call("UpdateItem")(
            store.updateIf(table, k, Map(BindingState -> AttributeValue.S(Released)), cond)
          ) match {
            case Right(()) => Right(true)
            case Left(_: StorageError.PreconditionFailed) =>
              read("release", k).flatMap {
                case None => Left(RegistryError.NotFound("release", "the key has no binding"))
                case Some(i) =>
                  decodeBinding(i).left.map(unreadable("release")).map { b =>
                    b.jobId == entry.jobId && b.fingerprint == entry.fingerprint &&
                    b.state == Released
                  }
              }
            case Left(e) => Left(failure("release", e))
          }
        } yield out
    }

  // ---- Job records

  def createJob(jobId: String, status: JobStatus, payload: String, now: Instant): R[JobCreate] =
    deadline.run("createJob") {
      for {
        _ <- validId("createJob", "jobId", jobId)
        _ <- validStatus("createJob", status)
        _ <- validPayload("createJob", payload)
        _ <- validNow("createJob", now)
        exp <- expiry("createJob", now, settings.jobRetentionSeconds)
        job = StoredJob(
          jobId,
          status,
          1L,
          payload,
          Sha256.contentHash(payload),
          now,
          now,
          exp
        )
        out <- call("PutItem")(
          store.putIf(table, jobItem(job), Condition.AttributeNotExists(Pk))
        ) match {
          case Right(()) => Right(JobCreate.Created(job))
          case Left(_: StorageError.PreconditionFailed) =>
            readJob("createJob", jobId).flatMap {
              case Some(s)
                  if s.version == 1L && s.status == status && s.payloadSha256 == job.payloadSha256 =>
                Right(JobCreate.AlreadyExists(s))
              case _ =>
                Left(
                  RegistryError.Conflict("createJob", "the job ID is already used by another job")
                )
            }
          case Left(e) => Left(failure("createJob", e))
        }
      } yield out
    }

  def getJob(jobId: String, now: Instant): R[Option[StoredJob]] =
    deadline.run("getJob") {
      for {
        _ <- validId("getJob", "jobId", jobId)
        _ <- validNow("getJob", now)
        j <- readJob("getJob", jobId)
      } yield j.filter(live(_, now))
    }

  def transition(
      jobId: String,
      expectedVersion: Long,
      to: JobStatus,
      payload: String,
      now: Instant
  ): R[StoredJob] =
    deadline.run("transition") {
      val sha = if (payload == null) "" else Sha256.contentHash(payload)
      def repeat(s: StoredJob) =
        s.version == expectedVersion + 1 && s.status == to && s.payloadSha256 == sha
      for {
        _ <- validId("transition", "jobId", jobId)
        _ <- validStatus("transition", to)
        _ <- validPayload("transition", payload)
        _ <- validNow("transition", now)
        exp <- expiry("transition", now, settings.jobRetentionSeconds)
        _ <-
          if (expectedVersion >= 1L && expectedVersion < Long.MaxValue) Right(())
          else Left(RegistryError.InvalidRequest("transition", s"version $expectedVersion < 1"))
        current <- readJob("transition", jobId).flatMap {
          case Some(s) if live(s, now) => Right(s)
          case _ => Left(RegistryError.NotFound("transition", "no live job has this ID"))
        }
        out <-
          if (repeat(current)) Right(current)
          else if (current.version != expectedVersion)
            Left(
              RegistryError.Conflict(
                "transition",
                s"the job is at version ${current.version}, not $expectedVersion"
              )
            )
          else if (!JobStatus.allowed(current.status, to))
            Left(
              RegistryError.Conflict(
                "transition",
                s"${current.status.wire} may not move to ${to.wire}"
              )
            )
          else apply(current, to, payload, sha, now, exp, repeat)
      } yield out
    }

  private def apply(
      current: StoredJob,
      to: JobStatus,
      payload: String,
      sha: String,
      now: Instant,
      exp: Instant,
      repeat: StoredJob => Boolean
  ): R[StoredJob] = {
    val next = current.copy(
      status = to,
      version = current.version + 1,
      payload = payload,
      payloadSha256 = sha,
      updatedAt = now,
      expiresAt = exp
    )
    val set =
      jobItem(next).attributes -- Vector(Pk, Sk, RecordType, SchemaVersion, JobIdAttr, CreatedAt)
    val cond = Condition.And(
      Condition.Equals(Version, AttributeValue.long(current.version)),
      Condition.Equals(Status, AttributeValue.S(current.status.wire))
    )
    call("UpdateItem")(store.updateIf(table, jobKey(current.jobId), set, cond)) match {
      case Right(()) => Right(next)
      case Left(_: StorageError.PreconditionFailed) =>
        readJob("transition", current.jobId).flatMap {
          case Some(s) if repeat(s) => Right(s)
          case Some(s) =>
            Left(
              RegistryError.Conflict(
                "transition",
                s"a concurrent transition moved the job to ${s.status.wire} at version ${s.version}"
              )
            )
          case None => Left(RegistryError.NotFound("transition", "no job has this ID"))
        }
      case Left(e) => Left(failure("transition", e))
    }
  }

  def close(): Unit = deadline.close()

  // ---- helpers

  private def call[A](op: String)(body: => Either[StorageError, A]): Either[StorageError, A] =
    retrier.run(op, onRetry)(body)

  private def read(op: String, key: ItemKey): R[Option[Item]] =
    call("GetItem")(store.get(table, key)).left.map(failure(op, _))

  private def readJob(op: String, jobId: String): R[Option[StoredJob]] =
    read(op, jobKey(jobId)).flatMap {
      case None => Right(None)
      case Some(i) =>
        decodeJob(i)
          .flatMap { j =>
            if (j.jobId == jobId) Right(j) else Left(s"the item holds job ${j.jobId}")
          }
          .map(Some(_))
          .left
          .map(unreadable(op))
    }

  private def live(j: StoredJob, now: Instant) = j.expiresAt.getEpochSecond > now.getEpochSecond

  private def unreadable(op: String)(detail: String): RegistryError =
    RegistryError.StoreFailure(op, s"$table: unreadable item: $detail")

  private def failure(op: String, e: StorageError): RegistryError = e match {
    case StorageError.RetriesExhausted(_, _, last) if throttled(last) =>
      RegistryError.Throttled(op, e.message)
    case x if throttled(x) => RegistryError.Throttled(op, x.describe)
    case x if x.message.contains(ApiCallTimeout) =>
      RegistryError.Timeout(op, settings.apiCallTimeoutMillis)
    case StorageError.RetriesExhausted(_, _, last) if last.message.contains(ApiCallTimeout) =>
      RegistryError.Timeout(op, settings.apiCallTimeoutMillis)
    case other => RegistryError.StoreFailure(op, other.describe)
  }

  /**
   * `now` plus `seconds`, in whole epoch seconds (the TTL attribute's resolution). Overflow-safe: a
   * sum beyond the Long or `Instant` range is an InvalidRequest before any store call, never an
   * exception. Loaded settings bound the retention ([[JobRegistrySettings.MaxRetentionSeconds]]),
   * so this refuses only a `now` near `Instant.MAX` or settings built without the loader.
   */
  private def expiry(op: String, now: Instant, seconds: Long): R[Instant] =
    Try(Instant.ofEpochSecond(Math.addExact(now.getEpochSecond, seconds))).toOption
      .toRight(
        RegistryError.InvalidRequest(
          op,
          s"now ($now) plus the retention of $seconds s is outside the representable time range"
        )
      )

  private def validId(op: String, label: String, v: String): R[Unit] =
    if (v == null || v.isEmpty) Left(RegistryError.InvalidRequest(op, s"$label is empty"))
    else if (v.exists(c => c < ' ' || c == '\u007f'))
      Left(RegistryError.InvalidRequest(op, s"$label contains a control character"))
    else if (v.getBytes(StandardCharsets.UTF_8).length > settings.maxIdBytes)
      Left(
        RegistryError
          .InvalidRequest(op, s"$label is longer than max-id-bytes ${settings.maxIdBytes}")
      )
    else Right(())

  private def validPayload(op: String, p: String): R[Unit] =
    if (p == null) Left(RegistryError.InvalidRequest(op, "payload is null"))
    else if (p.getBytes(StandardCharsets.UTF_8).length > settings.maxPayloadBytes)
      Left(
        RegistryError.InvalidRequest(
          op,
          s"payload is longer than max-payload-bytes ${settings.maxPayloadBytes}"
        )
      )
    else Right(())

  private def validStatus(op: String, s: JobStatus): R[Unit] =
    if (s == null) Left(RegistryError.InvalidRequest(op, "status is null")) else Right(())

  private def validNow(op: String, now: Instant): R[Unit] =
    if (now == null) Left(RegistryError.InvalidRequest(op, "now is null")) else Right(())
}

object ItemStoreJobRegistry {

  /** Read-after-conflict rounds of one claim (a binding can expire or be released in between). */
  val MaxRounds = 3

  val Pk = "pk"
  val Sk = "sk"
  val RecordType = "recordType"
  val SchemaVersion = "schemaVersion"
  val Fingerprint = "fingerprint"
  val JobIdAttr = "jobId"
  val BindingState = "bindingState"
  val CreatedAt = "createdAt"
  val UpdatedAt = "updatedAt"
  val ExpiresAt = "expiresAt"
  val Status = "status"
  val Version = "version"
  val Payload = "payload"
  val PayloadSha256 = "payloadSha256"

  val Keys: KeySchema = KeySchema(Pk, Sk)
  val IdempotencySchema = "job-registry-idempotency-item-v1"
  val JobSchema = "job-registry-job-item-v1"
  val Active = "ACTIVE"
  val Released = "RELEASED"

  /** The message prefix the DynamoDB adapter gives an SDK API-call timeout. */
  val ApiCallTimeout = "ApiCallTimeoutException"

  /** Error codes (in the adapter's message) that mean the store throttled the request. */
  val ThrottleCodes: Vector[String] =
    Vector("ProvisionedThroughputExceededException", "RequestLimitExceeded", "ThrottlingException")

  def throttled(e: StorageError): Boolean =
    e.transient && ThrottleCodes.exists(c => e.message.contains(c))

  def idempotencyKey(key: String): ItemKey =
    ItemKey(Keys, s"idempotency#${Sha256.hexOfUtf8(key)}", "idempotency")

  def jobKey(jobId: String): ItemKey = ItemKey(Keys, s"job#$jobId", "job")

  final private[jobs] case class Binding(
      fingerprint: String,
      jobId: String,
      state: String,
      createdAt: Instant,
      expiresAtEpoch: Long
  ) {
    def live(now: Instant): Boolean = expiresAtEpoch > now.getEpochSecond
    def entry(key: String): IdempotencyEntry =
      IdempotencyEntry(key, fingerprint, jobId, createdAt, Instant.ofEpochSecond(expiresAtEpoch))
  }

  private def takeoverCondition(b: Binding): Condition =
    Condition.And(
      Condition.And(
        Condition.Equals(JobIdAttr, AttributeValue.S(b.jobId)),
        Condition.Equals(BindingState, AttributeValue.S(b.state))
      ),
      Condition.Equals(ExpiresAt, AttributeValue.long(b.expiresAtEpoch))
    )

  def idempotencyItem(e: IdempotencyEntry, state: String): Item =
    Item(
      idempotencyKey(e.key).attributes ++ Map(
        RecordType -> AttributeValue.S("IDEMPOTENCY"),
        SchemaVersion -> AttributeValue.S(IdempotencySchema),
        Fingerprint -> AttributeValue.S(e.fingerprint),
        JobIdAttr -> AttributeValue.S(e.jobId),
        BindingState -> AttributeValue.S(state),
        CreatedAt -> AttributeValue.S(e.createdAt.toString),
        ExpiresAt -> AttributeValue.long(e.expiresAt.getEpochSecond)
      )
    )

  def jobItem(j: StoredJob): Item =
    Item(
      jobKey(j.jobId).attributes ++ Map(
        RecordType -> AttributeValue.S("JOB"),
        SchemaVersion -> AttributeValue.S(JobSchema),
        JobIdAttr -> AttributeValue.S(j.jobId),
        Status -> AttributeValue.S(j.status.wire),
        Version -> AttributeValue.long(j.version),
        Payload -> AttributeValue.S(j.payload),
        PayloadSha256 -> AttributeValue.S(j.payloadSha256),
        CreatedAt -> AttributeValue.S(j.createdAt.toString),
        UpdatedAt -> AttributeValue.S(j.updatedAt.toString),
        ExpiresAt -> AttributeValue.long(j.expiresAt.getEpochSecond)
      )
    )

  private def str(i: Item, n: String): Either[String, String] =
    i.string(n).filter(_.nonEmpty).toRight(s"$n missing")

  private def instant(i: Item, n: String): Either[String, Instant] =
    str(i, n).flatMap(s => Try(Instant.parse(s)).toEither.left.map(_ => s"$n is not an instant"))

  private def num(i: Item, n: String): Either[String, Long] = i.long(n).toRight(s"$n missing")

  private[jobs] def decodeBinding(i: Item): Either[String, Binding] =
    for {
      _ <- str(i, SchemaVersion).filterOrElse(
        _ == IdempotencySchema,
        s"$SchemaVersion is not $IdempotencySchema"
      )
      fp <- str(i, Fingerprint)
      job <- str(i, JobIdAttr)
      state <- str(i, BindingState).filterOrElse(
        s => s == Active || s == Released,
        s"$BindingState unknown"
      )
      created <- instant(i, CreatedAt)
      exp <- num(i, ExpiresAt)
    } yield Binding(fp, job, state, created, exp)

  private[jobs] def decodeJob(i: Item): Either[String, StoredJob] =
    for {
      _ <- str(i, SchemaVersion).filterOrElse(_ == JobSchema, s"$SchemaVersion is not $JobSchema")
      id <- str(i, JobIdAttr)
      st <- str(i, Status).flatMap(s => JobStatus.fromWire(s).toRight(s"$Status '$s' unknown"))
      v <- num(i, Version).filterOrElse(_ >= 1L, s"$Version < 1")
      p <- i.string(Payload).toRight(s"$Payload missing")
      sha <- str(i, PayloadSha256)
      _ <- Either.cond(Sha256.contentHash(p) == sha, (), s"$PayloadSha256 does not match $Payload")
      created <- instant(i, CreatedAt)
      updated <- instant(i, UpdatedAt)
      exp <- num(i, ExpiresAt)
    } yield StoredJob(id, st, v, p, sha, created, updated, Instant.ofEpochSecond(exp))

  /** The estimated stored size of a job item (for reporting against the 400 KB item limit). */
  def estimatedJobBytes(j: StoredJob): Long = ItemContent.estimatedBytes(jobItem(j))
}
