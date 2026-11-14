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

  // ---- supersedes rule (match-decision-v2: an adjudication has its own decision ID)

  private def adjudicated(
      base: MatchDecision = decision(confidence = 0.6),
      model: String = "test-llm-v1",
      prompt: String = "adjudication-prompt-v1",
      confidence: Double = 0.91
  ): MatchDecision =
    base.copy(
      schemaVersion = SchemaVersions.MatchDecision.current,
      decisionId = idOrFail(
        MatchDecisionId.adjudicated(
          base.sourceId,
          base.targetId,
          base.policyVersion,
          base.runId,
          model,
          prompt
        )
      ),
      decision = MatchOutcome.Accepted,
      confidence = confidence,
      modelVersion = Some(model),
      promptVersion = Some(prompt)
    )

  private def idOrFail(e: Either[String, String]): String = e.fold(m => fail(m), identity)

  private def stored(env: DynamoEnv) =
    env.links.get(mention1, ErPolicy, runId, researcherA).fold(e => fail(e.describe), identity)

  test("supersedes: an adjudication replaces the pair's policy-stage decision (Updated)") {
    val env = new DynamoEnv
    val base = decision(confidence = 0.6)
    val adj = adjudicated(base)
    assert(base.decisionId != adj.decisionId)
    assert(env.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val out = env.links.put(adj, _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Updated], out)
    assert(stored(env) == Some(adj))
    val item = env.store.items(env.names.entityLinkCache)
    assert(item.size == 1, "one authoritative item per key")
    assert(item.head.string(EntityLinkCacheTable.SupersedesDecisionId).contains(base.decisionId))
    assert(env.links.candidates(mention1, ErPolicy, runId).map(_._1) == Right(Vector(adj)))
    // Replays in any order leave the adjudication in place and write nothing.
    val before = env.store.items(env.names.entityLinkCache)
    assert(env.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    assert(env.links.put(adj, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    assert(env.store.items(env.names.entityLinkCache) == before)
  }

  test("supersedes: load order does not matter; the base after its adjudication is Unchanged") {
    val first = new DynamoEnv
    val second = new DynamoEnv
    val base = decision(confidence = 0.6)
    val adj = adjudicated(base)
    first.links.put(base, _ => ()); first.links.put(adj, _ => ())
    assert(second.links.put(adj, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val late = second.links.put(base, _ => ())
    assert(late.isInstanceOf[ItemWriteOutcome.Unchanged], late)
    assert(stored(second) == Some(adj))
    assert(
      first.store.items(first.names.entityLinkCache) ==
        second.store.items(second.names.entityLinkCache),
      "the same items whichever file loads first"
    )
  }

  test("supersedes: only a policy-stage decision is superseded, never another adjudication") {
    val env = new DynamoEnv
    val base = decision(confidence = 0.6)
    val adj1 = adjudicated(base)
    val adj2 = adjudicated(base, model = "test-llm-v2", confidence = 0.2)
    env.links.put(base, _ => ())
    env.links.put(adj1, _ => ())
    assert(env.links.put(adj2, _ => ()).isInstanceOf[ItemWriteOutcome.Conflict])
    // A changed adjudication with the same ID is a Conflict too (contradictory content).
    assert(
      env.links.put(adj1.copy(confidence = 0.5), _ => ()).isInstanceOf[ItemWriteOutcome.Conflict]
    )
    // A policy-stage decision of the same pair (same ID, any content) is superseded: once an
    // adjudication is authoritative the base content is no longer stored, so it is not compared.
    val otherBase = decision(confidence = 0.3)
    assert(otherBase.decisionId == base.decisionId)
    assert(env.links.put(otherBase, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    assert(stored(env) == Some(adj1))
  }

  test("supersedes: a stored item whose hash does not match its content is never replaced") {
    val env = new DynamoEnv
    val base = decision(confidence = 0.6)
    env.links.put(base, _ => ())
    val k = env.store.items(env.names.entityLinkCache).head
    env.store.seed(env.names.entityLinkCache, k ++ Map("decidedAt" -> AttributeValue.S("x")))
    val out = env.links.put(adjudicated(base), _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Conflict], out)
    assert(env.store.items(env.names.entityLinkCache).head.string("decidedAt").contains("x"))
  }

  test("replace is conditioned on the stored hash: a concurrent change is a Conflict, kept") {
    val env = new DynamoEnv
    val base = decision(confidence = 0.6)
    env.links.put(base, _ => ())
    val item = EntityLinkCacheTable.itemOf(adjudicated(base)).toOption.get
    val stale = "sha256:" + "0" * 64
    val out = env.writer.replace(
      env.names.entityLinkCache,
      Tables.EntityLinkCache,
      item,
      item.attributes.keySet,
      stale,
      _ => ()
    )
    assert(out.isInstanceOf[ItemWriteOutcome.Conflict], out)
    assert(stored(env) == Some(base))
  }

  // ---- supersede races: every step is decided against a fresh read (Phase 11 repair round 4)

  /** Delegates to the env's store; runs hooks after each get and before each hash-condition put. */
  final private class HookedStore(inner: ItemStore) extends ItemStore {
    var gets = 0
    var replaces = 0
    var afterGet: Int => Unit = _ => ()
    var beforeReplace: Int => Unit = _ => ()
    def get(t: String, k: ItemKey) = {
      val r = inner.get(t, k); gets += 1; afterGet(gets); r
    }
    def putIf(t: String, i: Item, c: Condition) = {
      c match {
        case _: Condition.Equals => replaces += 1; beforeReplace(replaces)
        case _                   => ()
      }
      inner.putIf(t, i, c)
    }
    def updateIf(t: String, k: ItemKey, s: Map[String, AttributeValue], c: Condition) =
      inner.updateIf(t, k, s, c)
    def batchPut(t: String, items: Vector[Item]) = inner.batchPut(t, items)
    def query(
        t: String,
        s: KeySchema,
        pk: String,
        prefix: Option[String],
        limit: Int,
        after: Option[ItemKey]
    ) = inner.query(t, s, pk, prefix, limit, after)
  }

  final private class Hooked(legacyBase: Boolean, base: MatchDecision) {
    val env = new DynamoEnv
    val store = new HookedStore(env.store)
    private val writer = new ConditionalItemWriter(store, env.retrier, env.limits)
    val links = new EntityLinkCacheTable(store, env.names.entityLinkCache, writer, env.limits)
    if (legacyBase) seedV1(env, base)
    else assert(env.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    def items = env.store.items(env.names.entityLinkCache)
    def land(item: Item): Unit = env.store.seed(env.names.entityLinkCache, item)
  }

  /** The item a writer of `adj` leaves over `base` (v1 or v2), built by the production code. */
  private def winnerItem(legacyBase: Boolean, base: MatchDecision, adj: MatchDecision): Item = {
    val w = new DynamoEnv
    if (legacyBase) seedV1(w, base) else w.links.put(base, _ => ())
    assert(w.links.put(adj, _ => ()).isInstanceOf[ItemWriteOutcome.Updated])
    w.store.items(w.names.entityLinkCache).head
  }

  private val bases = Vector("v1 base" -> true, "v2 base" -> false)

  test("supersede race: the same adjudication landed between the two reads is Unchanged") {
    bases.foreach { case (label, legacy) =>
      val base = decision(confidence = 0.6)
      val adj = adjudicated(base)
      val winner = winnerItem(legacy, base, adj)
      val h = new Hooked(legacy, base)
      // the create's read-back (get 1) sees the policy-stage item; then the winner lands
      h.store.afterGet = n => if (n == 1) h.land(winner)
      val out = h.links.put(adj, _ => ())
      assert(out.isInstanceOf[ItemWriteOutcome.Unchanged], s"$label: $out")
      assert(h.items == Vector(winner), s"$label: winner kept")
      assert(h.store.replaces == 0, s"$label: nothing written over the winner")
    }
  }

  test("supersede race: a different adjudication landed between the two reads is a Conflict") {
    bases.foreach { case (label, legacy) =>
      val base = decision(confidence = 0.6)
      val other = winnerItem(legacy, base, adjudicated(base, model = "test-llm-v2"))
      val h = new Hooked(legacy, base)
      h.store.afterGet = n => if (n == 1) h.land(other)
      val out = h.links.put(adjudicated(base), _ => ())
      assert(out.isInstanceOf[ItemWriteOutcome.Conflict], s"$label: $out")
      assert(h.items == Vector(other), s"$label: the other adjudication kept")
      assert(h.store.replaces == 0, s"$label: no replace attempted over an adjudication")
    }
  }

  test("supersede race: an adjudication landed just before the replace is re-evaluated") {
    bases.foreach { case (label, legacy) =>
      val base = decision(confidence = 0.6)
      val adj = adjudicated(base)
      val same = new Hooked(legacy, base)
      val winner = winnerItem(legacy, base, adj)
      same.store.beforeReplace = n => if (n == 1) same.land(winner)
      val out = same.links.put(adj, _ => ())
      assert(out.isInstanceOf[ItemWriteOutcome.Unchanged], s"$label same: $out")
      assert(same.items == Vector(winner))

      val diff = new Hooked(legacy, base)
      val other = winnerItem(legacy, base, adjudicated(base, model = "test-llm-v2"))
      diff.store.beforeReplace = n => if (n == 1) diff.land(other)
      val out2 = diff.links.put(adj, _ => ())
      assert(out2.isInstanceOf[ItemWriteOutcome.Conflict], s"$label different: $out2")
      assert(diff.items == Vector(other))
    }
  }

  test("supersede race: a policy-stage item that keeps changing is retried, bounded, never blind") {
    val base = decision(confidence = 0.6)
    val h = new Hooked(legacyBase = false, base)
    // before every hash-conditioned replace, the policy-stage item changes again (intact hash)
    h.store.beforeReplace = n => {
      val i = EntityLinkCacheTable.itemOf(base.copy(confidence = 0.1 + n / 100.0)).toOption.get
      h.land(
        i ++ Map(Attr.ContentSha256 -> AttributeValue.S(ItemContent.hash(i, i.attributes.keySet)))
      )
    }
    val out = h.links.put(adjudicated(base), _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Conflict], out)
    val max = h.env.settings.retry.maxAttempts
    assert(h.store.replaces == max, s"one replace per round, at most max-attempts ($max)")
    assert(out.asInstanceOf[ItemWriteOutcome.Conflict].detail.contains(s"$max supersede rounds"))
    val kept = h.env.links.get(mention1, ErPolicy, runId, researcherA)
    assert(kept.map(_.map(_.confidence)) == Right(Some(0.1 + max / 100.0)), "last writer kept")
  }

  // ---- item schema versions: v2 is written; v1 is read-only and policy-stage

  /** Seeds `d` as a v1 item (the pre-supersedes layout), with an intact content hash. */
  private def seedV1(env: DynamoEnv, d: MatchDecision): Item = {
    val v2 = EntityLinkCacheTable.itemOf(d).fold(e => fail(e.toString), identity)
    val v1 = Item(
      (v2.attributes - EntityLinkCacheTable.SupersedesDecisionId) +
        (Attr.SchemaVersion -> AttributeValue.S(EntityLinkCacheTable.LegacyV1))
    )
    val full = v1 ++ Map(
      Attr.ContentSha256 -> AttributeValue.S(ItemContent.hash(v1, v1.attributes.keySet))
    )
    env.store.seed(env.names.entityLinkCache, full)
    full
  }

  test("schema: items are written as entity-link-cache-item-v2, distinct from the legacy v1") {
    assert(Tables.EntityLinkCache.itemSchemaVersion == "entity-link-cache-item-v2")
    assert(EntityLinkCacheTable.LegacyV1 == "entity-link-cache-item-v1")
    val env = new DynamoEnv
    val base = decision(confidence = 0.6)
    env.links.put(base, _ => ())
    env.links.put(adjudicated(base), _ => ())
    env.links.put(decision(target = researcherB), _ => ())
    val versions = env.store.items(env.names.entityLinkCache).map(_.string(Attr.SchemaVersion))
    assert(versions.size == 2 && versions.forall(_.contains("entity-link-cache-item-v2")))
  }

  test("schema v1: a policy-stage item is read; a replay is Unchanged and leaves it as v1") {
    val env = new DynamoEnv
    val base = decision(confidence = 0.6)
    val seeded = seedV1(env, base)
    assert(stored(env) == Some(base))
    assert(env.links.candidates(mention1, ErPolicy, runId).map(_._1) == Right(Vector(base)))
    val out = env.links.put(base, _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Unchanged], out)
    assert(env.store.items(env.names.entityLinkCache) == Vector(seeded), "never rewritten")
    // A different policy-stage decision under the key is a Conflict, and the v1 item is kept.
    val other = env.links.put(decision(confidence = 0.3), _ => ())
    assert(other.isInstanceOf[ItemWriteOutcome.Conflict], other)
    assert(env.store.items(env.names.entityLinkCache) == Vector(seeded))
  }

  test("schema v1: an adjudication supersedes a v1 policy-stage item with a v2 item (Updated)") {
    val env = new DynamoEnv
    val base = decision(confidence = 0.6)
    seedV1(env, base)
    val adj = adjudicated(base)
    val out = env.links.put(adj, _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Updated], out)
    val items = env.store.items(env.names.entityLinkCache)
    assert(items.size == 1 && stored(env) == Some(adj))
    assert(items.head.string(Attr.SchemaVersion).contains(Tables.EntityLinkCache.itemSchemaVersion))
    assert(items.head.string(EntityLinkCacheTable.SupersedesDecisionId).contains(base.decisionId))
    assert(env.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
  }

  test("schema v1: an item holding an adjudication, or an unknown schema, is unreadable") {
    val base = decision(confidence = 0.6)
    val adjV1 = Item(
      EntityLinkCacheTable.itemOf(adjudicated(base)).toOption.get.attributes +
        (Attr.SchemaVersion -> AttributeValue.S(EntityLinkCacheTable.LegacyV1))
    )
    assert(EntityLinkCacheTable.decisionOf(adjV1).left.exists(_.contains("policy-stage")))
    val baseV1 = EntityLinkCacheTable.itemOf(base).toOption.get ++
      Map(Attr.SchemaVersion -> AttributeValue.S(EntityLinkCacheTable.LegacyV1))
    assert(EntityLinkCacheTable.decisionOf(baseV1) == Right(base))
    assert(
      EntityLinkCacheTable
        .decisionOf(
          baseV1 ++ Map(EntityLinkCacheTable.SupersedesDecisionId -> AttributeValue.S("x"))
        )
        .isLeft
    )
    val v3 = baseV1 ++ Map(Attr.SchemaVersion -> AttributeValue.S("entity-link-cache-item-v3"))
    assert(EntityLinkCacheTable.decisionOf(v3).left.exists(_.contains("must be")))
    val none = Item(baseV1.attributes - Attr.SchemaVersion)
    assert(EntityLinkCacheTable.decisionOf(none).left.exists(_.contains("got none")))
    // Through the table: get refuses the corrupt v1 item as unreadable, and a write keeps it.
    val env = new DynamoEnv
    env.store.seed(
      env.names.entityLinkCache,
      adjV1 ++ Map(
        Attr.ContentSha256 -> AttributeValue.S(ItemContent.hash(adjV1, adjV1.attributes.keySet))
      )
    )
    assert(env.links.get(mention1, ErPolicy, runId, researcherA).isLeft)
    assert(env.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Conflict])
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
