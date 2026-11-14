package scholarchain.services.api

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.ops.ReadinessView
import scholarchain.storage.jobs.{InMemoryJobRegistry, ItemStoreJobRegistry}

/**
 * Phase 11 repair loop, round 3, finding N5. The job registry fails closed: the required setting
 * `scholarchain.api.jobs.registry-mode` (no default) must name `durable`, which needs the shared
 * registry passed in, or `in-process-local`, the explicit opt-in to the single-process registry. A
 * composition that forgets the durable registry does not start, and `/readyz` reports the mode.
 */
class Repair03RegistryModeSpec extends AnyFunSuite {

  private val Key = "scholarchain.api.jobs.registry-mode"

  private def errorsOf(c: com.typesafe.config.Config): Vector[String] =
    ApiSettings.fromConfig(c, Map(KeyEnvVar -> TestKey)).swap.toOption.getOrElse(fail("accepted"))

  private def build(settings: ApiSettings, key: ApiKey, registry: Option[ItemStoreJobRegistry]) =
    ApiApplication.build(
      settings,
      key,
      ApiPorts(
        new FakeWorkflow(null),
        (_, _) => Right(None),
        (_, _) => Right(None),
        _ => Right(None),
        GraphFixtures.exploration(),
        _ => Right(None),
        registry
      ),
      new SequentialIds,
      java.time.Clock.systemUTC(),
      () => System.nanoTime()
    )

  test("N5: the example ships registry-mode unset, and an unset mode refuses the start") {
    val raw = ConfigFactory.parseResources("scholarchain/services/api-example.conf").resolve()
    assert(raw.getString(Key) == "__UNSET__")
    val unset = errorsOf(
      ConfigFactory
        .parseString(configText(""))
        .resolve()
        .withValue(Key, com.typesafe.config.ConfigValueFactory.fromAnyRef("__UNSET__"))
    )
    assert(unset == Vector(s"$Key: still __UNSET__"), unset)
  }

  test("N5: a missing registry-mode refuses the start naming the key (there is no default)") {
    val missing = errorsOf(ConfigFactory.parseString(configText("")).resolve().withoutPath(Key))
    assert(missing.size == 1 && missing.head.startsWith(s"$Key: "), missing)
  }

  test("N5: an unknown registry-mode is refused without echoing the value") {
    val e = errorsOf(
      ConfigFactory.parseString(configText(s"""$Key = "shared-maybe"""")).resolve()
    )
    assert(e == Vector(s"$Key: not one of durable, in-process-local"), e)
    assert(!e.mkString.contains("shared-maybe"))
    assert(JobRegistryMode.fromWire("DURABLE").isEmpty, "tokens are exact")
  }

  test("N5: durable without a registry does not start, naming the key and the missing port") {
    val (s, key) = loadSettings(s"""$Key = "durable"""")
    assert(s.jobs.registryMode == JobRegistryMode.Durable)
    val problems = build(s, key, None).swap.toOption.getOrElse(fail("built without a registry"))
    assert(problems.size == 1, problems)
    assert(problems.head.startsWith(s"$Key: durable requires the shared durable job registry"))
    assert(problems.head.contains("ApiPorts.registry"))
  }

  test("N5: in-process-local refuses a passed registry (the mode would misreport)") {
    val (s, key) = loadSettings(s"""$Key = "in-process-local"""")
    val reg = InMemoryJobRegistry(s.registry)
    try {
      val problems = build(s, key, Some(reg)).swap.toOption.getOrElse(fail("built"))
      assert(
        problems == Vector(
          ApiApplication.registryProblems(JobRegistryMode.InProcessLocal, true).head
        )
      )
      assert(problems.head.startsWith(s"$Key: in-process-local runs storage's in-process registry"))
    } finally reg.close()
  }

  test("N5: durable with a registry starts and /readyz reports jobRegistry = durable") {
    val (s, key) = loadSettings(s"""$Key = "durable"""")
    val app = build(s, key, Some(InMemoryJobRegistry(s.registry)))
      .fold(e => fail(e.mkString("; ")), identity)
    try {
      val r = app.handle(http.ApiRequest("GET", "/readyz", Seq.empty, ""))
      val v = upickle.default.read[ReadinessView](r.body)
      assert(v.jobRegistry == "durable", r.body)
      assert(v.checks.exists(c => c.name == "job-registry" && c.status == "UP"), r.body)
    } finally app.close()
  }

  test("N5: the explicit in-process-local opt-in starts and /readyz reports it") {
    withApi() { api =>
      assert(api.settings.jobs.registryMode == JobRegistryMode.InProcessLocal)
      val r = api.get("/readyz", auth = false)
      assert(r.status == 200, r.body)
      assert(upickle.default.read[ReadinessView](r.body).jobRegistry == "in-process-local")
      assert(json(r)("jobRegistry").str == "in-process-local")
    }
  }

  test("N5: every mode and registry combination is decided, and only two start") {
    val starts = for {
      m <- JobRegistryMode.values
      passed <- Vector(true, false)
      if ApiApplication.registryProblems(m, passed).isEmpty
    } yield (m, passed)
    assert(
      starts.toSet == Set(JobRegistryMode.Durable -> true, JobRegistryMode.InProcessLocal -> false)
    )
  }
}
