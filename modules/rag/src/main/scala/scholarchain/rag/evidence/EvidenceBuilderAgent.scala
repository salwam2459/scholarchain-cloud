package scholarchain.rag.evidence

import java.nio.charset.StandardCharsets

import scala.collection.mutable

import scholarchain.core.*
import scholarchain.core.config.RuntimeBounds
import scholarchain.rag.agents.EvidenceSettings
import scholarchain.rag.graph.*
import scholarchain.rag.planner.{ExecutionPlan, PlanAllowlist, PlanStep}
import scholarchain.rag.resolver.{ResolutionReport, ResolutionStatus, ResolverCandidate}
import scholarchain.rag.semantic.{SemanticEvidence, SemanticOutcome}

/**
 * The deterministic evidence categories, in bundle priority order (rule `evidence-priority-v1`;
 * lower `priority` is kept first). Semantic context is not a category here: it is a separate
 * section ([[SemanticEvidence]]) and always comes after every deterministic category.
 */
sealed abstract class EvidenceCategory(val wire: String, val priority: Int)

object EvidenceCategory {

  /** The store identity of a RESOLVED name (SOURCE_RECORD, researcher target). */
  case object IdentityResolved extends EvidenceCategory("IDENTITY_RESOLVED", 0)

  /** The store identity of a candidate of an AMBIGUOUS or ABSTAINED name. */
  case object IdentityCandidate extends EvidenceCategory("IDENTITY_CANDIDATE", 1)

  /** Exact stored metric values and ranking positions (METRIC). */
  case object Metric extends EvidenceCategory("METRIC", 2)

  /** Shortest paths (GRAPH_PATH). */
  case object GraphPath extends EvidenceCategory("GRAPH_PATH", 3)

  /** Community memberships and neighboring communities (COMMUNITY). */
  case object Community extends EvidenceCategory("COMMUNITY", 4)

  /** Coauthor edges: path hops, direct coauthors, cross-community edges (COAUTHOR_EDGE). */
  case object CoauthorEdge extends EvidenceCategory("COAUTHOR_EDGE", 5)

  /** Other stored graph records: component and bridge rows (SOURCE_RECORD without a work). */
  case object GraphRecord extends EvidenceCategory("GRAPH_RECORD", 6)

  /** Publication support: supporting and largest-team works (SOURCE_RECORD with a work ID). */
  case object PublicationSupport extends EvidenceCategory("PUBLICATION_SUPPORT", 7)

  val values: Vector[EvidenceCategory] = Vector(
    IdentityResolved,
    IdentityCandidate,
    Metric,
    GraphPath,
    Community,
    CoauthorEdge,
    GraphRecord,
    PublicationSupport
  )

  /** The wire name of the semantic section in priority and truncation records. */
  val SemanticContextWire = "SEMANTIC_CONTEXT"

  /** The category of a graph agent's item; None for TEXT_CHUNK (never deterministic). */
  def ofGraphItem(item: EvidenceItem): Option[EvidenceCategory] = item.evidenceType match {
    case EvidenceType.Metric       => Some(Metric)
    case EvidenceType.GraphPath    => Some(GraphPath)
    case EvidenceType.Community    => Some(Community)
    case EvidenceType.CoauthorEdge => Some(CoauthorEdge)
    case EvidenceType.SourceRecord =>
      Some(if (item.workId.isDefined) PublicationSupport else GraphRecord)
    case EvidenceType.MatchDecision => Some(GraphRecord)
    case EvidenceType.TextChunk     => None
  }
}

/**
 * One deterministic evidence item: a core `evidence-item-v2` item read from the graph, metric, or
 * identity stores, with its category and the stage that produced it (`origin`, an agent version).
 *
 * The constructor is private and the only ways in are [[DeterministicEvidence.fromGraph]] (refuses
 * TEXT_CHUNK and any item that fails core validation) and the builder's identity evidence. A
 * semantic item can therefore never be a DeterministicEvidence, and only DeterministicEvidence can
 * satisfy a [[GraphRequirement]].
 */
final case class DeterministicEvidence private (
    item: EvidenceItem,
    category: EvidenceCategory,
    origin: String
) {
  def evidenceId: String = item.evidenceId
}

object DeterministicEvidence {

