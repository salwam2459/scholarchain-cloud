package scholarchain.tests.storage

import java.time.Duration

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.items.*
import scholarchain.storage.ports.*
import scholarchain.tests.storage.StorageKit.*

/**
 * Category 6, DynamoDB conditional-write behavior (Phase 7 "Required tests": DynamoDB
 * conditional-write behavior; Gate: "DynamoDB keys support stated access patterns", TTL "only where
 * data is genuinely disposable").
 *
 * Requirements covered:
 *   - R-COND-CREATE: a create is conditioned on the key being free; an identical retry is
 *     Unchanged; a different record under the same key is a Conflict and the stored item is kept.
 *   - R-COND-LOST: a create or update whose response was lost resolves on retry to Unchanged (the
 *     same content) or Conflict (a concurrent different write), never to a second write.
 *   - R-COND-UPDATE: answer updates are conditioned on the version and on no answer being present
 *     (QuerySession) and on the bundle hash (EvidenceBundle); stale versions, different answers,
 *     and tampered bundles are conflicts; a missing item is ITEM_MISSING.
 *   - R-COND-BATCH: UnprocessedItems are resubmitted alone, within the bounded attempt budget, and
 *     what is still unprocessed is reported, never dropped.
 *   - R-COND-TTL: only QuerySession items carry a TTL attribute; every other table refuses one.
 *   - R-COND-KEYS: the documented access patterns work against the keys (GetItem and prefix Query).
 */
class ConditionalWriteSpec extends AnyFunSuite {

  private def isA[T](o: ItemWriteOutcome)(implicit ct: scala.reflect.ClassTag[T]): Boolean =
    ct.runtimeClass.isInstance(o)

  // ------------------------------------------------------------------ create

  test("R-COND-CREATE: create once, identical retry Unchanged, conflicting write kept out") {
    val dy = dynamo()
    val d = decision()
    assert(isA[ItemWriteOutcome.Created](dy.links.put(d, _ => ())))
    val stored = dy.store.items(dy.names.entityLinkCache)
    assert(isA[ItemWriteOutcome.Unchanged](dy.links.put(d, _ => ())))
    val conflict = dy.links.put(d.copy(confidence = 0.42), _ => ())
    assert(isA[ItemWriteOutcome.Conflict](conflict), conflict)
    assert(dy.store.items(dy.names.entityLinkCache) == stored, "the stored item must not change")
    assert(dy.links.get(d.sourceId, d.policyVersion, d.runId, d.targetId) == Right(Some(d)))
    // Every create carried a key-free condition on the partition key.
    assert(
      dy.store.conditions
        .filter(_._1 == "putIf")
        .forall(
          _._3 == Condition.AttributeNotExists(Tables.EntityLinkCache.keys.partitionKey)
        )
    )
    assert(dy.store.mutations == 1)
  }

  test("R-COND-CREATE: a new policy version or run is added beside the old decision") {
    val dy = dynamo()
    val d = decision()
    dy.links.put(d, _ => ())
    val v2 = decision(policy = "er-v2")
    assert(isA[ItemWriteOutcome.Created](dy.links.put(v2, _ => ())))
    assert(dy.store.items(dy.names.entityLinkCache).size == 2)
    val (v1Only, more) =
      dy.links.candidates(d.sourceId, "er-v1", RunIdValue).fold(e => fail(e.describe), identity)
    assert(v1Only == Vector(d) && !more)
  }

  test("R-COND-CREATE: key components that contain the separator are refused (no prefix clash)") {
    val dy = dynamo()
    val out = dy.links.put(decision(policy = "er#v1"), _ => ())
    assert(
      out match {
        case ItemWriteOutcome.Rejected(_, _, RejectReason.InvalidKey, _) => true; case _ => false
      },
      out
    )
    assert(dy.store.calls.isEmpty)
  }

  test("R-COND-CREATE: an item whose stored hash does not match its content is a conflict") {
    val dy = dynamo()
    val d = decision()
    dy.links.put(d, _ => ())
    val item = dy.store.items(dy.names.entityLinkCache).head
    dy.store.plant(dy.names.entityLinkCache, item ++ Map("confidence" -> AttributeValue.N("0.5")))
    assert(isA[ItemWriteOutcome.Conflict](dy.links.put(d, _ => ())))
  }

  // ------------------------------------------------------------------ lost responses

