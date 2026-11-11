package scholarchain.storage.loaders

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{EdgeType, NodeType}
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.graph.{GraphRecords, NeptuneCsv, PropertyValue}
import scholarchain.storage.items.ItemWriteOutcome
import scholarchain.storage.objects.{VersionedObjectWriter, WriteOutcome}
import scholarchain.storage.ports._

/** The Neptune manifest loader against in-process fakes (object store, Neptune, DynamoDB). */
class NeptuneManifestLoaderSpec extends AnyFunSuite {
  private val Region = "test-region-1"

  final private class Env(built: Built = build(), overrides: String = "") {
    val dynamo = new DynamoEnv(overrides)
    val settings = dynamo.settings
    val store = new InMemoryObjectStore
    val fake = new FakeNeptune(store)
    val ledger = new InMemoryLedger
    val sleeper = new RecordingSleeper
    val rows: InMemoryRowSource = built.rowSource()
    val directory: InMemoryRunDirectory = built.directory()
    val loader = new NeptuneManifestLoader(
      new VersionedObjectWriter(store, dynamo.retrier, settings.s3),
      store,
      TestSupport.buckets,
      fake,
      rows,
      dynamo.registry,
      settings,
      Region,
      dynamo.retrier,
      sleeper,
      ledger
    )
    def load(): GraphLoadReport = loader.load(directory)
    def rejected: Vector[LoadEvent.Rejected] = ledger.events.toVector.collect {
      case r: LoadEvent.Rejected => r
    }
    def finished: LoadEvent.Finished =
      ledger.events.collect { case f: LoadEvent.Finished => f }.last
  }

  private val expectedNodes = Set(A, B, C, D, W1, W2, W3, V1)

  test("a valid run is staged as openCypher CSV and loaded with IDs equal to the export IDs") {
    val env = new Env
    val r = env.load()
    assert(r.status == StagingStatus.Complete, (r.rejects, r.parts, r.refusal))
    assert(env.fake.nodes.keySet == expectedNodes)
    assert(env.fake.nodes(A).nodeType == NodeType.Researcher)
    assert(env.fake.edges.size == 15)
    assert(env.fake.edges.values.forall(e => GraphRecords.edgeIdProblem(e).isEmpty))
    val coauthor = env.fake.edges.values.filter(_.edgeType == EdgeType.CoauthoredWith).toVector
    assert(coauthor.size == 8)
    assert(coauthor.forall(_.properties("evidenceTable") == PropertyValue.Text(SupportTable)))
    // Nodes first, then edges, each from its own staged prefix, with the configured options.
    assert(env.fake.requests.size == 2)
    val Vector(nodes, edges) = env.fake.requests.toVector
    assert(nodes.source.startsWith(s"s3://${TestSupport.buckets.curated}/scholarchain/test/graph/"))
    assert(
      nodes.source.contains(s"/schema=${NeptuneCsv.FormatVersion}/") && nodes.source.endsWith(
        "/nodes/"
      )
    )
    assert(edges.source == nodes.source.stripSuffix("nodes/") + "edges/")
    val o = env.settings.neptune.loader
    assert(
      nodes == BulkLoadRequest(
        nodes.source,
        o.format,
        Region,
        o.loadRoleArn,
        o.mode,
        o.failOnError,
        o.parallelism,
        o.updateSingleCardinalityProperties,
        o.queueRequest,
        userProvidedEdgeIds = true
      )
    )
    // Every used table is registered for the neptune target.
    assert(
      r.registrations.size == 7 && r.registrations.forall(_.isInstanceOf[ItemWriteOutcome.Created])
    )
    assert(env.finished.complete)
    assert(env.store.objects.keys.exists(_.key.endsWith("/load-nodes.json")))
    assert(env.store.objects.keys.exists(_.key.endsWith("/load-edges.json")))
  }

  test(
    "idempotent reload: the same run stages nothing new, starts no job, and duplicates nothing"
  ) {
    val env = new Env
    assert(env.load().status == StagingStatus.Complete)
    val (nodes, edges) = (env.fake.nodes.toMap, env.fake.edges.toMap)
    val puts = env.store.count("PutObject") + env.store.count("CompleteMultipartUpload")
    val r = env.load()
    assert(r.status == StagingStatus.Complete)
    assert(r.staged.nonEmpty && r.staged.forall(_.isInstanceOf[WriteOutcome.Unchanged]))
    assert(r.parts.forall(_.isInstanceOf[LoadPartResult.AlreadyLoaded]))
    assert(env.fake.requests.size == 2)
    assert(env.store.count("PutObject") + env.store.count("CompleteMultipartUpload") == puts)
    assert(env.fake.nodes.toMap == nodes && env.fake.edges.toMap == edges)
    assert(r.registrations.forall(_.isInstanceOf[ItemWriteOutcome.Unchanged]))
  }

  test("a reload after a lost completion marker loads the same IDs again and creates nothing") {
    val env = new Env
    assert(env.load().status == StagingStatus.Complete)
    val (nodes, edges) = (env.fake.nodes.toMap, env.fake.edges.toMap)
    env.store.objects.keys
      .filter(_.key.contains("/load-"))
      .toVector
      .foreach(env.store.objects.remove)
    val r = env.load()
    assert(r.status == StagingStatus.Complete, r.parts)
    assert(env.fake.requests.size == 4)
    assert(env.fake.nodes.toMap == nodes && env.fake.edges.toMap == edges)
  }

