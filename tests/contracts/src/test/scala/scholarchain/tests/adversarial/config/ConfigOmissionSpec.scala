package scholarchain.tests.adversarial.config

import com.typesafe.config.{Config, ConfigFactory, ConfigParseOptions}
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigKeys, ConfigLoader}
import scholarchain.er.adjudication.{AdjudicationConfig, AdjudicationPrompt}
import scholarchain.er.evaluation.EvaluationConfig
import scholarchain.er.policy.ErPolicy
import scholarchain.er.review.ReviewQueueConfig
import scholarchain.rag.RagSettings
import scholarchain.rag.agents.AgentSettings
import scholarchain.services.api.ApiSettings
import scholarchain.services.ingestion.Startup
import scholarchain.storage.config.StorageLoaderSettings
import scholarchain.tests.adversarial.ErKit
import scholarchain.tests.adversarial.api.{ApiKit, PipelineKit}
import scholarchain.tests.adversarial.config.ConfigSweep.*
import scholarchain.tests.embedding.RagKit
import scholarchain.tests.storage.StorageKit

/**
 * Phase 11 adversarial category 21: configuration omissions. Every loadable configuration surface
 * is swept key by key (removed, blank, whitespace, `__UNSET__`): each must fail closed at startup
 * with an error naming the key, and no bucket, endpoint, account, threshold, model ID, or bound may
 * be silently defaulted (CLAUDE.md "Configuration is externalized", "Bounded by default";
 * ConfigLoader and ApiSettings contracts "every key is required, `__UNSET__` is refused, and
 * loading fails closed with every problem listed"). Values that parse but cannot be honored at run
 * time are a startup refusal too. Owners: domain-engineer (core ConfigLoader), service-engineer
 * (ApiSettings, ingestion Startup), storage-engineer (StorageLoaderSettings), rag-engineer
 * (RagSettings, AgentSettings), entity-resolution-engineer (ER policy, adjudication, evaluation,
 * review queue).
 */
class ConfigOmissionSpec extends AnyFunSuite {

  private def report(what: String, swept: (Int, Vector[Violation])): Unit = {
    val (n, v) = swept
    assert(n > 0, s"precondition: $what has keys to sweep")
    assert(
      v.isEmpty,
      s"$what: ${v.size} of ${n * AllEdits.size} edits did not fail closed:\n" + v.mkString("\n")
    )
  }

  // ------------------------------------------------------------------ core (domain-engineer)

  private val coreValues: Map[String, String] = ConfigKeys.all.map { k =>
    val p = k.path.stripPrefix("scholarchain.")
    val v = p match {
      case "environment"                                 => "adv-test"
      case "aws.region"                                  => "us-east-1"
      case "graph.windows"                               => "2020-2026"
      case "graph.bridge.sample-size"                    => "10"
      case "graph.bridge.seed"                           => "7"
      case "entity-resolution.accept-threshold"          => "0.9"
      case "entity-resolution.reject-threshold"          => "0.3"
      case "entity-resolution.llm-band-min"              => "0.5"
      case "entity-resolution.llm-band-max"              => "0.8"
      case "entity-resolution.max-adjudications-per-run" => "5"
      case b if b.startsWith("bounds.")                  => "4"
      case other => "adv-" + other.replaceAll("[^a-z0-9]+", "-")
    }
    k.envVar -> v
  }.toMap

  test("R-ADV21-CORE: precondition: core loads with every key set from the environment") {
    assert(ConfigLoader.load(coreValues).isRight, ConfigLoader.load(coreValues))
  }

  test(
    "R-ADV21-CORE: each key blank, whitespace, or __UNSET__ in the environment fails at that key"
  ) {
    val bad = for {
      k <- ConfigKeys.all
      v <- Vector("", "   ", "\t", ConfigLoader.Placeholder, s" ${ConfigLoader.Placeholder} ")
      errs = ConfigLoader.load(coreValues + (k.envVar -> v)).left.toOption.getOrElse(Vector.empty)
      if !errs.exists(e => e.key == k.path && e.message.contains(k.envVar))
    } yield s"${k.path} = '$v' -> $errs"
    assert(bad.isEmpty, bad.mkString("\n"))
  }

