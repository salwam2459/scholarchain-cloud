package scholarchain.tests.runtime

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import com.typesafe.config.{ConfigFactory, ConfigResolveOptions}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.ingestion.Startup
import scholarchain.services.runtime.*
import scholarchain.tests.runtime.RuntimeKit.*

/**
 * Phase 13 adversarial suite for the deployment configuration of the services image: the packaged
 * HOCON template `modules/services/src/universal/conf/scholarchain.conf` and its reader
 * `scholarchain.services.runtime.DeploymentConfig` (owner of the code under test: service-engineer;
 * WO-13-01).
 *
 * Requirements:
 *   - R-P13-CONF-ENVONLY: the template, unchanged, yields a complete API, loader, and ingestion
 *     configuration from task environment variables alone (no override file).
 *   - R-P13-CONF-SECRET: a variable whose name contains KEY, SECRET, TOKEN, PASSWORD, CREDENTIAL,
 *     or SESSION (any case), or that lacks the SCHOLARCHAIN_ prefix, is never substituted into a
 *     configuration value, and its value never appears in a refusal.
 *   - R-P13-CONF-REFUSE: a missing required value, or an unknown key, is refused: the API server
 *     exits CONFIG_REFUSED (3) and builds no networked port, naming the key and never a value.
 *   - R-P13-CONF-LITERALS: the template holds no bucket, account ID, ARN, endpoint, Region, model
 *     ID, or secret literal (CLAUDE.md "Configuration is externalized").
 */
class DeploymentConfigHostileSpec extends AnyFunSuite {

  private def startApi(env: Map[String, String], args: String*) = {
    val out = mutable.Buffer.empty[String]
    val backends = new KitApiBackends
    val r = new ApiServerApp(env, backends, line => out += line, _ => ()).start(args.toVector)
    r.foreach(_.shutdown())
    (r.left.toOption, out.toVector, backends)
  }

  private def problems(out: Vector[String]): Vector[String] =
    out.lastOption.toVector
      .flatMap(l => ujson.read(l).obj.get("problems").toVector)
      .flatMap(_.arr)
      .map(_.str)

  // ------------------------------------------------------------------ env-only

  test("R-P13-CONF-ENVONLY: the unchanged template plus task variables configures every workload") {
    val file =
      DeploymentConfig.load(Template.toString, Env).fold(e => fail(e.mkString("; ")), identity)
    assert(file.getInt("scholarchain.config-version") == 1)
    val api = ApiComposition.loadSettings(Env, None).fold(e => fail(e.mkString("\n")), identity)
    assert(api.servingRead.runId == RunIdValue)
    assert(api.tables.evidenceBundle == "p13-EvidenceBundle")
    assert(api.storage.s3.rootPrefix == "scholarchain/p13")
    val ingestion = Startup.load(Env).fold(e => fail(e.mkString("\n")), identity)
    assert(ingestion.storage.s3vectors.windows == Vector(Window))
    // The API server really starts from it (fakes only) and says which client it runs.
    val (refused, out, b) = startApi(Env)
    assert(refused.isEmpty, out)
    val status = ujson.read(out.head)
    assert(status("status").str == "SERVING" && status("llmProvider").str == "deterministic-rules")
    assert(b.obtained.contains("graph") && b.obtained.contains("jobRegistry"), b.obtained)
  }

  // ------------------------------------------------------------------ secrets

  private val SecretWords = Vector("KEY", "SECRET", "TOKEN", "PASSWORD", "CREDENTIAL", "SESSION")

  /** Secret-named variables: every word, as a prefix, suffix, infix, and in mixed case. */
  private val SecretNames: Vector[String] = SecretWords.flatMap { w =>
    val mixed = s"${w.head}${w.tail.toLowerCase}"
    Vector(
      s"SCHOLARCHAIN_$w",
      s"SCHOLARCHAIN_API_$w",
      s"SCHOLARCHAIN_${w}_VALUE",
      s"SCHOLARCHAIN_X${w}X",
      s"SCHOLARCHAIN_$mixed",
      s"SCHOLARCHAIN_${w.toLowerCase}"
    )
  } ++ Vector(
    "SCHOLARCHAIN_API_KEY",
    "SCHOLARCHAIN_AWS_SECRET_ACCESS_KEY",
    "SCHOLARCHAIN_AWS_SESSION_TOKEN",
    "SCHOLARCHAIN_DB_PASSWORD",
    "SCHOLARCHAIN_MONKEYS",
    "SCHOLARCHAIN_GITHUB_PAT_TOKEN"
  )

