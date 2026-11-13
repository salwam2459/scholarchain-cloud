package scholarchain.storage.items

import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes._
import scholarchain.storage.ports._

/**
 * Access pattern U3: the audit of a query by query ID alone, through create-only query pointers.
 */
class QueryAuditLookupSpec extends AnyFunSuite {
  import AuditFixtures._

  private val Q = RecordFixtures.QueryId
  private val OtherSession = "session-synthetic-2"

  private def memory(env: AuditEnv) =
    new InMemoryQueryAudits(
      env.limits,
      bounds,
      new TestClock(Instant.parse("2026-11-12T09:00:00Z"))
    )

  private def table(env: AuditEnv, store: ItemStore) =
    new QueryAuditTable(store, env.tableName, env.retrier, env.limits, bounds, env.clock, _ => ())

  private def malformed(r: Either[AuditLookupError, Option[StoredQueryAudit]], hint: String) =
    r match {
      case Left(AuditLookupError.Store(StorageError.Malformed(_, m))) =>
        assert(m.contains(hint), m)
      case other => fail(s"expected Store(Malformed) containing '$hint', got $other")
    }

  /** Replaces a pointer's contentSha256 with the hash of its current content. */
  private def resealPointer(i: Item): Item =
    i ++ Map(
      Attr.ContentSha256 -> AttributeValue.S(
        ItemContent.hash(i, i.attributes.keySet - Attr.ContentSha256)
      )
    )

  test(
    "found: the audit by query ID equals the audit by key; the pointer holds keys, hash, and provenance"
  ) {
    val env = new AuditEnv
    env.table.record(queryAudit)
    val byKey = env.table.get(AuditSessionId, Q).toOption.flatten.get
    assert(env.table.getByQueryId(Q) == Right(Some(byKey)))
    val p = env.pointers match {
      case Vector(one) => one
      case other       => fail(s"expected one pointer, got $other")
    }
    assert(p.string("sessionId").contains(s"query#$Q"))
    assert(p.string("queryId").contains(AuditSessionId))
    assert(p.string(QueryAuditTable.PointerQueryId).contains(Q))
    assert(p.string(QueryAuditTable.PointerSessionId).contains(AuditSessionId))
    assert(p.string(QueryAuditTable.PointerAuditSha256).contains(byKey.contentSha256))
    assert(p.string(Attr.SchemaVersion).contains("query-audit-pointer-item-v1"))
    assert(ItemProvenance.decode(p) == Right(ItemProvenance.fromCore(queryAudit.provenance)))
    assert(!p.attributes.contains(QueryAuditTable.Record))
  }

  test("not found: an unrecorded query ID is None") {
    val env = new AuditEnv
    env.table.record(refusedQueryAudit)
    assert(env.table.getByQueryId(Q) == Right(None))
    assert(memory(env).getByQueryId(Q) == Right(None))
  }

  test("an identical retry is Unchanged and writes no second pointer") {
    val env = new AuditEnv
    env.table.record(queryAudit)
    val before = env.stored
    assert(env.table.record(queryAudit).exists(_.isInstanceOf[AuditWriteOutcome.Unchanged]))
    assert(env.stored == before && env.pointers.size == 1)
    val mem = memory(env)
    mem.record(queryAudit)
    assert(mem.record(queryAudit).exists(_.isInstanceOf[AuditWriteOutcome.Unchanged]))
    assert(mem.getByQueryId(Q).map(_.map(_.audit)) == Right(Some(queryAudit)))
  }

  test("an interrupted record (audit stored, pointer write failed) is completed by the retry") {
    val env = new AuditEnv
    val failing = table(env, new FailingNthPut(env.store, failAt = 2))
    assert(failing.record(queryAudit) == Left(StorageError.Permanent("PutItem", "AccessDenied")))
    assert(env.audits.size == 1 && env.pointers.isEmpty)
    assert(env.table.getByQueryId(Q) == Right(None))
    assert(env.table.record(queryAudit).exists(_.isInstanceOf[AuditWriteOutcome.Unchanged]))
    assert(env.pointers.size == 1)
    assert(env.table.getByQueryId(Q).map(_.map(_.audit)) == Right(Some(queryAudit)))
  }

  test("a different pointer under the key is a Conflict and is kept") {
    val env = new AuditEnv
    env.table.record(queryAudit)
    val forged = resealPointer(
      env.pointers.head ++ Map(
        QueryAuditTable.PointerAuditSha256 -> AttributeValue.S(Sha256.contentHash("other"))
      )
    )
    env.store.seed(env.tableName, forged)
    env.table.record(queryAudit) match {
      case Right(c: AuditWriteOutcome.Conflict) => assert(c.detail.contains("query pointer"))
      case other                                => fail(s"expected Conflict, got $other")
    }
    assert(env.pointers == Vector(forged))
  }

