package scholarchain.rag.agents

import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config

import scholarchain.core.{QueryLimits, RunId, TimeWindow}
import scholarchain.core.config.{ConfigLoader, RuntimeBounds}
import scholarchain.rag.llm.CallPolicy
import scholarchain.storage.ports.{CollaborationReadLimits, VectorStoreLimits}

/**
 * Query planner settings (`scholarchain.rag.agents.planner`).
 *
 * @param promptResource
 *   classpath resource of the planner prompt template
 * @param promptVersion
 *   the template version the resource must declare
 * @param maxRetries
 *   retries after the first model attempt (at most core `bounds.max-retries`)
 * @param limits
 *   the per-plan retrieval limits (each at most the matching core bound)
 * @param availableWindows
 *   the analysis windows the graph was built for (core `graph.windows`); a plan may name only these
 */
final case class PlannerSettings(
    promptResource: String,
    promptVersion: String,
    maxRetries: Int,
    maxQuestionChars: Int,
    maxPromptTokens: Int,
    maxOutputTokens: Int,
    maxResponseChars: Int,
    bytesPerToken: Int,
    maxIntents: Int,
    maxNames: Int,
    maxNameChars: Int,
    maxNameTokens: Int,
    maxFilterValues: Int,
    maxFilterValueChars: Int,
    maxComparisonWindows: Int,
    limits: QueryLimits,
    availableWindows: Vector[TimeWindow]
) {
  def callPolicy: CallPolicy =
    CallPolicy(maxRetries + 1, maxPromptTokens, maxOutputTokens, maxResponseChars, bytesPerToken)
}

/**
 * Researcher resolver settings (`scholarchain.rag.agents.resolver`).
 *
 * @param maxCandidates
 *   the most candidates read per name (at most core `bounds.graph-result-limit`; storage refuses a
 *   limit above its `max-result-limit`, which the resolver reports as a store abstention)
 * @param minIdentityConfidence
 *   the lowest `identityConfidence` a single candidate may have to be resolved, in [0, 1]
 * @param nonBlockingReasonCodes
 *   identity reason codes that do not block resolution; every other code blocks (fail closed)
 * @param acceptedIdentitySchemaVersions
 *   identity schema versions the resolver understands; any other blocks
 * @param coauthorContextLimit
 *   coauthors shown per candidate (at most core `bounds.graph-result-limit`)
 * @param maxNameKeyBytes
 *   the longest name key sent to storage (should equal storage's `max-property-value-bytes`)
 */
final case class ResolverSettings(
    maxCandidates: Int,
    minIdentityConfidence: Double,
    nonBlockingReasonCodes: Vector[String],
    acceptedIdentitySchemaVersions: Vector[String],
    coauthorContextLimit: Int,
    maxNameKeyBytes: Int
)

/**
 * Graph analysis agent settings (`scholarchain.rag.agents.graph`), shared by the collaboration
 * metrics, path finder, and community analyst agents. Per-query result counts and the path depth
 * come from the plan's `limits` (graphLimit, maxPathDepth); these keys bound everything else.
 *
 * @param defaultWindow
 *   the window used when a plan names no window and no comparison windows (one of `graph.windows`)
 * @param maxStoreReads
 *   the most collaboration-port calls one agent makes for one query; further reads are not made and
 *   are reported as READ_BOUND_EXCEEDED missing evidence
 * @param maxResearchersPerRead
 *   the most researcher IDs in one `researcherMetrics` call (at most storage's
 *   `max-researchers-per-read`, see [[GraphAgentSettings.crossCheck]]); larger sets are read in
 *   batches
 * @param maxPathPairs
 *   the most researcher pairs a shortest-path step searches
 * @param maxSupportReads
 *   the most `coauthorEdgeSupport` calls (distinct coauthor edges) per query
 * @param maxSupportWorksPerEdge
 *   the most supporting works read per coauthor edge
 * @param maxCommunityMembers
 *   the most members read per community
 * @param maxCrossCommunityEdges
 *   the most cross-community edges read per community
 * @param maxNeighborCommunities
 *   the most neighboring communities read per community
 */
