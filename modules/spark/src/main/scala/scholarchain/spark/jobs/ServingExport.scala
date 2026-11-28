package scholarchain.spark.jobs

import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.{functions => F, Column, DataFrame}
import scholarchain.core.{CollaborationMetric, MetricValue}
import scholarchain.spark.Windows
import scholarchain.spark.FreshJoins._

/**
 * Serving tables (Phase 9): typed, flat projections of the written metric tables for the RESEARCHER
 * node properties in Neptune and the DynamoDB item tables, and the bounded per-window metric
 * rankings. Part of job 11 (producer [[scholarchain.spark.Producers.Export]]), built only from the
 * written Parquet tables (read back like job 10), so every value is a written value. No metric is
 * computed anew: the flat tables rename, copy, and encode columns; the rankings order copied
 * values.
 *
 * Why flat copies instead of changing the metric tables: the analytic tables keep their Phase 6
 * columns, because job 10 evidence pointers, the RAG metric-store mapping, and the run reports cite
 * them by (table, column). The flat tables hold the same rows (one per source row; checked by
 * [[parity]]), with:
 *
 *   - every column scalar ([[ScalarTypes]]: string, int, bigint, double, boolean), because Neptune
 *     openCypher CSV knows only String, Int, Long, Double, and Bool, and the storage loader refuses
 *     a node-property table with any other column type;
 *   - every column other than `window` and `researcherId` prefixed with the table's [[FlatTable]]
 *     prefix (`stats_`, `component_`, `community_`, `bridge_`, `coreness_`), because the loader
 *     attaches every node-property column to one RESEARCHER node and refuses a property name that
 *     another mapping already uses (the five metric tables shared `metricVersion`,
 *     `windowStartYear`, `communityId`, `degree`, and others);
 *   - the provenance struct flattened to eight prefixed string columns ([[ProvenanceFields]],
 *     `derivedFrom` as a JSON array string, encoding [[ListEncoding]]); a null struct stays null;
 *   - the one list column (`maximumCoauthorsWorkIds`) as a JSON array string ([[ListEncoding]]),
 *     already bounded by `scholarchain.spark.max-responsible-work-ids` in job 3, with its full
 *     count (`stats_maximumCoauthorsWorkCount`) and a truncation flag;
 *   - no `windowStartYear` / `windowEndYear`: `window` (`YYYY-YYYY`, inclusive, the partition
 *     column and DynamoDB sort key) names the window, as in `researcher-identity`;
 *   - a `<prefix>schemaVersion` column holding the table's schema version.
 *
 * Values are copied exactly (no rounding, no cast except where named: none in the flat tables;
 * `coreness` widened from int to bigint in the rankings' `valueLong`).
 *
 * Partitioning and shuffles: each flat table is a projection of one written table (no shuffle
 * before the write's repartition by (window, researcherId)); the list and provenance encodings are
 * per-row UDFs. Rankings: see [[rankings]]. Nothing is cached or checkpointed (the inputs are the
 * written Parquet files).
 */
object ServingExport {

  /** Same list encoding as `researcher-identity`: compact JSON arrays written by ujson. */
  val ListEncoding: String = ResearcherIdentityExport.ListEncoding

  /** Column types a node property or a DynamoDB scalar attribute can hold exactly. */
  val ScalarTypes: Set[String] = Set("string", "int", "bigint", "double", "boolean")

  /**
   * Property names the Neptune loader reserves on every node (storage `GraphRecords.Name`, `RunId`,
   * `Snapshot`, `MetricsWindow`); no node-property column may use them.
   */
  val ReservedNodePropertyNames: Set[String] = Set("name", "runId", "snapshot", "metricsWindow")

  /** The property name rule of the Neptune CSV writer (storage `NeptuneCsv.PropertyName`). */
  val PropertyNamePattern: String = "[A-Za-z][A-Za-z0-9_]*"

  /** Provenance struct fields (core `Provenance` order) and their flat column names. */
  val ProvenanceFields: Vector[(String, String)] = Vector(
    "schemaVersion" -> "provenanceSchemaVersion",
    "sourceDataset" -> "provenanceSourceDataset",
    "sourceRecordId" -> "provenanceSourceRecordId",
    "snapshot" -> "provenanceSnapshot",
    "runId" -> "provenanceRunId",
    "producer" -> "provenanceProducer",
    "policyVersion" -> "provenancePolicyVersion",
    "derivedFrom" -> "provenanceDerivedFrom"
  )

  private val W = Windows.Label

