package scholarchain.tests.storage

import org.scalatest.exceptions.TestFailedException
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.items.ItemWriteOutcome
import scholarchain.storage.objects.WriteOutcome
import scholarchain.storage.ports.*
import scholarchain.tests.storage.StorageKit.*

/**
 * Mutation self-check of this package's assertions (work order: "show at least one test failing
 * against a deliberately broken fake of yours"). Each scenario below is the same assertion block a
 * real suite uses; it passes against the faithful fake and must FAIL (TestFailedException) against
 * a fake broken in exactly the way the assertion is meant to catch. Production code is unchanged;
 * only the fake is broken.
 *
 * Requirements covered: R-SELF-1 (conditional writes really are conditional in the item-store
 * fake), R-SELF-2 (object never-overwrite assertion detects an overwriting store), R-SELF-3 (the
 * no-duplicate-vector assertion detects a store that keeps duplicates), R-SELF-4 (the
 * unprocessed-item accounting assertion detects a store that drops items it reports as written).
 */
class BrokenFakeSelfCheckSpec extends AnyFunSuite {

  private def mustCatch(label: String)(scenario: => Unit): Unit = {
    val caught = intercept[TestFailedException](scenario)
    info(s"$label: detected as intended -> ${caught.getMessage.take(140)}")
  }

  // R-SELF-1 ------------------------------------------------------------

  /** ConditionalWriteSpec R-COND-CREATE assertions, verbatim in substance. */
  private def conflictingWriteKeptOut(store: FakeItemStore): Unit = {
    val dy = new Dynamo(store, new NoSleep)
    val d = decision()
    assert(dy.links.put(d, _ => ()).isInstanceOf[ItemWriteOutcome.Created])
    val stored = dy.store.items(dy.names.entityLinkCache)
    dy.links.put(d.copy(confidence = 0.42), _ => ())
    assert(dy.store.items(dy.names.entityLinkCache) == stored, "the stored item must not change")
  }

  test("R-SELF-1: the conflict assertion passes on the faithful item store") {
    conflictingWriteKeptOut(new FakeItemStore(tableNames))
  }

  test("R-SELF-1: the conflict assertion fails on an item store that ignores conditions") {
    val broken = new FakeItemStore(tableNames) {
      override def evaluate(c: Condition, stored: Option[Item]): Boolean = true
    }
    mustCatch("condition-ignoring item store")(conflictingWriteKeptOut(broken))
  }

  // R-SELF-2 ------------------------------------------------------------

  private val loc = ObjectLocation(Buckets.curated, "adv/test/graph/x/part-0.parquet")

  /** MalformedMetadataSpec R-META-S3 never-overwrite assertions. */
  private def neverOverwritten(store: FakeObjectStore): Unit = {
    val w = objectWriter(store)
    w.write(loc, ObjectSource.bytes(utf8("v1")), None, None, objectProvenance(), _ => ())
    val out = w.write(loc, ObjectSource.bytes(utf8("v2")), None, None, objectProvenance(), _ => ())
    assert(out.isInstanceOf[WriteOutcome.Rejected], out)
    assert(store.body(loc).map(text).contains("v1"))
  }

  test("R-SELF-2: the never-overwrite assertion passes on the faithful object store") {
    neverOverwritten(new FakeObjectStore)
  }

  test("R-SELF-2: it fails on a store with a stale HEAD that ignores If-None-Match") {
    val broken = new FakeObjectStore {
      override def head(l: ObjectLocation): Either[StorageError, Option[ObjectHead]] = Right(None)
      override def putIfAbsent(
          l: ObjectLocation,
          b: Array[Byte],
          s: String,
          m: Map[String, String]
      ): Either[StorageError, Unit] = { objects(l) = StoredObject(b, m); Right(()) }
    }
    mustCatch("overwriting object store")(neverOverwritten(broken))
  }

  // R-SELF-3 ------------------------------------------------------------

  /** IdempotentReloadSpec R-IDEM-VEC no-duplicate assertion over a reload. */
  private def noDuplicateVectors(h: LoaderHarness): Unit = {
    h.vectorLoader.load(h.directory)
    h.vectorLoader.load(h.directory)
    val all = h.vectors.allStored
    assert(all.size == SyntheticRun.summaryRows.size && all.map(_.key).distinct.size == all.size)
  }

  test("R-SELF-3: the no-duplicate assertion passes on the faithful vector store") {
    noDuplicateVectors(new LoaderHarness(SyntheticRun.build()))
  }

  test("R-SELF-3: it fails on a vector store whose reads miss existing keys (keeps duplicates)") {
    val h = new LoaderHarness(SyntheticRun.build()) {
      override val vectors: FakeVectorStore =
        new FakeVectorStore(Settings.s3vectors.indexes.map(_.spec)) {
          private var n = 0
          override def get(i: String, keys: Vector[String]) = Right(Vector.empty)
          override def put(i: String, vs: Vector[StoredVector]) = {
            // Appends instead of replacing: a duplicate key becomes a second vector.
            vs.foreach { v =>
              n += 1; index(i)(s"${v.key}#$n") = v.copy(key = v.key)
            }
            Right(())
          }
        }
    }
    mustCatch("duplicate-keeping vector store")(noDuplicateVectors(h))
  }

  // R-SELF-4 ------------------------------------------------------------

  private def ledgerItem(i: Int): Item = Item(
    Map("runId" -> AttributeValue.S(RunIdValue), "eventKey" -> AttributeValue.S(f"k$i%04d"))
  )

  /** ConditionalWriteSpec R-COND-BATCH accounting assertion. */
  private def accounted(store: FakeItemStore): Unit = {
    val dy = new Dynamo(store, new NoSleep)
    store.unprocessed = (_, sent) => sent.takeRight(1)
    val items = (0 until 5).toVector.map(ledgerItem)
    val res = new scholarchain.storage.items.BatchItemWriter(store, dy.retrierUsed, dy.limits)
      .putAll(dy.names.runLedger, scholarchain.storage.items.Tables.RunLedger.keys, items, _ => ())
    val stored = store.items(dy.names.runLedger).size
    assert(stored == res.written, s"store holds $stored, writer reports ${res.written}")
    assert(res.written + res.unprocessed.size == items.size)
  }

  test("R-SELF-4: the batch accounting assertion passes on the faithful item store") {
    accounted(new FakeItemStore(tableNames))
  }

  test("R-SELF-4: it fails on a store that drops items it reports as processed") {
    val broken = new FakeItemStore(tableNames) {
      override def batchPut(name: String, items: Vector[Item]) =
        super.batchPut(name, items.drop(1)).map(_ => Vector(items.last))
    }
    mustCatch("item-dropping batch store")(accounted(broken))
  }
}