  test("R-ADV21-CORE: typed core keys refuse values that are not their type or bound") {
    val typed: Vector[(String, Vector[String])] = Vector(
      "SCHOLARCHAIN_MAX_PATH_DEPTH" -> Vector("0", "-1", "1.5", "2147483648", "4 ", "0x4", "four"),
      "SCHOLARCHAIN_TOKEN_BUDGET" -> Vector("0", "1e6", "99999999999"),
      "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD" -> Vector(
        "NaN",
        "Infinity",
        "1.0000001",
        "-0.1",
        "0,9",
        "high"
      ),
      "SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN" -> Vector("0", "-5", "5.0"),
      "SCHOLARCHAIN_BRIDGE_SEED" -> Vector("7.5", "seed", "9223372036854775808"),
      "SCHOLARCHAIN_GRAPH_WINDOWS" -> Vector("2026-2020", "2020", "x-y", ",")
    )
    val accepted = for {
      (env, vs) <- typed
      v <- vs
      if ConfigLoader.load(coreValues + (env -> v)).isRight && v != "4 "
    } yield s"$env = '$v' accepted"
    assert(accepted.isEmpty, accepted.mkString("\n"))
  }

  // ------------------------------------------------------------------ services (service-engineer)

  private val apiBase: Config = parse(ApiKit.configText(""))
  private val apiEnv = Map(ApiKit.KeyEnvVar -> ApiKit.TestKey)

  test("R-ADV21-API: every scholarchain.api key fails closed when removed, blank, or __UNSET__") {
    assert(ApiSettings.fromConfig(apiBase, apiEnv).isRight)
    report(
      "scholarchain.api",
      sweep(apiBase, "scholarchain.api")(c => ApiSettings.fromConfig(c, apiEnv))
    )
  }

  test("R-ADV21-API: a missing, blank, or unset API key environment variable fails at its name") {
    Vector(Map.empty[String, String], Map(ApiKit.KeyEnvVar -> ""), Map(ApiKit.KeyEnvVar -> " "))
      .foreach { env =>
        val errs = ApiSettings.fromConfig(apiBase, env).left.toOption
        assert(errs.exists(_.exists(_.contains(ApiKit.KeyEnvVar))), s"$env -> $errs")
      }
  }

  /**
   * Phase 11 repair R3 moved both retentions to storage's job-registry section
   * (`scholarchain.storage-loader.job-registry.{idempotency,job}-retention-seconds`). ApiSettings
   * bounds both at 2592000 s (30 days), so no retention can overflow an expiry `Instant`
   * (Long.MaxValue seconds would) or outlive any client retry. Each refusal must name its key.
   */
  private val RegistryRoot = "scholarchain.storage-loader.job-registry"
  private val MaxRetention = 2592000L
  private val retentionKeys = Vector("idempotency-retention-seconds", "job-retention-seconds")

  /** Overrides with `key` = `value`; the other retention is set so only `key` is out of range. */
  private def retention(key: String, value: String): String = {
    val other = retentionKeys.filterNot(_ == key).head
    // idempotency <= job retention is storage's own check: keep it satisfied, so the only
    // refusal is the API's bound on `key`
    val otherValue = if (key == "idempotency-retention-seconds") value else "3600"
    s"$RegistryRoot.$key = $value\n$RegistryRoot.$other = $otherValue"
  }

  test("R-ADV21-API-RANGE: both registry retentions above 2592000 s are refused, naming the key") {
    assert(ApiSettings.MaxRetentionSeconds == MaxRetention)
    val bad = for {
      k <- retentionKeys
      v <- Vector((MaxRetention + 1).toString, Long.MaxValue.toString)
      errs = ApiKit.loadEither(retention(k, v)).left.toOption
      expected = s"$RegistryRoot.$k: must be <= $MaxRetention"
      if !errs.exists(_.exists(_.contains(expected)))
    } yield s"$RegistryRoot.$k = $v -> ${errs.getOrElse(Vector("accepted"))}"
    assert(bad.isEmpty, bad.mkString("\n"))
  }

  test("R-ADV21-API-RANGE: at exactly 2592000 s the API starts and answers replays and queries") {
    val o = s"$RegistryRoot.idempotency-retention-seconds = $MaxRetention\n" +
      s"$RegistryRoot.job-retention-seconds = $MaxRetention"
    val loaded = ApiKit.loadEither(o)
    assert(loaded.isRight, loaded)
    assert(loaded.toOption.get._1.registry.jobRetentionSeconds == MaxRetention)
    assert(loaded.toOption.get._1.registry.idempotencyRetentionSeconds == MaxRetention)
    val api = new ApiKit.Api(o)
    try {
      val first = api.postKeyed("""{"question": "q?", "mode": "SYNC"}""", "idem-range")
      val again = api.postKeyed("""{"question": "q?", "mode": "SYNC"}""", "idem-range")
      val second = api.post("""{"question": "second?", "mode": "SYNC"}""")
      assert(first.status == 200, first.body)
      assert(again.status == 200 && again.header("Idempotent-Replayed").contains("true"))
      assert(ApiKit.json(again) == ApiKit.json(first))
      assert(second.status == 200, second.body)
      assert(api.workflow.calls.get == 2)
    } finally api.close()
  }

