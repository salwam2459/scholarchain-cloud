package scholarchain.storage.items

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes.{DynamoEnv, DynamoRunFixture, RecordFixtures}
import scholarchain.storage.ports._

class TableSchemasSpec extends AnyFunSuite {
  import RecordFixtures._

  test("every table has explicit, distinct partition and sort keys and its own item schema") {
    assert(
      Tables.all.map(_.logical) ==
        Vector("RunLedger", "EntityLinkCache", "QuerySession", "EvidenceBundle", "ArtifactRegistry")
    )
    Tables.all.foreach { t =>
      assert(t.keys.partitionKey.nonEmpty && t.keys.sortKey.nonEmpty, t)
      assert(t.keys.partitionKey != t.keys.sortKey, t)
    }
    assert(Tables.all.map(_.itemSchemaVersion).distinct.size == 5)
  }

  test("TTL is defined only on QuerySession; audit and evidence tables never expire") {
    assert(Tables.all.filter(_.ttlAttribute.isDefined).map(_.logical) == Vector("QuerySession"))
    assert(Tables.QuerySession.ttlAttribute.contains(Attr.ExpiresAt))
  }

  test("items written by every table carry a TTL attribute only on QuerySession") {
    val env = new DynamoEnv
    env.links.put(decision(), _ => ())
    env.evidence.put(bundle(), _ => ())
    env.sessions.create("session-1", queryPlan, provenance, _ => ())
    env.ledger().record(LoadEvent.Finished(runId, "dynamodb", "x", 0, 0, 0, complete = true))
    val run = DynamoRunFixture.build()
    new scholarchain.storage.loaders.DynamoDbManifestLoader(
      env.registry,
      env.names.artifactRegistry,
      env.settings,
      env.ledger()
    ).load(run.directory())
    val written = Tables.all.map(t => t -> env.store.items(Tables.nameOf(t, env.names)))
    written.foreach { case (t, items) =>
      assert(items.nonEmpty, t.logical)
      val ttl = items.map(_.attributes.contains(Attr.ExpiresAt)).distinct
      assert(ttl == Vector(t == Tables.QuerySession), t.logical)
    }
    val session = env.store.items(env.names.querySession).head
    assert(
      session
        .long(Attr.ExpiresAt)
        .contains(env.clock.now.getEpochSecond + env.limits.querySessionTtlSeconds)
    )
  }

}

class EntityLinkCacheTableSpec extends AnyFunSuite {
  import RecordFixtures._

