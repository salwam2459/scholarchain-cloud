package scholarchain.spark.jobs

import java.time.Instant
import java.time.temporal.ChronoUnit

import org.apache.spark.sql.{functions => F, DataFrame, Dataset, SparkSession}
import scholarchain.core._
import scholarchain.spark._
import scholarchain.spark.graph.LabelPropagation
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io._
import scholarchain.spark.FreshJoins._

/** Arguments of one pipeline run. Locations are arguments, never configuration constants. */
final case class PipelineArgs(
    config: String,
    hadoopExport: String,
    erDecisions: String,
    outputRoot: String,
    checkpointDir: String,
    pathBenchmarks: String,
    nonce: String,
    codeVersion: String,
    snapshot: String,
    master: Option[String]
)

object PipelineArgs {
  private val required =
    Vector(
      "config",
      "hadoop-export",
      "er-decisions",
      "output-root",
      "checkpoint-dir",
      "path-benchmarks",
      "nonce",
      "code-version",
      "snapshot"
    )
  private val optional = Vector("master")

  val usage: String =
    "CollaborationPipeline " + required.map(k => s"--$k <value>").mkString(" ") +
      " [--master <spark master>]"

  def parse(args: Seq[String]): Either[String, PipelineArgs] = {
    val pairs = args.grouped(2).toVector
    val bad = pairs.find(p => p.size != 2 || !p.head.startsWith("--"))
    val map = pairs.collect { case Seq(k, v) if k.startsWith("--") => k.drop(2) -> v }.toMap
    val unknown = map.keySet -- required -- optional
    val missing = required.filterNot(map.contains)
    if (bad.isDefined) Left(s"malformed arguments near ${bad.get.mkString(" ")}; $usage")
    else if (unknown.nonEmpty) Left(s"unknown arguments: ${unknown.toVector.sorted.mkString(", ")}")
    else if (missing.nonEmpty) Left(s"missing arguments: ${missing.mkString(", ")}; $usage")
    else if (!RunNonce.isValid(map("nonce"))) Left("--nonce must be 32 lowercase hex characters")
    else
      Right(
        PipelineArgs(
          map("config"),
          map("hadoop-export").stripSuffix("/"),
          map("er-decisions").stripSuffix("/"),
          map("output-root").stripSuffix("/"),
          map("checkpoint-dir").stripSuffix("/"),
          map("path-benchmarks"),
          map("nonce"),
          map("code-version"),
          map("snapshot"),
          map.get("master")
        )
      )
  }
}

/**
 * Phase 6 jobs 1 to 11 in one Spark application: canonical identity and authorship tables (job 1),
 * the windowed coauthorship graph (job 2), per-researcher collaboration statistics (job 3),
 * connected components (job 4), benchmark shortest paths and path-length estimates (job 5),
 * communities (job 6), bridge measures (job 7), k-core coreness (job 8), temporal comparisons (job
 * 9), semantic-context summaries (job 10), and the export descriptions and load manifests (job 11).
 * Every graph computation runs per configured window.
 *
 * Inputs (read only, never reparsed from raw data): the Hadoop J09 export (`works`,
 * `author-mentions`, `author-paper`, `pair-candidates`, `venues`, `topics`, `institutions`,
 * `author-affiliations`; the last must be listed in the export manifest and may be absent on disk
 * only when the manifest says it has 0 records), the entity-resolution decisions
 * (`decisions/kind=mention`, `adjudicated-decisions/kind=mention`), and the benchmark pair file
 * (`--path-benchmarks`).
 *
 * Output: `<output-root>/spark-collaboration/snapshot=<snapshot>/run_id=<run token>/` with one
 * Parquet table per directory, each partitioned by `window=YYYY-YYYY`, a JSON Lines copy of every
 * table under `jsonl/<table>/window=YYYY-YYYY/` (job 11), and `_reports/` holding the core run
 * manifest, the reproduction manifest, the summary, the load manifests, and the physical plans.
 * Jobs 1 to 9 are written first; job 10 reads the written tables back, so every summary value comes
 * from a written table; job 11 describes every written table.
 *
 * Nothing is collected to the driver except counts, per-window aggregates, and per-partition check
 * totals.
 */
object CollaborationPipeline {

  val Stage = "spark.collaboration-pipeline"
  val MainClass = "scholarchain.spark.jobs.CollaborationPipeline"
  val OutputDir = "spark-collaboration"

  /** Tables and their sort keys (also the repartition keys). */
  val TableKeys: Vector[(String, Seq[String])] = Vector(
    "researchers" -> Seq("researcherId"),
    ResearcherIdentityExport.Table -> ResearcherIdentityExport.KeyColumns,
    "works" -> Seq("workId"),
    "authored" -> Seq("researcherId", "workId", "mentionId"),
    "preserved-mentions" -> Seq("mentionId"),
    "venues" -> Seq("venueId"),
    "topics" -> Seq("topicId"),
    "institutions" -> Seq("institutionId"),
    "coauthor-edges" -> Seq("researcherA", "researcherB"),
    CoauthorGraphJob.SupportTable -> Seq("edgeId", "workId"),
    "dropped-self-pairs" -> Seq("researcherId", "workId", "mentionA", "mentionB"),
    "researcher-collaboration-stats" -> Seq("researcherId"),
    "researcher-components" -> Seq("researcherId"),
    "components" -> Seq("componentId"),
    "researcher-communities" -> Seq("researcherId"),
    "communities" -> Seq("communityId"),
    "cross-community-edges" -> Seq("researcherA", "researcherB"),
    "researcher-bridge-metrics" -> Seq("researcherId"),
    "researcher-coreness" -> Seq("researcherId"),
    "path-queries" -> Seq("queryId"),
    "path-evidence" -> Seq("hopId"),
    "path-length-estimates" -> Seq("componentId"),
    "researcher-temporal-changes" -> Seq("comparisonId", "researcherId"),
    "integrity-violations" -> Seq("job", "code", "subjectId", "objectId", "workId")
  )

