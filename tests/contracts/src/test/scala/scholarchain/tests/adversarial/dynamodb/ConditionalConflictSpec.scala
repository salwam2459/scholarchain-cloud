package scholarchain.tests.adversarial.dynamodb

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import scala.concurrent.duration.*
import scala.concurrent.{Await, ExecutionContext, Future}

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.items.{
  Attr,
  EntityLinkCacheTable,
  ItemContent,
  ItemWriteOutcome,
  RunLedgerTable,
  Tables
}
import scholarchain.storage.ports.*
import scholarchain.tests.storage.{FakeItemStore, NoSleep, StorageKit}
import scholarchain.tests.storage.StorageKit.*

/**
 * Phase 11 adversarial category 16: DynamoDB conditional-write conflicts (owner of the code under
 * test: storage-engineer).
 *
 * The contract suite `ConditionalWriteSpec` covers sequential creates, lost responses, version and
 * hash conditions, and batch accounting. This suite adds concurrency and read-back faults:
 *
 *   - R-ADV16-RACE: concurrent writers of one EntityLinkCache key: exactly one create wins; every
 *     other writer gets Conflict (different decision) or Unchanged (identical decision); the stored
 *     item is the winner's and is never overwritten.
 *   - R-ADV16-ANSWER: two different answers attached to one stored EvidenceBundle at the same time:
 *     exactly one is Updated, the other is a Conflict, and the stored answer is the winner's.
 *   - R-ADV16-READBACK: a conditional create that fails and whose read-back finds nothing, or
 *     cannot be read, is a typed StoreFailure rejection: never Created, never Unchanged, and no
 *     unconditional retry overwrites anything.
 *   - R-ADV16-LEDGER: RunLedger events of two loader sessions recorded at the same instant for the
 *     same run are all kept (unconditional batch writes never overwrite another session's events).
 *   - R-ADV16-V1 (repair round 3, N7): over a legacy `entity-link-cache-item-v1` policy-stage item,
 *     racing adjudications supersede it exactly once with a v2 item, a different adjudication is a
 *     Conflict, a tampered v1 item is never superseded, and an unreadable v1 item fails the
 *     candidates query closed.
 *   - R-ADV16-V1-IDEMPOTENT: an adjudication identical to the one that won the supersede race is
 *     Unchanged, whatever the interleaving: the winner landing before the supersede read, or before
 *     the conditional replace (deterministic reproductions of both, for v1 and v2 bases); the race
 *     tests also assert every identical twin is Unchanged.
 */
class ConditionalConflictSpec extends AnyFunSuite {

  /** A fake whose operations are atomic, as DynamoDB's single-item operations are. */
  private def atomicStore(): FakeItemStore =
    new FakeItemStore(tableNames) {
      override def get(n: String, k: ItemKey) = this.synchronized(super.get(n, k))
      override def putIf(n: String, i: Item, c: Condition) = this.synchronized(super.putIf(n, i, c))
      override def updateIf(n: String, k: ItemKey, s: Map[String, AttributeValue], c: Condition) =
        this.synchronized(super.updateIf(n, k, s, c))
    }

  private def race[A](n: Int)(body: Int => A): Vector[A] = {
    val pool = Executors.newFixedThreadPool(n)
    implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
    val gate = new CountDownLatch(1)
    try {
      val fs = (0 until n).map(i => Future { gate.await(); body(i) })
      gate.countDown()
      Await.result(Future.sequence(fs), 30.seconds).toVector
    } finally {
      pool.shutdownNow()
      pool.awaitTermination(5, TimeUnit.SECONDS)
    }
  }

  private val Writers = 8

  // ------------------------------------------------------------------ concurrent creates

  test("R-ADV16-RACE: concurrent different decisions under one key: one Created, others Conflict") {
    val dy = new Dynamo(atomicStore(), new NoSleep)
    val base = decision()
    val outs =
      race(Writers)(i => i -> dy.links.put(base.copy(confidence = 0.5 + i / 100.0), _ => ()))
    val created = outs.collect { case (i, _: ItemWriteOutcome.Created) => i }
    val conflicts = outs.count(_._2.isInstanceOf[ItemWriteOutcome.Conflict])
    assert(created.size == 1, outs)
    assert(conflicts == Writers - 1, outs)
    assert(dy.store.items(dy.names.entityLinkCache).size == 1)
    assert(dy.store.mutations == 1, "exactly one item mutation")
    val stored = dy.links.get(base.sourceId, base.policyVersion, base.runId, base.targetId)
    assert(stored.map(_.map(_.confidence)) == Right(Some(0.5 + created.head / 100.0)), stored)
  }