  test("a decision round-trips through its item, with key, provenance, and record attributes") {
    val env = new DynamoEnv
    val d = decision()
    assert(env.links.put(d, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    assert(env.links.get(d.sourceId, ErPolicy, runId, researcherA) == Right(Some(d)))
    val item = env.store.items(env.names.entityLinkCache).head
    assert(item.string("linkKey").contains(s"$ErPolicy#$runId#$researcherA"))
    assert(item.string("decision").contains("ACCEPTED"))
    assert(
      item.string("confidence").isEmpty && item.attributes("confidence") == AttributeValue.N("0.97")
    )
    assert(ItemProvenance.decode(item) == Right(ItemProvenance.fromCore(d.provenance)))
    assert(EntityLinkCacheTable.itemOf(d).map(EntityLinkCacheTable.decisionOf) == Right(Right(d)))
  }

  test("a reload is Unchanged; a changed decision under the same key is a Conflict and kept out") {
    val env = new DynamoEnv
    env.links.put(decision(), _ => ())
    assert(env.links.put(decision(), _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    assert(
      env.links.put(decision(confidence = 0.5), _ => ()).isInstanceOf[ItemWriteOutcome.Conflict]
    )
    assert(
      env.links.get(mention1, ErPolicy, runId, researcherA).toOption.flatten.get.confidence == 0.97
    )
  }

  test("candidates are read by source, policy version, and run; another run is stored beside") {
    val env = new DynamoEnv
    env.links.put(decision(), _ => ())
    env.links.put(decision(target = researcherB, confidence = 0.4), _ => ())
    env.links.put(decision(run = runId2), _ => ())
    val (current, more) = env.links.candidates(mention1, ErPolicy, runId).toOption.get
    assert(current.map(_.targetId).toSet == Set(researcherA, researcherB) && !more)
    assert(env.links.candidates(mention1, ErPolicy, runId2).toOption.get._1.size == 1)
  }

  test("an invalid decision is refused before any write") {
    val env = new DynamoEnv
    val bad = decision().copy(confidence = 1.5)
    assert(
      env.links
        .put(bad, _ => ())
        .asInstanceOf[ItemWriteOutcome.Rejected]
        .reason == RejectReason.InvalidRecord
    )
    assert(env.store.calls.isEmpty)
  }
}

class QuerySessionTableSpec extends AnyFunSuite {
  import RecordFixtures._

  private val answerSha = "sha256:" + "c" * 64

  test("a session query round-trips with its plan, provenance, TTL, and version 1") {
    val env = new DynamoEnv
    assert(
      env.sessions
        .create("session-1", queryPlan, provenance, _ => ())
        .isInstanceOf[ItemWriteOutcome.Created]
    )
    val r = env.sessions.get("session-1", QueryId).toOption.flatten.get
    assert(r.plan == queryPlan && r.version == 1 && r.evidenceBundleId.isEmpty)
    assert(r.provenance == ItemProvenance.fromCore(provenance))
    assert(r.expiresAt == env.clock.now.getEpochSecond + 3600)
    assert(env.sessions.list("session-1").toOption.get._1 == Vector(r))
  }

  test("a retried create later is Unchanged (times are not content); a different plan conflicts") {
    val env = new DynamoEnv
    env.sessions.create("session-1", queryPlan, provenance, _ => ())
    env.clock.now = env.clock.now.plusSeconds(30)
    assert(
      env.sessions
        .create("session-1", queryPlan, provenance, _ => ())
        .isInstanceOf[ItemWriteOutcome.Unchanged]
    )
    val other = queryPlan.copy(question = "A different question?")
    assert(
      env.sessions
        .create("session-1", other, provenance, _ => ())
        .isInstanceOf[ItemWriteOutcome.Conflict]
    )
    assert(env.sessions.get("session-1", QueryId).toOption.flatten.get.plan == queryPlan)
  }

  test("the answer is recorded under a version condition: once, idempotently, never replaced") {
    val env = new DynamoEnv
    val b = bundle().bundleId
    env.sessions.create("session-1", queryPlan, provenance, _ => ())
    assert(
      env.sessions
        .recordAnswer("session-1", QueryId, 1, b, answerSha, _ => ())
        .isInstanceOf[ItemWriteOutcome.Updated]
    )
    val r = env.sessions.get("session-1", QueryId).toOption.flatten.get
    assert(r.version == 2 && r.evidenceBundleId.contains(b) && r.answerSha256.contains(answerSha))
    // The same answer again (for example a retried request) is a no-op.
    assert(
      env.sessions
        .recordAnswer("session-1", QueryId, 1, b, answerSha, _ => ())
        .isInstanceOf[ItemWriteOutcome.Unchanged]
    )
    // A different answer, at either version, is a conflict and leaves the first in place.
    val other = "sha256:" + "d" * 64
    assert(
      env.sessions
        .recordAnswer("session-1", QueryId, 1, b, other, _ => ())
        .isInstanceOf[ItemWriteOutcome.Conflict]
    )
    assert(
      env.sessions
        .recordAnswer("session-1", QueryId, 2, b, other, _ => ())
        .isInstanceOf[ItemWriteOutcome.Conflict]
    )
    assert(
      env.sessions.get("session-1", QueryId).toOption.flatten.get.answerSha256.contains(answerSha)
    )
    val missing = env.sessions.recordAnswer("session-2", QueryId, 1, b, answerSha, _ => ())
    assert(missing.asInstanceOf[ItemWriteOutcome.Rejected].reason == RejectReason.ItemMissing)
  }

  test("expired items are not returned even before TTL deletion removes them") {
    val env = new DynamoEnv
    env.sessions.create("session-1", queryPlan, provenance, _ => ())
    env.clock.now = env.clock.now.plusSeconds(3600)
    assert(env.sessions.get("session-1", QueryId) == Right(None))
    assert(env.sessions.list("session-1").toOption.get._1.isEmpty)
    assert(env.store.items(env.names.querySession).size == 1)
  }

  test("an invalid session ID, plan, or provenance is refused before any write") {
    val env = new DynamoEnv
    def reason(o: ItemWriteOutcome) = o.asInstanceOf[ItemWriteOutcome.Rejected].reason
    assert(
      reason(
        env.sessions.create("bad#id", queryPlan, provenance, _ => ())
      ) == RejectReason.InvalidRecord
    )
    assert(
      reason(
        env.sessions.create("s", queryPlan.copy(question = ""), provenance, _ => ())
      ) == RejectReason.InvalidRecord
    )
    assert(
      reason(
        env.sessions.create("s", queryPlan, provenance.copy(runId = "x"), _ => ())
      ) == RejectReason.InvalidRecord
    )
    assert(env.store.calls.isEmpty)
  }
}

class EvidenceBundleTableSpec extends AnyFunSuite {
  import RecordFixtures._

  test("a bundle round-trips through its item; a reload is Unchanged") {
    val env = new DynamoEnv
    val b = bundle()
    assert(env.evidence.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    assert(env.evidence.get(QueryId, b.bundleId) == Right(Some(StoredEvidence(b, None))))
    assert(env.evidence.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    val item = env.store.item(env.names.evidenceBundle, QueryId, b.bundleId).get
    assert(item.long("itemCount").contains(2L) && item.bool("truncated").contains(false))
    assert(ItemProvenance.decode(item) == Right(ItemProvenance.fromCore(b.provenance)))
  }

  test("a v2 bundle with a METRIC value round-trips under the unchanged item layout") {
    val env = new DynamoEnv
    val b = bundle()
    assert(b.schemaVersion == SchemaVersions.EvidenceBundle.current)
    assert(b.items.forall(_.schemaVersion == SchemaVersions.EvidenceItem.current))
    assert(env.evidence.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val item = env.store.item(env.names.evidenceBundle, QueryId, b.bundleId).get
    assert(item.string(Attr.SchemaVersion).contains("evidence-bundle-item-v1"))
    val stored = env.evidence.get(QueryId, b.bundleId).toOption.flatten.get.bundle
    assert(stored == b)
    val metric = stored.items.filter(_.evidenceType == EvidenceType.Metric)
    assert(metric.map(_.value) == Vector(Some(MetricValue.ofLong(MetricCount))))
    assert(metric.map(_.metric) == Vector(Some(CollaborationMetric.DistinctCoauthorCount)))
    assert(stored.items.filter(_.evidenceType != EvidenceType.Metric).forall(_.value.isEmpty))
  }

  test("a stored record whose metric value or schema version was changed reads as corrupt") {
    val env = new DynamoEnv
    val b = bundle()
    env.evidence.put(b, _ => ())
    val original = env.store.item(env.names.evidenceBundle, QueryId, b.bundleId).get
    def reseeded(changed: EvidenceBundle) = {
      env.store.seed(
        env.names.evidenceBundle,
        Item(
          original.attributes + (EvidenceBundleTable.Record -> AttributeValue.S(
            Wire.encode(changed)
          ))
        )
      )
      env.evidence.get(QueryId, b.bundleId)
    }
    // The value is part of the evidence ID, so a changed value under the old IDs is refused.
    val revalued = b.copy(items = b.items.map { i =>
      if (i.evidenceType == EvidenceType.Metric) i.copy(value = Some("4")) else i
    })
    assert(reseeded(revalued).left.exists(_.isInstanceOf[StorageError.Permanent]))
    // A v1 record is no longer decodable; it fails closed rather than loading as v2.
    val v1 = b.copy(
      schemaVersion = "evidence-bundle-v1",
      items = b.items.map(_.copy(schemaVersion = "evidence-item-v1"))
    )
    assert(reseeded(v1).left.exists(_.isInstanceOf[StorageError.Permanent]))
    assert(reseeded(b) == Right(Some(StoredEvidence(b, None))))
  }

  test("a different bundle under the same ID (changed scores) is a Conflict and not stored") {
    val env = new DynamoEnv
    val b = bundle()
    env.evidence.put(b, _ => ())
    val rescored = b.copy(items = b.items.map(_.copy(score = 0.1)))
    assert(Wire.validate(rescored).isRight && rescored.bundleId == b.bundleId)
    assert(env.evidence.put(rescored, _ => ()).isInstanceOf[ItemWriteOutcome.Conflict])
    assert(env.evidence.get(QueryId, b.bundleId).toOption.flatten.get.bundle == b)
  }

  test(
    "the answer is attached once under the bundle-hash condition and read back with the bundle"
  ) {
    val env = new DynamoEnv
    val b = bundle()
    env.evidence.put(b, _ => ())
    val a = answer(b)
    assert(env.evidence.attachAnswer(a, _ => ()).isInstanceOf[ItemWriteOutcome.Updated])
    assert(env.evidence.get(QueryId, b.bundleId) == Right(Some(StoredEvidence(b, Some(a)))))
    assert(env.evidence.attachAnswer(a, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    val other = answer(b, summary = "A different summary.")
    assert(env.evidence.attachAnswer(other, _ => ()).isInstanceOf[ItemWriteOutcome.Conflict])
    assert(env.evidence.get(QueryId, b.bundleId).toOption.flatten.get.answer.contains(a))
  }

  test("an answer citing evidence outside its bundle, or for a missing bundle, is refused") {
    val env = new DynamoEnv
    val small = bundle(Vector(textEvidence))
    env.evidence.put(small, _ => ())
    val cites = answer(small) // cites metricEvidence, which this bundle does not hold
    assert(
      env.evidence.attachAnswer(cites, _ => ()).asInstanceOf[ItemWriteOutcome.Rejected].reason ==
        RejectReason.InvalidRecord
    )
    val orphan = answer(bundle())
    assert(
      env.evidence.attachAnswer(orphan, _ => ()).asInstanceOf[ItemWriteOutcome.Rejected].reason ==
        RejectReason.ItemMissing
    )
  }

  test("a bundle above max-item-bytes is rejected as TooLarge, not truncated") {
    val env = new DynamoEnv("scholarchain.storage-loader.dynamodb.max-item-bytes = 2000")
    val out = env.evidence.put(bundle(), _ => ())
    assert(out.asInstanceOf[ItemWriteOutcome.Rejected].reason == RejectReason.TooLarge)
    assert(env.store.items(env.names.evidenceBundle).isEmpty)
  }
}
