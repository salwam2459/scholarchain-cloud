package scholarchain.services.runtime

import java.nio.file.Files

import scala.collection.mutable

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.{ApiSettings, ApiTestSupport, UnknownKeys}
import scholarchain.services.runtime.RuntimeTestSupport.*

/**
 * Unknown keys in the services-owned configuration sections refuse every entry point (Phase 13
 * human decision on R-P13-CONF-REFUSE): a misspelt bound must not silently fall back to its
 * default. The refusal names the key path, never a value.
 */
class UnknownKeySpec extends AnyFunSuite {

  private val Canary = "unknown-key-value-canary-9d1e"

  private def conf(line: String) = {
    val dir = Files.createTempDirectory("unknown-key")
    overlay(dir, line).toString
  }

  private val ServicesTypos = Vector(
    "scholarchain.api.server.max-request-byte" -> "scholarchain.api.server.max-request-byte",
    "scholarchain.api.runtime.shutdown.drain-second" ->
      "scholarchain.api.runtime.shutdown.drain-second",
    "scholarchain.api.runtime.llm-providr" -> "scholarchain.api.runtime.llm-providr",
    "scholarchain.api.query.sync-timout-millis" -> "scholarchain.api.query.sync-timout-millis",
    "scholarchain.api.resilience.graph-exploration.max-attempt" ->
      "scholarchain.api.resilience.graph-exploration.max-attempt",
    "scholarchain.api.resilience.unknown-dependency.max-attempts" ->
      "scholarchain.api.resilience.unknown-dependency",
    "scholarchain.api.serverr.port" -> "scholarchain.api.serverr",
    "scholarchain.ingestion.labels.max-entrie" -> "scholarchain.ingestion.labels.max-entrie",
    "scholarchain.apii.server.port" -> "scholarchain.apii"
  )