  /** Job 10's table, written after the others are read back. */
  val SummaryTable = "semantic-summaries"
  val SummaryKeys: Seq[String] = Seq("summaryId")

  val AllTableKeys: Vector[(String, Seq[String])] =
    (TableKeys :+ (SummaryTable -> SummaryKeys)) ++ ServingExport.TableKeys

  /** Shuffle boundaries per job, as written into the summary report. */
  val ShuffleBoundaries: Map[String, Vector[String]] = Map(
    Producers.Identity -> Vector(
      "decision ranking: window partitioned by (sourceId, targetId)",
      "mention existence: two left-semi joins of decisions to mentions (by sourceId, targetId)",
      "connected labels: per iteration one join by neighbour vertex, one min aggregation by " +
        "vertex, one join to count changes; checkpoint every checkpoint-interval iterations",
      "contradiction check: joins of non-ACCEPTED decisions to labels (by mention), aggregation " +
        "by label",
      "per-mention decision counts: aggregation by mentionId (pivot by outcome)",
      "clusters: aggregations by clusterKey (members, names, external IDs), ORCID uniqueness " +
        "aggregation by ORCID iD",
      "researcher-identity: affiliation records joined to the mention identity by mentionId; " +
        "institution IDs made distinct by (researcherId, institutionId), joined to institution " +
        "names by institutionId, grouped by researcherId; raw-only strings made distinct by " +
        "(researcherId, string), grouped by researcherId; left join to the windowed researchers " +
        "table by researcherId; encodings are per-row UDFs (no cache)"
    ),
    Producers.Canonical -> Vector(
      "author-paper joins: by mentionId (identity), researcherId (nodes), workId (works)",
      "researchers per window: distinct (window, researcherId), join to nodes by researcherId",
      "venues per window: distinct (window, venueId), join by venueId",
      "window assignment: broadcast join (no shuffle)"
    ),
    Producers.Graph -> Vector(
      "pair mapping: joins by mentionA, by mentionB, and to works by workId",
      "per-work collapse: dropDuplicates by (window, researcherA, researcherB, workId)",
      "edge aggregation: groupBy (window, researcherA, researcherB)",
      "representative works: window partitioned by (window, researcherA, researcherB)",
      "support table: join of support rows to edges by (window, researcherA, researcherB)"
    ),
    Producers.Stats -> Vector(
      "distinct (window, researcherId, workId); team size by (window, workId)",
      "per researcher: aggregation by (window, researcherId)",
      "M_r works: window partitioned by (window, researcherId)",
      "edge endpoints: aggregation by (window, researcherId); joins by (window, researcherId)"
    ),
    Producers.Components -> Vector(
      "edge set: union of both directions, distinct by (window, a, b), persisted for the loop",
      "min-label loop: per iteration one join by (window, neighbour), one min aggregation by " +
        "(window, vertex), one join by (window, vertex) to count changes per window; checkpoint " +
        "every checkpoint-interval iterations",
      "membership: left join researchers to labels by (window, researcherId); size aggregation " +
        "by (window, componentId) and join back; checkpointed",
      "split check: two joins of edges to membership by (window, researcherA/B)"
    ),
    Producers.Communities -> Vector(
      "label propagation: directed weighted edges aggregated by (window, a, b), persisted; per " +
        "pass one join by (window, neighbour), one aggregation by (window, vertex, label), one by " +
        "(window, vertex); state checkpointed every checkpoint-interval passes",
      "refinement: two joins of edges to labels by (window, researcherA/B), then the min-label " +
        "loop on same-label edges",
      "membership: joins by (window, researcherId) to labels, refined labels, components; size " +
        "aggregation by (window, communityId); checkpointed",
      "cross-community edges: two joins of edges to membership; aggregations by (window, " +
        "communityId) for internal and cross edge counts; checkpointed"
    ),
    Producers.Bridges -> Vector(
      "directed edges joined to membership by (window, i) and (window, j)",
      "aggregation by (window, i, c(i), c(j)), then by (window, i)",
      "left joins from researchers by (window, researcherId); degree check join to job 3 stats"
    ),
    Producers.Coreness -> Vector(
      "edge set: both directions, distinct by (window, a, b), persisted; degrees by (window, a), " +
        "checkpointed",
      "h-index loop: per pass one join by (window, neighbour), one aggregation by (window, " +
        "vertex) collecting neighbour values; checkpoint every checkpoint-interval passes",
      "output: left join researchers to coreness by (window, researcherId); checkpointed"
    ),
    Producers.Paths -> Vector(
      "queries: broadcast cross join of benchmarks and windows; two left joins to component " +
        "membership by (window, researcherId); checkpointed",
      "shortest-path BFS: directed edges distinct by (window, vertex, next), persisted; per pass " +
        "one join frontier-edges by (window, vertex), one left anti join to visited by (window, " +
        "queryId, vertex), one aggregation by (window, queryId, vertex) (min path, path count), " +
        "one join to targets; visited and frontier checkpointed every checkpoint-interval passes",
      "hop evidence: explode of found paths, left join to coauthor-edges by (window, " +
        "researcherA, researcherB); checkpointed",
      "estimate: sample ranking window by (window, componentId); multi-source BFS as above " +
        "(distinct instead of aggregation); histogram joins by (window, source) and aggregations " +
        "by (window, componentId, distance) and (window, componentId); cumulative window by " +
        "(window, componentId); checkpointed"
    ),
    Producers.Temporal -> Vector(
      "per-window researcher rows: left joins of stats, components, communities, bridges by " +
        "(window, researcherId)",
      "sides: broadcast joins to the comparison list; full outer join by (comparisonId, " +
        "researcherId)",
      "overlap: three aggregations each for components and communities by (comparisonId, group " +
        "IDs), joins back; checkpointed"
    ),
    Producers.Semantic -> Vector(
      "reads the written Parquet tables; profile joins by (window, researcherId); coauthor " +
        "ranking window by (window, researcherId) and aggregation; member ranking window by " +
        "(window, communityId); hop aggregation by (window, queryId); work selection window by " +
        "window, author aggregation by (window, workId); checkpointed",
      "verification: explode of facts and pointers, union of cited (table, column) values, join " +
        "by (table, window, key, column), aggregation per pointer"
    ),
    Producers.Export -> Vector(
      "per table: aggregation by window (rows, distinct keys); file checksums by binaryFiles " +
        "(one task per file group, no shuffle)",
      "JSON Lines copy: per table and window with rows, hash repartition to output-partitions by " +
        "the key columns, sort within partitions, JSON write to jsonl/<table>/window=<w>/; one " +
        "line count per window directory (checked against Parquet rows); checksums as above",
      "DynamoDB item keys: per item table one global aggregation (rows, distinct (partition key, " +
        "sort key)); PUBLISHED_IN policy check: one filtered count of works",
      "flat researcher tables: projections of the written metric tables (no shuffle before the " +
        "write); list and provenance encodings are per-row UDFs; parity: one count per flat and " +
        "source table",
      "rankings: union of nine projections (narrow); row_number over (window, metric) with the " +
        "rank <= top-k filter (window group limit: partial top-k before the shuffle by (window, " +
        "metric)); tie counts aggregated by (window, metric, value) and the population by " +
        "(window, metric), both joined to the top rows; competition rank window by (window, " +
        "metric, value) over the top rows; one count of non-canonical values"
    ),
    "output" -> Vector(
      "every table: hash repartition to output-partitions by (window, key columns), sort " +
        "within partitions, Parquet partitioned by window"
    )
  )