  private def check(item: EvidenceItem): Either[String, EvidenceItem] =
    if (item == null) Left("no item")
    else
      Wire.validate(item).left.map(_.map(e => s"${e.path}: ${e.message}").mkString("; "))

  /** Admits a graph agent's item; TEXT_CHUNK (retrieved text) is refused, never deterministic. */
  def fromGraph(item: EvidenceItem, origin: String): Either[String, DeterministicEvidence] =
    check(item).flatMap { valid =>
      EvidenceCategory.ofGraphItem(valid) match {
        case None =>
          Left(s"${valid.evidenceType.wire} evidence is not deterministic graph evidence")
        case Some(c) => Right(new DeterministicEvidence(valid, c, origin))
      }
    }

  private[evidence] def identity(
      item: EvidenceItem,
      resolved: Boolean,
      origin: String
  ): Either[String, DeterministicEvidence] =
    check(item).flatMap { valid =>
      if (valid.evidenceType != EvidenceType.SourceRecord)
        Left("identity evidence is a SOURCE_RECORD item")
      else
        Right(
          new DeterministicEvidence(
            valid,
            if (resolved) EvidenceCategory.IdentityResolved else EvidenceCategory.IdentityCandidate,
            origin
          )
        )
    }
}

/**
 * A fact a claim needs deterministic evidence for. [[GraphRequirement.satisfiedBy]] accepts only
 * [[DeterministicEvidence]]: a [[SemanticEvidence]] does not type-check there, so vector similarity
 * or retrieved text can never satisfy a metric, path, edge, membership, or identity requirement.
 */
sealed trait GraphRequirement

object GraphRequirement {

  /**
   * The stored value of `metric` for `targetId` in `window` (a researcher ID, or the community ID
   * for a community-level metric).
   */
  final case class MetricOf(targetId: String, metric: CollaborationMetric, window: TimeWindow)
      extends GraphRequirement

  /** A shortest path with exactly these researchers in this order. */
  final case class PathOf(researcherIds: Vector[String], window: TimeWindow)
      extends GraphRequirement

  /** A coauthor edge (graph edge ID or cross-community edge ID). */
  final case class CoauthorEdgeOf(edgeId: String) extends GraphRequirement

  /** A researcher's membership in the community labelled `communityLabel` in `window`. */
  final case class MembershipOf(researcherId: String, communityLabel: String, window: TimeWindow)
      extends GraphRequirement

  /** The store identity of a researcher (resolved or candidate). */
  final case class IdentityOf(researcherId: String) extends GraphRequirement

  def satisfiedBy(r: GraphRequirement, e: DeterministicEvidence): Boolean = {
    val i = e.item
    r match {
      case MetricOf(t, m, w) =>
        i.evidenceType == EvidenceType.Metric && i.targetId == t && i.metric.contains(m) &&
        i.window.contains(w)
      case PathOf(ids, w) =>
        i.evidenceType == EvidenceType.GraphPath && i.graphPath.contains(ids) && i.window.contains(
          w
        )
      case CoauthorEdgeOf(id) =>
        i.evidenceType == EvidenceType.CoauthorEdge && i.targetId == id
      case MembershipOf(rid, label, w) =>
        i.evidenceType == EvidenceType.Community && i.targetId == rid &&
        i.communityId.contains(label) && i.window.contains(w)
      case IdentityOf(rid) =>
        (e.category == EvidenceCategory.IdentityResolved ||
          e.category == EvidenceCategory.IdentityCandidate) && i.targetId == rid
    }
  }
}

/**
 * One candidate identity of a requested name, with its identity evidence when it could be built.
 */
final case class IdentityCandidateFact(
    researcherId: String,
    displayName: String,
    identityConfidence: Double,
    identityResolutionStatus: String,
    identityPolicyVersion: String,
    identitySchemaVersion: String,
    blockers: Vector[String],
    evidenceId: Option[String]
)

/**
 * The resolver's outcome for one requested name: the canonical researcher ID (RESOLVED only), every
 * candidate with its identity-resolution confidence, and the resolver's reason codes. Display names
 * are untrusted source text.
 */
final case class IdentityFact(
    requestedName: String,
    status: ResolutionStatus,
    researcherId: Option[String],
    candidates: Vector[IdentityCandidateFact],
    truncated: Boolean,
    reasons: Vector[String]
)

