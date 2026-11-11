package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{ChunkId, Sha256, TimeWindow}
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.VectorFixtures._
import scholarchain.storage.ports._

class VectorWriterSpec extends AnyFunSuite {

  private def onlyReject(r: VectorWriteReport): VectorOutcome.Rejected = {
    assert(r.rejected.size == 1, r.outcomes)
    r.rejected.head
  }

  test("text goes to the semantic-context zone; the vector carries only its key and hash") {
    val env = new VectorEnv
    val longText = "Researcher A " + ("works on graph mining with B. " * 40)
    val r = env.write(doc(text = longText))
    val stored = r.outcomes.collect { case s: VectorOutcome.Stored => s }
    assert(stored.size == 1, r.outcomes)
    val s = stored.head
    // The text object: create-only, content-addressed, in the curated bucket's semantic-context zone.
    val sha = "sha256:" + Sha256.hex(longText.getBytes(StandardCharsets.UTF_8))
    assert(s.text.bucket == TestSupport.buckets.curated)
    assert(
      s.text.key == s"scholarchain/test/semantic-context/researcher-profile-v1/snapshot=${SparkRunFixture.Snapshot}" +
        s"/schema=$TextFormat/run=${SparkRunFixture.RunIdValue.stripPrefix("run:").replace(':', '-')}" +
        s"/sha256-${sha.stripPrefix("sha256:")}.txt"
    )
    assert(new String(env.objects.objects(s.text).body, StandardCharsets.UTF_8) == longText)
    // The vector: no metadata value contains the text, and the reference resolves to it.
    val v = env.stored("researcher-profile-v1")(s.key)
    val values = v.metadata.values.flatMap {
      case MetadataValue.Str(x)      => Vector(x)
      case MetadataValue.StrList(xs) => xs
      case _                         => Vector.empty
    }
    assert(values.forall(x => !longText.contains(x) || x.length < 40))
    assert(!values.exists(_.contains("graph mining")))
    assert(v.metadata(VectorMetadataSchema.TextKey) == MetadataValue.Str(s.text.key))
    assert(v.metadata(VectorMetadataSchema.TextSha256) == MetadataValue.Str(sha))
    assert(v.metadata(VectorMetadataSchema.ModelVersion) == MetadataValue.Str(Model))
    assert(
      v.metadata(VectorMetadataSchema.RunIdKey) == MetadataValue.Str(SparkRunFixture.RunIdValue)
    )
    assert(VectorKeys.isWellFormed(s.key))
    assert(env.ledger.events.exists {
      case LoadEvent.Stored(_, "s3-vectors", subject, h, n) =>
        subject == s"test-researcher-profile-v1/${s.key}" && h == sha && n == longText.length
      case _ => false
    })
  }

  test("reloading unchanged text with the same model version writes nothing") {
    val env = new VectorEnv
    val docs = Vector(doc(), doc(subject = B, text = "Researcher B profile"))
    assert(env.writer.write(context, docs).stored == 2)
    val puts = env.vectors.putCalls.size
    val objects = env.objects.objects.size
    val again = env.writer.write(context, docs)
    assert(again.unchanged == 2 && again.stored == 0 && again.rejected.isEmpty, again.outcomes)
    assert(env.vectors.putCalls.size == puts, "no PutVectors call on an unchanged reload")
    assert(env.objects.objects.size == objects)
    assert(env.ledger.events.count(_.isInstanceOf[LoadEvent.Unchanged]) == 2)
  }

  test("changed text under an existing key is refused and the stored vector is kept") {
    val env = new VectorEnv
    env.write(doc())
    val before = env.stored("researcher-profile-v1")
    val r = env.write(doc(text = "A different profile of A"))
    val rej = onlyReject(r)
    assert(rej.reason == RejectReason.KeyConflict, rej)
    assert(rej.detail.contains("the stored vector is kept"))
    assert(env.stored("researcher-profile-v1") == before)
    assert(env.vectors.putCalls.size == 1)
  }

  test("the same text under a different model version is refused as a model conflict") {
    val env = new VectorEnv
    env.write(doc())
    val rej = onlyReject(env.write(doc(model = "test-embedding-model-v2")))
    assert(rej.reason == RejectReason.ModelVersionConflict)
    assert(
      env.stored("researcher-profile-v1").values.head.metadata(VectorMetadataSchema.ModelVersion) ==
        MetadataValue.Str(Model)
    )
  }