  /** Variables without the SCHOLARCHAIN_ prefix (the JVM environment as a whole). */
  private val ForeignNames = Vector(
    "AWS_SECRET_ACCESS_KEY",
    "AWS_ACCESS_KEY_ID",
    "PATH",
    "HOME",
    "scholarchain_graph_window",
    "XSCHOLARCHAIN_GRAPH_WINDOW",
    "Scholarchain_GRAPH_WINDOW"
  )

  test("R-P13-CONF-SECRET: no secret-named or foreign variable is visible to substitutions") {
    (SecretNames ++ ForeignNames).foreach { n =>
      assert(!DeploymentConfig.visible(n), s"$n is visible to substitutions")
    }
    assert(DeploymentConfig.visible("SCHOLARCHAIN_GRAPH_WINDOW"), "control")
    val layer = DeploymentConfig.envLayer(
      Env ++ (SecretNames ++ ForeignNames).map(_ -> "p13-canary-value")
    )
    val leaked =
      layer.entrySet().asScala.map(_.getValue.unwrapped.toString).filter(_ == "p13-canary-value")
    assert(leaked.isEmpty, s"${leaked.size} secret values in the substitution layer")
  }

  test("R-P13-CONF-SECRET: an optional substitution of a secret keeps the template's value") {
    val names = (SecretNames ++ ForeignNames).distinct
    val canary = (n: String) => s"p13-canary-${n.hashCode.abs}-value"
    val text = names.zipWithIndex
      .map { case (n, i) => s"""p13probe.k$i = "default-$i"\np13probe.k$i = $${?"$n"}""" }
      .mkString("\n")
    val env = Env ++ names.map(n => n -> canary(n))
    val c = DeploymentConfig.load(overlay(text).toString, env).fold(e => fail(e.mkString), identity)
    names.zipWithIndex.foreach { case (n, i) =>
      assert(c.getString(s"p13probe.k$i") == s"default-$i", s"$n was substituted")
    }
    val all = c.root.render(com.typesafe.config.ConfigRenderOptions.concise)
    names.foreach(n => assert(!all.contains(canary(n)), s"the value of $n is in the config"))
    assert(!all.contains(ApiKeyValue), "the API key is in the resolved config")
  }

  test("R-P13-CONF-SECRET: a required substitution of a secret is refused, never resolved") {
    SecretNames.distinct.foreach { n =>
      val p = overlay(s"scholarchain.api.server.host = $${$n}")
      val env = Env + (n -> "p13-required-canary-value")
      DeploymentConfig.load(p.toString, env) match {
        case Right(c) => fail(s"$n resolved to '${c.getString("scholarchain.api.server.host")}'")
        case Left(errs) =>
          assert(!errs.mkString.contains("p13-required-canary-value"), errs)
          assert(!errs.mkString.contains(ApiKeyValue), errs)
      }
    }
  }

  test("R-P13-CONF-SECRET: system properties are never a substitution source") {
    val prop = "SCHOLARCHAIN_P13_PROBE_PROPERTY"
    System.setProperty(prop, "p13-sysprop-canary")
    try {
      val p = overlay(s"""p13probe.v = "unset"\np13probe.v = $${?$prop}""")
      val c = DeploymentConfig.load(p.toString, Env).fold(e => fail(e.mkString), identity)
      assert(c.getString("p13probe.v") == "unset")
    } finally { System.clearProperty(prop); () }
  }

  test("R-P13-CONF-SECRET: the API key is never printed, even when it is the refused value") {
    val short = "p13-short-key"
    val (code, out, _) = startApi(Env + ("SCHOLARCHAIN_API_KEY" -> short))
    assert(code.contains(ServerExit.ConfigRefused), out)
    assert(!out.mkString.contains(short), out)
    val (code2, out2, _) = startApi(Env - "SCHOLARCHAIN_GRAPH_WINDOW")
    assert(code2.contains(ServerExit.ConfigRefused), out2)
    assert(!out2.mkString.contains(ApiKeyValue), out2)
  }

  // ------------------------------------------------------------------ refusals (exit 3)