  test("violating rows go to the run ledger and are never loaded; valid rows still load") {
    val rows = replace(GraphFixtures.rows(), "coauthor-edges", "2003-2004")(rs =>
      rs.map(r => set(r, "jointPublicationCount" -> CellValue.Integral(2)))
    )
    val env = new Env(build(rows))
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    val ev = env.rejected.filter(_.reason == RejectReason.EvidenceUnresolved)
    assert(ev.size == 1 && ev.head.subject.startsWith("coauthor-edges/window=2003-2004/"))
    assert(env.fake.edges.values.count(_.edgeType == EdgeType.CoauthoredWith) == 7)
    assert(
      !env.fake.edges.values.exists(e =>
        e.edgeType == EdgeType.CoauthoredWith && e.properties("window") == PropertyValue.Text(
          "2003-2004"
        )
      )
    )
    assert(r.registrations.isEmpty && !env.finished.complete)
  }

  test("a failed load job is recorded with its captured error log and stops the edge load") {
    val env = new Env
    env.fake.forcedFailure =
      Some(("LOAD_FAILED", Vector(LoadErrorEntry("PARSING_ERROR", "bad row", "nodes/x.csv", 7L))))
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    assert(r.parts(1) == LoadPartResult.NotAttempted("edges", "the node load did not complete"))
    val failure = env.rejected.filter(_.reason == RejectReason.StoreFailure)
    assert(failure.size == 1 && failure.head.subject == "nodes#load-1")
    assert(
      failure.head.detail.contains("LOAD_FAILED") && failure.head.detail.contains(
        "PARSING_ERROR nodes/x.csv#7: bad row"
      )
    )
    assert(!env.store.objects.keys.exists(_.key.contains("/load-nodes.json")))
    assert(env.fake.requests.size == 1)
  }

  test("a job still running at the poll bound is LOAD_NOT_FINISHED; polling stops there") {
    val env = new Env
    env.fake.neverFinish = true
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    val nf = env.rejected.filter(_.reason == RejectReason.LoadNotFinished)
    assert(nf.size == 1 && nf.head.detail.contains(s"after ${env.settings.neptune.maxPolls} polls"))
    assert(env.fake.statusCalls.size == env.settings.neptune.maxPolls)
    assert(env.sleeper.delays.size == env.settings.neptune.maxPolls - 1)
  }

  test("configured windows missing from the manifest refuse the whole load") {
    val env = new Env(build(windows = Vector("2001-2002", "2001-2004")))
    val r = env.load()
    assert(r.status == StagingStatus.Refused)
    assert(r.refusal.exists(_.contains("2003-2004")))
    assert(env.store.objects.isEmpty && env.fake.requests.isEmpty)
    assert(env.ledger.events.exists(_.isInstanceOf[LoadEvent.ManifestRefused]))
  }

  test("a tampered file or a short row read is refused for that table") {
    val env = new Env
    val path = env.directory.files.keys.find(_.startsWith("venues/")).get
    env.directory.files(path) = TestSupport.utf8("tampered")
    val r = env.load()
    assert(r.rejects.exists(x => x.subject == "venues" && x.reason == RejectReason.LengthMismatch))
    assert(!env.fake.nodes.contains(V1))

    val short = replace(GraphFixtures.rows(), "venues", "2001-2002")(_ => Vector.empty)
    val built = build()
    val env2 = new Env(built.copy(rows = short))
    val r2 = env2.load()
    assert(
      r2.rejects.exists(x =>
        x.subject == "venues/window=2001-2002" && x.detail.contains(
          "read 0 rows, the manifest declares 1"
        )
      )
    )
  }

  test("Spark's PUBLISHED_IN mapping is refused as unsupported; the rest of the graph loads") {
    val env = new Env(build(publishedIn = true))
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    assert(
      env.rejected.exists(x =>
        x.reason == RejectReason.UnsupportedMapping && x.subject == "works#PUBLISHED_IN"
      )
    )
    assert(env.fake.nodes.keySet == expectedNodes && env.fake.edges.size == 15)
  }

  test("the fake loader refuses duplicate IDs and dangling edges, like Neptune would") {
    val store = new InMemoryObjectStore
    val fake = new FakeNeptune(store)
    val node = s""""$A","RESEARCHER","Ada"\n"""
    store.seed(
      ObjectLocation("b", "p/nodes/a.csv"),
      TestSupport.utf8(":ID,:LABEL,name:String\n" + node + node),
      Map.empty
    )
    val id = fake.start(
      BulkLoadRequest(
        "s3://b/p/nodes/",
        "opencypher",
        "r",
        "x",
        "AUTO",
        true,
        "LOW",
        false,
        true,
        true
      )
    )
    val dup = fake.status(id.toOption.get, true, 10).toOption.get
    assert(dup.status == "LOAD_FAILED" && dup.errors.exists(_.errorCode == "DUPLICATE_ID"))
    assert(fake.nodes.isEmpty)

    val e = s""""graph-edge:v1:${"0" * 64}","$A","$B","COAUTHORED_WITH"\n"""
    store.seed(
      ObjectLocation("b", "q/edges/e.csv"),
      TestSupport.utf8(":ID,:START_ID,:END_ID,:TYPE\n" + e),
      Map.empty
    )
    val id2 = fake.start(
      BulkLoadRequest(
        "s3://b/q/edges/",
        "opencypher",
        "r",
        "x",
        "AUTO",
        true,
        "LOW",
        false,
        true,
        true
      )
    )
    val dangling = fake.status(id2.toOption.get, true, 10).toOption.get
    assert(dangling.errors.exists(_.errorCode == "FROM_OR_TO_VERTEX_ARE_MISSING"))
    assert(fake.edges.isEmpty)
  }
}
