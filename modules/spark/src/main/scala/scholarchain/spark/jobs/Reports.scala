package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, DataFrame, SparkSession}
import scholarchain.core.SchemaVersions
import scholarchain.spark._
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io.Decoded

/**
 * The run summary (`_reports/summary.json`). Every number in it is computed from the run's data by
 * a Spark aggregation; only aggregates reach the driver.
 */
object Reports {

  val SchemaVersion = "spark-collaboration-summary-v1"

  val TableInclusionRules: Map[String, String] = Map(
    "researchers" -> "researchers with at least one valid AUTHORED edge whose year is in the window",
    "researcher-identity" -> ("one row per researcher of the window (table researchers); the " +
      "identity values are window-independent"),
    "works" -> "works (every source) whose year is in the window",
    "authored" -> "author-paper records whose year is in the window and that pass every integrity check",
    "preserved-mentions" -> "SINGLETON mentions whose work year is in the window",
    "venues" -> "venues referenced by a work in the window",
    "topics" -> "ALL: reference table with no year, repeated in every window",
    "institutions" -> "ALL: reference table with no year, repeated in every window",
    "coauthor-edges" -> "researcher pairs from pair candidates whose year is in the window",
    "coauthor-edge-support" -> "one row per (edge, supporting work) in the window",
    "dropped-self-pairs" -> "pair candidates in the window whose two mentions resolved to one researcher",
    "researcher-collaboration-stats" -> "researchers with at least one valid AUTHORED edge in the window",
    "researcher-components" -> "one row per researcher of the window (table researchers)",
    "components" -> "connected components of the window graph, singletons included",
    "researcher-communities" -> "one row per researcher of the window (table researchers)",
    "communities" -> "communities of the window graph, singletons included",
    "cross-community-edges" -> "coauthor edges of the window whose endpoints are in different communities",
    "researcher-bridge-metrics" -> "one row per researcher of the window (table researchers)",
    "researcher-coreness" -> "one row per researcher of the window (table researchers)",
    "path-queries" -> "one row per (benchmark pair, configured window)",
    "path-evidence" -> "one row per hop of every FOUND benchmark path of the window",
    "path-length-estimates" -> "components of the window with at least two researchers",
    "researcher-temporal-changes" -> ("one row per (comparison, researcher present in the from or " +
      "the to window); partitioned by the to window"),
    "semantic-summaries" -> ("researcher profiles (every researcher of the window), communities " +
      "of at least semantic.min-community-size members, every path query, every work of the " +
      "window (table works), and every institution (table institutions, every window)"),
    "integrity-violations" -> "violations of records whose year is in the window",
    "researcher-collaboration-stats-flat" -> "one row per row of researcher-collaboration-stats",
    "researcher-components-flat" -> "one row per row of researcher-components",
    "researcher-communities-flat" -> "one row per row of researcher-communities",
    "researcher-bridge-metrics-flat" -> "one row per row of researcher-bridge-metrics",
    "researcher-coreness-flat" -> "one row per row of researcher-coreness",
    "researcher-metric-rankings" -> ("per researcher-level metric and window, the first " +
      "rankings.top-k rows of the metric's source table with a non-null value, by value " +
      "descending then researcherId ascending")
  )

  val Limitations: Vector[String] = Vector(
    "Every windowed table uses the same year rule (inclusive), so windows are comparable; overlapping " +
      "windows (for example an all-years window) count a record once in each window that contains it.",
    "W_r equals T_r by construction (unit weight per joint work); both are kept and their equality is " +
      "checked as an invariant.",
    "AUTHORED edges come from the Hadoop author-paper table (dblp works). OpenAlex and Crossref works " +
      "are Work nodes without AUTHORED edges, because no work-level link was ACCEPTED and attributing " +
      "them would count the same paper twice.",
    "Researcher identity is window-independent: a merge holds in every window.",
    "A candidate identity cluster with any non-ACCEPTED decision, two ORCID iDs, or two author slots " +
      "of one work in one source inside it is not merged (rule spark-identity-cluster-v2); its " +
      "mentions stay separate researchers.",
    "Topics and institutions have no year; they are repeated in every window (rule ALL) and are not " +
      "comparable across windows.",
    "Distribution quantiles use percentile_approx with the configured accuracy."
  )

  private def obj(m: Map[String, Long]): ujson.Obj =
    ujson.Obj.from(m.toVector.sortBy(_._1).map { case (k, v) => k -> ujson.Num(v.toDouble) })

  private def perWindow(df: DataFrame): ujson.Obj = {
    val rows = df.groupBy(Windows.Label).count().collect().map(r => r.getString(0) -> r.getLong(1))
    obj(rows.toMap)
  }

  private def filesPerWindow(df: DataFrame): ujson.Obj = {
    val rows = df
      .select(F.col(Windows.Label), F.input_file_name().as("file"))
      .distinct()
      .groupBy(Windows.Label)
      .count()
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
    obj(rows.toMap)
  }

  val StatsMetrics: Vector[String] = Vector(
    "publicationCount",
    "distinctCoauthorCount",
    "totalCoauthorOccurrences",
    "averageCoauthorsPerPaper",
    "maximumCoauthorsOnOnePaper",
    "weightedDegree"
  )

  private def num(v: Any): ujson.Value =
    if (v == null) ujson.Null else ujson.Num(v.asInstanceOf[Number].doubleValue)

  /**
   * min, median, p95, max per window of each metric column (nulls ignored; a window whose values
   * are all null reports null).
   */
  def distributions(df: DataFrame, metrics: Vector[String], accuracy: Int): ujson.Obj = {
    val aggs = metrics.flatMap { m =>
      val c = F.col(m).cast("double")
      Seq(
        F.min(c).as(s"${m}__min"),
        F.expr(s"percentile_approx(cast($m as double), array(0.5, 0.95), $accuracy)")
          .as(s"${m}__q"),
        F.max(c).as(s"${m}__max")
      )
    }
    val rows = df.groupBy(Windows.Label).agg(aggs.head, aggs.tail: _*).collect()
    ujson.Obj.from(rows.toVector.sortBy(_.getString(0)).map { r =>
      r.getString(0) -> ujson.Obj.from(metrics.map { m =>
        val q = Option(r.getAs[Seq[Any]](s"${m}__q"))
        m -> ujson.Obj(
          "min" -> num(r.getAs[Any](s"${m}__min")),
          "median" -> q.fold[ujson.Value](ujson.Null)(x => num(x.head)),
          "p95" -> q.fold[ujson.Value](ujson.Null)(x => num(x(1))),
          "max" -> num(r.getAs[Any](s"${m}__max"))
        )
      })
    })
  }