  /** Variables whose absence must refuse the API start (the template's __UNSET__ values). */
  private val RequiredForApi = Vector(
    "SCHOLARCHAIN_API_KEY",
    "SCHOLARCHAIN_GRAPH_WINDOW",
    "SCHOLARCHAIN_SERVING_RUN_ID",
    "SCHOLARCHAIN_SERVING_SNAPSHOT",
    "SCHOLARCHAIN_S3_ROOT_PREFIX",
    "SCHOLARCHAIN_NEPTUNE_LOAD_ROLE_ARN",
    "SCHOLARCHAIN_AWS_REGION",
    "SCHOLARCHAIN_CURATED_BUCKET",
    "SCHOLARCHAIN_VECTOR_BUCKET",
    "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX",
    "SCHOLARCHAIN_NEPTUNE_ENDPOINT",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID",
    "SCHOLARCHAIN_CONFIG_FILE"
  )

  test("R-P13-CONF-REFUSE: each missing required variable refuses the API start (exit 3)") {
    RequiredForApi.foreach { n =>
      val (code, out, b) = startApi(Env - n)
      assert(code.contains(ServerExit.ConfigRefused), s"without $n: $code $out")
      assert(b.obtained.isEmpty, s"without $n a port was built: ${b.obtained}")
      assert(problems(out).nonEmpty, s"without $n: no problem listed")
    }
  }

  test("R-P13-CONF-REFUSE: an empty or blank required value refuses the start (exit 3)") {
    Vector(
      "SCHOLARCHAIN_GRAPH_WINDOW",
      "SCHOLARCHAIN_SERVING_RUN_ID",
      "SCHOLARCHAIN_S3_ROOT_PREFIX"
    )
      .foreach { n =>
        Vector("", "   ", "__UNSET__").foreach { v =>
          val (code, out, b) = startApi(Env + (n -> v))
          assert(code.contains(ServerExit.ConfigRefused), s"$n='$v': $code $out")
          assert(b.obtained.isEmpty, b.obtained)
        }
      }
  }

  test("R-P13-CONF-REFUSE: a hostile value of a bounded key refuses the start (exit 3)") {
    Vector(
      "scholarchain.api.runtime.shutdown.drain-seconds = 0",
      "scholarchain.api.runtime.shutdown.drain-seconds = 111",
      "scholarchain.api.runtime.shutdown.drain-seconds = \"20s\"",
      "scholarchain.api.runtime.llm-provider = \"bedrock-claude\"",
      "scholarchain.api.runtime.settings-version = 2",
      "scholarchain.api.jobs.registry-mode = \"shared-memory\"",
      "scholarchain.api.server.max-request-bytes = -1",
      "scholarchain.api.auth.min-key-chars = 0",
      "scholarchain.config-version = 2"
    ).foreach { line =>
      val (code, out, b) = startApi(Env, "--config", overlay(line).toString)
      assert(code.contains(ServerExit.ConfigRefused), s"$line: $code $out")
      assert(b.obtained.isEmpty, s"$line: ${b.obtained}")
    }
  }

  test("R-P13-CONF-REFUSE: an unknown key in a services section refuses the start (exit 3)") {
    // A misspelt bound is silently ignored if unknown keys are accepted: the default then applies
    // while the operator believes the override is in force (for example a drain budget).
    val typos = Vector(
      "scholarchain.api.server.max-request-byte = 1024",
      "scholarchain.api.runtime.shutdown.drain-second = 5",
      "scholarchain.api.query.sync-timout-millis = 1000",
      "scholarchain.storage-loader.retry.max-attempt = 1",
      "scholarchain.storage-loader.dynamodb.max-manifest-byte = 64",
      "scholarchain.apii.server.port = 9"
    )
    val m = "s3://p13-curated-bucket/runs/r1/_reports/load-manifests/dynamodb.json"
    val accepted = typos.flatMap { line =>
      val conf = overlay(line).toString
      val (code, out, b) = startApi(Env, "--config", conf)
      val api =
        if (code.contains(ServerExit.ConfigRefused) && b.obtained.isEmpty) None
        else Some(s"api: '$line' -> ${code.fold("SERVING")(_.toString)} ${out.take(1)}")
      val lb = new RecordingLoaderBackends
      val loaderOut = mutable.Buffer.empty[String]
      val lc = new LoaderApp(Env, lb, line => loaderOut += line)
        .run(Vector("dynamodb", "--manifest", m, "--run-id", RunIdValue, "--config", conf))
      val loader =
        if (lc == LoaderExit.ConfigRefused && lb.obtained.isEmpty) None
        else Some(s"loader: '$line' -> exit $lc, built ${lb.obtained}")
      api.toVector ++ loader.toVector
    }
    assert(accepted.isEmpty, "unknown keys accepted:\n" + accepted.mkString("\n"))
  }

