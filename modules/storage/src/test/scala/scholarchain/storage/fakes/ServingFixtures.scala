package scholarchain.storage.fakes

import scala.collection.mutable

import com.typesafe.config.ConfigFactory
import scholarchain.core._
import scholarchain.storage.config._
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.items.{ArtifactRegistryTable, ConditionalItemWriter}
import scholarchain.storage.loaders.{DynamoDbManifestLoader, ItemKeyScan}
import scholarchain.storage.ports._
import scholarchain.storage.serving._

/**
 * The Spark serving tables (Phase 9, `ServingExport`, `CommunitiesJob`, `ComponentsJob`,
 * `CoauthorGraphJob` v2) for the [[GraphFixtures]] graph, with exactly Spark's column names and
 * types: the five `-flat` researcher tables (prefixed scalar columns, flat provenance), the
 * rankings (unprefixed flat provenance), and communities, components, cross-community edges, and
 * coauthor edge support (a `provenance` struct). Values follow Spark's definitions on the small
 * graph.
 *
 * Windows: 2001-2002 (A, B, C; one community; no cross-community edge) and 2001-2004 (A, B, C, D;
 * communities {A, B}, {C}, {D}; cross-community edges A-C, B-C, C-D).
 */
object ServingFixtures {
  val Windows: Vector[String] = Vector("2001-2002", "2001-2004")
  val Run: String = SparkRunFixture.RunIdValue
  val TopK = 2
  val MaxResponsible = 1
  val StatsVersion = "spark-collaboration-stats-v1"
  val ComponentsVersion = "spark-components-min-label-v1"
  val CommunitiesVersion = "spark-label-propagation-v1+connected-refinement-v1"
  val BridgeVersion = "spark-bridge-v1"
  val CorenessVersion = "spark-coreness-v1"

  private def t(s: String) = CellValue.Text(s)
  private def i(n: Long) = CellValue.Integral(n)
  private def d(x: Double) = CellValue.Decimal(x)
  private def b(x: Boolean) = CellValue.Bool(x)

