package scholarchain.storage.embedding

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.Sha256
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.EmbeddingFixtures._
import scholarchain.storage.fakes.VectorFixtures._
import scholarchain.storage.ports._
import scholarchain.storage.vectors.{BoundedVectorQuery, TimedVectorQuery, VectorMetadataSchema}

/** The bounded embedding work queue against in-process fakes (no AWS, no model). */
class EmbeddingQueueSpec extends AnyFunSuite {
  import EmbeddingRunSummary._

  private def counts(s: EmbeddingRunSummary, index: String): IndexCounts =
    s.indexes.find(_.index == index).get

  private def counter(e: LoadEvent.Summary, name: String): Long =
    e.counters.find(_._1 == name).map(_._2).get

  test("a first run embeds each planned row once, checkpoints every batch, and counts everything") {
    val env = new EmbeddingEnv(
      rows() + (("semantic-summaries", "2003-2004") ->
        (rows()(("semantic-summaries", "2003-2004")) :+ InstitutionRow))
    )
    val port = new FakeEmbeddingPort
    val s = env.run(port)
    assert(s.status == Complete, s.toJson)
    assert(port.calls == 5)
    assert(s.itemsPlanned == 5 && s.itemsProcessed == 5)
    assert(counts(s, "researcher-profile-v1").embedded == 2)
    assert(counts(s, "collaboration-community-v1").embedded == 1)
    assert(counts(s, "paper-abstract-v1").embedded == 1)
    assert(counts(s, "topic-institution-summary-v1").embedded == 1)
    assert(counts(s, "collaboration-path-v1").inIndex == 0)
    assert(s.vectorsInIndexes == 5 && s.vectorsUnchanged == 0 && s.rejectsTotal == 0)
    // Tokens are the sum the model reported for exactly the embedded inputs.
    assert(s.bedrock.inputTokens == port.inputs.map(tokensOf).sum)
    assert(s.bedrock.invocations == 5 && s.bedrock.failedInvocations == 0)
    // Batches of embed-batch-size 2 per index: RP 2 -> 1, community 1, paper 1, institution 1.
    assert(s.batchesTotal == 4 && s.batchesCheckpointed == 4 && s.batchesPending == 0)
    assert(s.vectors.putRequests == 4 && s.vectors.putVectors == 5 && s.vectors.putBytes > 0)
    // 5 text objects, 4 batch checkpoints, 1 plan descriptor.
    assert(s.objects.textObjectsCreated == 5)
    assert(s.objects.checkpointObjectsCreated == 5)
    assert(s.objects.objectsCreated == 10 && s.objects.bytesCreated > 0)
    assert(env.checkpointKeys.size == 5)
    // One summary per batch, one for the run, then Finished.
    assert(env.summaries.size == 5)
    val run = env.summaries.last
    assert(run.subject == s"embedding-plan/${s.planId}/run")
    assert(counter(run, "embedded") == 5 && counter(run, "inputTokens") == s.bedrock.inputTokens)
    assert(
      env.events.last == LoadEvent.Finished(s.runId, "s3-vectors", "memory:run", 5, 0, 0, true)
    )
    // The model version is stored with every vector.
    assert(
      env
        .stored("researcher-profile-v1")
        .values
        .forall(
          _.metadata(VectorMetadataSchema.ModelVersion) == MetadataValue.Str(Model)
        )
    )
    assert(upickle.default.read[EmbeddingRunSummary](s.toJson) == s)
  }

  test("a rerun of a finished plan resumes every batch: no model call, GetVectors, or PutVectors") {
    val env = new EmbeddingEnv()
    val first = env.run(new FakeEmbeddingPort)
    assert(first.status == Complete)
    val gets = env.vectors.getCalls.size
    val puts = env.vectors.putCalls.size
    val port = new FakeEmbeddingPort
    val second = env.run(port)
    assert(second.status == Complete, second.toJson)
    assert(second.planId == first.planId)
    assert(port.calls == 0)
    assert(env.vectors.getCalls.size == gets && env.vectors.putCalls.size == puts)
    assert(second.batchesResumed == first.batchesTotal && second.batchesProcessed == 0)
    assert(second.vectorsResumed == 4 && second.vectorsEmbedded == 0)
    assert(second.objects.objectsCreated == 0)
  }

