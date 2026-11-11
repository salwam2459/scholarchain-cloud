package scholarchain.storage.loaders

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.graph.{EdgeRecord, GraphRecords, NeptuneCsv, PropertyValue}
import scholarchain.storage.items.ItemWriteOutcome
import scholarchain.storage.objects.{ObjectStoreRunDirectory, VersionedObjectWriter, WriteOutcome}
import scholarchain.storage.ports._

/**
 * The Neptune loader on a `spark-load-manifest-v2` run whose rows come from the JSON Lines copies,
 * read by the production [[scholarchain.storage.rows.JsonLinesRowSource]] through an object-store
 * run directory (the deployment path), into the in-process Neptune fake.
 */
class NeptuneV2LoadSpec extends AnyFunSuite {
  private val Region = "test-region-1"
  private val RunBucket = "test-run-bucket"
  private val RunPrefix = "spark-collaboration/run"

  final private class Env(built: Built, rowSource: Option[ExportRowSource] = None) {
    val dynamo = new DynamoEnv()
    val settings = dynamo.settings
    val store = new InMemoryObjectStore
    val fake = new FakeNeptune(store)
    val ledger = new InMemoryLedger
    val sleeper = new RecordingSleeper
    val runStore = new InMemoryObjectStore
    built.directory().files.foreach { case (p, b) =>
      runStore.seed(ObjectLocation(RunBucket, s"$RunPrefix/$p"), b, Map.empty)
    }
    val directory =
      new ObjectStoreRunDirectory(runStore, RunBucket, RunPrefix, dynamo.retrier, _ => ())
    val reader = new JsonLinesFixtures.Reader()
    val loader = new NeptuneManifestLoader(
      new VersionedObjectWriter(store, dynamo.retrier, settings.s3),
      store,
      TestSupport.buckets,
      fake,
      rowSource.getOrElse(reader.source),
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
    def edgesOf(t: EdgeType): Vector[EdgeRecord] =
      fake.edges.values.filter(_.edgeType == t).toVector
    def stagedEdgeCsv: Vector[String] =
      store.objects.toVector
        .filter { case (l, _) => l.key.contains("/edges/") && l.key.endsWith(".csv") }
        .sortBy(_._1.key)
        .map { case (_, s) => new String(s.body, StandardCharsets.UTF_8) }
    def put(path: String, body: Array[Byte]): Unit =
      runStore.seed(ObjectLocation(RunBucket, s"$RunPrefix/$path"), body, Map.empty)
  }

  /** W3 has no venue: Spark's row filter `venueId is not null` excludes it from PUBLISHED_IN. */
  private def rowsWithoutW3Venue: Map[(String, String), Vector[ExportRow]] =
    GraphFixtures.rows().map {
      case (k @ ("works", _), rs) =>
        k -> rs.map(r =>
          if (r.at("workId") == CellValue.Text(W3)) set(r, "venueId" -> CellValue.Null) else r
        )
      case other => other
    }

  test("PUBLISHED_IN loads from JSON Lines with the policy version and Spark's identifiers") {
    val built = buildV2(rowsWithoutW3Venue)
    assert(
      LoadManifest.validator.errors(built.manifest).isEmpty,
      LoadManifest.validator.errors(built.manifest)
    )
    val env = new Env(built)
    val r = env.load()
    assert(r.status == StagingStatus.Complete, (r.rejects, r.parts, r.refusal))
    assert(r.rejects.isEmpty && env.reader.retries.isEmpty)

    // The staged openCypher CSV carries the policy version on every PUBLISHED_IN row.
    val csv = env.stagedEdgeCsv.filter(_.contains("PUBLISHED_IN"))
    assert(csv.nonEmpty)
    val staged = csv
      .flatMap(c => NeptuneCsv.parseEdges(c.getBytes(StandardCharsets.UTF_8)).toOption.get)
      .filter(_.edgeType == EdgeType.PublishedIn)
    assert(staged.size == 2)
    assert(csv.forall(_.linesIterator.next().contains(s"${GraphRecords.PolicyVersion}:String")))
    assert(staged.forall(_.properties(GraphRecords.PolicyVersion) == PropertyValue.Text(ErPolicy)))

    // Work and venue IDs are exactly the exported IDs; the edge ID is core's and the evidence is the work.
    val loaded = env.edgesOf(EdgeType.PublishedIn)
    assert(loaded.map(e => e.fromId -> e.toId).toSet == Set(W1 -> V1, W2 -> V1))
    assert(
      loaded.forall(e => e.properties(GraphRecords.SourceEvidence) == PropertyValue.Text(e.fromId))
    )
    assert(loaded.forall(e => GraphRecords.edgeIdProblem(e).isEmpty))
    assert(loaded.forall(e => env.fake.nodes(e.fromId).nodeType == NodeType.Work))
    assert(loaded.forall(e => env.fake.nodes(e.toId).nodeType == NodeType.Venue))
    assert(loaded.toSet == staged.toSet)
    // W3 is filtered out, not rejected, and its node still loads.
    assert(env.fake.nodes.contains(W3) && !loaded.exists(_.fromId == W3))
    assert(
      env.edgesOf(EdgeType.CoauthoredWith).size == 8 && env.edgesOf(EdgeType.Authored).size == 7
    )
    assert(
      r.registrations.size == 7 && r.registrations.forall(_.isInstanceOf[ItemWriteOutcome.Created])
    )
  }