  def provenance(record: String, producer: String, policy: String): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      record,
      SparkRunFixture.Snapshot,
      Run,
      producer,
      Some(policy),
      Vector(SparkRunFixture.UpstreamRunId)
    )

  def flatProv(prefix: String, p: Provenance): Map[String, CellValue] = Map(
    s"${prefix}provenanceSchemaVersion" -> t(p.schemaVersion),
    s"${prefix}provenanceSourceDataset" -> t(p.sourceDataset.wire),
    s"${prefix}provenanceSourceRecordId" -> t(p.sourceRecordId),
    s"${prefix}provenanceSnapshot" -> t(p.snapshot),
    s"${prefix}provenanceRunId" -> t(p.runId),
    s"${prefix}provenanceProducer" -> t(p.producer),
    s"${prefix}provenancePolicyVersion" -> p.policyVersion.fold[CellValue](CellValue.Null)(t),
    s"${prefix}provenanceDerivedFrom" -> t(
      ujson.write(ujson.Arr.from(p.derivedFrom.map(ujson.Str(_))))
    )
  )

  def structProv(p: Provenance): CellValue = CellValue.Struct(
    Map(
      "schemaVersion" -> t(p.schemaVersion),
      "sourceDataset" -> t(p.sourceDataset.wire),
      "sourceRecordId" -> t(p.sourceRecordId),
      "snapshot" -> t(p.snapshot),
      "runId" -> t(p.runId),
      "producer" -> t(p.producer),
      "policyVersion" -> p.policyVersion.fold[CellValue](CellValue.Null)(t),
      "derivedFrom" -> CellValue.Items(p.derivedFrom.map(t))
    )
  )

  val StructType =
    "struct<schemaVersion:string,sourceDataset:string,sourceRecordId:string,snapshot:string," +
      "runId:string,producer:string,policyVersion:string,derivedFrom:array<string>>"

  private val flatProvColumns =
    Vector(
      "SchemaVersion",
      "SourceDataset",
      "SourceRecordId",
      "Snapshot",
      "RunId",
      "Producer",
      "PolicyVersion",
      "DerivedFrom"
    )
      .map(s => s"provenance$s" -> "string")

  // ---- Graph facts per window

  def communities(w: String): Vector[Vector[String]] =
    if (w == "2001-2004") Vector(Vector(A, B), Vector(C), Vector(D)) else Vector(researchersIn(w))
  def communityOf(w: String, r: String): String = {
    val members = communities(w).find(_.contains(r)).get
    s"community:$w:${members.min}"
  }
  def componentOf(w: String): String = s"component:$w:${researchersIn(w).min}"
  def neighbors(w: String, r: String): Vector[(String, Long)] = pairsIn(w).collect {
    case ((a, x), ws) if a == r => x -> ws.size.toLong
    case ((x, a), ws) if a == r => x -> ws.size.toLong
  }
  def teamOf(work: String): Int = workInfo(work)._3.size

  def coreness(w: String): Map[String, Int] = {
    val deg = mutable.Map(researchersIn(w).map(r => r -> neighbors(w, r).size): _*)
    val alive = mutable.Set(researchersIn(w): _*)
    val core = mutable.Map.empty[String, Int]
    var k = 0
    while (alive.nonEmpty) {
      val r = alive.minBy(x => (deg(x), x))
      k = math.max(k, deg(r))
      core(r) = k
      alive -= r
      neighbors(w, r).foreach { case (x, _) => if (alive.contains(x)) deg(x) -= 1 }
    }
    core.toMap
  }

  final case class Stats(
      p: Long,
      c: Long,
      tot: Long,
      avg: Double,
      m: Long,
      wd: Double,
      works: Vector[String],
      workCount: Long
  )
  def stats(w: String, r: String): Stats = {
    val works = worksIn(w).filter(workInfo(_)._3.contains(r))
    val co = works.map(teamOf(_) - 1L)
    val m = co.max
    val maxWorks = works.filter(teamOf(_) - 1L == m).sorted
    val nb = neighbors(w, r)
    Stats(
      works.size.toLong,
      nb.size.toLong,
      co.sum,
      co.sum.toDouble / works.size,
      m,
      nb.map(_._2).sum.toDouble,
      maxWorks.take(MaxResponsible),
      maxWorks.size.toLong
    )
  }

  final case class Bridge(degree: Long, cross: Long, pc: Option[Double], distinct: Long)
  def bridge(w: String, r: String): Bridge = {
    val own = communityOf(w, r)
    val nb = neighbors(w, r).map(_._1)
    val per = nb.groupBy(communityOf(w, _)).map { case (c, xs) => c -> xs.size.toLong }
    val k = nb.size.toDouble
    val pc =
      if (nb.isEmpty) None else Some((k * k - per.values.map(x => (x * x).toDouble).sum) / (k * k))
    Bridge(
      nb.size.toLong,
      nb.count(communityOf(w, _) != own).toLong,
      pc,
      per.size.toLong + (if (per.contains(own)) 0 else 1)
    )
  }

  // ---- Rows

  def statsRow(w: String, r: String): ExportRow = {
    val s = stats(w, r)
    ExportRow(
      Map(
        "window" -> t(w),
        "researcherId" -> t(r),
        "stats_schemaVersion" -> t("spark-researcher-collaboration-stats-flat-v1"),
        "stats_metricVersion" -> t(StatsVersion),
        "stats_publicationCount" -> i(s.p),
        "stats_distinctCoauthorCount" -> i(s.c),
        "stats_totalCoauthorOccurrences" -> i(s.tot),
        "stats_averageCoauthorsPerPaper" -> d(s.avg),
        "stats_maximumCoauthorsOnOnePaper" -> i(s.m),
        "stats_weightedDegree" -> d(s.wd),
        "stats_maximumCoauthorsWorkIds" -> t(
          ujson.write(ujson.Arr.from(s.works.map(ujson.Str(_))))
        ),
        "stats_maximumCoauthorsWorkCount" -> i(s.workCount),
        "stats_maximumCoauthorsWorkIdsTruncated" -> b(s.workCount > s.works.size)
      ) ++ flatProv("stats_", provenance(r, "spark.collaboration-stats", StatsVersion))
    )
  }

  def componentRow(w: String, r: String): ExportRow =
    ExportRow(
      Map(
        "window" -> t(w),
        "researcherId" -> t(r),
        "component_schemaVersion" -> t("spark-researcher-components-flat-v1"),
        "component_methodVersion" -> t(ComponentsVersion),
        "component_componentId" -> t(componentOf(w)),
        "component_componentSize" -> i(researchersIn(w).size.toLong),
        "component_representativeResearcherId" -> t(researchersIn(w).min)
      ) ++ flatProv("component_", provenance(r, "spark.components", ComponentsVersion))
    )

  def communityRow(w: String, r: String): ExportRow = {
    val members = communities(w).find(_.contains(r)).get
    ExportRow(
      Map(
        "window" -> t(w),
        "researcherId" -> t(r),
        "community_schemaVersion" -> t("spark-researcher-communities-flat-v1"),
        "community_methodVersion" -> t(CommunitiesVersion),
        "community_communityId" -> t(communityOf(w, r)),
        "community_communitySize" -> i(members.size.toLong),
        "community_representativeResearcherId" -> t(members.min),
        "community_propagationLabel" -> t(members.max),
        "community_componentId" -> t(componentOf(w))
      ) ++ flatProv("community_", provenance(r, "spark.communities", CommunitiesVersion))
    )
  }

  def bridgeRow(w: String, r: String): ExportRow = {
    val x = bridge(w, r)
    ExportRow(
      Map(
        "window" -> t(w),
        "researcherId" -> t(r),
        "bridge_schemaVersion" -> t("spark-researcher-bridge-metrics-flat-v1"),
        "bridge_metricVersion" -> t(BridgeVersion),
        "bridge_bridgeMeasure" -> t("participation-coefficient"),
        "bridge_communityId" -> t(communityOf(w, r)),
        "bridge_degree" -> i(x.degree),
        "bridge_crossCommunityDegree" -> i(x.cross),
        "bridge_participationCoefficient" -> x.pc.fold[CellValue](CellValue.Null)(d),
        "bridge_distinctCommunitiesConnected" -> i(x.distinct)
      ) ++ flatProv("bridge_", provenance(r, "spark.bridges", BridgeVersion))
    )
  }

  def corenessRow(w: String, r: String): ExportRow =
    ExportRow(
      Map(
        "window" -> t(w),
        "researcherId" -> t(r),
        "coreness_schemaVersion" -> t("spark-researcher-coreness-flat-v1"),
        "coreness_methodVersion" -> t(CorenessVersion),
        "coreness_degree" -> i(neighbors(w, r).size.toLong),
        "coreness_coreness" -> i(coreness(w)(r).toLong)
      ) ++ flatProv("coreness_", provenance(r, "spark.coreness", CorenessVersion))
    )

  /** metric -> (source table, column, version, producer, value per researcher). */
  def metricValues(w: String): Vector[
    (CollaborationMetric, String, String, String, String, String => Either[Long, Double])
  ] = {
    import CollaborationMetric._
    val st = "researcher-collaboration-stats"
    def s(r: String) = stats(w, r)
    Vector(
      (
        PublicationCount,
        st,
        "publicationCount",
        StatsVersion,
        "spark.collaboration-stats",
        (r: String) => Left(s(r).p)
      ),
      (
        DistinctCoauthorCount,
        st,
        "distinctCoauthorCount",
        StatsVersion,
        "spark.collaboration-stats",
        (r: String) => Left(s(r).c)
      ),
      (
        TotalCoauthorOccurrences,
        st,
        "totalCoauthorOccurrences",
        StatsVersion,
        "spark.collaboration-stats",
        (r: String) => Left(s(r).tot)
      ),
      (
        AverageCoauthorsPerPaper,
        st,
        "averageCoauthorsPerPaper",
        StatsVersion,
        "spark.collaboration-stats",
        (r: String) => Right(s(r).avg)
      ),
      (
        MaximumCoauthorsOnOnePaper,
        st,
        "maximumCoauthorsOnOnePaper",
        StatsVersion,
        "spark.collaboration-stats",
        (r: String) => Left(s(r).m)
      ),
      (
        WeightedDegree,
        st,
        "weightedDegree",
        StatsVersion,
        "spark.collaboration-stats",
        (r: String) => Right(s(r).wd)
      ),
      (
        ComponentSize,
        "researcher-components",
        "componentSize",
        ComponentsVersion,
        "spark.components",
        (_: String) => Left(researchersIn(w).size.toLong)
      ),
      (
        BridgeScore,
        "researcher-bridge-metrics",
        "participationCoefficient",
        BridgeVersion,
        "spark.bridges",
        (r: String) => Right(bridge(w, r).pc.get)
      ),
      (
        Coreness,
        "researcher-coreness",
        "coreness",
        CorenessVersion,
        "spark.coreness",
        (r: String) => Left(coreness(w)(r).toLong)
      )
    )
  }

  def rankingRows(w: String): Vector[ExportRow] =
    metricValues(w).flatMap { case (m, table, column, version, producer, value) =>
      val vals = researchersIn(w).map(r => r -> value(r))
      def num(v: Either[Long, Double]) = v.fold(_.toDouble, identity)
      val ordered = vals.sortBy { case (r, v) => (-num(v), r) }
      ordered.zipWithIndex.take(TopK).map { case ((r, v), ix) =>
        val greater = vals.count(x => num(x._2) > num(v))
        val ties = vals.count(x => num(x._2) == num(v)).toLong
        val comp = greater + 1
        ExportRow(
          Map(
            "window" -> t(w),
            "rankingKey" -> t(s"${m.wire}#$w"),
            "rank" -> i(ix + 1L),
            "metric" -> t(m.wire),
            "researcherId" -> t(r),
            "value" -> t(v.fold(MetricValue.ofLong, x => MetricValue.ofDouble(x).toOption.get)),
            "valueLong" -> v.fold(i, _ => CellValue.Null),
            "valueDouble" -> v.fold(_ => CellValue.Null, d),
            "competitionRank" -> i(comp.toLong),
            "tieCount" -> i(ties),
            "tieExtendsBeyondTopK" -> b(comp + ties - 1 > TopK),
            "rankedCount" -> i(vals.size.toLong),
            "topK" -> i(TopK.toLong),
            "sourceTable" -> t(table),
            "sourceColumn" -> t(column),
            "metricVersion" -> t(version),
            "rankingSchemaVersion" -> t("spark-researcher-metric-rankings-v1")
          ) ++ flatProv("", provenance(r, producer, version))
        )
      }
    }

  private def windowCols(w: String): Map[String, CellValue] = {
    val tw = windowOf(w)
    Map(
      "window" -> t(w),
      "windowStartYear" -> i(tw.startYear.toLong),
      "windowEndYear" -> i(tw.endYear.toLong)
    )
  }

  def crossEdges(w: String): Vector[((String, String), Vector[String])] =
    pairsIn(w).filter { case ((a, x), _) => communityOf(w, a) != communityOf(w, x) }

  def communityGroupRows(w: String): Vector[ExportRow] =
    communities(w).map { ms =>
      val c = s"community:$w:${ms.min}"
      val internal = pairsIn(w).count { case ((a, x), _) => ms.contains(a) && ms.contains(x) }
      val cross = crossEdges(w).count { case ((a, x), _) => ms.contains(a) || ms.contains(x) }
      ExportRow(
        windowCols(w) ++ Map(
          "communityId" -> t(c),
          "communitySize" -> i(ms.size.toLong),
          "representativeResearcherId" -> t(ms.min),
          "componentId" -> t(componentOf(w)),
          "internalEdgeCount" -> i(internal.toLong),
          "crossCommunityEdgeCount" -> i(cross.toLong),
          "methodVersion" -> t(CommunitiesVersion),
          "provenance" -> structProv(provenance(c, "spark.communities", CommunitiesVersion))
        )
      )
    }

  def componentGroupRows(w: String): Vector[ExportRow] =
    Vector(
      ExportRow(
        windowCols(w) ++ Map(
          "componentId" -> t(componentOf(w)),
          "componentSize" -> i(researchersIn(w).size.toLong),
          "representativeResearcherId" -> t(researchersIn(w).min),
          "methodVersion" -> t(ComponentsVersion),
          "provenance" -> structProv(
            provenance(componentOf(w), "spark.components", ComponentsVersion)
          )
        )
      )
    )

  def crossEdgeRows(w: String): Vector[ExportRow] =
    crossEdges(w).map { case ((a, x), ws) =>
      val e = coauthorEdgeId(a, x, w)
      val years = ws.map(workInfo(_)._2)
      ExportRow(
        windowCols(w) ++ Map(
          "edgeId" -> t(e),
          "researcherA" -> t(a),
          "communityA" -> t(communityOf(w, a)),
          "researcherB" -> t(x),
          "communityB" -> t(communityOf(w, x)),
          "jointPublicationCount" -> i(ws.size.toLong),
          "firstCollaborationYear" -> i(years.min.toLong),
          "lastCollaborationYear" -> i(years.max.toLong),
          "methodVersion" -> t(CommunitiesVersion),
          "provenance" -> structProv(provenance(e, "spark.communities", CommunitiesVersion))
        )
      )
    }

  def supportRows(w: String): Vector[ExportRow] =
    pairsIn(w).flatMap { case ((a, x), ws) =>
      val e = coauthorEdgeId(a, x, w)
      ws.map { work =>
        ExportRow(
          windowCols(w) ++ Map(
            "edgeId" -> t(e),
            "researcherA" -> t(a),
            "researcherB" -> t(x),
            "workId" -> t(work),
            "year" -> i(workInfo(work)._2.toLong),
            "title" -> t(workInfo(work)._1),
            "supportSchemaVersion" -> t("spark-coauthor-edge-support-v2"),
            "provenance" -> CellValue.Struct(
              structProv(provenance(mention(work, 1), "spark.graph", CoauthorPolicy)) match {
                case CellValue.Struct(fs) => fs + ("sourceDataset" -> t(SourceType.Dblp.wire))
                case _                    => Map.empty
              }
            )
          )
        )
      }
    }

  // ---- Table specs

  final case class Spec(
      table: String,
      keyColumns: Vector[String],
      columns: Vector[(String, String)],
      pk: String,
      sk: String,
      rows: String => Vector[ExportRow]
  )

  private def flatSpec(
      table: String,
      prefix: String,
      fields: Vector[(String, String)],
      rows: (String, String) => ExportRow
  ) =
    Spec(
      table,
      Vector("researcherId"),
      Vector(
        "window" -> "string",
        "researcherId" -> "string",
        s"${prefix}schemaVersion" -> "string"
      ) ++
        fields.map { case (n, ty) => (prefix + n) -> ty } ++ flatProvColumns.map { case (n, ty) =>
          (prefix + n) -> ty
        },
      "researcherId",
      "window",
      w => researchersIn(w).map(rows(w, _))
    )

  private val windowTypes =
    Vector("window" -> "string", "windowStartYear" -> "int", "windowEndYear" -> "int")

  val FlatSpecs: Vector[Spec] = Vector(
    flatSpec(
      "researcher-collaboration-stats-flat",
      "stats_",
      Vector(
        "metricVersion" -> "string",
        "publicationCount" -> "bigint",
        "distinctCoauthorCount" -> "bigint",
        "totalCoauthorOccurrences" -> "bigint",
        "averageCoauthorsPerPaper" -> "double",
        "maximumCoauthorsOnOnePaper" -> "bigint",
        "weightedDegree" -> "double",
        "maximumCoauthorsWorkIds" -> "string",
        "maximumCoauthorsWorkCount" -> "bigint",
        "maximumCoauthorsWorkIdsTruncated" -> "boolean"
      ),
      statsRow
    ),
    flatSpec(
      "researcher-components-flat",
      "component_",
      Vector(
        "methodVersion" -> "string",
        "componentId" -> "string",
        "componentSize" -> "bigint",
        "representativeResearcherId" -> "string"
      ),
      componentRow
    ),
    flatSpec(
      "researcher-communities-flat",
      "community_",
      Vector(
        "methodVersion" -> "string",
        "communityId" -> "string",
        "communitySize" -> "bigint",
        "representativeResearcherId" -> "string",
        "propagationLabel" -> "string",
        "componentId" -> "string"
      ),
      communityRow
    ),
    flatSpec(
      "researcher-bridge-metrics-flat",
      "bridge_",
      Vector(
        "metricVersion" -> "string",
        "bridgeMeasure" -> "string",
        "communityId" -> "string",
        "degree" -> "bigint",
        "crossCommunityDegree" -> "bigint",
        "participationCoefficient" -> "double",
        "distinctCommunitiesConnected" -> "bigint"
      ),
      bridgeRow
    ),
    flatSpec(
      "researcher-coreness-flat",
      "coreness_",
      Vector("methodVersion" -> "string", "degree" -> "int", "coreness" -> "int"),
      corenessRow
    )
  )

  val OtherSpecs: Vector[Spec] = Vector(
    Spec(
      "researcher-metric-rankings",
      Vector("metric", "rank"),
      Vector(
        "window" -> "string",
        "rankingKey" -> "string",
        "rank" -> "int",
        "metric" -> "string",
        "researcherId" -> "string",
        "value" -> "string",
        "valueLong" -> "bigint",
        "valueDouble" -> "double",
        "competitionRank" -> "int",
        "tieCount" -> "bigint",
        "tieExtendsBeyondTopK" -> "boolean",
        "rankedCount" -> "bigint",
        "topK" -> "int",
        "sourceTable" -> "string",
        "sourceColumn" -> "string",
        "metricVersion" -> "string",
        "rankingSchemaVersion" -> "string"
      ) ++ flatProvColumns,
      "rankingKey",
      "rank",
      rankingRows
    ),
    Spec(
      "communities",
      Vector("communityId"),
      windowTypes ++ Vector(
        "communityId" -> "string",
        "communitySize" -> "bigint",
        "representativeResearcherId" -> "string",
        "componentId" -> "string",
        "internalEdgeCount" -> "bigint",
        "crossCommunityEdgeCount" -> "bigint",
        "methodVersion" -> "string",
        "provenance" -> StructType
      ),
      "communityId",
      "window",
      communityGroupRows
    ),
    Spec(
      "components",
      Vector("componentId"),
      windowTypes ++ Vector(
        "componentId" -> "string",
        "componentSize" -> "bigint",
        "representativeResearcherId" -> "string",
        "methodVersion" -> "string",
        "provenance" -> StructType
      ),
      "componentId",
      "window",
      componentGroupRows
    ),
    Spec(
      "cross-community-edges",
      Vector("researcherA", "researcherB"),
      windowTypes ++ Vector(
        "edgeId" -> "string",
        "researcherA" -> "string",
        "communityA" -> "string",
        "researcherB" -> "string",
        "communityB" -> "string",
        "jointPublicationCount" -> "bigint",
        "firstCollaborationYear" -> "int",
        "lastCollaborationYear" -> "int",
        "methodVersion" -> "string",
        "provenance" -> StructType
      ),
      "edgeId",
      "window",
      crossEdgeRows
    ),
    Spec(
      "coauthor-edge-support",
      Vector("edgeId", "workId"),
      windowTypes ++ Vector(
        "edgeId" -> "string",
        "researcherA" -> "string",
        "researcherB" -> "string",
        "workId" -> "string",
        "year" -> "int",
        "title" -> "string",
        "supportSchemaVersion" -> "string",
        "provenance" -> StructType
      ),
      "edgeId",
      "workId",
      supportRows
    ),
    // A registration-only table: path tables are not served.
    Spec(
      "path-queries",
      Vector("queryId"),
      Vector("queryId" -> "string", "status" -> "string", "window" -> "string"),
      "queryId",
      "window",
      w => Vector(ExportRow(Map("queryId" -> t(s"q-$w"), "status" -> t("FOUND"), "window" -> t(w))))
    )
  )

  val Specs: Vector[Spec] = FlatSpecs ++ OtherSpecs

  final case class ServingRun(
      manifest: DynamoDbLoadManifest,
      files: Map[String, Array[Byte]],
      rows: Map[(String, String), Vector[ExportRow]]
  ) {
    def directory(): InMemoryRunDirectory = {
      val m = mutable.LinkedHashMap.empty[String, Array[Byte]]
      files.foreach { case (k, v) => m(k) = v.clone() }
      m(LoadManifest.relativePath(LoadTarget.DynamoDb)) =
        TestSupport.utf8(upickle.default.write[LoadManifest](manifest, indent = 2))
      m(manifest.runManifest) =
        TestSupport.utf8(Wire.encode(SparkRunFixture.build().runManifest) + "\n")
      new InMemoryRunDirectory(m)
    }
  }

  /** An ExportTable (with JSON Lines copy) for `rows` of `spec`. */
  def table(
      spec: Spec,
      rows: Map[(String, String), Vector[ExportRow]],
      files: mutable.Map[String, Array[Byte]],
      windows: Vector[String] = Windows
  ): ExportTable = {
    val counts = windows
      .map(w => w -> rows.getOrElse((spec.table, w), Vector.empty).size.toLong)
      .filter(_._2 > 0)
      .toMap
    val parquet =
      windows.zipWithIndex.filter { case (w, _) => counts.contains(w) }.map { case (w, ix) =>
        val body = TestSupport.utf8(s"${spec.table} parquet $w")
        val p = SparkRunFixture.filePath(spec.table, w, ix)
        files(p) = body
        ExportFile(p, body.length.toLong, TestSupport.sha(body))
      }
    val tb = ExportTable(
      spec.table,
      spec.table,
      "parquet",
      "window",
      spec.keyColumns,
      uniqueKey = true,
      counts.values.sum,
      counts,
      0L,
      spec.columns.map { case (n, ty) => ExportColumn(n, ty) },
      parquet.size.toLong,
      parquet.map(_.bytes).sum,
      ExportTable.checksumOf(parquet),
      parquet
    )
    JsonLinesFixtures.withCopy(tb, rows, files)
  }

  def allRows(specs: Vector[Spec] = Specs): Map[(String, String), Vector[ExportRow]] =
    specs.flatMap(s => Windows.map(w => (s.table, w) -> s.rows(w))).toMap

  /** The v2 DynamoDB manifest for `rows` (defaults: every table, Spark's rows). */
  def build(
      rows: Map[(String, String), Vector[ExportRow]] = allRows(),
      specs: Vector[Spec] = Specs
  ): ServingRun = {
    val files = mutable.LinkedHashMap.empty[String, Array[Byte]]
    val items = specs.map(s => DynamoDbItemMapping(table(s, rows, files), s.pk, s.sk, Some(0L)))
    val manifest = DynamoDbLoadManifest(
      SchemaVersions.LoadManifestV2,
      Run,
      SparkRunFixture.Snapshot,
      SparkRunFixture.Stage,
      SparkRunFixture.CodeVersion,
      Windows,
      "the directory that holds this _reports folder",
      "_reports/run-manifest.json",
      "_reports/reproduction-manifest.json",
      "Serving tables.",
      items
    )
    ServingRun(manifest, files.toMap, rows)
  }

  def servingHocon(overrides: String = ""): String =
    s"""scholarchain.storage-loader.serving {
       |  tables {
       |    researcher-metrics = "ResearcherMetrics"
       |    collaboration-groups = "CollaborationGroups"
       |    metric-rankings = "MetricRankings"
       |    coauthor-edge-support = "CoauthorEdgeSupport"
       |    serving-catalog = "ServingCatalog"
       |  }
       |  load { max-rows-per-window = 100 }
       |  read {
       |    run-id = "$Run"
       |    timeout-ms = 2000
       |    max-concurrent-reads = 4
       |    max-queued-reads = 8
       |    max-result-limit = 20
       |    max-researchers-per-read = 10
       |    max-neighbor-scan-edges = 10
       |    max-neighbor-edge-ids = 1
       |    max-catalog-windows = 10
       |    max-label-bytes = 256
       |  }
       |}
       |$overrides
       |""".stripMargin

  def config(overrides: String = "") = ConfigFactory.parseString(servingHocon(overrides)).resolve()

  private def ok[A](e: Either[Vector[String], A]): A =
    e.fold(m => throw new IllegalStateException(m.mkString("; ")), identity)
  def tables(overrides: String = ""): ServingTableNames =
    ServingTableNames.resolve("test-", ok(ServingSettings.tables(config(overrides))))
  def loadSettings(overrides: String = ""): ServingLoadSettings = ok(
    ServingSettings.load(config(overrides))
  )
  def readSettings(overrides: String = ""): ServingReadSettings = ok(
    ServingSettings.read(config(overrides))
  )
}

