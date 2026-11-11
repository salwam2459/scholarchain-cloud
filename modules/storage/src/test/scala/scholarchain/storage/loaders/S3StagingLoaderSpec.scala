package scholarchain.storage.loaders

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes._
import scholarchain.storage.objects.{ObjectLayout, ObjectMetadata, S3Zone, VersionedKey}
import scholarchain.storage.ports._

class S3StagingLoaderSpec extends AnyFunSuite {
  import TestSupport.{sha, utf8}

  private val settings = TestSupport.settings()
  private val fixture = SparkRunFixture.build()
  private val runHex = SparkRunFixture.RunIdValue.stripPrefix("run:v1:")
  private val graphPrefix =
    s"scholarchain/test/graph/spark.collaboration-pipeline/snapshot=synthetic-2026-11-01/schema=spark-load-manifest-v1/run=v1-$runHex/"
  private val manifestKey =
    s"scholarchain/test/reports/storage.s3-staging/snapshot=synthetic-2026-11-01/schema=s3-staging-manifest-v1/run=v1-$runHex/staging-manifest.json"

  final private class Env {
    val store = new InMemoryObjectStore
    val ledger = new InMemoryLedger
    val sleeper = new RecordingSleeper
    val loader = new S3StagingLoader(
      store,
      TestSupport.buckets,
      settings,
      ledger,
      TestSupport.retrier(settings.retry, sleeper)
    )
  }

  private val tableFiles = fixture.files.keys.toVector.sorted
  private val descriptors =
    Vector(
      "_reports/load-manifests/s3.json",
      "_reports/run-manifest.json",
      "_reports/reproduction-manifest.json"
    )

  test(
    "a valid Spark run is staged under versioned graph-zone keys with provenance, then a staging manifest"
  ) {
    val env = new Env
    val report = env.loader.stage(fixture.directory())
    assert(report.status == StagingStatus.Complete, report)
    assert(report.runId.contains(SparkRunFixture.RunIdValue))
    val expectedKeys = (tableFiles ++ descriptors).map(graphPrefix + _).sorted
    assert(report.stored.map(_.location.key).sorted == expectedKeys)
    assert(report.stored.forall(_.location.bucket == "test-curated-bucket"))

    tableFiles.foreach { p =>
      val loc = ObjectLocation("test-curated-bucket", graphPrefix + p)
      assert(env.store.bodyOf(loc).get.sameElements(fixture.files(p)))
      val meta = ObjectMetadata.decode(env.store.objects(loc).metadata).toOption.get
      assert(meta.sha256 == sha(fixture.files(p)))
      val prov = meta.provenance
      assert(prov.sourceDataset == SourceType.ScholarChain)
      assert(prov.sourceRecordId == SparkRunFixture.UpstreamRunId)
      assert(prov.sourceRef == p)
      assert(prov.snapshot == SparkRunFixture.Snapshot)
      assert(prov.runId == SparkRunFixture.RunIdValue)
      assert(prov.producer == SparkRunFixture.Stage)
      assert(prov.schemaVersion == "spark-load-manifest-v1")
      assert(prov.policyVersion.contains("er-v1+identity-v1"))
    }

    val manifestLoc = ObjectLocation("test-curated-bucket", manifestKey)
    val staged = upickle.default.read[S3StagingManifest](
      new String(env.store.bodyOf(manifestLoc).get, "UTF-8")
    )
    assert(staged.schemaVersion == S3StagingManifest.SchemaVersion)
    assert(staged.layoutVersion == ObjectLayout.LayoutVersion)
    assert(staged.runId == SparkRunFixture.RunIdValue)
    assert(staged.provenance == fixture.runManifest.provenance)
    assert(staged.objects.map(_.key) == expectedKeys)
    assert(
      staged.objects.filter(_.table.isDefined).map(o => o.sourceRef -> o.sha256).toMap ==
        fixture.files.map { case (p, b) => p -> sha(b) }
    )
    staged.objects.foreach { o =>
      assert(
        o.table == SparkRunFixture.Tables.map(_._1).find(t => o.sourceRef.startsWith(t + "/")),
        o
      )
      assert(o.zone == "graph")
    }

    val ledger = env.ledger.events
    assert(ledger.count(_.isInstanceOf[LoadEvent.Stored]) == expectedKeys.size + 1)
    assert(
      ledger.last == LoadEvent.Finished(
        SparkRunFixture.RunIdValue,
        "s3",
        "memory:run",
        expectedKeys.size,
        0,
        0,
        complete = true
      )
    )
  }