  /** A list of strings, in its given order, as a JSON array string; null stays null. */
  def encodeListOrNull(xs: Seq[String]): String =
    if (xs == null) null else ResearcherIdentityExport.encodeOrdered(xs)

  private def encodedList(c: Column): Column = {
    val encode = F.udf((xs: Seq[String]) => encodeListOrNull(xs))
    encode(c)
  }

  /** The eight flat provenance columns of `struct`, named `<prefix><flat name>`. */
  def flatProvenance(prefix: String, struct: String = "provenance"): Seq[Column] =
    ProvenanceFields.map { case (field, flat) =>
      val c = F.col(s"$struct.$field")
      (if (field == "derivedFrom") encodedList(c) else c).as(prefix + flat)
    }

  def provenanceColumnTypes(prefix: String): Vector[(String, String)] =
    ProvenanceFields.map { case (_, flat) => (prefix + flat) -> "string" }

  /** One copied column: its name without the prefix, its Spark SQL type, and its expression. */
  final case class Field(name: String, sparkType: String, expr: Column)

  private def same(name: String, sparkType: String): Field = Field(name, sparkType, F.col(name))

  /**
   * A flat RESEARCHER table: one row per row of `source`, columns `window`, `researcherId`,
   * `<prefix>schemaVersion`, the fields (prefixed), and the flat provenance (prefixed).
   */
  final case class FlatTable(
      table: String,
      source: String,
      prefix: String,
      schemaVersion: String,
      fields: Vector[Field]
  ) {

    /** Column names and Spark SQL types, in table order (Parquet reads put `window` last). */
    def columns: Vector[(String, String)] =
      Vector(W -> "string", "researcherId" -> "string", (prefix + "schemaVersion") -> "string") ++
        fields.map(f => (prefix + f.name) -> f.sparkType) ++ provenanceColumnTypes(prefix)

    def build(src: DataFrame): DataFrame = {
      val out = src.select(
        (Seq(
          F.col(W),
          F.col("researcherId"),
          F.lit(schemaVersion).as(prefix + "schemaVersion")
        ) ++ fields.map(f => f.expr.as(prefix + f.name)) ++ flatProvenance(prefix)): _*
      )
      requireColumns(table, out, columns)
      out
    }
  }

  val StatsFlat: FlatTable = FlatTable(
    "researcher-collaboration-stats-flat",
    "researcher-collaboration-stats",
    "stats_",
    "spark-researcher-collaboration-stats-flat-v1",
    Vector(
      same("metricVersion", "string"),
      same("publicationCount", "bigint"),
      same("distinctCoauthorCount", "bigint"),
      same("totalCoauthorOccurrences", "bigint"),
      same("averageCoauthorsPerPaper", "double"),
      same("maximumCoauthorsOnOnePaper", "bigint"),
      same("weightedDegree", "double"),
      Field("maximumCoauthorsWorkIds", "string", encodedList(F.col("maximumCoauthorsWorkIds"))),
      same("maximumCoauthorsWorkCount", "bigint"),
      Field(
        "maximumCoauthorsWorkIdsTruncated",
        "boolean",
        F.col("maximumCoauthorsWorkCount") > F.size(F.col("maximumCoauthorsWorkIds"))
      )
    )
  )

  val ComponentsFlat: FlatTable = FlatTable(
    "researcher-components-flat",
    "researcher-components",
    "component_",
    "spark-researcher-components-flat-v1",
    Vector(
      same("methodVersion", "string"),
      same("componentId", "string"),
      same("componentSize", "bigint"),
      same("representativeResearcherId", "string")
    )
  )

  val CommunitiesFlat: FlatTable = FlatTable(
    "researcher-communities-flat",
    "researcher-communities",
    "community_",
    "spark-researcher-communities-flat-v1",
    Vector(
      same("methodVersion", "string"),
      same("communityId", "string"),
      same("communitySize", "bigint"),
      same("representativeResearcherId", "string"),
      same("propagationLabel", "string"),
      same("componentId", "string")
    )
  )

  val BridgeFlat: FlatTable = FlatTable(
    "researcher-bridge-metrics-flat",
    "researcher-bridge-metrics",
    "bridge_",
    "spark-researcher-bridge-metrics-flat-v1",
    Vector(
      same("metricVersion", "string"),
      same("bridgeMeasure", "string"),
      same("communityId", "string"),
      same("degree", "bigint"),
      same("crossCommunityDegree", "bigint"),
      same("participationCoefficient", "double"),
      same("distinctCommunitiesConnected", "bigint")
    )
  )