  def main(args: Array[String]): Unit = {
    val a = PipelineArgs.parse(args.toVector).fold(e => fail(e), x => x)
    val settings =
      SparkJobSettings.load(a.config, sys.env).fold(e => fail(e.mkString("\n")), x => x)
    val builder = SparkSession.builder().appName(Stage)
    a.master.foreach(m => builder.master(m))
    val spark = builder
      .config("spark.sql.shuffle.partitions", settings.shufflePartitions.toString)
      .getOrCreate()
    try {
      val outDir = run(spark, a, settings, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString)
      println(s"spark collaboration run complete: $outDir")
    } finally spark.stop()
  }

  private def fail(message: String): Nothing = {
    System.err.println(message)
    sys.exit(2)
  }

  /**
   * Upstream run identity (pure; unit-tested without Spark). `hadoopRunIds` and `erRunIds` are the
   * distinct run IDs carried by the decoded (valid) export records and ER decisions.
   *
   *   - A Hadoop export with no valid record in any table fails closed: there is nothing to build a
   *     graph from, and nothing ties the export to its manifest run ID.
   *   - A zero-row ER decision table is valid input (an ER run in which no block held two
   *     mentions): the run proceeds and every mention becomes its own researcher, exactly as for an
   *     empty pair table. The ER summary run ID is still recorded as the upstream ER run.
   *   - Non-empty tables must carry exactly one run ID, equal to the manifest (Hadoop) or summary
   *     (ER) run ID.
   */
  def checkUpstreamRunIds(
      hadoopExport: String,
      hadoopRunIds: Vector[String],
      manifestRunId: String,
      erRunIds: Vector[String],
      erSummaryRunId: String
  ): Unit = {
    if (hadoopRunIds.isEmpty)
      throw new IllegalStateException(
        s"Hadoop export $hadoopExport holds no valid record in any table (works, author-mentions, " +
          "author-paper, pair-candidates, venues, topics, institutions, author-affiliations): an " +
          "empty Hadoop export fails closed"
      )
    if (hadoopRunIds != Vector(manifestRunId))
      throw new IllegalStateException(
        s"export records carry run IDs ${hadoopRunIds.mkString(",")}, manifest says $manifestRunId"
      )
    if (erRunIds.nonEmpty && erRunIds != Vector(erSummaryRunId))
      throw new IllegalStateException(
        s"decisions carry run IDs ${erRunIds.mkString(",")}, ER summary says $erSummaryRunId"
      )
  }

