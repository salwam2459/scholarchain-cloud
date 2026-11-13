package scholarchain.storage.items

import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes.{AuditEnv, AuditFixtures, RecordFixtures, TestClock}
import scholarchain.storage.ports._

class QueryAuditTableSpec extends AnyFunSuite {
  import AuditFixtures._

  private def recorded(o: Either[StorageError, AuditWriteOutcome]): AuditWriteOutcome.Recorded =
    o match {
      case Right(r: AuditWriteOutcome.Recorded) => r
      case other                                => fail(s"expected Recorded, got $other")
    }

  private def malformed(e: Either[StorageError, Option[StoredQueryAudit]], hint: String): Unit =
    e match {
      case Left(StorageError.Malformed("GetItem", m)) => assert(m.contains(hint), m)
      case other => fail(s"expected Malformed($hint), got $other")
    }

  test("the core fixtures are valid and within the test bounds") {
    Vector(queryAudit, refusedQueryAudit).foreach { a =>
      assert(Wire.validate(a).isRight, Wire.validate(a))
      assert(QueryAudit.checkBounds(a, bounds).isEmpty)
    }
  }

  test("QueryAudit is keyed (sessionId, queryId), never expires, and is not a loader table") {
    assert(Tables.QueryAudit.keys == KeySchema("sessionId", "queryId"))
    assert(Tables.QueryAudit.ttlAttribute.isEmpty)
    assert(Tables.QueryAudit.itemSchemaVersion == "query-audit-item-v1")
    assert(!Tables.all.contains(Tables.QueryAudit))
    assert(!Tables.all.map(_.itemSchemaVersion).contains(Tables.QueryAudit.itemSchemaVersion))
  }

  test("an answered audit round-trips with its key, derived, and provenance attributes") {
    val env = new AuditEnv
    val r = recorded(env.table.record(queryAudit))
    assert(r.sessionId == AuditSessionId && r.queryId == RecordFixtures.QueryId)
    val got = env.table.get(AuditSessionId, RecordFixtures.QueryId)
    assert(got.map(_.map(_.audit)) == Right(Some(queryAudit)))
    assert(got.toOption.flatten.map(_.contentSha256).contains(r.contentSha256))
    assert(got.toOption.flatten.map(_.recordedAt).contains("2026-11-12T09:00:00Z"))
    assert(got.toOption.flatten.map(_.bytes).contains(r.bytes))
    val item = env.audits.head
    assert(item.string("sessionId").contains(AuditSessionId))
    assert(item.string("queryId").contains(RecordFixtures.QueryId))
    assert(item.string("schemaVersion").contains("query-audit-item-v1"))
    assert(item.string("auditSchemaVersion").contains("query-audit-v1"))
    assert(item.bool("abstained").contains(false))
    assert(item.long("latencyMillis").contains(650L))
    assert(item.string("evidenceBundleId") == queryAudit.evidenceBundleId)
    assert(item.string("answerSha256") == queryAudit.answerSha256)
    assert(item.string("sourceDataset").contains("SCHOLARCHAIN"))
    assert(item.string("sourceRecordId").contains(RecordFixtures.QueryId))
    assert(item.string("contentSha256").contains(r.contentSha256))
    assert(!item.attributes.contains(Attr.ExpiresAt))
    assert(Wire.decode[QueryAudit](item.string("record").get) == Right(queryAudit))
  }

  test("a planner-refused audit (no plan, no bundle, no answer) round-trips") {
    val env = new AuditEnv
    recorded(env.table.record(refusedQueryAudit))
    assert(
      env.table.get(AuditSessionId, RefusedQueryId).map(_.map(_.audit)) ==
        Right(Some(refusedQueryAudit))
    )
    val item = env.audits.head
    assert(item.bool("abstained").contains(true))
    assert(!item.attributes.contains("evidenceBundleId"))
    assert(!item.attributes.contains("answerSha256"))
    assert(!item.attributes.contains(Attr.ExpiresAt))
  }