final case class GraphAgentSettings(
    defaultWindow: TimeWindow,
    maxStoreReads: Int,
    maxResearchersPerRead: Int,
    maxPathPairs: Int,
    maxSupportReads: Int,
    maxSupportWorksPerEdge: Int,
    maxCommunityMembers: Int,
    maxCrossCommunityEdges: Int,
    maxNeighborCommunities: Int,
    bounds: RuntimeBounds,
    availableWindows: Vector[TimeWindow]
)

object GraphAgentSettings {

  /**
   * The problems between these settings (and the planner's limits) and the bounds the collaboration
   * read port enforces (empty when they fit). A misfit would make every such read fail with
   * InvalidParameters, which the agents report as missing evidence; checking at start-up fails
   * closed earlier.
   */
  def crossCheck(
      g: GraphAgentSettings,
      planLimits: QueryLimits,
      port: CollaborationReadLimits
  ): Vector[String] = {
    val r = port.maxResultLimit
    Vector(
      (g.maxResearchersPerRead > port.maxResearchersPerRead) ->
        s"graph.max-researchers-per-read ${g.maxResearchersPerRead} is above storage max-researchers-per-read ${port.maxResearchersPerRead}",
      (planLimits.graphLimit > r) ->
        s"planner.limits.graph-limit ${planLimits.graphLimit} is above storage max-result-limit $r",
      (planLimits.maxPathDepth > port.maxPathDepth) ->
        s"planner.limits.max-path-depth ${planLimits.maxPathDepth} is above storage max-path-depth ${port.maxPathDepth}",
      (g.maxSupportWorksPerEdge > r) ->
        s"graph.max-support-works-per-edge ${g.maxSupportWorksPerEdge} is above storage max-result-limit $r",
      (g.maxCommunityMembers > r) ->
        s"graph.max-community-members ${g.maxCommunityMembers} is above storage max-result-limit $r",
      (g.maxCrossCommunityEdges > r) ->
        s"graph.max-cross-community-edges ${g.maxCrossCommunityEdges} is above storage max-result-limit $r",
      (g.maxNeighborCommunities > r) ->
        s"graph.max-neighbor-communities ${g.maxNeighborCommunities} is above storage max-result-limit $r"
    ).collect { case (true, m) => m }
  }
}

/**
 * SemanticContextAgent settings (`scholarchain.rag.agents.semantic`). Hits per query are the plan's
 * `vectorLimit`; the context size is `scholarchain.rag.context`; this group bounds the rest.
 *
 * @param maxVectorQueries
 *   the most vector-port calls one query makes (one per distinct plan index and window); further
 *   queries are not made and are reported as SEMANTIC_QUERY_BOUND missing evidence
 * @param defaultWindow
 *   the graph agents' `graph.default-window` (the same window rule as the graph agents)
 */
final case class SemanticAgentSettings(
    maxVectorQueries: Int,
    defaultWindow: TimeWindow,
    bounds: RuntimeBounds,
    availableWindows: Vector[TimeWindow]
)

object SemanticAgentSettings {

  /**
   * The problems between the plan limits and storage's S3 Vectors bounds (empty when they fit): a
   * plan's vectorLimit is the topK of every vector query, which storage refuses above max-top-k.
   */
  def crossCheck(planLimits: QueryLimits, vectors: VectorStoreLimits): Vector[String] =
    Vector(
      (planLimits.vectorLimit > vectors.maxTopK) ->
        s"planner.limits.vector-limit ${planLimits.vectorLimit} is above s3vectors.max-top-k ${vectors.maxTopK}"
    ).collect { case (true, m) => m }
}