  test("reloading the same run is idempotent: everything Unchanged and no write calls") {
    val env = new Env
    assert(env.loader.stage(fixture.directory()).status == StagingStatus.Complete)
    val writes = Vector(
      "PutObject",
      "CreateMultipartUpload",
      "UploadPart",
      "CompleteMultipartUpload"
    ).map(env.store.count).sum
    val objectsBefore = env.store.objects.map { case (k, v) => k -> v.body.toVector }.toMap
    val again = env.loader.stage(fixture.directory())
    assert(again.status == StagingStatus.Complete)
    assert(again.stored.isEmpty)
    assert(again.unchanged.size == tableFiles.size + descriptors.size)
    assert(
      again.stagingManifest.exists(
        _.isInstanceOf[scholarchain.storage.objects.WriteOutcome.Unchanged]
      )
    )
    assert(
      Vector("PutObject", "CreateMultipartUpload", "UploadPart", "CompleteMultipartUpload")
        .map(env.store.count)
        .sum == writes
    )
    assert(env.store.objects.map { case (k, v) => k -> v.body.toVector }.toMap == objectsBefore)
  }

  test(
    "a table file whose bytes differ from the Spark ExportFile.sha256 is rejected; no staging manifest"
  ) {
    val env = new Env
    val dir = fixture.directory()
    val victim = tableFiles.head
    val original = dir.files(victim)
    dir.files(victim) =
      original.map(b => if (b == 'a'.toByte) 'A'.toByte else b) // same length, different hash
    val report = env.loader.stage(dir)
    assert(report.status == StagingStatus.Incomplete)
    assert(
      report.rejected.map(r => (r.location.key, r.reason)) == Vector(
        (graphPrefix + victim, RejectReason.HashMismatch)
      )
    )
    assert(!env.store.objects.contains(ObjectLocation("test-curated-bucket", graphPrefix + victim)))
    assert(report.stagingManifest.isEmpty)
    assert(!env.store.objects.contains(ObjectLocation("test-curated-bucket", manifestKey)))
    assert(env.ledger.events.collect { case r: LoadEvent.Rejected =>
      r.reason
    } == Seq(RejectReason.HashMismatch))
    assert(env.ledger.events.last.asInstanceOf[LoadEvent.Finished].complete == false)

    // A rerun with the correct bytes completes without rewriting what was already stored.
    dir.files(victim) = original
    def creates = env.store.count("PutObject") + env.store.count("CompleteMultipartUpload")
    val createsBefore = creates
    val objectsBefore = env.store.objects.size
    val rerun = env.loader.stage(dir)
    assert(rerun.status == StagingStatus.Complete)
    assert(rerun.stored.map(_.location.key) == Vector(graphPrefix + victim))
    // Exactly two creations: the repaired file and the staging manifest.
    assert(creates == createsBefore + 2)
    assert(env.store.objects.size == objectsBefore + 2)
    assert(env.store.objects.contains(ObjectLocation("test-curated-bucket", manifestKey)))
  }

  test("a run whose content changed under the same run ID is rejected as a key conflict") {
    val env = new Env
    assert(env.loader.stage(fixture.directory()).status == StagingStatus.Complete)
    // Same run ID, a table file with new content and a correspondingly updated manifest.
    val changedBody = utf8("authored rows 2001-2002 changed")
    val m = fixture.manifest
    val t = m.objects.head.table
    val path = t.files.head.path
    val files = t.files.updated(0, ExportFile(path, changedBody.length.toLong, sha(changedBody)))
    val table = t.copy(
      files = files,
      bytes = files.map(_.bytes).sum,
      checksum = ExportTable.checksumOf(files)
    )
    val changed = fixture.copy(
      files = fixture.files.updated(path, changedBody),
      manifest = m.copy(objects = m.objects.updated(0, S3ObjectMapping(table)))
    )
    val report = env.loader.stage(changed.directory())
    assert(report.status == StagingStatus.Incomplete)
    assert(report.rejected.map(_.reason).toSet == Set(RejectReason.KeyConflict))
    assert(
      report.rejected.map(_.location.key).toSet == Set(
        graphPrefix + path,
        graphPrefix + "_reports/load-manifests/s3.json"
      )
    )
    assert(
      env.store
        .bodyOf(ObjectLocation("test-curated-bucket", graphPrefix + path))
        .get
        .sameElements(fixture.files(path))
    )
  }