  final case class DecodedInputs(
      mentions: Decoded[MentionRow],
      works: Decoded[WorkRow],
      authorPaper: Decoded[AuthorPaperRow],
      pairs: Decoded[PairRow],
      venues: Decoded[EntityRow],
      topics: Decoded[EntityRow],
      institutions: Decoded[EntityRow],
      affiliations: Decoded[AffiliationRow],
      decisions: Decoded[DecisionRow],
      adjudicated: Option[Decoded[DecisionRow]]
  )

  /** Runs jobs 1 to 3 and returns the run's output directory. */
  def run(
      spark: SparkSession,
      a: PipelineArgs,
      settings: SparkJobSettings,
      startedAt: String
  ): String = {
    import spark.implicits._
    spark.sparkContext.setCheckpointDir(a.checkpointDir)
    val metrics = new StageMetrics
    spark.sparkContext.addSparkListener(metrics)

    // Upstream reports and the run identity.
    val exportManifestPath = s"${a.hadoopExport}/_reports/export-manifest.json"
    val erSummaryPath = s"${a.erDecisions}/_reports/summary.json"
    val exportManifestText = Outputs.readText(spark, exportManifestPath)
    val erSummaryText = Outputs.readText(spark, erSummaryPath)
    val exportManifest = ujson.read(exportManifestText)
    val erSummary = ujson.read(erSummaryText)
    val manifestSnapshot = exportManifest("snapshot").str
    if (manifestSnapshot != a.snapshot)
      throw new IllegalStateException(
        s"--snapshot ${a.snapshot} != export snapshot $manifestSnapshot"
      )
    val erPolicy = erSummary("policyVersion").str
    if (erPolicy != settings.acceptedErPolicyVersion)
      throw new IllegalStateException(
        s"ER summary policy $erPolicy != configured ${settings.acceptedErPolicyVersion}"
      )

    val exportRoot = s"${a.hadoopExport}/export"
    val tables = Vector(
      "works",
      "author-mentions",
      "author-paper",
      "pair-candidates",
      "venues",
      "topics",
      "institutions"
    )
    val decisionDir = s"${a.erDecisions}/decisions/kind=mention"
    val adjudicatedDir = s"${a.erDecisions}/adjudicated-decisions/kind=mention"
    val hasAdjudicated = Outputs.exists(spark, adjudicatedDir)
    // Every input data file with its length and SHA-256 (hashed on the executors).
    spark.sparkContext.setJobGroup("inputs", "input file checksums")
    def hashed(root: String, label: String): Vector[String] = {
      val rels = Outputs.listing(spark, root).map(l => l.substring(0, l.lastIndexOf(' ')))
      ExportJob.checksums(spark, root, rels).map(e => s"$label/${e.path} ${e.bytes} ${e.sha256}")
    }
    // author-affiliations (Phase 9): required in the manifest; an absent directory means 0 records.
    val affiliationTable = ResearcherIdentityExport.AffiliationInputTable
    val affiliationDir = s"$exportRoot/$affiliationTable"
    val affiliationManifestRecords = ResearcherIdentityExport
      .affiliationManifestRecords(exportManifest)
      .fold(e => throw new IllegalStateException(e), x => x)
    val hasAffiliations = Outputs.exists(spark, affiliationDir)
    if (!hasAffiliations && affiliationManifestRecords > 0)
      throw new IllegalStateException(
        s"export manifest lists $affiliationManifestRecords $affiliationTable records, " +
          s"but $affiliationDir does not exist"
      )
    val inputListing =
      tables.flatMap(t => hashed(s"$exportRoot/$t", s"export/$t")) ++
        (if (hasAffiliations) hashed(affiliationDir, s"export/$affiliationTable")
         else Vector.empty) ++
        hashed(decisionDir, "decisions/kind=mention") ++
        (if (hasAdjudicated) hashed(adjudicatedDir, "adjudicated-decisions/kind=mention")
         else Vector.empty)
    val benchmarkText = Outputs.readText(spark, a.pathBenchmarks)
    val benchmarks = PathsJob
      .parseBenchmarks(benchmarkText, settings.paths.maxBenchmarkPairs)
      .fold(e => throw new IllegalArgumentException(e.mkString("; ")), x => x)
    val configFileText = new String(
      java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(a.config)),
      java.nio.charset.StandardCharsets.UTF_8
    )
    val inputManifestText =
      (Vector(
        s"export-manifest ${Sha256.contentHash(exportManifestText)}",
        s"er-summary ${Sha256.contentHash(erSummaryText)}",
        s"path-benchmarks ${Sha256.contentHash(benchmarkText)}"
      ) ++ inputListing).mkString("\n")
    val inputDigest = Sha256.contentHash(inputManifestText)
    val configDigest = Sha256.contentHash(settings.canonicalText)
    val fingerprint = RunFingerprint
      .of(Stage, a.codeVersion, inputDigest, configDigest)
      .fold(e => throw new IllegalArgumentException(e), x => x)
    val runId = RunId
      .fromFingerprint(fingerprint, a.nonce)
      .fold(e => throw new IllegalArgumentException(e), x => x)
    val runToken = runId.replace(':', '-')
    val out = s"${a.outputRoot}/$OutputDir/snapshot=${a.snapshot}/run_id=$runToken"
    if (Outputs.exists(spark, out)) throw new IllegalStateException(s"output exists: $out")