/**
 * EvidenceBuilderAgent settings (`scholarchain.rag.agents.evidence`). The item bound is the plan's
 * `maxEvidenceItems`.
 *
 * @param maxSemanticItems
 *   the most semantic-context (TEXT_CHUNK) items one bundle holds
 * @param maxBundleTokens
 *   the token budget of the bundle's items (at most core `bounds.token-budget`); an item's cost is
 *   the UTF-8 size of its JSON divided by `bytes-per-token`, rounded up
 * @param bytesPerToken
 *   the bytes-per-token estimate (1 to 8)
 */
final case class EvidenceSettings(
    maxSemanticItems: Int,
    maxBundleTokens: Int,
    bytesPerToken: Int
)

/**
 * AnswerSynthesisAgent settings (`scholarchain.rag.agents.synthesis`).
 *
 * @param promptResource
 *   classpath resource of the synthesis prompt template
 * @param promptVersion
 *   the template version the resource must declare
 * @param maxRetries
 *   retries after the first model attempt (at most core `bounds.max-retries`)
 * @param maxClaims
 *   the most claims one draft may hold
 * @param maxClaimChars
 *   the longest claim text (and uncertainty text), in code points
 * @param maxCitationsPerClaim
 *   the most evidence IDs one claim may cite
 * @param maxAssertionsPerClaim
 *   the most checkable assertions one claim may carry
 * @param maxItemTextChars
 *   the most code points of one item's untrusted text placed in the prompt (longer text is cut and
 *   marked `textTruncated`; the evidence ID still binds the full stored text)
 */
final case class SynthesisSettings(
    promptResource: String,
    promptVersion: String,
    maxRetries: Int,
    maxPromptTokens: Int,
    maxOutputTokens: Int,
    maxResponseChars: Int,
    bytesPerToken: Int,
    maxClaims: Int,
    maxClaimChars: Int,
    maxCitationsPerClaim: Int,
    maxAssertionsPerClaim: Int,
    maxItemTextChars: Int
) {
  def callPolicy: CallPolicy =
    CallPolicy(maxRetries + 1, maxPromptTokens, maxOutputTokens, maxResponseChars, bytesPerToken)

  /** The most tokens the synthesis stage can spend on one query (all attempts). */
  def worstCaseTokens: Long =
    (maxPromptTokens.toLong + maxOutputTokens.toLong) * (maxRetries.toLong + 1L)
}

/**
 * ClaimVerificationAgent settings (`scholarchain.rag.agents.verification`).
 *
 * @param minRoundedDecimals
 *   a number written in claim text with at least this many decimal places may be a stored
 *   non-integral value rounded half-up to that many places; with fewer places it must equal the
 *   stored value exactly. Assertion values are always compared exactly.
 */
final case class VerificationSettings(minRoundedDecimals: Int)

/**
 * Audit stage settings (`scholarchain.rag.agents.audit`). Every key is required; there is no
 * default run ID or snapshot in code.
 *
 * @param runId
 *   the `run:v1:` ID of the serving deployment's runtime run, written as `provenance.runId` of
 *   every QueryAudit (set per deployment by the composition root's configuration)
 * @param snapshot
 *   the serving snapshot label (the data snapshot the deployment serves), written as
 *   `provenance.snapshot`
 * @param maxStoreAttempts
 *   the most `QueryAuditPort.record` calls for one audit when the store returns an error (the port
 *   already retries transient errors inside each call); 1 to core `bounds.max-retries` + 1
 */
final case class AuditSettings(runId: String, snapshot: String, maxStoreAttempts: Int)

final case class AgentSettings(
    planner: PlannerSettings,
    resolver: ResolverSettings,
    graph: GraphAgentSettings,
    semantic: SemanticAgentSettings,
    evidence: EvidenceSettings,
    synthesis: SynthesisSettings,
    verification: VerificationSettings,
    audit: AuditSettings
)