  test("after a crash, the rerun skips completed batches and re-does nothing that completed") {
    val many = Map(
      ("semantic-summaries", "2001-2002") -> kindRows("RESEARCHER_PROFILE", "rp", "2001-2002", 6),
      ("semantic-summaries", "2003-2004") -> Vector.empty[ExportRow]
    )
    val env = new EmbeddingEnv(many)
    val crashing = new FakeEmbeddingPort
    crashing.crashAt = Some(4) // batch 0 (calls 1-2) is done; batch 1 crashes on its 2nd call
    intercept[IllegalStateException](env.run(crashing))
    assert(env.stored("researcher-profile-v1").size == 2)
    val done = crashing.inputs.take(2).toSet

    val port = new FakeEmbeddingPort
    val s = env.run(port)
    assert(s.status == Complete, s.toJson)
    assert(s.batchesResumed == 1 && s.batchesProcessed == 2)
    // Only the four rows of batches 1 and 2 are embedded; the two finished rows are not.
    assert(port.calls == 4)
    assert(port.inputs.toSet.intersect(done).isEmpty)
    assert(env.stored("researcher-profile-v1").size == 6)
    assert(counts(s, "researcher-profile-v1").resumed == 2)
    assert(counts(s, "researcher-profile-v1").embedded == 4)
  }

  test("unchanged text is skipped before any model call when its checkpoint is lost") {
    val env = new EmbeddingEnv()
    env.run(new FakeEmbeddingPort)
    env.dropBatchCheckpoints()
    val puts = env.vectors.putCalls.size
    val port = new FakeEmbeddingPort
    val s = env.run(port)
    assert(port.calls == 0, "no token may be spent on unchanged text")
    assert(env.vectors.putCalls.size == puts)
    assert(s.vectorsUnchanged == 4 && s.vectorsEmbedded == 0 && s.bedrock.inputTokens == 0)
    assert(s.status == Complete && s.batchesCheckpointed == s.batchesTotal)
    assert(s.objects.textObjectsCreated == 0)
    assert(env.events.collect { case u: LoadEvent.Unchanged => u }.size == 4)
  }

  test("changed text under an existing key is a KeyConflict; the vector and its text are kept") {
    val env = new EmbeddingEnv()
    env.run(new FakeEmbeddingPort)
    val before = env.stored("researcher-profile-v1")
    env.dropBatchCheckpoints()
    env.texts.textOverride = Map(A -> "a different text for the same researcher key")
    val port = new FakeEmbeddingPort
    val s = env.run(port)
    assert(port.calls == 0)
    assert(env.stored("researcher-profile-v1") == before)
    val conflicts = env.rejected.filter(_.reason == RejectReason.KeyConflict)
    assert(conflicts.size == 1 && conflicts.head.detail.contains("the stored vector is kept"))
    assert(s.rejectsByReason.get("KEY_CONFLICT").contains(1L))
    assert(s.status == Incomplete && s.batchesPending == 1)
    assert(counts(s, "researcher-profile-v1").rejected == 1)
  }

  test("a model version change is refused per key with zero model calls, in a new plan") {
    val env = new EmbeddingEnv()
    val first = env.run(new FakeEmbeddingPort)
    val port = new FakeEmbeddingPort(modelVersion = "test-embedding-model-v2")
    val s = env.run(port)
    assert(s.planId != first.planId, "the model version is part of the plan ID")
    assert(port.calls == 0)
    assert(env.rejected.count(_.reason == RejectReason.ModelVersionConflict) == 4)
    assert(s.status == Incomplete && s.batchesCheckpointed == 0)
    assert(
      env
        .stored("researcher-profile-v1")
        .values
        .forall(
          _.metadata(VectorMetadataSchema.ModelVersion) == MetadataValue.Str(Model)
        )
    )
  }

