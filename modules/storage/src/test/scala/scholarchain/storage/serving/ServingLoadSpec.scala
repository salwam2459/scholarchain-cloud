package scholarchain.storage.serving

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.GraphFixtures.{A, C}
import scholarchain.storage.fakes.ServingFixtures._
import scholarchain.storage.loaders.StagingStatus
import scholarchain.storage.ports._
import scholarchain.storage.serving.ServingTables._

/** The DynamoDB serving-row load (Phase 9, H2): items, catalog, idempotency, conflicts, rejects. */
class ServingLoadSpec extends AnyFunSuite {
  private val W = "2001-2004"

  private def summaries(env: ServingEnv) = env.ledger.events.collect { case s: LoadEvent.Summary =>
    s
  }

  test("every served table loads: items per projection, a catalog record per (table, window)") {
    val env = new ServingEnv
    val r = env.loader.load(build().directory())
    assert(r.status == StagingStatus.Complete, (r.rejected, r.rowFailures))
    assert(r.rowFailures.isEmpty)
    // 5 flat tables: (3 + 4) researchers; communities also give one member item per researcher.
    assert(env.items(ResearcherMetricsTable).size == 5 * 7)
    val groups = env.items(CollaborationGroups)
    val kinds = groups.groupBy(_.string(ItemKind).get).map { case (k, v) => k -> v.size }
    assert(kinds(Kind.Member) == 7)
    assert(kinds(Kind.CommunityGroup) == 1 + 3)
    assert(kinds(Kind.ComponentGroup) == 2)
    assert(kinds(Kind.CrossEdge) == 2 * 3) // each 2001-2004 cross edge under both communities
    assert(env.items(MetricRankings).size == 2 * 9 * TopK)
    // Catalog: every served table x every manifest window, including the empty
    // cross-community-edges window 2001-2002. The path table is registration-only.
    val catalog = env.items(ServingCatalog).flatMap(_.string(Sk)).toSet
    assert(catalog == served.keySet.flatMap(t => Windows.map(w => catalogSk(t, w))))
    assert(!catalog.exists(_.startsWith("path-queries")))
    assert(
      env
        .items(ServingCatalog)
        .find(_.string(Sk).contains(catalogSk(CrossEdgesTable, "2001-2002")))
        .get
        .long(Rows)
        .contains(0L)
    )
    // Run-scoped keys, provenance normalized, a content hash on every item.
    env.items(ResearcherMetricsTable).foreach { i =>
      assert(i.string(Pk).get.startsWith(Run + "#") && i.string("runId").contains(Run))
      assert(i.string("contentSha256").exists(_.startsWith("sha256:")))
      assert(!i.attributes.keySet.exists(_.contains("provenanceRunId")))
    }
    assert(summaries(env).size == served.size * Windows.size)
  }

  test("a reload of the same run is idempotent: every item and catalog record is unchanged") {
    val env = new ServingEnv
    val run = build()
    assert(env.loader.load(run.directory()).status == StagingStatus.Complete)
    val before = env.store.tables.view.mapValues(_.toMap).toMap
    val again = env.loader.load(run.directory())
    assert(again.status == StagingStatus.Complete)
    assert(again.rows.flatMap(_.windows).forall(w => w.created == 0 && w.complete))
    assert(again.rows.flatMap(_.windows).map(_.unchanged).sum > 0)
    assert(env.store.tables.view.mapValues(_.toMap).toMap == before)
  }

  test("a different item under a key is a conflict: kept as stored, window not cataloged") {
    val env = new ServingEnv
    val pk = runScoped(Run, C)
    val sk = metricSk(W, Kind.Stats)
    val forged = Item(
      Map(
        Pk -> AttributeValue.S(pk),
        Sk -> AttributeValue.S(sk),
        "stats_publicationCount" -> AttributeValue.long(99)
      )
    )
    env.store.seed(nameOf(ResearcherMetricsTable, env.tables), forged)
    val r = env.loader.load(build().directory())
    assert(r.status == StagingStatus.Incomplete)
    val conflicts = r.rowFailures.collect {
      case c: scholarchain.storage.items.ItemWriteOutcome.Conflict => c
    }
    assert(conflicts.map(_.key.partitionValue) == Vector(pk))
    assert(env.store.item(nameOf(ResearcherMetricsTable, env.tables), pk, sk).contains(forged))
    val catalog = env.items(ServingCatalog).flatMap(_.string(Sk)).toSet
    assert(!catalog.contains(catalogSk("researcher-collaboration-stats-flat", W)))
    assert(catalog.contains(catalogSk("researcher-collaboration-stats-flat", "2001-2002")))
    assert(env.ledger.events.exists {
      case e: LoadEvent.Rejected => e.reason == RejectReason.KeyConflict; case _ => false
    })
    // Readers refuse the uncataloged window instead of serving it.
    val read = env.reads().researcherMetrics(Vector(A), W)
    assert(
      read == Left(
        CollaborationReadError.WindowNotLoaded(
          W,
          Vector("2001-2002"),
          "researcher-collaboration-stats-flat"
        )
      )
    )
  }

