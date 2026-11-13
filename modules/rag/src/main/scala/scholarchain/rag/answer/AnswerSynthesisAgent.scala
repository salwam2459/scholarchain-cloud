package scholarchain.rag.answer

import scholarchain.core.{
  CollaborationMetric,
  EvidenceType,
  MetricValue,
  QueryIntent,
  QueryPlan,
  TimeWindow
}
import scholarchain.rag.agents.SynthesisSettings
import scholarchain.rag.evidence.*
import scholarchain.rag.llm.{
  AttemptRecord,
  LlmCallMetadata,
  LlmPort,
  PromptTemplate,
  StrictJson,
  StructuredCall
}
import scholarchain.rag.planner.{ExecutionPlan, PlanPolicy}
import scholarchain.rag.resolver.ResolutionStatus

/**
 * The audit record of one synthesis run: versions, hashes, attempt records (hashes, codes, token
 * counts), never the response text and never any model reasoning.
 */
final case class SynthesisAudit(
    agentVersion: String,
    promptVersion: String,
    promptTemplateHash: String,
    requestSchemaVersion: String,
    responseSchemaVersion: String,
    abstentionRule: String,
    declaredModelVersion: String,
    modelCalled: Boolean,
    attempts: Vector[AttemptRecord]
)

/** The synthesis stage's outcome. */
sealed trait SynthesisOutcome {
  def queryId: String
  def audit: SynthesisAudit
}

object SynthesisOutcome {

  /**
   * A schema-valid draft to verify: the model's (`source` MODEL, `abstentionReasons` empty) or the
   * deterministic abstention answer (`source` DETERMINISTIC_ABSTENTION, no model call).
   */
  final case class Drafted(
      queryId: String,
      draft: AnswerDraft,
      source: DraftSource,
      abstentionReasons: Vector[String],
      audit: SynthesisAudit
  ) extends SynthesisOutcome

  /** The model gave no valid draft within the retry bound (or the prompt was over budget). */
  final case class NoDraft(queryId: String, reasons: Vector[String], audit: SynthesisAudit)
      extends SynthesisOutcome

  /** There is no evidence bundle (the builder refused, or kept nothing): the answer abstains. */
  final case class NoBundle(
      queryId: String,
      reasons: Vector[String],
      identities: Vector[IdentityFact],
      gaps: Vector[StageGap],
      audit: SynthesisAudit
  ) extends SynthesisOutcome
}

/** The closed vocabulary of abstention reasons (`answer-abstention-v1`). */
object AbstentionReason {
  val Version = "answer-abstention-v1"

  val PlanRefused = "PLAN_REFUSED"
  val EvidenceRefused = "EVIDENCE_REFUSED"
  val EvidenceEmpty = "EVIDENCE_EMPTY"
  val IdentityAmbiguous = "IDENTITY_AMBIGUOUS"
  val IdentityUnresolved = "IDENTITY_UNRESOLVED"
  val InsufficientGraphEvidence = "INSUFFICIENT_GRAPH_EVIDENCE"
  val InsufficientEvidence = "INSUFFICIENT_EVIDENCE"
  val ModelNoValidDraft = "MODEL_NO_VALID_DRAFT"
  val NoGroundedClaim = "NO_GROUNDED_CLAIM"

  val all: Vector[String] = Vector(
    PlanRefused,
    EvidenceRefused,
    EvidenceEmpty,
    IdentityAmbiguous,
    IdentityUnresolved,
    InsufficientGraphEvidence,
    InsufficientEvidence,
    ModelNoValidDraft,
    NoGroundedClaim
  )

  /** The fixed sentence the answer shows for each reason. */
  def describe(r: String): String = r match {
    case PlanRefused     => "the question could not be turned into an allowlisted query plan"
    case EvidenceRefused => "the evidence stage refused the plan"
    case EvidenceEmpty   => "no evidence was found for the question"
    case IdentityAmbiguous =>
      "a requested researcher name matches more than one identity; the candidates are listed and none was chosen"
    case IdentityUnresolved =>
      "a requested researcher name could not be resolved to one clean identity"
    case InsufficientGraphEvidence =>
      "no deterministic graph evidence answers the question (retrieved text cannot stand in for it)"
    case InsufficientEvidence => "neither graph evidence nor descriptive context was found"
    case ModelNoValidDraft    => "no schema-valid answer draft was produced within the retry bound"
    case NoGroundedClaim      => "no drafted claim could be verified against the evidence"
    case _                    => "insufficient evidence"
  }
}

