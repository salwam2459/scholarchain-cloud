package scholarchain.core.config

import java.io.File

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.TimeWindow

/** Configuration precedence: environment variables > versioned HOCON file > defaults. */
class ConfigLoaderSpec extends AnyFunSuite {

  private val fixturePath: String =
    new File(getClass.getResource("/config/scholarchain-test-v1.conf").toURI).getPath

  private def fixture: com.typesafe.config.Config =
    ConfigLoader.parseFile(fixturePath).fold(e => fail(e.toString), c => c)

  private def defaults: com.typesafe.config.Config =
    ConfigLoader.defaults.fold(e => fail(e.toString), c => c)

  private def loaded(r: ConfigLoader.Result[LoadedConfig]): LoadedConfig =
    r.fold(e => fail(s"expected a configuration, got errors: $e"), c => c)

  private def errorsOf(r: ConfigLoader.Result[LoadedConfig]): Vector[ConfigError] =
    r.left.toOption.getOrElse(fail(s"expected errors, got $r"))

  test("defaults hold only placeholders, one per key, plus the layout version") {
    val d = defaults
    assert(d.getInt(ConfigLoader.VersionPath) == 1)
    ConfigKeys.all.foreach { k =>
      assert(d.hasPath(k.path), k.path)
      assert(d.getString(k.path) == ConfigLoader.Placeholder, k.path)
    }
  }

  test("every key has a distinct SCHOLARCHAIN_ environment variable and path") {
    assert(ConfigKeys.all.map(_.envVar).distinct.size == ConfigKeys.all.size)
    assert(ConfigKeys.all.map(_.path).distinct.size == ConfigKeys.all.size)
    ConfigKeys.all.foreach(k => assert(k.envVar.matches("SCHOLARCHAIN_[A-Z0-9_]+"), k.envVar))
    assert(!ConfigKeys.all.map(_.envVar).contains(ConfigLoader.ConfigFileEnvVar))
  }

  test("with no environment and no file, loading fails closed with one error per key") {
    val errors = errorsOf(ConfigLoader.load(Map.empty))
    assert(errors.map(_.key).toSet == ConfigKeys.all.map(_.path).toSet)
    assert(errors.forall(_.message.contains(ConfigLoader.Placeholder)))
    assert(errors.exists(_.message.contains("SCHOLARCHAIN_RAW_BUCKET")))
  }

  test("the versioned file overrides the defaults") {
    val l = loaded(ConfigLoader.load(Map(ConfigLoader.ConfigFileEnvVar -> fixturePath)))
    val c = l.config
    assert(c.configVersion == 1)
    assert(c.storage.get.rawBucket == "test-raw-bucket-placeholder")
    assert(c.graph.get.windows == Vector(TimeWindow(2000, 2005), TimeWindow(2006, 2010)))
    assert(c.graph.get.bridge == BridgeSettings("test-bridge-measure", 10, 7L))
    assert(
      c.entityResolution.get ==
        EntityResolutionSettings("test-er-policy", 0.9, 0.3, 0.5, 0.8, 25)
    )
    assert(c.bounds.get == RuntimeBounds(3, 20, 10, 15, 2, 1000))
    assert(l.origins.values.toSet == Set[ConfigLayer](ConfigLayer.File))
  }

  test("environment variables override the file") {
    val env = Map(
      ConfigLoader.ConfigFileEnvVar -> fixturePath,
      "SCHOLARCHAIN_RAW_BUCKET" -> "env-raw-bucket-placeholder",
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> "2011-2015, 2016-2020",
      "SCHOLARCHAIN_MAX_PATH_DEPTH" -> "4",
      "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "0.95"
    )
    val l = loaded(ConfigLoader.load(env))
    assert(l.config.storage.get.rawBucket == "env-raw-bucket-placeholder")
    assert(l.config.storage.get.sampleBucket == "test-sample-bucket-placeholder")
    assert(l.config.graph.get.windows == Vector(TimeWindow(2011, 2015), TimeWindow(2016, 2020)))
    assert(l.config.bounds.get.maxPathDepth == 4)
    assert(l.config.entityResolution.get.acceptThreshold == 0.95)
    assert(l.origins(ConfigKeys.RawBucket.path) == ConfigLayer.Environment)
    assert(l.origins(ConfigKeys.SampleBucket.path) == ConfigLayer.File)
  }