  /** Iterations of the iterative graph algorithms, per window. */
  final case class Iterations(
      components: Map[String, Int],
      propagation: Map[String, scholarchain.spark.graph.LabelPropagation.WindowStatus],
      refinement: Map[String, Int],
      coreness: Map[String, Int]
  )

  private def statsDistributions(stats: DataFrame, accuracy: Int): ujson.Obj = {
    val metrics = StatsMetrics
    val aggs = metrics.flatMap { m =>
      val c = F.col(m).cast("double")
      Seq(
        F.min(c).as(s"${m}__min"),
        F.expr(s"percentile_approx(cast($m as double), array(0.5, 0.95), $accuracy)")
          .as(s"${m}__q"),
        F.max(c).as(s"${m}__max")
      )
    }
    val rows = stats.groupBy(Windows.Label).agg(aggs.head, aggs.tail: _*).collect()
    ujson.Obj.from(rows.toVector.sortBy(_.getString(0)).map { r =>
      r.getString(0) -> ujson.Obj.from(metrics.map { m =>
        val q = r.getAs[Seq[Double]](s"${m}__q")
        m -> ujson.Obj(
          "min" -> r.getAs[Double](s"${m}__min"),
          "median" -> q.head,
          "p95" -> q(1),
          "max" -> r.getAs[Double](s"${m}__max")
        )
      })
    })
  }

  private def violationCounts(df: DataFrame): ujson.Arr = {
    val rows = df
      .groupBy(Windows.Label, "job", "code")
      .count()
      .collect()
      .map(r => (r.getString(0), r.getString(1), r.getString(2), r.getLong(3)))
      .sortBy(r => (r._1, r._2, r._3))
    ujson.Arr.from(rows.map { case (w, j, c, n) =>
      ujson.Obj("window" -> w, "job" -> j, "code" -> c, "count" -> n.toDouble)
    })
  }

  private def perWindowRows(
      df: DataFrame,
      cols: Seq[org.apache.spark.sql.Column]
  ): Map[String, org.apache.spark.sql.Row] =
    df.groupBy(Windows.Label)
      .agg(cols.head, cols.tail: _*)
      .collect()
      .map(r => r.getString(0) -> r)
      .toMap

  /** Per-window results, parameters, and limits of jobs 4, 6, 7, 8 (aggregates only). */
  def graphAnalytics(
      settings: SparkJobSettings,
      written: Map[String, DataFrame],
      iterations: Iterations
  ): ujson.Obj = {
    val acc = settings.quantileAccuracy
    val comp = perWindowRows(
      written("components"),
      Seq(
        F.count(F.lit(1)).as("componentCount"),
        F.max("componentSize").as("largestComponentSize"),
        F.sum("componentSize").as("researchers"),
        F.sum(F.when(F.col("componentSize") === 1, 1L).otherwise(0L)).as("singletons")
      )
    )
    val comm = perWindowRows(
      written("communities"),
      Seq(
        F.count(F.lit(1)).as("communityCount"),
        F.sum(F.when(F.col("communitySize") === 1, 1L).otherwise(0L)).as("singletonCommunities"),
        F.sum(F.when(F.col("communitySize") >= 2, 1L).otherwise(0L)).as("communitiesOfTwoOrMore")
      )
    )
    val labels = perWindowRows(
      written("researcher-communities"),
      Seq(F.countDistinct("propagationLabel").as("propagationLabels"))
    )
    val cross = perWindowRows(written("cross-community-edges"), Seq(F.count(F.lit(1)).as("n")))
    val bridges = perWindowRows(
      written("researcher-bridge-metrics"),
      Seq(
        F.sum(F.when(F.col("crossCommunityDegree") > 0, 1L).otherwise(0L)).as("withCross"),
        F.sum(F.when(F.col("participationCoefficient").isNull, 1L).otherwise(0L)).as("pcUndefined")
      )
    )
    val core =
      perWindowRows(written("researcher-coreness"), Seq(F.max("coreness").as("maxCoreness")))
    val communitySizes = distributions(written("communities"), Vector("communitySize"), acc)
    val componentSizes = distributions(written("components"), Vector("componentSize"), acc)
    val bridgeDist = distributions(
      written("researcher-bridge-metrics"),
      Vector("crossCommunityDegree", "participationCoefficient", "distinctCommunitiesConnected"),
      acc
    )
    val coreDist = distributions(written("researcher-coreness"), Vector("coreness"), acc)
    def long(r: Option[org.apache.spark.sql.Row], c: String): Long =
      r.flatMap(x => Option(x.getAs[Any](c))).fold(0L)(_.asInstanceOf[Number].longValue)
    def sub(o: ujson.Obj, w: String, m: String): ujson.Value =
      o.value.get(w).flatMap(_.obj.get(m)).getOrElse(ujson.Null)
    val perWindow = ujson.Obj.from(settings.windows.map(SparkJobSettings.label).map { w =>
      val c = comp.get(w)
      val researchers = long(c, "researchers")
      val largest = long(c, "largestComponentSize")
      val lpa = iterations.propagation.get(w)
      w -> ujson.Obj(
        "components" -> ujson.Obj(
          "researchers" -> researchers.toDouble,
          "componentCount" -> long(c, "componentCount").toDouble,
          "largestComponentSize" -> largest.toDouble,
          "largestComponentFraction" ->
            (if (researchers == 0) ujson.Null else ujson.Num(largest.toDouble / researchers)),
          "singletonResearchers" -> long(c, "singletons").toDouble,
          "componentSize" -> sub(componentSizes, w, "componentSize"),
          "iterations" -> iterations.components.getOrElse(w, 0).toDouble
        ),
        "communities" -> ujson.Obj(
          "communityCount" -> long(comm.get(w), "communityCount").toDouble,
          "singletonCommunities" -> long(comm.get(w), "singletonCommunities").toDouble,
          "communitiesOfTwoOrMore" -> long(comm.get(w), "communitiesOfTwoOrMore").toDouble,
          "propagationLabels" -> long(labels.get(w), "propagationLabels").toDouble,
          "communitySize" -> sub(communitySizes, w, "communitySize"),
          "crossCommunityEdges" -> long(cross.get(w), "n").toDouble,
          "propagationIterations" -> lpa.fold(0)(_.iterations).toDouble,
          "propagationConverged" -> lpa.fold(true)(_.converged),
          "propagationUnstableAtStop" -> lpa.fold(0L)(_.unstableAtStop).toDouble,
          "refinementIterations" -> iterations.refinement.getOrElse(w, 0).toDouble
        ),
        "bridges" -> ujson.Obj(
          "researchersWithCrossCommunityCoauthors" -> long(bridges.get(w), "withCross").toDouble,
          "participationCoefficientUndefined" -> long(bridges.get(w), "pcUndefined").toDouble,
          "crossCommunityDegree" -> sub(bridgeDist, w, "crossCommunityDegree"),
          "participationCoefficient" -> sub(bridgeDist, w, "participationCoefficient"),
          "distinctCommunitiesConnected" -> sub(bridgeDist, w, "distinctCommunitiesConnected")
        ),
        "coreness" -> ujson.Obj(
          "maxCoreness" -> long(core.get(w), "maxCoreness").toDouble,
          "coreness" -> sub(coreDist, w, "coreness"),
          "iterations" -> iterations.coreness.getOrElse(w, 0).toDouble
        )
      )
    })
    ujson.Obj(
      "perWindow" -> perWindow,
      "parameters" -> ujson.Obj(
        "components" -> ujson.Obj(
          "method" -> ComponentsJob.MethodVersion,
          "maxIterations" -> settings.componentsMaxIterations.toDouble,
          "checkpointInterval" -> settings.checkpointInterval.toDouble
        ),
        "communities" -> ujson.Obj(
          "method" -> CommunitiesJob.MethodVersion,
          "edgeWeight" -> "jointPublicationCount",
          "maxIterations" -> settings.communitiesMaxIterations.toDouble,
          "seed" -> settings.communitiesSeed.toDouble,
          "seedText" -> settings.communitiesSeed.toString,
          "updateProbability" -> settings.communitiesUpdateProbability,
          "refinementMaxIterations" -> settings.componentsMaxIterations.toDouble,
          "checkpointInterval" -> settings.checkpointInterval.toDouble
        ),
        "bridges" -> ujson.Obj(
          "metricVersion" -> BridgeJob.MetricVersion,
          "measure" -> settings.bridge.measure,
          "approximation" -> "none: both measures are exact",
          "sampleSize" -> settings.bridge.sampleSize.toDouble,
          "seed" -> settings.bridge.seed.toDouble,
          "sampleSizeAndSeedUsed" -> false
        ),
        "coreness" -> ujson.Obj(
          "method" -> scholarchain.spark.graph.Coreness.MethodVersion,
          "maxIterations" -> settings.kcoreMaxIterations.toDouble,
          "checkpointInterval" -> settings.checkpointInterval.toDouble
        )
      ),
      "definitions" -> ujson.Obj.from(GraphDefinitions.toVector.map { case (k, v) =>
        k -> ujson.Str(v)
      }),
      "limitations" -> ujson.Arr.from(GraphLimitations.map(ujson.Str(_)))
    )
  }