  val CorenessFlat: FlatTable = FlatTable(
    "researcher-coreness-flat",
    "researcher-coreness",
    "coreness_",
    "spark-researcher-coreness-flat-v1",
    Vector(same("methodVersion", "string"), same("degree", "int"), same("coreness", "int"))
  )

  val FlatTables: Vector[FlatTable] =
    Vector(StatsFlat, ComponentsFlat, CommunitiesFlat, BridgeFlat, CorenessFlat)

  val FlatResearcherTables: Vector[String] = FlatTables.map(_.table)

  // ---- Rankings

  val RankingsTable = "researcher-metric-rankings"
  val RankingsSchemaVersion = "spark-researcher-metric-rankings-v1"

  /** The DynamoDB partition key of a ranking row: `<metric token>#<window>`. */
  val RankingKeyColumn = "rankingKey"

  /**
   * Where a researcher-level metric's value is read: table, value column, and the column naming the
   * metric's definition version. BRIDGE_SCORE is `participationCoefficient` of job 7 (the one
   * bridge measure that is a score, a Double in [0, 1)); job 7's other measure,
   * `crossCommunityDegree`, is a count and is not ranked under BRIDGE_SCORE.
   */
  final case class RankedMetric(
      metric: CollaborationMetric,
      sourceTable: String,
      valueColumn: String,
      versionColumn: String
  )

  private val Stats = "researcher-collaboration-stats"

  val RankedMetrics: Vector[RankedMetric] = Vector(
    RankedMetric(CollaborationMetric.PublicationCount, Stats, "publicationCount", "metricVersion"),
    RankedMetric(
      CollaborationMetric.DistinctCoauthorCount,
      Stats,
      "distinctCoauthorCount",
      "metricVersion"
    ),
    RankedMetric(
      CollaborationMetric.TotalCoauthorOccurrences,
      Stats,
      "totalCoauthorOccurrences",
      "metricVersion"
    ),
    RankedMetric(
      CollaborationMetric.AverageCoauthorsPerPaper,
      Stats,
      "averageCoauthorsPerPaper",
      "metricVersion"
    ),
    RankedMetric(
      CollaborationMetric.MaximumCoauthorsOnOnePaper,
      Stats,
      "maximumCoauthorsOnOnePaper",
      "metricVersion"
    ),
    RankedMetric(CollaborationMetric.WeightedDegree, Stats, "weightedDegree", "metricVersion"),
    RankedMetric(
      CollaborationMetric.ComponentSize,
      "researcher-components",
      "componentSize",
      "methodVersion"
    ),
    RankedMetric(
      CollaborationMetric.BridgeScore,
      "researcher-bridge-metrics",
      "participationCoefficient",
      "metricVersion"
    ),
    RankedMetric(CollaborationMetric.Coreness, "researcher-coreness", "coreness", "methodVersion")
  )

  /**
   * Empty when [[RankedMetrics]] names exactly core `CollaborationMetric.researcherLevel`, in
   * order.
   */
  def rankedMetricProblems: Vector[String] = {
    val mapped = RankedMetrics.map(_.metric)
    val core = CollaborationMetric.researcherLevel
    (if (mapped != core)
       Vector(
         s"ranked metrics ${mapped.map(_.wire).mkString(",")} != core researcherLevel " +
           core.map(_.wire).mkString(",")
       )
     else Vector.empty) ++
      RankedMetrics.filter(_.metric.communityLevel).map(m => s"${m.metric.wire} is community-level")
  }

  val RankingsColumns: Vector[(String, String)] = Vector(
    W -> "string",
    RankingKeyColumn -> "string",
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
  ) ++ provenanceColumnTypes("")

  private val longValue = F.udf((v: Long) => MetricValue.ofLong(v))
  private val doubleValue =
    F.udf((v: Double) => MetricValue.ofDouble(v).fold(_ => null: String, s => s))

