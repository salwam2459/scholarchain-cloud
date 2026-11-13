package scholarchain.rag.agents

import org.scalatest.funsuite.AnyFunSuite

/** Agent settings load fail closed and stay inside core's runtime bounds and token budget. */
class AgentSettingsSpec extends AnyFunSuite {
  import AgentTestSupport.*

  private def errors(overrides: String) =
    settingsEither(overrides).left.getOrElse(fail(s"expected errors for $overrides"))

  private val P = "scholarchain.rag.agents.planner"
  private val R = "scholarchain.rag.agents.resolver"

  test("the test configuration loads with the configured values and core's windows") {
    val s = settings()
    assert(s.planner.maxRetries == 2)
    assert(s.planner.callPolicy.maxAttempts == 3)
    assert(s.planner.availableWindows == Windows)
    assert(s.planner.limits.graphLimit == 10)
    assert(s.resolver.maxCandidates == 5)
    assert(s.resolver.minIdentityConfidence == 0.9)
  }

  test("limits and retries above core bounds are refused") {
    assert(errors(s"$P.max-retries = 4").exists(_.contains("max-retries: must be <= 3")))
    assert(errors(s"$P.limits.graph-limit = 51").exists(_.contains("graph-limit: must be <= 50")))
    assert(errors(s"$P.limits.max-path-depth = 5").exists(_.contains("max-path-depth")))
    assert(errors(s"$R.max-candidates = 51").exists(_.contains("max-candidates")))
  }

  test("the planner's worst-case spend must fit core's token budget") {
    val e = errors(s"$P.max-prompt-tokens = 7000")
    assert(e.exists(_.contains("exceeds bounds.token-budget 20000")))
  }

  test("missing keys, placeholders, bad numbers, and unknown versions fail closed") {
    assert(errors(s"$R.min-identity-confidence = 1.5").exists(_.contains("[0, 1]")))
    assert(errors(s"$P.prompt-version = \"__UNSET__\"").exists(_.contains("__UNSET__")))
    assert(errors("scholarchain.rag.agents.settings-version = 2").exists(_.contains("unsupported")))
    assert(errors(s"$R.accepted-identity-schema-versions = []").exists(_.contains("at least one")))
    assert(
      settingsEither(windows = Vector.empty).left.toOption.get.exists(_.contains("graph.windows"))
    )
    assert(settingsEither(bounds = null).isLeft)
  }

  test("the audit group loads the serving run ID and snapshot and fails closed") {
    val s = settings()
    assert(s.audit == AuditSettings(AuditRunId, "serving-test-2026-11", 2))
    val A = "scholarchain.rag.agents.audit"
    assert(errors(s"$A.run-id = \"run-1\"").exists(_.contains("audit.run-id: not a run:v1: ID")))
    assert(errors(s"$A.run-id = \"__UNSET__\"").exists(_.contains("audit.run-id: still __UNSET__")))
    assert(errors(s"$A.snapshot = \"\"").exists(_.contains("audit.snapshot: empty")))
    assert(
      errors(s"$A.max-store-attempts = 0").exists(_.contains("max-store-attempts: must be >= 1"))
    )
    // core bounds.max-retries is 3: at most 4 attempts
    assert(
      errors(s"$A.max-store-attempts = 5").exists(_.contains("max-store-attempts: must be <= 4"))
    )
    val missing = AgentSettings.fromConfig(
      com.typesafe.config.ConfigFactory
        .parseString(configText())
        .withoutPath(A)
        .resolve(),
      Bounds,
      Windows
    )
    assert(missing.left.toOption.get.count(_.startsWith(s"$A.")) == 3)
  }

  test("the semantic and evidence groups load, stay inside core bounds, and fail closed") {
    val s = settings()
    assert(s.semantic.maxVectorQueries == 6)
    assert(s.semantic.defaultWindow == W2020 && s.semantic.availableWindows == Windows)
    assert(s.evidence == EvidenceSettings(5, 12000, 3))
    val S = "scholarchain.rag.agents.semantic"
    val E = "scholarchain.rag.agents.evidence"
    assert(
      errors(s"$S.max-vector-queries = 0").exists(_.contains("max-vector-queries: must be >= 1"))
    )
    assert(
      errors(s"$E.max-bundle-tokens = 20001").exists(
        _.contains("max-bundle-tokens: must be <= 20000")
      )
    )
    assert(errors(s"$E.bytes-per-token = 9").exists(_.contains("bytes-per-token: must be <= 8")))
    assert(errors(s"$E.max-semantic-items = \"__UNSET__\"").exists(_.contains("__UNSET__")))
  }

  test("the plan's vector limit must fit storage's max-top-k") {
    val limits = settings().planner.limits
    val vectors = scholarchain.rag.RagTestSupport.vectorSettings(maxTopK = 4)
    assert(
      SemanticAgentSettings
        .crossCheck(limits, vectors)
        .exists(_.contains("vector-limit 5 is above s3vectors.max-top-k 4"))
    )
    assert(
      SemanticAgentSettings
        .crossCheck(limits, scholarchain.rag.RagTestSupport.vectorSettings())
        .isEmpty
    )
  }

  test(
    "the synthesis and verification groups load and fail closed; model spend fits the query budget"
  ) {
    val s = settings()
    assert(s.synthesis.promptVersion == "answer-synthesis-prompt-v1")
    assert(s.synthesis.callPolicy.maxAttempts == 2)
    assert(s.synthesis.worstCaseTokens == 10000L)
    assert(s.verification == VerificationSettings(2))
    val Y = "scholarchain.rag.agents.synthesis"
    assert(errors(s"$Y.max-retries = 4").exists(_.contains("synthesis.max-retries: must be <= 3")))
    assert(errors(s"$Y.max-claims = 0").exists(_.contains("max-claims: must be >= 1")))
    assert(errors(s"$Y.prompt-version = \"__UNSET__\"").exists(_.contains("__UNSET__")))
    // alone over the budget, and together with the planner over the budget
    assert(
      errors(s"$Y.max-prompt-tokens = 20000").exists(
        _.contains("exceeds bounds.token-budget 20000")
      )
    )
    assert(
      errors(s"$Y.max-prompt-tokens = 5000").exists(
        _.contains("planner (9300) plus synthesis (12000)")
      )
    )
    assert(
      errors("scholarchain.rag.agents.verification.min-rounded-decimals = 0").exists(
        _.contains("min-rounded-decimals")
      )
    )
  }
}
