package scholarchain.tests.adversarial.config

import com.typesafe.config.{Config, ConfigFactory, ConfigValueFactory}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.{ApiApplication, ApiPorts, ApiSettings, JobRegistryMode}
import scholarchain.storage.jobs.InMemoryJobRegistry
import scholarchain.storage.ports.JobRegistry
import scholarchain.tests.adversarial.api.ApiKit
import scholarchain.tests.adversarial.api.ApiKit.*

/**
 * Phase 11 adversarial category 21, repair round 3 finding N5: the job-registry mode fails closed.
 * `scholarchain.api.jobs.registry-mode` is required with no default; `durable` needs the shared
 * registry passed to `ApiApplication.build`, `in-process-local` refuses one, and `/readyz` reports
 * the configured mode. Owner of the code under test: service-engineer (ApiSettings, ApiApplication,
 * ReadinessService).
 *
 * Requirements:
 *   - R-ADV21-API-MODE-BUILD: `durable` without a registry and `in-process-local` with one both
 *     refuse the start, naming the key; nothing serves.
 *   - R-ADV21-API-MODE-VALUE: a missing, blank, whitespace, `__UNSET__`, wrong-type, case variant,
 *     near-miss, confusable, or canary-carrying value is refused naming the key, and the refusal
 *     never echoes the configured value.
 *   - R-ADV21-API-MODE-READY: `/readyz` reports `jobRegistry` as the configured mode, as a closed
 *     token, on every task and whatever the probe status.
 */
class RegistryModeSpec extends AnyFunSuite {

  private val Key = ApiKit.RegistryModeKey
  private val env = Map(KeyEnvVar -> TestKey)

  /** The kit base (in-process-local) with the mode replaced by a raw config value. */
  private def withMode(v: Option[AnyRef]): Config = {
    val base = ConfigFactory.parseString(configText("")).resolve()
    v.fold(base.withoutPath(Key))(x => base.withValue(Key, ConfigValueFactory.fromAnyRef(x)))
  }

  private def ports(registry: Option[JobRegistry]): ApiPorts = {
    val store = new ScriptedStore
    ApiPorts(
      new ScriptedWorkflow,
      store,
      store,
      new ScriptedEvidence,
      new ScriptedGraph,
      new ScriptedAudits,
      registry
    )
  }

  private def build(
      settings: ApiSettings,
      key: scholarchain.services.api.ApiKey,
      r: Option[JobRegistry]
  ) =
    ApiApplication.build(
      settings,
      key,
      ports(r),
      new SequentialIds,
      java.time.Clock.systemUTC(),
      () => System.nanoTime()
    )

  // ------------------------------------------------------------------ build-time agreement