/** A store wrapper that sleeps before every call (timeout tests). */
final class SlowItemStore(underlying: ItemStore, delayMillis: Long) extends ItemStore {
  private def slow[A](a: => A): A = { Thread.sleep(delayMillis); a }
  def get(table: String, key: ItemKey) = slow(underlying.get(table, key))
  def putIf(table: String, item: Item, condition: Condition) =
    underlying.putIf(table, item, condition)
  def updateIf(
      table: String,
      key: ItemKey,
      set: Map[String, AttributeValue],
      condition: Condition
  ) =
    underlying.updateIf(table, key, set, condition)
  def batchPut(table: String, items: Vector[Item]) = underlying.batchPut(table, items)
  def query(
      table: String,
      schema: KeySchema,
      pk: String,
      prefix: Option[String],
      limit: Int,
      after: Option[ItemKey]
  ) =
    slow(underlying.query(table, schema, pk, prefix, limit, after))
}

/** A DynamoDB loader and reader over one in-memory store with the core and serving tables. */
final class ServingEnv(readOverrides: String = "", maxRowsPerWindow: Option[Int] = None) {
  val dynamo = new DynamoEnv()
  val limits: DynamoDbLimits = dynamo.limits
  val tables: ServingTableNames = ServingFixtures.tables()
  val schemas: Map[String, KeySchema] =
    dynamo.schemas ++ ServingTables.all.map(d => ServingTables.nameOf(d, tables) -> d.keys)
  val store = new InMemoryItemStore(schemas, limits.batchWriteMaxItems)
  val writer = new ConditionalItemWriter(store, dynamo.retrier, limits)
  val registry = new ArtifactRegistryTable(store, dynamo.names.artifactRegistry, writer, limits)
  val ledger = new InMemoryLedger
  val rowSource: ExportRowSource = new JsonLinesFixtures.Reader().source
  val loadSettings: ServingLoadSettings =
    maxRowsPerWindow.fold(ServingFixtures.loadSettings())(n => ServingLoadSettings(n))
  val loader = new DynamoDbManifestLoader(
    registry,
    dynamo.names.artifactRegistry,
    dynamo.settings,
    ledger,
    Some(ItemKeyScan(rowSource, ItemKeyScanSettings(1000))),
    Some(new ServingRowLoader(writer, rowSource, tables, loadSettings))
  )
  val read: ServingReadSettings = ServingFixtures.readSettings(readOverrides)
  val portLimits: CollaborationReadLimits = read.limits(dynamo.settings.neptune.maxPathDepth)

  def reads(
      over: ItemStore = store,
      timeoutMillis: Long = read.timeoutMillis
  ): DynamoDbCollaborationReads =
    new DynamoDbCollaborationReads(
      over,
      tables,
      read,
      portLimits,
      limits.queryPageLimit,
      dynamo.retrier,
      new ReadDeadline(timeoutMillis, read.maxConcurrentReads, read.maxQueuedReads)
    )

  def items(d: scholarchain.storage.items.TableDefinition): Vector[Item] =
    store.items(ServingTables.nameOf(d, tables))
}
