package scholarchain.services.api

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*

/** The `scholarchain.api` section, the API key source, and the bounds cross-checks. */
class ApiSettingsSpec extends AnyFunSuite {

  private def load(overrides: String, env: Map[String, String] = Map(KeyEnvVar -> TestKey)) =
    ApiSettings.fromConfig(ConfigFactory.parseString(configText(overrides)).resolve(), env)

  test("the example with its deployment values set loads every bound from configuration") {
    val (s, key) = load("").fold(e => fail(e.mkString("; ")), identity)
    assert(s.server.host == "127.0.0.1" && s.server.maxRequestBytes == 16384)
    assert(s.auth == AuthSettings("X-Api-Key", "SCHOLARCHAIN_API_KEY", 32))
    assert(s.query.defaultMode == QueryMode.Sync && s.query.maxQuestionChars == 600)
    assert(
      s.query.timeoutFor(QueryMode.Sync) == 5000L && s.query.timeoutFor(QueryMode.Async) == 10000L
    )
    assert(s.jobs == JobSettings(4, 32, 100L, JobRegistryMode.InProcessLocal))
    assert(s.registry.table == "JobRegistry" && s.registry.jobRetentionSeconds == 3600L)
    assert(s.registry.idempotencyRetentionSeconds == 3600L && s.registry.maxIdBytes == 512)
    assert(s.ids.maxJobIdChars == 128)
    assert(
      s.graph == GraphApiSettings(
        Vector(scholarchain.core.EdgeType.CoauthoredWith),
        "2020-2026",
        1,
        2,
        20,
        50,
        3000L,
        2048
      )
    )
    assert(s.evidence == EvidenceApiSettings(600))
    assert(key.toString == "ApiKey(<redacted>)")
  }

  test("the unedited example refuses to start: host and port are still __UNSET__") {
    val raw = ConfigFactory.parseResources("scholarchain/services/api-example.conf").resolve()
    val errors = ApiSettings.fromConfig(raw, Map(KeyEnvVar -> TestKey)).swap.toOption.get
    assert(errors.exists(_.startsWith("scholarchain.api.server.host: still __UNSET__")))
    assert(errors.exists(_.startsWith("scholarchain.api.server.port")))
  }

  test("a missing or short API key refuses the start without printing the value") {
    val missing = load("", Map.empty).swap.toOption.get
    assert(
      missing == Vector(
        "SCHOLARCHAIN_API_KEY: required (the API key, injected from AWS Secrets Manager)"
      )
    )
    val shortKey = "short-dummy-key"
    val short = load("", Map(KeyEnvVar -> shortKey)).swap.toOption.get
    assert(short.size == 1 && short.head.contains("shorter than"))
    assert(!short.head.contains(shortKey))
  }

  test("bounds that cannot hold are refused") {
    val e = load(
      """scholarchain.api.jobs.poll-interval-millis = 10001
        |scholarchain.api.query.default-mode = "LATER"
        |scholarchain.api.auth.min-key-chars = 8
        |scholarchain.api.query.sync-timeout-millis = 0
        |""".stripMargin
    ).swap.toOption.get
    assert(e.exists(_.contains("jobs.poll-interval-millis: must be in [1, 10000]")))
    assert(e.exists(_.contains("query.default-mode: not one of SYNC, ASYNC")))
    assert(e.exists(_.contains("auth.min-key-chars: must be in [16,")))
    assert(e.exists(_.contains("query.sync-timeout-millis: must be in [1,")))
  }

  test("graph defaults above their maxima and a malformed default window are refused") {
    val e = load(
      """scholarchain.api.graph.default-depth = 3
        |scholarchain.api.graph.default-limit = 51
        |scholarchain.api.graph.default-window = "2026-2020x"
        |""".stripMargin
    ).swap.toOption.get
    assert(e.exists(_.contains("graph.default-depth: 3 is above max-depth 2")))
    assert(e.exists(_.contains("graph.default-limit: 51 is above max-limit 50")))
    assert(e.exists(_.contains("graph.default-window: not a canonical")))
  }

