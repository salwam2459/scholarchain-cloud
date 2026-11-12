package scholarchain.tests.embedding

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.storage.embedding.EmbeddingRunSummary
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.VectorMetadataSchema
import scholarchain.tests.embedding.EmbeddingKit.*
import scholarchain.tests.storage.StorageKit

/**
 * Phase 8 gate: "the same vector key cannot silently refer to different text" and "the embedding
 * model version is stored", attacked through storage's `EmbeddingQueue` (owner: storage-engineer).
 *
 * Requirements covered:
 *   - R-P8-KEY-1: every stored vector carries `vector-metadata-v1` metadata with the port's model
 *     version, a text key, and the SHA-256 of the text object it points at.
 *   - R-P8-KEY-2: the same key with different text is KEY_CONFLICT before any model call; the
 *     stored vector and its text are kept, on every later run too.
 *   - R-P8-KEY-3: the same text under a new model version is MODEL_VERSION_CONFLICT before any
 *     model call; the stored vector keeps its old model version.
 *   - R-P8-KEY-4: unchanged text (same hash, same model version) costs 0 model calls and 0 tokens,
 *     whether its batch was checkpointed or a new plan re-checks it.
 *   - R-P8-KEY-5: a crash after a text PUT, after a PutVectors, or before a checkpoint, and a
 *     failed checkpoint write, leave state that a rerun completes to exactly the state of a clean
 *     run, without re-embedding a stored vector and without any conflict.
 */
class KeyTextIntegritySpec extends AnyFunSuite {

  private val rows = QueueHarness.profiles(5)

  private def harness(): QueueHarness = new QueueHarness(env(), rows)

  private def reasons(s: EmbeddingRunSummary): Map[String, Long] = s.rejectsByReason

  test("R-P8-KEY-1: every vector stores the model version and a pointer to its exact text") {
    val h = harness()
    val s = h.run()
    assert(s.status == EmbeddingRunSummary.Complete, s.toJson)
    assert(h.port.calls == 5 && s.vectorsEmbedded == 5)
    val stored = h.storedVectors
    assert(stored.size == 5)
    stored.foreach { v =>
      val m = v.metadata
      assert(str(m, VectorMetadataSchema.Schema) == VectorMetadataSchema.Version)
      assert(str(m, VectorMetadataSchema.ModelVersion) == ModelV1, m)
      val key = str(m, VectorMetadataSchema.TextKey)
      val body = h.objects.body(ObjectLocation(StorageKit.Buckets.curated, key))
      assert(body.isDefined, s"text object $key is missing")
      assert(sha(body.get) == str(m, VectorMetadataSchema.TextSha256))
      assert(
        !m.values.exists {
          case MetadataValue.Str(x) => x.contains("profile fact number")
          case _                    => false
        },
        "the text itself must never be metadata"
      )
    }
    assert(s.modelVersion == ModelV1)
  }

  test("R-P8-KEY-2: changed text under an existing key is KEY_CONFLICT; nothing is overwritten") {
    val h = harness()
    assert(h.run().status == EmbeddingRunSummary.Complete)
    val before = h.vectorState
    val textsBefore = h.textState
    val calls = h.port.calls
    h.replaceSummaries(
      rows.updated(
        0,
        QueueHarness.row(
          "summary-p0",
          "RESEARCHER_PROFILE",
          rows(0).at("subjectId") match {
            case CellValue.Text(t) => t
            case other             => fail(s"subject $other")
          },
          "a rewritten fact"
        )
      )
    )
    val s = h.run()
    assert(reasons(s).get(RejectReason.KeyConflict.wire).contains(1L), s.toJson)
    assert(s.status != EmbeddingRunSummary.Complete)
    assert(h.port.calls == calls, "a conflict must be settled before any model call")
    assert(h.vectorState == before, "the stored vector was changed")
    assert(h.textState == textsBefore, "a text object was written for a refused conflict")
    assert(s.vectorsUnchanged == 4 && s.vectorsEmbedded == 0)
    val conflict = h.ledger.rejected.filter(_.reason == RejectReason.KeyConflict)
    assert(conflict.size == 1 && conflict.head.detail.contains("kept"), conflict)
    // A later run still refuses; the key never silently moves to the new text.
    val again = h.run()
    assert(reasons(again).get(RejectReason.KeyConflict.wire).contains(1L))
    assert(h.vectorState == before)
  }

  test("R-P8-KEY-3: the same text under a new model version is MODEL_VERSION_CONFLICT") {
    val h = harness()
    assert(h.run().status == EmbeddingRunSummary.Complete)
    val before = h.vectorState
    val calls = h.port.calls
    h.port.modelVersion = ModelV2
    val s = h.run()
    assert(reasons(s).get(RejectReason.ModelVersionConflict.wire).contains(5L), s.toJson)
    assert(h.port.calls == calls, "no model call for a model-version conflict")
    assert(h.vectorState == before)
    assert(
      h.storedVectors.forall(v => str(v.metadata, VectorMetadataSchema.ModelVersion) == ModelV1)
    )
    assert(s.modelVersion == ModelV2)
    assert(s.status != EmbeddingRunSummary.Complete)
  }

