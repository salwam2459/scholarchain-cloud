package scholarchain.spark

import org.apache.spark.sql.{functions => F, DataFrame, Row}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{CollaborationMetric, MetricValue}
import scholarchain.spark.jobs.{ExportJob, ResearcherIdentityExport, ServingExport}

/**
 * Job 11 serving tables on hand-checkable metric tables: the flat RESEARCHER property tables
 * (scalar, prefixed, provenance flattened, the bounded work-ID list) and the per-window metric
 * rankings (order, explicit ties, exact values, the top-k bound, unranked nulls). Needs the Spark
 * runtime, except the pure checks.
 */
class ServingExportSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val ctx = SparkTestSupport.ctx
  private val W1 = "2001-2002"
  private val W2 = "2003-2004"

  private def prov(producer: String, version: String) =
    ProvenanceColumn(
      F.lit("SCHOLARCHAIN"),
      F.col("researcherId"),
      F.lit(ctx.snapshot),
      ctx.runId,
      producer,
      F.lit(version),
      ctx.derivedFrom
    )

  private def withWindow(df: DataFrame): DataFrame =
    df.withColumn(Windows.Start, F.substring(F.col("window"), 1, 4).cast("int"))
      .withColumn(Windows.End, F.substring(F.col("window"), 6, 4).cast("int"))

  /**
   * Window 2001-2002, five researchers r1..r5; window 2003-2004, r1 alone.
   *
   *   - publicationCount r1 3, r2 5, r3 3, r4 3, r5 1: top 2 are r2 (5) and r1 (3, tied with r3 and
   *     r4, which the bound cuts).
   *   - averageCoauthorsPerPaper r1 0.1, r2 0.1 + 0.2, r3 0.1, r4 0.25, r5 0: doubles compared
   *     exactly (0.1 + 0.2 is not 0.3).
   *   - coreness r1 2, r2 2, r3..r5 0: the tie of r1 and r2 fits inside the top 2.
   *   - participationCoefficient null for r5 (no coauthors): r5 is not ranked.
   */
  private lazy val written: Map[String, DataFrame] = {
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val stats = Seq(
      (W1, "r1", 3L, 2L, 6L, 0.1, 2L, 6.0, Seq("work:a", "work:b"), 3L),
      (W1, "r2", 5L, 4L, 10L, 0.1 + 0.2, 3L, 10.0, Seq("work:c"), 1L),
      (W1, "r3", 3L, 1L, 3L, 0.1, 1L, 3.0, Seq("work:d"), 1L),
      (W1, "r4", 3L, 1L, 3L, 0.25, 1L, 3.0, Seq("work:e"), 1L),
      (W1, "r5", 1L, 0L, 0L, 0.0, 0L, 0.0, Seq("work:f"), 1L),
      (W2, "r1", 1L, 1L, 1L, 1.0, 1L, 1.0, Seq("work:g"), 1L)
    ).toDF(
      "window",
      "researcherId",
      "publicationCount",
      "distinctCoauthorCount",
      "totalCoauthorOccurrences",
      "averageCoauthorsPerPaper",
      "maximumCoauthorsOnOnePaper",
      "weightedDegree",
      "maximumCoauthorsWorkIds",
      "maximumCoauthorsWorkCount"
    ).withColumn("metricVersion", F.lit(Producers.MetricVersion))
      .withColumn("provenance", prov(Producers.Stats, Producers.MetricVersion))
    val researchers = Seq(W1 -> "r1", W1 -> "r2", W1 -> "r3", W1 -> "r4", W1 -> "r5", W2 -> "r1")
    val components = researchers
      .map { case (w, r) => (w, r, s"component:$w:r1", if (w == W1) 5L else 1L, "r1") }
      .toDF("window", "researcherId", "componentId", "componentSize", "representativeResearcherId")
      .withColumn("methodVersion", F.lit("m-components"))
      .withColumn("provenance", prov(Producers.Components, "m-components"))
    val pc = Map("r1" -> Some(0.5), "r2" -> Some(0.0), "r3" -> Some(0.5), "r4" -> Some(0.0))
    val bridges = researchers
      .map { case (w, r) =>
        (w, r, s"community:$w:$r", pc.get(r).flatten.filter(_ => w == W1))
      }
      .toDF("window", "researcherId", "communityId", "participationCoefficient")
      .withColumn("metricVersion", F.lit("m-bridge"))
      .withColumn("provenance", prov(Producers.Bridges, "m-bridge"))
    val core = Map("r1" -> 2, "r2" -> 2)
    val coreness = researchers
      .map { case (w, r) => (w, r, core.getOrElse(r, 0), core.getOrElse(r, 0)) }
      .toDF("window", "researcherId", "degree", "coreness")
      .withColumn("methodVersion", F.lit("m-kcore"))
      .withColumn("provenance", prov(Producers.Coreness, "m-kcore"))
    Map(
      "researcher-collaboration-stats" -> withWindow(stats),
      "researcher-components" -> withWindow(components),
      "researcher-bridge-metrics" -> withWindow(bridges),
      "researcher-coreness" -> withWindow(coreness)
    )
  }

  private lazy val ranked: Vector[Row] =
    ServingExport.rankings(written, 2).collect().toVector

  private def rows(metric: CollaborationMetric, window: String = W1): Vector[Row] =
    ranked
      .filter(r => r.getAs[String]("metric") == metric.wire && r.getAs[String]("window") == window)
      .sortBy(_.getAs[Int]("rank"))

  private def summary(r: Row) =
    (
      r.getAs[Int]("rank"),
      r.getAs[String]("researcherId"),
      r.getAs[String]("value"),
      r.getAs[Int]("competitionRank"),
      r.getAs[Long]("tieCount"),
      r.getAs[Boolean]("tieExtendsBeyondTopK"),
      r.getAs[Long]("rankedCount")
    )

  test("the ranked metrics are exactly core's researcher-level metrics, in order") {
    assert(ServingExport.rankedMetricProblems.isEmpty)
    assert(ServingExport.RankedMetrics.map(_.metric) == CollaborationMetric.researcherLevel)
    assert(
      ServingExport.RankedMetrics.find(_.metric == CollaborationMetric.BridgeScore).get.valueColumn
        == "participationCoefficient"
    )
  }

  test("rankings: value descending then researcherId ascending, with the cut tie made explicit") {
    SparkTestSupport.requireSparkRuntime(this)
    val pubs = rows(CollaborationMetric.PublicationCount).map(summary)
    assert(
      pubs == Vector(
        (1, "r2", "5", 1, 1L, false, 5L),
        // r1, r3, r4 all have 3; r1 wins the position by ID, and the row says the tie is cut.
        (2, "r1", "3", 2, 3L, true, 5L)
      )
    )
    val core = rows(CollaborationMetric.Coreness).map(summary)
    assert(core == Vector((1, "r1", "2", 1, 2L, false, 5L), (2, "r2", "2", 1, 2L, false, 5L)))
    // Windows rank separately.
    assert(
      rows(CollaborationMetric.PublicationCount, W2).map(summary) ==
        Vector((1, "r1", "1", 1, 1L, false, 1L))
    )
  }

  test("rankings: double values are exact (canonical MetricValue), and nulls are not ranked") {
    SparkTestSupport.requireSparkRuntime(this)
    val avg = rows(CollaborationMetric.AverageCoauthorsPerPaper)
    // 0.1 + 0.2 = 0.30000000000000004 > 0.25 > 0.1; the canonical value is the exact expansion.
    assert(avg.map(_.getAs[String]("researcherId")) == Vector("r2", "r4"))
    assert(avg.head.getAs[String]("value") == MetricValue.ofDouble(0.1 + 0.2).toOption.get)
    assert(avg.head.getAs[String]("value").startsWith("0.3000000000000000444"))
    assert(avg.head.getAs[Double]("valueDouble") == 0.1 + 0.2)
    assert(avg.head.isNullAt(avg.head.fieldIndex("valueLong")))
    val bridge = rows(CollaborationMetric.BridgeScore)
    assert(
      bridge.map(summary) ==
        Vector((1, "r1", "0.5", 1, 2L, false, 4L), (2, "r3", "0.5", 1, 2L, false, 4L))
    )
    assert(bridge.forall(_.getAs[String]("sourceColumn") == "participationCoefficient"))
    // W2's bridge values are all null: no ranking rows at all.
    assert(rows(CollaborationMetric.BridgeScore, W2).isEmpty)
  }

  test("rankings: keys, bound, typed values, versions, and copied provenance") {
    SparkTestSupport.requireSparkRuntime(this)
    // Every core metric has rows in W1; at most top-k per (metric, window).
    assert(
      ranked.filter(_.getAs[String]("window") == W1).map(_.getAs[String]("metric")).toSet ==
        CollaborationMetric.researcherLevel.map(_.wire).toSet
    )
    ranked.groupBy(r => (r.getAs[String]("window"), r.getAs[String]("metric"))).foreach {
      case (k, rs) =>
        assert(rs.size <= 2, k)
        assert(rs.map(_.getAs[Int]("rank")).sorted == (1 to rs.size).toVector, k)
    }
    val keys = ranked.map(r => (r.getAs[String]("rankingKey"), r.getAs[Int]("rank")))
    assert(keys.distinct.size == keys.size)
    ranked.foreach { r =>
      assert(
        r.getAs[String]("rankingKey") ==
          s"${r.getAs[String]("metric")}#${r.getAs[String]("window")}"
      )
      assert(r.getAs[Int]("topK") == 2)
      assert(r.getAs[String]("rankingSchemaVersion") == ServingExport.RankingsSchemaVersion)
      val m = CollaborationMetric.fromWire(r.getAs[String]("metric")).get
      assert(MetricValue.isCanonicalFor(m, r.getAs[String]("value")), r)
      if (m.integral)
        assert(r.getAs[String]("value") == r.getAs[Long]("valueLong").toString, r)
      assert(r.getAs[String]("provenanceRunId") == ctx.runId)
      assert(
        r.getAs[String]("provenanceDerivedFrom") ==
          s"""["${ctx.hadoopRunId}","${ctx.erRunId}"]"""
      )
    }
    val pub = rows(CollaborationMetric.PublicationCount).head
    assert(pub.getAs[String]("metricVersion") == Producers.MetricVersion)
    assert(pub.getAs[String]("provenanceProducer") == Producers.Stats)
    assert(pub.getAs[String]("provenanceSourceRecordId") == "r2")
    assert(pub.getAs[String]("sourceTable") == "researcher-collaboration-stats")
    val coreRow = rows(CollaborationMetric.Coreness).head
    assert(
      coreRow.getAs[Long]("valueLong") == 2L && coreRow.getAs[String]("metricVersion") == "m-kcore"
    )
    val schema = ServingExport.rankings(written, 2).schema.fields.toVector
    assert(schema.map(f => f.name -> f.dataType.simpleString) == ServingExport.RankingsColumns)
  }

  test("rankings: a larger top-k keeps the whole tie, and top-k below 1 is refused") {
    SparkTestSupport.requireSparkRuntime(this)
    val all = ServingExport
      .rankings(written, 10)
      .where(s"metric = 'PUBLICATION_COUNT' and window = '$W1'")
      .collect()
      .sortBy(_.getAs[Int]("rank"))
      .map(summary)
      .toVector
    assert(
      all == Vector(
        (1, "r2", "5", 1, 1L, false, 5L),
        (2, "r1", "3", 2, 3L, false, 5L),
        (3, "r3", "3", 2, 3L, false, 5L),
        (4, "r4", "3", 2, 3L, false, 5L),
        (5, "r5", "1", 5, 1L, false, 5L)
      )
    )
    intercept[IllegalArgumentException](ServingExport.rankings(written, 0))
  }

  test("rankings: a value without a canonical form (NaN) fails the run instead of vanishing") {
    SparkTestSupport.requireSparkRuntime(this)
    val bad = written.updated(
      "researcher-bridge-metrics",
      written("researcher-bridge-metrics")
        .withColumn("participationCoefficient", F.lit(Double.NaN))
    )
    val e = intercept[IllegalStateException](ServingExport.rankings(bad, 2))
    assert(e.getMessage.contains("canonical"))
  }

  test("flat stats: scalar prefixed columns, the bounded work-ID list, and flat provenance") {
    SparkTestSupport.requireSparkRuntime(this)
    val t = ServingExport.StatsFlat
    val source = written(t.source).drop(Windows.Start, Windows.End)
    val flat = t.build(written(t.source))
    assert(flat.schema.fields.toVector.map(f => f.name -> f.dataType.simpleString) == t.columns)
    assert(t.columns.forall { case (_, ty) => ServingExport.ScalarTypes.contains(ty) })
    assert(t.columns.drop(2).forall(_._1.startsWith("stats_")))
    val r1 = flat.where(s"window = '$W1' and researcherId = 'r1'").head()
    assert(r1.getAs[String]("stats_maximumCoauthorsWorkIds") == """["work:a","work:b"]""")
    assert(r1.getAs[Long]("stats_maximumCoauthorsWorkCount") == 3L)
    assert(r1.getAs[Boolean]("stats_maximumCoauthorsWorkIdsTruncated"))
    assert(r1.getAs[Double]("stats_averageCoauthorsPerPaper") == 0.1)
    assert(r1.getAs[String]("stats_schemaVersion") == t.schemaVersion)
    assert(r1.getAs[String]("stats_provenanceProducer") == Producers.Stats)
    assert(r1.getAs[String]("stats_provenanceSchemaVersion") == "provenance-v1")
    assert(
      r1.getAs[String]("stats_provenanceDerivedFrom") ==
        s"""["${ctx.hadoopRunId}","${ctx.erRunId}"]"""
    )
    val r2 = flat.where(s"window = '$W1' and researcherId = 'r2'").head()
    assert(!r2.getAs[Boolean]("stats_maximumCoauthorsWorkIdsTruncated"))
    assert(r2.getAs[Double]("stats_averageCoauthorsPerPaper") == 0.1 + 0.2)
    // One row per source row, every copied value unchanged.
    assert(flat.count() == source.count())
    val copied = Seq("publicationCount", "averageCoauthorsPerPaper", "weightedDegree")
    val diff = source
      .select((Seq(F.col("window"), F.col("researcherId")) ++ copied.map(F.col)): _*)
      .except(
        flat.select(
          (Seq(F.col("window"), F.col("researcherId")) ++
            copied.map(c => F.col(s"stats_$c").as(c))): _*
        )
      )
    assert(diff.count() == 0)
  }

  test("a flat table whose source schema changed fails instead of loading a wrong type") {
    SparkTestSupport.requireSparkRuntime(this)
    val t = ServingExport.CorenessFlat
    val widened = written(t.source).withColumn("coreness", F.col("coreness").cast("long"))
    val e = intercept[IllegalStateException](t.build(widened))
    assert(e.getMessage.contains("coreness_coreness:bigint"))
  }

  test("node properties: the flat tables and researcher-identity load together") {
    val tables = ServingExport.FlatTables.map(t => t.table -> t.columns) :+
      (ResearcherIdentityExport.Table -> ResearcherIdentityExport.Columns)
    assert(ServingExport.nodePropertyProblems(tables, "researcherId", "window").isEmpty)
    assert(ExportJob.ResearcherPropertyTables == tables.map(_._1))
    val names = tables.flatMap(_._2.map(_._1)).filterNot(Set("researcherId", "window"))
    assert(names.distinct.size == names.size)
  }

  test("node properties: the Phase 8 failure (shared names, struct and array columns) is caught") {
    // The analytic metric tables, as the Phase 8 manifest mapped them (abridged column lists).
    val prov = "struct<schemaVersion:string,runId:string>"
    val phase8 = Vector(
      "researcher-collaboration-stats" -> Vector(
        "window" -> "string",
        "researcherId" -> "string",
        "windowStartYear" -> "int",
        "metricVersion" -> "string",
        "maximumCoauthorsWorkIds" -> "array<string>",
        "provenance" -> prov
      ),
      "researcher-bridge-metrics" -> Vector(
        "window" -> "string",
        "researcherId" -> "string",
        "windowStartYear" -> "int",
        "metricVersion" -> "string",
        "degree" -> "bigint",
        "provenance" -> prov
      ),
      "researcher-coreness" -> Vector(
        "researcherId" -> "string",
        "degree" -> "int",
        "name" -> "string",
        "bad-name" -> "string"
      )
    )
    val p = ServingExport.nodePropertyProblems(phase8, "researcherId", "window")
    Seq("windowStartYear", "metricVersion", "degree", "provenance").foreach(n =>
      assert(p.exists(_.startsWith(s"property $n is in")), n)
    )
    assert(p.exists(_.contains("maximumCoauthorsWorkIds is array<string>")))
    assert(p.exists(_.contains("provenance is struct")))
    assert(p.exists(_.contains("researcher-coreness.name is a reserved name")))
    assert(p.exists(_.contains("researcher-coreness.bad-name is not")))
  }
}