  test("all three layers: environment > file > defaults, per key") {
    val customDefaults = defaults.withValue(
      ConfigKeys.TokenBudget.path,
      com.typesafe.config.ConfigValueFactory.fromAnyRef("500")
    )
    val partialFile = fixture.withoutPath(ConfigKeys.TokenBudget.path)
    val env = Map("SCHOLARCHAIN_ENVIRONMENT" -> "from-env")
    val l = loaded(ConfigLoader.resolve(env, Some(partialFile), customDefaults))
    assert(l.config.environment == "from-env")
    assert(l.origins(ConfigKeys.Environment.path) == ConfigLayer.Environment)
    assert(l.config.storage.get.rawBucket == "test-raw-bucket-placeholder")
    assert(l.origins(ConfigKeys.RawBucket.path) == ConfigLayer.File)
    assert(l.config.bounds.get.tokenBudget == 500)
    assert(l.origins(ConfigKeys.TokenBudget.path) == ConfigLayer.Default)
  }

  test("a key removed from the file falls back to the placeholder default and fails") {
    val partialFile = fixture.withoutPath(ConfigKeys.LlmModelId.path)
    val errors = errorsOf(ConfigLoader.resolve(Map.empty, Some(partialFile), defaults))
    assert(errors.map(_.key) == Vector(ConfigKeys.LlmModelId.path))
  }

  test("the file must declare a supported configuration version") {
    val v2 = fixture.withValue(
      ConfigLoader.VersionPath,
      com.typesafe.config.ConfigValueFactory.fromAnyRef(Integer.valueOf(2))
    )
    assert(
      errorsOf(ConfigLoader.resolve(Map.empty, Some(v2), defaults))
        .exists(_.message.contains("unsupported configuration version 2"))
    )
    val unversioned = fixture.withoutPath(ConfigLoader.VersionPath)
    assert(
      errorsOf(ConfigLoader.resolve(Map.empty, Some(unversioned), defaults))
        .map(_.key) == Vector(ConfigLoader.VersionPath)
    )
  }

  test("invalid values are rejected with the key and its environment variable") {
    val env = Map(
      ConfigLoader.ConfigFileEnvVar -> fixturePath,
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> "2010-2005",
      "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "1.5",
      "SCHOLARCHAIN_MAX_RETRIES" -> "0",
      "SCHOLARCHAIN_TOKEN_BUDGET" -> "many",
      "SCHOLARCHAIN_AWS_REGION" -> "  "
    )
    val errors = errorsOf(ConfigLoader.load(env))
    assert(
      errors.map(_.key).toSet == Set(
        ConfigKeys.GraphWindows.path,
        ConfigKeys.ErAcceptThreshold.path,
        ConfigKeys.MaxRetries.path,
        ConfigKeys.TokenBudget.path,
        ConfigKeys.AwsRegion.path
      )
    )
    assert(errors.exists(_.message.contains("SCHOLARCHAIN_GRAPH_WINDOWS")))
  }

  test("reject-threshold may not exceed accept-threshold") {
    val env = Map(
      ConfigLoader.ConfigFileEnvVar -> fixturePath,
      "SCHOLARCHAIN_ER_REJECT_THRESHOLD" -> "0.95"
    )
    // 0.95 is above accept (0.9) and above the fixture's llm-band-min (0.5): both are reported.
    assert(
      errorsOf(ConfigLoader.load(env)).map(_.key) ==
        Vector(ConfigKeys.ErRejectThreshold.path, ConfigKeys.ErLlmBandMin.path)
    )
  }

  // ---- LLM adjudication band and bound (Phase 5)

  private def erErrors(overrides: (String, String)*): Vector[ConfigError] =
    errorsOf(
      ConfigLoader.load(
        Map(ConfigLoader.ConfigFileEnvVar -> fixturePath) ++ overrides.toMap,
        Set(ConfigGroup.EntityResolution)
      )
    )

