package scholarchain.storage.config

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters._

import com.typesafe.config.{Config, ConfigFactory, ConfigParseOptions, ConfigResolveOptions}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{EmbeddingFixtures, ServingFixtures, TestSupport}
import scholarchain.storage.jobs.JobRegistryFixtures

/**
 * Phase 13, R-P13-CONF-REFUSE (human decision): an unknown or misspelt key under
 * `scholarchain.storage-loader` refuses the start instead of being ignored. The known keys are
 * recorded from the storage readers themselves ([[StorageLoaderKeys]]).
 */
class StorageLoaderUnknownKeysSpec extends AnyFunSuite {
  private val R = StorageLoaderSettings.Root

  /** Every storage-loader section a deployment can set, each complete and valid. */
  private val Siblings: String =
    EmbeddingFixtures.queueHocon() + ServingFixtures.servingHocon() + JobRegistryFixtures.Hocon +
      s"""$R.jsonl { read-buffer-bytes = 65536, max-line-bytes = 1048576 }
         |$R.item-key-scan { max-rows-per-table = 1000 }
         |$R.query-audit { table = "QueryAudit" }
         |$R.graph-exploration {
         |  max-depth = 3, max-result-limit = 20, max-fanout = 25, max-expanded-nodes = 200
         |  max-cursor-bytes = 1024, timeout-ms = 3000, max-concurrent-reads = 4, max-queued-reads = 16
         |}
         |$R.evidence-lookup { max-citations = 10, timeout-ms = 1000, max-concurrent-reads = 4, max-queued-reads = 16 }
         |""".stripMargin

  private def full(extra: String = ""): Config =
    ConfigFactory
      .parseString(
        TestSupport.settingsHocon(EmbeddingFixtures.S3Overrides + "\n" + Siblings + extra)
      )
      .resolve()

  private def load(c: Config) = StorageLoaderSettings.fromConfig(c, TestSupport.indexNames)

  /** One misspelt key per section and subsection (the first two are the contract test's). */
  private val Typos: Vector[String] = Vector(
    "retry.max-attempt",
    "dynamodb.max-manifest-byte",
    "settings-versions",
    "s3.max-part",
    "dynamodb.tables.run-ledgr",
    "neptune.max-poll",
    "neptune.load-role",
    "s3vectors.batch-sise",
    "s3vectors.columns.subject",
    "jsonl.max-line-byte",
    "item-key-scan.max-rows",
    "embedding-queue.concurency",
    "embedding-queue.selection.sed",
    "bedrock.max-input-char",
    "bedrock.retry.max-attempt",
    "serving.tables.researcher-metric",
    "serving.load.max-rows",
    "serving.read.timeout-millis",
    "query-audit.tabel",
    "graph-exploration.max-dept",
    "evidence-lookup.max-citation",
    "job-registry.tabel",
    "job-registry.retry.max-delay",
    "opensearch",
    "servng"
  )

  test("the complete sections of every storage reader hold no unknown key and load") {
    assert(StorageLoaderSettings.unknownKeys(full()) == Vector.empty)
    assert(load(full()).isRight, load(full()))
  }

  test("R-P13-CONF-REFUSE: a misspelt key in each storage-loader subsection is refused") {
    Typos.foreach { t =>
      val c = full(s"\n$R.$t = 1\n")
      assert(
        StorageLoaderSettings.unknownKeys(c) ==
          Vector(s"$R.$t: unknown key (no storage setting reads it; check the spelling)"),
        t
      )
      val refused = load(c).left.getOrElse(fail(s"$t was accepted"))
      assert(refused.exists(_.startsWith(s"$R.$t: unknown key")), t)
    }
  }

  test("every unknown key is listed, sorted by path, and nothing else is") {
    val extra = Typos.map(t => s"$R.$t = 1").mkString("\n", "\n", "\n")
    val problems = StorageLoaderSettings.unknownKeys(full(extra))
    assert(problems.size == Typos.size)
    assert(problems.map(_.takeWhile(_ != ':')).toSet == Typos.map(t => s"$R.$t").toSet)
  }

