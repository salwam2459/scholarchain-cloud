package scholarchain.storage.items

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.config.EvidenceLookupSettings
import scholarchain.storage.fakes._
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.ReadDeadline

class EvidenceLookupSpec extends AnyFunSuite {
  import RecordFixtures._

  private val Settings = EvidenceLookupSettings(
    maxCitations = 2,
    timeoutMillis = 2000,
    maxConcurrentReads = 2,
    maxQueuedReads = 4
  )

  private def lookup(
      env: DynamoEnv,
      store: ItemStore = null,
      settings: EvidenceLookupSettings = Settings,
      pageLimit: Int = 1
  ): EvidenceLookup =
    new EvidenceLookup(
      Option(store).getOrElse(env.store),
      env.names.evidenceBundle,
      settings,
      pageLimit,
      env.retrier,
      new ReadDeadline(settings.timeoutMillis, settings.maxConcurrentReads, settings.maxQueuedReads)
    )

  private def ok[A](e: Either[CollaborationReadError, A]): A =
    e.fold(x => fail(x.message), identity)

  /** The default bundle under another query ID (same items, so the same evidence IDs). */
  private def bundleFor(
      queryId: String,
      items: Vector[EvidenceItem] = Vector(textEvidence, metricEvidence)
  ) =
    bundle(items).copy(
      queryId = queryId,
      bundleId = EvidenceBundleId.of(queryId, items.map(_.evidenceId)).toOption.get
    )

  private def pointer(env: DynamoEnv, evidenceId: String, bundleId: String): Option[Item] =
    env.store.item(
      env.names.evidenceBundle,
      EvidenceBundleTable.pointerPartition(evidenceId),
      bundleId
    )