  test("a PUBLISHED_IN row with a null policy version is rejected, and only that edge is missing") {
    val rows = rowsWithoutW3Venue.map {
      case (k @ ("works", _), rs) =>
        k -> rs.map(r =>
          if (r.at("workId") == CellValue.Text(W1))
            set(r, "provenance" -> CellValue.Struct(Map("policyVersion" -> CellValue.Null)))
          else r
        )
      case other => other
    }
    val env = new Env(buildV2(rows))
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    val bad = env.rejected.filter(_.subject.startsWith("works/window="))
    assert(
      bad.nonEmpty && bad.forall(x =>
        x.reason == RejectReason.InvalidRecord && x.subject.contains(s"$W1->$V1")
      )
    )
    assert(bad.forall(_.detail.contains(s"null $PublishedInPolicyColumn")), bad)
    assert(env.edgesOf(EdgeType.PublishedIn).map(_.fromId) == Vector(W2))
    assert(r.registrations.isEmpty)
  }

  test("a mapping whose dotted policy column names no struct field is refused as a whole") {
    // Core checks only the top-level column, so `provenance.nope` passes the manifest check.
    val built = buildV2(rowsWithoutW3Venue, publishedInPolicy = "provenance.nope")
    assert(LoadManifest.validator.errors(built.manifest).isEmpty)
    val env = new Env(built)
    val r = env.load()
    val refused = env.rejected.filter(_.subject == "works#PUBLISHED_IN")
    assert(refused.size == 1 && refused.head.reason == RejectReason.UnsupportedMapping)
    assert(refused.head.detail.contains("declares no field 'nope'"), refused.head.detail)
    assert(env.edgesOf(EdgeType.PublishedIn).isEmpty && r.status == StagingStatus.Incomplete)
    assert(env.edgesOf(EdgeType.CoauthoredWith).size == 8, "the rest of the graph still loads")
  }

  test(
    "a row whose struct lacks the policy field is rejected: by the reader, and by the validator"
  ) {
    // Through JSON Lines: the reader refuses the whole works partition (the writer broke its contract).
    val built = buildV2(rowsWithoutW3Venue)
    val works = built.manifest.nodes.find(_.nodeType == NodeType.Work).get.table
    val file = works.jsonLines.get.files.find(_.path.contains("window=2001-2002")).get
    val text = new String(built.files(file.path), StandardCharsets.UTF_8)
    val broken = text.replace(s"""{"policyVersion":"$ErPolicy"}""", """{}""")
    assert(broken != text)
    // The manifest declares the broken file's true hash, so the format check is what refuses it.
    val env2 = new Env(buildWithFile(built, file.path, broken.getBytes(StandardCharsets.UTF_8)))
    val r2 = env2.load()
    val unreadable = env2.rejected.filter(_.subject == "works/window=2001-2002")
    assert(unreadable.size == 1 && unreadable.head.reason == RejectReason.SourceUnreadable)
    assert(
      unreadable.head.detail.contains("Malformed") &&
        unreadable.head.detail.contains("no member for declared fields policyVersion"),
      unreadable.head.detail
    )
    assert(r2.status == StagingStatus.Incomplete && r2.registrations.isEmpty)

    // Through any row source: the validator refuses the row whose struct has no such field.
    val rows = rowsWithoutW3Venue.map {
      case (k @ ("works", _), rs) =>
        k -> rs.map(r =>
          if (r.at("workId") == CellValue.Text(W2))
            set(r, "provenance" -> CellValue.Struct(Map.empty))
          else r
        )
      case other => other
    }
    val env3 = new Env(buildV2(rows), Some(new InMemoryRowSource(rows)))
    env3.load()
    val missing = env3.rejected.filter(x =>
      x.subject.startsWith("works/window=") && x.subject.contains(s"$W2->$V1")
    )
    assert(missing.nonEmpty && missing.forall(_.reason == RejectReason.InvalidRecord))
    assert(missing.forall(_.detail.contains("struct field is missing")), missing)
    assert(env3.edgesOf(EdgeType.PublishedIn).map(_.fromId) == Vector(W1))
  }

