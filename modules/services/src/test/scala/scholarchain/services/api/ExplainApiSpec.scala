package scholarchain.services.api

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.*
import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.explain.*
import scholarchain.services.api.ops.ReadinessView
import scholarchain.storage.ports.{AuditLookupError, StorageError}

/** Feature tests of the Explain API (`GET /v1/explain/{queryId}`) over the durable audit. */
class ExplainApiSpec extends AnyFunSuite {

  private val Question = "Who are the coauthors of \"Hub Researcher\"?"

  private def error(r: http.ApiResponse, status: Int, code: String): ErrorBody = {
    assert(r.status == status, r.body)
    val e = upickle.default.read[ErrorEnvelope](r.body).error
    assert(e.code == code && e.status == status)
    assert(r.header("X-Trace-Id").contains(e.traceId))
    e
  }

  /** Every top-level field of `explain-v1`; anything else (a prompt, model text) is a leak. */
  private val Fields = Set(
    "schemaVersion",
    "queryId",
    "sessionId",
    "plan",
    "plannerRefusal",
    "stagesExecuted",
    "stageVersions",
    "promptVersions",
    "promptTemplateHashes",
    "modelVersions",
    "evidenceBundleId",
    "evidenceIds",
    "citedEvidenceIds",
    "scores",
    "scoresAvailable",
    "counters",
    "verification",
    "answerSha256",
    "recordedAt",
    "auditContentSha256",
    "provenance",
    "links"
  )

  /** Every object key anywhere in the response, lower-cased. */
  private def keys(v: ujson.Value): Set[String] = v match {
    case ujson.Obj(fs) => fs.keySet.toSet.map(_.toLowerCase) ++ fs.values.flatMap(keys)
    case ujson.Arr(xs) => xs.toSet.flatMap(keys)
    case _             => Set.empty
  }

  test("an answered query's explanation holds every audited field and its evidence scores") {
    withApi() { api =>
      val q = upickle.default.read[QueryResponse](
        api.post(s"""{"question": ${ujson.write(Question)}}""").body
      )
      val r = api.get("/v1/explain/q-1")
      assert(r.status == 200, r.body)
      val e = upickle.default.read[ExplainResponse](r.body)
      val bundle = EvidenceFixtures.bundle("q-1")
      val item = bundle.items.head
      assert(e.schemaVersion == "explain-v1" && e.queryId == "q-1" && e.sessionId == "s-1")
      assert(e.plan.contains(AuditFixtures.plan("q-1", Question)))
      assert(e.plannerRefusal.isEmpty)
      assert(e.stagesExecuted == FakeWorkflow.Stages.map(StageLatency(_, 5L)))
      assert(e.stageVersions == AuditFixtures.StageVersions)
      assert(e.promptVersions == AuditFixtures.PromptVersions)
      assert(e.promptTemplateHashes == AuditFixtures.PromptHashes)
      assert(e.modelVersions == AuditFixtures.ModelVersions)
      assert(e.evidenceBundleId.contains(q.answer.get.evidenceBundleId))
      assert(e.evidenceIds == Vector(item.evidenceId))
      assert(e.citedEvidenceIds == Vector(item.evidenceId))
      assert(e.scores == Vector(EvidenceScoreView(item.evidenceId, "METRIC", 1.0)))
      assert(e.scoresAvailable)
      assert(e.counters == CountersView(42L, AuditFixtures.Tokens, 1, 1, 1))
      assert(
        e.verification == VerificationView(
          Some("VERIFIED"),
          Vector(
            ClaimVerificationAudit(
              "c1",
              VerificationStatus.Verified,
              Vector("METRIC_MATCH"),
              Sha256.contentHash(AuditFixtures.ClaimText)
            )
          ),
          abstained = false,
          Vector.empty
        )
      )
      assert(e.answerSha256.contains(Sha256.contentHash(Wire.encode(q.answer.get))))
      assert(e.recordedAt.nonEmpty && Sha256.isContentHash(e.auditContentSha256))
      assert(
        e.provenance.sourceDataset == SourceType.ScholarChain && e.provenance.sourceRecordId == "q-1"
      )
      assert(e.links == ExplainLinks("/v1/explain/q-1"))

      // only structured audit fields: no answer or claim text, prompt, model output, reasoning, key
      val j = ujson.read(r.body)
      assert(j.obj.keySet.toSet == Fields)
      val allKeys = keys(j)
      for (
        k <- Vector(
          "reasoning",
          "thought",
          "chainofthought",
          "prompt",
          "rawoutput",
          "output",
          "completion",
          "text",
          "summary"
        )
      )
        assert(!allKeys.contains(k), s"field '$k' must not appear")
      for (
        s <- Vector(
          AuditFixtures.ClaimText,
          FakeWorkflow.StoredSummary,
          TestKey,
          KeyEnvVar,
          "IGNORE"
        )
      )
        assert(!r.body.contains(s), s"body leaks '$s'")
      assert(api.auditLookup.calls.get == 1)
    }
  }

  test("an abstained query's explanation has its plan, no bundle, and the abstention") {
    withApi() { api =>
      api.workflow.behavior = FakeWorkflow.Abstain
      assert(api.post(s"""{"question": ${ujson.write(Question)}}""").status == 200)
      val e = upickle.default.read[ExplainResponse](api.get("/v1/explain/q-1").body)
      assert(e.plan.isDefined && e.evidenceBundleId.isEmpty && e.evidenceIds.isEmpty)
      assert(e.scores.isEmpty && e.scoresAvailable)
      assert(
        e.verification == VerificationView(
          None,
          Vector.empty,
          abstained = true,
          Vector("EVIDENCE_EMPTY")
        )
      )
      assert(e.counters == CountersView(12L, AuditFixtures.Tokens.take(1), 0, 0, 0))
      assert(e.answerSha256.isEmpty)
    }
  }