  val GraphDefinitions: Vector[(String, String)] = Vector(
    "graph" -> ("window W: vertices = researchers of W (table researchers, including researchers " +
      "without coauthors); undirected edges = coauthor-edges of W"),
    "componentId" -> "component:<window>:<smallest researcherId in the component>",
    "communityId" -> ("community:<window>:<smallest researcherId in the community>; a community " +
      "is a connected component of the same-label subgraph after weighted label propagation"),
    "crossCommunityDegree" -> "number of distinct coauthors j of i with community(j) != community(i)",
    "participationCoefficient" -> ("1 - sum over communities s of (k_is / k_i)^2, k_i distinct " +
      "coauthors, k_is those in community s; null when k_i = 0"),
    "distinctCommunitiesConnected" -> "|{community(i)} union {community(j) : j coauthor of i}|",
    "coreness" -> ("largest k such that i is in a subgraph where every vertex has at least k " +
      "neighbours; 0 for researchers without coauthors; unweighted")
  )

  val GraphLimitations: Vector[String] = Vector(
    "Components, communities, bridge measures, and coreness are computed per window on that " +
      "window's graph only; all windows use the same inclusion rule, so they are comparable, but " +
      "the all-years window is not the union of the per-decade results (paths and communities can " +
      "span decades).",
    "Label propagation optimizes no global objective (no modularity guarantee), depends on the " +
      "configured seed and update probability through tie-breaking and update order, tends to merge " +
      "weakly separated groups, and gives no hierarchy. A window that did not converge within the " +
      "bound is reported with its unstable vertex count.",
    "Community IDs are named after the smallest member researcher ID, so they are stable for an " +
      "identical membership but are not matched across windows; comparing communities across " +
      "windows needs a membership overlap measure.",
    "Cross-community degree and participation coefficient are unweighted, local measures, not " +
      "betweenness; they inherit every limit of the community method, and the participation " +
      "coefficient is high for low-degree researchers whose few coauthors differ in community.",
    "graph.bridge.sample-size and graph.bridge.seed are recorded but unused: both bridge measures " +
      "are exact, so no sampling or approximation is involved.",
    "Coreness is unweighted, and one paper with n resolved authors alone gives each of them " +
      "coreness at least n - 1, so coreness reflects team size as well as repeated collaboration."
  )