  test("R-COND-LOST: a create whose response was lost resolves to Unchanged on retry") {
    val dy = dynamo()
    dy.store.lostPutResponses = 1
    val retries = scala.collection.mutable.ArrayBuffer.empty[String]
    val out = dy.links.put(decision(), a => retries += a.operation)
    assert(isA[ItemWriteOutcome.Unchanged](out), out)
    assert(retries.toVector == Vector("PutItem"))
    assert(dy.store.items(dy.names.entityLinkCache).size == 1 && dy.store.mutations == 1)
  }

  test("R-COND-LOST: a lost create racing a different concurrent write ends as Conflict") {
    val dy = dynamo()
    val d = decision()
    dy.store.failNext("putIf", StorageError.Transient("PutItem", "timeout"))
    // The concurrent writer stores a different record under the same key first.
    val other = EntityLinkCacheTable.itemOf(d.copy(confidence = 0.1)).toOption.get
    val withHash = other ++ Map(
      Attr.ContentSha256 -> AttributeValue.S(ItemContent.hash(other, other.attributes.keySet))
    )
    dy.store.plant(dy.names.entityLinkCache, withHash)
    val out = dy.links.put(d, _ => ())
    assert(isA[ItemWriteOutcome.Conflict](out), out)
    assert(dy.store.items(dy.names.entityLinkCache) == Vector(withHash))
  }

  test("R-COND-LOST: an answer update whose response was lost resolves to Unchanged") {
    val dy = dynamo()
    val p = plan()
    dy.sessions.create("s1", p, provenance(), _ => ())
    dy.store.lostUpdateResponses = 1
    val bundleId = bundle().bundleId
    val ans = Sha256.contentHash("answer")
    val out = dy.sessions.recordAnswer("s1", p.queryId, 1L, bundleId, ans, _ => ())
    assert(isA[ItemWriteOutcome.Unchanged](out), out)
    val rec = dy.sessions.get("s1", p.queryId).toOption.flatten.get
    assert(rec.version == 2L && rec.answerSha256.contains(ans))
  }

  // ------------------------------------------------------------------ QuerySession updates

  test("R-COND-UPDATE: the answer is recorded once, conditioned on version and no answer") {
    val dy = dynamo()
    val p = plan()
    dy.sessions.create("s1", p, provenance(), _ => ())
    val b = bundle().bundleId
    val a1 = Sha256.contentHash("answer 1")
    assert(
      isA[ItemWriteOutcome.Updated](dy.sessions.recordAnswer("s1", p.queryId, 1L, b, a1, _ => ()))
    )
    val cond = dy.store.conditions.filter(_._1 == "updateIf").head._3
    assert(dy.store.evaluate(cond, None) == false)
    assert(
      cond == Condition.And(
        Condition.Equals(QuerySessionTable.Version, AttributeValue.N("1")),
        Condition.AttributeNotExists(QuerySessionTable.AnswerSha256)
      )
    )
    // The same answer again (a client retry) is Unchanged.
    assert(
      isA[ItemWriteOutcome.Unchanged](dy.sessions.recordAnswer("s1", p.queryId, 1L, b, a1, _ => ()))
    )
    // A different answer, with the stale or the current version, is a Conflict; nothing changes.
    val before = dy.store.items(dy.names.querySession)
    val a2 = Sha256.contentHash("answer 2")
    assert(
      isA[ItemWriteOutcome.Conflict](dy.sessions.recordAnswer("s1", p.queryId, 1L, b, a2, _ => ()))
    )
    assert(
      isA[ItemWriteOutcome.Conflict](dy.sessions.recordAnswer("s1", p.queryId, 2L, b, a2, _ => ()))
    )
    assert(dy.store.items(dy.names.querySession) == before)
    assert(dy.sessions.get("s1", p.queryId).toOption.flatten.get.answerSha256.contains(a1))
  }

  test("R-COND-UPDATE: a stale expected version is a conflict even when no answer is stored") {
    val dy = dynamo()
    val p = plan()
    dy.sessions.create("s1", p, provenance(), _ => ())
    val out = dy.sessions.recordAnswer(
      "s1",
      p.queryId,
      7L,
      bundle().bundleId,
      Sha256.contentHash("a"),
      _ => ()
    )
    assert(isA[ItemWriteOutcome.Conflict](out), out)
    assert(dy.sessions.get("s1", p.queryId).toOption.flatten.get.version == 1L)
  }