  private def erLoaded(overrides: (String, String)*): EntityResolutionSettings =
    loaded(
      ConfigLoader.load(
        Map(ConfigLoader.ConfigFileEnvVar -> fixturePath) ++ overrides.toMap,
        Set(ConfigGroup.EntityResolution)
      )
    ).config.entityResolution.get

  test("the LLM band and adjudication bound are entity-resolution keys with placeholders") {
    val erKeys = ConfigKeys.inGroup(ConfigGroup.EntityResolution)
    assert(
      erKeys.map(_.path) == Vector(
        "scholarchain.entity-resolution.policy-version",
        "scholarchain.entity-resolution.accept-threshold",
        "scholarchain.entity-resolution.reject-threshold",
        "scholarchain.entity-resolution.llm-band-min",
        "scholarchain.entity-resolution.llm-band-max",
        "scholarchain.entity-resolution.max-adjudications-per-run"
      )
    )
    assert(
      erKeys.map(_.envVar).drop(3) == Vector(
        "SCHOLARCHAIN_ER_LLM_BAND_MIN",
        "SCHOLARCHAIN_ER_LLM_BAND_MAX",
        "SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN"
      )
    )
    val noFile = errorsOf(
      ConfigLoader.load(envFor(ConfigGroup.Core), Set(ConfigGroup.EntityResolution))
    )
    assert(noFile.map(_.key).toSet == erKeys.map(_.path).toSet)
  }

  test("environment variables override the file for the band and the bound") {
    val s = erLoaded(
      "SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "0.4",
      "SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "0.9",
      "SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN" -> "3"
    )
    assert(s == EntityResolutionSettings("test-er-policy", 0.9, 0.3, 0.4, 0.9, 3))
  }

