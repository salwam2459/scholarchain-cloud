package scholarchain.rag.planner

import scholarchain.core.{QueryIntent, QueryPlan, SchemaVersions, ValidationError, Wire}
import scholarchain.rag.agents.PlannerSettings
import scholarchain.rag.llm.{
  AttemptRecord,
  LlmCallMetadata,
  LlmPort,
  PromptTemplate,
  StrictJson,
  StructuredCall
}

/** Where an accepted plan's proposal came from. */
sealed abstract class PlanSource(val wire: String)

object PlanSource {

  /** The model's proposal, schema-valid and policy-checked. */
  case object Model extends PlanSource("MODEL")

  /** The deterministic rules, after the model gave no valid proposal within the retry bound. */
  case object DeterministicFallback extends PlanSource("DETERMINISTIC_FALLBACK")
}

/**
 * The audit record of one planning run. It holds versions, hashes, codes, and token counts; never
 * the model's response text and never any model reasoning.
 */
final case class PlannerAudit(
    plannerVersion: String,
    promptVersion: String,
    promptTemplateHash: String,
    requestSchemaVersion: String,
    responseSchemaVersion: String,
    rulesVersion: String,
    policyVersion: String,
    allowlistVersion: String,
    declaredModelVersion: String,
    modelAttempts: Vector[AttemptRecord],
    fallbackCodes: Vector[String],
    warnings: Vector[String]
)

/** The planner's answer: an allowlisted plan, or a refusal (the query abstains). */
sealed trait PlannerOutcome {
  def queryId: String
  def audit: PlannerAudit
}

object PlannerOutcome {
  final case class Planned(plan: ExecutionPlan, source: PlanSource, audit: PlannerAudit)
      extends PlannerOutcome {
    def queryId: String = plan.plan.queryId
  }

  /** `reasons` are closed-vocabulary codes (`QUESTION_*`, `POLICY_*`, `RULES_*`, `PLAN_*`). */
  final case class Refused(queryId: String, reasons: Vector[String], audit: PlannerAudit)
      extends PlannerOutcome
}

/**
 * QueryPlannerAgent (`query-planner-v1`): turns one user question into a typed core QueryPlan
 * (`query-plan-v2`) plus the allowlisted steps derived from it, or refuses.
 *
 *   1. The question is checked: a valid query ID, non-empty, at most `max-question-chars` code
 *      points, no control characters other than tab and line breaks.
 *   1. The model is asked for a `query-plan-proposal-v1` through [[StructuredCall]] with the
 *      versioned prompt; the question travels only inside the escaped JSON data section. A reply is
 *      accepted only when it passes the strict schema ([[PlanProposal.parse]]) and the policy
 *      ([[PlanPolicy.check]]: grounding in the question, shapes, intent requirements). Invalid
 *      replies are retried within `max-retries`; the token budget is checked before each call.
 *   1. Without a valid proposal, the deterministic rules ([[PlanRules]]) propose, and the same
 *      policy checks them. If they fail too, the planner refuses with the rules' and policy's
 *      codes.
 *   1. The plan's operations and steps come only from [[PlanAllowlist]]; limits only from
 *      configuration (a `top N` request can lower `graphLimit`, never raise it). The plan is
 *      validated with core `Wire.validate` before it is returned.
 *
 * No path from the question or the model output reaches query text: names become name keys passed
 * as typed parameters by storage, and every other step is a fixed template ID or index name.
 */