/**
 * Reads `scholarchain.rag.agents` from the same versioned HOCON file core's ConfigLoader reads.
 * Every key is required, `__UNSET__` is refused, and loading fails closed with every problem
 * listed. Upper bounds come from core `bounds.*` and the windows from core `graph.windows`.
 *
 * {{{
 * scholarchain.rag.agents {
 *   settings-version = 1
 *   planner {
 *     prompt-resource, prompt-version, max-retries, max-question-chars,
 *     max-prompt-tokens, max-output-tokens, max-response-chars, bytes-per-token,
 *     max-intents, max-names, max-name-chars, max-name-tokens,
 *     max-filter-values, max-filter-value-chars, max-comparison-windows,
 *     limits { graph-limit, vector-limit, max-path-depth, max-evidence-items }
 *   }
 *   resolver {
 *     max-candidates, min-identity-confidence, non-blocking-reason-codes = [ ... ],
 *     accepted-identity-schema-versions = [ ... ], coauthor-context-limit, max-name-key-bytes
 *   }
 *   graph {
 *     default-window = "YYYY-YYYY",   # one of graph.windows
 *     max-store-reads, max-researchers-per-read, max-path-pairs, max-support-reads,
 *     max-support-works-per-edge, max-community-members, max-cross-community-edges,
 *     max-neighbor-communities
 *   }
 *   semantic { max-vector-queries }
 *   evidence { max-semantic-items, max-bundle-tokens, bytes-per-token }
 *   synthesis {
 *     prompt-resource, prompt-version, max-retries, max-prompt-tokens, max-output-tokens,
 *     max-response-chars, bytes-per-token, max-claims, max-claim-chars,
 *     max-citations-per-claim, max-assertions-per-claim, max-item-text-chars
 *   }
 *   verification { min-rounded-decimals }
 *   audit { run-id = "run:v1:<64 hex>", snapshot, max-store-attempts }
 * }
 * }}}
 *
 * Budget rule: for each model stage (planner, synthesis), (max-prompt-tokens + max-output-tokens) x
 * (max-retries + 1) must not exceed core `bounds.token-budget`, and the two worst cases together
 * must not exceed it either, so the model calls of one query never spend more than the query
 * budget.
 */
object AgentSettings {
  val Root = "scholarchain.rag.agents"
  val SupportedVersions: Set[Int] = Set(1)