    // Decode every input through its core contract.
    spark.sparkContext.setJobGroup("decode", "decode inputs through core contracts")
    val in = DecodedInputs(
      mentions = Inputs
        .decode(spark, "author-mentions", Seq(s"$exportRoot/author-mentions"), Decoders.mention _),
      works = Inputs.decode(spark, "works", Seq(s"$exportRoot/works"), Decoders.work _),
      authorPaper = Inputs
        .decode(spark, "author-paper", Seq(s"$exportRoot/author-paper"), Decoders.authorPaper _),
      pairs = Inputs
        .decode(spark, "pair-candidates", Seq(s"$exportRoot/pair-candidates"), Decoders.pair _),
      venues = Inputs.decode(spark, "venues", Seq(s"$exportRoot/venues"), Decoders.venue _),
      topics = Inputs.decode(spark, "topics", Seq(s"$exportRoot/topics"), Decoders.topic _),
      institutions = Inputs
        .decode(spark, "institutions", Seq(s"$exportRoot/institutions"), Decoders.institution _),
      affiliations =
        if (hasAffiliations)
          Inputs.decode(spark, affiliationTable, Seq(affiliationDir), Decoders.affiliation _)
        else Decoded(spark.emptyDataset[AffiliationRow], spark.emptyDataset[RejectRow]),
      decisions = Inputs
        .decode(spark, "decisions", Seq(decisionDir), Decoders.decision(adjudicated = false) _),
      adjudicated =
        if (hasAdjudicated)
          Some(
            Inputs.decode(
              spark,
              "adjudicated-decisions",
              Seq(adjudicatedDir),
              Decoders.decision(adjudicated = true) _
            )
          )
        else None
    )
    val allDecisions: Dataset[DecisionRow] =
      in.adjudicated.fold(in.decisions.rows)(adj => in.decisions.rows.union(adj.rows))
    val rejects = Seq(
      in.mentions.rejects,
      in.works.rejects,
      in.authorPaper.rejects,
      in.pairs.rejects,
      in.venues.rejects,
      in.topics.rejects,
      in.institutions.rejects,
      in.affiliations.rejects,
      in.decisions.rejects
    ) ++ in.adjudicated.map(_.rejects).toSeq
    val rejectsAll = rejects.reduce(_ union _).toDF()

    // Upstream run identity: one Hadoop run, one ER run.
    val hadoopRunIds = Seq(
      in.mentions.rows.select("runId"),
      in.works.rows.select("runId"),
      in.authorPaper.rows.select("runId"),
      in.pairs.rows.select("runId"),
      in.venues.rows.select("runId"),
      in.topics.rows.select("runId"),
      in.institutions.rows.select("runId"),
      in.affiliations.rows.select("runId")
    ).reduce(_ union _).distinct().as[String].collect().toVector.sorted
    val erRunIds = allDecisions.select("runId").distinct().as[String].collect().toVector.sorted
    val manifestRunId = exportManifest("runId").str
    val erSummaryRunId = erSummary("runId").str
    checkUpstreamRunIds(a.hadoopExport, hadoopRunIds, manifestRunId, erRunIds, erSummaryRunId)
    val ctx = RunContext(runId, a.snapshot, manifestRunId, erSummaryRunId)
    val windows = Windows.frame(spark, settings.windows)

    // Job 1: identity, then canonical tables.
    spark.sparkContext.setJobGroup(Producers.Identity, "canonical researcher identity")
    val ident = IdentityResolution.resolve(
      in.mentions.rows,
      allDecisions,
      IdentityResolution.Settings(
        settings.acceptedErPolicyVersion,
        settings.identityPolicyVersion,
        settings.identityMaxIterations,
        settings.checkpointInterval
      )
    )
    spark.sparkContext.setJobGroup(Producers.Canonical, "canonical authorship tables")
    val j1 = CanonicalAuthorshipJob.run(
      ident,
      in.works.rows,
      in.authorPaper.rows,
      in.venues.rows,
      in.topics.rows,
      in.institutions.rows,
      windows,
      settings.identityPolicyVersion,
      ctx
    )

    // Job 2.
    spark.sparkContext.setJobGroup(Producers.Graph, "temporal coauthorship graph")
    val j2 = CoauthorGraphJob.run(
      in.pairs.rows,
      ident.mentionIdentity,
      j1.workNodes,
      windows,
      settings.coauthorPolicyVersion,
      settings.maxRepresentativeWorkIds,
      ctx
    )

    // Job 3.
    spark.sparkContext.setJobGroup(Producers.Stats, "collaboration statistics")
    val j3 = CollaborationStatsJob.run(j1.authored, j2.edges, settings.maxResponsibleWorkIds, ctx)