  test("R-ADV21-API-MODE-BUILD: durable without a registry does not start, naming the key") {
    val (s, key) = load(s"""$Key = "durable"""")
    assert(s.jobs.registryMode == JobRegistryMode.Durable)
    val r = build(s, key, None)
    val problems = r.swap.toOption.getOrElse(fail(s"durable started without a registry: $r"))
    assert(problems.nonEmpty && problems.forall(_.startsWith(s"$Key: ")), problems)
    assert(problems.exists(_.contains("durable")), problems)
    // and the kit's Api refuses the same composition (it is never silently in-process)
    val thrown = intercept[AssertionError](new Api(s"""$Key = "durable""""))
    assert(thrown.getMessage.contains(Key), thrown.getMessage)
  }

  test("R-ADV21-API-MODE-BUILD: in-process-local with a passed registry does not start") {
    val (s, key) = load()
    assert(s.jobs.registryMode == JobRegistryMode.InProcessLocal)
    val reg = InMemoryJobRegistry(s.registry)
    try {
      val r = build(s, key, Some(reg))
      val problems = r.swap.toOption.getOrElse(fail(s"in-process-local took a registry: $r"))
      assert(problems.nonEmpty && problems.forall(_.startsWith(s"$Key: ")), problems)
      assert(problems.exists(_.contains("in-process-local")), problems)
      // an explicit in-process-local override beats the kit's durable switch, and is refused
      val thrown = intercept[AssertionError](
        new Api(s"""$Key = "in-process-local"""", registry = Some(InMemoryJobRegistry(s.registry)))
      )
      assert(thrown.getMessage.contains(Key), thrown.getMessage)
    } finally reg.close()
  }

  test("R-ADV21-API-MODE-BUILD: exactly the two agreeing compositions start and serve") {
    val (local, k1) = load()
    val a = build(local, k1, None).fold(e => fail(e.mkString("; ")), identity)
    try
      assert(
        a.handle(scholarchain.services.api.http.ApiRequest("GET", "/healthz", Nil, ""))
          .status == 200
      )
    finally a.close()
    val (durable, k2) = load(s"""$Key = "durable"""")
    val b = build(durable, k2, Some(InMemoryJobRegistry(durable.registry)))
      .fold(e => fail(e.mkString("; ")), identity)
    try
      assert(
        b.handle(scholarchain.services.api.http.ApiRequest("GET", "/healthz", Nil, ""))
          .status == 200
      )
    finally b.close()
  }

  // ------------------------------------------------------------------ hostile values

  private val Canary = "ADV-MODE-CANARY-arn:aws:iam::123456789012:role/x"

  test(
    "R-ADV21-API-MODE-VALUE: missing, blank, unset, and hostile values fail at the key, unechoed"
  ) {
    val values: Vector[(String, Option[AnyRef])] = Vector(
      "missing" -> None,
      "blank" -> Some(""),
      "whitespace" -> Some("   "),
      "tab" -> Some("\t"),
      "__UNSET__" -> Some("__UNSET__"),
      "padded __UNSET__" -> Some(" __UNSET__ "),
      "upper DURABLE" -> Some("DURABLE"),
      "title Durable" -> Some("Durable"),
      "underscore" -> Some("in_process_local"),
      "prefix in-process" -> Some("in-process"),
      "suffix durable-ish" -> Some("durablex"),
      "confusable durabłe" -> Some("durabłe"),
      "cyrillic а" -> Some("durаble"),
      "zero-width" -> Some("dur​able"),
      "both tokens" -> Some("durable,in-process-local"),
      "canary" -> Some(Canary),
      "number" -> Some(java.lang.Integer.valueOf(1)),
      "boolean" -> Some(java.lang.Boolean.TRUE),
      "list" -> Some(java.util.Arrays.asList("durable")),
      "object" -> Some(java.util.Collections.singletonMap("mode", "durable"))
    )
    val bad = values.flatMap { case (label, v) =>
      ApiSettings.fromConfig(withMode(v), env) match {
        case Right((s, _)) => Vector(s"$label: accepted as ${s.jobs.registryMode}")
        case Left(errs) =>
          val named = errs.exists(_.startsWith(s"$Key: "))
          val others = errs.filterNot(_.startsWith(s"$Key: "))
          val text = errs.mkString(" | ")
          // a value that is a substring of the closed token list cannot be told apart from it
          val tokens = s"$Key: not one of durable, in-process-local"
          val echoed = v.collect {
            case s: String
                if s.trim.nonEmpty && s.trim != "__UNSET__" && !tokens.contains(s.trim) &&
                  text.contains(s.trim) =>
              s.trim
          }
          Vector(
            Option.when(!named)(s"$label: refused without naming $Key: $text"),
            Option.when(others.nonEmpty)(s"$label: unrelated errors: ${others.mkString(" | ")}"),
            echoed.map(e => s"$label: the refusal echoes the value '$e': $text"),
            Option.when(text.contains("ADV-MODE-CANARY") || text.contains("arn:aws"))(
              s"$label: canary leaked: $text"
            )
          ).flatten
      }
    }
    assert(bad.isEmpty, bad.mkString("\n"))
  }

  test("R-ADV21-API-MODE-VALUE: the shipped example alone (registry-mode __UNSET__) never loads") {
    val raw = ConfigFactory
      .parseString(
        """include classpath("scholarchain/services/api-example.conf")
          |scholarchain.api.server.host = "127.0.0.1"
          |scholarchain.api.server.port = 0
          |scholarchain.api.query.sync-timeout-millis = 5000
          |scholarchain.api.query.async-timeout-millis = 10000
          |scholarchain.api.graph.default-window = "2020-2026"
          |""".stripMargin
      )
      .resolve()
    assert(raw.getString(Key) == "__UNSET__")
    val errs = ApiSettings.fromConfig(raw, env).left.toOption.getOrElse(fail("the example loaded"))
    assert(errs.exists(_ == s"$Key: still __UNSET__"), errs)
  }

  // ------------------------------------------------------------------ /readyz

  test("R-ADV21-API-MODE-READY: /readyz reports in-process-local for the kit's local opt-in") {
    withApi() { api =>
      val r = api.get("/readyz", auth = false)
      assert(r.status == 200, r.body)
      assert(json(r)("jobRegistry").str == "in-process-local", r.body)
    }
  }

  test("R-ADV21-API-MODE-READY: /readyz reports durable on both tasks over one shared registry") {
    val store = new InMemoryJobRegistry.Store
    val s = load()._1.registry
    val a = new Api(registry = Some(InMemoryJobRegistry(s, store)))
    val b = new Api(ids = new PrefixedIds("b"), registry = Some(InMemoryJobRegistry(s, store)))
    try
      Seq(a, b).foreach { t =>
        assert(t.settings.jobs.registryMode == JobRegistryMode.Durable)
        val r = t.get("/readyz", auth = false)
        assert(r.status == 200, r.body)
        assert(json(r)("jobRegistry").str == "durable", r.body)
        assert(
          json(r)("checks").arr.exists(c =>
            c("name").str == "job-registry" && c("status").str == "UP"
          ),
          r.body
        )
      }
    finally { a.close(); b.close() }
  }

  test("R-ADV21-API-MODE-READY: a NOT_READY task still reports its mode as a closed token") {
    withApi() { api =>
      api.workflow.readiness = Left("UNAVAILABLE")
      val r = api.get("/readyz", auth = false)
      val body = json(r)
      assert(body("status").str == "NOT_READY", r.body)
      assert(body("jobRegistry").str == "in-process-local", r.body)
      assert(!r.body.contains(Key), "the readiness body carries the token, not configuration")
    }
  }
}