  test("a missing audit is None; the session listing is bounded and in queryId order") {
    val env = new AuditEnv
    assert(env.table.get(AuditSessionId, "qry-absent") == Right(None))
    env.table.record(refusedQueryAudit)
    env.table.record(queryAudit)
    val (page, more) = env.table.list(AuditSessionId).toOption.get
    assert(page.map(_.audit) == Vector(queryAudit, refusedQueryAudit))
    assert(!more)
    assert(env.table.list("other-session") == Right((Vector.empty, false)))
  }

  test("an identical retry is Unchanged and keeps the first recordedAt") {
    val env = new AuditEnv
    val first = recorded(env.table.record(queryAudit))
    env.clock.now = Instant.parse("2026-11-12T10:00:00Z")
    assert(
      env.table.record(queryAudit) ==
        Right(
          AuditWriteOutcome.Unchanged(AuditSessionId, RecordFixtures.QueryId, first.contentSha256)
        )
    )
    assert(env.audits.size == 1)
    assert(env.audits.head.string("recordedAt").contains("2026-11-12T09:00:00Z"))
  }

  test("a put whose response was lost is retried and resolves to Unchanged") {
    val env = new AuditEnv
    env.store.lostResponses = 1
    env.table.record(queryAudit) match {
      case Right(AuditWriteOutcome.Unchanged(_, _, sha)) =>
        assert(env.audits.head.string("contentSha256").contains(sha))
      case other => fail(s"expected Unchanged, got $other")
    }
    assert(env.retries == Vector("PutItem"))
    assert(env.store.calls == Vector("PutItem", "PutItem", "GetItem", "PutItem"))
  }

  test("a different audit under the same key is a Conflict and the stored audit is kept") {
    val env = new AuditEnv
    val first = recorded(env.table.record(queryAudit))
    val before = env.audits
    val changed = queryAudit.copy(latencyMillis = 700L)
    env.table.record(changed) match {
      case Right(c: AuditWriteOutcome.Conflict) =>
        assert(c.existingSha256.contains(first.contentSha256))
        assert(c.newSha256 != first.contentSha256)
      case other => fail(s"expected Conflict, got $other")
    }
    assert(env.audits == before)
    assert(
      env.table.get(AuditSessionId, RecordFixtures.QueryId).map(_.map(_.audit)) == Right(
        Some(queryAudit)
      )
    )
  }

  test("a stored item whose content no longer matches its hash is a Conflict, never replaced") {
    val env = new AuditEnv
    env.table.record(queryAudit)
    val tampered = env.audits.head ++ Map("latencyMillis" -> AttributeValue.long(1L))
    env.store.seed(env.tableName, tampered)
    env.table.record(queryAudit) match {
      case Right(c: AuditWriteOutcome.Conflict) => assert(c.detail.contains("does not match"))
      case other                                => fail(s"expected Conflict, got $other")
    }
    assert(env.audits == Vector(tampered))
  }