    // Jobs 4, 6, 7, 8 on the window graphs (vertices: researchers; edges: coauthor edges).
    spark.sparkContext.setJobGroup(Producers.Components, "connected components")
    // The vertex set (window columns and researcherId only), checkpointed once for jobs 4 to 8.
    val researchers = GraphTables.vertices(j1.tables("researchers")).checkpoint()
    val j4 = ComponentsJob.run(
      researchers,
      j2.edges,
      settings.componentsMaxIterations,
      settings.checkpointInterval,
      ctx
    )
    spark.sparkContext.setJobGroup(Producers.Communities, "communities")
    val j6 = CommunitiesJob.run(
      researchers,
      j2.edges,
      j4.membership,
      LabelPropagation.Params(
        settings.communitiesMaxIterations,
        settings.checkpointInterval,
        settings.communitiesSeed,
        settings.communitiesUpdateProbability
      ),
      settings.componentsMaxIterations,
      ctx
    )
    spark.sparkContext.setJobGroup(Producers.Bridges, "bridge measures")
    val j7 =
      BridgeJob.run(researchers, j2.edges, j6.membership, j3.stats, settings.bridge.measure, ctx)
    spark.sparkContext.setJobGroup(Producers.Coreness, "k-core coreness")
    val j8 = CorenessJob.run(
      researchers,
      j2.edges,
      settings.kcoreMaxIterations,
      settings.checkpointInterval,
      ctx
    )
    val iterations = Reports.Iterations(
      j4.iterationsByWindow,
      j6.propagation,
      j6.refinementIterationsByWindow,
      j8.iterationsByWindow
    )

    // Job 5.
    spark.sparkContext.setJobGroup(Producers.Paths, "benchmark paths and path-length estimates")
    val j5 = PathsJob.run(
      researchers,
      j2.edges,
      j4.membership,
      windows,
      benchmarks,
      settings.paths,
      settings.checkpointInterval,
      ctx
    )

    // Job 9.
    spark.sparkContext.setJobGroup(Producers.Temporal, "temporal comparisons")
    val j9 = TemporalJob.run(
      researchers,
      j3.stats,
      j4.membership,
      j6.membership,
      j7.metrics,
      windows,
      settings.temporal.comparisons,
      ctx
    )

    val violations = Seq(
      j2.violations,
      j3.violations,
      j4.violations,
      j5.violations,
      j6.violations,
      j7.violations,
      j8.violations
    ).foldLeft(j1.violations)(_ unionByName _)
    val outputs: Map[String, DataFrame] = j1.tables ++ Map(
      ResearcherIdentityExport.Table -> ResearcherIdentityExport.build(
        j1.tables("researchers"),
        ident.mentionIdentity,
        in.affiliations.rows.toDF(),
        in.institutions.rows.toDF(),
        settings.identityExport
      ),
      "coauthor-edges" -> j2.edges,
      CoauthorGraphJob.SupportTable -> j2.support,
      "dropped-self-pairs" -> j2.selfPairs,
      "researcher-collaboration-stats" -> j3.stats,
      "researcher-components" -> j4.membership,
      "components" -> j4.components,
      "researcher-communities" -> j6.membership,
      "communities" -> j6.communities,
      "cross-community-edges" -> j6.crossEdges,
      "researcher-bridge-metrics" -> j7.metrics,
      "researcher-coreness" -> j8.coreness,
      "path-queries" -> j5.queries,
      "path-evidence" -> j5.hops,
      "path-length-estimates" -> j5.estimates,
      "researcher-temporal-changes" -> j9,
      "integrity-violations" -> violations
    )

    // Write jobs 1 to 9.
    spark.sparkContext.setJobGroup("output", "write Parquet tables")
    val firstPlans = TableKeys.map { case (table, keys) =>
      val df = outputs(table)
      val plan = df.queryExecution.executedPlan.toString
      Outputs.writeWindowed(df, s"$out/$table", keys, settings.outputPartitions)
      table -> plan
    }
    Outputs.writePlain(
      ident.identityViolations,
      s"$out/_reports/identity-violations",
      Seq("decisionId"),
      1
    )
    Outputs.writePlain(rejectsAll, s"$out/_reports/input-rejects", Seq("table", "lineSha256"), 1)
    val firstWritten: Map[String, DataFrame] =
      TableKeys.map { case (t, _) =>
        t -> spark.read.schema(outputs(t).schema).parquet(s"$out/$t")
      }.toMap

    // Job 10, from the written tables only.
    spark.sparkContext.setJobGroup(Producers.Semantic, "semantic-context summaries")
    val summaries = SemanticSummaryJob.run(firstWritten, settings.semantic, ctx)
    val summaryPlan = summaries.queryExecution.executedPlan.toString
    spark.sparkContext.setJobGroup("output", "write Parquet tables")
    Outputs.writeWindowed(summaries, s"$out/$SummaryTable", SummaryKeys, settings.outputPartitions)

    // Job 11 serving tables (flat metric tables and rankings), from the written tables only.
    spark.sparkContext.setJobGroup(Producers.Export, "serving tables")
    val serving = ServingExport.build(firstWritten, settings.rankings.topK)
    spark.sparkContext.setJobGroup("output", "write Parquet tables")
    val servingPlans = ServingExport.TableKeys.map { case (table, keys) =>
      val df = serving(table)
      val plan = df.queryExecution.executedPlan.toString
      Outputs.writeWindowed(df, s"$out/$table", keys, settings.outputPartitions)
      table -> plan
    }
    val plans = (firstPlans :+ (SummaryTable -> summaryPlan)) ++ servingPlans
    plans.foreach { case (table, plan) =>
      Outputs.writeText(spark, s"$out/_reports/plans/$table.txt", plan)
    }
    val written: Map[String, DataFrame] = firstWritten +
      (SummaryTable -> spark.read.schema(summaries.schema).parquet(s"$out/$SummaryTable")) ++
      ServingExport.TableKeys.map { case (t, _) =>
        t -> spark.read.schema(serving(t).schema).parquet(s"$out/$t")
      }
    val servingParity = ServingExport.parity(written)
    servingParity.toVector.sortBy(_._1).foreach { case (t, (flat, source)) =>
      if (flat != source)
        throw new IllegalStateException(s"$t has $flat rows, its source table has $source")
    }

