package scholarchain.tests.embedding

import java.security.MessageDigest

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.storage.embedding.{EmbeddingPlan, EmbeddingPlanner, EmbeddingRunSummary}
import scholarchain.storage.loaders.VectorManifestHeader
import scholarchain.storage.ports.*
import scholarchain.tests.embedding.EmbeddingKit.*

/**
 * Bounded, deterministic selection of the embedding work queue (owner: storage-engineer).
 *
 * Requirements covered:
 *   - R-P8-SEL-1: the plan (plan ID, batch IDs, items) does not depend on the order in which rows
 *     or files arrive.
 *   - R-P8-SEL-2: per-index caps keep exactly the lowest-ranked rows under the documented rank
 *     `SHA-256("embedding-selection-v1" US seed US identity)` (recomputed here), and `max-items`
 *     caps the whole plan.
 *   - R-P8-SEL-3: rows that share an identity are all refused and reported, never merged or
 *     replaced by one of them.
 *   - R-P8-SEL-4: `max-items-per-run` and the time budget stop an invocation between batches (never
 *     inside one), report STOPPED with the reason, and later invocations resume the same plan to
 *     exactly the clean-run state.
 */
class SelectionBoundsSpec extends AnyFunSuite {

  private val US = "\u001f"
  private val rows = QueueHarness.profiles(6) ++ Vector(
    QueueHarness.row("summary-c0", "COMMUNITY", "community-0", "community zero"),
    QueueHarness.row("summary-c1", "COMMUNITY", "community-1", "community one"),
    QueueHarness.row("summary-c2", "COMMUNITY", "community-2", "community two")
  )

