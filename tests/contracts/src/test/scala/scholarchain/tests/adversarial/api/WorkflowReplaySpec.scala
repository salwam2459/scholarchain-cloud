package scholarchain.tests.adversarial.api

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.Wire
import scholarchain.services.api.jobs.EvidenceBundleAnswers
import scholarchain.services.api.query.PipelineQueryWorkflow
import scholarchain.tests.adversarial.api.ApiKit.*
import scholarchain.tests.adversarial.api.PipelineKit.*

/**
 * Phase 11 adversarial category 18 (second half): a replayed Graph-RAG workflow run (the same
 * session and query ID, for example a retried job) and a replayed keyed POST must not duplicate or
 * overwrite durable state: QuerySession items, EvidenceBundle items, or QueryAudit records (spec
 * "Conditional writes for idempotency"; rag AuditStage contract "a write never overwrites a stored
 * audit"). Runs the real rag pipeline over synthetic fixtures. Owners: rag-engineer (AuditStage),
 * storage-engineer (tables), service-engineer (API replay).
 */
class WorkflowReplaySpec extends AnyFunSuite {

  private def snapshot(s: Stores) =
    (
      s.bundleItems.map(_.toString).sorted,
      s.sessionItems.size,
      s.audits.recorded.map(Wire.encode(_))
    )

  test("R-ADV18-WF: precondition: the fixture question is answered, audited, and persisted") {
    val s = new Stores()
    val r = pipeline(s).answer("s-adv-1", "q-adv-1", Question)
    assert(!r.answer.abstained, r.answer.abstentionReasons)
    assert(r.response.isDefined)
    assert(r.persistence.audit.stored, r.persistence.audit.detail)
    assert(s.audits.recorded.size == 1)
    assert(s.bundleItems.nonEmpty && s.sessionItems.nonEmpty)
  }

  test("R-ADV18-WF: replaying a run with the same session and query ID duplicates nothing") {
    val s = new Stores()
    val p = pipeline(s)
    val first = p.answer("s-adv-1", "q-adv-1", Question)
    assert(first.persistence.audit.stored)
    val before = snapshot(s)
    val second = p.answer("s-adv-1", "q-adv-1", Question)
    val after = snapshot(s)
    assert(s.audits.recorded.size == 1, "one audit per (session, query)")
    assert(after._1.size == before._1.size, "no new EvidenceBundle items")
    assert(after._2 == before._2, "no new QuerySession items")
    assert(after == before, "the stored items and audit are byte-identical after the replay")
    assert(
      Set("UNCHANGED", "AUDIT_CONFLICT").contains(second.persistence.audit.code),
      second.persistence.audit.code
    )
  }

  test("R-ADV18-WF: a replay with another question never overwrites the first audit") {
    val s = new Stores()
    val p = pipeline(s)
    p.answer("s-adv-1", "q-adv-1", Question)
    val stored = s.audits.get("s-adv-1", "q-adv-1").toOption.flatten.get
    val other = p.answer("s-adv-1", "q-adv-1", "Who are the coauthors of \"Cora One\"?")
    val kept = s.audits.get("s-adv-1", "q-adv-1").toOption.flatten.get
    assert(!other.persistence.audit.stored, "a different audit under the same key is not stored")
    assert(kept.contentSha256 == stored.contentSha256)
    assert(kept.audit.plan.map(_.question).contains(Question))
    assert(s.audits.recorded.size == 1)
  }

  test("R-ADV18-API: a keyed SYNC replay over the real pipeline writes no second audit or bundle") {
    val s = new Stores()
    val api = new Api(
      workflowOverride = Some(new PipelineQueryWorkflow(pipeline(s))),
      storedOverride = Some(new EvidenceBundleAnswers(s.bundles)),
      auditsOverride = Some(s.audits)
    )
    try {
      val body = s"""{"question": ${ujson.write(ujson.Str(Question))}, "mode": "SYNC"}"""
      val first = api.postKeyed(body, "idem-pipe")
      assert(first.status == 200, first.body)
      assert(json(first)("status").str == "ANSWERED", first.body)
      val before = snapshot(s)
      val second = api.postKeyed(body, "idem-pipe")
      assert(second.status == 200 && second.header("Idempotent-Replayed").contains("true"))
      assert(json(second) == json(first))
      assert(snapshot(s) == before, "a replay writes nothing durable")
      assert(s.audits.recorded.size == 1)
      // the explanation of the one query is served from the one audit
      val explain = api.get(s"/v1/explain/${json(first)("queryId").str}")
      assert(explain.status == 200, explain.body)
    } finally api.close()
  }
}