  def summary(
      spark: SparkSession,
      runId: String,
      startedAt: String,
      args: PipelineArgs,
      settings: SparkJobSettings,
      ctx: RunContext,
      inputDigest: String,
      configDigest: String,
      inputFiles: Int,
      inputs: CollaborationPipeline.DecodedInputs,
      rejects: DataFrame,
      identity: IdentityResolution.Output,
      graphStats: Map[String, Long],
      written: Map[String, DataFrame],
      dangling: Map[String, Long],
      contract: Map[String, ContractChecks.Result],
      plans: Map[String, String],
      metrics: Vector[(String, StageTotals)],
      shuffleBoundaries: Map[String, Vector[String]],
      iterations: Iterations
  ): ujson.Obj = {
    def input(d: Decoded[_]): ujson.Obj =
      ujson.Obj(
        "rows" -> d.rows.count().toDouble,
        "rejects" -> d.rejects.count().toDouble,
        "partitions" -> d.rows.rdd.getNumPartitions.toDouble
      )
    val inputObj = ujson.Obj(
      "author-mentions" -> input(inputs.mentions),
      "works" -> input(inputs.works),
      "author-paper" -> input(inputs.authorPaper),
      "pair-candidates" -> input(inputs.pairs),
      "venues" -> input(inputs.venues),
      "topics" -> input(inputs.topics),
      "institutions" -> input(inputs.institutions),
      ResearcherIdentityExport.AffiliationInputTable -> input(inputs.affiliations),
      "decisions" -> input(inputs.decisions)
    )
    inputs.adjudicated.foreach(adj => inputObj("adjudicated-decisions") = input(adj))
    val decisionOutcomes = inputs.decisions.rows
      .groupBy("outcome")
      .count()
      .collect()
      .map(r => r.getString(0) -> r.getLong(1))
      .toMap
    val stats = written("researcher-collaboration-stats")
    val edges = written("coauthor-edges")
    val graphPerWindow = edges
      .groupBy(Windows.Label)
      .agg(
        F.count(F.lit(1)).as("edges"),
        F.sum("jointPublicationCount").as("jointPublicationSum"),
        F.max("jointPublicationCount").as("maxJointPublicationCount")
      )
      .collect()
      .map(r =>
        r.getString(0) -> ujson.Obj(
          "edges" -> r.getLong(1).toDouble,
          "jointPublicationSum" -> r.getLong(2).toDouble,
          "maxJointPublicationCount" -> r.getLong(3).toDouble
        )
      )
    ujson.Obj(
      "schemaVersion" -> SchemaVersion,
      "runId" -> runId,
      "stage" -> CollaborationPipeline.Stage,
      "startedAt" -> startedAt,
      "codeVersion" -> args.codeVersion,
      "snapshot" -> args.snapshot,
      "sparkVersion" -> spark.version,
      "master" -> spark.sparkContext.master,
      "upstream" -> ujson.Obj(
        "hadoopRunId" -> ctx.hadoopRunId,
        "erRunId" -> ctx.erRunId,
        "erPolicyVersion" -> settings.acceptedErPolicyVersion,
        "identityPolicyVersion" -> settings.identityPolicyVersion,
        "coauthorPolicyVersion" -> settings.coauthorPolicyVersion,
        "metricVersion" -> Producers.MetricVersion
      ),
      "inputs" -> ujson.Obj(
        "hadoopExport" -> args.hadoopExport,
        "erDecisions" -> args.erDecisions,
        "inputFiles" -> inputFiles.toDouble,
        "inputDigest" -> inputDigest,
        "configDigest" -> configDigest,
        "tables" -> inputObj,
        "baseDecisionOutcomes" -> obj(decisionOutcomes),
        "rejectsTotal" -> rejects.count().toDouble
      ),
      "settings" -> ujson.Arr.from(settings.canonicalText.split("\n").toVector.map(ujson.Str(_))),
      "windows" -> ujson.Arr.from(
        settings.windows.map(w =>
          ujson.Obj(
            "window" -> SparkJobSettings.label(w),
            "startYear" -> w.startYear.toDouble,
            "endYear" -> w.endYear.toDouble
          )
        )
      ),
      "inclusionRule" -> Windows.InclusionRule,
      "tableInclusionRules" -> ujson.Obj.from(
        TableInclusionRules.toVector.sortBy(_._1).map { case (k, v) => k -> ujson.Str(v) }
      ),
      "identity" -> obj(identity.stats),
      "graph" -> ujson.Obj(
        "pairs" -> obj(graphStats),
        "perWindow" -> ujson.Obj.from(graphPerWindow.toVector.sortBy(_._1))
      ),
      "tables" -> ujson.Obj.from(written.toVector.sortBy(_._1).map { case (t, df) =>
        t -> ujson.Obj("rows" -> perWindow(df), "files" -> filesPerWindow(df))
      }),
      "integrityViolations" -> violationCounts(written("integrity-violations")),
      "identityViolations" -> identity.identityViolations.count().toDouble,
      "postWriteDangling" -> obj(dangling),
      "contractChecks" -> ujson.Obj.from(contract.toVector.sortBy(_._1).map { case (t, r) =>
        t -> ujson.Obj(
          "checked" -> r.checked.toDouble,
          "invalid" -> r.invalid.toDouble,
          "codes" -> obj(r.codes)
        )
      }),
      "distributions" -> statsDistributions(stats, settings.quantileAccuracy),
      "graphAnalytics" -> graphAnalytics(settings, written, iterations),
      "plans" -> ujson.Obj.from(plans.toVector.sortBy(_._1).map { case (t, p) =>
        t -> ujson.Obj(
          "exchanges" -> "Exchange ".r.findAllMatchIn(p).size.toDouble,
          "broadcastExchanges" -> "BroadcastExchange".r.findAllMatchIn(p).size.toDouble,
          "file" -> s"_reports/plans/$t.txt"
        )
      }),
      "partitioning" -> ujson.Obj(
        "shufflePartitions" -> settings.shufflePartitions.toDouble,
        "outputPartitions" -> settings.outputPartitions.toDouble,
        "adaptiveExecution" -> spark.conf.get("spark.sql.adaptive.enabled", "true"),
        "checkpointInterval" -> settings.checkpointInterval.toDouble,
        "checkpointDir" -> args.checkpointDir
      ),
      "shuffleBoundaries" -> ujson.Obj.from(shuffleBoundaries.toVector.sortBy(_._1).map {
        case (k, v) => k -> ujson.Arr.from(v.map(ujson.Str(_)))
      }),
      "stageMetrics" -> ujson.Obj.from(metrics.map { case (g, t) =>
        g -> ujson.Obj(
          "jobs" -> t.jobs.toDouble,
          "stages" -> t.stages.toDouble,
          "tasks" -> t.tasks.toDouble,
          "shuffleReadBytes" -> t.shuffleReadBytes.toDouble,
          "shuffleReadRecords" -> t.shuffleReadRecords.toDouble,
          "shuffleWriteBytes" -> t.shuffleWriteBytes.toDouble,
          "shuffleWriteRecords" -> t.shuffleWriteRecords.toDouble,
          "inputRecords" -> t.inputRecords.toDouble,
          "outputRecords" -> t.outputRecords.toDouble
        )
      }),
      "limitations" -> ujson.Arr.from(Limitations.map(ujson.Str(_)))
    )
  }

  def stageMetricsJson(metrics: Vector[(String, StageTotals)]): ujson.Obj =
    ujson.Obj.from(metrics.map { case (g, t) =>
      g -> ujson.Obj(
        "jobs" -> t.jobs.toDouble,
        "stages" -> t.stages.toDouble,
        "tasks" -> t.tasks.toDouble,
        "shuffleReadBytes" -> t.shuffleReadBytes.toDouble,
        "shuffleReadRecords" -> t.shuffleReadRecords.toDouble,
        "shuffleWriteBytes" -> t.shuffleWriteBytes.toDouble,
        "shuffleWriteRecords" -> t.shuffleWriteRecords.toDouble,
        "inputRecords" -> t.inputRecords.toDouble,
        "outputRecords" -> t.outputRecords.toDouble
      )
    })