  test("R-ADV21-API-REGISTRY: every job-registry key fails closed when removed, blank, or unset") {
    // Precondition (repair round 3, N5): the base loads, so each refusal below is caused by the
    // edited job-registry key and not by a refused base (before the kit set registry-mode, the
    // base was refused and this sweep passed vacuously for every removal).
    val loaded = ApiSettings.fromConfig(apiBase, apiEnv)
    assert(loaded.isRight, loaded)
    report(RegistryRoot, sweep(apiBase, RegistryRoot)(c => ApiSettings.fromConfig(c, apiEnv)))
  }

  test("R-ADV21-API-REGISTRY: each job-registry edit is refused for that section alone") {
    val keys = leaves(apiBase, RegistryRoot)
    assert(keys.size >= 10, keys)
    val stray = for {
      p <- keys
      e <- AllEdits
      errs = ApiSettings.fromConfig(e(apiBase, p), apiEnv).left.toOption.getOrElse(Vector.empty)
      if errs.isEmpty || !errs.forall(_.startsWith(s"$RegistryRoot."))
    } yield s"$p [${e.label}] -> ${if (errs.isEmpty) "accepted" else errs.mkString(" | ")}"
    assert(stray.isEmpty, stray.mkString("\n"))
  }

  test(
    "R-ADV21-INGEST: the ingestion startup file fails closed key by key (storage, rag, ingestion)"
  ) {
    val coreEnv = ConfigurationEnv
    val loaded = ConfigLoader
      .load(
        coreEnv,
        Set(
          scholarchain.core.config.ConfigGroup.Storage,
          scholarchain.core.config.ConfigGroup.Models
        )
      )
      .fold(e => fail(e.toString), identity)
    val core = loaded.config.storage.get
    val models = loaded.config.models.get
    val file = ConfigFactory
      .parseString(
        "include classpath(\"scholarchain/services/embedding-ingestion-example.conf\")\n" +
          "scholarchain.storage-loader.s3.root-prefix = \"adv/phase-11\"",
        ConfigParseOptions.defaults()
      )
      .resolve()
    def load(c: Config) = Startup.fromFile("us-east-1", core, models, c, Map.empty)
    assert(load(file).isRight, load(file))
    val sections =
      Vector("scholarchain.storage-loader", "scholarchain.rag", "scholarchain.ingestion")
        .filter(file.hasPath)
    assert(sections.size == 3, sections)
    // Documented optional keys (IngestionSettings scaladoc): every pricing key ("every key
    // optional"; an unset price is reported as unpriced, never as zero), and the run directory
    // ("may stay unset here; it is then required from the environment or the command line").
    // Removing run-directory is still refused. Everything else must fail closed.
    def documentedOptional(v: Violation): Boolean =
      v.path.startsWith("scholarchain.ingestion.pricing.") ||
        (v.path == "scholarchain.ingestion.run-directory" && v.edit != Removed.label)
    sections.foreach { s =>
      val (n, v) = sweep(file, s)(load)
      report(s"$s (ingestion example)", (n, v.filterNot(documentedOptional)))
    }
  }