/** One gap the bundle records: which stage it came from and the missing evidence. */
final case class StageGap(stage: String, missing: MissingEvidence)

/** One item left out of the bundle by a bound (`reason` is a [[TruncationReason]]). */
final case class TruncationRecord(evidenceId: String, category: String, reason: String, tokens: Int)

object TruncationReason {
  val ItemBound = "ITEM_BOUND"
  val SemanticItemBound = "SEMANTIC_ITEM_BOUND"
  val TokenBudget = "TOKEN_BUDGET"
}

/** The closed vocabulary of the builder's own gap codes (`evidence-gap-v1`). */
object EvidenceGapCode {
  val Version = "evidence-gap-v1"

  val StageNotRun = "STAGE_NOT_RUN"
  val StageRefused = "STAGE_REFUSED"
  val RunQueryMismatch = "RUN_QUERY_MISMATCH"
  val EvidenceInvalid = "EVIDENCE_INVALID"
  val EvidenceMisplaced = "EVIDENCE_MISPLACED"
  val IdentityNotResolved = "IDENTITY_NOT_RESOLVED"
  val IdentityEvidenceInvalid = "IDENTITY_EVIDENCE_INVALID"
  val MixedSourceRuns = "MIXED_SOURCE_RUNS"

  val all: Vector[String] = Vector(
    StageNotRun,
    StageRefused,
    RunQueryMismatch,
    EvidenceInvalid,
    EvidenceMisplaced,
    IdentityNotResolved,
    IdentityEvidenceInvalid,
    MixedSourceRuns
  )
}

/** How much of each bound the bundle used. */
final case class BudgetUsage(
    maxItems: Int,
    items: Int,
    maxSemanticItems: Int,
    semanticItems: Int,
    maxTokens: Int,
    tokens: Int
)

/**
 * The assembled evidence of one query (`evidence-assembly-v1`): the bounded core
 * `evidence-bundle-v2` and, beside it, the same kept items in two separate typed sections:
 * `deterministic` (identity, metric, path, community, edge, record, and publication evidence from
 * the stores) and `semantic` (descriptive TEXT_CHUNK context from vector retrieval). Every bundle
 * item is in exactly one section; `bundle.items` is `deterministic` followed by `semantic`.
 *
 * `identities` are the resolver's outcomes (canonical IDs and confidence, also for names that did
 * not resolve), `gaps` everything missing (from every stage and the builder), `truncations` every
 * item a bound left out.
 */
final case class AssembledEvidence(
    policyVersion: String,
    queryId: String,
    bundle: EvidenceBundle,
    identities: Vector[IdentityFact],
    deterministic: Vector[DeterministicEvidence],
    semantic: Vector[SemanticEvidence],
    truncations: Vector[TruncationRecord],
    gaps: Vector[StageGap],
    duplicatesRemoved: Int,
    budget: BudgetUsage,
    stageVersions: Vector[String]
) {
  private lazy val ids: Set[String] = bundle.items.map(_.evidenceId).toSet

  def contains(evidenceId: String): Boolean = ids.contains(evidenceId)

  /** The deterministic items that satisfy `r` (never semantic context). */
  def supporting(r: GraphRequirement): Vector[DeterministicEvidence] =
    deterministic.filter(GraphRequirement.satisfiedBy(r, _))

  /** The distinct source runs of the kept items, deterministic first. */
  def sourceRuns: Vector[String] = bundle.items.map(_.provenance.runId).distinct
}

/** The builder's outcome. */
sealed trait EvidenceOutcome

object EvidenceOutcome {
  final case class Assembled(evidence: AssembledEvidence) extends EvidenceOutcome

  /**
   * No item could be kept (nothing was found, or every item was over a bound): there is no core
   * bundle, and an answer must abstain.
   */
  final case class Empty(
      queryId: String,
      identities: Vector[IdentityFact],
      gaps: Vector[StageGap],
      truncations: Vector[TruncationRecord]
  ) extends EvidenceOutcome

  final case class Refused(queryId: String, reasons: Vector[String]) extends EvidenceOutcome
}