final class QueryPlannerAgent(
    settings: PlannerSettings,
    prompt: PromptTemplate,
    client: LlmPort
) {
  import QueryPlannerAgent.*

  private def audit(
      attempts: Vector[AttemptRecord],
      source: Option[PlanSource],
      fallback: Vector[String],
      warnings: Vector[String]
  ) =
    PlannerAudit(
      plannerVersion = source.fold(Version)(s => plannerVersion(s, client.modelVersion)),
      promptVersion = prompt.promptVersion,
      promptTemplateHash = prompt.templateHash,
      requestSchemaVersion = RequestSchemaVersion,
      responseSchemaVersion = PlanProposal.SchemaVersion,
      rulesVersion = PlanRules.Version,
      policyVersion = PlanPolicy.Version,
      allowlistVersion = PlanAllowlist.Version,
      declaredModelVersion = client.modelVersion,
      modelAttempts = attempts,
      fallbackCodes = fallback,
      warnings = warnings
    )

  /** The exact prompt the model receives for a question (exposed for tests and audit replay). */
  def render(question: String): String =
    prompt.render(
      Vector(
        SchemaPlaceholder -> PlanProposal.SchemaVersion,
        IntentsPlaceholder -> QueryIntent.wireTokens.mkString(", "),
        MetricsPlaceholder -> PlanProposal.RankableMetrics.map(_.wire).mkString(", ")
      ),
      StrictJson.forPrompt(requestData(question, settings))
    )

  def plan(queryId: String, question: String): PlannerOutcome = {
    val problems = questionProblems(queryId, question, settings)
    val safeId = if (isToken(queryId)) queryId else "invalid-query-id"
    if (problems.nonEmpty)
      PlannerOutcome.Refused(
        safeId,
        problems,
        audit(Vector.empty, None, Vector.empty, Vector.empty)
      )
    else {
      val result = StructuredCall.run(
        render(question),
        attempt =>
          LlmCallMetadata(
            queryId,
            Stage,
            prompt.promptVersion,
            PlanProposal.SchemaVersion,
            attempt,
            settings.maxOutputTokens,
            settings.maxResponseChars
          ),
        client,
        settings.callPolicy,
        text => PlanProposal.parse(text, settings).flatMap(PlanPolicy.check(_, question, settings))
      )
      result.value match {
        case Some(p) =>
          accept(queryId, question, p, PlanSource.Model, result.attempts, Vector.empty)
        case None =>
          val rules = PlanRules.extract(question)
          PlanPolicy.check(rules.proposal, question, settings) match {
            case Right(p) if rules.notes.isEmpty =>
              val why =
                result.attempts.lastOption.map(_.codes).getOrElse(Vector("NO_MODEL_ATTEMPT"))
              accept(queryId, question, p, PlanSource.DeterministicFallback, result.attempts, why)
            case Right(_) =>
              PlannerOutcome.Refused(
                queryId,
                rules.notes,
                audit(result.attempts, None, rules.notes, Vector.empty)
              )
            case Left(codes) =>
              val reasons = (rules.notes ++ codes).distinct
              PlannerOutcome.Refused(
                queryId,
                reasons,
                audit(result.attempts, None, reasons, Vector.empty)
              )
          }
      }
    }
  }

  private def accept(
      queryId: String,
      question: String,
      p: PlanProposal,
      source: PlanSource,
      attempts: Vector[AttemptRecord],
      fallback: Vector[String]
  ): PlannerOutcome = {
    val (limits, warnings) = PlanRules.requestedCount(question) match {
      case Some(n) if n < settings.limits.graphLimit =>
        (settings.limits.copy(graphLimit = n), Vector.empty[String])
      case Some(n) if n > settings.limits.graphLimit =>
        (settings.limits, Vector(s"PLAN_LIMIT_CLAMPED:${settings.limits.graphLimit}"))
      case _ => (settings.limits, Vector.empty[String])
    }
    val draft = QueryPlan(
      schemaVersion = SchemaVersions.QueryPlan.current,
      queryId = queryId,
      question = question,
      intents = p.intents,
      operations = Vector.empty,
      researcherNames = p.researcherNames,
      window = p.window,
      comparisonWindows = p.comparisonWindows,
      topics = p.topics,
      venues = p.venues,
      institutions = p.institutions,
      rankingMetric = p.rankingMetric,
      limits = limits,
      plannerVersion = plannerVersion(source, client.modelVersion)
    )
    val plan = draft.copy(operations = PlanAllowlist.operationsFor(draft))
    val ep = ExecutionPlan(plan, PlanAllowlist.stepsFor(plan), PlanAllowlist.Version)
    val a = audit(attempts, Some(source), fallback, warnings)
    Wire.validate(plan) match {
      case Left(errors) => PlannerOutcome.Refused(queryId, errors.map(code), a)
      case Right(_) =>
        PlanAllowlist.verify(ep) match {
          case Vector() => PlannerOutcome.Planned(ep, source, a)
          case _        => PlannerOutcome.Refused(queryId, Vector("PLAN_NOT_ALLOWLISTED"), a)
        }
    }
  }
}