  test("the API server refuses an unknown services key with exit 3, naming the key only") {
    ServicesTypos.foreach { case (key, named) =>
      val out = mutable.Buffer.empty[String]
      val b = new FakeApiBackends
      val r = new ApiServerApp(Env, b, l => out += l, _ => ())
        .start(Vector("--config", conf(s"""$key = "$Canary"""")))
      r.foreach(_.shutdown())
      assert(r.left.toOption.contains(ServerExit.ConfigRefused), s"$key: $out")
      assert(b.calls.isEmpty, s"$key: ${b.calls}")
      val problems = ujson.read(out.last)("problems").arr.map(_.str)
      assert(problems.exists(_.startsWith(s"$named: unknown key")), s"$key: $problems")
      assert(!out.mkString.contains(Canary), s"$key: the value was printed")
    }
  }

  test("the loader refuses the same unknown keys with exit 3 before any store is built") {
    val m = "s3://test-curated-bucket/runs/r1/_reports/load-manifests/dynamodb.json"
    ServicesTypos.foreach { case (key, named) =>
      val out = mutable.Buffer.empty[String]
      val b = new RecordingLoaderBackends
      val code = new LoaderApp(Env, b, l => out += l)
        .run(
          Vector("dynamodb", "--manifest", m, "--run-id", RunIdValue, "--config", conf(s"$key = 7"))
        )
      assert(code == LoaderExit.ConfigRefused, s"$key: $out")
      assert(b.calls.isEmpty, s"$key: ${b.calls}")
      val problems = ujson.read(out.head)("problems").arr.map(_.str)
      assert(problems.exists(_.startsWith(s"$named: unknown key")), s"$key: $problems")
    }
  }

  private val StorageTypo = "scholarchain.storage-loader.s3.max-part"
  private val ServicesTypo = "scholarchain.api.server.max-request-byte"

  test(
    "R-P13-CONF-REFUSE: one refusal lists a storage-loader typo with the services typos (exit 3)"
  ) {
    val file = conf(s"""$StorageTypo = "$Canary"\n$ServicesTypo = "$Canary"""")
    // DeploymentConfig itself names the storage-loader key, beside the services key.
    val problems = DeploymentConfig.load(file, Env).left.getOrElse(fail("the typo was accepted"))
    assert(problems.exists(_.startsWith(s"$StorageTypo: unknown key")), problems)
    assert(problems.exists(_.startsWith(s"$ServicesTypo: unknown key")), problems)
    assert(!problems.mkString.contains(Canary), "the value was printed")

    // The API server never reads storage-loader, so only this wiring refuses the storage typo.
    val out = mutable.Buffer.empty[String]
    val b = new FakeApiBackends
    val r = new ApiServerApp(Env, b, l => out += l, _ => ())
      .start(Vector("--config", conf(s"""$StorageTypo = "$Canary"""")))
    r.foreach(_.shutdown())
    assert(r.left.toOption.contains(ServerExit.ConfigRefused), out)
    assert(b.calls.isEmpty, b.calls)
    val refused = ujson.read(out.last)("problems").arr.map(_.str)
    assert(refused.exists(_.startsWith(s"$StorageTypo: unknown key")), refused)
    assert(!out.mkString.contains(Canary), "the value was printed")

    // The loader reports both keys in its single refusal before any store is built.
    val lout = mutable.Buffer.empty[String]
    val lb = new RecordingLoaderBackends
    val m = "s3://test-curated-bucket/runs/r1/_reports/load-manifests/dynamodb.json"
    val code = new LoaderApp(Env, lb, l => lout += l)
      .run(Vector("dynamodb", "--manifest", m, "--run-id", RunIdValue, "--config", file))
    assert(code == LoaderExit.ConfigRefused, lout)
    assert(lb.calls.isEmpty, lb.calls)
    assert(lout.count(_.contains("\"problems\"")) == 1, lout)
    val lproblems = ujson.read(lout.head)("problems").arr.map(_.str)
    assert(lproblems.exists(_.startsWith(s"$StorageTypo: unknown key")), lproblems)
    assert(lproblems.exists(_.startsWith(s"$ServicesTypo: unknown key")), lproblems)
    assert(!lout.mkString.contains(Canary), "the value was printed")
  }

  test(
    "the unchanged template, and keys outside scholarchain (substitution helpers), are accepted"
  ) {
    assert(DeploymentConfig.load(Template.toString, Env).isRight)
    assert(DeploymentConfig.load(conf("helper.anything = 1"), Env).isRight)
    // An object where a leaf is expected is the reader's type error, not an unknown key.
    val c = DeploymentConfig.load(conf("scholarchain.api.server.port { x = 1 }"), Env)
    assert(c.isRight, c)
  }

  test("every key the API reads is in ApiSettings.Keys (the example file has no unknown key)") {
    val example = ConfigFactory.parseString(ApiTestSupport.configText("")).resolve()
    assert(ApiSettings.unknownKeys(example).isEmpty, ApiSettings.unknownKeys(example))
    val typo = ConfigFactory
      .parseString(ApiTestSupport.configText("scholarchain.api.ids.max-job-id-char = 64"))
      .resolve()
    val problems = ApiSettings
      .fromConfig(typo, Map(ApiTestSupport.KeyEnvVar -> ApiTestSupport.TestKey))
      .left
      .getOrElse(fail("the typo was accepted"))
    assert(
      problems == Vector(
        "scholarchain.api.ids.max-job-id-char: unknown key (no setting reads it; check the spelling)"
      )
    )
  }

  test("UnknownKeys: nulls, empty objects, quoted keys, and long paths are reported bounded") {
    val c = ConfigFactory.parseString(
      s"""r { a = 1, b { c = 2 }, d = null, e {}, "x.y" = 3, ${"k" * 500} = 4, keep { any = 5 } }"""
    )
    val problems = UnknownKeys.problems(c, "r", Set("a", "b.c"), delegated = Set("keep"))
    assert(problems.size == 4, problems)
    assert(problems.exists(_.startsWith("r.d:")) && problems.exists(_.startsWith("r.e:")))
    assert(problems.exists(_.startsWith("r.\"x.y\":")), problems)
    assert(problems.forall(_.length <= UnknownKeys.MaxShownPathChars + 60), problems)
    assert(UnknownKeys.problems(c, "absent", Set.empty).isEmpty)
  }
}
