package scholarchain.spark

import java.io.File

import scala.util.Try

import com.typesafe.config.{Config, ConfigFactory, ConfigParseOptions}
import scholarchain.core.TimeWindow
import scholarchain.core.config.{BridgeSettings, ConfigGroup, ConfigLoader}

/**
 * Settings of the Spark collaboration jobs (jobs 1 to 11 of Phase 6).
 *
 * Two sources, both from the one versioned HOCON file named by `--config`:
 *
 *   - the core `graph` group, loaded by core's [[ConfigLoader]] (windows, the coauthor policy
 *     version, and the bridge settings; environment variables override the file there, as
 *     documented in core). `graph.bridge.measure` must name exactly the measures job 7 computes
 *     ([[SparkJobSettings.SupportedBridgeMeasure]]). `graph.bridge.sample-size` and
 *     `graph.bridge.seed` are recorded but unused: both bridge measures are exact (no sampling);
 *   - the Spark-only keys under `scholarchain.spark`, read from the same file. Every key is
 *     required. There is no default in code, so a missing or placeholder value fails the run.
 *
 * Nothing here is a bucket, endpoint, account, or model ID. Input and output locations are job
 * arguments.
 */
final case class SparkJobSettings(
    windows: Vector[TimeWindow],
    coauthorPolicyVersion: String,
    shufflePartitions: Int,
    outputPartitions: Int,
    maxRepresentativeWorkIds: Int,
    maxResponsibleWorkIds: Int,
    acceptedErPolicyVersion: String,
    identityMaxIterations: Int,
    checkpointInterval: Int,
    quantileAccuracy: Int,
    bridge: BridgeSettings,
    componentsMaxIterations: Int,
    communitiesMaxIterations: Int,
    communitiesSeed: Long,
    communitiesUpdateProbability: Double,
    kcoreMaxIterations: Int,
    paths: PathSettings,
    temporal: TemporalSettings,
    semantic: SemanticSettings,
    // Unset (all 0) only for settings built in code; the loader always sets it from the file.
    identityExport: IdentityExportSettings = IdentityExportSettings.Unset,
    // Unset (0) only for settings built in code; the loader always sets it from the file.
    rankings: RankingSettings = RankingSettings.Unset
) {

  /** The identity policy version recorded on every researcher identity ID. */
  def identityPolicyVersion: String =
    s"$acceptedErPolicyVersion+${SparkJobSettings.IdentityClusterVersion}"

  /** A canonical text of every setting, hashed into the run's config digest. */
  def canonicalText: String =
    Vector(
      s"windows=${windows.map(SparkJobSettings.label).mkString(",")}",
      s"coauthorPolicyVersion=$coauthorPolicyVersion",
      s"shufflePartitions=$shufflePartitions",
      s"outputPartitions=$outputPartitions",
      s"maxRepresentativeWorkIds=$maxRepresentativeWorkIds",
      s"maxResponsibleWorkIds=$maxResponsibleWorkIds",
      s"acceptedErPolicyVersion=$acceptedErPolicyVersion",
      s"identityMaxIterations=$identityMaxIterations",
      s"checkpointInterval=$checkpointInterval",
      s"quantileAccuracy=$quantileAccuracy",
      s"bridgeMeasure=${bridge.measure}",
      s"bridgeSampleSize=${bridge.sampleSize} (unused: exact measures, no sampling)",
      s"bridgeSeed=${bridge.seed} (unused: exact measures, no sampling)",
      s"componentsMaxIterations=$componentsMaxIterations",
      s"communitiesMaxIterations=$communitiesMaxIterations",
      s"communitiesSeed=$communitiesSeed",
      s"communitiesUpdateProbability=$communitiesUpdateProbability",
      s"kcoreMaxIterations=$kcoreMaxIterations",
      s"pathsMaxDepth=${paths.maxDepth}",
      s"pathsMaxBenchmarkPairs=${paths.maxBenchmarkPairs}",
      s"pathsEstimateSampleSize=${paths.estimateSampleSize}",
      s"pathsEstimateSeed=${paths.estimateSeed}",
      s"pathsEstimateMaxDepth=${paths.estimateMaxDepth}",
      s"pathsEffectiveDiameterQuantile=${paths.effectiveDiameterQuantile}",
      s"temporalComparisons=${temporal.comparisons.map(_.id).mkString(",")}",
      s"semanticMaxCoauthorsPerProfile=${semantic.maxCoauthorsPerProfile}",
      s"semanticMaxMembersPerCommunity=${semantic.maxMembersPerCommunity}",
      s"semanticMinCommunitySize=${semantic.minCommunitySize}",
      s"semanticMaxWorkSummaries=${semantic.maxWorkSummaries}",
      s"identityExportMaxExternalIds=${identityExport.maxExternalIds}",
      s"identityExportMaxReasonCodes=${identityExport.maxReasonCodes}",
      s"identityExportMaxAffiliationInstitutions=${identityExport.maxAffiliationInstitutions}",
      s"identityExportMaxAffiliationRawStrings=${identityExport.maxAffiliationRawStrings}",
      s"rankingsTopK=${rankings.topK}"
    ).mkString("\n")
}