  test("selection is deterministic, independent of row order, and bounded by caps and max-items") {
    def rowsOf(order: Vector[ExportRow] => Vector[ExportRow]) = Map(
      ("semantic-summaries", "2001-2002") -> order(
        kindRows("RESEARCHER_PROFILE", "rp", "2001-2002", 30) ++
          kindRows("COMMUNITY", "community", "2001-2002", 10)
      ),
      ("semantic-summaries", "2003-2004") -> kindRows("WORK", "work", "2003-2004", 10)
    )
    val queue =
      """scholarchain.storage-loader.embedding-queue.selection {
        |  max-items = 9
        |  per-index-max-items { researcher-profile-v1 = 5, collaboration-community-v1 = 3, paper-abstract-v1 = 0 }
        |}""".stripMargin
    val a = new EmbeddingEnv(rowsOf(identity), queueOverrides = queue)
    val b = new EmbeddingEnv(rowsOf(_.reverse), queueOverrides = queue)
    val pa = new FakeEmbeddingPort
    val pb = new FakeEmbeddingPort
    val sa = a.run(pa)
    val sb = b.run(pb)
    assert(sa.planId == sb.planId)
    assert(pa.inputs.toSet == pb.inputs.toSet)
    assert(sa.itemsPlanned == 8, "5 + 3 + 0 rows fit max-items 9")
    assert(counts(sa, "researcher-profile-v1").plannedItems == 5)
    assert(counts(sa, "researcher-profile-v1").scannedRows == 30)
    assert(counts(sa, "collaboration-community-v1").plannedItems == 3)
    assert(counts(sa, "paper-abstract-v1").plannedItems == 0)
    assert(counts(sa, "paper-abstract-v1").scannedRows == 10)
    assert(a.stored("paper-abstract-v1").isEmpty)
    // The chosen rows are exactly the lowest-ranked ones under the seed.
    val built = a.built
    val ranked = built
      .rows(("semantic-summaries", "2001-2002"))
      .flatMap { r =>
        scholarchain.storage.loaders.VectorRows
          .identify(built.manifest.vectors.head, "2001-2002", r, 0, a.settings)
          .toOption
      }
      .filter(_.index.logicalName == "researcher-profile-v1")
      .sortBy(WorkItem.rankOf("test-seed-v1", _))
      .take(5)
      .map(_.source.subjectId)
    assert(
      a.stored("researcher-profile-v1")
        .values
        .map(v => v.metadata(VectorMetadataSchema.SubjectId))
        .toSet == ranked.map(MetadataValue.Str(_)).toSet
    )
    // A different seed is a different plan.
    val c = new EmbeddingEnv(
      rowsOf(identity),
      queueOverrides =
        queue + "\nscholarchain.storage-loader.embedding-queue.selection.seed = other-seed"
    )
    assert(c.run(new FakeEmbeddingPort).planId != sa.planId)
    // max-items below the caps keeps the globally lowest ranks.
    val d = new EmbeddingEnv(
      rowsOf(identity),
      queueOverrides =
        queue + "\nscholarchain.storage-loader.embedding-queue.selection.max-items = 4"
    )
    assert(d.run(new FakeEmbeddingPort).itemsPlanned == 4)
  }

  test("throttling is retried with full jitter; exhaustion is a RetriesExhausted ledger reject") {
    val env = new EmbeddingEnv()
    val port = new FakeEmbeddingPort
    // Five throttles: A is throttled on all 3 attempts (budget 3), then B twice and succeeds.
    port.failNext ++= Vector.fill(5)(
      StorageError.Transient("InvokeModel", "HTTP 429 ThrottlingException")
    )
    val s = env.run(port)
    val retries = env.retried.filter(_.operation == "InvokeModel")
    assert(retries.map(_.attempt) == Vector(1, 2, 1, 2))
    assert(retries.map(_.delayMillis) == Vector(100L, 200L, 100L, 200L))
    assert(env.embedSleeper.delays.toVector == Vector(100L, 200L, 100L, 200L))
    val exhausted = env.rejected.filter(_.reason == RejectReason.EmbeddingFailed)
    assert(exhausted.size == 1)
    assert(exhausted.head.detail.contains("RetriesExhausted(InvokeModel)"))
    assert(exhausted.head.detail.contains("gave up after 3 attempts"))
    assert(s.retriesByOperation.get("InvokeModel").contains(4L))
    assert(s.bedrock.retries == 4 && s.bedrock.failedInvocations == 1)
    assert(s.rejectsByReason.get("EMBEDDING_FAILED").contains(1L))
    assert(s.status == Incomplete && s.batchesPending == 1)
    // A rerun embeds only the failed row; the rest is resumed.
    val again = new FakeEmbeddingPort
    val s2 = env.run(again)
    assert(again.calls == 1 && s2.status == Complete, s2.toJson)
    assert(s2.vectorsEmbedded == 1 && s2.vectorsUnchanged == 1)
  }

  test("a permanent embedding failure is not retried and does not block the other rows") {
    val env = new EmbeddingEnv()
    val port = new FakeEmbeddingPort
    port.failInputs =
      Map(B -> StorageError.Permanent("InvokeModel", "HTTP 400 ValidationException"))
    val s = env.run(port)
    assert(port.calls == 4)
    assert(env.retried.isEmpty)
    assert(s.rejectsByReason.get("EMBEDDING_FAILED").contains(1L))
    assert(s.vectorsEmbedded == 3)
  }