/**
 * AnswerSynthesisAgent (`answer-synthesis-v1`), prompt `answer-synthesis-prompt-v1`, request
 * `answer-synthesis-request-v1`, response `answer-draft-v1`.
 *
 * Abstention first (rule `answer-abstention-v1`, deterministic, no model call):
 *
 *   1. evidence REFUSED: EVIDENCE_REFUSED; EMPTY: EVIDENCE_EMPTY (no bundle;
 *      [[SynthesisOutcome.NoBundle]]);
 *   1. a requested name is AMBIGUOUS: IDENTITY_AMBIGUOUS; ABSTAINED: IDENTITY_UNRESOLVED. The draft
 *      lists every candidate identity that has identity evidence (one IDENTITY_CANDIDATE claim
 *      each) and chooses none;
 *   1. the plan has a graph intent (anything but TOPIC_FILTER, INSTITUTION_FILTER,
 *      SEMANTIC_EXPLANATION) and the bundle has no deterministic item besides identities:
 *      INSUFFICIENT_GRAPH_EVIDENCE;
 *   1. otherwise, with no deterministic item besides identities and no semantic item:
 *      INSUFFICIENT_EVIDENCE.
 *
 * Otherwise the model is asked for an `answer-draft-v1` through [[StructuredCall]]: the bundle is
 * placed in the prompt's one data section as escaped JSON ([[StrictJson.forPrompt]]), deterministic
 * evidence and semantic context in separate members, every untrusted text cut to
 * `max-item-text-chars`. The reply is accepted only when [[AnswerDraftSchema.parse]] accepts it;
 * invalid replies are retried within `max-retries`, the token budget is checked before each call,
 * and a model that never gives a valid draft yields [[SynthesisOutcome.NoDraft]]. The draft is not
 * yet an answer: [[ClaimVerificationAgent]] and [[AnswerComposer]] decide what is shown.
 */
final class AnswerSynthesisAgent(
    settings: SynthesisSettings,
    prompt: PromptTemplate,
    client: LlmPort
) {
  import AnswerSynthesisAgent.*

  private def audit(called: Boolean, attempts: Vector[AttemptRecord]) =
    SynthesisAudit(
      Version,
      prompt.promptVersion,
      prompt.templateHash,
      RequestSchemaVersion,
      AnswerDraftSchema.SchemaVersion,
      AbstentionReason.Version,
      client.modelVersion,
      called,
      attempts
    )

  def modelVersion: String = client.modelVersion
  def promptVersion: String = prompt.promptVersion

  /** The exact prompt the model receives (exposed for tests and audit replay). */
  def render(ep: ExecutionPlan, evidence: AssembledEvidence): String =
    prompt.render(
      Vector(
        SchemaPlaceholder -> AnswerDraftSchema.SchemaVersion,
        AssertionsPlaceholder -> ClaimAssertion.Kinds.mkString(", "),
        MetricsPlaceholder -> CollaborationMetric.values.map(_.wire).mkString(", ")
      ),
      StrictJson.forPrompt(requestData(ep.plan, evidence, settings))
    )

  def synthesize(ep: ExecutionPlan, outcome: EvidenceOutcome): SynthesisOutcome = outcome match {
    case EvidenceOutcome.Refused(q, _) =>
      SynthesisOutcome.NoBundle(
        q,
        Vector(AbstentionReason.EvidenceRefused),
        Vector.empty,
        Vector.empty,
        audit(false, Vector.empty)
      )
    case EvidenceOutcome.Empty(q, ids, gaps, _) =>
      SynthesisOutcome.NoBundle(
        q,
        identityReasons(ids) :+ AbstentionReason.EvidenceEmpty,
        ids,
        gaps,
        audit(false, Vector.empty)
      )
    case EvidenceOutcome.Assembled(e) =>
      abstention(ep.plan, e) match {
        case reasons if reasons.nonEmpty =>
          SynthesisOutcome.Drafted(
            e.queryId,
            abstentionDraft(e),
            DraftSource.Abstention,
            reasons,
            audit(false, Vector.empty)
          )
        case _ =>
          val result = StructuredCall.run(
            render(ep, e),
            attempt =>
              LlmCallMetadata(
                e.queryId,
                Stage,
                prompt.promptVersion,
                AnswerDraftSchema.SchemaVersion,
                attempt,
                settings.maxOutputTokens,
                settings.maxResponseChars
              ),
            client,
            settings.callPolicy,
            text => AnswerDraftSchema.parse(text, settings)
          )
          result.value match {
            case Some(d) =>
              SynthesisOutcome.Drafted(
                e.queryId,
                d,
                DraftSource.Model,
                Vector.empty,
                audit(true, result.attempts)
              )
            case None =>
              SynthesisOutcome.NoDraft(
                e.queryId,
                Vector(AbstentionReason.ModelNoValidDraft) ++ result.attempts.lastOption.toVector
                  .flatMap(_.codes),
                audit(result.callsMade > 0, result.attempts)
              )
          }
      }
  }
}