  test("R-COND-UPDATE: an answer for a missing session is ITEM_MISSING and creates nothing") {
    val dy = dynamo()
    val out = dy.sessions.recordAnswer(
      "s-none",
      "q-none",
      1L,
      bundle().bundleId,
      Sha256.contentHash("a"),
      _ => ()
    )
    assert(
      out match {
        case ItemWriteOutcome.Rejected(_, _, RejectReason.ItemMissing, _) => true; case _ => false
      },
      out
    )
    assert(dy.store.items(dy.names.querySession).isEmpty)
  }

  test("R-COND-UPDATE: a retried session create is Unchanged later; another plan is a Conflict") {
    val dy = dynamo()
    val p = plan()
    dy.sessions.create("s1", p, provenance(), _ => ())
    val first = dy.store.items(dy.names.querySession)
    dy.now = FixedInstant.plus(Duration.ofMinutes(5))
    assert(isA[ItemWriteOutcome.Unchanged](dy.sessions.create("s1", p, provenance(), _ => ())))
    assert(
      isA[ItemWriteOutcome.Conflict](
        dy.sessions.create("s1", plan(question = "Other?"), provenance(), _ => ())
      )
    )
    assert(dy.store.items(dy.names.querySession) == first, "TTL and plan must not be rewritten")
  }

  // ------------------------------------------------------------------ EvidenceBundle updates

  test("R-COND-UPDATE: the answer is attached under the bundle hash; others are conflicts") {
    val dy = dynamo()
    val b = bundle(items = Vector(evidenceItem(r(0)), evidenceItem(r(1))))
    dy.bundles.put(b, _ => ())
    // The bundle is selected by key: the table also holds evidence pointer items (Phase 10).
    val bundleHash = storedBundleItem(dy, b).string(Attr.ContentSha256).get
    val a = answer(b)
    assert(isA[ItemWriteOutcome.Updated](dy.bundles.attachAnswer(a, _ => ())))
    val cond = dy.store.conditions.filter(_._1 == "updateIf").head._3
    assert(
      cond == Condition.And(
        Condition.Equals(Attr.ContentSha256, AttributeValue.S(bundleHash)),
        Condition.AttributeNotExists(EvidenceBundleTable.AnswerSha256)
      )
    )
    assert(isA[ItemWriteOutcome.Unchanged](dy.bundles.attachAnswer(a, _ => ())))
    val before = dy.store.items(dy.names.evidenceBundle)
    assert(
      isA[ItemWriteOutcome.Conflict](dy.bundles.attachAnswer(answer(b, "Different."), _ => ()))
    )
    assert(dy.store.items(dy.names.evidenceBundle) == before)
  }

  test("R-COND-UPDATE: an answer citing evidence outside the bundle is refused without a write") {
    val dy = dynamo()
    val b = bundle()
    dy.bundles.put(b, _ => ())
    val stray = evidenceItem(r(5)).evidenceId
    val a = answer(b)
    val bad = a.copy(claims = a.claims.map(_.copy(evidenceIds = Vector(stray))))
    val out = dy.bundles.attachAnswer(bad, _ => ())
    assert(
      out match {
        case ItemWriteOutcome.Rejected(_, _, RejectReason.InvalidRecord, _) => true; case _ => false
      },
      out
    )
    assert(dy.store.count("updateIf") == 0)
  }

  test(
    "R-COND-UPDATE: a different bundle under an existing bundle ID is a Conflict, never stored"
  ) {
    val dy = dynamo()
    val b = bundle()
    dy.bundles.put(b, _ => ())
    // Same ID (the bundle ID hashes evidence IDs, not scores), different scores: a Conflict.
    val sameId = b.copy(items = b.items.map(_.copy(score = 0.99)))
    assert(sameId.bundleId == b.bundleId)
    assert(isA[ItemWriteOutcome.Conflict](dy.bundles.put(sameId, _ => ())))
    assert(dy.bundles.get(b.queryId, b.bundleId) == Right(Some(StoredEvidence(b, None))))
  }

  test("R-COND-UPDATE: a different registry description of the same table is a Conflict") {
    val dy = dynamo()
    val t1 =
      exportTable("m", Vector("m/window=2001-2002/p0.parquet" -> utf8("one")), Map(Window -> 1L))
    val t2 =
      exportTable("m", Vector("m/window=2001-2002/p0.parquet" -> utf8("two")), Map(Window -> 1L))
    assert(isA[ItemWriteOutcome.Created](dy.artifacts.register(artifact(t1), _ => ())))
    assert(isA[ItemWriteOutcome.Conflict](dy.artifacts.register(artifact(t2), _ => ())))
    assert(
      dy.artifacts.get(RunIdValue, LoadTarget.DynamoDb, "m").map(_.map(_.table)) == Right(Some(t1))
    )
  }