  test("a load manifest that fails core validation is refused and nothing is written") {
    val env = new Env
    val m = fixture.manifest
    val t = m.objects.head.table
    val broken = fixture.copy(manifest =
      m.copy(objects = m.objects.updated(0, S3ObjectMapping(t.copy(fileCount = t.fileCount + 1))))
    )
    val report = env.loader.stage(broken.directory())
    assert(report.status == StagingStatus.Refused)
    assert(report.refusal.exists(_.contains("fileCount")))
    assert(env.store.calls.isEmpty)
    env.ledger.events.toList match {
      case List(LoadEvent.ManifestRefused(_, "s3", subject, errors)) =>
        assert(subject.endsWith("_reports/load-manifests/s3.json") && errors.nonEmpty)
      case other => fail(s"unexpected ledger $other")
    }
  }

  test("a malformed, missing, or wrong-target load manifest is refused") {
    val malformed = fixture.directory()
    malformed.files("_reports/load-manifests/s3.json") =
      utf8("{\"schemaVersion\": \"spark-load-manifest-v1\",")
    val missing = fixture.directory()
    missing.files.remove("_reports/load-manifests/s3.json")
    val wrongTarget = fixture.directory()
    val text = new String(wrongTarget.files("_reports/load-manifests/s3.json"), "UTF-8")
    wrongTarget.files("_reports/load-manifests/s3.json") =
      utf8(text.replace("\"target\": \"s3\"", "\"target\": \"dynamodb\""))
    Vector(malformed, missing, wrongTarget).foreach { dir =>
      val env = new Env
      val report = env.loader.stage(dir)
      assert(report.status == StagingStatus.Refused, report)
      assert(env.store.calls.isEmpty)
    }
  }

  test("a run manifest that fails validation or disagrees with the load manifest is refused") {
    val invalid = fixture.copy(runManifest = fixture.runManifest.copy(attemptNonce = "not-hex"))
    val otherSnapshot = fixture.copy(runManifest =
      fixture.runManifest.copy(provenance =
        fixture.runManifest.provenance.copy(snapshot = "synthetic-2026-12-01")
      )
    )
    val otherStage = fixture.copy(manifest = fixture.manifest.copy(stage = "spark.other"))
    Vector(invalid -> "attemptNonce", otherSnapshot -> "snapshot", otherStage -> "stage").foreach {
      case (b, field) =>
        val env = new Env
        val report = env.loader.stage(b.directory())
        assert(report.status == StagingStatus.Refused, field)
        assert(report.refusal.exists(_.contains(field)), report.refusal)
        assert(env.store.calls.isEmpty)
    }
  }

  test("a declared file that is missing from the run directory is rejected, others still stage") {
    val env = new Env
    val dir = fixture.directory()
    dir.files.remove(tableFiles.last)
    val report = env.loader.stage(dir)
    assert(report.status == StagingStatus.Incomplete)
    assert(report.rejected.map(_.reason) == Vector(RejectReason.SourceMissing))
    assert(report.stored.size == tableFiles.size - 1 + descriptors.size)
  }

  test("transient store failures are retried within the bound and recorded in the ledger") {
    val env = new Env
    env.store.failNext("HeadObject", StorageError.Transient("HeadObject", "503"), times = 2)
    val report = env.loader.stage(fixture.directory())
    assert(report.status == StagingStatus.Complete)
    val retried = env.ledger.events.collect { case r: LoadEvent.Retried => r }
    assert(
      retried.map(r => (r.operation, r.attempt, r.delayMillis)) == Seq(
        ("HeadObject", 1, 100L),
        ("HeadObject", 2, 200L)
      )
    )
    assert(env.sleeper.delays == Seq(100L, 200L))
  }

  test("a ledger that cannot record makes the load Incomplete even when every object stored") {
    val env = new Env
    env.ledger.failWith = Some(StorageError.Transient("PutItem", "throttled"))
    val report = env.loader.stage(fixture.directory())
    assert(report.status == StagingStatus.Incomplete)
    assert(report.ledgerErrors.nonEmpty && report.rejected.isEmpty)
  }

  test("an oversized descriptor is refused without being read into memory") {
    val tiny = TestSupport.settings("scholarchain.storage-loader.s3.max-manifest-bytes = 10")
    val env = new Env
    val loader = new S3StagingLoader(
      env.store,
      TestSupport.buckets,
      tiny,
      env.ledger,
      TestSupport.retrier(tiny.retry)
    )
    val report = loader.stage(fixture.directory())
    assert(report.status == StagingStatus.Refused)
    assert(report.refusal.exists(_.contains("max-manifest-bytes")))
  }

  test("the staging key matches the layout for the reports zone") {
    val k = VersionedKey(
      S3Zone.Reports,
      S3StagingManifest.Product,
      SparkRunFixture.Snapshot,
      S3StagingManifest.SchemaVersion,
      SparkRunFixture.RunIdValue,
      S3StagingManifest.FileName
    )
    assert(ObjectLayout.key("scholarchain/test", k, 1024) == Right(manifestKey))
  }
}
