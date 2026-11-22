package scholarchain.spark

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.TimeWindow
import scholarchain.core.config.{BridgeSettings, ConfigGroup, ConfigLoader}
import scholarchain.spark.jobs.PipelineArgs

/** Settings loading and argument parsing (no Spark runtime; runs on every OS). */
class SparkJobSettingsSpec extends AnyFunSuite {

  private val file = SparkTestSupport.resource("/config/spark-test-v1.conf").toString
  private val bridge = SparkTestSupport.settings.bridge

  test("loads windows and the coauthor policy from core config and the Spark keys from the file") {
    val s = SparkJobSettings.load(file, Map.empty).fold(e => fail(e.mkString("; ")), x => x)
    assert(
      s.windows == Vector(TimeWindow(2001, 2002), TimeWindow(2001, 2004), TimeWindow(2003, 2004))
    )
    assert(s.coauthorPolicyVersion == "test-coauthor-policy")
    assert(s.shufflePartitions == 4 && s.outputPartitions == 2)
    assert(s.maxRepresentativeWorkIds == 2 && s.maxResponsibleWorkIds == 1)
    assert(s.acceptedErPolicyVersion == "test-er-policy")
    assert(s.identityMaxIterations == 20 && s.checkpointInterval == 2)
    assert(s.identityPolicyVersion == "test-er-policy+spark-identity-cluster-v2")
  }

