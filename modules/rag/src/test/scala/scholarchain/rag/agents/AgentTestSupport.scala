package scholarchain.rag.agents

import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable

import com.typesafe.config.ConfigFactory

import scholarchain.core.*
import scholarchain.core.config.RuntimeBounds
import scholarchain.core.normalization.TextNormalization
import scholarchain.rag.llm.LlmPort
import scholarchain.rag.planner.{ExecutionPlan, PlannerOutcome, QueryPlannerAgent}
import scholarchain.storage.ports.*

/** Shared configuration, identity fixtures, and an in-memory graph read port for agent tests. */
object AgentTestSupport {

  val Bounds: RuntimeBounds = RuntimeBounds(
    maxPathDepth = 4,
    graphResultLimit = 50,
    vectorResultLimit = 20,
    maxEvidenceItems = 100,
    maxRetries = 3,
    tokenBudget = 20000
  )

  val W2010: TimeWindow = TimeWindow(2010, 2019)
  val W2020: TimeWindow = TimeWindow(2020, 2026)
  val WAll: TimeWindow = TimeWindow(1964, 2026)
  val Windows: Vector[TimeWindow] = Vector(W2010, W2020, WAll)

  /** The audit settings' serving run ID (a well-formed `run:v1:` ID; test only). */
  val AuditRunId: String =
    StableId
      .derive(IdNamespace.Run, Vector("rag-test-serving-run"))
      .fold(e => sys.error(e), identity)

  def configText(overrides: String = ""): String =
    s"""scholarchain.rag.agents {
       |  settings-version = 1
       |  planner {
       |    prompt-resource = "scholarchain/rag/prompts/query-planner-prompt-v1.txt"
       |    prompt-version = "query-planner-prompt-v1"
       |    max-retries = 2
       |    max-question-chars = 600
       |    max-prompt-tokens = 2600
       |    max-output-tokens = 500
       |    max-response-chars = 4000
       |    bytes-per-token = 3
       |    max-intents = 5
       |    max-names = 4
       |    max-name-chars = 80
       |    max-name-tokens = 6
       |    max-filter-values = 4
       |    max-filter-value-chars = 80
       |    max-comparison-windows = 4
       |    limits { graph-limit = 10, vector-limit = 5, max-path-depth = 3, max-evidence-items = 40 }
       |  }
       |  resolver {
       |    max-candidates = 5
       |    min-identity-confidence = 0.9
       |    non-blocking-reason-codes = ["NO_MATCH_CANDIDATE", "NO_ACCEPTED_DECISION", "HAS_REJECTED_DECISION", "INVALID_ORCID_IGNORED"]
       |    accepted-identity-schema-versions = ["spark-researcher-identity-v2"]
       |    coauthor-context-limit = 3
       |    max-name-key-bytes = 256
       |  }
       |  graph {
       |    default-window = "2020-2026"
       |    max-store-reads = 60
       |    max-researchers-per-read = 4
       |    max-path-pairs = 3
       |    max-support-reads = 12
       |    max-support-works-per-edge = 3
       |    max-community-members = 5
       |    max-cross-community-edges = 5
       |    max-neighbor-communities = 3
       |  }
       |  semantic { max-vector-queries = 6 }
       |  evidence { max-semantic-items = 5, max-bundle-tokens = 12000, bytes-per-token = 3 }
       |  synthesis {
       |    prompt-resource = "scholarchain/rag/prompts/answer-synthesis-prompt-v1.txt"
       |    prompt-version = "answer-synthesis-prompt-v1"
       |    max-retries = 1
       |    max-prompt-tokens = 4000
       |    max-output-tokens = 1000
       |    max-response-chars = 24000
       |    bytes-per-token = 3
       |    max-claims = 24
       |    max-claim-chars = 1000
       |    max-citations-per-claim = 8
       |    max-assertions-per-claim = 4
       |    max-item-text-chars = 400
       |  }
       |  verification { min-rounded-decimals = 2 }
       |  audit {
       |    run-id = "$AuditRunId"
       |    snapshot = "serving-test-2026-11"
       |    max-store-attempts = 2
       |  }
       |}
       |$overrides
       |""".stripMargin

  def settingsEither(
      overrides: String = "",
      bounds: RuntimeBounds = Bounds,
      windows: Vector[TimeWindow] = Windows
  ): Either[Vector[String], AgentSettings] =
    AgentSettings.fromConfig(
      ConfigFactory.parseString(configText(overrides)).resolve(),
      bounds,
      windows
    )

  def settings(overrides: String = ""): AgentSettings =
    settingsEither(overrides).fold(e => throw new AssertionError(e.mkString("; ")), identity)

  def planner(client: LlmPort, overrides: String = ""): QueryPlannerAgent =
    QueryPlannerAgent
      .load(settings(overrides).planner, client)
      .fold(e => throw new AssertionError(e.mkString("; ")), identity)

  def planned(o: PlannerOutcome): ExecutionPlan = o match {
    case PlannerOutcome.Planned(p, _, _) => p
    case PlannerOutcome.Refused(_, r, _) =>
      throw new AssertionError(s"expected a plan, refused: ${r.mkString(", ")}")
  }

