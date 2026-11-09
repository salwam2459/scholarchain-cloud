package scholarchain.sparkfixtures

import java.nio.file.{Files, Path}
import java.util.Locale

import org.apache.spark.sql.SparkSession
import org.scalactic.source.Position
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.TimeWindow
import scholarchain.core.config.BridgeSettings
import scholarchain.spark.{
  PathSettings,
  RunContext,
  SemanticSettings,
  SparkJobSettings,
  TemporalSettings,
  WindowComparison
}

/**
 * The one SparkSession of the fixture suites (one per forked test JVM), kept small: `local[2]`, two
 * shuffle partitions, no UI. All identifiers and names in the fixtures are invented.
 */
object FixtureSpark {

  val isWindows: Boolean =
    System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows")

  val CancelMessage: String =
    "Spark fixture test canceled on Windows by design: Spark's local file system writes " +
      "(checkpoints) need winutils.exe there. These fixtures run for real on Linux (WSL Ubuntu, " +
      "JDK 17): run `bash scripts/wsl-sync.sh`, then `sbt -batch sparkFixtureTests/test` in " +
      "~/src/scholarchain-cloud."

  lazy val workDir: Path = Files.createTempDirectory("scholarchain-spark-fixtures")

  lazy val spark: SparkSession = {
    val s = SparkSession
      .builder()
      .master("local[2]")
      .appName("scholarchain-spark-fixtures")
      .config("spark.ui.enabled", "false")
      .config("spark.sql.shuffle.partitions", "2")
      .config("spark.default.parallelism", "2")
      .config("spark.sql.warehouse.dir", workDir.resolve("warehouse").toString)
      .getOrCreate()
    s.sparkContext.setCheckpointDir(workDir.resolve("checkpoints").toString)
    s.sparkContext.setLogLevel("WARN")
    s
  }

  /** Frees cached tables and persisted RDDs between suites (one session for the whole JVM). */
  def releaseCaches(): Unit =
    if (!isWindows) {
      spark.catalog.clearCache()
      spark.sparkContext.getPersistentRDDs.values.foreach(_.unpersist(blocking = true))
    }

  /** Upstream run identity written into provenance (plain strings; the jobs only copy them). */
  val ctx: RunContext =
    RunContext("run:fixture-spark", "fixture-snapshot", "run:fixture-hadoop", "run:fixture-er")

  val ErPolicy = "fixture-er-policy"

  /** The identity policy version as SparkJobSettings derives it from the ER policy. */
  val IdentityPolicy: String = s"$ErPolicy+${SparkJobSettings.IdentityClusterVersion}"

  val CoauthorPolicy = "fixture-coauthor-policy"

  /** Settings for the report helpers; every value is a small fixture bound. */
  def settings(windows: Vector[TimeWindow]): SparkJobSettings = SparkJobSettings(
    windows = windows,
    coauthorPolicyVersion = CoauthorPolicy,
    shufflePartitions = 2,
    outputPartitions = 1,
    maxRepresentativeWorkIds = 2,
    maxResponsibleWorkIds = 2,
    acceptedErPolicyVersion = ErPolicy,
    identityMaxIterations = 20,
    checkpointInterval = 2,
    quantileAccuracy = 1000,
    bridge = BridgeSettings(SparkJobSettings.SupportedBridgeMeasure, 10, 1L),
    componentsMaxIterations = 20,
    communitiesMaxIterations = 50,
    communitiesSeed = 11L,
    communitiesUpdateProbability = 0.5,
    kcoreMaxIterations = 20,
    paths = PathSettings(4, 10, 10, 3L, 10, 0.9),
    temporal = TemporalSettings(Vector.empty[WindowComparison]),
    semantic = SemanticSettings(2, 2, 2, 2)
  )
}

/**
 * A fixture suite: every test cancels on Windows (clear message) and caches are freed at the end.
 */
abstract class SparkFixtureSuite extends AnyFunSuite with BeforeAndAfterAll {

  protected def fixtureTest(name: String)(body: => Any)(implicit pos: Position): Unit =
    test(name) {
      assume(!FixtureSpark.isWindows, FixtureSpark.CancelMessage)
      body
    }

  override def afterAll(): Unit =
    try FixtureSpark.releaseCaches()
    finally super.afterAll()

  protected def close(actual: Double, expected: Double): Boolean =
    math.abs(actual - expected) < 1e-9
}