  test(
    "an audit whose bundle is not stored has scoresAvailable false; a mismatched bundle is 502"
  ) {
    withApi() { api =>
      val b = EvidenceFixtures.bundle("q-orphan")
      val a = EvidenceFixtures.answer(b, "summary")
      assert(api.audits.record(AuditFixtures.answered("s-x", Question, b, a)).isRight)
      val e = upickle.default.read[ExplainResponse](api.get("/v1/explain/q-orphan").body)
      assert(!e.scoresAvailable && e.scores.isEmpty && e.evidenceIds.size == 1)

      // a stored bundle whose items are not the audited ones (another item, same query and ID)
      val other = EvidenceFixtures.metricItem("5")
      api.storedBundles.substitute = Some(b.copy(items = Vector(other)))
      error(api.get("/v1/explain/q-orphan"), 502, "DOWNSTREAM_FAILURE")
      // a bundle of another query
      api.storedBundles.substitute = Some(EvidenceFixtures.bundle("q-other"))
      error(api.get("/v1/explain/q-orphan"), 502, "DOWNSTREAM_FAILURE")
      api.storedBundles.substitute = Some(b)
      assert(api.get("/v1/explain/q-orphan").status == 200)
    }
  }

  test("an unknown query is 404 QUERY_NOT_FOUND; a malformed one is 404 without a lookup") {
    withApi() { api =>
      error(api.get("/v1/explain/q-404"), 404, "QUERY_NOT_FOUND")
      assert(api.auditLookup.calls.get == 1)
      for (bad <- Vector("bad%20id", "-x", "q" * 129))
        error(api.get(s"/v1/explain/$bad"), 404, "QUERY_NOT_FOUND")
      assert(api.auditLookup.calls.get == 1)
      api.auditLookup.failWith = Some(AuditLookupError.InvalidQueryId("not a token"))
      error(api.get("/v1/explain/q-5"), 404, "QUERY_NOT_FOUND")
      error(api.get("/v1/explain/q-5?verbose=1"), 400, "INVALID_REQUEST")
    }
  }

  test("explain needs the API key") {
    withApi() { api =>
      assert(api.post(s"""{"question": ${ujson.write(Question)}}""").status == 200)
      val r = api.get("/v1/explain/q-1", auth = false)
      error(r, 401, "UNAUTHORIZED")
      assert(api.auditLookup.calls.get == 0)
      error(
        api.get("/v1/explain/q-1", Seq("X-Api-Key" -> "wrong-key"), auth = false),
        401,
        "UNAUTHORIZED"
      )
    }
  }

  test("a query ID with audits in two sessions is 409 QUERY_AMBIGUOUS without the session IDs") {
    withApi() { api =>
      api.auditLookup.failWith = Some(AuditLookupError.AmbiguousQuery("q-7", Vector("s-a", "s-b")))
      val r = api.get("/v1/explain/q-7")
      error(r, 409, "QUERY_AMBIGUOUS")
      assert(!r.body.contains("s-a") && !r.body.contains("s-b"))
    }
  }

  test("audit store failures are 503 or 502 without store messages") {
    withApi() { api =>
      api.auditLookup.failWith =
        Some(AuditLookupError.Store(StorageError.Transient("Query", "throttled on prod-audit")))
      val r = api.get("/v1/explain/q-1")
      error(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(r.body.contains("query-audit-lookup") && !r.body.contains("prod-audit"))
      api.auditLookup.failWith =
        Some(AuditLookupError.Store(StorageError.Malformed("GetItem", "content hash differs")))
      error(api.get("/v1/explain/q-1"), 502, "DOWNSTREAM_FAILURE")
    }
  }

  test("the audit lookup is a readiness probe: its failure makes readyz 503") {
    withApi() { api =>
      assert(api.get("/readyz", auth = false).status == 200)
      api.auditLookup.failWith =
        Some(AuditLookupError.Store(StorageError.Transient("Query", "throttled")))
      val r = api.get("/readyz", auth = false)
      assert(r.status == 503)
      val v = upickle.default.read[ReadinessView](r.body)
      assert(
        v.checks.filter(_.status == "DOWN").map(c => c.name -> c.reason) ==
          Vector("query-audit-lookup" -> Some("UNAVAILABLE"))
      )
      assert(api.get("/healthz", auth = false).status == 200)
    }
  }

  test("explain traffic is metered under its route template and its own dependency") {
    withApi("scholarchain.api.metrics.enabled = true") { api =>
      assert(api.post(s"""{"question": ${ujson.write(Question)}}""").status == 200)
      assert(api.get("/v1/explain/q-1").status == 200)
      val m = api.get("/metrics").body
      assert(
        m.contains(
          """scholarchain_http_requests_total{method="GET",route="/v1/explain/{queryId}",status="2xx"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_downstream_calls_total{dependency="query-audit-lookup",outcome="success"} 1"""
        )
      )
      assert(
        m.contains(
          """scholarchain_downstream_calls_total{dependency="evidence-bundle-store",outcome="success"} 1"""
        )
      )
    }
  }
}