object QueryPlannerAgent {
  val Version = "query-planner-v1"
  val PromptVersion = "query-planner-prompt-v1"
  val RequestSchemaVersion = "query-planner-request-v1"
  val Stage = "query-planner"

  val SchemaPlaceholder = "{{RESPONSE_SCHEMA_VERSION}}"
  val IntentsPlaceholder = "{{INTENTS}}"
  val MetricsPlaceholder = "{{METRICS}}"
  val DataPlaceholder = "{{QUESTION_DATA}}"
  val DataBegin = "<question_data>"
  val DataEnd = "</question_data>"

  private val TokenShape = "[A-Za-z0-9][A-Za-z0-9._:-]*".r.pattern
  private def isToken(s: String): Boolean =
    s != null && s.length <= 200 && TokenShape.matcher(s).matches()

  /** The `plannerVersion` recorded on a plan: planner, policy, allowlist, and source versions. */
  def plannerVersion(source: PlanSource, modelVersion: String): String = source match {
    case PlanSource.Model =>
      s"$Version+${PlanPolicy.Version}+${PlanAllowlist.Version}+model:$PromptVersion:$modelVersion"
    case PlanSource.DeterministicFallback =>
      s"$Version+${PlanPolicy.Version}+${PlanAllowlist.Version}+rules:${PlanRules.Version}"
  }

  /** The data section (schema `query-planner-request-v1`): the question and the bounds only. */
  def requestData(question: String, s: PlannerSettings): ujson.Obj =
    ujson.Obj(
      "requestSchemaVersion" -> RequestSchemaVersion,
      "question" -> question,
      "availableWindows" -> ujson.Arr.from(
        s.availableWindows.map(w => ujson.Str(PlanPolicy.windowLabel(w)))
      ),
      "bounds" -> ujson.Obj(
        "maxIntents" -> s.maxIntents,
        "maxNames" -> s.maxNames,
        "maxFilterValues" -> s.maxFilterValues,
        "maxComparisonWindows" -> s.maxComparisonWindows
      )
    )

  private def code(e: ValidationError): String = s"PLAN_INVALID:${e.code.wire}"

  /** Why a question is refused before any model call (empty when it may be planned). */
  def questionProblems(queryId: String, question: String, s: PlannerSettings): Vector[String] =
    Vector(
      !isToken(queryId) -> "QUESTION_INVALID_QUERY_ID",
      (question == null || question.trim.isEmpty) -> "QUESTION_EMPTY",
      (question != null && question.codePointCount(0, question.length) > s.maxQuestionChars) ->
        "QUESTION_TOO_LONG",
      (question != null &&
        question.exists(c => Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r')) ->
        "QUESTION_CONTROL_CHARACTERS"
    ).collect { case (true, c) => c }

  /** Loads the configured prompt and checks it is the version this planner speaks. */
  def load(s: PlannerSettings, client: LlmPort): Either[Vector[String], QueryPlannerAgent] =
    if (s.promptVersion != PromptVersion)
      Left(Vector(s"planner prompt version ${s.promptVersion} is not $PromptVersion"))
    else
      PromptTemplate
        .load(
          s.promptResource,
          s.promptVersion,
          Vector(SchemaPlaceholder, IntentsPlaceholder, MetricsPlaceholder),
          DataBegin,
          DataEnd,
          DataPlaceholder
        )
        .map(new QueryPlannerAgent(s, _, client))
}