  // ------------------------------------------------------------------ BatchWriteItem

  private def ledgerItem(i: Int): Item = Item(
    Map(
      "runId" -> AttributeValue.S(RunIdValue),
      "eventKey" -> AttributeValue.S(f"k$i%04d"),
      "n" -> AttributeValue.long(i.toLong)
    )
  )

  test("R-COND-BATCH: UnprocessedItems are resubmitted alone until written, within the budget") {
    val dy = dynamo()
    val items = (0 until 3).toVector.map(ledgerItem)
    dy.store.unprocessed =
      (call, sent) => if (call == 1) sent.drop(1) else if (call == 2) sent.take(1) else Vector.empty
    val w = new BatchItemWriter(dy.store, dy.retrierUsed, dy.limits)
    val res = w.putAll(dy.names.runLedger, Tables.RunLedger.keys, items, _ => ())
    assert(res.complete && res.written == 3, res)
    assert(dy.store.batches.map(_._2.size).toVector == Vector(3, 2, 1))
    assert(dy.store.items(dy.names.runLedger).size == 3)
    assert(dy.sleeper.delays.size == 2 && dy.sleeper.delays.forall(_ <= 25L))
  }

  test("R-COND-BATCH: persistent UnprocessedItems stop at max-attempts and are reported") {
    val dy = dynamo()
    val items = (0 until 5).toVector.map(ledgerItem) // batches of 3 and 2
    dy.store.unprocessed = (_, sent) => sent.takeRight(1)
    val w = new BatchItemWriter(dy.store, dy.retrierUsed, dy.limits)
    val res = w.putAll(dy.names.runLedger, Tables.RunLedger.keys, items, _ => ())
    assert(!res.complete)
    assert(res.error.exists(_.isInstanceOf[StorageError.RetriesExhausted]), res.error)
    assert(dy.store.count("batchPut") == dy.retrierUsed.policy.maxAttempts)
    // The last item of batch 1 plus all of batch 2 are reported, nothing is silently dropped.
    assert(res.unprocessed.map(_.long("n").get) == Vector(2L, 3L, 4L))
    assert(res.written == 2)
    assert(res.written + res.unprocessed.size == items.size)
  }

  test("R-COND-BATCH: duplicate keys, oversized items, and foreign unprocessed items are refused") {
    val dy = dynamo()
    val w = new BatchItemWriter(dy.store, dy.retrierUsed, dy.limits)
    val dup = w.putAll(
      dy.names.runLedger,
      Tables.RunLedger.keys,
      Vector(ledgerItem(1), ledgerItem(1)),
      _ => ()
    )
    assert(dup.error.isDefined && dup.written == 0)
    val huge =
      ledgerItem(2) ++ Map("blob" -> AttributeValue.S("x" * (Settings.dynamodb.maxItemBytes + 1)))
    val big = w.putAll(dy.names.runLedger, Tables.RunLedger.keys, Vector(huge), _ => ())
    assert(big.error.isDefined && big.unprocessed == Vector(huge))
    assert(dy.store.count("batchPut") == 0)
    dy.store.unprocessed = (_, _) => Vector(ledgerItem(99))
    val foreign =
      w.putAll(dy.names.runLedger, Tables.RunLedger.keys, Vector(ledgerItem(3)), _ => ())
    assert(
      foreign.error.exists(e => !e.transient && !e.isInstanceOf[StorageError.RetriesExhausted]),
      foreign
    )
    assert(dy.store.count("batchPut") == 1, "a protocol violation is not retried")
  }

  // ------------------------------------------------------------------ TTL