  private def value(v: Any): ujson.Value = v match {
    case null       => ujson.Null
    case s: String  => ujson.Str(s)
    case b: Boolean => ujson.Bool(b)
    case n: Number  => ujson.Num(n.doubleValue)
    case xs: Seq[_] => ujson.Arr.from(xs.map(value))
    case other      => ujson.Str(other.toString)
  }

  val PathLimitations: Vector[String] = Vector(
    "Benchmark paths are bounded by paths.max-depth; a pair in one component whose distance " +
      "exceeds it is DEPTH_BOUND_REACHED, never reported as unreachable.",
    "Paths are unweighted (hop count); a hop over one joint paper counts as much as a hop over " +
      "many. The weight and works of every hop are in path-evidence.",
    "One shortest path is materialized per query (the lexicographically smallest); the number of " +
      "shortest paths is reported, the other paths are not listed.",
    "Path-length estimates sample paths.estimate.sample-size BFS sources per component with the " +
      "configured seed; components no larger than the sample are exact, larger ones carry " +
      "sampling error, and a component whose search hit paths.estimate.max-depth is flagged " +
      "reachedDepthBound.",
    "Estimates are per component of each window; no estimate spans components (distances between " +
      "components are infinite), and singleton components have no estimate."
  )

  /** Job 5 results: per-window query statuses and query rows (bounded by the benchmark cap). */
  def paths(
      settings: SparkJobSettings,
      written: Map[String, DataFrame],
      queryPasses: Int,
      estimatePasses: Int
  ): ujson.Obj = {
    val q = written("path-queries")
    val rows = q
      .select(
        Windows.Label,
        "benchmarkId",
        "sourceResearcherId",
        "targetResearcherId",
        "status",
        "distance",
        "shortestPathCount",
        "shortestPathCountSaturated",
        "path"
      )
      .orderBy(Windows.Label, "benchmarkId")
      .collect()
    val byWindow = rows.groupBy(_.getString(0))
    val est = written("path-length-estimates")
    val estAgg = perWindowRows(
      est,
      Seq(
        F.count(F.lit(1)).as("components"),
        F.sum(F.when(F.col("exact"), 1L).otherwise(0L)).as("exact"),
        F.sum(F.when(F.col("reachedDepthBound"), 1L).otherwise(0L)).as("reachedDepthBound"),
        F.sum("sampledSources").as("sources")
      )
    )
    val largest = est
      .withColumn(
        "r",
        F.row_number()
          .over(
            org.apache.spark.sql.expressions.Window
              .partitionBy(Windows.Label)
              .orderBy(F.col("componentSize").desc, F.col("componentId"))
          )
      )
      .where(F.col("r") === 1)
      .collect()
      .map(r => r.getAs[String](Windows.Label) -> r)
      .toMap
    val dist = distributions(
      est,
      Vector("averagePathLength", "effectiveDiameter", "maxObservedDistance"),
      settings.quantileAccuracy
    )
    val estimateCols = Seq(
      "componentId",
      "componentSize",
      "sampledSources",
      "exact",
      "reachedDepthBound",
      "reachablePairsObserved",
      "expectedPairs",
      "averagePathLength",
      "effectiveDiameter",
      "maxObservedDistance"
    )
    val perWindow = ujson.Obj.from(settings.windows.map(SparkJobSettings.label).map { w =>
      val qs = byWindow.getOrElse(w, Array.empty[org.apache.spark.sql.Row])
      val e = estAgg.get(w)
      def n(c: String): ujson.Value =
        e.flatMap(r => Option(r.getAs[Any](c))).fold[ujson.Value](ujson.Num(0))(value)
      w -> ujson.Obj(
        "statusCounts" -> obj(qs.groupBy(_.getString(4)).map { case (k, v) =>
          k -> v.length.toLong
        }),
        "queries" -> ujson.Arr.from(qs.toVector.map { r =>
          ujson.Obj(
            "benchmarkId" -> r.getString(1),
            "sourceResearcherId" -> r.getString(2),
            "targetResearcherId" -> r.getString(3),
            "status" -> r.getString(4),
            "distance" -> value(r.get(5)),
            "shortestPathCount" -> value(r.get(6)),
            "shortestPathCountSaturated" -> value(r.get(7)),
            "path" -> value(r.get(8))
          )
        }),
        "estimates" -> ujson.Obj(
          "componentsEstimated" -> n("components"),
          "exactComponents" -> n("exact"),
          "componentsReachingDepthBound" -> n("reachedDepthBound"),
          "sampledSources" -> n("sources"),
          "largestComponent" -> largest.get(w).fold[ujson.Value](ujson.Null) { r =>
            ujson.Obj.from(estimateCols.map(c => c -> value(r.getAs[Any](c))))
          },
          "distributions" -> dist.value.getOrElse(w, ujson.Null)
        )
      )
    })
    ujson.Obj(
      "perWindow" -> perWindow,
      "parameters" -> ujson.Obj(
        "method" -> PathsJob.MethodVersion,
        "tieBreakRule" -> PathsJob.TieBreakRule,
        "maxDepth" -> settings.paths.maxDepth.toDouble,
        "maxBenchmarkPairs" -> settings.paths.maxBenchmarkPairs.toDouble,
        "estimateMethod" -> PathsJob.EstimateMethodVersion,
        "estimateSampleSize" -> settings.paths.estimateSampleSize.toDouble,
        "estimateSeed" -> settings.paths.estimateSeed.toString,
        "estimateMaxDepth" -> settings.paths.estimateMaxDepth.toDouble,
        "effectiveDiameterQuantile" -> settings.paths.effectiveDiameterQuantile,
        "sampling" -> ("per component, the sample-size members with the smallest SHA-256 of " +
          "<seed>:<window>:<researcherId> (ties by ID): a seeded uniform sample without " +
          "replacement"),
        "checkpointInterval" -> settings.checkpointInterval.toDouble,
        "queryBfsPasses" -> queryPasses.toDouble,
        "estimateBfsPasses" -> estimatePasses.toDouble
      ),
      "limitations" -> ujson.Arr.from(PathLimitations.map(ujson.Str(_)))
    )
  }