object AnswerSynthesisAgent {
  val Version = "answer-synthesis-v1"
  val PromptVersion = "answer-synthesis-prompt-v1"
  val RequestSchemaVersion = "answer-synthesis-request-v1"
  val Stage = "answer-synthesis"

  val SchemaPlaceholder = "{{RESPONSE_SCHEMA_VERSION}}"
  val AssertionsPlaceholder = "{{ASSERTION_TYPES}}"
  val MetricsPlaceholder = "{{METRICS}}"
  val DataPlaceholder = "{{ANSWER_DATA}}"
  val DataBegin = "<answer_data>"
  val DataEnd = "</answer_data>"

  /** Intents answered only by descriptive context; every other intent needs graph evidence. */
  val SemanticIntents: Vector[QueryIntent] =
    Vector(QueryIntent.TopicFilter, QueryIntent.InstitutionFilter, QueryIntent.SemanticExplanation)

  private val identityCategories: Set[EvidenceCategory] =
    Set(EvidenceCategory.IdentityResolved, EvidenceCategory.IdentityCandidate)

  /** IDENTITY_AMBIGUOUS and IDENTITY_UNRESOLVED, as the names' statuses require. */
  def identityReasons(identities: Vector[IdentityFact]): Vector[String] = {
    val statuses = identities.map(_.status)
    Vector(
      statuses.contains(ResolutionStatus.Ambiguous) -> AbstentionReason.IdentityAmbiguous,
      statuses.contains(ResolutionStatus.Abstained) -> AbstentionReason.IdentityUnresolved
    ).collect { case (true, r) => r }
  }

  /** The abstention reasons for an assembled bundle (empty when the model may be asked). */
  def abstention(plan: QueryPlan, e: AssembledEvidence): Vector[String] = {
    val graphFacts = e.deterministic.exists(d => !identityCategories.contains(d.category))
    val graphIntents = plan.intents.exists(i => !SemanticIntents.contains(i))
    identityReasons(e.identities) ++ Vector(
      (graphIntents && !graphFacts) -> AbstentionReason.InsufficientGraphEvidence,
      (!graphIntents && !graphFacts && e.semantic.isEmpty) -> AbstentionReason.InsufficientEvidence
    ).collect { case (true, r) => r }
  }

  /**
   * A stored non-integral value for display: exact when it has at most two places, else rounded.
   */
  def display(value: String): String =
    MetricValue.parse(value) match {
      case Some(v) if v.scale > 2 => v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString
      case Some(v)                => v.toPlainString
      case None                   => value
    }

  /** The candidate list of every name that did not resolve (rule `answer-abstention-v1`). */
  def abstentionDraft(e: AssembledEvidence): AnswerDraft = {
    val cands = e.identities
      .filter(_.status != ResolutionStatus.Resolved)
      .flatMap(_.candidates)
      .filter(_.evidenceId.isDefined)
      .distinctBy(_.researcherId)
    AnswerDraft(cands.zipWithIndex.map { case (c, i) =>
      val confidence =
        MetricValue.ofDouble(c.identityConfidence).toOption.map(display).getOrElse("unknown")
      DraftClaim(
        s"candidate-${i + 1}",
        s"""Candidate identity (not chosen): "${c.displayName}" (${c.researcherId}), identity confidence $confidence.""",
        c.evidenceId.toVector,
        Vector(ClaimAssertion.IdentityCandidate(c.researcherId, c.displayName)),
        None
      )
    })
  }

  private def cut(text: String, max: Int): (String, Boolean) =
    if (text.codePointCount(0, text.length) <= max) (text, false)
    else (text.substring(0, text.offsetByCodePoints(0, max)), true)

  private def label(w: TimeWindow): String = PlanPolicy.windowLabel(w)

  private def opt(v: Option[String]): ujson.Value = v.fold[ujson.Value](ujson.Null)(ujson.Str(_))

