package scholarchain.tests.storage

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.loaders.StagingStatus
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.*
import scholarchain.tests.storage.StorageKit.*

/**
 * Category 4, duplicate vector keys (Phase 7 "Required tests": duplicate vector keys).
 *
 * Requirements covered:
 *   - R-DUP-KEY: vector keys are deterministic, 70 ASCII characters, and differ whenever an
 *     identifying part differs (index, type, subject, window, source key, chunk); the reserved
 *     separator cannot be smuggled into a part to make two inputs collide.
 *   - R-DUP-BATCH: two documents of one write that derive the same key are both refused
 *     DUPLICATE_KEY before anything is sent, whether they would fall in the same PutVectors batch
 *     or in different batches; the other documents still load, and no key is ever sent twice.
 *   - R-DUP-LOAD: a key already stored with different text (or the same text under another model)
 *     is a conflict in a later load; the stored vector is kept.
 *   - R-DUP-ROWS: two export rows with the same summary ID are refused as a load, recorded in the
 *     ledger, and block registration.
 */
class DuplicateVectorKeySpec extends AnyFunSuite {

  private val ctx = VectorLoadContext(RunIdValue, Snapshot, "adv", SourceType.ScholarChain, None)
  private val embedder = new FakeContentProvider

  private def doc(
      sourceKey: String,
      text: String,
      subject: String = r(0),
      index: String = "researcher-profile-v1",
      model: String = "embed-v1",
      chunk: Option[String] = None
  ) =
    VectorDocument(
      index,
      DocTypes(index),
      subject,
      TW,
      sourceKey,
      "semantic-summary-v1",
      "semantic-summaries/window=2001-2002",
      chunk,
      text,
      "render-v1",
      embedder.embed(text),
      model,
      FilterAttributes(
        if (index == "researcher-profile-v1") Vector(subject) else Vector.empty,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        Vector("DBLP")
      )
    )

  private def sentKeys(h: LoaderHarness): Vector[String] =
    h.vectors.putBatches.flatMap(_._2.map(_.key)).toVector

  test("R-DUP-KEY: keys are deterministic, fixed-length, and sensitive to every identifying part") {
    val base = Vector("researcher-profile-v1", "RESEARCHER_PROFILE", r(0), Window, "summary-r0")
    def key(parts: Vector[String], chunk: Option[String] = None) =
      VectorKeys.of(parts(0), parts(1), parts(2), parts(3), parts(4), chunk).fold(fail(_), identity)
    val k = key(base)
    assert(key(base) == k && k.length == VectorKeys.KeyLength && VectorKeys.isWellFormed(k))
    val variants = base.indices.map(i => key(base.updated(i, base(i) + "x")))
    assert((variants :+ k).distinct.size == variants.size + 1)
    assert(key(base, Some("chunk:v1:" + "0" * 64)) != k)
  }

  test("R-DUP-KEY: the reserved separator cannot shift text between parts to collide two keys") {
    val us = "\u001f"
    assert(
      VectorKeys
        .of("researcher-profile-v1", "RESEARCHER_PROFILE", r(0), Window, s"a${us}b", None)
        .isLeft
    )
    assert(
      VectorKeys
        .of("researcher-profile-v1", "RESEARCHER_PROFILE", s"${r(0)}$us", Window, "k", None)
        .isLeft
    )
    // Without the separator, shifting characters between parts gives different keys.
    val a = VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", "ab", Window, "c", None)
    val b = VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", "a", Window, "bc", None)
    assert(a.isRight && b.isRight && a != b)
    assert(
      VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", r(0), Window, "  ", None).isLeft
    )
  }

  test("R-DUP-BATCH: two documents with one key in the same batch are both refused, nothing sent") {
    val h = new LoaderHarness(SyntheticRun.build())
    val out =
      h.vectorWriter.write(ctx, Vector(doc("summary-r0", "text A"), doc("summary-r0", "text B")))
    assert(
      out.rejected.map(_.reason) == Vector(RejectReason.DuplicateKey, RejectReason.DuplicateKey)
    )
    assert(h.vectors.count("put") == 0 && h.vectors.count("get") == 0)
    assert(h.objects.objects.isEmpty, "no text object for a refused duplicate")
    assert(h.ledger.rejected.count(_.reason == RejectReason.DuplicateKey) == 2)
  }

  test("R-DUP-BATCH: identical duplicates (same text, same model) are refused too") {
    val h = new LoaderHarness(SyntheticRun.build())
    val d = doc("summary-r0", "same text")
    val out = h.vectorWriter.write(ctx, Vector(d, d))
    assert(out.rejected.size == 2 && out.stored == 0)
    assert(h.vectors.count("put") == 0)
  }

