package scholarchain.storage.loaders

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.core.normalization.TextNormalization
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.graph._
import scholarchain.storage.objects.{ObjectStoreRunDirectory, VersionedObjectWriter}
import scholarchain.storage.ports._

/**
 * The Spark `researcher-identity` node-property table end to end: Spark's v2 manifest entry and
 * JSON Lines copy, read by the production row source, validated, staged as openCypher CSV, loaded
 * into the Neptune fake, and read back through the typed candidate read of the graph port.
 */
class ResearcherIdentityLoadSpec extends AnyFunSuite {
  private val Region = "test-region-1"
  private val RunBucket = "test-run-bucket"
  private val RunPrefix = "spark-collaboration/run"
  private val JieLiu = "jie liu"

  final private class Env(built: Built, overrides: String = "") {
    val dynamo = new DynamoEnv(overrides)
    val settings = dynamo.settings
    val store = new InMemoryObjectStore
    val fake = new FakeNeptune(store)
    val ledger = new InMemoryLedger
    val runStore = new InMemoryObjectStore
    built.directory().files.foreach { case (p, b) =>
      runStore.seed(ObjectLocation(RunBucket, s"$RunPrefix/$p"), b, Map.empty)
    }
    val directory =
      new ObjectStoreRunDirectory(runStore, RunBucket, RunPrefix, dynamo.retrier, _ => ())
    val loader = new NeptuneManifestLoader(
      new VersionedObjectWriter(store, dynamo.retrier, settings.s3),
      store,
      TestSupport.buckets,
      fake,
      new JsonLinesFixtures.Reader().source,
      dynamo.registry,
      settings,
      Region,
      dynamo.retrier,
      new RecordingSleeper,
      ledger
    )
    val templates: ReadTemplates =
      ReadTemplates.fromSettings(settings.neptune).fold(e => fail(e.mkString), identity)
    val reads = new FakeGraphReads(fake, templates)
    val port: GraphReadPort = new AllowlistedGraphReader(reads, templates)
    def load(): GraphLoadReport = loader.load(directory)
    def rejected: Vector[LoadEvent.Rejected] = ledger.events.toVector.collect {
      case r: LoadEvent.Rejected => r
    }
    def stagedNodeCsv: Vector[String] =
      store.objects.toVector
        .filter { case (l, _) => l.key.contains("/nodes/") && l.key.endsWith(".csv") }
        .map { case (_, s) => new String(s.body, StandardCharsets.UTF_8) }
  }

  private def candidates(env: Env, key: String, limit: Int): ResearcherCandidates =
    env.port.researcherCandidatesByName(key, limit).fold(e => fail(e.message), identity)

  test("Spark's researcher-identity mapping loads: every column becomes a typed property") {
    val built = IdentityFixtures.build()
    assert(
      LoadManifest.validator.errors(built.manifest).isEmpty,
      LoadManifest.validator.errors(built.manifest)
    )
    val env = new Env(built)
    val r = env.load()
    assert(r.status == StagingStatus.Complete, (r.rejects, r.refusal))
    assert(r.rejects.isEmpty && env.rejected.isEmpty)

    val metricsWindow = env.settings.neptune.metricsWindow
    Vector(A, B, C, D).foreach { id =>
      val p = env.fake.nodes(id).properties
      val row = IdentityFixtures.row(id, metricsWindow)
      assert(
        p("nameKey") == PropertyValue.Text(row.at("nameKey").asInstanceOf[CellValue.Text].value)
      )
      assert(p("externalIdCount") == PropertyValue.Int32(1))
      assert(p("externalIdsTruncated") == PropertyValue.Bool(false))
      assert(p("identityConfidence").isInstanceOf[PropertyValue.Float64])
      assert(p("mentionCount").isInstanceOf[PropertyValue.Int64])
      assert(p("affiliationMentionCount").isInstanceOf[PropertyValue.Int64])
      assert(p(GraphRecords.MetricsWindow) == PropertyValue.Text(metricsWindow))
      // The JSON array strings survive CSV staging and the load byte for byte.
      Vector("externalIds", "reasonCodes", "affiliationInstitutions", "affiliationRawStrings")
        .foreach(c => assert(p(c) == PropertyValue.Text(GraphValidator.textOf(row.at(c)).get), c))
      // The metric table still contributes its properties to the same node.
      assert(p.contains("publicationCount"))
    }
    // No identity property is invented for a null cell (D's provenance has no policy version).
    assert(!env.fake.nodes(D).properties.contains("provenancePolicyVersion"))
    assert(env.stagedNodeCsv.exists(_.contains("affiliationRawStrings:String")))
    assert(env.stagedNodeCsv.exists(_.contains("identityConfidence:Double")))
  }