    // Checks (aggregates only).
    spark.sparkContext.setJobGroup("checks", "post-write checks and reports")
    val dangling = postWriteDangling(written)
    val contract = Map(
      "coauthor-edges" -> ContractChecks
        .check(written("coauthor-edges"), ContractChecks.edgeErrors _),
      "researchers" -> ContractChecks
        .check(written("researchers"), ContractChecks.researcherErrors _),
      "authored" -> ContractChecks.check(written("authored"), ContractChecks.authoredErrors _)
    )
    spark.sparkContext.setJobGroup(Producers.Semantic, "summary evidence verification")
    val verification = SemanticSummaryJob.verify(written(SummaryTable), written)

    // Job 11: table descriptions and load manifests.
    spark.sparkContext.setJobGroup(Producers.Export, "export descriptions and load manifests")
    val descriptors = AllTableKeys.map { case (t, keys) =>
      t -> ExportJob.describe(spark, out, t, written(t), keys, settings.outputPartitions)
    }.toMap
    val itemDuplicates = ExportJob.DynamoItems.map { k =>
      k.table -> ExportJob.itemKeyDuplicates(written(k.table), k.partitionKey, k.sortKey)
    }.toMap
    val publishedInWithoutPolicy = ExportJob.publishedInWithoutPolicyVersion(written("works"))
    val header = ujson.Obj(
      "runId" -> runId,
      "snapshot" -> a.snapshot,
      "stage" -> Stage,
      "codeVersion" -> a.codeVersion,
      "windows" -> ujson.Arr.from(settings.windows.map(w => ujson.Str(SparkJobSettings.label(w)))),
      "runDirectory" -> "the directory that holds this _reports folder; table paths are relative to it",
      "runManifest" -> "_reports/run-manifest.json",
      "reproductionManifest" -> "_reports/reproduction-manifest.json"
    )
    val loadManifests = ExportJob.manifests(descriptors, header, itemDuplicates)
    ExportJob.validateManifests(loadManifests)
    loadManifests.foreach { case (target, m) =>
      Outputs.writeText(
        spark,
        s"$out/_reports/load-manifests/$target.json",
        ujson.write(m, indent = 2)
      )
    }

