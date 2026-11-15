package scholarchain.services.runtime

import java.nio.file.Files

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.ingestion.Startup
import scholarchain.services.runtime.RuntimeTestSupport.*

/** The packaged deployment template and its environment substitutions (no AWS). */
class DeploymentConfigSpec extends AnyFunSuite {

  private def file(env: Map[String, String]) =
    DeploymentConfig.load(Template.toString, env).fold(e => fail(e.mkString("; ")), identity)

  test("the packaged template resolves deployment values from SCHOLARCHAIN_ variables") {
    val c = file(Env)
    assert(c.getString("scholarchain.api.server.port") == "0")
    assert(c.getString("scholarchain.api.graph.default-window") == Window)
    assert(c.getString("scholarchain.storage-loader.serving.read.run-id") == RunIdValue)
    assert(c.getString("scholarchain.storage-loader.s3.root-prefix") == "scholarchain/test")
    assert(c.getStringList("scholarchain.storage-loader.neptune.windows").size == 1)
    assert(c.getString("scholarchain.rag.embedding.region") == "us-east-1")
  }

  test("unset variables leave the bounded default or __UNSET__, which every loader refuses") {
    val c = file(Map.empty)
    assert(c.getString("scholarchain.api.server.port") == "8080")
    assert(c.getString("scholarchain.api.jobs.registry-mode") == "durable")
    assert(c.getString("scholarchain.api.graph.default-window") == "__UNSET__")
    assert(c.getString("scholarchain.storage-loader.serving.read.run-id") == "__UNSET__")
    assert(c.getStringList("scholarchain.storage-loader.neptune.windows").isEmpty)
    val refused =
      ApiComposition.loadSettings(Env -- Vector("SCHOLARCHAIN_SERVING_RUN_ID"), None).swap.toOption
    assert(refused.exists(_.exists(_.contains("serving.read.run-id"))), refused)
  }

  test("an environment override wins over the template's default") {
    val c = file(Env + ("SCHOLARCHAIN_API_JOB_REGISTRY_MODE" -> "in-process-local"))
    assert(c.getString("scholarchain.api.jobs.registry-mode") == "in-process-local")
  }

  test("substitutions see only non-secret SCHOLARCHAIN_ variables, never the system environment") {
    assert(DeploymentConfig.visible("SCHOLARCHAIN_GRAPH_WINDOW"))
    assert(!DeploymentConfig.visible("SCHOLARCHAIN_API_KEY"))
    assert(!DeploymentConfig.visible("AWS_SECRET_ACCESS_KEY"))
    assert(!DeploymentConfig.visible("PATH"))
    val dir = Files.createTempDirectory("deploy-conf")
    val leak = overlay(
      dir,
      """scholarchain.api.server.host = ${?SCHOLARCHAIN_API_KEY}
        |scholarchain.api.auth.header = ${?PATH}""".stripMargin
    )
    val c = DeploymentConfig.load(leak.toString, Env + ("PATH" -> "/usr/bin")).toOption.get
    assert(c.getString("scholarchain.api.server.host") == "0.0.0.0")
    assert(c.getString("scholarchain.api.auth.header") == "X-Api-Key")
    assert(DeploymentConfig.envLayer(Env).entrySet().size() < Env.size)
  }

  test("the template holds no secret, account ID, bucket, endpoint, or model ID") {
    val text = Files.readString(Template)
    assert(!text.contains(ApiKeyValue))
    assert(!"[0-9]{12}".r.findFirstIn(text).isDefined, "an account-ID-like number")
    assert(!text.contains("amazon.titan") && !text.contains("anthropic"))
    assert(!text.contains("s3://") && !text.contains("https://"))
  }

  test("the full API configuration loads from the template and the environment") {
    val s = ApiComposition.loadSettings(Env, None).fold(e => fail(e.mkString("\n")), identity)
    assert(s.api.server.port == 0)
    assert(s.runtime == RuntimeSettings(LlmProvider.DeterministicRules, 20))
    assert(s.tables.evidenceBundle == "test-EvidenceBundle")
    assert(s.queryAudit.table == "test-QueryAudit")
    assert(s.servingRead.runId == RunIdValue)
    assert(!s.toString.contains(ApiKeyValue))
  }

  test("runtime settings are bounded and fail closed") {
    val dir = Files.createTempDirectory("deploy-conf")
    def refused(text: String) =
      ApiComposition.loadSettings(Env, Some(overlay(dir, text).toString)).swap.toOption.get
    assert(
      refused("scholarchain.api.runtime.shutdown.drain-seconds = 600")
        .exists(_.contains("drain-seconds: must be in [1, 110]"))
    )
    assert(
      refused("scholarchain.api.runtime.llm-provider = \"bedrock\"")
        .exists(_.contains("llm-provider: not one of deterministic-rules"))
    )
  }

  test("embedding ingestion resolves the same template's substitutions (Startup)") {
    val s = Startup.load(Env).fold(e => fail(e.mkString("\n")), identity)
    assert(s.storage.s3.rootPrefix == "scholarchain/test")
    assert(s.storage.s3vectors.windows == Vector(Window))
  }
}