  def fromConfig(
      c: Config,
      bounds: RuntimeBounds,
      windows: Vector[TimeWindow]
  ): Either[Vector[String], AgentSettings] = {
    val errors = Vector.newBuilder[String]
    def at(k: String) = s"$Root.$k"
    def raw(k: String): Option[String] =
      Try(c.getString(at(k)).trim).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; None
        case Right(v) if v == ConfigLoader.Placeholder =>
          errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"; None
        case Right(v) if v.isEmpty => errors += s"${at(k)}: empty"; None
        case Right(v)              => Some(v)
      }
    def int(k: String, lo: Int, hi: Int = Int.MaxValue): Int =
      raw(k)
        .flatMap(v =>
          v.toIntOption match {
            case None              => errors += s"${at(k)}: not an integer: $v"; None
            case Some(n) if n < lo => errors += s"${at(k)}: must be >= $lo, got $n"; None
            case Some(n) if n > hi => errors += s"${at(k)}: must be <= $hi, got $n"; None
            case Some(n)           => Some(n)
          }
        )
        .getOrElse(lo)
    def unit(k: String): Double =
      raw(k)
        .flatMap(v =>
          v.toDoubleOption match {
            case Some(d) if d >= 0.0 && d <= 1.0 => Some(d)
            case _ => errors += s"${at(k)}: not a number in [0, 1]: $v"; None
          }
        )
        .getOrElse(1.0)
    def strings(k: String): Vector[String] =
      Try(c.getStringList(at(k)).asScala.toVector.map(_.trim)).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; Vector.empty
        case Right(vs) =>
          if (vs.contains(ConfigLoader.Placeholder))
            errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"
          if (vs.exists(_.isEmpty)) errors += s"${at(k)}: empty entry"
          vs.distinct
      }

    val version = int("settings-version", 1)
    if (!SupportedVersions.contains(version))
      errors += s"${at("settings-version")}: unsupported version $version"

    val b = Option(bounds)
    if (b.isEmpty) errors += "bounds: core bounds group is required"
    val maxRetriesBound = b.map(_.maxRetries).getOrElse(0)
    val graphBound = b.map(_.graphResultLimit).getOrElse(1)

    val limits = QueryLimits(
      graphLimit = int("planner.limits.graph-limit", 1, graphBound),
      vectorLimit = int("planner.limits.vector-limit", 1, b.map(_.vectorResultLimit).getOrElse(1)),
      maxPathDepth = int("planner.limits.max-path-depth", 1, b.map(_.maxPathDepth).getOrElse(1)),
      maxEvidenceItems =
        int("planner.limits.max-evidence-items", 1, b.map(_.maxEvidenceItems).getOrElse(1))
    )
    val available = Option(windows).getOrElse(Vector.empty)
    if (available.isEmpty) errors += "graph.windows: at least one analysis window is required"
    if (available.exists(w => w == null || !w.isValid))
      errors += "graph.windows: every window must be valid"

    val planner = PlannerSettings(
      promptResource = raw("planner.prompt-resource").getOrElse(""),
      promptVersion = raw("planner.prompt-version").getOrElse(""),
      maxRetries = int("planner.max-retries", 0, maxRetriesBound),
      maxQuestionChars = int("planner.max-question-chars", 1),
      maxPromptTokens = int("planner.max-prompt-tokens", 1),
      maxOutputTokens = int("planner.max-output-tokens", 1),
      maxResponseChars = int("planner.max-response-chars", 1),
      bytesPerToken = int("planner.bytes-per-token", 1, 8),
      maxIntents = int("planner.max-intents", 1),
      maxNames = int("planner.max-names", 1),
      maxNameChars = int("planner.max-name-chars", 1),
      maxNameTokens = int("planner.max-name-tokens", 1),
      maxFilterValues = int("planner.max-filter-values", 1),
      maxFilterValueChars = int("planner.max-filter-value-chars", 1),
      maxComparisonWindows = int("planner.max-comparison-windows", 2),
      limits = limits,
      availableWindows = available.filter(w => w != null).distinct
    )
    b.foreach { bb =>
      val perCall = planner.maxPromptTokens.toLong + planner.maxOutputTokens.toLong
      val worst = perCall * (planner.maxRetries.toLong + 1L)
      if (worst > bb.tokenBudget.toLong)
        errors += s"${at("planner")}: (max-prompt-tokens + max-output-tokens) x (max-retries + 1) = $worst exceeds bounds.token-budget ${bb.tokenBudget}"
    }

    val resolver = ResolverSettings(
      maxCandidates = int("resolver.max-candidates", 1, graphBound),
      minIdentityConfidence = unit("resolver.min-identity-confidence"),
      nonBlockingReasonCodes = strings("resolver.non-blocking-reason-codes"),
      acceptedIdentitySchemaVersions = strings("resolver.accepted-identity-schema-versions"),
      coauthorContextLimit = int("resolver.coauthor-context-limit", 1, graphBound),
      maxNameKeyBytes = int("resolver.max-name-key-bytes", 1)
    )
    if (resolver.acceptedIdentitySchemaVersions.isEmpty)
      errors += s"${at("resolver.accepted-identity-schema-versions")}: at least one version"

    val defaultWindow = raw("graph.default-window").flatMap { v =>
      TimeWindow.parse(v) match {
        case Left(e) => errors += s"${at("graph.default-window")}: $e"; None
        case Right(w) if !available.contains(w) =>
          errors += s"${at("graph.default-window")}: $v is not one of graph.windows"; None
        case Right(w) => Some(w)
      }
    }
    val graph = GraphAgentSettings(
      defaultWindow = defaultWindow.getOrElse(TimeWindow(0, 0)),
      maxStoreReads = int("graph.max-store-reads", 1),
      maxResearchersPerRead = int("graph.max-researchers-per-read", 1, graphBound),
      maxPathPairs = int("graph.max-path-pairs", 1),
      maxSupportReads = int("graph.max-support-reads", 0),
      maxSupportWorksPerEdge = int("graph.max-support-works-per-edge", 1, graphBound),
      maxCommunityMembers = int("graph.max-community-members", 1, graphBound),
      maxCrossCommunityEdges = int("graph.max-cross-community-edges", 1, graphBound),
      maxNeighborCommunities = int("graph.max-neighbor-communities", 1, graphBound),
      bounds = bounds,
      availableWindows = planner.availableWindows
    )

    val semantic = SemanticAgentSettings(
      maxVectorQueries = int("semantic.max-vector-queries", 1),
      defaultWindow = graph.defaultWindow,
      bounds = bounds,
      availableWindows = planner.availableWindows
    )
    val evidence = EvidenceSettings(
      maxSemanticItems = int("evidence.max-semantic-items", 0),
      maxBundleTokens = int("evidence.max-bundle-tokens", 1, b.map(_.tokenBudget).getOrElse(1)),
      bytesPerToken = int("evidence.bytes-per-token", 1, 8)
    )

    val synthesis = SynthesisSettings(
      promptResource = raw("synthesis.prompt-resource").getOrElse(""),
      promptVersion = raw("synthesis.prompt-version").getOrElse(""),
      maxRetries = int("synthesis.max-retries", 0, maxRetriesBound),
      maxPromptTokens = int("synthesis.max-prompt-tokens", 1),
      maxOutputTokens = int("synthesis.max-output-tokens", 1),
      maxResponseChars = int("synthesis.max-response-chars", 1),
      bytesPerToken = int("synthesis.bytes-per-token", 1, 8),
      maxClaims = int("synthesis.max-claims", 1),
      maxClaimChars = int("synthesis.max-claim-chars", 1),
      maxCitationsPerClaim = int("synthesis.max-citations-per-claim", 1),
      maxAssertionsPerClaim = int("synthesis.max-assertions-per-claim", 1),
      maxItemTextChars = int("synthesis.max-item-text-chars", 1)
    )
    b.foreach { bb =>
      val worst = synthesis.worstCaseTokens
      if (worst > bb.tokenBudget.toLong)
        errors += s"${at("synthesis")}: (max-prompt-tokens + max-output-tokens) x (max-retries + 1) = $worst exceeds bounds.token-budget ${bb.tokenBudget}"
      val plannerWorst = (planner.maxPromptTokens.toLong + planner.maxOutputTokens.toLong) *
        (planner.maxRetries.toLong + 1L)
      if (plannerWorst + worst > bb.tokenBudget.toLong)
        errors += s"${at("synthesis")}: planner ($plannerWorst) plus synthesis ($worst) worst-case tokens exceed bounds.token-budget ${bb.tokenBudget}"
    }
    val verification = VerificationSettings(
      minRoundedDecimals = int("verification.min-rounded-decimals", 1, 20)
    )

    val audit = AuditSettings(
      runId = raw("audit.run-id")
        .flatMap { v =>
          if (RunId.isWellFormed(v)) Some(v)
          else { errors += s"${at("audit.run-id")}: not a run:v1: ID: $v"; None }
        }
        .getOrElse(""),
      snapshot = raw("audit.snapshot").getOrElse(""),
      maxStoreAttempts = int("audit.max-store-attempts", 1, maxRetriesBound + 1)
    )

    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else
      Right(
        AgentSettings(planner, resolver, graph, semantic, evidence, synthesis, verification, audit)
      )
  }
}
