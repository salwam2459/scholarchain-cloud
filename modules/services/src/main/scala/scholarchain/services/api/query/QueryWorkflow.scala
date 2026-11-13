package scholarchain.services.api.query

import scholarchain.core.AnswerResponse
import scholarchain.rag.pipeline.{CollaborationAnswerPipeline, PipelineResult}

/**
 * What one Graph-RAG workflow run returned, in the terms the API exposes. It carries no prompt, no
 * model output other than the verified answer, and no reasoning.
 *
 * @param answer
 *   the core AnswerResponse over the query's evidence bundle; None when the workflow abstained
 *   before a bundle existed
 * @param stagesExecuted
 *   the workflow stage names in the order they ran
 * @param auditStored
 *   whether the durable QueryAudit was stored
 * @param auditFailureCode
 *   the audit stage's closed failure code when it was not (never the store's message)
 */
final case class WorkflowOutcome(
    queryId: String,
    summary: String,
    answer: Option[AnswerResponse],
    abstained: Boolean,
    abstentionReasons: Vector[String],
    stagesExecuted: Vector[String],
    auditStored: Boolean,
    auditFailureCode: Option[String]
)

/**
 * The port the Query API runs the runtime Graph-RAG workflow through. The workflow itself
 * (planning, resolution, graph and vector retrieval, evidence, synthesis, verification, audit) is
 * the rag module's; this port only names the call.
 */
trait QueryWorkflow {
  def run(sessionId: String, queryId: String, question: String): WorkflowOutcome

  /**
   * A cheap readiness check of the workflow itself, or a closed reason code. The rag pipeline has
   * no probe of its own, so the default is ready; its stores are probed separately.
   */
  def ready(): Either[String, Unit] = Right(())
}

/** The production workflow: rag's [[CollaborationAnswerPipeline]] (`collaboration-pipeline-v2`). */
final class PipelineQueryWorkflow(pipeline: CollaborationAnswerPipeline) extends QueryWorkflow {
  def run(sessionId: String, queryId: String, question: String): WorkflowOutcome =
    PipelineQueryWorkflow.outcomeOf(pipeline.answer(sessionId, queryId, question))
}

object PipelineQueryWorkflow {

  /** The API view of a pipeline result. */
  def outcomeOf(r: PipelineResult): WorkflowOutcome =
    WorkflowOutcome(
      queryId = r.answer.queryId,
      summary = r.answer.summary,
      answer = r.response,
      abstained = r.answer.abstained,
      abstentionReasons = r.answer.abstentionReasons,
      stagesExecuted = r.audit.stageLatencyMillis.map(_.stage),
      auditStored = r.persistence.audit.stored,
      auditFailureCode = if (r.persistence.audit.stored) None else Some(r.persistence.audit.code)
    )
}
