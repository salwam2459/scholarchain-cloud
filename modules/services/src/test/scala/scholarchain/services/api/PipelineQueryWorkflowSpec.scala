package scholarchain.services.api

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.rag.answer.FinalAnswer
import scholarchain.rag.audit.{AuditPersistence, AuditWrite}
import scholarchain.rag.pipeline.PipelineResult
import scholarchain.rag.planner.{PlannerAudit, PlannerOutcome}
import scholarchain.services.api.query.PipelineQueryWorkflow

/** The API view of rag pipeline results. */
class PipelineQueryWorkflowSpec extends AnyFunSuite {

  private val plannerAudit = PlannerAudit(
    "query-planner-v1",
    "query-planner-prompt-v1",
    "sha256:" + "0" * 64,
    "req-v1",
    "resp-v1",
    "rules-v1",
    "policy-v1",
    "allow-v1",
    "fake:planner-v1",
    Vector.empty,
    Vector.empty,
    Vector.empty
  )

  private def audit(queryId: String, stages: Vector[String]): QueryAudit =
    QueryAudit(
      SchemaVersions.QueryAudit.current,
      "s-1",
      queryId,
      None,
      Vector("QUESTION_EMPTY"),
      Vector.empty,
      Vector.empty,
      None,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      4L,
      stages.map(StageLatency(_, 2L)),
      None,
      Vector.empty,
      abstained = true,
      Vector("PLAN_REFUSED"),
      None,
      EvidenceFixtures.provenance(queryId, "rag.query-audit-stage")
    )

  private def result(answer: FinalAnswer, write: AuditWrite, stages: Vector[String]) =
    PipelineResult(
      PlannerOutcome.Refused(answer.queryId, Vector("QUESTION_EMPTY"), plannerAudit),
      None,
      None,
      None,
      None,
      None,
      None,
      answer,
      audit(answer.queryId, stages),
      AuditPersistence(Vector.empty, 0, 1, write)
    )

  test("a refused plan maps to an abstention without an answer, with the stages that ran") {
    val o = PipelineQueryWorkflow.outcomeOf(
      result(
        FinalAnswer
          .WithoutBundle("q-1", "No plan.", Vector("PLAN_REFUSED"), Vector.empty, Vector.empty),
        AuditWrite.Recorded("sha256:" + "1" * 64, 10L),
        Vector("query-planner")
      )
    )
    assert(o.queryId == "q-1" && o.summary == "No plan." && o.answer.isEmpty)
    assert(o.abstained && o.abstentionReasons == Vector("PLAN_REFUSED"))
    assert(o.stagesExecuted == Vector("query-planner"))
    assert(o.auditStored && o.auditFailureCode.isEmpty)
  }

  test("an answer over a bundle keeps the core response; an unstored audit reports only its code") {
    val b = EvidenceFixtures.bundle("q-2")
    val a = EvidenceFixtures.answer(b, "Four coauthors.")
    val o = PipelineQueryWorkflow.outcomeOf(
      result(
        FinalAnswer.WithBundle(a, abstained = false, Vector.empty, Vector.empty),
        AuditWrite.StoreFailed(2, "Transient(PutItem): table prod-query-audit throttled"),
        Vector("query-planner", "evidence-builder", "claim-verification")
      )
    )
    assert(o.answer.contains(a) && !o.abstained)
    assert(o.stagesExecuted == Vector("query-planner", "evidence-builder", "claim-verification"))
    assert(!o.auditStored && o.auditFailureCode.contains("AUDIT_STORE_FAILED"))
  }
}
