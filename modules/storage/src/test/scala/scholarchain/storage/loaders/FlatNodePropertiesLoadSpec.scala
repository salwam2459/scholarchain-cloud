package scholarchain.storage.loaders

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.graph._
import scholarchain.storage.objects.{ObjectStoreRunDirectory, VersionedObjectWriter}
import scholarchain.storage.ports._

/**
 * Human decision H1 (Phase 9): Spark's RESEARCHER node properties are the five `-flat` tables
 * (prefixed scalar columns, flat provenance) plus `researcher-identity`, exactly as
 * `ExportJob.ResearcherPropertyTables` lists them. They load together with no reject at all, in
 * particular no UNSUPPORTED_MAPPING.
 */
class FlatNodePropertiesLoadSpec extends AnyFunSuite {
  private val W = "2001-2004"
  private val RunBucket = "test-run-bucket"
  private val RunPrefix = "spark-collaboration/run"

  private def built(extra: Vector[ServingFixtures.Spec] = Vector.empty): Built = {
    val base = IdentityFixtures.build()
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    base.files.foreach { case (k, v) => files(k) = v }
    val specs = ServingFixtures.FlatSpecs ++ extra
    val rows = specs.map(s => (s.table, W) -> s.rows(W)).toMap
    val flat = specs.map(s =>
      NeptuneNodePropertyMapping(
        ServingFixtures.table(s, rows, files, Vector(W)),
        NodeType.Researcher,
        "researcherId"
      )
    )
    val identity = base.manifest.nodeProperties.filter(_.table.table == IdentityFixtures.Table)
    base.copy(
      manifest = base.manifest.copy(nodeProperties = flat ++ identity),
      files = files.toMap,
      rows = base.rows ++ rows
    )
  }

  private def load(b: Built): (GraphLoadReport, InMemoryLedger, FakeNeptune) = {
    val dynamo = new DynamoEnv()
    val settings = dynamo.settings
    val store = new InMemoryObjectStore
    val fake = new FakeNeptune(store)
    val ledger = new InMemoryLedger
    val runStore = new InMemoryObjectStore
    b.directory().files.foreach { case (p, bytes) =>
      runStore.seed(ObjectLocation(RunBucket, s"$RunPrefix/$p"), bytes, Map.empty)
    }
    val loader = new NeptuneManifestLoader(
      new VersionedObjectWriter(store, dynamo.retrier, settings.s3),
      store,
      TestSupport.buckets,
      fake,
      new JsonLinesFixtures.Reader().source,
      dynamo.registry,
      settings,
      "test-region-1",
      dynamo.retrier,
      new RecordingSleeper,
      ledger
    )
    (
      loader.load(
        new ObjectStoreRunDirectory(runStore, RunBucket, RunPrefix, dynamo.retrier, _ => ())
      ),
      ledger,
      fake
    )
  }

  test("the five flat tables and the identity table load as RESEARCHER properties with 0 rejects") {
    val b = built()
    assert(
      LoadManifest.validator.errors(b.manifest).isEmpty,
      LoadManifest.validator.errors(b.manifest)
    )
    assert(
      b.manifest.nodeProperties.map(_.table.table) == ServingFixtures.FlatSpecs.map(
        _.table
      ) :+ IdentityFixtures.Table
    )
    val (r, ledger, fake) = load(b)
    assert(r.status == StagingStatus.Complete, (r.rejects, r.refusal))
    val rejected = ledger.events.collect { case x: LoadEvent.Rejected => x }
    assert(rejected.isEmpty, rejected)
    assert(!rejected.exists(_.reason == RejectReason.UnsupportedMapping))
    Vector(A, B, C, D).foreach { id =>
      val p = fake.nodes(id).properties
      assert(p("stats_publicationCount") == PropertyValue.Int64(ServingFixtures.stats(W, id).p))
      assert(
        p("stats_averageCoauthorsPerPaper") == PropertyValue.Float64(
          ServingFixtures.stats(W, id).avg
        )
      )
      assert(p("stats_maximumCoauthorsWorkIdsTruncated").isInstanceOf[PropertyValue.Bool])
      assert(p("component_componentId") == PropertyValue.Text(ServingFixtures.componentOf(W)))
      assert(p("community_communityId") == PropertyValue.Text(ServingFixtures.communityOf(W, id)))
      assert(
        p("bridge_participationCoefficient") == PropertyValue.Float64(
          ServingFixtures.bridge(W, id).pc.get
        )
      )
      assert(p("coreness_coreness") == PropertyValue.Int32(ServingFixtures.coreness(W)(id)))
      assert(p("stats_provenanceRunId") == PropertyValue.Text(SparkRunFixture.RunIdValue))
      assert(p.contains("nameKey") && p(GraphRecords.MetricsWindow) == PropertyValue.Text(W))
    }
  }

  test(
    "an analytic (non-flat) table with a struct column is still refused as UNSUPPORTED_MAPPING"
  ) {
    val structTable = ServingFixtures.Spec(
      "researcher-coreness",
      Vector("researcherId"),
      Vector(
        "window" -> "string",
        "researcherId" -> "string",
        "coreness" -> "int",
        "provenance" -> ServingFixtures.StructType
      ),
      "researcherId",
      "window",
      w =>
        researchersIn(w).map(r =>
          ExportRow(
            Map(
              "window" -> CellValue.Text(w),
              "researcherId" -> CellValue.Text(r),
              "coreness" -> CellValue.Integral(1),
              "provenance" -> ServingFixtures.structProv(
                ServingFixtures.provenance(r, "spark.coreness", "v1")
              )
            )
          )
        )
    )
    val (_, ledger, _) = load(built(Vector(structTable)))
    val rejected = ledger.events.collect { case x: LoadEvent.Rejected => x }
    assert(rejected.map(_.reason) == Vector(RejectReason.UnsupportedMapping), rejected)
    assert(rejected.head.subject.startsWith("researcher-coreness#"))
  }
}
