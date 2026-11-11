package scholarchain.storage.loaders

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{LoadManifest, LoadTarget, Sha256}
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.VectorFixtures._
import scholarchain.storage.items.ItemWriteOutcome
import scholarchain.storage.ports._
import scholarchain.storage.vectors.{VectorMetadataSchema, VectorOutcome}

/** The S3 Vectors manifest loader against in-process fakes (S3, S3 Vectors, DynamoDB). */
class S3VectorsManifestLoaderSpec extends AnyFunSuite {

  final private class Env(
      val built: VectorRun = vectorRun(),
      overrides: String = "",
      createIndexes: Boolean = true
  ) {
    val vectorEnv = new VectorEnv(overrides, createIndexes)
    val dynamo = new DynamoEnv(overrides)
    val provider = new TestProvider
    val rows: InMemoryRowSource = built.rowSource()
    val directory: InMemoryRunDirectory = built.directory()
    val loader = new S3VectorsManifestLoader(
      vectorEnv.writer,
      vectorEnv.vectors,
      rows,
      provider,
      dynamo.registry,
      vectorEnv.settings,
      vectorEnv.ledger
    )
    def load(): VectorLoadReport = loader.load(directory)
    def events: Vector[LoadEvent] = vectorEnv.ledger.events.toVector
    def finished: LoadEvent.Finished = events.collect { case f: LoadEvent.Finished => f }.last
  }

  test("every summary row is routed by kind to its index with identity from the export") {
    val env = new Env
    val r = env.load()
    assert(r.status == StagingStatus.Complete, (r.rowRejects, r.written.rejected, r.refusal))
    assert(r.written.stored == 4)
    val profiles = env.vectorEnv.stored("researcher-profile-v1").values.toVector
    assert(
      profiles.map(_.metadata(VectorMetadataSchema.SubjectId)).toSet ==
        Set(MetadataValue.Str(A), MetadataValue.Str(B))
    )
    assert(env.vectorEnv.stored("collaboration-community-v1").size == 1)
    assert(env.vectorEnv.stored("paper-abstract-v1").size == 1)
    assert(env.vectorEnv.stored("collaboration-path-v1").isEmpty)
    val a = profiles.find(_.metadata(VectorMetadataSchema.SubjectId) == MetadataValue.Str(A)).get
    assert(
      a.metadata(VectorMetadataSchema.SourceKey) ==
        MetadataValue.Str(Sha256.contentHash(s"$SummaryVersion|RESEARCHER_PROFILE|2001-2002|$A"))
    )
    assert(a.metadata(VectorMetadataSchema.WindowStart) == MetadataValue.Num(2001))
    assert(a.metadata(VectorMetadataSchema.ResearcherIds) == MetadataValue.StrList(Vector(A)))
    // The provider received the structured facts, not text chosen by storage.
    assert(env.provider.rows.exists(_.content.isInstanceOf[CellValue.Items]))
    assert(
      env.dynamo.registry
        .get(r.runId.get, LoadTarget.S3Vectors, "semantic-summaries")
        .exists(_.isDefined)
    )
    assert(
      env.finished == LoadEvent.Finished(
        r.runId.get,
        "s3-vectors",
        "memory:run",
        4,
        0,
        0,
        complete = true
      )
    )
  }

  test("a second load of the same run is unchanged and sends no PutVectors") {
    val env = new Env
    assert(env.load().status == StagingStatus.Complete)
    val puts = env.vectorEnv.vectors.putCalls.size
    val again = env.load()
    assert(again.status == StagingStatus.Complete, again.written.rejected)
    assert(again.written.unchanged == 4 && again.written.stored == 0)
    assert(env.vectorEnv.vectors.putCalls.size == puts)
    assert(again.registrations.forall(_.isInstanceOf[ItemWriteOutcome.Unchanged]))
  }

  test("re-embedding with another model version under existing keys is refused, not replaced") {
    val env = new Env
    env.load()
    env.provider.model = "test-embedding-model-v2"
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    assert(r.written.rejected.map(_.reason).toSet == Set(RejectReason.ModelVersionConflict))
    assert(r.registrations.isEmpty)
    assert(!env.finished.complete && env.finished.rejected == 4)
  }

  test("rows with missing identity fields, an unrouted kind, or a provider refusal are rejected") {
    val rs = rows()
    val bad = rs.updated(
      ("semantic-summaries", "2001-2002"),
      Vector(
        GraphFixtures.set(
          summaryRow("RESEARCHER_PROFILE", A, "2001-2002", "x"),
          "subjectId" -> CellValue.Null
        ),
        summaryRow("UNKNOWN_KIND", "s", "2001-2002", "x")
      )
    )
    val env = new Env(vectorRun(bad))
    env.provider.refuse = Set(B)
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    assert(
      r.rowRejects.map(_.reason) == Vector(
        RejectReason.InvalidMetadata,
        RejectReason.InvalidRecord,
        RejectReason.InvalidRecord
      )
    )
    assert(r.rowRejects(0).detail.contains("subjectId"))
    assert(r.rowRejects(1).detail.contains("UNKNOWN_KIND"))
    assert(r.rowRejects(2).detail.contains("test refusal"))
    assert(r.written.stored == 1, "the remaining WORK row is still written")
    assert(env.events.collect { case e: LoadEvent.Rejected => e }.size == 3)
  }