  test("reloading the v2 run is idempotent: nothing new is staged, started, or created") {
    val env = new Env(buildV2(rowsWithoutW3Venue))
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

  test("every COAUTHORED_WITH edge traces to its supporting works in the JSON Lines support copy") {
    val built = buildV2(rowsWithoutW3Venue)
    val env = new Env(built)
    assert(env.load().status == StagingStatus.Complete)
    val support = built.supportTable.get
    assert(support.jsonLines.isDefined)
    val coauthor = env.edgesOf(EdgeType.CoauthoredWith)
    assert(coauthor.size == 8)
    coauthor.foreach { e =>
      val window = e.properties("window").text
      val pointer = e.properties(GraphRecords.SourceEvidence).text
      val rows =
        new JsonLinesFixtures.Reader().source.rows(env.directory, support, window, 100).toOption.get
      val works = rows
        .filter(_.at("edgeId") == CellValue.Text(pointer))
        .map(_.at("workId"))
        .collect { case CellValue.Text(w) =>
          w
        }
        .distinct
      assert(works.nonEmpty)
      assert(e.properties("jointPublicationCount") == PropertyValue.Int64(works.size.toLong))
      assert(e.properties(GraphRecords.EvidenceTable) == PropertyValue.Text(SupportTable))
      works.foreach { w =>
        Vector(e.fromId, e.toId).foreach { r =>
          assert(
            env.edgesOf(EdgeType.Authored).exists(a => a.fromId == r && a.toId == w),
            s"$r AUTHORED $w"
          )
        }
      }
    }
  }

  test("a support copy that fails its hash leaves every COAUTHORED_WITH edge unresolved") {
    val built = buildV2(rowsWithoutW3Venue)
    val env = new Env(built)
    val f = built.supportTable.get.jsonLines.get.files.head
    val body = built.files(f.path).clone()
    body(body.length - 3) = (body(body.length - 3) ^ 1).toByte
    env.put(f.path, body)
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    val read = env.rejected.filter(_.subject.startsWith(s"$SupportTable/window="))
    assert(
      read.nonEmpty && read.forall(x =>
        x.reason == RejectReason.SourceUnreadable && x.detail.contains("Integrity")
      )
    )
    val window = f.path.split("window=")(1).takeWhile(_ != '/')
    assert(!env.edgesOf(EdgeType.CoauthoredWith).exists(_.properties("window").text == window))
    assert(env.rejected.exists(_.reason == RejectReason.EvidenceUnresolved))
  }

  test(
    "a v1 manifest read through the JSON Lines source is refused table by table, loading nothing"
  ) {
    val env = new Env(build())
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    assert(
      env.rejected.exists(x =>
        x.reason == RejectReason.SourceUnreadable && x.detail.contains("no JSON Lines copy")
      )
    )
    assert(env.fake.nodes.isEmpty && env.fake.edges.isEmpty)
  }

  test("an S3 manifest of another version than the Neptune manifest refuses the load") {
    val built = buildV2()
    val mixed = built.copy(s3Manifest = build().s3Manifest)
    val env = new Env(mixed)
    val r = env.load()
    assert(r.status == StagingStatus.Refused)
    assert(r.refusal.exists(_.contains("schemaVersion")), r.refusal)
  }

  /**
   * `built` with one JSON Lines file replaced and the manifests' hashes, sizes, and checksums
   * updated.
   */
  private def buildWithFile(built: Built, path: String, body: Array[Byte]): Built = {
    def fix(t: ExportTable): ExportTable =
      t.jsonLines match {
        case Some(c) if c.files.exists(_.path == path) =>
          val files = c.files.map(f =>
            if (f.path == path) ExportFile(path, body.length.toLong, TestSupport.sha(body)) else f
          )
          t.copy(jsonLines = Some(JsonLinesCopy.of(c.path, c.rows, c.rowsByWindow, files)))
        case _ => t
      }
    val m = built.manifest
    built.copy(
      manifest = m.copy(
        nodes = m.nodes.map(n => n.copy(table = fix(n.table))),
        edges = m.edges.map(e => e.copy(table = fix(e.table))),
        nodeProperties = m.nodeProperties.map(p => p.copy(table = fix(p.table)))
      ),
      files = built.files.updated(path, body)
    )
  }
}