  test("a stored vector with missing or malformed metadata is a key conflict, never overwritten") {
    val env = new VectorEnv
    val r = env.write(doc())
    val key = r.outcomes.collect { case s: VectorOutcome.Stored => s.key }.head
    val name = "test-researcher-profile-v1"
    val original = env.vectors.vectors(name)(key)
    env.vectors.vectors(name)(key) =
      original.copy(metadata = original.metadata - VectorMetadataSchema.TextSha256)
    val rej = onlyReject(env.write(doc()))
    assert(rej.reason == RejectReason.KeyConflict)
    assert(rej.detail.contains("textSha256: missing"))
  }

  test("documents that derive the same key are all refused before anything is sent") {
    val env = new VectorEnv
    val r = env.write(doc(), doc(text = "another rendering of the same source"), doc(subject = B))
    assert(r.rejected.map(_.reason) == Vector(RejectReason.DuplicateKey, RejectReason.DuplicateKey))
    assert(r.stored == 1)
    assert(env.vectors.putCalls.map(_._2.size) == Vector(1))
    assert(env.rejected.count(_.reason == RejectReason.DuplicateKey) == 2)
  }

  test("a dimension mismatch, a non-finite component, and a zero cosine vector are refused") {
    val env = new VectorEnv
    val r = env.write(
      doc(embedding = Some(Vector(1f, 2f, 3f))),
      doc(subject = B, embedding = Some(Vector(1f, Float.NaN, 0f, 1f))),
      doc(subject = GraphFixtures.C, embedding = Some(Vector(1f, Float.PositiveInfinity, 0f, 1f))),
      doc(subject = GraphFixtures.D, embedding = Some(Vector(0f, 0f, 0f, 0f)))
    )
    assert(
      r.rejected.map(_.reason) == Vector(
        RejectReason.DimensionMismatch,
        RejectReason.InvalidVector,
        RejectReason.InvalidVector,
        RejectReason.InvalidVector
      )
    )
    assert(
      r.rejected.head.detail
        .contains("3 components, index test-researcher-profile-v1 has dimension 4")
    )
    assert(env.vectors.putCalls.isEmpty)
  }

  test("missing and malformed metadata values are refused") {
    val env = new VectorEnv
    val r = env.write(
      doc(attrs = attributes().copy(sources = Vector.empty)),
      doc(subject = B, attrs = attributes(Vector("not-a-researcher-id"))),
      doc(subject = GraphFixtures.C, attrs = attributes().copy(sources = Vector("NOT_A_SOURCE"))),
      doc(subject = "  "),
      doc(subject = GraphFixtures.D, model = ""),
      doc(subject = GraphFixtures.D, documentType = "COMMUNITY"),
      doc(subject = GraphFixtures.D, attrs = attributes().copy(topicIds = Vector("topic:bad")))
    )
    assert(r.stored == 0)
    val reasons = r.rejected.map(_.reason)
    assert(reasons.count(_ == RejectReason.InvalidMetadata) == 6, r.rejected)
    assert(reasons.contains(RejectReason.InvalidKey), "a blank subject cannot form a key")
    assert(r.rejected(0).detail.contains("sources: empty list"))
    assert(r.rejected(1).detail.contains("researcherIds: malformed value 'not-a-researcher-id'"))
    assert(r.rejected(5).detail.contains("not one of researcher-profile-v1's"))
  }

  test("metadata over the configured budget is refused, not truncated") {
    val many =
      (1 to 8).map(i => s"community-with-a-long-identifier-number-$i-" + ("x" * 60)).toVector
    val env = new VectorEnv
    val r = env.write(doc(attrs = attributes().copy(communityIds = many)))
    val rej = onlyReject(r)
    assert(rej.reason == RejectReason.TooLarge)
    assert(rej.detail.contains("above max-filterable-metadata-bytes 1024"))
    assert(env.vectors.putCalls.isEmpty && env.objects.objects.isEmpty)
    val tooManyValues = (1 to 9).map(i => s"c$i").toVector
    val r2 = env.write(doc(attrs = attributes().copy(communityIds = tooManyValues)))
    assert(onlyReject(r2).detail.contains("above max-list-values 8"))
    val small = new VectorEnv("scholarchain.storage-loader.s3vectors.max-text-bytes = 10")
    assert(onlyReject(small.write(doc())).reason == RejectReason.TooLarge)
  }