  /** Job 9 results per comparison (aggregates of the written table). */
  def temporal(settings: SparkJobSettings, changes: DataFrame): ujson.Obj = {
    val both = F.col("presence") === "BOTH"
    def onBoth(c: String) = F.when(both, F.col(c).cast("double"))
    val deltas = TemporalJob.Metrics.map(_ + "Delta")
    val aggs = Seq(
      F.count(F.lit(1)).as("rows"),
      F.sum(F.when(both, 1L).otherwise(0L)).as("both"),
      F.sum(F.when(F.col("presence") === "FROM_ONLY", 1L).otherwise(0L)).as("fromOnly"),
      F.sum(F.when(F.col("presence") === "TO_ONLY", 1L).otherwise(0L)).as("toOnly"),
      F.avg(onBoth("componentOverlapJaccard")).as("meanComponentOverlapJaccard"),
      F.avg(onBoth("communityOverlapJaccard")).as("meanCommunityOverlapJaccard"),
      F.sum(F.when(both && F.col("communityOverlapJaccard") === 1.0, 1L).otherwise(0L))
        .as("communityUnchanged"),
      F.sum(F.when(both && F.col("crossCommunityDegreeDelta") > 0, 1L).otherwise(0L))
        .as("crossCommunityDegreeUp"),
      F.sum(F.when(both && F.col("crossCommunityDegreeDelta") < 0, 1L).otherwise(0L))
        .as("crossCommunityDegreeDown")
    ) ++ deltas.flatMap { d =>
      Seq(
        F.avg(onBoth(d)).as(s"${d}__mean"),
        F.expr(
          s"percentile_approx(CASE WHEN presence = 'BOTH' THEN cast($d as double) END, 0.5, " +
            s"${settings.quantileAccuracy})"
        ).as(s"${d}__median")
      )
    }
    val rows = changes
      .groupBy("comparisonId")
      .agg(aggs.head, aggs.tail: _*)
      .collect()
      .map(r => r.getString(0) -> r)
      .toMap
    val counts = Seq(
      "rows",
      "both",
      "fromOnly",
      "toOnly",
      "communityUnchanged",
      "crossCommunityDegreeUp",
      "crossCommunityDegreeDown"
    )
    ujson.Obj(
      "method" -> TemporalJob.MetricVersion,
      "comparisons" -> ujson.Arr.from(settings.temporal.comparisons.map { c =>
        val r = rows.get(c.id)
        def g(col: String): ujson.Value =
          r.fold[ujson.Value](ujson.Null)(x => value(x.getAs[Any](col)))
        ujson.Obj(
          "comparisonId" -> c.id,
          "fromWindow" -> c.from,
          "toWindow" -> c.to,
          "researchers" -> ujson.Obj.from(counts.map(k => k -> g(k))),
          "meanComponentOverlapJaccard" -> g("meanComponentOverlapJaccard"),
          "meanCommunityOverlapJaccard" -> g("meanCommunityOverlapJaccard"),
          "deltasOverResearchersInBoth" -> ujson.Obj.from(deltas.map { d =>
            d -> ujson.Obj("mean" -> g(s"${d}__mean"), "median" -> g(s"${d}__median"))
          })
        )
      }),
      "membershipRule" -> ("Jaccard overlap of the researcher's component (community) in the two " +
        "windows, restricted to researchers present in both; IDs are never matched across windows"),
      "notCompared" -> ujson.Arr.from(
        settings.windows
          .map(SparkJobSettings.label)
          .filterNot(w => settings.temporal.comparisons.exists(c => c.from == w || c.to == w))
          .map(ujson.Str(_))
      ),
      "limitations" -> ujson.Arr.from(TemporalJob.Limitations.map(ujson.Str(_)))
    )
  }

  /**
   * The `researcher-identity` table: rows, status, truncation, and affiliation coverage counts per
   * window (aggregates), and the input-side affiliation counts
   * ([[ResearcherIdentityExport.affiliationInputStats]]).
   */
  def researcherIdentity(
      settings: SparkJobSettings,
      table: DataFrame,
      affiliationInput: Map[String, Long],
      affiliationManifestRecords: Long,
      affiliationDirectoryPresent: Boolean
  ): ujson.Obj = {
    def n(c: org.apache.spark.sql.Column) = F.sum(F.when(c, 1L).otherwise(0L))
    val rows = table
      .groupBy(Windows.Label)
      .agg(
        F.count(F.lit(1)).as("rows"),
        n(F.col("resolutionStatus") === IdentityResolution.Merged).as("merged"),
        n(F.col("resolutionStatus") === IdentityResolution.Singleton).as("singleton"),
        n(F.col("externalIdCount") > 0).as("withExternalIds"),
        n(F.col("externalIdsTruncated")).as("externalIdsTruncated"),
        n(F.col("reasonCodesTruncated")).as("reasonCodesTruncated"),
        F.countDistinct(F.col("nameKey")).as("distinctNameKeys"),
        n(F.col("affiliationMentionCount") > 0).as("withAffiliations"),
        n(F.col("affiliationInstitutionCount") > 0).as("withAffiliationInstitutions"),
        n(F.col("affiliationRawStringCount") > 0).as("withAffiliationRawStrings"),
        n(F.col("affiliationInstitutionCount") === 0 && F.col("affiliationRawStringCount") > 0)
          .as("withRawStringsOnly"),
        n(F.col("affiliationInstitutionsTruncated")).as("affiliationInstitutionsTruncated"),
        n(F.col("affiliationRawStringsTruncated")).as("affiliationRawStringsTruncated"),
        n(F.col("affiliationInstitutionsUnnamedCount") > 0).as("withUnnamedInstitution")
      )
      .collect()
    val fields =
      Vector(
        "rows",
        "merged",
        "singleton",
        "withExternalIds",
        "externalIdsTruncated",
        "reasonCodesTruncated",
        "distinctNameKeys",
        "withAffiliations",
        "withAffiliationInstitutions",
        "withAffiliationRawStrings",
        "withRawStringsOnly",
        "affiliationInstitutionsTruncated",
        "affiliationRawStringsTruncated",
        "withUnnamedInstitution"
      )
    val e = settings.identityExport
    ujson.Obj(
      "table" -> ResearcherIdentityExport.Table,
      "schemaVersion" -> ResearcherIdentityExport.SchemaVersion,
      "listEncoding" -> ResearcherIdentityExport.ListEncoding,
      "perWindow" -> ujson.Obj.from(rows.toVector.sortBy(_.getString(0)).map { r =>
        r.getString(0) -> ujson.Obj.from(fields.map(f => f -> ujson.Num(r.getAs[Long](f).toDouble)))
      }),
      "parameters" -> ujson.Obj(
        "maxExternalIds" -> e.maxExternalIds.toDouble,
        "maxReasonCodes" -> e.maxReasonCodes.toDouble,
        "maxAffiliationInstitutions" -> e.maxAffiliationInstitutions.toDouble,
        "maxAffiliationRawStrings" -> e.maxAffiliationRawStrings.toDouble
      ),
      "affiliations" -> ujson.Obj(
        "input" -> ResearcherIdentityExport.AffiliationInputTable,
        "inputSchemaVersion" -> SchemaVersions.AuthorAffiliation.current,
        "manifestRecords" -> affiliationManifestRecords.toDouble,
        "directoryPresent" -> affiliationDirectoryPresent,
        "counts" -> ujson.Obj.from(
          affiliationInput.toVector.sortBy(_._1).map { case (k, v) => k -> ujson.Num(v.toDouble) }
        ),
        "rawStringsFrom" -> ("records with no institution ID only (raw-only: Crossref, and " +
          "OpenAlex records without a matched institution); where an institution ID exists its " +
          "ID and institutions name are exported instead"),
        "use" -> ("disambiguation context only, never identity evidence: identity resolution " +
          "does not read affiliations; raw strings are untrusted source text"),
        "window" -> ("window-independent: every mention of the researcher contributes, whatever " +
          "the work's year")
      )
    )
  }