  test("a vector of the wrong dimension from the model is refused, never written") {
    val env = new EmbeddingEnv()
    val port = new FakeEmbeddingPort
    port.returnDimension = Some(3)
    val s = env.run(port)
    assert(s.rejectsByReason.get("DIMENSION_MISMATCH").contains(4L))
    assert(env.vectors.putCalls.isEmpty)
    assert(s.bedrock.inputTokens > 0, "tokens of refused vectors are still reported")
  }

  test("one plan batch is split into PutVectors calls of at most s3vectors.batch-size") {
    val env = new EmbeddingEnv(
      Map(
        ("semantic-summaries", "2001-2002") -> kindRows("RESEARCHER_PROFILE", "rp", "2001-2002", 5),
        ("semantic-summaries", "2003-2004") -> Vector.empty[ExportRow]
      ),
      queueOverrides = "scholarchain.storage-loader.embedding-queue.embed-batch-size = 5"
    )
    val s = env.run(new FakeEmbeddingPort)
    assert(s.batchesTotal == 1)
    assert(env.vectors.putCalls.map(_._2.size).toVector == Vector(2, 2, 1))
    assert(s.vectors.putRequests == 3 && s.vectors.putVectors == 5)
  }

  test("INSTITUTION rows go to topic-institution-summary-v1; the old type is not routed") {
    val env = new EmbeddingEnv(
      Map(
        ("semantic-summaries", "2001-2002") -> Vector(
          summaryRow("TOPIC_INSTITUTION_SUMMARY", Institution, "2001-2002", "old kind")
        ),
        ("semantic-summaries", "2003-2004") -> Vector(InstitutionRow)
      )
    )
    val s = env.run(new FakeEmbeddingPort)
    val stored = env.stored("topic-institution-summary-v1").values.toVector
    assert(stored.size == 1)
    assert(stored.head.metadata(VectorMetadataSchema.DocType) == MetadataValue.Str("INSTITUTION"))
    assert(
      stored.head.metadata(VectorMetadataSchema.InstitutionIds) ==
        MetadataValue.StrList(Vector(Institution))
    )
    val unrouted = env.rejected.filter(_.detail.contains("TOPIC_INSTITUTION_SUMMARY"))
    assert(unrouted.size == 1 && unrouted.head.reason == RejectReason.InvalidRecord)
    assert(s.status == Incomplete, "a scan reject keeps the run from being complete")
  }

  test("duplicate rows are refused in every occurrence and reported, never merged") {
    val dup = summaryRow("RESEARCHER_PROFILE", A, "2001-2002", "A has 2 coauthors")
    val env = new EmbeddingEnv(
      Map(
        ("semantic-summaries", "2001-2002") -> Vector(
          dup,
          dup,
          summaryRow("COMMUNITY", "community-7", "2001-2002", "x")
        ),
        ("semantic-summaries", "2003-2004") -> Vector.empty[ExportRow]
      )
    )
    val port = new FakeEmbeddingPort
    val s = env.run(port)
    assert(port.calls == 1, "only the community row is embedded")
    assert(env.stored("researcher-profile-v1").isEmpty)
    assert(s.duplicatesTotal == 1 && s.duplicates.head.occurrences == 2)
    assert(s.duplicates.head.level == "row")
    assert(counts(s, "researcher-profile-v1").duplicates == 2)
    val refused = env.rejected.filter(_.reason == RejectReason.DuplicateKey)
    assert(refused.size == 1 && refused.head.detail.contains("none is merged"))
    assert(s.status == Incomplete)
  }

  test("the time budget and max-items-per-run stop between batches; the next run resumes") {
    val many = Map(
      ("semantic-summaries", "2001-2002") -> kindRows("RESEARCHER_PROFILE", "rp", "2001-2002", 6),
      ("semantic-summaries", "2003-2004") -> Vector.empty[ExportRow]
    )
    val env = new EmbeddingEnv(
      many,
      queueOverrides = "scholarchain.storage-loader.embedding-queue.time-budget-seconds = 25"
    )
    val slow = new FakeEmbeddingPort(ticker = Some(env.ticker), millisPerCall = 10000L)
    val s = env.run(slow)
    // Batch 0 ends at 20 s, batch 1 starts (20 < 25) and ends at 40 s, batch 2 does not start.
    assert(s.status == Stopped && s.stopReason.contains(StopTimeBudget))
    assert(slow.calls == 4 && s.batchesPending == 1)
    assert(counter(env.summaries.last, "stoppedByTimeBudget") == 1L)

    val capped = new EmbeddingEnv(
      many,
      queueOverrides = "scholarchain.storage-loader.embedding-queue.max-items-per-run = 3"
    )
    val p1 = new FakeEmbeddingPort
    val c1 = capped.run(p1)
    assert(c1.stopReason.contains(StopMaxItemsPerRun) && p1.calls == 2)
    val p2 = new FakeEmbeddingPort
    val c2 = capped.run(p2)
    assert(p2.calls == 2 && c2.batchesResumed == 1 && c2.stopReason.contains(StopMaxItemsPerRun))
    val c3 = capped.run(new FakeEmbeddingPort)
    assert(c3.status == Complete && c3.vectorsResumed == 4 && c3.vectorsEmbedded == 2)
  }