  test("malformed stored items fail closed on read") {
    val env = new AuditEnv
    env.table.record(queryAudit)
    val good = env.audits.head
    val key = (AuditSessionId, RecordFixtures.QueryId)
    def readWith(item: Item) = {
      env.store.seed(env.tableName, item)
      env.table.get(key._1, key._2)
    }
    val S = AttributeValue.S
    // content changed without its hash
    malformed(readWith(good ++ Map("record" -> S("{}"))), "does not match its contentSha256")
    // a record that is not JSON, with a consistent hash
    malformed(readWith(reseal(good ++ Map("record" -> S("not json")))), "record:")
    // a record core rejects (wrong source dataset), with a consistent hash
    val invalid =
      queryAudit.copy(provenance = auditProvenance.copy(sourceDataset = SourceType.Dblp))
    malformed(readWith(reseal(good ++ Map("record" -> S(Wire.encode(invalid))))), "record:")
    // a valid record of another query under this key
    val other = queryAudit.copy(
      queryId = "qry-synthetic-9",
      plan = Some(auditPlan.copy(queryId = "qry-synthetic-9")),
      evidenceBundleId =
        Some(EvidenceBundleId.of("qry-synthetic-9", queryAudit.evidenceIds).toOption.get),
      provenance = auditProvenance.copy(sourceRecordId = "qry-synthetic-9")
    )
    assert(Wire.validate(other).isRight, Wire.validate(other))
    malformed(readWith(reseal(good ++ Map("record" -> S(Wire.encode(other))))), "item key")
    // an unexpected attribute (for example a TTL), with a consistent hash
    malformed(
      readWith(reseal(good ++ Map(Attr.ExpiresAt -> AttributeValue.long(1L)))),
      "extra: expiresAt"
    )
    // a derived attribute that disagrees with the record, with a consistent hash
    malformed(readWith(reseal(good ++ Map("abstained" -> AttributeValue.Bool(true)))), "abstained")
    // another item layout
    malformed(
      readWith(reseal(good ++ Map("schemaVersion" -> S("query-audit-item-v0")))),
      "schemaVersion"
    )
    // no content hash
    malformed(readWith(Item(good.attributes - "contentSha256")), "contentSha256 missing")
    // recordedAt is not an instant (not content, so the hash still matches)
    malformed(readWith(good ++ Map("recordedAt" -> S("yesterday"))), "recordedAt")
    // the listing fails as a whole
    assert(env.table.list(AuditSessionId).left.exists(_.isInstanceOf[StorageError.Malformed]))
  }

  test("an audit above max-item-bytes is refused as TOO_LARGE and nothing is written") {
    val probe = new AuditEnv
    val size = recorded(probe.table.record(queryAudit)).bytes
    val at = new AuditEnv(Some(probe.limits.copy(maxItemBytes = size.toInt)))
    assert(at.table.record(queryAudit).isRight && at.audits.size == 1)
    val env = new AuditEnv(Some(probe.limits.copy(maxItemBytes = size.toInt - 1)))
    env.table.record(queryAudit) match {
      case Right(AuditWriteOutcome.Refused(_, _, RejectReason.TooLarge, d)) =>
        assert(d.contains("not truncated"))
      case other => fail(s"expected TooLarge, got $other")
    }
    assert(env.audits.isEmpty && env.store.calls.isEmpty)
  }

  test("invalid, out-of-bounds, and oversized-key audits are refused before any store call") {
    val env = new AuditEnv
    def refused(a: QueryAudit, reason: RejectReason, hint: String): Unit =
      env.table.record(a) match {
        case Right(AuditWriteOutcome.Refused(_, _, r, d)) =>
          assert(r == reason, d); assert(d.contains(hint), d)
        case other => fail(s"expected Refused($reason), got $other")
      }
    refused(null, RejectReason.InvalidRecord, "null")
    refused(
      queryAudit.copy(provenance = auditProvenance.copy(sourceRecordId = "qry-other")),
      RejectReason.InvalidRecord,
      "sourceRecordId"
    )
    refused(refusedQueryAudit.copy(abstained = false), RejectReason.InvalidRecord, "abstained")
    val tight = new AuditEnv
    val bounded = new QueryAuditTable(
      tight.store,
      tight.tableName,
      tight.retrier,
      tight.limits,
      bounds.copy(maxEvidenceItems = 1),
      tight.clock,
      _ => ()
    )
    bounded.record(queryAudit) match {
      case Right(AuditWriteOutcome.Refused(_, _, RejectReason.InvalidRecord, d)) =>
        assert(d.contains("runtime bounds"))
      case other => fail(s"expected a bounds refusal, got $other")
    }
    val shortKeys = new AuditEnv(Some(env.limits.copy(maxPartitionKeyBytes = 4)))
    shortKeys.table.record(queryAudit) match {
      case Right(AuditWriteOutcome.Refused(_, _, RejectReason.InvalidKey, _)) => ()
      case other => fail(s"expected InvalidKey, got $other")
    }
    assert(env.store.calls.isEmpty && tight.store.calls.isEmpty && shortKeys.store.calls.isEmpty)
  }