  test("flat and struct provenance decode to the same normalized attributes") {
    val env = new ServingEnv
    assert(env.loader.load(build().directory()).status == StagingStatus.Complete)
    val stats = env
      .items(ResearcherMetricsTable)
      .find(i =>
        i.string(Pk).contains(runScoped(Run, A)) && i.string(Sk).contains(metricSk(W, Kind.Stats))
      )
      .get
    val group =
      env.items(CollaborationGroups).find(_.string(ItemKind).contains(Kind.CommunityGroup)).get
    Vector(stats, group).foreach { i =>
      val p = new ItemFields(i).provenance.fold(e => fail(e), identity)
      assert(
        p.runId == Run && p.derivedFrom == Vector(
          SparkRunFixture.UpstreamRunId
        ) && p.sourceDataset == SourceType.ScholarChain
      )
    }
    assert(
      new ItemFields(stats).provenance.toOption.get == provenance(
        A,
        "spark.collaboration-stats",
        StatsVersion
      )
    )
  }

  test("rows are rejected, never repaired: provenance of another run") {
    val base = allRows()
    val t = "researcher-coreness-flat"
    val rows = base.updated(
      (t, W),
      base((t, W)).map { r =>
        r.at("researcherId") match {
          case CellValue.Text(id) if id == A =>
            ExportRow(
              r.cells ++ flatProv(
                "coreness_",
                provenance(A, "x", "y").copy(runId = SparkRunFixture.UpstreamRunId)
              )
            )
          case _ => r
        }
      }
    )
    val env = new ServingEnv
    val r = env.loader.load(build(rows).directory())
    assert(r.status == StagingStatus.Incomplete)
    val reasons = r.rowFailures.collect {
      case x: scholarchain.storage.items.ItemWriteOutcome.Rejected => x.reason
    }
    assert(reasons == Vector(RejectReason.InvalidMetadata), r.rowFailures)
    assert(!env.items(ServingCatalog).flatMap(_.string(Sk)).contains(catalogSk(t, W)))
  }

  test("a partition above serving.load.max-rows-per-window is refused as TOO_LARGE") {
    val env = new ServingEnv(maxRowsPerWindow = Some(3))
    val r = env.loader.load(build().directory())
    val big = r.rowFailures.collect {
      case x: scholarchain.storage.items.ItemWriteOutcome.Rejected
          if x.reason == RejectReason.TooLarge =>
        x
    }
    assert(big.nonEmpty && big.forall(_.detail.contains("max-rows-per-window")))
    assert(
      !env
        .items(ServingCatalog)
        .flatMap(_.string(Sk))
        .contains(catalogSk("researcher-coreness-flat", W))
    )
  }

  test("a served table whose columns do not match is refused as a whole (UNSUPPORTED_MAPPING)") {
    val specs = Specs.map(s =>
      if (s.table == "communities")
        s.copy(columns = s.columns.filterNot(_._1 == "crossCommunityEdgeCount"))
      else s
    )
    val rows = allRows().map {
      case (k @ ("communities", _), rs) =>
        k -> rs.map(r => ExportRow(r.cells - "crossCommunityEdgeCount"))
      case other => other
    }
    val env = new ServingEnv
    val r = env.loader.load(build(rows, specs).directory())
    val refused = r.rowFailures.collect {
      case x: scholarchain.storage.items.ItemWriteOutcome.Rejected => x
    }
    assert(
      refused.exists(x =>
        x.reason == RejectReason.UnsupportedMapping && x.detail.contains("crossCommunityEdgeCount")
      )
    )
    assert(!env.items(CollaborationGroups).exists(_.string(ItemKind).contains(Kind.CommunityGroup)))
  }

  test("doubles are stored as exact decimals that read back as the same double") {
    Vector(0.1, 1.0 / 3, 4.0 / 9, 1e-5, 123456.789, 0.0).foreach { d =>
      val s = ServingCodec.decimal(d).fold(e => fail(e), identity)
      assert(new java.math.BigDecimal(s).doubleValue() == d, s)
      assert(!s.contains("E"), s)
    }
    assert(ServingCodec.decimal(Double.NaN).isLeft && ServingCodec.decimal(1e300).isLeft)
  }
}
