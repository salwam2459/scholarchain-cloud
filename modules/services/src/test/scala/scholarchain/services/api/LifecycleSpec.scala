package scholarchain.services.api

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.explain.ExplainResponse

/**
 * Required test "full query-to-evidence lifecycle with fakes": the real rag
 * `CollaborationAnswerPipeline` (deterministic fake models, in-memory storage ports, bounded
 * fixtures) behind the HTTP API, from POST /v1/query to the cited evidence and the audit.
 */
class LifecycleSpec extends AnyFunSuite {

  private val body = s"""{"question": ${ujson.write(LifecycleFixtures.Question)}}"""

  /** The evidence-backed answer and its cited evidence, checked through the API. */
  private def checkAnswer(api: TestApi, q: QueryResponse): Unit = {
    assert(q.status == QueryResponse.Answered, q)
    assert(q.audit == AuditState(stored = true, failureCode = None))
    val answer = q.answer.get
    assert(Wire.validate(answer).isRight)
    assert(answer.overallStatus == VerificationStatus.Verified, answer)
    val verified = answer.claims.filter(_.verificationStatus == VerificationStatus.Verified)
    assert(verified.nonEmpty)
    assert(verified.exists(_.text.contains("DISTINCT_COAUTHOR_COUNT 4")), verified.map(_.text))
    val cited = verified.flatMap(_.evidenceIds).distinct
    assert(cited.nonEmpty)

    // every cited evidence ID resolves through the Evidence API to stored, provenance-bearing data
    cited.foreach { id =>
      val r = api.get(s"/v1/evidence/$id")
      assert(r.status == 200, r.body)
      val e = upickle.default.read[EvidenceResponse](r.body)
      assert(e.evidenceId == id)
      assert(e.citedIn.contains(CitationView(q.queryId, answer.evidenceBundleId)))
      assert(e.provenance.runId == LifecycleFixtures.RunIdValue)
      assert(e.sourceUri.nonEmpty && e.sourceRecord.sourceRecordId.nonEmpty)
    }
    val metric = cited
      .map(id => upickle.default.read[EvidenceResponse](api.get(s"/v1/evidence/$id").body))
      .find(_.metric.contains("DISTINCT_COAUTHOR_COUNT"))
      .get
    assert(metric.value.contains("4") && metric.targetId == LifecycleFixtures.Hub)
    assert(metric.window.contains(LifecycleFixtures.TW))

    // the audit explains the same query: plan, stages, versions, the bundle's evidence and scores
    val x = api.get(s"/v1/explain/${q.queryId}")
    assert(x.status == 200, x.body)
    val e = upickle.default.read[ExplainResponse](x.body)
    assert(e.queryId == q.queryId && e.sessionId == q.sessionId)
    assert(e.plan.exists(_.question == LifecycleFixtures.Question))
    assert(e.plan.exists(_.researcherNames == Vector("Hub Researcher")))
    assert(e.stagesExecuted.map(_.stage).contains("query-planner"))
    assert(e.stagesExecuted.map(_.stage).contains("claim-verification"))
    assert(e.evidenceBundleId.contains(answer.evidenceBundleId))
    assert(cited.forall(e.citedEvidenceIds.contains))
    assert(e.scoresAvailable && e.scores.map(_.evidenceId) == e.evidenceIds)
    assert(e.verification.overallStatus.contains("VERIFIED") && !e.verification.abstained)
    assert(e.answerSha256.contains(Sha256.contentHash(Wire.encode(answer))))
    assert(e.promptVersions.nonEmpty == e.modelVersions.nonEmpty)
  }

  test("full query-to-evidence lifecycle with fakes: synchronous query, evidence, explain") {
    withApi(realPipeline = true) { api =>
      val r = api.post(body)
      assert(r.status == 200, r.body)
      checkAnswer(api, upickle.default.read[QueryResponse](r.body))
      // the graph the answer came from is explorable: the hub's coauthors are its neighbors
      val n = upickle.default.read[NeighborsResponse](
        api.get(s"/v1/graph/nodes/${LifecycleFixtures.Hub}/neighbors").body
      )
      assert(n.items.map(_.neighborId).toSet == LifecycleFixtures.Coauthors.toSet)
    }
  }

  test("full query-to-evidence lifecycle with fakes: asynchronous query, job, result, evidence") {
    withApi(realPipeline = true) { api =>
      val ref = upickle.default.read[JobReference](
        api.post(body.dropRight(1) + """, "mode": "ASYNC"}""").body
      )
      val done = api.awaitTerminal(ref.jobId)
      assert(done("state").str == "SUCCEEDED", done)
      assert(done("stagesCompleted").arr.map(_.str).contains("answer-synthesis"))
      val result = api.get(s"/v1/jobs/${ref.jobId}/result")
      assert(result.status == 200, result.body)
      val q = upickle.default.read[QueryResponse](result.body)
      assert(q.mode == "ASYNC")
      checkAnswer(api, q)
    }
  }
}
