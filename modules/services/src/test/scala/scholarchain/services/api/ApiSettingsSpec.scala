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
    assert(s.jobs == JobSettings(4, 32, 1000, 3600L))
    assert(s.idempotency == IdempotencySettings(1000, 3600L))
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
      """scholarchain.api.jobs.max-retained = 10
        |scholarchain.api.idempotency.retention-seconds = 7200
        |scholarchain.api.query.default-mode = "LATER"
        |scholarchain.api.auth.min-key-chars = 8
        |scholarchain.api.query.sync-timeout-millis = 0
        |""".stripMargin
    ).swap.toOption.get
    assert(
      e.exists(_.contains("jobs.max-retained: 10 is below worker-threads + queue-capacity (36)"))
    )
    assert(
      e.exists(_.contains("idempotency.retention-seconds: 7200 is above jobs.retention-seconds"))
    )
    assert(e.exists(_.contains("query.default-mode: 'LATER'")))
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
    assert(e.exists(_.contains("graph.default-window: '2026-2020x' is not a canonical")))
  }

  test("every error code has one status in the typed model") {
    val statuses = ErrorCode.values.map(_.status).toSet
    assert(Set(400, 401, 403, 404, 409, 422, 429, 500, 502, 503, 504).subsetOf(statuses))
    assert(ErrorCode.values.map(_.wire).distinct.size == ErrorCode.values.size)
    assert(ErrorCode.values.forall(c => ErrorCode.fromWire(c.wire).contains(c)))
  }
}