  test("concurrent embedding gives exactly the vectors of a sequential run") {
    val many = Map(
      ("semantic-summaries", "2001-2002") -> kindRows("RESEARCHER_PROFILE", "rp", "2001-2002", 7),
      ("semantic-summaries", "2003-2004") -> kindRows("WORK", "work", "2003-2004", 3)
    )
    val q = "scholarchain.storage-loader.embedding-queue { embed-batch-size = 4 }"
    val seq = new EmbeddingEnv(many, queueOverrides = q)
    val par = new EmbeddingEnv(
      many,
      queueOverrides = q + "\nscholarchain.storage-loader.embedding-queue.concurrency = 3"
    )
    assert(seq.run(new FakeEmbeddingPort).status == Complete)
    val s = par.run(new FakeEmbeddingPort)
    assert(s.status == Complete && s.vectorsEmbedded == 10)
    assert(par.stored("researcher-profile-v1") == seq.stored("researcher-profile-v1"))
    assert(par.stored("paper-abstract-v1") == seq.stored("paper-abstract-v1"))
  }

  test("the queue refuses to start when the port dimension differs from the indexes") {
    val env = new EmbeddingEnv()
    val port = new FakeEmbeddingPort(dimensions = 1024)
    val s = env.run(port)
    assert(s.status == Refused && port.calls == 0)
    assert(s.refusal.exists(_.contains("the embedding port gives 1024")))
    assert(env.events.collect { case r: LoadEvent.ManifestRefused => r }.size == 1)
    assert(env.objects.objects.isEmpty && env.vectors.putCalls.isEmpty)
  }

  test("refused rows are recorded with their reason; input text never reaches ledger or summary") {
    val env = new EmbeddingEnv()
    env.texts.refuse = Set(B)
    env.texts.inputMarker = "PRIVATE-INPUT-MARKER "
    val port = new FakeEmbeddingPort
    port.failInputs =
      Map(A -> StorageError.Permanent("InvokeModel", "HTTP 400 ValidationException"))
    val s = env.run(port)
    val reasons = env.rejected.map(_.reason).toSet
    assert(reasons == Set(RejectReason.InvalidRecord, RejectReason.EmbeddingFailed))
    assert(s.rejects.map(_.reason).toSet == Set("INVALID_RECORD", "EMBEDDING_FAILED"))
    assert(s.rejectsTotal == 2 && counts(s, "researcher-profile-v1").rejected == 2)
    assert(!s.toJson.contains("PRIVATE-INPUT-MARKER"))
    assert(!env.events.mkString("\n").contains("PRIVATE-INPUT-MARKER"))
  }

  test("a query result resolves to its authoritative text through the ordinary S3 pointer") {
    val env = new EmbeddingEnv()
    env.run(new FakeEmbeddingPort)
    val timed = new TimedVectorQuery(
      new BoundedVectorQuery(env.vectors, env.settings.s3vectors, TestSupport.buckets.curated),
      env.ticker,
      maxSamples = 10
    )
    val text = env.texts
      .prepare(
        env.texts.rows.find(_.subjectId == A).get
      )
      .toOption
      .get
      .head
    val probe = embed(text.embeddingInput)
    val hits = timed.query("researcher-profile-v1", probe, 2, None).toOption.get
    assert(hits.head.subjectId == A)
    val ref = hits.head.text
    val body = env.objects.bodyOf(ObjectLocation(ref.bucket, ref.key)).get
    assert(new String(body, StandardCharsets.UTF_8) == text.text)
    assert("sha256:" + Sha256.hex(body) == ref.sha256)
    assert(ref.key.contains("/semantic-context/researcher-profile-v1/"))
    assert(timed.samples.size == 1 && timed.samples.head.outcome == "OK")
    assert(timed.samples.head.hits == 2 && timed.latency.count == 1)
  }
}