  test("R-P8-KEY-4: unchanged text under a new plan costs 0 model calls and 0 tokens") {
    val h = harness()
    assert(h.run().status == EmbeddingRunSummary.Complete)
    val before = h.vectorState
    val calls = h.port.calls
    val tokens = h.port.reportedTokens
    val reseeded = EmbeddingKit.env(extra =
      "scholarchain.storage-loader.embedding-queue.selection.seed = \"emb-seed-v2\""
    )
    val s = h.run(reseeded)
    assert(s.status == EmbeddingRunSummary.Complete, s.toJson)
    assert(s.vectorsUnchanged == 5 && s.vectorsEmbedded == 0 && s.vectorsResumed == 0)
    assert(h.port.calls == calls && h.port.reportedTokens == tokens)
    assert(s.bedrock.invocations == 0 && s.bedrock.inputTokens == 0)
    assert(s.vectors.putRequests == 0 && s.objects.textObjectsCreated == 0)
    assert(h.vectorState == before)
  }

  test("R-P8-KEY-4: a rerun of the same plan resumes checkpoints without any model call") {
    val h = harness()
    val first = h.run()
    val calls = h.port.calls
    val s = h.run()
    assert(s.planId == first.planId)
    assert(s.status == EmbeddingRunSummary.Complete)
    assert(s.vectorsResumed == 5 && s.batchesResumed == s.batchesTotal && s.batchesProcessed == 0)
    assert(h.port.calls == calls && s.bedrock.inputTokens == 0 && s.vectors.putRequests == 0)
  }

  /** The state a clean run produces, for comparison with crash-and-rerun. */
  private lazy val reference: QueueHarness = {
    val h = harness()
    assert(h.run().status == EmbeddingRunSummary.Complete)
    h
  }

  private def assertSameAsReference(h: QueueHarness, s: EmbeddingRunSummary): Unit = {
    assert(s.status == EmbeddingRunSummary.Complete, s.toJson)
    assert(h.vectorState == reference.vectorState, "vectors differ from a clean run")
    assert(h.textState == reference.textState, "text objects differ from a clean run")
    assert(h.textObjects.size == 5, "exactly one text object per vector")
    val conflicts = h.ledger.rejected
      .map(_.reason)
      .filter(r => r == RejectReason.KeyConflict || r == RejectReason.ModelVersionConflict)
    assert(conflicts.isEmpty, s"a rerun after a crash must not conflict: $conflicts")
  }

  test("R-P8-KEY-5: crash right after a text PUT; the rerun completes the clean-run state") {
    val h = harness()
    val crashing = new CrashingObjectStore(h.objects)
    crashing.crashAfter = _.key.contains("/semantic-context/")
    h.objectPort = crashing
    intercept[SimulatedCrash](h.run())
    assert(h.textObjects.size == 1 && h.storedVectors.isEmpty)
    h.objectPort = h.objects
    val s = h.run()
    assertSameAsReference(h, s)
    assert(s.objects.textObjectsCreated == 4, "the text written before the crash is not rewritten")
  }

  test("R-P8-KEY-5: crash right after a PutVectors; stored vectors are not embedded again") {
    val h = harness()
    val crashing = new CrashingVectorStore(h.vectors)
    crashing.crashAfterPuts = 1
    h.vectorPort = crashing
    intercept[SimulatedCrash](h.run())
    val storedBeforeRerun = h.storedVectors.size
    assert(storedBeforeRerun == 2, "the first PutVectors batch holds two vectors")
    assert(h.port.calls == 2)
    h.vectorPort = h.vectors
    val s = h.run()
    assertSameAsReference(h, s)
    assert(h.port.calls == 2 + 3, "only the 3 vectors not stored are embedded on the rerun")
    assert(s.vectorsUnchanged == 2 && s.vectorsEmbedded == 3)
  }

  test("R-P8-KEY-5: crash right before a batch checkpoint; the rerun re-checks, no model call") {
    val h = harness()
    val crashing = new CrashingObjectStore(h.objects)
    crashing.crashBefore = _.key.contains("/batch-")
    h.objectPort = crashing
    intercept[SimulatedCrash](h.run())
    assert(h.storedVectors.size == 2 && h.checkpointObjects.count(_.key.contains("/batch-")) == 0)
    h.objectPort = h.objects
    val calls = h.port.calls
    val s = h.run()
    assertSameAsReference(h, s)
    assert(h.port.calls == calls + 3)
    assert(s.vectorsUnchanged == 2 && s.batchesResumed == 0)
  }

  test("R-P8-KEY-5: a failed checkpoint write leaves the batch pending; the rerun finishes it") {
    val h = harness()
    // Text objects go through the same store, so only checkpoint writes fail.
    val failing = new CrashingObjectStore(h.objects) {
      override def putIfAbsent(
          l: ObjectLocation,
          b: Array[Byte],
          s: String,
          m: Map[String, String]
      ): Either[StorageError, Unit] =
        if (l.key.contains("/batch-")) Left(StorageError.Permanent("PutObject", "AccessDenied"))
        else h.objects.putIfAbsent(l, b, s, m)
    }
    h.objectPort = failing
    val first = h.run()
    assert(first.status != EmbeddingRunSummary.Complete, first.toJson)
    assert(first.batchesCheckpointed == 0 && first.batchesPending == first.batchesTotal)
    assert(first.ledgerErrors.exists(_.contains("checkpoint")), first.ledgerErrors)
    assert(h.storedVectors.size == 5)
    h.objectPort = h.objects
    val calls = h.port.calls
    val s = h.run()
    assertSameAsReference(h, s)
    assert(h.port.calls == calls, "every vector was already stored")
    assert(s.vectorsUnchanged == 5 && s.batchesCheckpointed == s.batchesTotal)
  }
}