  // ---- Phase 11 repair D-D1: retentions the registry would overflow are refused at startup

  private val Registry = "scholarchain.storage-loader.job-registry"

  test("a job or key retention above 30 days (up to Long.MaxValue) is refused, naming the key") {
    val huge = Long.MaxValue
    val cases = Vector(
      s"$Registry.idempotency-retention-seconds = $huge\n$Registry.job-retention-seconds = $huge" ->
        Vector("idempotency-retention-seconds", "job-retention-seconds"),
      s"$Registry.job-retention-seconds = $huge" -> Vector("job-retention-seconds"),
      s"$Registry.job-retention-seconds = 2592001" -> Vector("job-retention-seconds")
    )
    cases.foreach { case (o, keys) =>
      val e = load(o).swap.toOption.getOrElse(fail(s"accepted: $o"))
      keys.foreach(k =>
        assert(e.exists(_.startsWith(s"$Registry.$k: must be <= 2592000 (30 days)")), e)
      )
    }
    // the bound itself is accepted, and it is what the registry runs with
    val (s, _) = load(
      s"$Registry.idempotency-retention-seconds = 2592000\n$Registry.job-retention-seconds = 2592000"
    ).fold(e => fail(e.mkString("; ")), identity)
    assert(s.registry.jobRetentionSeconds == ApiSettings.MaxRetentionSeconds)
    assert(s.registry.idempotencyRetentionSeconds == ApiSettings.MaxRetentionSeconds)
  }

  test("the job-registry section is required and its identifiers must hold the API's") {
    val missing = ApiSettings
      .fromConfig(
        ConfigFactory
          .parseString(configText(""))
          .resolve()
          .withoutPath(s"$Registry.table"),
        Map(KeyEnvVar -> TestKey)
      )
      .swap
      .toOption
      .get
    assert(missing.exists(_.startsWith(s"$Registry.table")), missing)
    val e = load(s"$Registry.max-id-bytes = 100").swap.toOption.get
    assert(e.exists(_.contains("ids.max-idempotency-key-chars: 128 is above")), e)
    assert(e.exists(_.contains("ids.max-job-id-chars: 128 is above")), e)
    val other = ApiSettings
      .fromConfig(
        ConfigFactory.parseString(configText("")).resolve(),
        Map(KeyEnvVar -> TestKey),
        Vector("JobRegistry")
      )
      .swap
      .toOption
      .get
    assert(other.exists(_.contains("already another table's name")), other)
  }

  // ---- Phase 11 repair D-D2: refusals name the key, never the configured value

  test("a secret pasted into any text setting is refused without being echoed") {
    val canary = "sk_live_dummy_canary_0123456789abcdef" // no name pattern accepts it
    val fields = Vector(
      "auth.key-env-var",
      "auth.header",
      "query.default-mode",
      "graph.default-window",
      "metrics.enabled",
      "server.port",
      "jobs.worker-threads",
      "resilience.graph-exploration.max-attempts"
    )
    fields.foreach { f =>
      val e = load(s"""scholarchain.api.$f = "$canary"""").swap.toOption
      assert(e.isDefined, s"$f accepted the canary")
      assert(e.get.exists(_.startsWith(s"scholarchain.api.$f")), s"$f is not named: ${e.get}")
      assert(!e.get.mkString("\n").contains(canary), s"$f echoes its value: ${e.get}")
    }
    val edges = load(s"""scholarchain.api.graph.edge-types = ["$canary"]""").swap.toOption.get
    assert(edges.exists(_.startsWith("scholarchain.api.graph.edge-types")))
    assert(!edges.mkString("\n").contains(canary))
  }

  test("every error code has one status in the typed model") {
    val statuses = ErrorCode.values.map(_.status).toSet
    assert(Set(400, 401, 403, 404, 409, 422, 429, 500, 502, 503, 504).subsetOf(statuses))
    assert(ErrorCode.values.map(_.wire).distinct.size == ErrorCode.values.size)
    assert(ErrorCode.values.forall(c => ErrorCode.fromWire(c.wire).contains(c)))
  }
}