  test("R-ADV16-RACE: concurrent identical decisions: one Created, every other writer Unchanged") {
    val dy = new Dynamo(atomicStore(), new NoSleep)
    val d = decision()
    val outs = race(Writers)(_ => dy.links.put(d, _ => ()))
    assert(outs.count(_.isInstanceOf[ItemWriteOutcome.Created]) == 1, outs)
    assert(outs.count(_.isInstanceOf[ItemWriteOutcome.Unchanged]) == Writers - 1, outs)
    assert(dy.store.mutations == 1)
    assert(dy.links.get(d.sourceId, d.policyVersion, d.runId, d.targetId) == Right(Some(d)))
  }

  test("R-ADV16-ANSWER: two answers attached at once: one Updated, one Conflict, winner stored") {
    val dy = new Dynamo(atomicStore(), new NoSleep)
    val b = bundle()
    assert(dy.bundles.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val answers = Vector(answer(b, "A collaborates with B."), answer(b, "A never met B."))
    val outs = race(2)(i => i -> dy.bundles.attachAnswer(answers(i), _ => ()))
    val updated = outs.collect { case (i, _: ItemWriteOutcome.Updated) => i }
    assert(updated.size == 1, outs)
    assert(outs.count(_._2.isInstanceOf[ItemWriteOutcome.Conflict]) == 1, outs)
    val stored = dy.bundles.get(b.queryId, b.bundleId)
    assert(
      stored.map(_.flatMap(_.answer).map(_.summary)) == Right(Some(answers(updated.head).summary))
    )
    // A replay of the winning answer is Unchanged, the losing one still a Conflict.
    assert(
      dy.bundles
        .attachAnswer(answers(updated.head), _ => ())
        .isInstanceOf[ItemWriteOutcome.Unchanged]
    )
    assert(
      dy.bundles
        .attachAnswer(answers(1 - updated.head), _ => ())
        .isInstanceOf[ItemWriteOutcome.Conflict]
    )
  }

  // ------------------------------------------------------------------ read-back faults

  test("R-ADV16-READBACK: a failed condition with no item behind it is a StoreFailure reject") {
    // As when another writer's item is deleted between the conditional check and the read-back.
    val store = new FakeItemStore(tableNames) {
      override def putIf(n: String, i: Item, c: Condition) = {
        calls += "putIf"
        Left(StorageError.PreconditionFailed("PutItem", "ConditionalCheckFailed"))
      }
    }
    val dy = new Dynamo(store, new NoSleep)
    val out = dy.links.put(decision(), _ => ())
    assert(
      out match {
        case ItemWriteOutcome.Rejected(_, _, RejectReason.StoreFailure, d) => d.contains("no item")
        case _                                                             => false
      },
      out
    )
    assert(store.count("putIf") == 1, "a failed condition is not retried as a blind write")
    assert(store.items(dy.names.entityLinkCache).isEmpty)
  }

  test("R-ADV16-READBACK: an unreadable conflicting item is a StoreFailure reject, kept as is") {
    val dy = dynamo()
    val d = decision()
    assert(dy.links.put(d, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val before = dy.store.items(dy.names.entityLinkCache)
    dy.store.failAlways("get", StorageError.Transient("GetItem", "ProvisionedThroughputExceeded"))
    val out = dy.links.put(d.copy(confidence = 0.11), _ => ())
    assert(
      out match {
        case ItemWriteOutcome.Rejected(_, _, RejectReason.StoreFailure, _) => true
        case _                                                             => false
      },
      out
    )
    assert(dy.store.count("get") == Settings.retry.maxAttempts, "the read-back is bounded")
    assert(dy.store.items(dy.names.entityLinkCache) == before, "the stored item is unchanged")
    // The identical replay after the outage heals is Unchanged, not a second create.
    dy.store.heal("get")
    assert(dy.links.put(d, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
  }

  // ------------------------------------------------------------------ legacy v1 items (N7)
  // Repair round 3, finding N7 (R-ADV16-V1): `entity-link-cache-item-v1` items are read-only
  // policy-stage records. The storage module suite covers sequential reads, replays, and one
  // supersede of a v1 item. This adds races over a v1 item, a tampered v1 item, and the
  // candidates query over an unreadable v1 item.

  private def adjudicated(base: MatchDecision, model: String = "adv-llm-v1"): MatchDecision =
    base.copy(
      schemaVersion = SchemaVersions.MatchDecision.current,
      decisionId = MatchDecisionId
        .adjudicated(
          base.sourceId,
          base.targetId,
          base.policyVersion,
          base.runId,
          model,
          "adv-p-v1"
        )
        .fold(e => fail(e), identity),
      decision = MatchOutcome.Accepted,
      confidence = 0.93,
      modelVersion = Some(model),
      promptVersion = Some("adv-p-v1")
    )

  /** A v1 item as written before the supersedes rule, with an intact content hash. */
  private def v1Item(d: MatchDecision): Item = {
    val v2 = EntityLinkCacheTable.itemOf(d).fold(e => fail(e.toString), identity)
    val v1 = Item(
      (v2.attributes - EntityLinkCacheTable.SupersedesDecisionId) +
        (Attr.SchemaVersion -> AttributeValue.S(EntityLinkCacheTable.LegacyV1))
    )
    v1 ++ Map(Attr.ContentSha256 -> AttributeValue.S(ItemContent.hash(v1, v1.attributes.keySet)))
  }

  private def stored(dy: Dynamo, d: MatchDecision) =
    dy.links.get(d.sourceId, d.policyVersion, d.runId, d.targetId)

  test("R-ADV16-V1: racing identical adjudications and replays over a v1 item: one Updated") {
    val dy = new Dynamo(atomicStore(), new NoSleep)
    val base = decision(confidence = 0.6)
    dy.store.plant(dy.names.entityLinkCache, v1Item(base))
    assert(stored(dy, base) == Right(Some(base)), "precondition: the v1 item reads")
    val adj = adjudicated(base)
    val outs = race(Writers)(i => i -> dy.links.put(if (i % 2 == 0) adj else base, _ => ()))
    val updated = outs.collect { case (i, _: ItemWriteOutcome.Updated) => i }
    assert(updated.size == 1 && updated.head % 2 == 0, s"one adjudication wins: $outs")
    // every policy-stage replay is Unchanged (the v1 item or the adjudication superseding it)
    val replays = outs.filter(_._1 % 2 == 1)
    assert(replays.forall(_._2.isInstanceOf[ItemWriteOutcome.Unchanged]), outs)
    // every identical losing adjudication is Unchanged whatever the interleaving (the supersede
    // path re-reads and re-classifies); each interleaving is also pinned deterministically in
    // the R-ADV16-V1-IDEMPOTENT tests below
    val twins = outs.filter(o => o._1 % 2 == 0 && o._1 != updated.head)
    assert(twins.size == Writers / 2 - 1, outs)
    assert(twins.forall(_._2.isInstanceOf[ItemWriteOutcome.Unchanged]), outs)
    assert(!outs.exists(_._2.isInstanceOf[ItemWriteOutcome.Rejected]), outs)
    val items = dy.store.items(dy.names.entityLinkCache)
    assert(items.size == 1, items)
    assert(items.head.string(Attr.SchemaVersion).contains(Tables.EntityLinkCache.itemSchemaVersion))
    assert(items.head.string(EntityLinkCacheTable.SupersedesDecisionId).contains(base.decisionId))
    assert(stored(dy, base) == Right(Some(adj)))
  }

  test("R-ADV16-V1: two different adjudications racing over a v1 item: one wins, one Conflict") {
    val dy = new Dynamo(atomicStore(), new NoSleep)
    val base = decision(confidence = 0.6)
    dy.store.plant(dy.names.entityLinkCache, v1Item(base))
    val a = adjudicated(base, "adv-llm-a")
    val b = adjudicated(base, "adv-llm-b")
    val outs = race(Writers)(i => i -> dy.links.put(if (i % 2 == 0) a else b, _ => ()))
    val winners = outs.collect { case (i, _: ItemWriteOutcome.Updated) => i }
    assert(winners.size == 1, outs)
    val winner = if (winners.head % 2 == 0) a else b
    // every writer of the other adjudication is a Conflict (never Updated over the winner)
    outs.filter(o => (o._1 % 2) != (winners.head % 2)).foreach { case (i, o) =>
      assert(o.isInstanceOf[ItemWriteOutcome.Conflict], s"$i: $o")
    }
    // every identical twin of the winner is Unchanged whatever the interleaving
    val twins = outs.filter(o => (o._1 % 2) == (winners.head % 2) && o._1 != winners.head)
    assert(twins.size == Writers / 2 - 1, outs)
    twins.foreach { case (i, o) =>
      assert(o.isInstanceOf[ItemWriteOutcome.Unchanged], s"twin $i: $o")
    }
    assert(!outs.exists(_._2.isInstanceOf[ItemWriteOutcome.Rejected]), outs)
    assert(stored(dy, base) == Right(Some(winner)))
  }

  /**
   * The interleaving a race produces, made deterministic: writer W's conditional create fails on
   * the policy-stage item (v1 or v2) and its read-back still sees that item, so W enters the
   * supersede path; before W's supersede read, an identical adjudication by another writer lands.
   * W's content is then exactly what is stored, so W must be Unchanged (as the same write is when
   * sequential), never a Conflict that a loader would report as a failed load.
   */
  test(
    "R-ADV16-V1-IDEMPOTENT: an identical adjudication that loses the supersede race is Unchanged"
  ) {
    val wrong = Vector("v1 base" -> true, "v2 base" -> false).flatMap { case (label, legacy) =>
      val base = decision(confidence = 0.6)
      val adj = adjudicated(base)
      // the item the winner leaves behind, produced by the production code on a separate store
      val winnerItem = {
        val w = dynamo()
        if (legacy) w.store.plant(w.names.entityLinkCache, v1Item(base))
        else assert(w.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
        assert(w.links.put(adj, _ => ()).isInstanceOf[ItemWriteOutcome.Updated], label)
        w.store.items(w.names.entityLinkCache).head
      }
      val gets = new java.util.concurrent.atomic.AtomicInteger()
      val store = new FakeItemStore(tableNames) {
        override def get(n: String, k: ItemKey) = {
          val r = super.get(n, k)
          // after W's create read-back (it saw the policy-stage item), the winner lands
          if (gets.incrementAndGet() == 1) plant(n, winnerItem)
          r
        }
      }
      val dy = new Dynamo(store, new NoSleep)
      if (legacy) store.plant(dy.names.entityLinkCache, v1Item(base))
      else assert(dy.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
      gets.set(0)
      val out = dy.links.put(adj, _ => ())
      assert(store.items(dy.names.entityLinkCache) == Vector(winnerItem), s"$label: winner kept")
      Option.when(!out.isInstanceOf[ItemWriteOutcome.Unchanged])(
        s"$label: an identical adjudication whose content is stored was reported as $out"
      )
    }
    assert(wrong.isEmpty, wrong.mkString("\n"))
  }

  /**
   * The second interleaving, made deterministic (repair round 5, F2): writer W's create fails, its
   * read-back and its supersede read both still see the policy-stage item (v1 or v2), so W issues
   * the replace conditioned on that item's hash; just before W's conditional replace executes, an
   * identical adjudication by another writer lands. W's replace condition then fails and W's
   * content is exactly what is stored, so W must be Unchanged, the winner's item is kept, and
   * nothing is overwritten.
   */
  test(
    "R-ADV16-V1-IDEMPOTENT: an identical adjudication whose conditional replace loses is Unchanged"
  ) {
    val wrong = Vector("v1 base" -> true, "v2 base" -> false).flatMap { case (label, legacy) =>
      val base = decision(confidence = 0.6)
      val adj = adjudicated(base)
      // the item the winner leaves behind, produced by the production code on a separate store
      val winnerItem = {
        val w = dynamo()
        if (legacy) w.store.plant(w.names.entityLinkCache, v1Item(base))
        else assert(w.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
        assert(w.links.put(adj, _ => ()).isInstanceOf[ItemWriteOutcome.Updated], label)
        w.store.items(w.names.entityLinkCache).head
      }
      val puts = new java.util.concurrent.atomic.AtomicInteger()
      val gets = new java.util.concurrent.atomic.AtomicInteger()
      val store = new FakeItemStore(tableNames) {
        override def get(n: String, k: ItemKey) = {
          gets.incrementAndGet()
          super.get(n, k)
        }
        override def putIf(n: String, i: Item, c: Condition) = {
          // put 1 is W's create; put 2 is W's conditional replace: the winner lands just before it
          if (puts.incrementAndGet() == 2) plant(n, winnerItem)
          super.putIf(n, i, c)
        }
      }
      val dy = new Dynamo(store, new NoSleep)
      if (legacy) store.plant(dy.names.entityLinkCache, v1Item(base))
      else assert(dy.links.put(base, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
      puts.set(0)
      gets.set(0)
      val mutationsBefore = store.mutations
      val out = dy.links.put(adj, _ => ())
      val problems = Vector(
        Option.when(puts.get() < 2)(
          s"$label: the conditional replace was never attempted (${puts.get()} puts), " +
            "so the interleaving was not exercised"
        ),
        Option.when(gets.get() < 2)(
          s"$label: the supersede path did not read before replacing (${gets.get()} gets)"
        ),
        Option.when(store.items(dy.names.entityLinkCache) != Vector(winnerItem))(
          s"$label: the winner's item was not kept: ${store.items(dy.names.entityLinkCache)}"
        ),
        Option.when(store.mutations != mutationsBefore)(
          s"$label: W mutated the table (${store.mutations - mutationsBefore} mutations)"
        ),
        Option.when(!out.isInstanceOf[ItemWriteOutcome.Unchanged])(
          s"$label: an identical adjudication whose replace lost to the same content was " +
            s"reported as $out"
        )
      ).flatten
      problems
    }
    assert(wrong.isEmpty, wrong.mkString("\n"))
  }

  test("R-ADV16-V1: a tampered v1 item is never superseded; it stays as it was") {
    val dy = dynamo()
    val base = decision(confidence = 0.6)
    val intact = v1Item(base)
    // the stored decision is edited after hashing (out-of-band corruption)
    val tampered = Item(
      intact.attributes + (EntityLinkCacheTable.Record -> AttributeValue.S(
        scholarchain.core.Wire.encode(base.copy(confidence = 0.99))
      ))
    )
    dy.store.plant(dy.names.entityLinkCache, tampered)
    val out = dy.links.put(adjudicated(base), _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Conflict], out)
    assert(dy.store.items(dy.names.entityLinkCache) == Vector(tampered), "kept as is")
    val replay = dy.links.put(base, _ => ())
    assert(!replay.isInstanceOf[ItemWriteOutcome.Unchanged], s"a tampered v1 item matched: $replay")
    assert(dy.store.items(dy.names.entityLinkCache) == Vector(tampered))
  }

  test("R-ADV16-V1: candidates over an unreadable v1 adjudication item fail closed, not filtered") {
    val dy = dynamo()
    val base = decision(confidence = 0.6)
    val sibling = decision(target = r(1), confidence = 0.6)
    assert(dy.links.put(sibling, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val adjV1 = {
      val v2 = EntityLinkCacheTable.itemOf(adjudicated(base)).fold(e => fail(e.toString), identity)
      val v1 = Item(
        v2.attributes + (Attr.SchemaVersion -> AttributeValue.S(EntityLinkCacheTable.LegacyV1))
      )
      v1 ++ Map(Attr.ContentSha256 -> AttributeValue.S(ItemContent.hash(v1, v1.attributes.keySet)))
    }
    dy.store.plant(dy.names.entityLinkCache, adjV1)
    val c = dy.links.candidates(base.sourceId, base.policyVersion, base.runId)
    assert(c.isLeft, s"an unreadable v1 item was skipped: $c")
    assert(stored(dy, base).isLeft)
    assert(stored(dy, sibling) == Right(Some(sibling)), "a readable sibling still reads")
  }

  // ------------------------------------------------------------------ run ledger sessions

  test("R-ADV16-LEDGER: two sessions at the same instant for one run keep every event") {
    val dy = dynamo()
    val s1 = RunLedgerTable.newSessionId()
    val s2 = RunLedgerTable.newSessionId()
    assert(s1 != s2)
    val (l1, l2) = (dy.ledger(s1), dy.ledger(s2))
    val n = 5
    (1 to n).foreach { i =>
      val e = LoadEvent.Stored(RunIdValue, "dynamodb", s"subject-$i", Sha256.contentHash(s"$i"), 1L)
      assert(l1.record(e).isRight && l2.record(e).isRight)
    }
    assert(l1.flush().isRight && l2.flush().isRight)
    val items = dy.store.items(dy.names.runLedger)
    assert(items.size == 2 * n, s"${items.size} ledger items for ${2 * n} events")
    val bySession =
      items.flatMap(_.string("sessionId")).groupBy(identity).map { case (k, v) => k -> v.size }
    assert(bySession == Map(s1 -> n, s2 -> n), bySession)
  }
}