  /** The data section (schema `answer-synthesis-request-v1`). */
  def requestData(plan: QueryPlan, e: AssembledEvidence, s: SynthesisSettings): ujson.Obj = {
    def text(t: Option[String]): (ujson.Value, Boolean) =
      t match {
        case None => (ujson.Null, false)
        case Some(x) =>
          val (c, truncated) = cut(x, s.maxItemTextChars)
          (ujson.Str(c), truncated)
      }
    val windows =
      if (plan.comparisonWindows.nonEmpty) plan.comparisonWindows.map(label)
      else plan.window.toVector.map(label)
    ujson.Obj(
      "requestSchemaVersion" -> RequestSchemaVersion,
      "question" -> plan.question,
      "plan" -> ujson.Obj(
        "intents" -> ujson.Arr.from(plan.intents.map(i => ujson.Str(i.wire))),
        "rankingMetric" -> opt(plan.rankingMetric.map(_.wire)),
        "windows" -> ujson.Arr.from(windows.map(ujson.Str(_))),
        "topics" -> ujson.Arr.from(plan.topics.map(ujson.Str(_))),
        "venues" -> ujson.Arr.from(plan.venues.map(ujson.Str(_))),
        "institutions" -> ujson.Arr.from(plan.institutions.map(ujson.Str(_)))
      ),
      "identities" -> ujson.Arr.from(e.identities.map { f =>
        ujson.Obj(
          "requestedName" -> f.requestedName,
          "status" -> f.status.wire,
          "researcherId" -> opt(f.researcherId),
          "candidates" -> ujson.Arr.from(f.candidates.map { c =>
            ujson.Obj(
              "researcherId" -> c.researcherId,
              "displayName" -> text(Some(c.displayName))._1,
              "identityConfidence" -> opt(MetricValue.ofDouble(c.identityConfidence).toOption),
              "evidenceId" -> opt(c.evidenceId)
            )
          })
        )
      }),
      "deterministic" -> ujson.Arr.from(e.deterministic.map { d =>
        val i = d.item
        val f = SourceUriFacts.ofItem(i)
        val (t, truncated) = text(i.text)
        ujson.Obj(
          "evidenceId" -> i.evidenceId,
          "category" -> d.category.wire,
          "evidenceType" -> i.evidenceType.wire,
          "targetId" -> i.targetId,
          "workId" -> opt(i.workId),
          "metric" -> opt(i.metric.map(_.wire)),
          "value" -> opt(i.value),
          "window" -> opt(i.window.map(label)),
          "graphPath" -> i.graphPath.fold[ujson.Value](ujson.Null)(p =>
            ujson.Arr.from(p.map(ujson.Str(_)))
          ),
          "communityLabel" -> opt(i.communityId),
          "relatedCommunityLabel" -> opt(i.relatedCommunityId),
          "source" -> f.segments.mkString("/"),
          "facts" -> ujson.Obj.from(f.params.toVector.sortBy(_._1).map { case (k, v) =>
            k -> ujson.Str(v)
          }),
          "text" -> t,
          "textTruncated" -> truncated
        )
      }),
      "semantic" -> ujson.Arr.from(e.semantic.map { x =>
        val (t, truncated) = text(x.item.text)
        ujson.Obj(
          "contextId" -> x.contextId,
          "evidenceId" -> x.evidenceId,
          "documentType" -> x.documentType,
          "subjectId" -> x.subjectId,
          "window" -> x.window,
          "text" -> t,
          "textTruncated" -> truncated
        )
      }),
      "gaps" -> ujson.Arr.from(e.gaps.map { g =>
        ujson.Obj("stage" -> g.stage, "code" -> g.missing.code, "operation" -> g.missing.operation)
      }),
      "truncated" -> e.bundle.truncated,
      "bounds" -> ujson.Obj(
        "maxClaims" -> s.maxClaims,
        "maxClaimChars" -> s.maxClaimChars,
        "maxCitationsPerClaim" -> s.maxCitationsPerClaim,
        "maxAssertionsPerClaim" -> s.maxAssertionsPerClaim
      )
    )
  }

  /** Loads the configured prompt and checks it is the version this agent speaks. */
  def load(s: SynthesisSettings, client: LlmPort): Either[Vector[String], AnswerSynthesisAgent] =
    if (s.promptVersion != PromptVersion)
      Left(Vector(s"synthesis prompt version ${s.promptVersion} is not $PromptVersion"))
    else
      PromptTemplate
        .load(
          s.promptResource,
          s.promptVersion,
          Vector(SchemaPlaceholder, AssertionsPlaceholder, MetricsPlaceholder),
          DataBegin,
          DataEnd,
          DataPlaceholder
        )
        .map(new AnswerSynthesisAgent(s, _, client))

  /** True for a deterministic item a graph claim may rest on (not an identity, not text). */
  def isGraphFact(d: DeterministicEvidence): Boolean =
    !identityCategories.contains(d.category) && d.item.evidenceType != EvidenceType.TextChunk
}