/**
 * Job 5 parameters.
 *
 * @param maxDepth
 *   the BFS depth bound (hops) of the benchmark shortest-path queries
 * @param maxBenchmarkPairs
 *   the most benchmark pairs one run accepts (a longer benchmark file fails the run)
 * @param estimateSampleSize
 *   BFS sources sampled per component for the path-length estimate
 * @param estimateSeed
 *   the seed of the source ranking (seeded SHA-256 order)
 * @param estimateMaxDepth
 *   the BFS depth bound of the estimate; a component whose sampled BFS reaches it is flagged
 * @param effectiveDiameterQuantile
 *   q of the effective diameter (the smallest distance d with at least a fraction q of the sampled
 *   reachable pairs at distance <= d)
 */
final case class PathSettings(
    maxDepth: Int,
    maxBenchmarkPairs: Int,
    estimateSampleSize: Int,
    estimateSeed: Long,
    estimateMaxDepth: Int,
    effectiveDiameterQuantile: Double
)

/** One temporal comparison: an earlier window and a later window that does not overlap it. */
final case class WindowComparison(from: String, to: String) {
  def id: String = s"$from>$to"
}

/** Job 9 parameters: the window comparisons (each `from` ends before its `to` starts). */
final case class TemporalSettings(comparisons: Vector[WindowComparison])

/**
 * Job 10 bounds: coauthors listed per researcher profile, members listed per community summary, the
 * smallest community that gets a summary, and `maxWorkSummaries`, which is still required and
 * recorded but no longer limits anything: job 10 writes a WORK summary for every row of `works`.
 */
final case class SemanticSettings(
    maxCoauthorsPerProfile: Int,
    maxMembersPerCommunity: Int,
    minCommunitySize: Int,
    maxWorkSummaries: Int
)

/**
 * Bounds of the `researcher-identity` table (see
 * [[scholarchain.spark.jobs.ResearcherIdentityExport]]): the most external IDs, reason codes,
 * affiliation institutions, and raw affiliation strings kept in one researcher's encoded list
 * properties. A longer list keeps its first `max` entries in the documented sort order, and the row
 * records the full count and a truncation flag, so a truncation is never silent.
 */
final case class IdentityExportSettings(
    maxExternalIds: Int,
    maxReasonCodes: Int,
    maxAffiliationInstitutions: Int,
    maxAffiliationRawStrings: Int
)

object IdentityExportSettings {

  /**
   * Not configured: every bound 0. Only settings built directly in code (not loaded) can carry it;
   * [[SparkJobSettings.load]] always reads every required key, and building the identity table with
   * these bounds fails (bounds must be >= 1). It is not a default bound.
   */
  val Unset: IdentityExportSettings = IdentityExportSettings(0, 0, 0, 0)
}