  test("store failures are Left: permanent at once, transient after the bounded retries") {
    val env = new AuditEnv
    env.store.failures += StorageError.Permanent("PutItem", "AccessDenied")
    assert(env.table.record(queryAudit) == Left(StorageError.Permanent("PutItem", "AccessDenied")))
    val budget = env.settings.retry.maxAttempts
    (1 to budget).foreach(_ => env.store.failures += StorageError.Transient("PutItem", "throttled"))
    env.table.record(queryAudit) match {
      case Left(StorageError.RetriesExhausted("PutItem", n, _)) => assert(n == budget)
      case other => fail(s"expected RetriesExhausted, got $other")
    }
    assert(env.audits.isEmpty)
    // the caller retries the same audit once the store recovers
    assert(env.table.record(queryAudit).exists(_.isInstanceOf[AuditWriteOutcome.Recorded]))
  }

  test("a read with a malformed key is refused without a store call") {
    val env = new AuditEnv
    assert(env.table.get("", RecordFixtures.QueryId).isLeft)
    assert(env.table.get(AuditSessionId, "bad key#1").isLeft)
    assert(env.table.list("").isLeft)
    assert(env.store.calls.isEmpty)
  }
}

class InMemoryQueryAuditsSpec extends AnyFunSuite {
  import AuditFixtures._

  private def port(limits: QueryAuditLimits = new AuditEnv().limits) =
    new InMemoryQueryAudits(limits, bounds, new TestClock(Instant.parse("2026-11-12T09:00:00Z")))

  test("both fixtures round-trip; a retry is Unchanged; a different audit is a Conflict") {
    val p = port()
    assert(p.record(queryAudit).exists(_.isInstanceOf[AuditWriteOutcome.Recorded]))
    assert(p.record(refusedQueryAudit).exists(_.isInstanceOf[AuditWriteOutcome.Recorded]))
    assert(
      p.get(AuditSessionId, RecordFixtures.QueryId).map(_.map(_.audit)) == Right(Some(queryAudit))
    )
    assert(
      p.get(AuditSessionId, RefusedQueryId).map(_.map(_.audit)) == Right(Some(refusedQueryAudit))
    )
    assert(p.get(AuditSessionId, "qry-absent") == Right(None))
    assert(p.record(queryAudit).exists(_.isInstanceOf[AuditWriteOutcome.Unchanged]))
    assert(
      p.record(queryAudit.copy(latencyMillis = 700L))
        .exists(_.isInstanceOf[AuditWriteOutcome.Conflict])
    )
    assert(p.recorded == Vector(queryAudit, refusedQueryAudit))
  }

  test("it applies the table's rules: same hash and size, same refusals") {
    val env = new AuditEnv
    val viaTable = env.table.record(queryAudit)
    val viaMemory = port().record(queryAudit)
    (viaTable, viaMemory) match {
      case (Right(t: AuditWriteOutcome.Recorded), Right(m: AuditWriteOutcome.Recorded)) =>
        assert(t == m)
      case other => fail(s"expected two Recorded outcomes, got $other")
    }
    val small = port(env.limits.copy(maxItemBytes = 100))
    small.record(queryAudit) match {
      case Right(AuditWriteOutcome.Refused(_, _, RejectReason.TooLarge, _)) => ()
      case other => fail(s"expected TooLarge, got $other")
    }
    assert(small.recorded.isEmpty)
    assert(
      port().record(queryAudit.copy(sessionId = "")).exists {
        case AuditWriteOutcome.Refused(_, _, RejectReason.InvalidRecord, _) => true
        case _                                                              => false
      }
    )
  }
}