  test("a misspelt index spec key or per-index cap is refused, once") {
    val idx = s"$R.s3vectors.indexes.paper-abstract-v1"
    val spec = load(full(s"\n$idx.dimensions = 4\n")).left.getOrElse(fail("accepted"))
    assert(spec.count(_.startsWith(s"$idx.dimensions:")) == 1, spec)
    val cap = s"$R.embedding-queue.selection.per-index-max-items.paper-abstract-v2"
    assert(StorageLoaderSettings.unknownKeys(full(s"\n$cap = 5\n")).exists(_.startsWith(s"$cap:")))
    assert(load(full(s"\n$cap = 5\n")).isLeft)
  }

  test("a null value, an empty object, and a section given as a value are refused") {
    val nul = full(s"\n$R.retry.max-attempt = null\n")
    assert(StorageLoaderSettings.unknownKeys(nul).exists(_.startsWith(s"$R.retry.max-attempt:")))
    assert(load(nul).isLeft)
    val empty = full(s"\n$R.s3.tuning {}\n")
    assert(StorageLoaderSettings.unknownKeys(empty).exists(_.startsWith(s"$R.s3.tuning:")))
    assert(load(empty).isLeft)
    val emptyTop = full(s"\n$R.opensearch {}\n")
    assert(StorageLoaderSettings.unknownKeys(emptyTop).exists(_.startsWith(s"$R.opensearch:")))
    // An unknown section is refused once, at its own path, whatever it holds.
    val nested = full(s"\n$R.servng.tables.researcher-metrics = \"x\"\n")
    assert(
      StorageLoaderSettings.unknownKeys(nested) ==
        Vector(s"$R.servng: unknown key (no storage setting reads it; check the spelling)")
    )
    val scalarSection = full(s"\n$R.job-registry.retry = 3\n")
    assert(
      StorageLoaderSettings.unknownKeys(scalarSection) ==
        Vector(s"$R.job-registry.retry: must be a section (an object of settings)")
    )
    val nullSection = full(s"\n$R.bedrock.retry = null\n")
    assert(
      StorageLoaderSettings.unknownKeys(nullSection) ==
        Vector(s"$R.bedrock.retry: must be a section (an object of settings)")
    )
    val notObject = ConfigFactory.parseString(s"$R = 5")
    assert(
      StorageLoaderSettings.unknownKeys(notObject) == Vector(
        s"$R: must be a section (an object of settings)"
      )
    )
    assert(StorageLoaderSettings.unknownKeys(ConfigFactory.empty()) == Vector.empty)
  }

  test("a problem names the key path only, never the value, and bounds the path") {
    val secret = "s3cr3t-VALUE-0123456789"
    val c = full(
      s"""
         |$R.retry.max-attempt = "$secret"
         |$R.neptune.load-role = ["$secret"]
         |$R.serving.reed { run-id = "$secret" }
         |""".stripMargin
    )
    val unknown = StorageLoaderSettings.unknownKeys(c)
    assert(unknown.size == 3, unknown)
    val all = unknown ++ load(c).left.getOrElse(fail("accepted"))
    assert(all.forall(!_.contains(secret)), all)
    val longKey = "k" * 500
    val long = StorageLoaderSettings.unknownKeys(full(s"\n$R.s3.$longKey = 1\n"))
    assert(
      long.size == 1 && long.head.takeWhile(_ != ':').length == StorageLoaderKeys.MaxShownPathChars
    )
  }

  test("the known keys are recorded from every storage reader, below the section only") {
    val known = StorageLoaderKeys.known
    assert(known.forall(_.startsWith(s"$R.")))
    Vector(
      "settings-version",
      "retry.max-attempts",
      "s3.max-manifest-bytes",
      "dynamodb.max-manifest-bytes",
      "dynamodb.tables.artifact-registry",
      "neptune.max-result-limit",
      "s3vectors.columns.source-version",
      "s3vectors.indexes.collaboration-path-v1.non-filterable-keys",
      "s3vectors.indexes.topic-institution-summary-v1.document-types",
      "jsonl.max-line-bytes",
      "item-key-scan.max-rows-per-table",
      "embedding-queue.selection.per-index-max-items.paper-abstract-v1",
      "embedding-queue.time-budget-seconds",
      "bedrock.retry.max-delay-ms",
      "serving.read.max-label-bytes",
      "serving.load.max-rows-per-window",
      "query-audit.table",
      "graph-exploration.max-cursor-bytes",
      "evidence-lookup.max-citations",
      "job-registry.retry.base-delay-ms"
    ).foreach(k => assert(known.contains(s"$R.$k"), k))
    // The physical index names are core's: they are not storage-loader keys.
    assert(!known.exists(_.endsWith(".index-name")))
  }