  private def hex(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(utf8(s)).map(b => f"${b & 0xff}%02x").mkString

  private def subjectOf(r: ExportRow): String = r.at("subjectId") match {
    case CellValue.Text(t) => t
    case other             => fail(s"subject $other")
  }
  private def keyOf(r: ExportRow): String = r.at("summaryId") match {
    case CellValue.Text(t) => t
    case other             => fail(s"key $other")
  }
  private def kindOf(r: ExportRow): String = r.at("summaryKind") match {
    case CellValue.Text(t) => t
    case other             => fail(s"kind $other")
  }

  /** The documented rank of a row, recomputed independently. */
  private def rank(seed: String, r: ExportRow): String = {
    val index = RagDocTypes.collectFirst { case (i, t) if t == kindOf(r) => i }.get
    val identity = Vector(index, kindOf(r), subjectOf(r), Window, keyOf(r)).mkString(US)
    hex(Vector("embedding-selection-v1", seed, identity).mkString(US))
  }

  private def plan(
      h: QueueHarness,
      e: Env,
      scanner: ExportRowScanner
  ): EmbeddingPlan = {
    val header = VectorManifestHeader
      .read(
        h.built.directory(),
        e.storage,
        h.vectors,
        e.ingestion.queue.selection.windows,
        "embedding-queue.selection.windows"
      )
      .fold(errs => fail(errs.mkString("; ")), identity)
    EmbeddingPlanner
      .plan(h.built.directory(), header, scanner, e.storage, e.ingestion.queue, ModelV1)
      .fold(errs => fail(errs.mkString("; ")), identity)
  }

  /** A scanner that delivers the window's rows in the given order, `pieces` rows at a time. */
  private def scannerOf(ordered: Vector[ExportRow], pieces: Int): ExportRowScanner =
    new ExportRowScanner {
      def scan(run: RunDirectory, t: scholarchain.core.ExportTable, w: String, maxRows: Int)(
          onRows: Vector[ExportRow] => Unit
      ): Either[StorageError, Long] = {
        val rs = if (t.table == "semantic-summaries" && w == Window) ordered else Vector.empty
        rs.grouped(pieces).foreach(onRows)
        Right(rs.size.toLong)
      }
    }

  private def identities(p: EmbeddingPlan): Vector[(String, Vector[String])] =
    p.batches.map(b => b.batchId -> b.items.map(_.identity))

  test("R-P8-SEL-1: the plan is identical for any row order and any file split") {
    val e = env()
    val h = new QueueHarness(e, rows)
    val base = plan(h, e, scannerOf(rows, rows.size))
    val reversed = plan(h, e, scannerOf(rows.reverse, 2))
    val shuffled = plan(h, e, scannerOf(new scala.util.Random(7).shuffle(rows), 1))
    assert(base.descriptor == reversed.descriptor && base.descriptor == shuffled.descriptor)
    assert(identities(base) == identities(reversed) && identities(base) == identities(shuffled))
    assert(base.items == rows.size)
  }

  test("R-P8-SEL-2: per-index caps keep exactly the lowest documented ranks") {
    val e =
      env(extra = """scholarchain.storage-loader.embedding-queue.selection.per-index-max-items {
        |  researcher-profile-v1 = 3
        |  collaboration-community-v1 = 1
        |}""".stripMargin)
    val h = new QueueHarness(e, rows)
    val p = plan(h, e, scannerOf(rows, 4))
    val seed = e.ingestion.queue.selection.seed
    def expected(kind: String, n: Int): Set[String] =
      rows.filter(kindOf(_) == kind).sortBy(rank(seed, _)).take(n).map(keyOf).toSet
    val chosen = p.batches.flatMap(_.items)
    def chosenKeys(index: String) =
      chosen.filter(_.index == index).map(_.row.source.sourceKey).toSet
    assert(chosenKeys("researcher-profile-v1") == expected("RESEARCHER_PROFILE", 3))
    assert(chosenKeys("collaboration-community-v1") == expected("COMMUNITY", 1))
    assert(p.descriptor.itemsByIndex("researcher-profile-v1") == 3)
    assert(p.descriptor.itemsByIndex("collaboration-community-v1") == 1)
    assert(p.scannedByIndex("researcher-profile-v1") == 6, "caps never hide scanned rows")
    chosen.foreach(i =>
      assert(i.rank == rank(seed, rows.find(r => keyOf(r) == i.row.source.sourceKey).get))
    )
  }

  test("R-P8-SEL-2: max-items caps the whole plan at the lowest ranks across indexes") {
    val e = env(extra = "scholarchain.storage-loader.embedding-queue.selection.max-items = 4")
    val h = new QueueHarness(e, rows)
    val p = plan(h, e, scannerOf(rows, 9))
    val seed = e.ingestion.queue.selection.seed
    assert(p.items == 4)
    val expected = rows.sortBy(rank(seed, _)).take(4).map(keyOf).toSet
    assert(p.batches.flatMap(_.items).map(_.row.source.sourceKey).toSet == expected)
  }

  test("R-P8-SEL-3: rows sharing an identity are all refused, reported, and never merged") {
    val e = env()
    val dup = QueueHarness.row("summary-p1", "RESEARCHER_PROFILE", subjectOf(rows(1)), "other")
    val h = new QueueHarness(e, rows :+ dup)
    val s = h.run()
    assert(s.status == EmbeddingRunSummary.Incomplete, s.toJson)
    assert(s.duplicates.map(d => (d.index, d.occurrences)) == Vector(("researcher-profile-v1", 2)))
    val counts = s.indexes.find(_.index == "researcher-profile-v1").get
    assert(counts.duplicates == 2 && counts.plannedItems == 5 && counts.embedded == 5)
    assert(!h.port.inputs.exists(_.contains(subjectOf(rows(1)))))
    assert(!h.fact.prepared.contains("summary-p1"), "no occurrence of a duplicate is rendered")
    val dupEvents = h.ledger.rejected.filter(_.reason == RejectReason.DuplicateKey)
    assert(dupEvents.size == 1 && dupEvents.head.detail.contains("none is merged"), dupEvents)
    assert(h.storedVectors.size == rows.size - 1)
  }

  private lazy val reference: QueueHarness = {
    val h = new QueueHarness(env(), rows)
    assert(h.run().status == EmbeddingRunSummary.Complete)
    h
  }

  test("R-P8-SEL-4: max-items-per-run stops between batches and resumes to the clean state") {
    val e = env(extra = "scholarchain.storage-loader.embedding-queue.max-items-per-run = 4")
    val h = new QueueHarness(e, rows)
    val first = h.run(e)
    assert(first.status == EmbeddingRunSummary.Stopped, first.toJson)
    assert(first.stopReason.contains(EmbeddingRunSummary.StopMaxItemsPerRun))
    assert(first.itemsProcessed == 4 && first.batchesProcessed == 2)
    assert(first.batchesCheckpointed == 2 && first.batchesPending == first.batchesTotal - 2)
    assert(h.storedVectors.size == 4 && h.port.calls == 4, "a stop never leaves a half batch")
    val counters = h.ledger.events
      .collect { case e: LoadEvent.Summary => e }
      .filter(_.subject.endsWith("/run"))
    assert(counters.last.counters.toMap.get("stoppedByMaxItemsPerRun").contains(1L))
    var last = first
    var runs = 1
    while (last.status == EmbeddingRunSummary.Stopped && runs < 10) { last = h.run(e); runs += 1 }
    assert(last.status == EmbeddingRunSummary.Complete && runs == 3, last.toJson)
    assert(last.planId == first.planId)
    assert(h.port.calls == rows.size, "every vector is embedded exactly once across invocations")
    assert(h.vectorState == reference.vectorState)
  }

  test("R-P8-SEL-4: the time budget stops before the next batch and resumes cleanly") {
    val e = env(extra = "scholarchain.storage-loader.embedding-queue.time-budget-seconds = 1")
    val h = new QueueHarness(e, rows)
    h.port.beforeCall = _ => h.ticker.advanceMillis(600)
    val first = h.run(e)
    assert(first.status == EmbeddingRunSummary.Stopped, first.toJson)
    assert(first.stopReason.contains(EmbeddingRunSummary.StopTimeBudget))
    assert(first.batchesProcessed == 1 && first.batchesCheckpointed == 1)
    assert(h.storedVectors.size == 2 && h.port.calls == 2)
    var last = first
    var runs = 1
    while (last.status == EmbeddingRunSummary.Stopped && runs < 20) {
      h.ticker = new ManualTicker
      last = h.run(e)
      runs += 1
    }
    assert(last.status == EmbeddingRunSummary.Complete, last.toJson)
    assert(runs == first.batchesTotal, "one batch per invocation under this budget")
    assert(h.port.calls == rows.size)
    assert(h.vectorState == reference.vectorState)
  }
}