  test("writes are batched by the configured batch size, per index") {
    val env = new VectorEnv
    val subjects = Vector(A, B, GraphFixtures.C, GraphFixtures.D, GraphFixtures.A)
    val docs = subjects.zipWithIndex.map { case (s, i) =>
      doc(subject = s, window = TimeWindow(2001 + i, 2002 + i), text = s"profile $i")
    } :+ doc(
      subject = "community-7",
      index = "collaboration-community-v1",
      documentType = "COMMUNITY",
      text = "c7"
    )
    val r = env.writer.write(context, docs)
    assert(r.stored == 6, r.outcomes)
    assert(
      env.vectors.putCalls.map(c => (c._1, c._2.size)) == Vector(
        ("test-collaboration-community-v1", 1),
        ("test-researcher-profile-v1", 2),
        ("test-researcher-profile-v1", 2),
        ("test-researcher-profile-v1", 1)
      )
    )
  }

  test("a transient PutVectors failure is retried and then succeeds within the bounded budget") {
    val env = new VectorEnv
    env.vectors.failPuts.enqueue(
      StorageError.Transient("PutVectors", "HTTP 429 TooManyRequestsException")
    )
    val r = env.write(doc())
    assert(r.stored == 1, r.outcomes)
    assert(env.vectors.putCalls.size == 2)
    assert(env.retried.map(e => (e.operation, e.attempt)) == Vector(("PutVectors", 1)))
    assert(env.sleeper.delays == Vector(100L))
  }

  test("a transient failure that persists for every attempt rejects the batch after max-attempts") {
    val env = new VectorEnv
    (1 to 5).foreach(_ =>
      env.vectors.failPuts.enqueue(
        StorageError.Transient("PutVectors", "HTTP 503 ServiceUnavailable")
      )
    )
    val r = env.write(doc(), doc(subject = B, text = "B"))
    assert(r.rejected.map(_.reason) == Vector(RejectReason.StoreFailure, RejectReason.StoreFailure))
    assert(r.rejected.head.detail.contains("gave up after 3 attempts"))
    assert(env.vectors.putCalls.size == 3, "max-attempts = 3 bounds the calls")
    assert(env.retried.size == 2)
    // The text objects were written first; a rerun after the outage stores the vectors.
    env.vectors.failPuts.clear()
    val again = env.write(doc(), doc(subject = B, text = "B"))
    assert(again.stored == 2, again.outcomes)
  }

  test("a permanent PutVectors failure is not retried") {
    val env = new VectorEnv
    env.vectors.failPuts.enqueue(
      StorageError.Permanent("PutVectors", "HTTP 400 ValidationException")
    )
    val r = env.write(doc())
    assert(onlyReject(r).reason == RejectReason.StoreFailure)
    assert(env.vectors.putCalls.size == 1 && env.retried.isEmpty)
  }

  test("chunks of one source get distinct keys from their chunk IDs") {
    val env = new VectorEnv
    def chunk(i: Int, text: String) =
      ChunkId.of(A, SummaryVersion, "WORK", i, Sha256.contentHash(text)).toOption
    val texts = Vector("first part of the abstract", "second part of the abstract")
    val docs = texts.zipWithIndex.map { case (t, i) =>
      doc(index = "paper-abstract-v1", documentType = "WORK", text = t, chunkId = chunk(i, t))
    }
    val r = env.writer.write(context, docs)
    assert(r.stored == 2, r.outcomes)
    assert(
      env
        .stored("paper-abstract-v1")
        .values
        .map(_.metadata.get(VectorMetadataSchema.ChunkId))
        .toSet ==
        docs.map(_.chunkId.map(MetadataValue.Str(_))).toSet
    )
  }

  test("a document for an unknown index is refused") {
    val env = new VectorEnv
    assert(onlyReject(env.write(doc(index = "nope-v1"))).reason == RejectReason.InvalidRecord)
  }
}