  test("the environment overrides the windows (core precedence)") {
    val s = SparkJobSettings
      .load(file, Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> "1990-1999,2001-2002,2003-2004"))
      .fold(e => fail(e.mkString("; ")), x => x)
    assert(
      s.windows == Vector(TimeWindow(1990, 1999), TimeWindow(2001, 2002), TimeWindow(2003, 2004))
    )
    // Overridden windows that drop a compared window fail: comparisons must stay consistent.
    val errors = SparkJobSettings
      .load(file, Map("SCHOLARCHAIN_GRAPH_WINDOWS" -> "1990-1999,2000-2009"))
      .fold(e => e, _ => fail("expected errors"))
    assert(errors.exists(_.contains("both windows must be configured")))
  }

  test("every Spark key is required, positive, and not the placeholder") {
    val cfg = ConfigFactory.parseString(
      """scholarchain.spark {
        |  shuffle-partitions = 0
        |  output-partitions = "__UNSET__"
        |  max-representative-work-ids = 3
        |  max-responsible-work-ids = x
        |  quantile-accuracy = 100
        |  identity.accepted-er-policy-version = "p"
        |  identity.max-iterations = 5
        |}""".stripMargin
    )
    val errors = SparkJobSettings
      .fromSpark(Vector(TimeWindow(2000, 2001)), "c", bridge, cfg)
      .fold(e => e, _ => fail("expected errors"))
    assert(errors.exists(_.startsWith(SparkJobSettings.ShufflePartitions)))
    assert(errors.exists(_.startsWith(SparkJobSettings.OutputPartitions)))
    assert(errors.exists(_.startsWith(SparkJobSettings.MaxResponsibleWorkIds)))
    assert(errors.exists(_.startsWith(SparkJobSettings.CheckpointInterval)))
    assert(!errors.exists(_.startsWith(SparkJobSettings.MaxRepresentativeWorkIds)))
  }

  test("loads the graph-analytics parameters and the bridge settings") {
    val s = SparkJobSettings.load(file, Map.empty).fold(e => fail(e.mkString("; ")), x => x)
    assert(s.componentsMaxIterations == 20 && s.kcoreMaxIterations == 20)
    assert(s.communitiesMaxIterations == 50 && s.communitiesSeed == 11L)
    assert(s.communitiesUpdateProbability == 0.5)
    assert(s.bridge.measure == SparkJobSettings.SupportedBridgeMeasure)
    assert(s.bridge.sampleSize == 10 && s.bridge.seed == 7L)
    assert(s.canonicalText.contains("communitiesSeed=11"))
    assert(s.canonicalText.contains("bridgeSampleSize=10 (unused"))
  }

  test("graph-analytics keys are validated: probability range, integer seed, bridge measure") {
    val base = ConfigFactory.parseFile(new java.io.File(file))
    def errorsWith(over: String, b: BridgeSettings = bridge) =
      SparkJobSettings
        .fromSpark(
          SparkTestSupport.settings.windows,
          "c",
          b,
          ConfigFactory.parseString(over).withFallback(base)
        )
        .fold(e => e, _ => Vector.empty)
    assert(errorsWith("").isEmpty)
    assert(
      errorsWith("scholarchain.spark.communities.update-probability = 0").exists(
        _.startsWith(SparkJobSettings.CommunitiesUpdateProbability)
      )
    )
    assert(
      errorsWith("scholarchain.spark.communities.update-probability = 1.5").exists(
        _.startsWith(SparkJobSettings.CommunitiesUpdateProbability)
      )
    )
    assert(errorsWith("scholarchain.spark.communities.update-probability = 1").isEmpty)
    assert(
      errorsWith("scholarchain.spark.communities.seed = 1.5").exists(
        _.startsWith(SparkJobSettings.CommunitiesSeed)
      )
    )
    assert(errorsWith("scholarchain.spark.communities.seed = -3").isEmpty)
    assert(
      errorsWith("scholarchain.spark.kcore.max-iterations = 0").exists(
        _.startsWith(SparkJobSettings.KcoreMaxIterations)
      )
    )
    assert(
      errorsWith("scholarchain.spark.components.max-iterations = \"__UNSET__\"").exists(
        _.startsWith(SparkJobSettings.ComponentsMaxIterations)
      )
    )
    assert(
      errorsWith("", bridge.copy(measure = "betweenness"))
        .exists(_.startsWith("scholarchain.graph.bridge.measure"))
    )
  }

  test("loads the path, temporal, and semantic parameters") {
    val s = SparkJobSettings.load(file, Map.empty).fold(e => fail(e.mkString("; ")), x => x)
    assert(s.paths == PathSettings(4, 10, 3, 5L, 10, 0.9))
    assert(s.temporal == TemporalSettings(Vector(WindowComparison("2001-2002", "2003-2004"))))
    assert(s.semantic == SemanticSettings(2, 2, 2, 3))
    assert(s == SparkTestSupport.settings)
    assert(s.canonicalText.contains("temporalComparisons=2001-2002>2003-2004"))
    assert(s.canonicalText.contains("pathsEstimateSeed=5"))
  }

  test("temporal comparisons must name configured, non-overlapping, ordered windows") {
    val base = ConfigFactory.parseFile(new java.io.File(file))
    val windows = SparkTestSupport.settings.windows
    def errorsWith(list: String) =
      SparkJobSettings
        .fromSpark(
          windows,
          "c",
          bridge,
          ConfigFactory
            .parseString(s"scholarchain.spark.temporal.comparisons = $list")
            .withFallback(base)
        )
        .fold(e => e, _ => Vector.empty)
    assert(errorsWith("""["2001-2002>2003-2004"]""").isEmpty)
    // The all-years window overlaps both others.
    assert(errorsWith("""["2001-2004>2003-2004"]""").exists(_.contains("overlap")))
    assert(errorsWith("""["2003-2004>2001-2002"]""").exists(_.contains("out of order")))
    assert(errorsWith("""["1990-1991>2003-2004"]""").exists(_.contains("must be configured")))
    assert(errorsWith("""["2001-2002"]""").exists(_.contains("must be")))
    assert(errorsWith("[]").exists(_.contains("at least one")))
    assert(
      errorsWith("""["2001-2002>2003-2004", "2001-2002>2003-2004"]""").exists(
        _.contains("duplicate")
      )
    )
  }

  test("path and semantic keys are validated") {
    val base = ConfigFactory.parseFile(new java.io.File(file))
    def errorsWith(over: String) =
      SparkJobSettings
        .fromSpark(
          SparkTestSupport.settings.windows,
          "c",
          bridge,
          ConfigFactory.parseString(over).withFallback(base)
        )
        .fold(e => e, _ => Vector.empty)
    assert(
      errorsWith("scholarchain.spark.paths.max-depth = 0")
        .exists(_.startsWith(SparkJobSettings.PathsMaxDepth))
    )
    assert(
      errorsWith("scholarchain.spark.paths.estimate.effective-diameter-quantile = 1.2")
        .exists(_.startsWith(SparkJobSettings.PathsEffectiveDiameterQuantile))
    )
    assert(
      errorsWith("scholarchain.spark.paths.estimate.seed = x")
        .exists(_.startsWith(SparkJobSettings.PathsEstimateSeed))
    )
    assert(
      errorsWith("scholarchain.spark.semantic.max-work-summaries = \"__UNSET__\"")
        .exists(_.startsWith(SparkJobSettings.SemanticMaxWorkSummaries))
    )
  }

  test("the rankings top-k bound is loaded, required, positive, and part of the config digest") {
    val s = SparkJobSettings.load(file, Map.empty).fold(e => fail(e.mkString("; ")), x => x)
    assert(s.rankings == RankingSettings(2))
    assert(s.canonicalText.contains("rankingsTopK=2"))
    assert(s.canonicalText != s.copy(rankings = RankingSettings(3)).canonicalText)
    assert(SparkJobSettings.RankingsTopK == "scholarchain.spark.rankings.top-k")
    assert(SparkJobSettings.requiredKeys.contains(SparkJobSettings.RankingsTopK))
    val base = ConfigFactory.parseFile(new java.io.File(file))
    def errorsWith(cfg: com.typesafe.config.Config) =
      SparkJobSettings
        .fromSpark(SparkTestSupport.settings.windows, "c", bridge, cfg)
        .fold(e => e, _ => Vector.empty)
    assert(
      errorsWith(base.withoutPath("scholarchain.spark.rankings.top-k"))
        .exists(_.startsWith(SparkJobSettings.RankingsTopK))
    )
    Seq("0", "-1", "\"__UNSET__\"", "\"ten\"").foreach { v =>
      assert(
        errorsWith(
          ConfigFactory
            .parseString(s"scholarchain.spark.rankings.top-k = $v")
            .withFallback(base)
        ).exists(_.startsWith(SparkJobSettings.RankingsTopK)),
        v
      )
    }
  }

  test("researcher identity export bounds are loaded, required, and positive") {
    val s = SparkJobSettings.load(file, Map.empty).fold(e => fail(e.mkString("; ")), x => x)
    assert(s.identityExport == IdentityExportSettings(2, 2, 2, 2))
    assert(s.canonicalText.contains("identityExportMaxExternalIds=2"))
    assert(s.canonicalText.contains("identityExportMaxReasonCodes=2"))
    assert(s.canonicalText.contains("identityExportMaxAffiliationInstitutions=2"))
    assert(s.canonicalText.contains("identityExportMaxAffiliationRawStrings=2"))
    Seq(
      IdentityExportSettings(3, 2, 2, 2),
      IdentityExportSettings(2, 2, 3, 2),
      IdentityExportSettings(2, 2, 2, 3)
    ).foreach(e => assert(s.canonicalText != s.copy(identityExport = e).canonicalText, e))
    val base = ConfigFactory.parseFile(new java.io.File(file))
    def errorsWith(cfg: com.typesafe.config.Config) =
      SparkJobSettings
        .fromSpark(SparkTestSupport.settings.windows, "c", bridge, cfg)
        .fold(e => e, _ => Vector.empty)
    assert(
      errorsWith(
        ConfigFactory
          .parseString("scholarchain.spark.identity-export.max-external-ids = 0")
          .withFallback(base)
      ).exists(_.startsWith(SparkJobSettings.IdentityExportMaxExternalIds))
    )
    assert(
      errorsWith(base.withoutPath("scholarchain.spark.identity-export.max-reason-codes"))
        .exists(_.startsWith(SparkJobSettings.IdentityExportMaxReasonCodes))
    )
    assert(
      errorsWith(
        ConfigFactory
          .parseString("scholarchain.spark.identity-export.max-affiliation-institutions = 0")
          .withFallback(base)
      ).exists(_.startsWith(SparkJobSettings.IdentityExportMaxAffiliationInstitutions))
    )
    assert(
      errorsWith(base.withoutPath("scholarchain.spark.identity-export.max-affiliation-raw-strings"))
        .exists(_.startsWith(SparkJobSettings.IdentityExportMaxAffiliationRawStrings))
    )
    Seq(
      SparkJobSettings.IdentityExportMaxExternalIds,
      SparkJobSettings.IdentityExportMaxReasonCodes,
      SparkJobSettings.IdentityExportMaxAffiliationInstitutions,
      SparkJobSettings.IdentityExportMaxAffiliationRawStrings
    ).foreach(k => assert(SparkJobSettings.requiredKeys.contains(k), k))
    assert(
      SparkJobSettings.IdentityExportMaxAffiliationInstitutions ==
        "scholarchain.spark.identity-export.max-affiliation-institutions"
    )
    assert(
      SparkJobSettings.IdentityExportMaxAffiliationRawStrings ==
        "scholarchain.spark.identity-export.max-affiliation-raw-strings"
    )
  }

  test("the Experiment A EMR config loads with the human-decided values and the overrides") {
    val emr = SparkTestSupport.resource("/config/spark-emr-exp-a.conf").toString
    val s = SparkJobSettings.load(emr, Map.empty).fold(e => fail(e.mkString("; ")), x => x)
    // Overrides (human approved): EMR checkpoint every iteration, manifest partitions.
    assert(s.checkpointInterval == 1)
    assert(s.shufflePartitions == 4)
    // Human decision, Phase 15 (WO-15-EA-S3).
    assert(s.rankings == RankingSettings(10))
    assert(s.identityExport == IdentityExportSettings(32, 32, 32, 8))
    assert(s.bridge.measure == SparkJobSettings.SupportedBridgeMeasure)
    assert(s.bridge.sampleSize == 100 && s.bridge.seed == 1L)
    // Human decision, Phase 15 (WO-15-EA-S4): ER policy er-v2, so identity IDs hash under
    // er-v2+spark-identity-cluster-v2.
    assert(s.acceptedErPolicyVersion == "er-v2")
    assert(s.identityPolicyVersion == "er-v2+spark-identity-cluster-v2")
    // Every other value is the Phase 6 spark-c.conf value, unchanged.
    val expected = SparkJobSettings(
      windows = Vector(
        TimeWindow(1964, 1999),
        TimeWindow(2000, 2009),
        TimeWindow(2010, 2019),
        TimeWindow(2020, 2026),
        TimeWindow(1964, 2026)
      ),
      coauthorPolicyVersion = "coauthor-v1",
      shufflePartitions = 4,
      outputPartitions = 4,
      maxRepresentativeWorkIds = 5,
      maxResponsibleWorkIds = 10,
      // Human decision, Phase 15 (WO-15-EA-S4): ER policy er-v2.
      acceptedErPolicyVersion = "er-v2",
      identityMaxIterations = 50,
      checkpointInterval = 1,
      quantileAccuracy = 10000,
      bridge = BridgeSettings(SparkJobSettings.SupportedBridgeMeasure, 100, 1L),
      componentsMaxIterations = 100,
      communitiesMaxIterations = 60,
      communitiesSeed = 1L,
      communitiesUpdateProbability = 0.5,
      kcoreMaxIterations = 100,
      paths = PathSettings(8, 20, 16, 1L, 40, 0.9),
      temporal = TemporalSettings(
        Vector(
          WindowComparison("1964-1999", "2000-2009"),
          WindowComparison("2000-2009", "2010-2019"),
          WindowComparison("2010-2019", "2020-2026")
        )
      ),
      semantic = SemanticSettings(5, 5, 3, 50),
      identityExport = IdentityExportSettings(32, 32, 32, 8),
      rankings = RankingSettings(10)
    )
    assert(s == expected)
    // environment and region come from core's loader (the same file, no environment overrides).
    val core = ConfigLoader
      .load(Map(ConfigLoader.ConfigFileEnvVar -> emr), Set(ConfigGroup.Graph))
      .fold(e => fail(e.mkString("; ")), x => x)
    assert(core.config.configVersion == 1)
    assert(core.config.environment == "course")
    assert(core.config.aws.region == "us-east-1")
  }

  test("duplicate windows are rejected") {
    val cfg = ConfigFactory.parseFile(new java.io.File(file))
    val errors = SparkJobSettings
      .fromSpark(Vector(TimeWindow(2000, 2001), TimeWindow(2000, 2001)), "c", bridge, cfg)
      .fold(e => e, _ => fail("expected errors"))
    assert(errors.exists(_.contains("duplicate window")))
  }

  test("the canonical settings text changes when any setting changes") {
    val a = SparkTestSupport.settings
    assert(a.canonicalText != a.copy(maxRepresentativeWorkIds = 3).canonicalText)
    assert(a.canonicalText != a.copy(windows = a.windows.take(1)).canonicalText)
  }

  test("pipeline arguments: every required argument and a valid nonce") {
    val ok = Vector(
      "--config",
      "c",
      "--hadoop-export",
      "h/",
      "--er-decisions",
      "e",
      "--output-root",
      "o",
      "--checkpoint-dir",
      "k",
      "--nonce",
      "0" * 32,
      "--code-version",
      "v",
      "--snapshot",
      "s",
      "--path-benchmarks",
      "b.jsonl"
    )
    val a = PipelineArgs.parse(ok).fold(e => fail(e), x => x)
    assert(a.hadoopExport == "h" && a.master.isEmpty && a.pathBenchmarks == "b.jsonl")
    assert(PipelineArgs.parse(ok.dropRight(2)).isLeft)
    assert(PipelineArgs.parse(ok.updated(11, "XYZ")).isLeft)
    assert(PipelineArgs.parse(ok ++ Vector("--bogus", "1")).isLeft)
    assert(
      PipelineArgs
        .parse(ok ++ Vector("--master", "local[2]"))
        .toOption
        .get
        .master
        .contains("local[2]")
    )
  }
}