  def refusal(o: PlannerOutcome): Vector[String] = o match {
    case PlannerOutcome.Refused(_, r, _) => r
    case PlannerOutcome.Planned(p, _, _) =>
      throw new AssertionError(s"expected a refusal, planned: ${p.steps.map(_.step.describe)}")
  }

  /** The repository root: the nearest ancestor of the working directory holding `prompts/`. */
  lazy val repoRoot: Path = {
    var p = Paths.get("").toAbsolutePath
    while (p != null && !Files.isDirectory(p.resolve("prompts/schemas"))) p = p.getParent
    assert(p != null, "prompts/schemas not found above the working directory")
    p
  }

  // ---- identities

  val IdentityPolicy = "er-v1+spark-identity-cluster-v1"
  val IdentitySchema = "spark-researcher-identity-v2"

  def researcherId(anchor: String): String =
    ResearcherId.identity(IdentityPolicy, anchor).fold(e => throw new AssertionError(e), identity)

  val Inst1: String =
    EntityKeyId.of(IdNamespace.Institution, "openalex-institution", "I1").toOption.get

  def provenance(anchor: String): Provenance = Provenance(
    "provenance-v1",
    SourceType.Dblp,
    anchor,
    "dblp-2026-01",
    "run:v1:9f597a61ec0bfad9a36dab74e2959242296d015053d8ff13891fd92a437c9b31",
    "spark.collaboration-identity",
    Some(IdentityPolicy),
    Vector.empty
  )

  def bounded[A](v: Vector[A], truncated: Boolean = false): BoundedList[A] =
    BoundedList(v, if (truncated) v.size + 3 else v.size, truncated)

  def researcher(
      anchor: String,
      displayName: String,
      confidence: Double = 1.0,
      status: IdentityResolutionStatus = IdentityResolutionStatus.Singleton,
      codes: Vector[String] = Vector("NO_MATCH_CANDIDATE"),
      codesTruncated: Boolean = false,
      schema: String = IdentitySchema,
      window: String = "2020-2026",
      rawAffiliations: Vector[String] = Vector.empty,
      externalIds: Vector[ExternalId] = Vector.empty
  ): ResearcherIdentity =
    ResearcherIdentity(
      researcherId = researcherId(anchor),
      nameKey = TextNormalization.normalizeName(displayName),
      displayName = displayName,
      externalIds = bounded(externalIds),
      identityConfidence = confidence,
      resolutionStatus = status,
      reasonCodes = bounded(codes, codesTruncated),
      mentionCount = 3L,
      affiliationInstitutions =
        bounded(Vector(AffiliationInstitution(Inst1, Some("University of Example")))),
      affiliationInstitutionsUnnamedCount = 0,
      affiliationRawStrings = bounded(rawAffiliations),
      affiliationMentionCount = 2L,
      identityPolicyVersion = IdentityPolicy,
      identitySchemaVersion = schema,
      propertiesWindow = window,
      provenance = provenance(anchor)
    )

  def coauthorRow(coauthor: String, name: String, joint: Long): ujson.Obj =
    ujson.Obj(
      "coauthorId" -> coauthor,
      "name" -> name,
      "edgeId" -> s"edge-of-$name",
      "jointPublicationCount" -> joint.toDouble,
      "firstCollaborationYear" -> 2021,
      "lastCollaborationYear" -> 2024,
      "evidence" -> "ev",
      "evidenceTable" -> "coauthor-edges"
    )

  /**
   * An in-memory [[GraphReadPort]]: candidates by storage's own selection rule
   * ([[ResearcherCandidates.select]]), coauthors from a map. Every call is recorded.
   */
  class FakeGraph(
      identities: Vector[ResearcherIdentity],
      coauthors: Map[String, Vector[ujson.Obj]] = Map.empty,
      candidateError: Option[GraphReadError] = None,
      coauthorError: Option[GraphReadError] = None,
      throwOnCandidates: Boolean = false
  ) extends GraphReadPort {
    val candidateCalls: mutable.ArrayBuffer[(String, Int)] = mutable.ArrayBuffer.empty
    val readCalls: mutable.ArrayBuffer[(String, Map[String, QueryParam])] =
      mutable.ArrayBuffer.empty

    def researcherCandidatesByName(
        nameKey: String,
        limit: Int
    ): Either[GraphReadError, ResearcherCandidates] = {
      candidateCalls += nameKey -> limit
      if (throwOnCandidates) throw new IllegalStateException("store exploded")
      candidateError.toLeft(ResearcherCandidates.select(nameKey, limit, identities))
    }

    def read(
        templateId: String,
        parameters: Map[String, QueryParam]
    ): Either[GraphReadError, Vector[ujson.Obj]] = {
      readCalls += templateId -> parameters
      coauthorError.toLeft {
        val id = parameters.get("researcherId").collect { case QueryParam.Text(v) => v }
        val limit = parameters.get("limit").collect { case QueryParam.Integer(n) => n.toInt }
        id.flatMap(coauthors.get).getOrElse(Vector.empty).take(limit.getOrElse(Int.MaxValue))
      }
    }
  }
}