  /**
   * The `researcher-metric-rankings` table: for every researcher-level metric of core
   * (`CollaborationMetric.researcherLevel`, mapped by [[RankedMetrics]]) and every window, the
   * first `topK` researchers by value descending, then researcher ID ascending (Spark binary string
   * order, equal to Java `String` order for the ASCII stable IDs).
   *
   * Population: the rows of the metric's source table in the window whose value is not null (every
   * researcher of the window for components, bridges, coreness; researchers with at least one valid
   * AUTHORED work for job 3; `participationCoefficient` is null, so unranked, for a researcher
   * without coauthors). `rankedCount` is the population size.
   *
   * Columns ([[RankingsColumns]], schema [[RankingsSchemaVersion]] also in `rankingSchemaVersion`):
   *   - `window`; `rankingKey` = `<metric>#<window>` (DynamoDB partition key); `rank` (int, 1 ..
   *     min(topK, rankedCount), unique per key: the position in the order above, DynamoDB sort
   *     key); `metric` (core wire token); `researcherId`.
   *   - `value`: the exact stored value in core `MetricValue` canonical form (`ofLong`, or
   *     `ofDouble`: the exact decimal expansion of the double, no rounding); `valueLong` (bigint,
   *     integral metrics, null otherwise; coreness widened from int) and `valueDouble` (double,
   *     other metrics, null otherwise) hold the same value typed.
   *   - Ties are explicit: `competitionRank` (int, 1 + the number of researchers of the population
   *     with a strictly greater value), `tieCount` (bigint, researchers of the population with
   *     exactly this value, inside or outside the top K), `tieExtendsBeyondTopK` (competitionRank +
   *     tieCount - 1 > topK: some researchers with this value are cut off; their order inside the
   *     tie is by researcher ID only, not by merit).
   *   - `rankedCount`, `topK` (the bound used), `sourceTable` and `sourceColumn` (where the value
   *     is read), `metricVersion` (the source row's metric or method version).
   *   - the source row's provenance, flattened (`provenance*`, unprefixed).
   *
   * Partitioning and shuffles: the nine projections are unioned (narrow); the canonical value is a
   * per-row UDF; the position is `row_number` over (window, metric) ordered as above with the
   * filter `rank <= topK`, which Spark 3.5 plans as a window group limit (a partial top K per
   * partition before the shuffle by (window, metric)); the tie counts aggregate by (window, metric,
   * value) and the population by (window, metric) (two shuffles), joined to the top rows; the
   * competition rank is a window by (window, metric, value) over the top rows only. One count
   * checks that every value has a canonical form (a NaN or infinite double fails the run).
   */
  def rankings(written: Map[String, DataFrame], topK: Int): DataFrame = {
    require(topK >= 1, s"rankings.top-k must be >= 1, got $topK")
    val problems = rankedMetricProblems
    if (problems.nonEmpty) throw new IllegalStateException(problems.mkString("; "))
    val parts = RankedMetrics.map { m =>
      val src = written(m.sourceTable)
      val t = src.schema(m.valueColumn).dataType.simpleString
      val integral = m.metric.integral
      if ((integral && !Set("int", "bigint").contains(t)) || (!integral && t != "double"))
        throw new IllegalStateException(
          s"${m.metric.wire}: ${m.sourceTable}.${m.valueColumn} is $t, not " +
            (if (integral) "an integer" else "a double")
        )
      val v = F.col(m.valueColumn)
      src
        .where(v.isNotNull)
        .select(
          F.col(W),
          F.lit(m.metric.wire).as("metric"),
          F.col("researcherId"),
          (if (integral) longValue(v.cast("long")) else doubleValue(v)).as("value"),
          (if (integral) v.cast("long") else F.lit(null).cast("long")).as("valueLong"),
          (if (integral) F.lit(null).cast("double") else v).as("valueDouble"),
          F.lit(m.sourceTable).as("sourceTable"),
          F.lit(m.valueColumn).as("sourceColumn"),
          F.col(m.versionColumn).as("metricVersion"),
          F.col("provenance")
        )
    }
    val all = parts.reduce(_ unionByName _)
    val nonCanonical = all.where(F.col("value").isNull).count()
    if (nonCanonical > 0)
      throw new IllegalStateException(
        s"$nonCanonical metric value(s) have no canonical MetricValue form (not finite)"
      )
    val byValue = Seq(F.col("valueLong").desc_nulls_last, F.col("valueDouble").desc_nulls_last)
    val position =
      Window.partitionBy(W, "metric").orderBy((byValue :+ F.col("researcherId").asc): _*)
    val top = all.withColumn("rank", F.row_number().over(position)).where(F.col("rank") <= topK)
    val ties = all.groupBy(W, "metric", "value").agg(F.count(F.lit(1)).as("tieCount"))
    val population = all.groupBy(W, "metric").agg(F.count(F.lit(1)).as("rankedCount"))
    val out = top
      .joinFresh(ties, Seq(W, "metric", "value"))
      .joinFresh(population, Seq(W, "metric"))
      .withColumn("competitionRank", F.min("rank").over(Window.partitionBy(W, "metric", "value")))
      .select(
        (Seq(
          F.col(W),
          F.concat(F.col("metric"), F.lit("#"), F.col(W)).as(RankingKeyColumn),
          F.col("rank"),
          F.col("metric"),
          F.col("researcherId"),
          F.col("value"),
          F.col("valueLong"),
          F.col("valueDouble"),
          F.col("competitionRank"),
          F.col("tieCount"),
          (F.col("competitionRank") + F.col("tieCount") - 1 > topK).as("tieExtendsBeyondTopK"),
          F.col("rankedCount"),
          F.lit(topK).as("topK"),
          F.col("sourceTable"),
          F.col("sourceColumn"),
          F.col("metricVersion"),
          F.lit(RankingsSchemaVersion).as("rankingSchemaVersion")
        ) ++ flatProvenance("")): _*
      )
    requireColumns(RankingsTable, out, RankingsColumns)
    out
  }