  test(
    "a put writes one pointer per evidence item, with provenance and the item hash, and no text"
  ) {
    val env = new DynamoEnv
    val b = bundle()
    assert(env.evidence.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    b.items.foreach { i =>
      val p =
        pointer(env, i.evidenceId, b.bundleId).getOrElse(fail(s"no pointer for ${i.evidenceId}"))
      assert(p.string("queryId").contains(s"evidence#${i.evidenceId}"))
      assert(p.string(EvidenceBundleTable.PointerQueryId).contains(QueryId))
      assert(p.string(EvidenceBundleTable.PointerEvidenceId).contains(i.evidenceId))
      assert(p.string(EvidenceBundleTable.PointerEvidenceType).contains(i.evidenceType.wire))
      assert(p.string(EvidenceBundleTable.PointerTargetId).contains(i.targetId))
      assert(
        p.string(EvidenceBundleTable.PointerItemSha256).contains(Sha256.contentHash(Wire.encode(i)))
      )
      assert(p.string(Attr.SchemaVersion).contains("evidence-pointer-item-v1"))
      assert(ItemProvenance.decode(p) == Right(ItemProvenance.fromCore(i.provenance)))
      assert(!p.attributes.contains(EvidenceBundleTable.Record))
      assert(!p.attributes.values.exists(_ == AttributeValue.S(ExcerptText)))
    }
    assert(env.store.items(env.names.evidenceBundle).size == 1 + b.items.size)
  }

  test(
    "pointer writes are idempotent conditional creates: a re-put is Unchanged and adds nothing"
  ) {
    val env = new DynamoEnv
    val b = bundle()
    env.evidence.put(b, _ => ())
    val before = env.store.items(env.names.evidenceBundle)
    env.store.calls.clear()
    assert(env.evidence.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    assert(env.store.items(env.names.evidenceBundle) == before)
    // every write was a conditional PutItem (bundle + pointers), each answered by a re-read
    assert(env.store.calls.count(_ == "PutItem") == 1 + b.items.size)
    assert(!env.store.calls.contains("UpdateItem") && !env.store.calls.contains("BatchWriteItem"))
  }

  test("a put interrupted after the bundle fails, and a retried put completes the pointers") {
    val env = new DynamoEnv
    val b = bundle()
    // the bundle PutItem succeeds; the first pointer PutItem fails permanently
    val failing = new FailingNthPut(env.store, failAt = 2)
    val table = new EvidenceBundleTable(
      failing,
      env.names.evidenceBundle,
      new ConditionalItemWriter(failing, env.retrier, env.limits),
      env.limits
    )
    val first = table.put(b, _ => ())
    assert(first.isInstanceOf[ItemWriteOutcome.Rejected], first)
    assert(first.key.partitionValue.startsWith("evidence#"))
    assert(env.store.item(env.names.evidenceBundle, QueryId, b.bundleId).isDefined)
    assert(b.items.exists(i => pointer(env, i.evidenceId, b.bundleId).isEmpty))
    assert(lookup(env).evidence(b.items.last.evidenceId).map(_.isEmpty) == Right(true))
    assert(env.evidence.put(b, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
    assert(b.items.forall(i => pointer(env, i.evidenceId, b.bundleId).isDefined))
    assert(ok(lookup(env).evidence(b.items.last.evidenceId)).map(_.item).contains(b.items.last))
  }

  test("a different pointer under the key is a Conflict, is not overwritten, and fails the put") {
    val env = new DynamoEnv
    val b = bundle()
    val forged = EvidenceBundleTable.pointerItem(b, textEvidence) ++
      Map(
        EvidenceBundleTable.PointerQueryId -> AttributeValue.S("qry-other"),
        Attr.ContentSha256 -> AttributeValue.S("sha256:00")
      )
    env.store.seed(env.names.evidenceBundle, forged)
    val out = env.evidence.put(b, _ => ())
    assert(out.isInstanceOf[ItemWriteOutcome.Conflict], out)
    assert(pointer(env, textEvidence.evidenceId, b.bundleId).contains(forged))
  }

  test("found: the item from the first citing bundle, every citing bundle in bundle ID order") {
    val env = new DynamoEnv
    val b1 = bundle()
    val b2 = bundleFor("qry-synthetic-2")
    Vector(b1, b2).foreach(b =>
      assert(
        Set("Created", "Unchanged").contains(env.evidence.put(b, _ => ()).getClass.getSimpleName)
      )
    )
    val found = ok(lookup(env).evidence(metricEvidence.evidenceId)).getOrElse(fail("not found"))
    assert(found.item == metricEvidence)
    val expected = Vector(b1, b2).sortBy(_.bundleId).map(b => EvidenceRef(b.queryId, b.bundleId))
    assert(found.citedIn == Bounded(expected, 2, truncated = false))
    assert(found.item.provenance == metricEvidence.provenance)
  }

  test("citations are bounded by max-citations and report truncation, across query pages") {
    val env = new DynamoEnv
    val bs = Vector("qry-a", "qry-b", "qry-c").map(q => bundleFor(q))
    bs.foreach(env.evidence.put(_, _ => ()))
    env.store.calls.clear()
    val found = ok(lookup(env, pageLimit = 1).evidence(textEvidence.evidenceId)).get
    val refs = bs.sortBy(_.bundleId).map(b => EvidenceRef(b.queryId, b.bundleId))
    assert(found.citedIn == Bounded(refs.take(2), 2, truncated = true))
    // max-citations + 1 = 3 pointers read one per page, then one GetItem of the first bundle
    assert(env.store.calls.toVector == Vector("Query", "Query", "Query", "GetItem"))
    val all = ok(
      lookup(env, settings = Settings.copy(maxCitations = 3)).evidence(textEvidence.evidenceId)
    ).get
    assert(all.citedIn == Bounded(refs, 3, truncated = false))
  }

  test("not found: an evidence ID no stored bundle cites is None") {
    val env = new DynamoEnv
    env.evidence.put(bundle(Vector(textEvidence)), _ => ())
    assert(lookup(env).evidence(metricEvidence.evidenceId) == Right(None))
  }

  test("an ID that is not a core evidence ID is refused before any store call") {
    val env = new DynamoEnv
    Vector(null, "", "evidence#x", metricEvidence.targetId, "evidence:v1:nothex").foreach { id =>
      assert(
        lookup(env).evidence(id).left.exists(_.isInstanceOf[InvalidParameters]),
        String.valueOf(id)
      )
    }
    assert(env.store.calls.isEmpty)
  }

  test("a tampered pointer, a pointer to a missing bundle, or a changed item refuses the read") {
    val env = new DynamoEnv
    val b = bundle()
    env.evidence.put(b, _ => ())
    val id = metricEvidence.evidenceId
    val original = pointer(env, id, b.bundleId).get
    def withPointer(p: Item) = {
      env.store.seed(env.names.evidenceBundle, p); lookup(env).evidence(id)
    }
    // content changed without its contentSha256
    assert(
      withPointer(
        original ++ Map(EvidenceBundleTable.PointerQueryId -> AttributeValue.S("qry-x"))
      ).left.exists(_.isInstanceOf[Malformed])
    )
    // a consistent pointer (valid content hash) to a bundle that was never stored
    val empty = new DynamoEnv
    val dangling = EvidenceBundleTable.pointerItem(bundleFor("qry-missing"), metricEvidence)
    empty.store.seed(
      empty.names.evidenceBundle,
      dangling ++ Map(
        Attr.ContentSha256 -> AttributeValue.S(
          ItemContent.hash(dangling, dangling.attributes.keySet)
        )
      )
    )
    val missing = lookup(empty).evidence(id)
    assert(
      missing.left.exists(e => e.isInstanceOf[Malformed] && e.message.contains("missing bundle")),
      missing
    )
    // a pointer whose recorded item hash differs from the bundle's item
    val rehashed = {
      val p = original ++ Map(
        EvidenceBundleTable.PointerItemSha256 -> AttributeValue.S(Sha256.contentHash("other"))
      )
      val core = Item(p.attributes - Attr.ContentSha256)
      p ++ Map(
        Attr.ContentSha256 -> AttributeValue.S(ItemContent.hash(core, core.attributes.keySet))
      )
    }
    val fresh = new DynamoEnv
    fresh.evidence.put(b, _ => ())
    fresh.store.seed(fresh.names.evidenceBundle, rehashed)
    val changed = lookup(fresh).evidence(id)
    assert(
      changed.left.exists(e => e.isInstanceOf[Malformed] && e.message.contains("differs")),
      changed
    )
  }

  test("a store failure is Store after the bounded retries; a transient failure is retried") {
    val env = new DynamoEnv
    val b = bundle()
    env.evidence.put(b, _ => ())
    env.store.failures.enqueue(StorageError.Permanent("Query", "AccessDenied"))
    assert(
      lookup(env).evidence(metricEvidence.evidenceId) == Left(
        Store(StorageError.Permanent("Query", "AccessDenied"))
      )
    )
    env.store.failures.enqueue(StorageError.Transient("Query", "503"))
    assert(ok(lookup(env).evidence(metricEvidence.evidenceId)).isDefined)
    assert(env.sleeper.delays.nonEmpty)
  }

  test("a slow store is a Timeout naming the step in flight") {
    val env = new DynamoEnv
    env.evidence.put(bundle(), _ => ())
    val slow = new SlowItemStore(env.store, 400)
    val r = lookup(env, store = slow, settings = Settings.copy(timeoutMillis = 50))
      .evidence(metricEvidence.evidenceId)
    assert(r == Left(Timeout("evidence/Query", 50)), r)
  }

  test("bundle reads never return pointer items: a pointer partition has no bundles") {
    val env = new DynamoEnv
    val b = bundle()
    env.evidence.put(b, _ => ())
    env.store.calls.clear()
    val pk = EvidenceBundleTable.pointerPartition(metricEvidence.evidenceId)
    assert(env.evidence.get(pk, b.bundleId) == Right(None))
    assert(env.evidence.list(pk) == Right((Vector.empty, false)))
    assert(env.store.calls.isEmpty)
    assert(env.evidence.list(QueryId).map(_._1.map(_.bundle)) == Right(Vector(b)))
  }
}

/** Delegates to `underlying`, but the `failAt`-th PutItem (1-based) fails permanently. */
final class FailingNthPut(underlying: ItemStore, failAt: Int) extends ItemStore {
  private var puts = 0
  def get(table: String, key: ItemKey) = underlying.get(table, key)
  def putIf(table: String, item: Item, condition: Condition) = {
    puts += 1
    if (puts == failAt) Left(StorageError.Permanent("PutItem", "AccessDenied"))
    else underlying.putIf(table, item, condition)
  }
  def updateIf(
      table: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ) =
    underlying.updateIf(table, key, set, condition)
  def batchPut(table: String, items: Vector[Item]) = underlying.batchPut(table, items)
  def query(
      table: String,
      schema: KeySchema,
      pk: String,
      prefix: Option[String],
      limit: Int,
      after: Option[ItemKey]
  ) = underlying.query(table, schema, pk, prefix, limit, after)
}