  test("band edges may touch the thresholds and each other (inclusive order)") {
    val s = erLoaded(
      "SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "0.3",
      "SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "0.3"
    )
    assert(s.llmBandMin == 0.3 && s.llmBandMax == 0.3)
    assert(erLoaded("SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "0.9").llmBandMax == 0.9)
  }

  test("llm-band-min below reject-threshold is rejected at llm-band-min") {
    val errors = erErrors("SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "0.2")
    assert(errors.map(_.key) == Vector(ConfigKeys.ErLlmBandMin.path))
    assert(errors.head.message.contains("SCHOLARCHAIN_ER_LLM_BAND_MIN"))
  }

  test("llm-band-max below llm-band-min is rejected at llm-band-max") {
    val errors = erErrors(
      "SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "0.7",
      "SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "0.6"
    )
    assert(errors.map(_.key) == Vector(ConfigKeys.ErLlmBandMax.path))
    assert(errors.head.message.contains("below llm-band-min"))
  }

  test("llm-band-max above accept-threshold is rejected at llm-band-max") {
    val errors = erErrors("SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "0.95")
    assert(errors.map(_.key) == Vector(ConfigKeys.ErLlmBandMax.path))
    assert(errors.head.message.contains("exceed accept-threshold"))
  }

  test("band values must be numbers in [0, 1]") {
    assert(
      erErrors("SCHOLARCHAIN_ER_LLM_BAND_MIN" -> "-0.1").map(_.key) ==
        Vector(ConfigKeys.ErLlmBandMin.path)
    )
    assert(
      erErrors("SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "wide").map(_.key) ==
        Vector(ConfigKeys.ErLlmBandMax.path)
    )
    assert(
      erErrors("SCHOLARCHAIN_ER_LLM_BAND_MAX" -> "NaN").map(_.key) ==
        Vector(ConfigKeys.ErLlmBandMax.path)
    )
  }

  test("max-adjudications-per-run must be an integer of at least 1") {
    Vector("0", "-5", "many", "2.5").foreach { v =>
      assert(
        erErrors("SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN" -> v).map(_.key) ==
          Vector(ConfigKeys.ErMaxAdjudicationsPerRun.path),
        v
      )
    }
    assert(erLoaded("SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN" -> "1").maxAdjudicationsPerRun == 1)
  }

  test("a missing configuration file is an error, not an empty layer") {
    val env = Map(ConfigLoader.ConfigFileEnvVar -> (fixturePath + ".does-not-exist"))
    assert(errorsOf(ConfigLoader.load(env)).map(_.key) == Vector(ConfigLoader.ConfigFileEnvVar))
  }

  test("JVM system properties are not a configuration layer") {
    val key = ConfigKeys.RawBucket.path
    val previous = Option(System.getProperty(key))
    System.setProperty(key, "system-property-value")
    try {
      val l = loaded(ConfigLoader.load(Map(ConfigLoader.ConfigFileEnvVar -> fixturePath)))
      assert(l.config.storage.get.rawBucket == "test-raw-bucket-placeholder")
    } finally {
      previous.fold(System.clearProperty(key))(p => System.setProperty(key, p))
    }
  }

  test("a file key may reference another key; it resolves after the environment is merged") {
    val text =
      "scholarchain.storage.sample-bucket = ${scholarchain.storage.raw-bucket}"
    val file = ConfigLoader.parseText(text).fold(e => fail(e.toString), c => c)
    val merged = file.withFallback(fixture.withoutPath(ConfigKeys.SampleBucket.path))
    val env = Map("SCHOLARCHAIN_RAW_BUCKET" -> "env-raw-bucket-placeholder")
    val l = loaded(ConfigLoader.resolve(env, Some(merged), defaults))
    assert(l.config.storage.get.sampleBucket == "env-raw-bucket-placeholder")
    assert(l.origins(ConfigKeys.SampleBucket.path) == ConfigLayer.File)
  }

  test("HOCON substitutions do not read the process environment") {
    val someEnvVar = sys.env.keys.toVector.sorted.find(_.matches("[A-Za-z_][A-Za-z0-9_]*"))
    assume(someEnvVar.isDefined, "the test JVM has no environment variables")
    val text =
      s"scholarchain { config-version = 1, storage.raw-bucket = $${?${someEnvVar.get}} }"
    val file = ConfigLoader.parseText(text).fold(e => fail(e.toString), c => c)
    val merged = fixture.withoutPath(ConfigKeys.RawBucket.path).withFallback(file)
    val errors = errorsOf(ConfigLoader.resolve(Map.empty, Some(merged), defaults))
    assert(errors.map(_.key) == Vector(ConfigKeys.RawBucket.path))
  }

  // ---- configuration groups

  /** Environment values for every key of the given groups (dummy placeholders). */
  private def envFor(groups: ConfigGroup*): Map[String, String] =
    groups
      .flatMap(ConfigKeys.inGroup)
      .map { k =>
        val value = k match {
          case ConfigKeys.GraphWindows             => "2000-2005"
          case ConfigKeys.ErAcceptThreshold        => "0.9"
          case ConfigKeys.ErRejectThreshold        => "0.3"
          case ConfigKeys.ErLlmBandMin             => "0.5"
          case ConfigKeys.ErLlmBandMax             => "0.8"
          case ConfigKeys.ErMaxAdjudicationsPerRun => "25"
          case ConfigKeys.BridgeSeed               => "7"
          case _ if k.group == ConfigGroup.Bounds  => "5"
          case ConfigKeys.BridgeSampleSize         => "10"
          case _ => "env-" + k.envVar.toLowerCase(java.util.Locale.ROOT)
        }
        k.envVar -> value
      }
      .toMap

  test("groups partition the keys: every key in exactly one group, Core always present") {
    assert(
      ConfigGroup.all.flatMap(ConfigKeys.inGroup).sortBy(_.path) == ConfigKeys.all.sortBy(_.path)
    )
    assert(ConfigGroup.all.map(_.name).distinct.size == ConfigGroup.all.size)
    assert(
      ConfigGroup.all.map(g => g.name -> ConfigKeys.inGroup(g).size) == Vector(
        "core" -> 2,
        "storage" -> 7,
        "graph" -> 5,
        "entity-resolution" -> 6,
        "models" -> 2,
        "bounds" -> 6
      )
    )
    ConfigKeys
      .inGroup(ConfigGroup.Models)
      .foreach(k => assert(k.path.startsWith("scholarchain.models.")))
  }

  test("a Hadoop-style job loads core and storage without any model ID or ER threshold") {
    val l = loaded(
      ConfigLoader.load(envFor(ConfigGroup.Core, ConfigGroup.Storage), Set(ConfigGroup.Storage))
    )
    assert(l.config.groups == Set[ConfigGroup](ConfigGroup.Core, ConfigGroup.Storage))
    assert(l.config.environment == "env-scholarchain_environment")
    assert(l.config.storage.map(_.rawBucket) == Some("env-scholarchain_raw_bucket"))
    assert(l.config.models.isEmpty && l.config.graph.isEmpty)
    assert(l.config.entityResolution.isEmpty && l.config.bounds.isEmpty)
    // Origins are still audited for every key.
    assert(l.origins.size == ConfigKeys.all.size)
    assert(l.origins(ConfigKeys.RawBucket.path) == ConfigLayer.Environment)
    assert(l.origins(ConfigKeys.LlmModelId.path) == ConfigLayer.Default)
  }

  test("requiring a group whose keys are unset fails with exactly those keys") {
    val env = envFor(ConfigGroup.Core, ConfigGroup.Storage)
    val errors = errorsOf(ConfigLoader.load(env, Set(ConfigGroup.Storage, ConfigGroup.Models)))
    assert(
      errors.map(_.key).toSet == Set(ConfigKeys.LlmModelId.path, ConfigKeys.EmbeddingModelId.path)
    )
    assert(errors.forall(_.message.contains(ConfigLoader.Placeholder)))
  }

  test("an unset key in a required group still fails; Core is always required") {
    val env = envFor(ConfigGroup.Core, ConfigGroup.Storage) - "SCHOLARCHAIN_RAW_BUCKET"
    assert(
      errorsOf(ConfigLoader.load(env, Set(ConfigGroup.Storage))).map(_.key) ==
        Vector(ConfigKeys.RawBucket.path)
    )
    val noCore = envFor(ConfigGroup.Storage)
    assert(
      errorsOf(ConfigLoader.load(noCore, Set(ConfigGroup.Storage))).map(_.key).toSet ==
        Set(ConfigKeys.Environment.path, ConfigKeys.AwsRegion.path)
    )
    assert(
      loaded(ConfigLoader.load(envFor(ConfigGroup.Core), Set.empty)).config.groups ==
        Set[ConfigGroup](ConfigGroup.Core)
    )
  }

  test("keys of a group that was not required are not read, even when invalid") {
    val env = envFor(ConfigGroup.Core, ConfigGroup.Storage) ++ Map(
      "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> "1.5",
      "SCHOLARCHAIN_MAX_RETRIES" -> "0"
    )
    assert(ConfigLoader.load(env, Set(ConfigGroup.Storage)).isRight)
    assert(
      errorsOf(ConfigLoader.load(env, Set(ConfigGroup.Storage, ConfigGroup.EntityResolution)))
        .map(_.key)
        .contains(ConfigKeys.ErAcceptThreshold.path)
    )
  }

  test("group loads keep precedence and the file version check") {
    val env = envFor(ConfigGroup.Core) ++ Map(
      ConfigLoader.ConfigFileEnvVar -> fixturePath,
      "SCHOLARCHAIN_RAW_BUCKET" -> "env-raw-bucket-placeholder"
    )
    val l = loaded(ConfigLoader.load(env, Set(ConfigGroup.Storage, ConfigGroup.Models)))
    assert(l.config.storage.get.rawBucket == "env-raw-bucket-placeholder")
    assert(l.config.storage.get.sampleBucket == "test-sample-bucket-placeholder")
    assert(l.config.models.get.llmModelId == "test-llm-model-placeholder")
    val unversioned = fixture.withoutPath(ConfigLoader.VersionPath)
    assert(
      errorsOf(
        ConfigLoader.resolve(Map.empty, Some(unversioned), defaults, Set(ConfigGroup.Storage))
      )
        .map(_.key) == Vector(ConfigLoader.VersionPath)
    )
  }
}
