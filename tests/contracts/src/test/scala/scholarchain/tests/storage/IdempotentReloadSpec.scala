package scholarchain.tests.storage

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.items.ItemWriteOutcome
import scholarchain.storage.loaders.{LoadPartResult, StagingStatus}
import scholarchain.storage.objects.WriteOutcome
import scholarchain.storage.ports.*
import scholarchain.storage.vectors.{VectorDocument, VectorLoadContext, VectorOutcome}
import scholarchain.tests.storage.StorageKit.*

/**
 * Category 2, idempotent reload per store (Phase 7 "Required tests": idempotent reload; Gate:
 * "Loaders are idempotent").
 *
 * Requirements covered:
 *   - R-IDEM-S3: a second staging of the same run writes nothing (no PUT, no multipart), every
 *     outcome is Unchanged, and the store holds the same objects byte for byte.
 *   - R-IDEM-DDB: a second DynamoDB manifest load creates nothing; every registration is Unchanged
 *     and the tables are identical.
 *   - R-IDEM-NEP: a second Neptune load stages nothing new, starts no bulk-load job (completion
 *     markers), and registers nothing new; node and edge IDs are the same.
 *   - R-IDEM-VEC: a second vector load sends no PutVectors, rewrites no text object, and reports
 *     every vector Unchanged; a direct second VectorWriter call is also a no-op.
 *   - R-IDEM-DUP: no reload leaves a duplicate (one object per key, one item per key, one vector
 *     per key, one CSV row per node or edge ID).
 */
class IdempotentReloadSpec extends AnyFunSuite {

  private def fresh() = new LoaderHarness(SyntheticRun.build())

  test("R-IDEM-S3: restaging the same run writes nothing and reports only Unchanged") {
    val h = fresh()
    val first = h.s3Loader.stage(h.directory)
    assert(first.status == StagingStatus.Complete, first)
    assert(first.stored.nonEmpty && first.unchanged.isEmpty)
    val before = h.snapshot
    val puts = h.objects.count("putIfAbsent") + h.objects.count("createMultipartUpload")
    val mutations = h.objects.mutations
    h.ledger.clear()

    val second = h.s3Loader.stage(h.directory)
    assert(second.status == StagingStatus.Complete, second)
    assert(second.stored.isEmpty && second.rejected.isEmpty)
    assert(second.unchanged.size == first.stored.size)
    assert(second.stagingManifest.exists(_.isInstanceOf[WriteOutcome.Unchanged]))
    assert(h.objects.count("putIfAbsent") + h.objects.count("createMultipartUpload") == puts)
    assert(h.objects.mutations == mutations)
    assert(h.snapshot == before)
    assert(h.ledger.stored.isEmpty && h.ledger.rejected.isEmpty)
    assert(h.ledger.finished.map(f => (f.stored, f.rejected, f.complete)) == Vector((0, 0, true)))
  }

  test(
    "R-IDEM-S3: a run whose files exceed the single-PUT bound reloads idempotently (multipart)"
  ) {
    val big =
      (0 until 60).map(i => SyntheticRun.summaryRow(s"s$i", "COMMUNITY", s"c$i", "f" * 40)).toVector
    val h = new LoaderHarness(
      SyntheticRun.build(SyntheticRun.defaultRows + ("semantic-summaries" -> big))
    )
    val bigFile = h.run.tables("semantic-summaries").files.head
    assert(bigFile.bytes > Settings.s3.singlePutMaxBytes, "fixture must need a multipart upload")
    assert(h.s3Loader.stage(h.directory).status == StagingStatus.Complete)
    val stored = h.objects.objects.collectFirst {
      case (l, s) if l.key.endsWith(bigFile.path) => s.body
    }
    assert(stored.exists(b => sha(b) == bigFile.sha256 && b.length.toLong == bigFile.bytes))
    assert(h.objects.openUploads == 0)
    val creates = h.objects.count("createMultipartUpload")
    val before = h.snapshot
    val again = h.s3Loader.stage(h.directory)
    assert(again.status == StagingStatus.Complete && again.stored.isEmpty)
    assert(h.objects.count("createMultipartUpload") == creates && h.snapshot == before)
  }

  test("R-IDEM-DDB: reloading the DynamoDB manifest creates nothing and leaves identical tables") {
    val h = fresh()
    val first = h.dynamoLoader.load(h.directory)
    assert(first.status == StagingStatus.Complete, first)
    assert(first.created.size == h.run.dynamodb.items.size)
    val before = h.snapshot
    val mutations = h.dy.store.mutations
    h.ledger.clear()
    val second = h.dynamoLoader.load(h.directory)
    assert(second.status == StagingStatus.Complete, second)
    assert(second.created.isEmpty && second.conflicts.isEmpty && second.rejected.isEmpty)
    assert(second.unchanged.size == first.created.size)
    assert(h.dy.store.mutations == mutations)
    assert(h.snapshot == before)
    assert(h.ledger.unchanged.size == first.created.size && h.ledger.stored.isEmpty)
  }

  test("R-IDEM-NEP: reloading the Neptune manifest stages nothing new and starts no job") {
    val h = fresh()
    val first = h.neptuneLoader.load(h.directory)
    assert(first.status == StagingStatus.Complete, first)
    assert(first.nodes == 5 && first.edges == 7, (first.nodes, first.edges))
    assert(h.bulk.requests.size == 2)
    assert(
      h.bulk.requests.map(_.source.split("/").filter(_.nonEmpty).last) == Vector("nodes", "edges")
    )
    val before = h.snapshot
    h.ledger.clear()

    val second = h.neptuneLoader.load(h.directory)
    assert(second.status == StagingStatus.Complete, second)
    assert(second.staged.forall(_.isInstanceOf[WriteOutcome.Unchanged]), second.staged)
    assert(second.parts.forall(_.isInstanceOf[LoadPartResult.AlreadyLoaded]), second.parts)
    assert(h.bulk.requests.size == 2, "a reload must not start a new bulk-load job")
    assert(second.registrations.forall(_.isInstanceOf[ItemWriteOutcome.Unchanged]))
    assert(h.snapshot == before)
    assert(h.ledger.stored.isEmpty)
  }

