package scholarchain.rag.planner

import scala.util.Try

import scholarchain.rag.llm.{LlmCall, LlmPort, LlmReply, LlmUsage}

/**
 * A deterministic stand-in for the planner model, for `sbt check` and the benchmark suite (human
 * scope decision: no Bedrock call). It reads the question back out of the prompt's data section and
 * answers the [[PlanRules]] proposal in the `query-plan-proposal-v1` schema, so the model path
 * (strict parsing, policy, allowlist) is exercised end to end without a network call.
 *
 * A prompt without exactly one data section gets a schema-invalid reply, which the planner rejects
 * like any malformed model output.
 */
final class FakePlannerModel(val modelVersion: String = FakePlannerModel.ModelVersion)
    extends LlmPort {

  def complete(call: LlmCall): Either[String, LlmReply] = {
    val text = FakePlannerModel.question(call.prompt) match {
      case Some(q) => ujson.write(PlanProposal.toJson(PlanRules.extract(q).proposal))
      case None    => "no data section"
    }
    Right(LlmReply(text, modelVersion, LlmUsage.Unknown))
  }
}

object FakePlannerModel {
  val ModelVersion = "fake:planner-rules-echo-v1"

  /** The `question` of the prompt's only data section. */
  def question(prompt: String): Option[String] = {
    val b = prompt.indexOf(QueryPlannerAgent.DataBegin)
    val e = prompt.indexOf(QueryPlannerAgent.DataEnd)
    val once = b >= 0 && e > b &&
      prompt.indexOf(QueryPlannerAgent.DataBegin, b + 1) < 0 &&
      prompt.indexOf(QueryPlannerAgent.DataEnd, e + 1) < 0
    if (!once) None
    else
      Try(
        ujson.read(prompt.substring(b + QueryPlannerAgent.DataBegin.length, e))("question").str
      ).toOption
  }
}