/**
 * Bound of the `researcher-metric-rankings` table (see
 * [[scholarchain.spark.jobs.ServingExport.rankings]]): the number of ranked rows kept per
 * (researcher-level metric, window). Ties at the cut are marked on the rows, never hidden.
 */
final case class RankingSettings(topK: Int)

object RankingSettings {

  /**
   * Not configured (0). Only settings built directly in code can carry it;
   * [[SparkJobSettings.load]] always reads the required key, and building the rankings with it
   * fails (topK must be >= 1).
   */
  val Unset: RankingSettings = RankingSettings(0)
}

object SparkJobSettings {

  /** Version of the rule that turns ACCEPTED mention links into researcher identities. */
  val IdentityClusterVersion = "spark-identity-cluster-v1"

  val Prefix = "scholarchain.spark."
  val ShufflePartitions: String = Prefix + "shuffle-partitions"
  val OutputPartitions: String = Prefix + "output-partitions"
  val MaxRepresentativeWorkIds: String = Prefix + "max-representative-work-ids"
  val MaxResponsibleWorkIds: String = Prefix + "max-responsible-work-ids"
  val AcceptedErPolicyVersion: String = Prefix + "identity.accepted-er-policy-version"
  val IdentityMaxIterations: String = Prefix + "identity.max-iterations"
  val CheckpointInterval: String = Prefix + "checkpoint-interval"
  val QuantileAccuracy: String = Prefix + "quantile-accuracy"
  val ComponentsMaxIterations: String = Prefix + "components.max-iterations"
  val CommunitiesMaxIterations: String = Prefix + "communities.max-iterations"
  val CommunitiesSeed: String = Prefix + "communities.seed"
  val CommunitiesUpdateProbability: String = Prefix + "communities.update-probability"
  val KcoreMaxIterations: String = Prefix + "kcore.max-iterations"
  val PathsMaxDepth: String = Prefix + "paths.max-depth"
  val PathsMaxBenchmarkPairs: String = Prefix + "paths.max-benchmark-pairs"
  val PathsEstimateSampleSize: String = Prefix + "paths.estimate.sample-size"
  val PathsEstimateSeed: String = Prefix + "paths.estimate.seed"
  val PathsEstimateMaxDepth: String = Prefix + "paths.estimate.max-depth"
  val PathsEffectiveDiameterQuantile: String =
    Prefix + "paths.estimate.effective-diameter-quantile"
  val TemporalComparisons: String = Prefix + "temporal.comparisons"
  val SemanticMaxCoauthors: String = Prefix + "semantic.max-coauthors-per-profile"
  val SemanticMaxMembers: String = Prefix + "semantic.max-members-per-community"
  val SemanticMinCommunitySize: String = Prefix + "semantic.min-community-size"
  val SemanticMaxWorkSummaries: String = Prefix + "semantic.max-work-summaries"
  val IdentityExportMaxExternalIds: String = Prefix + "identity-export.max-external-ids"
  val IdentityExportMaxReasonCodes: String = Prefix + "identity-export.max-reason-codes"
  val IdentityExportMaxAffiliationInstitutions: String =
    Prefix + "identity-export.max-affiliation-institutions"
  val IdentityExportMaxAffiliationRawStrings: String =
    Prefix + "identity-export.max-affiliation-raw-strings"
  val RankingsTopK: String = Prefix + "rankings.top-k"

  /** The only `graph.bridge.measure` value job 7 accepts: the two measures it computes. */
  val SupportedBridgeMeasure = "cross-community-degree+participation-coefficient"

  val requiredKeys: Vector[String] = Vector(
    ShufflePartitions,
    OutputPartitions,
    MaxRepresentativeWorkIds,
    MaxResponsibleWorkIds,
    AcceptedErPolicyVersion,
    IdentityMaxIterations,
    CheckpointInterval,
    QuantileAccuracy,
    ComponentsMaxIterations,
    CommunitiesMaxIterations,
    CommunitiesSeed,
    CommunitiesUpdateProbability,
    KcoreMaxIterations,
    PathsMaxDepth,
    PathsMaxBenchmarkPairs,
    PathsEstimateSampleSize,
    PathsEstimateSeed,
    PathsEstimateMaxDepth,
    PathsEffectiveDiameterQuantile,
    TemporalComparisons,
    SemanticMaxCoauthors,
    SemanticMaxMembers,
    SemanticMinCommunitySize,
    SemanticMaxWorkSummaries,
    IdentityExportMaxExternalIds,
    IdentityExportMaxReasonCodes,
    IdentityExportMaxAffiliationInstitutions,
    IdentityExportMaxAffiliationRawStrings,
    RankingsTopK
  )