  // ---- Registry

  /** The serving tables and their key columns (unique within a window), in write order. */
  val TableKeys: Vector[(String, Seq[String])] =
    FlatResearcherTables.map(_ -> Seq("researcherId")) :+ (RankingsTable -> Seq("metric", "rank"))

  /** Builds every serving table from the written tables (nothing is written here). */
  def build(written: Map[String, DataFrame], topK: Int): Map[String, DataFrame] =
    FlatTables.map(t => t.table -> t.build(written(t.source))).toMap +
      (RankingsTable -> rankings(written, topK))

  /** Schema version and exact column list of every versioned export table (for reports). */
  def tableSchemas: Vector[(String, String, Vector[(String, String)])] =
    FlatTables.map(t => (t.table, t.schemaVersion, t.columns)) ++ Vector(
      (RankingsTable, RankingsSchemaVersion, RankingsColumns),
      (
        ResearcherIdentityExport.Table,
        ResearcherIdentityExport.SchemaVersion,
        ResearcherIdentityExport.Columns
      )
    )

  /**
   * Rows of each written flat table and of its source table (all windows). They must be equal: the
   * flat table is a projection of its source.
   */
  def parity(written: Map[String, DataFrame]): Map[String, (Long, Long)] =
    FlatTables.map(t => t.table -> (written(t.table).count() -> written(t.source).count())).toMap

  /** Fails unless `df` has exactly `expected` (name, Spark SQL type) columns, in order. */
  def requireColumns(table: String, df: DataFrame, expected: Vector[(String, String)]): Unit = {
    val actual = df.schema.fields.toVector.map(f => f.name -> f.dataType.simpleString)
    if (actual != expected)
      throw new IllegalStateException(
        s"$table columns differ from its declared schema: got " +
          actual.map { case (n, t) => s"$n:$t" }.mkString(",") + "; expected " +
          expected.map { case (n, t) => s"$n:$t" }.mkString(",")
      )
  }

  /**
   * Problems of a set of node-property tables of one node type, as the Neptune loader would see
   * them: every column other than `idColumn` and `partitionColumn` becomes a property of the node,
   * so each such column must be scalar, have a valid and unreserved name, and appear in only one
   * table. Empty when the tables can be loaded together.
   */
  def nodePropertyProblems(
      tables: Vector[(String, Vector[(String, String)])],
      idColumn: String,
      partitionColumn: String
  ): Vector[String] = {
    val props = tables.flatMap { case (t, cols) =>
      cols.filterNot(c => c._1 == idColumn || c._1 == partitionColumn).map(c => (t, c._1, c._2))
    }
    val repeated = props.groupBy(_._2).toVector.sortBy(_._1).collect {
      case (n, xs) if xs.size > 1 => s"property $n is in ${xs.map(_._1).mkString(", ")}"
    }
    val nonScalar = props.collect {
      case (t, n, ty) if !ScalarTypes.contains(ty) => s"$t.$n is $ty, not a scalar type"
    }
    val badNames = props.collect {
      case (t, n, _) if !n.matches(PropertyNamePattern) => s"$t.$n is not $PropertyNamePattern"
      case (t, n, _) if ReservedNodePropertyNames.contains(n) => s"$t.$n is a reserved name"
    }
    val missingId = tables.collect {
      case (t, cols) if !cols.exists(_._1 == idColumn) => s"$t has no $idColumn column"
    }
    repeated ++ nonScalar ++ badNames ++ missingId
  }
}
