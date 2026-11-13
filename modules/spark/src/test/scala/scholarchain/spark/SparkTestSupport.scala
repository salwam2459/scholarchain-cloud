package scholarchain.spark

import java.nio.file.{Files, Path, Paths}
import java.util.{Comparator, Locale}

import scala.collection.JavaConverters._

import org.apache.spark.sql.SparkSession
import org.scalatest.Assertions
import scholarchain.core.{Orcid, RunId, TimeWindow}
import scholarchain.core.config.BridgeSettings

/** Shared Spark session and fixtures for the Spark specs (all names and IDs are invented). */
object SparkTestSupport {

  val isWindows: Boolean =
    System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")

  val SparkRuntimeCancelMessage: String =
    "Spark runtime test canceled on Windows: Spark's local file system writes need winutils.exe " +
      "there. These tests run for real on Linux (WSL Ubuntu, JDK 17), as in Phase 4: run " +
      "`bash scripts/wsl-sync.sh`, then `sbt -batch sparkAnalytics/test` in ~/src/scholarchain-cloud."

  /** Cancels the calling test on Windows. */
  def requireSparkRuntime(a: Assertions): Unit = a.assume(!isWindows, SparkRuntimeCancelMessage)

  lazy val workDir: Path = Files.createTempDirectory("scholarchain-spark-spec")

  lazy val spark: SparkSession = {
    val s = SparkSession
      .builder()
      .master("local[2]")
      .appName("scholarchain-spark-spec")
      .config("spark.ui.enabled", "false")
      .config("spark.sql.shuffle.partitions", "4")
      .config("spark.sql.warehouse.dir", workDir.resolve("warehouse").toString)
      .getOrCreate()
    s.sparkContext.setCheckpointDir(workDir.resolve("checkpoints").toString)
    s.sparkContext.setLogLevel("WARN")
    s
  }

  /** Drops every cached table and persisted RDD (suites share one session in one test JVM). */
  def releaseCaches(): Unit =
    if (!isWindows) {
      spark.catalog.clearCache()
      spark.sparkContext.getPersistentRDDs.values.foreach(_.unpersist(blocking = true))
    }

  def deleteRecursively(p: Path): Unit =
    if (Files.exists(p))
      Files.walk(p).sorted(Comparator.reverseOrder()).iterator().asScala.foreach(Files.delete)

  def resource(name: String): Path = Paths.get(getClass.getResource(name).toURI)

  private val Zero = "sha256:" + "0" * 64

  /** A well-formed run ID for tests (fixed inputs). */
  def runId(nonceDigit: Char): String =
    RunId.of("spark.test", "test-code", Zero, Zero, nonceDigit.toString * 32).toOption.get

  /** A valid ORCID iD built from 15 base digits (the check character is computed). */
  def orcid(base15: String): String = {
    val all = base15 + Orcid.checkCharacter(base15)
    all.grouped(4).mkString("-")
  }

  def window(s: Int, e: Int): TimeWindow = TimeWindow(s, e)

  /** Settings for the known-graph specs (windows 2001-2002, 2001-2004, 2003-2004). */
  val settings: SparkJobSettings = SparkJobSettings(
    windows = Vector(window(2001, 2002), window(2001, 2004), window(2003, 2004)),
    coauthorPolicyVersion = "test-coauthor-policy",
    shufflePartitions = 4,
    outputPartitions = 2,
    maxRepresentativeWorkIds = 2,
    maxResponsibleWorkIds = 1,
    acceptedErPolicyVersion = "test-er-policy",
    identityMaxIterations = 20,
    checkpointInterval = 2,
    quantileAccuracy = 10000,
    bridge = BridgeSettings(SparkJobSettings.SupportedBridgeMeasure, 10, 7L),
    componentsMaxIterations = 20,
    communitiesMaxIterations = 50,
    communitiesSeed = 11L,
    communitiesUpdateProbability = 0.5,
    kcoreMaxIterations = 20,
    paths = PathSettings(4, 10, 3, 5L, 10, 0.9),
    temporal = TemporalSettings(Vector(WindowComparison("2001-2002", "2003-2004"))),
    semantic = SemanticSettings(2, 2, 2, 3),
    identityExport = IdentityExportSettings(
      maxExternalIds = 2,
      maxReasonCodes = 2,
      maxAffiliationInstitutions = 2,
      maxAffiliationRawStrings = 2
    ),
    rankings = RankingSettings(topK = 2)
  )

  val ctx: RunContext = RunContext(runId('5'), "test-snapshot", runId('6'), runId('7'))
}