  test("R-P13-CONF-REFUSE: an unparsable or missing --config file refuses the start (exit 3)") {
    Vector(
      standalone("scholarchain { api { ").toString,
      standalone("include file(\"/no/such/p13/include.conf\")\nscholarchain.x = 1").toString,
      "/no/such/p13/deployment.conf"
    ).foreach { p =>
      val (code, out, b) = startApi(Env, "--config", p)
      assert(code.contains(ServerExit.ConfigRefused), s"$p: $code $out")
      assert(b.obtained.isEmpty)
    }
  }

  // ------------------------------------------------------------------ literals

  test("R-P13-CONF-LITERALS: the template holds no account ID, ARN, endpoint, Region, or secret") {
    val code = TemplateText.linesIterator.map(_.replaceAll("#.*$", "")).mkString("\n")
    val forbidden: Vector[(String, scala.util.matching.Regex)] = Vector(
      "12-digit account ID" -> "(?<![0-9])[0-9]{12}(?![0-9])".r,
      "ARN" -> "arn:aws".r,
      "S3 URI" -> "s3://".r,
      "URL" -> "(?i)https?://".r,
      "AWS host name" -> "(?i)amazonaws\\.com".r,
      "Region" -> "\\b(us|eu|ap|sa|ca|me|af|il|mx)-(gov-)?(north|south|east|west|central)(east|west)?-[0-9]\\b".r,
      "access key ID" -> "(AKIA|ASIA)[0-9A-Z]{16}".r,
      "Bedrock model ID" ->
        "(?i)\\b(amazon|anthropic|cohere|meta|mistral|ai21|stability|deepseek|writer)\\.[a-z0-9-]+".r,
      "versioned model ID" -> "[a-z0-9-]+-v[0-9]+:[0-9]+".r
    )
    forbidden.foreach { case (what, re) =>
      val hits = re.findAllIn(code).toVector
      assert(hits.isEmpty, s"$what literal in the template: $hits")
    }
  }

  test("R-P13-CONF-LITERALS: every bucket, endpoint, model, Region, ARN, and run key is unset") {
    val c =
      DeploymentConfig.load(Template.toString, Map.empty).fold(e => fail(e.mkString), identity)
    // The last path segment names a deployment-specific value. Token counts (token-budget,
    // bytes-per-token, max-*-tokens) are bounds, so "token" is matched only as a credential name.
    val sensitive =
      ("(?i)(.*-)?(bucket|endpoint|model-id|region|arn|run-id|snapshot|account-id|secret|password" +
        "|access-key|api-key|key|session-token|auth-token|bearer-token)").r
    val offenders = c.entrySet().asScala.toVector.flatMap { e =>
      val k = e.getKey
      val v = String.valueOf(e.getValue.unwrapped)
      // A boolean or a number (require-api-key, a bound) is a switch, not a deployment literal.
      val switch =
        Set(com.typesafe.config.ConfigValueType.BOOLEAN, com.typesafe.config.ConfigValueType.NUMBER)
          .contains(e.getValue.valueType)
      val allowed = switch || v == "__UNSET__" || v == "[]" ||
        (k == "scholarchain.models.llm-model-id" && v == "deterministic-rules")
      if (sensitive.matches(k.split('.').last) && !allowed) Some(s"$k = $v") else None
    }
    assert(offenders.isEmpty, offenders.mkString("\n"))
    // and the API key is referenced only by variable name
    assert(c.getString("scholarchain.api.auth.key-env-var") == "SCHOLARCHAIN_API_KEY")
    assert(!c.hasPath("scholarchain.api.auth.key"))
  }

  test("R-P13-CONF-LITERALS: the template parses strictly on its own, with no system layer") {
    val parsed = ConfigFactory.parseFile(Template.toFile)
    val resolved = parsed.resolve(ConfigResolveOptions.noSystem())
    assert(resolved.getInt("scholarchain.config-version") == 1)
    assert(resolved.getString("scholarchain.api.auth.header") == "X-Api-Key")
  }
}