    spark.sparkContext.setJobGroup("checks", "post-write checks and reports")
    val summary = Reports.summary(
      spark = spark,
      runId = runId,
      startedAt = startedAt,
      args = a,
      settings = settings,
      ctx = ctx,
      inputDigest = inputDigest,
      configDigest = configDigest,
      inputFiles = inputListing.size,
      inputs = in,
      rejects = rejectsAll,
      identity = ident,
      graphStats = j2.stats,
      written = written,
      dangling = dangling,
      contract = contract,
      plans = plans.toMap,
      metrics = metrics.snapshot,
      shuffleBoundaries = ShuffleBoundaries,
      iterations = iterations
    )
    summary("paths") = Reports.paths(settings, written, j5.queryPasses, j5.estimatePasses)
    summary("temporal") = Reports.temporal(settings, written("researcher-temporal-changes"))
    summary("researcherIdentity") = Reports.researcherIdentity(
      settings,
      written(ResearcherIdentityExport.Table),
      ResearcherIdentityExport.affiliationInputStats(
        ident.mentionIdentity,
        in.affiliations.rows.toDF(),
        in.institutions.rows.toDF()
      ),
      affiliationManifestRecords,
      hasAffiliations
    )
    summary("semanticSummaries") = Reports.semantic(settings, written(SummaryTable), verification)
    summary("export") = Reports.export(
      descriptors,
      loadManifests.keys.toVector.sorted,
      itemDuplicates,
      publishedInWithoutPolicy
    )
    summary("serving") = Reports.serving(settings, written, servingParity)
    summary("stageMetrics") = Reports.stageMetricsJson(metrics.snapshot)
    Outputs.writeText(spark, s"$out/_reports/summary.json", ujson.write(summary, indent = 2))
    Outputs.writeText(spark, s"$out/_reports/input-manifest.txt", inputManifestText + "\n")
    Outputs.writeText(spark, s"$out/_reports/settings.txt", settings.canonicalText + "\n")
    val manifest = RunManifest(
      SchemaVersions.RunManifest.current,
      runId,
      a.nonce,
      fingerprint,
      Stage,
      a.codeVersion,
      inputDigest,
      configDigest,
      startedAt,
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        manifestRunId,
        a.snapshot,
        runId,
        Stage,
        Some(settings.identityPolicyVersion),
        Vector(manifestRunId, erSummaryRunId)
      )
    )
    val manifestJson =
      Wire.encodeValid(manifest).fold(e => throw new IllegalStateException(e.toString), x => x)
    Outputs.writeText(spark, s"$out/_reports/run-manifest.json", manifestJson + "\n")
    val reproduction = Reports.reproduction(
      spark = spark,
      runId = runId,
      fingerprint = fingerprint,
      startedAt = startedAt,
      args = a,
      settings = settings,
      configFileText = configFileText,
      configDigest = configDigest,
      inputDigest = inputDigest,
      exportManifestText = exportManifestText,
      erSummaryText = erSummaryText,
      benchmarkText = benchmarkText,
      benchmarkCount = benchmarks.size,
      inputListing = inputListing,
      ctx = ctx,
      tables = AllTableKeys.map(_._1),
      loadManifests = loadManifests.keys.toVector.sorted
    )
    Outputs.writeText(
      spark,
      s"$out/_reports/reproduction-manifest.json",
      ujson.write(reproduction, indent = 2) + "\n"
    )
    spark.sparkContext.clearJobGroup()
    out
  }

  /**
   * Authorship and coauthor edges whose endpoints are missing from the written node tables of the
   * same window. Each count must be zero.
   */
  def postWriteDangling(written: Map[String, DataFrame]): Map[String, Long] = {
    val w = Windows.Label
    val researchers = written("researchers").select(w, "researcherId")
    val works = written("works").select(w, "workId")
    val authored = written("authored")
    val edges = written("coauthor-edges")
    def anti(df: DataFrame, nodes: DataFrame, col: String, as: String): Long =
      df.select(F.col(w), F.col(col).as(as))
        .joinFresh(nodes, Seq(w, as), "left_anti")
        .count()
    Map(
      "authoredResearcherMissing" -> anti(authored, researchers, "researcherId", "researcherId"),
      "authoredWorkMissing" -> anti(authored, works, "workId", "workId"),
      "edgeResearcherAMissing" -> anti(edges, researchers, "researcherA", "researcherId"),
      "edgeResearcherBMissing" -> anti(edges, researchers, "researcherB", "researcherId"),
      "supportWorkMissing" -> anti(
        written(CoauthorGraphJob.SupportTable),
        works,
        "workId",
        "workId"
      ),
      "statsResearcherMissing" ->
        anti(written("researcher-collaboration-stats"), researchers, "researcherId", "researcherId")
    ) ++ (GraphResearcherTables :+ ResearcherIdentityExport.Table).flatMap { t =>
      val table = written(t)
      Seq(
        s"$t:researcherMissing" -> anti(table, researchers, "researcherId", "researcherId"),
        s"$t:researcherWithoutRow" -> anti(
          researchers,
          table.select(w, "researcherId"),
          "researcherId",
          "researcherId"
        ),
        s"$t:duplicateRows" -> (table.count() - table.select(w, "researcherId").distinct().count())
      )
    } ++ Map(
      "crossEdgeMissingFromEdges" -> written("cross-community-edges")
        .select(w, "edgeId")
        .joinFresh(edges.select(w, "edgeId"), Seq(w, "edgeId"), "left_anti")
        .count(),
      "communityComponentMissing" -> written("communities")
        .select(w, "componentId")
        .joinFresh(
          written("components").select(w, "componentId"),
          Seq(w, "componentId"),
          "left_anti"
        )
        .count(),
      "pathEvidenceEdgeMissing" -> written("path-evidence")
        .select(w, "edgeId")
        .joinFresh(edges.select(w, "edgeId"), Seq(w, "edgeId"), "left_anti")
        .count(),
      "pathEvidenceQueryMissing" -> written("path-evidence")
        .select(w, "queryId")
        .joinFresh(written("path-queries").select(w, "queryId"), Seq(w, "queryId"), "left_anti")
        .count(),
      "pathFoundWithoutEvidence" -> written("path-queries")
        .where(F.col("status") === PathsJob.Found)
        .select(w, "queryId", "distance")
        .joinFresh(
          written("path-evidence").groupBy(w, "queryId").agg(F.count(F.lit(1)).as("hops")),
          Seq(w, "queryId"),
          "left"
        )
        .where(!(F.col("hops") <=> F.col("distance").cast("long")))
        .count(),
      "pathEstimateComponentMissing" -> written("path-length-estimates")
        .select(w, "componentId")
        .joinFresh(
          written("components").select(w, "componentId"),
          Seq(w, "componentId"),
          "left_anti"
        )
        .count(),
      "temporalResearcherMissingInToWindow" -> anti(
        written("researcher-temporal-changes").where(F.col("presence") =!= "FROM_ONLY"),
        researchers,
        "researcherId",
        "researcherId"
      ),
      "temporalResearcherMissingInFromWindow" -> written("researcher-temporal-changes")
        .where(F.col("presence") =!= "TO_ONLY")
        .select(F.col("fromWindow").as(w), F.col("researcherId"))
        .joinFresh(researchers, Seq(w, "researcherId"), "left_anti")
        .count()
    ) ++ written.get(SummaryTable).toSeq.map { s =>
      "summaryDuplicateIds" -> (s.count() - s.select(w, "summaryId").distinct().count())
    }
  }

  /** Graph tables with exactly one row per (window, researcher) of the `researchers` table. */
  val GraphResearcherTables: Vector[String] = Vector(
    "researcher-components",
    "researcher-communities",
    "researcher-bridge-metrics",
    "researcher-coreness"
  )
}