  test("R-IDEM-NEP: staged CSV holds each node and edge ID exactly once, equal to the Spark IDs") {
    val h = fresh()
    h.neptuneLoader.load(h.directory)
    h.neptuneLoader.load(h.directory)
    val csv = h.objects.objects.toVector.filter(_._1.key.endsWith(".csv"))
    val nodes = csv
      .filter(_._1.key.contains("/nodes/"))
      .flatMap(f =>
        scholarchain.storage.graph.NeptuneCsv.parseNodes(f._2.body).fold(fail(_), identity)
      )
    val edges = csv
      .filter(_._1.key.contains("/edges/"))
      .flatMap(f =>
        scholarchain.storage.graph.NeptuneCsv.parseEdges(f._2.body).fold(fail(_), identity)
      )
    assert(nodes.map(_.id).distinct.size == nodes.size)
    assert(edges.map(_.id).distinct.size == edges.size)
    val sparkIds = (SyntheticRun.researcherRows.map(_.at("researcherId")) ++
      SyntheticRun.workRows.map(_.at("workId"))).collect { case CellValue.Text(t) => t }
    assert(nodes.map(_.id).toSet == sparkIds.toSet)
    assert(edges.forall(e => scholarchain.storage.graph.GraphRecords.edgeIdProblem(e).isEmpty))
  }

  test("R-IDEM-VEC: reloading the vector manifest sends no PutVectors and rewrites no text") {
    val h = fresh()
    val first = h.vectorLoader.load(h.directory)
    assert(first.status == StagingStatus.Complete, first)
    assert(first.written.stored == SyntheticRun.summaryRows.size)
    val puts = h.vectors.count("put")
    val objectPuts = h.objects.count("putIfAbsent")
    val before = h.snapshot
    h.ledger.clear()

    val second = h.vectorLoader.load(h.directory)
    assert(second.status == StagingStatus.Complete, second)
    assert(second.written.stored == 0 && second.written.rejected.isEmpty)
    assert(second.written.unchanged == SyntheticRun.summaryRows.size)
    assert(h.vectors.count("put") == puts)
    assert(h.objects.count("putIfAbsent") == objectPuts)
    assert(h.snapshot == before)
    assert(second.registrations.forall(_.isInstanceOf[ItemWriteOutcome.Unchanged]))
    assert(h.vectors.allStored.map(_.key).distinct.size == h.vectors.allStored.size)
  }

  test("R-IDEM-VEC: a second VectorWriter call with the same documents is a no-op") {
    val h = fresh()
    val ctx = VectorLoadContext(RunIdValue, Snapshot, "adv", SourceType.ScholarChain, None)
    val docs = (0 until 3).toVector.map { i =>
      VectorDocument(
        "researcher-profile-v1",
        "RESEARCHER_PROFILE",
        r(i),
        TW,
        s"summary-$i",
        "semantic-summary-v1",
        "semantic-summaries/window=2001-2002",
        None,
        s"profile text $i",
        "render-v1",
        h.provider.embed(s"profile text $i"),
        "embed-v1",
        FilterAttributes(Vector(r(i)), Vector.empty, Vector.empty, Vector.empty, Vector("DBLP"))
      )
    }
    val w = h.vectorWriter
    val a = w.write(ctx, docs)
    assert(a.stored == 3 && a.rejected.isEmpty)
    val before = h.snapshot
    val b = w.write(ctx, docs)
    assert(b.outcomes.forall(_.isInstanceOf[VectorOutcome.Unchanged]), b.outcomes)
    assert(h.snapshot == before)
    assert(h.vectors.putBatches.map(_._2.size).sum == 3)
  }

  test("R-IDEM-ALL: loading all four targets twice leaves one item per key and no new writes") {
    val h = fresh()
    Vector(
      () => h.s3Loader.stage(h.directory).status,
      () => h.dynamoLoader.load(h.directory).status,
      () => h.neptuneLoader.load(h.directory).status,
      () => h.vectorLoader.load(h.directory).status
    ).foreach(f => assert(f() == StagingStatus.Complete))
    val before = h.snapshot
    val counts =
      (h.objects.mutations, h.dy.store.mutations, h.vectors.count("put"), h.bulk.requests.size)
    assert(h.s3Loader.stage(h.directory).status == StagingStatus.Complete)
    assert(h.dynamoLoader.load(h.directory).status == StagingStatus.Complete)
    assert(h.neptuneLoader.load(h.directory).status == StagingStatus.Complete)
    assert(h.vectorLoader.load(h.directory).status == StagingStatus.Complete)
    assert(h.snapshot == before)
    assert(
      (h.objects.mutations, h.dy.store.mutations, h.vectors.count("put"), h.bulk.requests.size) ==
        counts
    )
    // Registry: one item per (target, table) of this run.
    val keys = h.dy.store.items(h.dy.names.artifactRegistry).map(_.string("artifactKey").get)
    assert(keys.distinct.size == keys.size)
    assert(
      keys.count(_.startsWith("dynamodb#")) == 1 && keys.count(_.startsWith("s3-vectors#")) == 1
    )
  }
}