  test("R-COND-TTL: only QuerySession has a TTL; its items expire at created + configured TTL") {
    assert(Tables.all.filter(_.ttlAttribute.isDefined) == Vector(Tables.QuerySession))
    val dy = dynamo()
    dy.links.put(decision(), _ => ())
    dy.sessions.create("s1", plan(), provenance(), _ => ())
    dy.bundles.put(bundle(), _ => ())
    dy.artifacts.register(
      artifact(
        exportTable("m", Vector("m/window=2001-2002/p.parquet" -> utf8("x")), Map(Window -> 1L))
      ),
      _ => ()
    )
    val l = dy.ledger(); l.record(LoadEvent.Finished(RunIdValue, "s3", "x", 0, 0, 0, true))
    dy.store.tables.foreach { case (name, t) =>
      t.values.foreach { item =>
        val has = item.attributes.contains(Attr.ExpiresAt)
        assert(has == (name == dy.names.querySession), s"$name expiresAt=$has")
      }
    }
    val q = dy.store.items(dy.names.querySession).head
    assert(
      q.long(Attr.ExpiresAt)
        .contains(FixedInstant.getEpochSecond + Settings.dynamodb.querySessionTtlSeconds)
    )
  }

  test(
    "R-COND-TTL: a TTL attribute on a non-TTL table, or a missing one on QuerySession, is refused"
  ) {
    val dy = dynamo()
    val item = EntityLinkCacheTable.itemOf(decision()).toOption.get ++ Map(
      Attr.ExpiresAt -> AttributeValue.long(1L)
    )
    val out = dy.writer.create(
      dy.names.entityLinkCache,
      Tables.EntityLinkCache,
      item,
      item.attributes.keySet,
      _ => ()
    )
    assert(
      out match {
        case ItemWriteOutcome.Rejected(_, _, RejectReason.InvalidMetadata, _) => true;
        case _                                                                => false
      },
      out
    )
    val upd = dy.writer.update(
      dy.names.evidenceBundle,
      Tables.EvidenceBundle,
      ItemKey(Tables.EvidenceBundle.keys, "q", "b"),
      Map(Attr.ExpiresAt -> AttributeValue.long(1L)),
      Condition.AttributeExists("queryId"),
      Sha256.contentHash("u"),
      _ => false,
      _ => ()
    )
    assert(isA[ItemWriteOutcome.Rejected](upd), upd)
    val noTtl = Item(
      Map(
        "sessionId" -> AttributeValue.S("s"),
        "queryId" -> AttributeValue.S("q"),
        Attr.SchemaVersion -> AttributeValue.S(Tables.QuerySession.itemSchemaVersion)
      ) ++ ItemProvenance.fromCore(provenance()).attributes
    )
    val q = dy.writer.create(
      dy.names.querySession,
      Tables.QuerySession,
      noTtl,
      noTtl.attributes.keySet,
      _ => ()
    )
    assert(isA[ItemWriteOutcome.Rejected](q), q)
    assert(dy.store.count("putIf") == 0 && dy.store.count("updateIf") == 0)
  }

  test("R-COND-TTL: reads ignore an expired session even before TTL deletion removes it") {
    val dy = dynamo()
    dy.sessions.create("s1", plan(), provenance(), _ => ())
    dy.now = FixedInstant.plusSeconds(Settings.dynamodb.querySessionTtlSeconds + 1)
    assert(dy.sessions.get("s1", "q-adv-1") == Right(None))
    assert(dy.sessions.list("s1").map(_._1) == Right(Vector.empty))
    assert(dy.store.items(dy.names.querySession).size == 1)
  }

  test("R-COND-KEYS: the documented access patterns are served by the keys alone") {
    val dy = dynamo()
    val t = (0 until 3).map(i =>
      exportTable(
        s"t$i",
        Vector(s"t$i/window=2001-2002/p.parquet" -> utf8(s"$i")),
        Map(Window -> 1L)
      )
    )
    dy.artifacts.register(artifact(t(0), LoadTarget.DynamoDb), _ => ())
    dy.artifacts.register(artifact(t(1), LoadTarget.Neptune), _ => ())
    dy.artifacts.register(artifact(t(2), LoadTarget.Neptune), _ => ())
    val nep = dy.artifacts.list(RunIdValue, Some(LoadTarget.Neptune)).toOption.get._1
    assert(nep.map(_.table.table) == Vector("t1", "t2"))
    assert(dy.artifacts.list(RunIdValue, None).toOption.get._1.size == 3)
    assert(dy.artifacts.list(OtherRunId, None).toOption.get._1.isEmpty)
    (0 until 3).foreach(i => dy.sessions.create("s1", plan(s"q$i"), provenance(), _ => ()))
    assert(dy.sessions.list("s1").toOption.get._1.map(_.queryId) == Vector("q0", "q1", "q2"))
  }
}