  private val ConfigurationEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "adv-phase-11",
    "SCHOLARCHAIN_AWS_REGION" -> "us-east-1",
    "SCHOLARCHAIN_RAW_BUCKET" -> "adv-raw",
    "SCHOLARCHAIN_SAMPLE_BUCKET" -> "adv-sample",
    "SCHOLARCHAIN_CURATED_BUCKET" -> "adv-curated",
    "SCHOLARCHAIN_NEPTUNE_ENDPOINT" -> "adv-neptune.invalid",
    "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX" -> "adv-",
    "SCHOLARCHAIN_VECTOR_BUCKET" -> "adv-vectors",
    "SCHOLARCHAIN_VECTOR_INDEX_RESEARCHER_PROFILE_V1" -> "researcher-profile-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_COMMUNITY_V1" -> "collaboration-community-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_PAPER_ABSTRACT_V1" -> "paper-abstract-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_COLLABORATION_PATH_V1" -> "collaboration-path-v1",
    "SCHOLARCHAIN_VECTOR_INDEX_TOPIC_INSTITUTION_SUMMARY_V1" -> "topic-institution-summary-v1",
    "SCHOLARCHAIN_LLM_MODEL_ID" -> "adv-llm-model-placeholder",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "amazon.titan-embed-text-v2:0"
  )

  // ------------------------------------------------------------------ storage (storage-engineer)

  test("R-ADV21-STORAGE: every scholarchain.storage-loader key fails closed") {
    val base = parse(StorageKit.hocon(""))
    val names = StorageKit.vectorIndexNames()
    assert(StorageLoaderSettings.fromConfig(base, names).isRight)
    report(
      "scholarchain.storage-loader",
      sweep(base, "scholarchain.storage-loader")(c => StorageLoaderSettings.fromConfig(c, names))
    )
  }

  // ------------------------------------------------------------------ rag (rag-engineer)

  test("R-ADV21-RAG: every scholarchain.rag key fails closed") {
    val base = parse(RagKit.ragHocon())
    assert(RagSettings.fromConfig(base, RagKit.Models).isRight)
    report(
      "scholarchain.rag",
      sweep(base, "scholarchain.rag")(c => RagSettings.fromConfig(c, RagKit.Models))
    )
  }

  test("R-ADV21-AGENTS: every scholarchain.rag.agents key fails closed") {
    val base = parse(PipelineKit.AgentsConfig)
    def load(c: Config) = AgentSettings.fromConfig(c, PipelineKit.Bounds, Vector(PipelineKit.TW))
    assert(load(base).isRight)
    report("scholarchain.rag.agents", sweep(base, "scholarchain.rag.agents")(load))
  }

  // ------------------------------------------------------------------ ER (entity-resolution-engineer)

  private def resource(name: String): Config =
    ConfigFactory.parseResources(
      getClass.getClassLoader,
      name,
      ConfigParseOptions.defaults().setAllowMissing(false)
    )

  test("R-ADV21-ER: every er-policy key fails closed") {
    val file = resource(ErPolicy.PolicyResource)
    assert(ErPolicy.fromLayers(ErKit.env, file).isRight)
    report("er-policy", sweep(file, ErPolicy.PolicyRoot)(c => ErPolicy.fromLayers(ErKit.env, c)))
  }

  test("R-ADV21-ER: every er-adjudication key fails closed (config and prompt, as at startup)") {
    // ResolveCandidates starts with AdjudicationConfig.load and then AdjudicationPrompt.load, so
    // the prompt resource and version are checked by the second step; its refusal names the
    // prompt resource rather than the key path.
    val file = resource(AdjudicationConfig.Resource).resolve()
    def load(c: Config) =
      AdjudicationConfig.fromConfig(c, ErKit.policy).flatMap(AdjudicationPrompt.load)
    assert(load(file).isRight, load(file))
    report(
      "er-adjudication",
      sweep(
        file,
        AdjudicationConfig.Root,
        names = p =>
          Vector(p) ++ (if (p.endsWith(".prompt-resource") || p.endsWith(".prompt-version"))
                          Vector("prompt resource", "prompt-version")
                        else Vector.empty)
      )(load)
    )
  }

  test("R-ADV21-ER-PROV: a blank adjudication or policy version never reaches the loaded config") {
    // Impact of the sweep above: AdjudicationConfig carries both versions into adjudication
    // records, so a blank one would be provenance without a version.
    val file = resource(AdjudicationConfig.Resource).resolve()
    val blanked = Vector("adjudication-version", "policy-version").flatMap { k =>
      AdjudicationConfig
        .fromConfig(Blank(file, s"${AdjudicationConfig.Root}.$k"), ErKit.policy)
        .toOption
        .filter(c => c.adjudicationVersion.isEmpty || c.policyVersion.isEmpty)
        .map(c =>
          s"$k blank -> loaded with adjudicationVersion='${c.adjudicationVersion}' policyVersion='${c.policyVersion}'"
        )
    }
    assert(blanked.isEmpty, blanked.mkString("\n"))
  }

  test("R-ADV21-ER: every evaluation and review-queue key fails closed") {
    val ev = resource(EvaluationConfig.Resource).resolve()
    assert(EvaluationConfig.fromConfig(ev).isRight)
    report("evaluation", sweep(ev, "evaluation")(EvaluationConfig.fromConfig))
    val rq = resource(ReviewQueueConfig.Resource).resolve()
    assert(ReviewQueueConfig.fromConfig(rq).isRight)
    report("review-queue", sweep(rq, ReviewQueueConfig.Root)(ReviewQueueConfig.fromConfig))
  }
}