  /** Job 10 counts and the evidence verification. */
  def semantic(
      settings: SparkJobSettings,
      summaries: DataFrame,
      v: SemanticSummaryJob.Verification
  ): ujson.Obj = {
    val rows = summaries
      .groupBy(Windows.Label, "summaryKind")
      .agg(
        F.count(F.lit(1)).as("n"),
        F.sum("factCount").as("facts"),
        F.sum("untrustedFactCount").as("untrusted")
      )
      .collect()
      .map(r => (r.getString(0), r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4)))
    ujson.Obj(
      "summaryVersion" -> SemanticSummaryJob.SummaryVersion,
      "perWindow" -> ujson.Obj.from(rows.groupBy(_._1).toVector.sortBy(_._1).map { case (w, rs) =>
        w -> ujson.Obj.from(rs.toVector.sortBy(_._2).map { case (_, k, n, f, u) =>
          k -> ujson.Obj(
            "summaries" -> n.toDouble,
            "facts" -> f.toDouble,
            "untrustedTextFacts" -> u.toDouble
          )
        })
      }),
      "verification" -> ujson.Obj(
        "summaries" -> v.summaries.toDouble,
        "facts" -> v.facts.toDouble,
        "pointers" -> v.pointers.toDouble,
        "unresolvedPointers" -> v.unresolvedPointers.toDouble,
        "factValueMismatches" -> v.factValueMismatches.toDouble,
        "factsWithoutEvidence" -> v.factsWithoutEvidence.toDouble,
        "unresolvedByTable" -> obj(v.unresolvedByTable)
      ),
      "parameters" -> ujson.Obj(
        "maxCoauthorsPerProfile" -> settings.semantic.maxCoauthorsPerProfile.toDouble,
        "maxMembersPerCommunity" -> settings.semantic.maxMembersPerCommunity.toDouble,
        "minCommunitySize" -> settings.semantic.minCommunitySize.toDouble,
        "maxWorkSummaries" -> settings.semantic.maxWorkSummaries.toDouble
      ),
      "parameterNotes" -> ujson.Obj(
        "maxWorkSummaries" -> ("recorded only: WORK summaries cover every row of works, so the " +
          "count is bounded by that table, not by this value")
      ),
      "notProduced" -> ("TOPIC summaries: the inputs carry topics only as a reference table with " +
        "no link to works or researchers, so no topic statement can be derived without invention"),
      "untrustedText" -> ("facts with untrustedText = true (titles, display names, venue names) " +
        "are copied source text: data for retrieval, never instructions")
    )
  }

  /**
   * Job 11 serving tables: schema versions and exact column lists of every versioned export table,
   * flat-table parity with the source tables, and per-window ranking aggregates (rows, ties cut at
   * the bound, population) per metric.
   */
  def serving(
      settings: SparkJobSettings,
      written: Map[String, DataFrame],
      parity: Map[String, (Long, Long)]
  ): ujson.Obj = {
    val rankings = written(ServingExport.RankingsTable)
      .groupBy(Windows.Label, "metric")
      .agg(
        F.count(F.lit(1)).as("rows"),
        F.sum(F.when(F.col("tieExtendsBeyondTopK"), 1L).otherwise(0L)).as("rowsInCutTies"),
        F.max("rankedCount").as("rankedCount")
      )
      .collect()
      .toVector
      .map(r => (r.getString(0), r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4)))
    ujson.Obj(
      "tableSchemas" -> ujson.Obj.from(
        ServingExport.tableSchemas.map { case (t, v, cols) =>
          t -> ujson.Obj(
            "schemaVersion" -> v,
            "columns" -> ujson.Arr.from(cols.map { case (n, ty) =>
              ujson.Obj("name" -> n, "type" -> ty)
            })
          )
        } :+ (CoauthorGraphJob.SupportTable -> ujson.Obj(
          "schemaVersion" -> CoauthorGraphJob.SupportSchemaVersion,
          "columns" -> ujson.Arr.from(written(CoauthorGraphJob.SupportTable).schema.fields.map {
            f =>
              ujson.Obj("name" -> f.name, "type" -> f.dataType.simpleString)
          })
        ))
      ),
      "flatTableParity" -> ujson.Obj.from(parity.toVector.sortBy(_._1).map { case (t, (f, s)) =>
        t -> ujson.Obj("rows" -> f.toDouble, "sourceRows" -> s.toDouble)
      }),
      "rankings" -> ujson.Obj(
        "topK" -> settings.rankings.topK.toDouble,
        "order" -> "value descending, then researcherId ascending",
        "metrics" -> ujson.Arr.from(ServingExport.RankedMetrics.map { m =>
          ujson.Obj(
            "metric" -> m.metric.wire,
            "sourceTable" -> m.sourceTable,
            "sourceColumn" -> m.valueColumn
          )
        }),
        "perWindow" -> ujson.Obj.from(rankings.map(_._1).distinct.sorted.map { w =>
          w -> ujson.Obj.from(rankings.filter(_._1 == w).sortBy(_._2).map {
            case (_, m, rows, cut, ranked) =>
              m -> ujson.Obj(
                "rows" -> rows.toDouble,
                "rowsInCutTies" -> cut.toDouble,
                "rankedCount" -> ranked.toDouble
              )
          })
        })
      )
    )
  }

  /** Job 11: per-table descriptors (without the file lists) and the manifest files. */
  def export(
      d: Map[String, ExportJob.TableDescriptor],
      manifests: Vector[String],
      itemDuplicates: Map[String, Long],
      publishedInWithoutPolicyVersion: Long
  ): ujson.Obj =
    ujson.Obj(
      "manifestVersion" -> ExportJob.ManifestVersion,
      "loadManifests" -> ujson.Arr.from(
        manifests.map(m => ujson.Str(s"_reports/load-manifests/$m.json"))
      ),
      "tables" -> ujson.Obj.from(d.toVector.sortBy(_._1).map { case (t, x) =>
        t -> ujson.Obj(
          "rows" -> x.rows.toDouble,
          "uniqueKey" -> x.uniqueKey,
          "duplicateKeys" -> x.duplicateKeys.toDouble,
          "fileCount" -> x.files.size.toDouble,
          "bytes" -> x.files.map(_.bytes).sum.toDouble,
          "checksum" -> x.checksum,
          "jsonLines" -> ujson.Obj(
            "path" -> x.jsonLines.path,
            "rows" -> x.jsonLines.rows.toDouble,
            "fileCount" -> x.jsonLines.files.size.toDouble,
            "bytes" -> x.jsonLines.files.map(_.bytes).sum.toDouble,
            "checksum" -> x.jsonLines.checksum
          )
        )
      }),
      "dynamoDbItemKeys" -> ujson.Obj.from(ExportJob.DynamoItems.map { k =>
        k.table -> ujson.Obj(
          "partitionKeyColumn" -> k.partitionKey,
          "sortKeyColumn" -> k.sortKey,
          "duplicateItemKeys" -> itemDuplicates.getOrElse(k.table, -1L).toDouble
        )
      }),
      "publishedInEdgesWithoutPolicyVersion" -> publishedInWithoutPolicyVersion.toDouble
    )

  val ReproductionVersion = "spark-reproduction-manifest-v1"

  /**
   * The reproduction manifest: everything needed to rerun the run (arguments, the config file and
   * its hash, the effective settings and their digest, every input file with its SHA-256, the
   * benchmark file, windows, upstream runs, Spark settings, outputs).
   */
  def reproduction(
      spark: SparkSession,
      runId: String,
      fingerprint: String,
      startedAt: String,
      args: PipelineArgs,
      settings: SparkJobSettings,
      configFileText: String,
      configDigest: String,
      inputDigest: String,
      exportManifestText: String,
      erSummaryText: String,
      benchmarkText: String,
      benchmarkCount: Int,
      inputListing: Vector[String],
      ctx: RunContext,
      tables: Vector[String],
      loadManifests: Vector[String]
  ): ujson.Obj = {
    val envOverrides = scholarchain.core.config.ConfigKeys
      .inGroup(scholarchain.core.config.ConfigGroup.Graph)
      .map(_.envVar)
      .filter(sys.env.contains)
    def hash(t: String): String = scholarchain.core.Sha256.contentHash(t)
    ujson.Obj(
      "schemaVersion" -> ReproductionVersion,
      "runId" -> runId,
      "attemptNonce" -> args.nonce,
      "inputFingerprint" -> fingerprint,
      "stage" -> CollaborationPipeline.Stage,
      "mainClass" -> CollaborationPipeline.MainClass,
      "codeVersion" -> args.codeVersion,
      "snapshot" -> args.snapshot,
      "startedAt" -> startedAt,
      "sparkVersion" -> spark.version,
      "scalaVersion" -> scala.util.Properties.versionNumberString,
      "master" -> spark.sparkContext.master,
      "arguments" -> ujson.Obj(
        "config" -> args.config,
        "hadoop-export" -> args.hadoopExport,
        "er-decisions" -> args.erDecisions,
        "output-root" -> args.outputRoot,
        "checkpoint-dir" -> args.checkpointDir,
        "path-benchmarks" -> args.pathBenchmarks,
        "nonce" -> args.nonce,
        "code-version" -> args.codeVersion,
        "snapshot" -> args.snapshot,
        "master" -> args.master.fold[ujson.Value](ujson.Null)(ujson.Str(_))
      ),
      "config" -> ujson.Obj(
        "file" -> args.config,
        "fileSha256" -> hash(configFileText),
        "configDigest" -> configDigest,
        "configDigestRule" -> "SHA-256 of the canonical settings text (settings, one per line)",
        "environmentOverridesSet" -> ujson.Arr.from(envOverrides.map(ujson.Str(_))),
        "settings" -> ujson.Arr.from(settings.canonicalText.split("\n").toVector.map(ujson.Str(_)))
      ),
      "windows" -> ujson.Arr.from(settings.windows.map(w => ujson.Str(SparkJobSettings.label(w)))),
      "inclusionRule" -> Windows.InclusionRule,
      "temporalComparisons" -> ujson.Arr.from(
        settings.temporal.comparisons.map(c => ujson.Str(c.id))
      ),
      "inputs" -> ujson.Obj(
        "inputManifestDigest" -> inputDigest,
        "inputManifestRule" -> ("SHA-256 of _reports/input-manifest.txt without its final " +
          "newline: the upstream report hashes, the benchmark file hash, then one line per input " +
          "data file (path, bytes, sha256)"),
        "exportManifestSha256" -> hash(exportManifestText),
        "erSummarySha256" -> hash(erSummaryText),
        "pathBenchmarks" -> ujson.Obj(
          "file" -> args.pathBenchmarks,
          "sha256" -> hash(benchmarkText),
          "pairs" -> benchmarkCount.toDouble
        ),
        "upstreamRuns" -> ujson.Obj("hadoopRunId" -> ctx.hadoopRunId, "erRunId" -> ctx.erRunId),
        "fileCount" -> inputListing.size.toDouble,
        "files" -> ujson.Arr.from(inputListing.map(ujson.Str(_)))
      ),
      "spark" -> ujson.Obj(
        "shufflePartitions" -> settings.shufflePartitions.toDouble,
        "outputPartitions" -> settings.outputPartitions.toDouble,
        "adaptiveExecution" -> spark.conf.get("spark.sql.adaptive.enabled", "true"),
        "checkpointDir" -> args.checkpointDir
      ),
      "outputs" -> ujson.Obj(
        "tables" -> ujson.Arr.from(tables.map(ujson.Str(_))),
        "loadManifests" -> ujson.Arr.from(
          loadManifests.map(m => ujson.Str(s"_reports/load-manifests/$m.json"))
        ),
        "reports" -> ujson.Arr(
          "_reports/run-manifest.json",
          "_reports/summary.json",
          "_reports/input-manifest.txt",
          "_reports/settings.txt",
          "_reports/plans/",
          "_reports/identity-violations/",
          "_reports/input-rejects/"
        )
      ),
      "rerun" -> ("Run mainClass with the same arguments and a new --nonce (a run directory is " +
        "never overwritten). Identical inputs, config, and code version give the same " +
        "inputFingerprint, a new runId, and identical table contents apart from provenance.runId.")
    )
  }
}