  test("the candidate read returns both dblp homonyms, typed, ordered by ID, with every field") {
    val env = new Env(IdentityFixtures.build())
    assert(env.load().status == StagingStatus.Complete)
    val w = env.settings.neptune.metricsWindow
    assert(TextNormalization.normalizeName("Jie Liu 0001") == JieLiu)

    val got = candidates(env, JieLiu, 10)
    assert(got.nameKey == JieLiu && got.limit == 10 && !got.truncated)
    assert(got.candidates == Vector(C, D).sorted.map(IdentityFixtures.expected(_, w)))
    val c = got.candidates.find(_.researcherId == C).get
    assert(c.affiliationRawStrings.values == Vector(IdentityFixtures.HostileRaw))
    assert(c.affiliationInstitutions.truncated && c.affiliationInstitutions.total == 3)
    assert(c.affiliationInstitutions.values.map(_.name.isDefined) == Vector(true, false))
    assert(c.provenance.sourceDataset == SourceType.Dblp)
    // The key and the hostile text never reach the query text.
    val (text, sent) = env.reads.calls.last
    assert(text == env.templates.all(ReadTemplates.CandidatesByName).text)
    assert(!text.contains(JieLiu) && sent("nameKey") == ujson.Str(JieLiu))
    assert(sent("fetchLimit") == ujson.Num(11))

    // In-memory fakes of the port that use ResearcherCandidates.select agree with the adapter.
    val all = Vector(A, B, C, D).map(IdentityFixtures.expected(_, w))
    Vector(JieLiu -> 10, JieLiu -> 1, "ada a example" -> 3, "nobody" -> 2).foreach { case (k, n) =>
      assert(candidates(env, k, n) == ResearcherCandidates.select(k, n, all), (k, n))
    }
  }

  test("more matches than the limit are cut and flagged truncated; no match is empty") {
    val env = new Env(IdentityFixtures.build())
    assert(env.load().status == StagingStatus.Complete)
    val one = candidates(env, JieLiu, 1)
    assert(one.candidates.map(_.researcherId) == Vector(Vector(C, D).min) && one.truncated)
    val two = candidates(env, JieLiu, 2)
    assert(two.candidates.size == 2 && !two.truncated)
    val none = candidates(env, "jie liu 0001", 5)
    assert(none.candidates.isEmpty && !none.truncated)
  }

  test("a researcher absent from the metrics window gets no identity and is invisible by name") {
    // D appears only in 2003-2004 and 2001-2004; with metrics-window 2001-2002 its identity row
    // (present in the other windows) is never attached, so the name read sees only C.
    val env = new Env(
      IdentityFixtures.build(),
      """scholarchain.storage-loader.neptune.metrics-window = "2001-2002""""
    )
    val r = env.load()
    assert(r.status == StagingStatus.Complete && r.rejects.isEmpty, r.rejects)
    assert(env.fake.nodes.contains(D), "D's node still loads from the other windows")
    assert(!env.fake.nodes(D).properties.contains("nameKey"))
    val got = candidates(env, JieLiu, 10)
    assert(got.candidates.map(_.researcherId) == Vector(C) && !got.truncated)
    // With the spanning window (the fixture default 2001-2004) both homonyms are found.
    val spanning = new Env(IdentityFixtures.build())
    assert(spanning.settings.neptune.metricsWindow == "2001-2004")
    assert(spanning.load().status == StagingStatus.Complete)
    assert(candidates(spanning, JieLiu, 10).candidates.size == 2)
  }