/** The graph agents' outcomes for one query (None: the agent was not run). */
final case class GraphRuns(
    metrics: Option[GraphAgentOutcome[MetricsResult]],
    paths: Option[GraphAgentOutcome[PathsResult]],
    communities: Option[GraphAgentOutcome[CommunitiesResult]]
)

/**
 * EvidenceBuilderAgent (`evidence-assembly-v1`). Deterministic: no model call, no store call. It
 * assembles the bounded evidence of one query from the resolver's report, the graph agents' runs,
 * and the semantic run.
 *
 * Acceptance: a core-valid `query-plan-v2` inside the runtime bounds whose steps are exactly the
 * allowlisted ones, and a resolution report for exactly the plan's names. Refusal codes:
 * `EVIDENCE_PLAN_INVALID`, `EVIDENCE_PLAN_OVER_BOUNDS`, `EVIDENCE_PLAN_NOT_ALLOWLISTED`,
 * `EVIDENCE_RESOLUTION_MISMATCH`.
 *
 * Inputs: a run is used only when its query ID is the plan's (else RUN_QUERY_MISMATCH); a refused
 * run, or a stage the plan needs that was not run, is a gap. Every graph item is revalidated
 * ([[DeterministicEvidence.fromGraph]]): an invalid item is EVIDENCE_INVALID, a TEXT_CHUNK item in
 * a graph run EVIDENCE_MISPLACED, and neither is kept. Every graph and semantic missing-evidence
 * record is carried over as a gap with its stage.
 *
 * Identity evidence (rule `identity-evidence-v1`): for every candidate identity of every name, one
 * SOURCE_RECORD item targeting the researcher ID, with source URI
 * `graph:RESEARCHER?nameKey=&identityConfidence=&identityResolutionStatus=&identityPolicyVersion=&identitySchemaVersion=&propertiesWindow=&mentionCount=`
 * (identity confidence in the canonical MetricValue form), the display name as untrusted `text`,
 * the properties window, and the identity row's own provenance. RESOLVED names give
 * IDENTITY_RESOLVED items, other names IDENTITY_CANDIDATE items and an IDENTITY_NOT_RESOLVED gap.
 *
 * Priority and truncation (rule `evidence-priority-v1`):
 *
 *   1. Candidates are ordered by category: IDENTITY_RESOLVED, IDENTITY_CANDIDATE, METRIC,
 *      GRAPH_PATH, COMMUNITY, COAUTHOR_EDGE, GRAPH_RECORD, PUBLICATION_SUPPORT, then
 *      SEMANTIC_CONTEXT. Inside a category: identity in name then candidate order; graph items in
 *      agent order (metrics, paths, communities) and each agent's first-cited order; semantic items
 *      in context order (S1, S2, ...).
 *   1. Duplicates by evidence ID are removed, keeping the first (`duplicatesRemoved` counts them).
 *   1. In that order an item is kept unless the bundle already holds the plan's `maxEvidenceItems`
 *      items (ITEM_BOUND), or it is semantic and `evidence.max-semantic-items` are kept
 *      (SEMANTIC_ITEM_BOUND), or its token cost would take the bundle above
 *      `evidence.max-bundle-tokens` (TOKEN_BUDGET). A skipped item is recorded and the scan
 *      continues, so a smaller later item may still fit. Items are never cut (that would break
 *      their evidence IDs).
 *   1. Token cost of an item: UTF-8 bytes of its core JSON divided by `evidence.bytes-per-token`,
 *      rounded up.
 *
 * Bundle: `bundleId` is core `EvidenceBundleId.of(queryId, kept IDs)`, `truncated` is true when any
 * item was left out, and its provenance is SCHOLARCHAIN, the query ID, the run and snapshot of the
 * first kept item, producer [[EvidenceBuilderAgent.Producer]], this policy, and every distinct run
 * of the kept items (several runs are also a MIXED_SOURCE_RUNS gap). The bundle is validated by
 * core before it is returned.
 */
final class EvidenceBuilderAgent(settings: EvidenceSettings, bounds: RuntimeBounds) {
  import EvidenceBuilderAgent.*