  test("duplicate summary rows are refused as duplicate keys") {
    val rs = rows()
    val dup = rs.updated(
      ("semantic-summaries", "2001-2002"),
      rs(("semantic-summaries", "2001-2002")) :+
        rs(("semantic-summaries", "2001-2002")).head
    )
    val env = new Env(vectorRun(dup))
    val r = env.load()
    assert(
      r.written.rejected.map(_.reason) == Vector(
        RejectReason.DuplicateKey,
        RejectReason.DuplicateKey
      )
    )
    assert(r.status == StagingStatus.Incomplete)
  }

  test("a mapping without the configured identity columns is refused as a whole") {
    val env = new Env(vectorRun(metadataColumns = Vector("summaryKind", "window")))
    val r = env.load()
    assert(r.rowRejects.map(_.reason) == Vector(RejectReason.UnsupportedMapping))
    assert(env.vectorEnv.vectors.putCalls.isEmpty && env.rows.reads.isEmpty)
  }

  test("a missing or differently defined index refuses the load before any row is read") {
    val missing = new Env(createIndexes = false)
    val r = missing.load()
    assert(r.status == StagingStatus.Refused)
    assert(r.refusal.exists(_.contains("does not exist (it is provisioned by Terraform)")))
    assert(
      missing.rows.reads.isEmpty && missing.vectorEnv.vectors.indexes.isEmpty,
      "the loader never creates indexes"
    )
    val other = new Env
    val name = "test-paper-abstract-v1"
    other.vectorEnv.vectors.indexes(name) =
      other.vectorEnv.vectors.indexes(name).copy(dimension = 8)
    val r2 = other.load()
    assert(r2.status == StagingStatus.Refused && r2.refusal.exists(_.contains(name)))
    assert(other.events.exists(_.isInstanceOf[LoadEvent.ManifestRefused]))
  }

  test("a tampered export file or a row-count mismatch is rejected") {
    val built = vectorRun()
    val env = new Env(built)
    val path = built.files.keys.toVector.sorted.head
    env.directory.files(path) = TestSupport.utf8("tampered")
    val r = env.load()
    assert(r.rowRejects.map(_.reason) == Vector(RejectReason.LengthMismatch))
    val fewer = new Env(
      built.copy(rows = built.rows.updated(("semantic-summaries", "2003-2004"), Vector.empty))
    )
    val r2 = fewer.load()
    assert(r2.rowRejects.exists(_.detail.contains("read 0 rows, the manifest declares 2")))
  }

  test("a manifest of another target or a run-manifest disagreement is refused") {
    val built = vectorRun()
    val env = new Env(built)
    env.directory.files(built.manifest.runManifest) = TestSupport.utf8(
      scholarchain.core.Wire.encode(
        SparkRunFixture.build().runManifest.copy(codeVersion = "other")
      ) + "\n"
    )
    val refused = env.load()
    assert(refused.status == StagingStatus.Refused)
    assert(refused.refusal.exists(_.startsWith(built.manifest.runManifest)), refused.refusal)
    assert(env.vectorEnv.vectors.putCalls.isEmpty && env.rows.reads.isEmpty)
    val otherTarget = new Env(built)
    otherTarget.directory.files(LoadManifest.relativePath(LoadTarget.S3Vectors)) = TestSupport.utf8(
      upickle.default.write[LoadManifest](SparkRunFixture.build().manifest, indent = 2)
    )
    assert(otherTarget.load().refusal.exists(_.contains("target is 's3', expected 's3-vectors'")))
    val wrongWindow =
      new Env(overrides = "scholarchain.storage-loader.s3vectors.windows = [\"1999-2000\"]")
    assert(wrongWindow.load().refusal.exists(_.contains("not in the manifest")))
  }

  test("only the outcomes the writer reports are counted as stored") {
    val env = new Env
    env.vectorEnv.vectors.failPuts
      .enqueue(StorageError.Permanent("PutVectors", "HTTP 400 ValidationException"))
    val r = env.load()
    val failed = r.written.outcomes.collect { case o: VectorOutcome.Rejected => o }
    assert(failed.nonEmpty && failed.forall(_.reason == RejectReason.StoreFailure))
    assert(r.status == StagingStatus.Incomplete && r.registrations.isEmpty)
  }
}