  test("R-DUP-BATCH: duplicates that would land in different batches are refused; others load") {
    val h = new LoaderHarness(SyntheticRun.build())
    assert(Settings.s3vectors.batchSize == 2)
    val docs = Vector(
      doc("summary-r0", "A", r(0)),
      doc("summary-r1", "B", r(1)),
      doc("summary-r2", "C", r(2)),
      doc("summary-r3", "D", r(3)),
      doc("summary-r0", "A again", r(0))
    )
    val out = h.vectorWriter.write(ctx, docs)
    val reasons = out.outcomes.map {
      case VectorOutcome.Rejected(_, reason, _) => reason.wire
      case _: VectorOutcome.Stored              => "STORED"
      case _: VectorOutcome.Unchanged           => "UNCHANGED"
    }
    assert(
      reasons == Vector("DUPLICATE_KEY", "STORED", "STORED", "STORED", "DUPLICATE_KEY"),
      reasons
    )
    val keys = sentKeys(h)
    assert(keys.size == 3 && keys.distinct.size == 3)
    assert(h.vectors.putBatches.forall(_._2.size <= Settings.s3vectors.batchSize))
    assert(h.vectors.putBatches.size == 2)
    val dupKey =
      VectorKeys.of("researcher-profile-v1", "RESEARCHER_PROFILE", r(0), Window, "summary-r0", None)
    assert(!keys.contains(dupKey.toOption.get))
  }

  test("R-DUP-BATCH: the same source key in two different indexes is not a duplicate") {
    val h = new LoaderHarness(SyntheticRun.build())
    val out = h.vectorWriter.write(
      ctx,
      Vector(
        doc("summary-x", "profile", r(0)),
        doc("summary-x", "community", "community-1", "collaboration-community-v1")
      )
    )
    assert(out.stored == 2, out.outcomes)
    assert(
      h.vectors.putBatches.map(_._1).toSet == Set(
        IndexNames("researcher-profile-v1"),
        IndexNames("collaboration-community-v1")
      )
    )
  }

  test("R-DUP-LOAD: a later load with different text under a stored key is a conflict; kept") {
    val h = new LoaderHarness(SyntheticRun.build())
    val w = h.vectorWriter
    assert(w.write(ctx, Vector(doc("summary-r0", "original"))).stored == 1)
    val stored = h.vectors.allStored.head
    val changed = w.write(ctx, Vector(doc("summary-r0", "rewritten")))
    assert(changed.rejected.map(_.reason) == Vector(RejectReason.KeyConflict), changed.outcomes)
    val model = w.write(ctx, Vector(doc("summary-r0", "original", model = "embed-v2")))
    assert(
      model.rejected.map(_.reason) == Vector(RejectReason.ModelVersionConflict),
      model.outcomes
    )
    assert(h.vectors.allStored == Vector(stored))
    assert(h.vectors.putBatches.size == 1)
  }

  test("R-DUP-LOAD: a stored vector with unreadable metadata is never replaced") {
    val h = new LoaderHarness(SyntheticRun.build())
    val k = VectorKeys
      .of("researcher-profile-v1", "RESEARCHER_PROFILE", r(0), Window, "summary-r0", None)
      .toOption
      .get
    val foreign = StoredVector(k, Vector(1f, 0f, 0f), Map("owner" -> MetadataValue.Str("someone")))
    h.vectors.index(IndexNames("researcher-profile-v1"))(k) = foreign
    val out = h.vectorWriter.write(ctx, Vector(doc("summary-r0", "ours")))
    assert(out.rejected.map(_.reason) == Vector(RejectReason.KeyConflict))
    assert(h.vectors.index(IndexNames("researcher-profile-v1"))(k) == foreign)
  }

  test("R-DUP-ROWS: two export rows with one summary ID fail the load and block registration") {
    val rows = SyntheticRun.summaryRows :+
      SyntheticRun.summaryRow("summary-r0", "RESEARCHER_PROFILE", r(0), "a different fact")
    val h = new LoaderHarness(
      SyntheticRun.build(SyntheticRun.defaultRows + ("semantic-summaries" -> rows))
    )
    val rep = h.vectorLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete, rep)
    assert(rep.written.rejected.count(_.reason == RejectReason.DuplicateKey) == 2)
    assert(rep.written.stored == SyntheticRun.summaryRows.size - 1)
    assert(rep.registrations.isEmpty)
    assert(h.dy.store.items(h.dy.names.artifactRegistry).isEmpty)
    assert(h.ledger.finished.map(_.complete) == Vector(false))
    assert(h.ledger.rejected.count(_.reason == RejectReason.DuplicateKey) == 2)
  }
}