  def build(
      ep: ExecutionPlan,
      resolution: ResolutionReport,
      graph: GraphRuns,
      semantic: Option[SemanticOutcome]
  ): EvidenceOutcome =
    accept(ep, resolution) match {
      case Left(reasons) =>
        EvidenceOutcome.Refused(
          Option(ep).flatMap(e => Option(e.plan)).map(_.queryId).getOrElse(""),
          reasons
        )
      case Right(plan) => assemble(ep, plan, resolution, graph, semantic)
    }

  private def accept(ep: ExecutionPlan, r: ResolutionReport): Either[Vector[String], QueryPlan] =
    if (ep == null || ep.plan == null) Left(Vector(PlanInvalid))
    else {
      val plan = ep.plan
      val invalid = Wire.validate(plan).isLeft
      val reasons = Vector(
        invalid -> PlanInvalid,
        (!invalid && QueryPlan.checkBounds(plan, bounds).nonEmpty) -> PlanOverBounds,
        (!invalid && PlanAllowlist.verify(ep).nonEmpty) -> PlanNotAllowlisted,
        (!invalid && (r == null || r.names == null ||
          r.names.map(_.requestedName) != plan.researcherNames)) -> ResolutionMismatch
      ).collect { case (true, c) => c }
      if (reasons.nonEmpty) Left(reasons) else Right(plan)
    }