  test("an identity row with a list property over max-property-value-bytes is rejected whole") {
    val long = "x" * 600
    val rows = IdentityFixtures.rows().map {
      case (k @ (IdentityFixtures.Table, _), rs) =>
        k -> rs.map(r =>
          if (r.at("researcherId") == CellValue.Text(A))
            set(r, "affiliationRawStrings" -> CellValue.Text(ujson.write(ujson.Arr(long))))
          else r
        )
      case other => other
    }
    val env = new Env(IdentityFixtures.build(rows))
    val r = env.load()
    assert(r.status == StagingStatus.Incomplete)
    val bad = env.rejected.filter(_.subject.startsWith(s"${IdentityFixtures.Table}/window="))
    assert(bad.size == 1 && bad.head.reason == RejectReason.InvalidRecord, bad)
    assert(bad.head.detail.contains("affiliationRawStrings is longer than"))
    assert(!env.fake.nodes(A).properties.contains("nameKey"), "no partial identity is attached")
  }

  test("pre-existing: a metric table with a provenance struct is refused; identity still loads") {
    // The real Spark metric tables carry `provenance` (a struct with an array field) and
    // windowStartYear/windowEndYear; the validator has no Neptune type for the struct.
    val base = IdentityFixtures.build(v2 = false)
    val stats = base.manifest.nodeProperties.head
    val withProvenance = stats.copy(table =
      stats.table.copy(columns =
        stats.table.columns ++ columns(
          "windowStartYear" -> "int",
          "windowEndYear" -> "int",
          "provenance" -> "struct<schemaVersion:string,derivedFrom:array<string>>"
        )
      )
    )
    val second = NeptuneNodePropertyMapping(
      withProvenance.table.copy(
        table = "researcher-coreness",
        columns = columns(
          "researcherId" -> "string",
          "windowStartYear" -> "int",
          "windowEndYear" -> "int",
          "coreness2" -> "int",
          "window" -> "string"
        )
      ),
      NodeType.Researcher,
      "researcherId"
    )
    val firstWithYears = stats.copy(table =
      stats.table.copy(columns =
        stats.table.columns ++ columns("windowStartYear" -> "int", "windowEndYear" -> "int")
      )
    )
    val provenance = SparkRunFixture.build().runManifest.provenance
    def validate(props: Vector[NeptuneNodePropertyMapping]) =
      new GraphValidator(TestSupport.settings().neptune, provenance).validate(
        base.manifest.copy(nodeProperties = props),
        (t, w) => Some(base.rows.getOrElse((t.table, w), Vector.empty)),
        base.supportTable
      )
    val identity = base.manifest.nodeProperties.last

    val struct = validate(Vector(withProvenance, identity))
    val refused = struct.rejects.filter(_.reason == RejectReason.UnsupportedMapping)
    assert(refused.map(_.subject) == Vector("researcher-collaboration-stats#RESEARCHER"))
    assert(refused.head.detail.contains("provenance (struct<"))
    val a = struct.nodes.find(_.id == A).get.properties
    assert(a.contains("nameKey") && !a.contains("publicationCount"))

    // Two metric tables that both carry windowStartYear: the second is refused as a whole.
    val clash = validate(Vector(firstWithYears, second, identity))
    val clashed = clash.rejects.filter(_.reason == RejectReason.UnsupportedMapping)
    assert(clashed.map(_.subject) == Vector("researcher-coreness#RESEARCHER"))
    assert(clashed.head.detail.contains("windowStartYear, windowEndYear"))
  }
}