  // ------------------------------------------------------------------ shipped configurations

  private lazy val repoRoot: Path = {
    val start = Paths.get(System.getProperty("user.dir")).toAbsolutePath
    Iterator
      .iterate(start)(_.getParent)
      .takeWhile(_ != null)
      .find(p =>
        Files.isRegularFile(p.resolve("build.sbt")) && Files.isDirectory(p.resolve("modules"))
      )
      .getOrElse(fail(s"repository root not found from $start"))
  }

  /** Every checked-in `.conf` file that mentions storage-loader (build outputs excluded). */
  private lazy val candidates: Vector[Path] =
    Vector("modules", "infra").flatMap { top =>
      val s = Files.walk(repoRoot.resolve(top))
      try
        s.iterator()
          .asScala
          .filter(p => p.toString.endsWith(".conf") && Files.isRegularFile(p))
          .filterNot(p => repoRoot.relativize(p).iterator().asScala.exists(_.toString == "target"))
          .filter(p => text(p).contains("storage-loader"))
          .toVector
          .sortBy(_.toString)
      finally s.close()
    }

  private def text(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

  /**
   * A run configuration of the operational scripts (`KEY=VALUE` lines, parsed by the script, never
   * HOCON): every line is blank, a `#` comment, or `KEY=VALUE`. Such a file sets no storage-loader
   * key itself; it only mentions the section in comments.
   */
  private def isKeyValueRunFile(p: Path): Boolean =
    text(p).linesIterator
      .map(_.trim)
      .forall(l => l.isEmpty || l.startsWith("#") || l.matches("[A-Z][A-Z0-9_]*=.*"))

  /** The HOCON files among the candidates. */
  private lazy val shipped: Vector[Path] = candidates.filterNot(isKeyValueRunFile)

  private def rel(p: Path): String = repoRoot.relativize(p).toString.replace('\\', '/')

  private def parseShipped(p: Path): Config =
    ConfigFactory
      .parseFile(p.toFile, ConfigParseOptions.defaults().setAllowMissing(false))
      .resolve(ConfigResolveOptions.noSystem())

  test("the shipped configurations are found") {
    val hocon = shipped.map(rel).toSet
    Vector(
      "modules/services/src/universal/conf/scholarchain.conf",
      "modules/services/src/main/resources/scholarchain/services/api-example.conf",
      "modules/services/src/main/resources/scholarchain/services/embedding-ingestion-example.conf",
      "infra/runs/storage-serving.example.conf"
    ).foreach(f => assert(hocon.contains(f), s"$f not found in $hocon"))
    // The script run file is KEY=VALUE (the script generates its HOCON), so it is not parsed here.
    assert(candidates.map(rel).contains("infra/runs/embedding-ingestion.example.conf"))
    assert(!hocon.contains("infra/runs/embedding-ingestion.example.conf"))
  }

  test("every shipped HOCON configuration that sets storage-loader keys holds no unknown key") {
    shipped.foreach { p =>
      val c = parseShipped(p)
      assert(c.hasPath(R), s"${rel(p)} sets no storage-loader key")
      assert(StorageLoaderSettings.unknownKeys(c) == Vector.empty, rel(p))
      // Unset values (__UNSET__) may still refuse the load, but never as an unknown key.
      val errors = load(c).left.getOrElse(Vector.empty)
      assert(!errors.exists(_.contains("unknown key")), s"${rel(p)}: $errors")
    }
  }

  test("the packaged template refuses each contract-test typo") {
    val template = shipped
      .find(_.toString.replace('\\', '/').endsWith("universal/conf/scholarchain.conf"))
      .getOrElse(fail("template not found"))
    Vector("retry.max-attempt = 1", "dynamodb.max-manifest-byte = 64").foreach { line =>
      val c = ConfigFactory.parseString(s"$R.$line").withFallback(parseShipped(template))
      assert(StorageLoaderSettings.unknownKeys(c).size == 1, line)
    }
  }
}