  private def assemble(
      ep: ExecutionPlan,
      plan: QueryPlan,
      resolution: ResolutionReport,
      graph: GraphRuns,
      semantic: Option[SemanticOutcome]
  ): EvidenceOutcome = {
    val gaps = mutable.ArrayBuffer.empty[StageGap]
    def gap(stage: String, code: String, op: String, subject: Option[String], detail: String) =
      gaps += StageGap(stage, MissingEvidence(code, op, subject, None, detail))
    val stages = mutable.ArrayBuffer.empty[String]

    // identity
    val identityItems = mutable.ArrayBuffer.empty[DeterministicEvidence]
    val identities = resolution.names.map { n =>
      val resolved = n.status == ResolutionStatus.Resolved
      if (!resolved)
        gap(
          ResolverStage,
          EvidenceGapCode.IdentityNotResolved,
          "resolve",
          None,
          s"${n.status.wire} (${n.reasons.mkString(",")}): ${n.requestedName}"
        )
      val cands = n.candidates.map { c =>
        val isTheResolved = resolved && n.researcherId.contains(c.researcherId)
        val built = identityItem(c).flatMap(i =>
          DeterministicEvidence.identity(i, isTheResolved, resolution.policyVersion)
        )
        val evidenceId = built match {
          case Right(d) =>
            identityItems += d
            Some(d.evidenceId)
          case Left(e) =>
            gap(
              ResolverStage,
              EvidenceGapCode.IdentityEvidenceInvalid,
              "identity",
              Some(c.researcherId),
              e
            )
            None
        }
        IdentityCandidateFact(
          c.researcherId,
          c.identity.displayName,
          c.identity.identityConfidence,
          Option(c.identity.resolutionStatus).map(_.wire).getOrElse(""),
          c.identity.identityPolicyVersion,
          c.identity.identitySchemaVersion,
          c.blockers,
          evidenceId
        )
      }
      IdentityFact(n.requestedName, n.status, n.researcherId, cands, n.truncated, n.reasons)
    }
    if (resolution.names.nonEmpty) stages += resolution.policyVersion

    // graph
    val graphItems = mutable.ArrayBuffer.empty[DeterministicEvidence]
    def takeGraph[R](
        kind: GraphAgentKind,
        outcome: Option[GraphAgentOutcome[R]]
    ): Unit = {
      val needed = GraphStepRouting.stepsOf(ep, kind).nonEmpty
      outcome match {
        case None =>
          if (needed)
            gap(kind.wire, EvidenceGapCode.StageNotRun, kind.wire, None, "the plan needs it")
        case Some(GraphAgentOutcome.Refused(_, v, reasons)) =>
          stages += v
          gap(v, EvidenceGapCode.StageRefused, kind.wire, None, reasons.mkString(","))
        case Some(GraphAgentOutcome.Completed(run)) if run.queryId != plan.queryId =>
          gap(
            run.agentVersion,
            EvidenceGapCode.RunQueryMismatch,
            kind.wire,
            None,
            s"run for query '${run.queryId}'"
          )
        case Some(GraphAgentOutcome.Completed(run)) =>
          stages += run.agentVersion
          run.missing.foreach(m => gaps += StageGap(run.agentVersion, m))
          run.evidence.foreach { item =>
            DeterministicEvidence.fromGraph(item, run.agentVersion) match {
              case Right(d) => graphItems += d
              case Left(e) =>
                val code =
                  if (item != null && item.evidenceType == EvidenceType.TextChunk)
                    EvidenceGapCode.EvidenceMisplaced
                  else EvidenceGapCode.EvidenceInvalid
                gap(
                  run.agentVersion,
                  code,
                  kind.wire,
                  Option(item).map(_.targetId),
                  s"${Option(item).map(_.evidenceId).getOrElse("")}: $e"
                )
            }
          }
      }
    }
    takeGraph(GraphAgentKind.Metrics, graph.metrics)
    takeGraph(GraphAgentKind.Paths, graph.paths)
    takeGraph(GraphAgentKind.Communities, graph.communities)

    // semantic
    val vectorNeeded = ep.steps.exists(_.step match {
      case PlanStep.VectorSearch(_) => true
      case _                        => false
    })
    val semanticItems: Vector[SemanticEvidence] = semantic match {
      case None =>
        if (vectorNeeded)
          gap(SemanticStage, EvidenceGapCode.StageNotRun, SemanticStage, None, "the plan needs it")
        Vector.empty
      case Some(SemanticOutcome.Refused(_, v, reasons)) =>
        stages += v
        gap(v, EvidenceGapCode.StageRefused, SemanticStage, None, reasons.mkString(","))
        Vector.empty
      case Some(SemanticOutcome.Completed(run)) if run.queryId != plan.queryId =>
        gap(
          run.agentVersion,
          EvidenceGapCode.RunQueryMismatch,
          SemanticStage,
          None,
          s"run for query '${run.queryId}'"
        )
        Vector.empty
      case Some(SemanticOutcome.Completed(run)) =>
        stages += run.agentVersion
        run.missing.foreach(m => gaps += StageGap(run.agentVersion, m))
        run.evidence
    }

    // priority, dedupe, bounds
    val deterministicOrdered =
      (identityItems.toVector ++ graphItems.toVector).zipWithIndex
        .sortBy { case (d, i) => (d.category.priority, i) }
        .map(_._1)
    val seen = mutable.Set.empty[String]
    var duplicates = 0
    def fresh(id: String): Boolean =
      if (seen.add(id)) true
      else { duplicates += 1; false }
    val detCandidates = deterministicOrdered.filter(d => fresh(d.evidenceId))
    val semCandidates = semanticItems.filter(s => fresh(s.evidenceId))

    val maxItems = plan.limits.maxEvidenceItems
    val truncations = mutable.ArrayBuffer.empty[TruncationRecord]
    var count = 0
    var tokens = 0
    var semanticCount = 0
    def admit(item: EvidenceItem, category: String, semanticItem: Boolean): Boolean = {
      val cost = tokenCost(item, settings.bytesPerToken)
      val reason =
        if (count >= maxItems) Some(TruncationReason.ItemBound)
        else if (semanticItem && semanticCount >= settings.maxSemanticItems)
          Some(TruncationReason.SemanticItemBound)
        else if (tokens.toLong + cost > settings.maxBundleTokens.toLong)
          Some(TruncationReason.TokenBudget)
        else None
      reason match {
        case Some(r) =>
          truncations += TruncationRecord(item.evidenceId, category, r, cost)
          false
        case None =>
          count += 1
          tokens += cost
          if (semanticItem) semanticCount += 1
          true
      }
    }
    val keptDet = detCandidates.filter(d => admit(d.item, d.category.wire, semanticItem = false))
    val keptSem =
      semCandidates.filter(s =>
        admit(s.item, EvidenceCategory.SemanticContextWire, semanticItem = true)
      )

    val items = keptDet.map(_.item) ++ keptSem.map(_.item)
    if (items.isEmpty)
      EvidenceOutcome.Empty(plan.queryId, identities, gaps.toVector, truncations.toVector)
    else {
      val runs = items.map(_.provenance.runId).distinct
      val detRuns = keptDet.map(_.item.provenance.runId).distinct
      if (detRuns.size > 1)
        gap(
          Version,
          EvidenceGapCode.MixedSourceRuns,
          "bundle",
          None,
          s"deterministic evidence comes from ${detRuns.size} runs: ${detRuns.mkString(",")}"
        )
      val first = items.head.provenance
      val provenance = Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        plan.queryId,
        first.snapshot,
        first.runId,
        Producer,
        Some(Version),
        runs
      )
      val ids = items.map(_.evidenceId)
      val bundle = EvidenceBundleId.of(plan.queryId, ids).flatMap { bid =>
        Wire
          .validate(
            EvidenceBundle(
              SchemaVersions.EvidenceBundle.current,
              bid,
              plan.queryId,
              items,
              truncations.nonEmpty,
              provenance
            )
          )
          .left
          .map(_.map(e => s"${e.path}: ${e.message}").mkString("; "))
      }
      bundle match {
        case Left(e) => EvidenceOutcome.Refused(plan.queryId, Vector(s"$BundleInvalid: $e"))
        case Right(b) =>
          EvidenceOutcome.Assembled(
            AssembledEvidence(
              Version,
              plan.queryId,
              b,
              identities,
              keptDet,
              keptSem,
              truncations.toVector,
              gaps.toVector.distinct,
              duplicates,
              BudgetUsage(
                maxItems,
                count,
                settings.maxSemanticItems,
                semanticCount,
                settings.maxBundleTokens,
                tokens
              ),
              (stages.toVector :+ Version).distinct
            )
          )
      }
    }
  }
}