  test("a pointer is never returned by get, list, or recorded") {
    val env = new AuditEnv
    env.table.record(queryAudit)
    env.table.record(refusedQueryAudit)
    env.store.calls.clear()
    assert(env.table.get(s"query#$Q", AuditSessionId).isLeft)
    assert(env.table.list(s"query#$Q").isLeft)
    assert(env.store.calls.isEmpty)
    assert(
      env.table.list(AuditSessionId).map(_._1.map(_.audit)) ==
        Right(Vector(queryAudit, refusedQueryAudit))
    )
    val mem = memory(env)
    mem.record(queryAudit)
    assert(mem.get(s"query#$Q", AuditSessionId).isLeft)
    assert(mem.recorded == Vector(queryAudit))
  }

  test("a malformed query ID is refused without a store call") {
    val env = new AuditEnv
    Vector(null, "", "bad key#1", s"query#$Q").foreach { id =>
      assert(
        env.table.getByQueryId(id).left.exists(_.isInstanceOf[AuditLookupError.InvalidQueryId]),
        String.valueOf(id)
      )
      assert(
        memory(env).getByQueryId(id).left.exists(_.isInstanceOf[AuditLookupError.InvalidQueryId]),
        String.valueOf(id)
      )
    }
    assert(env.store.calls.isEmpty)
  }

  test("store failures: permanent at once; transient after the bounded retries") {
    val env = new AuditEnv
    env.table.record(queryAudit)
    env.store.failures += StorageError.Permanent("Query", "AccessDenied")
    assert(
      env.table.getByQueryId(Q) ==
        Left(AuditLookupError.Store(StorageError.Permanent("Query", "AccessDenied")))
    )
    (1 to env.settings.retry.maxAttempts).foreach(_ =>
      env.store.failures += StorageError.Transient("Query", "throttled")
    )
    env.table.getByQueryId(Q) match {
      case Left(AuditLookupError.Store(StorageError.RetriesExhausted("Query", _, _))) => ()
      case other => fail(s"expected RetriesExhausted, got $other")
    }
    env.store.failures += StorageError.Transient("GetItem", "throttled")
    assert(env.table.getByQueryId(Q).map(_.map(_.audit)) == Right(Some(queryAudit)))
  }

  test("one query ID in two sessions is AmbiguousQuery, never a guess") {
    val env = new AuditEnv
    val mem = memory(env)
    val second = queryAudit.copy(sessionId = OtherSession)
    Vector(queryAudit, second).foreach { a =>
      assert(env.table.record(a).exists(_.isInstanceOf[AuditWriteOutcome.Recorded]))
      assert(mem.record(a).exists(_.isInstanceOf[AuditWriteOutcome.Recorded]))
    }
    val expected = Left(AuditLookupError.AmbiguousQuery(Q, Vector(AuditSessionId, OtherSession)))
    assert(env.table.getByQueryId(Q) == expected)
    assert(mem.getByQueryId(Q) == expected)
  }

  test(
    "integrity: a tampered pointer, a pointer to a missing audit, or another audit refuses the read"
  ) {
    val env = new AuditEnv
    env.table.record(queryAudit)
    val good = env.pointers.head
    env.store.seed(
      env.tableName,
      good ++ Map(QueryAuditTable.PointerQueryId -> AttributeValue.S("qry-x"))
    )
    malformed(env.table.getByQueryId(Q), "does not match its contentSha256")
    env.store.seed(
      env.tableName,
      resealPointer(
        good ++ Map(QueryAuditTable.PointerAuditSha256 -> AttributeValue.S(Sha256.contentHash("x")))
      )
    )
    malformed(env.table.getByQueryId(Q), "differs from the audit the pointer recorded")
    val empty = new AuditEnv
    empty.store.seed(empty.tableName, good)
    malformed(empty.table.getByQueryId(Q), "missing audit")
  }

  test("the in-memory port agrees with the table") {
    val env = new AuditEnv
    val mem = memory(env)
    Vector(queryAudit, refusedQueryAudit).foreach { a =>
      env.table.record(a); mem.record(a)
    }
    Vector(Q, RefusedQueryId, "qry-absent").foreach { q =>
      assert(
        env.table.getByQueryId(q).map(_.map(_.audit)) == mem.getByQueryId(q).map(_.map(_.audit)),
        q
      )
    }
  }
}