  /** `YYYY-YYYY`, the window label used in output paths and rows. */
  def label(w: TimeWindow): String = s"${w.startYear}-${w.endYear}"

  /**
   * Loads the settings from `configFile`. `env` is the process environment (core's environment
   * layer); `SCHOLARCHAIN_CONFIG_FILE` in it is replaced by `configFile`.
   */
  def load(configFile: String, env: Map[String, String]): Either[Vector[String], SparkJobSettings] =
    for {
      loaded <- ConfigLoader
        .load(env + (ConfigLoader.ConfigFileEnvVar -> configFile), Set(ConfigGroup.Graph))
        .left
        .map(_.map(e => s"${e.key}: ${e.message}"))
      graph <- loaded.config.graph.toRight(Vector("the graph configuration group was not loaded"))
      file <- Try(
        ConfigFactory.parseFile(
          new File(configFile),
          ConfigParseOptions.defaults().setAllowMissing(false)
        )
      ).toEither.left.map(e => Vector(s"$configFile: ${e.getMessage}"))
      settings <- fromSpark(graph.windows, graph.coauthorPolicyVersion, graph.bridge, file)
    } yield settings

  /** Builds the settings from already-loaded graph values and the Spark section of the file. */
  def fromSpark(
      windows: Vector[TimeWindow],
      coauthorPolicyVersion: String,
      bridge: BridgeSettings,
      file: Config
  ): Either[Vector[String], SparkJobSettings] = {
    val errors = Vector.newBuilder[String]
    def text(key: String): String =
      Try(file.getString(key).trim).toOption match {
        case None                                        => errors += s"$key: missing"; ""
        case Some(v) if v.isEmpty                        => errors += s"$key: empty"; ""
        case Some(v) if v == ConfigLoader.Placeholder    => errors += s"$key: placeholder"; ""
        case Some(v) if v.exists(Character.isISOControl) => errors += s"$key: control char"; ""
        case Some(v)                                     => v
      }
    def positive(key: String): Int = {
      val v = text(key)
      if (v.isEmpty) 0
      else
        Try(v.toInt).toOption match {
          case Some(n) if n >= 1 => n
          case _                 => errors += s"$key: must be an integer >= 1, got '$v'"; 0
        }
    }
    def long(key: String): Long = {
      val v = text(key)
      if (v.isEmpty) 0L
      else
        Try(v.toLong).toOption match {
          case Some(n) => n
          case None    => errors += s"$key: must be an integer, got '$v'"; 0L
        }
    }
    def probability(key: String): Double = {
      val v = text(key)
      if (v.isEmpty) 0.0
      else
        Try(v.toDouble).toOption match {
          case Some(d) if d > 0.0 && d <= 1.0 => d
          case _ => errors += s"$key: must be a number in (0, 1], got '$v'"; 0.0
        }
    }
    def comparisons(key: String): Vector[WindowComparison] =
      Try(file.getStringList(key)).toOption match {
        case None => errors += s"$key: missing or not a list of strings"; Vector.empty
        case Some(list) =>
          val items = list.toArray(new Array[String](0)).toVector.map(_.trim)
          if (items.isEmpty) errors += s"$key: at least one comparison is required"
          items.flatMap { item =>
            item.split(">", -1) match {
              case Array(f, t) if f.nonEmpty && t.nonEmpty => Some(WindowComparison(f, t))
              case _ =>
                errors += s"$key: '$item' must be '<from window>><to window>'"; None
            }
          }
      }
    val measure = Option(bridge).map(_.measure).orNull
    if (measure != SupportedBridgeMeasure)
      errors += s"scholarchain.graph.bridge.measure: must be '$SupportedBridgeMeasure', got '$measure'"
    val labels = windows.map(label)
    if (windows.isEmpty) errors += "scholarchain.graph.windows: at least one window is required"
    if (labels.distinct.size != labels.size)
      errors += s"scholarchain.graph.windows: duplicate window in ${labels.mkString(",")}"
    windows.filterNot(_.isValid).foreach(w => errors += s"scholarchain.graph.windows: invalid $w")
    windows
      .filter(_.startYear < 0)
      .foreach(w => errors += s"scholarchain.graph.windows: negative year in ${label(w)}")
    if (coauthorPolicyVersion == null || coauthorPolicyVersion.trim.isEmpty)
      errors += "scholarchain.graph.coauthor-policy-version: empty"
    val byLabel = windows.map(w => label(w) -> w).toMap
    val temporal = TemporalSettings(comparisons(TemporalComparisons))
    temporal.comparisons.foreach { c =>
      (byLabel.get(c.from), byLabel.get(c.to)) match {
        case (Some(f), Some(t)) =>
          if (f.endYear >= t.startYear)
            errors += s"$TemporalComparisons: ${c.id}: the windows overlap or are out of order " +
              "(from must end before to starts)"
        case _ => errors += s"$TemporalComparisons: ${c.id}: both windows must be configured"
      }
    }
    if (temporal.comparisons.map(_.id).distinct.size != temporal.comparisons.size)
      errors += s"$TemporalComparisons: duplicate comparison"
    val s = SparkJobSettings(
      windows = windows,
      coauthorPolicyVersion = coauthorPolicyVersion,
      shufflePartitions = positive(ShufflePartitions),
      outputPartitions = positive(OutputPartitions),
      maxRepresentativeWorkIds = positive(MaxRepresentativeWorkIds),
      maxResponsibleWorkIds = positive(MaxResponsibleWorkIds),
      acceptedErPolicyVersion = text(AcceptedErPolicyVersion),
      identityMaxIterations = positive(IdentityMaxIterations),
      checkpointInterval = positive(CheckpointInterval),
      quantileAccuracy = positive(QuantileAccuracy),
      bridge = bridge,
      componentsMaxIterations = positive(ComponentsMaxIterations),
      communitiesMaxIterations = positive(CommunitiesMaxIterations),
      communitiesSeed = long(CommunitiesSeed),
      communitiesUpdateProbability = probability(CommunitiesUpdateProbability),
      kcoreMaxIterations = positive(KcoreMaxIterations),
      paths = PathSettings(
        maxDepth = positive(PathsMaxDepth),
        maxBenchmarkPairs = positive(PathsMaxBenchmarkPairs),
        estimateSampleSize = positive(PathsEstimateSampleSize),
        estimateSeed = long(PathsEstimateSeed),
        estimateMaxDepth = positive(PathsEstimateMaxDepth),
        effectiveDiameterQuantile = probability(PathsEffectiveDiameterQuantile)
      ),
      temporal = temporal,
      semantic = SemanticSettings(
        maxCoauthorsPerProfile = positive(SemanticMaxCoauthors),
        maxMembersPerCommunity = positive(SemanticMaxMembers),
        minCommunitySize = positive(SemanticMinCommunitySize),
        maxWorkSummaries = positive(SemanticMaxWorkSummaries)
      ),
      identityExport = IdentityExportSettings(
        maxExternalIds = positive(IdentityExportMaxExternalIds),
        maxReasonCodes = positive(IdentityExportMaxReasonCodes),
        maxAffiliationInstitutions = positive(IdentityExportMaxAffiliationInstitutions),
        maxAffiliationRawStrings = positive(IdentityExportMaxAffiliationRawStrings)
      ),
      rankings = RankingSettings(topK = positive(RankingsTopK))
    )
    val found = errors.result()
    if (found.isEmpty) Right(s) else Left(found)
  }
}