object EvidenceBuilderAgent {
  val Version = "evidence-assembly-v1"
  val PriorityRule = "evidence-priority-v1"
  val IdentityRule = "identity-evidence-v1"
  val Producer = "rag.evidence-builder"

  val ResolverStage = "researcher-resolution"
  val SemanticStage = "semantic-context"

  val PlanInvalid = "EVIDENCE_PLAN_INVALID"
  val PlanOverBounds = "EVIDENCE_PLAN_OVER_BOUNDS"
  val PlanNotAllowlisted = "EVIDENCE_PLAN_NOT_ALLOWLISTED"
  val ResolutionMismatch = "EVIDENCE_RESOLUTION_MISMATCH"
  val BundleInvalid = "EVIDENCE_BUNDLE_INVALID"

  /** Token cost of one item: UTF-8 bytes of its core JSON over `bytesPerToken`, rounded up. */
  def tokenCost(item: EvidenceItem, bytesPerToken: Int): Int = {
    val bytes = Wire.encode(item).getBytes(StandardCharsets.UTF_8).length
    val per = math.max(1, bytesPerToken)
    (bytes + per - 1) / per
  }

  /** The identity evidence of one candidate (rule `identity-evidence-v1`). */
  def identityItem(c: ResolverCandidate): Either[String, EvidenceItem] = {
    val i = c.identity
    for {
      confidence <- MetricValue.ofDouble(i.identityConfidence)
      window <- TimeWindow.parse(i.propertiesWindow)
      text = i.displayName
      textHash = Sha256.contentHash(text)
      uri = GraphEvidence.uri(
        "graph",
        Vector(NodeLabel),
        Vector(
          "nameKey" -> i.nameKey,
          "identityConfidence" -> confidence,
          "identityResolutionStatus" -> Option(i.resolutionStatus).map(_.wire).getOrElse(""),
          "identityPolicyVersion" -> i.identityPolicyVersion,
          "identitySchemaVersion" -> i.identitySchemaVersion,
          "propertiesWindow" -> i.propertiesWindow,
          "mentionCount" -> i.mentionCount.toString
        )
      )
      id <- EvidenceId.of(
        EvidenceType.SourceRecord,
        i.researcherId,
        None,
        uri,
        None,
        None,
        None,
        None,
        Some(window),
        None,
        None,
        Some(textHash),
        i.provenance
      )
    } yield EvidenceItem(
      SchemaVersions.EvidenceItem.current,
      id,
      EvidenceType.SourceRecord,
      i.researcherId,
      None,
      uri,
      None,
      None,
      None,
      None,
      Some(window),
      None,
      None,
      0.0,
      Some(text),
      Some(textHash),
      i.provenance
    )
  }

  private val NodeLabel = "RESEARCHER"
}
