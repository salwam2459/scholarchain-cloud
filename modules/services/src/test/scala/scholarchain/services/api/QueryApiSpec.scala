package scholarchain.services.api

import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{VerificationStatus, Wire}
import scholarchain.services.api.ApiTestSupport.*
import scholarchain.storage.ports.StorageError

/** Feature tests of the Query API (`POST /v1/query`) and the Jobs API, over fakes. */
class QueryApiSpec extends AnyFunSuite {

  private val Question = """{"question": "Who are the coauthors of \"Hub Researcher\"?"}"""

  private def errorOf(r: http.ApiResponse): ErrorBody =
    upickle.default.read[ErrorEnvelope](r.body).error

  /** Every error body names the response's trace and request IDs and its own status. */
  private def assertTypedError(r: http.ApiResponse, status: Int, code: String): ErrorBody = {
    assert(r.status == status, r.body)
    val e = errorOf(r)
    assert(e.code == code)
    assert(e.status == status)
    assert(e.schemaVersion == ApiSchemas.Error)
    assert(r.header("X-Trace-Id").contains(e.traceId) && e.traceId.matches("[0-9a-f]{32}"))
    assert(r.header("X-Request-Id").contains(e.requestId))
    e
  }

  // ---- successful synchronous query

  test("a synchronous query returns 200 with the verified, evidence-backed answer") {
    withApi() { api =>
      val r = api.post(Question)
      assert(r.status == 200, r.body)
      assert(r.header("Content-Type").contains(http.ApiResponse.JsonType))
      val q = upickle.default.read[QueryResponse](r.body)
      assert(q.schemaVersion == ApiSchemas.QueryResponse)
      assert(q.queryId == "q-1" && q.jobId == "q-1" && q.sessionId == "s-1" && q.mode == "SYNC")
      assert(q.status == QueryResponse.Answered)
      assert(q.summary == FakeWorkflow.StoredSummary)
      val answer = q.answer.get
      assert(Wire.validate(answer).isRight)
      assert(answer.overallStatus == VerificationStatus.Verified)
      val bundle = api.bundles.get("q-1", answer.evidenceBundleId).toOption.flatten.get.bundle
      assert(answer.claims.flatMap(_.evidenceIds).forall(bundle.items.map(_.evidenceId).contains))
      assert(q.audit == AuditState(stored = true, failureCode = None))
      assert(q.links == JobLinks("/v1/jobs/q-1", "/v1/jobs/q-1/result"))
      assert(api.workflow.calls.get == 1)
      assert(
        api.workflow.questions.head == ((
          "s-1",
          "q-1",
          "Who are the coauthors of \"Hub Researcher\"?"
        ))
      )
    }
  }

  test("a caller's sessionId is used for the workflow run and returned") {
    withApi() { api =>
      val r = api.post(
        """{"question": "Who are the coauthors of \"Ada One\"?", "sessionId": "s-client-7"}"""
      )
      assert(r.status == 200, r.body)
      assert(json(r)("sessionId").str == "s-client-7")
      assert(api.workflow.questions.head._1 == "s-client-7")
    }
  }

  test(
    "a synchronous abstention without a bundle is 200 ABSTAINED with a null answer and reasons"
  ) {
    withApi() { api =>
      api.workflow.behavior = FakeWorkflow.Abstain
      val r = api.post(Question)
      assert(r.status == 200, r.body)
      val j = json(r)
      assert(j("status").str == "ABSTAINED")
      assert(j("answer").isNull)
      assert(j("abstentionReasons").arr.map(_.str) == Seq("EVIDENCE_EMPTY"))
    }
  }

  // ---- asynchronous query path

  test(
    "an asynchronous query: 202 job reference, job status through RUNNING to SUCCEEDED, result"
  ) {
    withApi() { api =>
      val gate = api.workflow.block()
      val r = api.post(
        s"""{"question": "Who are the coauthors of \\"Hub Researcher\\"?", "mode": "ASYNC"}"""
      )
      assert(r.status == 202, r.body)
      val ref = upickle.default.read[JobReference](r.body)
      assert(ref.schemaVersion == ApiSchemas.JobReference)
      // the reference reports the current state; a free worker may already have started the job
      assert(ref.jobId == "q-1" && ref.mode == "ASYNC" && Set("QUEUED", "RUNNING")(ref.state))
      assert(r.header("Location").contains("/v1/jobs/q-1"))
      assert(ref.links.result == "/v1/jobs/q-1/result")

      assert(api.workflow.started.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
      val running = upickle.default.read[JobStatusView](api.get("/v1/jobs/q-1").body)
      assert(running.state == "RUNNING" && running.stage == "graph-rag-workflow")
      assert(running.startedAt.isDefined && running.finishedAt.isEmpty && running.error.isEmpty)
      val early = api.get("/v1/jobs/q-1/result")
      val e = assertTypedError(early, 409, "JOB_NOT_FINISHED")
      assert(e.details == Vector(ErrorDetail("job.state", "RUNNING")) && e.jobId.contains("q-1"))

      gate.countDown()
      val done = api.awaitTerminal("q-1")
      assert(done("state").str == "SUCCEEDED")
      val status = upickle.default.read[JobStatusView](done.render())
      assert(status.stage == "completed")
      assert(status.stagesCompleted == FakeWorkflow.Stages)
      val submitted = Instant.parse(status.submittedAt)
      val started = Instant.parse(status.startedAt.get)
      val finished = Instant.parse(status.finishedAt.get)
      assert(!started.isBefore(submitted) && !finished.isBefore(started))
      assert(Instant.parse(status.deadlineAt) == submitted.plusMillis(10000))

      val readsBefore = api.store.callCount("GetItem")
      val result = api.get("/v1/jobs/q-1/result")
      assert(result.status == 200, result.body)
      val q = upickle.default.read[QueryResponse](result.body)
      assert(q.mode == "ASYNC" && q.status == "ANSWERED")
      assert(q.answer.get.summary == FakeWorkflow.StoredSummary)
      assert(
        api.store.callCount("GetItem") == readsBefore + 1,
        "the result is read from EvidenceBundle"
      )
      assert(api.workflow.calls.get == 1)
    }
  }

  test(
    "a job result whose stored item has no answer returns the workflow's answer and the audit failure"
  ) {
    withApi() { api =>
      api.workflow.persist = false
      val ref = json(
        api.post(
          """{"question": "Who are the coauthors of \"Hub Researcher\"?", "mode": "ASYNC"}"""
        )
      )
      assert(api.awaitTerminal(ref("jobId").str)("state").str == "SUCCEEDED")
      val q =
        upickle.default.read[QueryResponse](api.get(s"/v1/jobs/${ref("jobId").str}/result").body)
      assert(q.answer.get.summary == FakeWorkflow.WorkflowOnlySummary)
      assert(q.audit == AuditState(stored = false, failureCode = Some("AUDIT_STORE_FAILED")))
    }
  }

  test("a job result whose answer store is unavailable is 503 with the job ID") {
    withApi() { api =>
      val ref = json(
        api.post(
          """{"question": "Who are the coauthors of \"Hub Researcher\"?", "mode": "ASYNC"}"""
        )
      )
      assert(api.awaitTerminal(ref("jobId").str)("state").str == "SUCCEEDED")
      api.store.failReads =
        Some(StorageError.Transient("GetItem", "ThrottlingException at some-table"))
      val r = api.get(s"/v1/jobs/${ref("jobId").str}/result")
      val e = assertTypedError(r, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(e.jobId.contains(ref("jobId").str))
      assert(!r.body.contains("ThrottlingException") && !r.body.contains("some-table"))
      api.store.failReads = Some(StorageError.Permanent("GetItem", "AccessDenied"))
      assertTypedError(api.get(s"/v1/jobs/${ref("jobId").str}/result"), 502, "DOWNSTREAM_FAILURE")
    }
  }

  // ---- invalid JSON and schema violations

  test("invalid JSON is 400 INVALID_JSON with the trace ID, and the workflow is not run") {
    withApi() { api =>
      for (body <- Vector("""{"question": "x"""", "not json", "", """{"question":"a"} trailing"""))
        assertTypedError(api.post(body), 400, "INVALID_JSON")
      val badUtf8 = http.ApiRequest(
        "POST",
        "/v1/query",
        Map("content-type" -> Vector("application/json"), "x-api-key" -> Vector(TestKey)),
        Array[Byte]('{', '"', 'q', '"', ':', '"', 0xc3.toByte, 0x28, '"', '}')
      )
      assertTypedError(api.app.handle(badUtf8), 400, "INVALID_JSON")
      assert(api.workflow.calls.get == 0)
    }
  }

  test("schema violations are 400 INVALID_REQUEST listing every problem field") {
    withApi() { api =>
      val e = assertTypedError(
        api.post("""{"mode": "FAST", "extra": 1, "sessionId": "bad id!"}"""),
        400,
        "INVALID_REQUEST"
      )
      assert(e.details.map(_.field).toSet == Set("$.question", "$.mode", "$.extra", "$.sessionId"))
      assertTypedError(api.post("""["question"]"""), 400, "INVALID_REQUEST")
      assertTypedError(api.post("""{"question": 42}"""), 400, "INVALID_REQUEST")
      assertTypedError(api.post("""{"question": "   "}"""), 400, "INVALID_REQUEST")
      val long = "x" * 601
      val tooLong = assertTypedError(api.post(s"""{"question": "$long"}"""), 400, "INVALID_REQUEST")
      assert(tooLong.details.head.issue.contains("600"))
      assert(api.workflow.calls.get == 0)
    }
  }

  test("a body that is not application/json is 415; a body above max-request-bytes is 413") {
    withApi() { api =>
      assertTypedError(
        api.post(Question, Seq("Content-Type" -> "text/plain")),
        415,
        "UNSUPPORTED_MEDIA_TYPE"
      )
      assertTypedError(api.post(Question, Seq.empty), 415, "UNSUPPORTED_MEDIA_TYPE")
      val huge = s"""{"question": "${"y" * 20000}"}"""
      assertTypedError(api.post(huge), 413, "PAYLOAD_TOO_LARGE")
      assert(api.workflow.calls.get == 0)
    }
  }

  // ---- unsupported query constraints

  test("an unsupported query constraint is 422 UNSUPPORTED_CONSTRAINT and is never ignored") {
    withApi() { api =>
      val e = assertTypedError(
        api.post(
          """{"question": "Who are the coauthors of \"Ada One\"?", "constraints": {"maxPathDepth": 50, "graphLimit": 1}}"""
        ),
        422,
        "UNSUPPORTED_CONSTRAINT"
      )
      assert(
        e.details.map(_.field) == Vector("$.constraints.graphLimit", "$.constraints.maxPathDepth")
      )
      assert(e.details.forall(_.issue.contains("timeoutMillis")))
      val above = assertTypedError(
        api.post("""{"question": "q?", "constraints": {"timeoutMillis": 5001}}"""),
        422,
        "UNSUPPORTED_CONSTRAINT"
      )
      assert(
        above.details == Vector(
          ErrorDetail("$.constraints.timeoutMillis", "must be in 1..5000 for this mode")
        )
      )
      assertTypedError(
        api.post("""{"question": "q?", "constraints": {"timeoutMillis": "soon"}}"""),
        400,
        "INVALID_REQUEST"
      )
      assertTypedError(
        api.post("""{"question": "q?", "constraints": [1]}"""),
        400,
        "INVALID_REQUEST"
      )
      assert(api.workflow.calls.get == 0)
    }
  }

  test("the supported timeoutMillis constraint sets the job deadline") {
    withApi() { api =>
      val ref = upickle.default.read[JobReference](
        api
          .post("""{"question": "q?", "mode": "ASYNC", "constraints": {"timeoutMillis": 7000}}""")
          .body
      )
      assert(Instant.parse(ref.deadlineAt) == Instant.parse(ref.submittedAt).plusMillis(7000))
    }
  }

  // ---- idempotency

  test(
    "a repeated request with the same Idempotency-Key and body returns the original answer without re-running"
  ) {
    withApi() { api =>
      val h = Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "key-1")
      val first = api.post(
        """{"question": "Who are the coauthors of \"Hub Researcher\"?", "mode": "SYNC"}""",
        h
      )
      assert(first.status == 200, first.body)
      assert(first.header("Idempotent-Replayed").isEmpty)
      // same request: other whitespace, other key order, mode spelled out as the default
      val again = api.post(
        """{ "mode":"SYNC" ,  "question":"Who are the coauthors of \"Hub Researcher\"?" }""",
        h
      )
      assert(again.status == 200, again.body)
      assert(again.header("Idempotent-Replayed").contains("true"))
      assert(json(again) == json(first))
      assert(api.workflow.calls.get == 1)
      assert(api.app.jobs.size == 1, "the replay leaves no second job")
    }
  }

  test("an asynchronous replay returns the original job reference; another key starts a new job") {
    withApi() { api =>
      val gate = api.workflow.block()
      val h = Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "async-key")
      val body = """{"question": "q?", "mode": "ASYNC"}"""
      val first = api.post(body, h)
      val again = api.post(body, h)
      assert(first.status == 202 && again.status == 202)
      assert(json(again)("jobId").str == json(first)("jobId").str)
      assert(again.header("Idempotent-Replayed").contains("true"))
      val other = api.post(
        body,
        Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "async-key-2")
      )
      assert(json(other)("jobId").str != json(first)("jobId").str)
      gate.countDown()
      api.awaitTerminal(json(first)("jobId").str)
      api.awaitTerminal(json(other)("jobId").str)
      assert(api.workflow.calls.get == 2)
    }
  }

  test("an Idempotency-Key reused with a different body is 409 IDEMPOTENCY_KEY_REUSED") {
    withApi() { api =>
      val h = Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "key-2")
      assert(api.post("""{"question": "first question?"}""", h).status == 200)
      val e = assertTypedError(
        api.post("""{"question": "second question?"}""", h),
        409,
        "IDEMPOTENCY_KEY_REUSED"
      )
      assert(e.jobId.isEmpty)
      assertTypedError(
        api.post("""{"question": "first question?", "mode": "ASYNC"}""", h),
        409,
        "IDEMPOTENCY_KEY_REUSED"
      )
      assert(api.workflow.calls.get == 1)
    }
  }

  test("a malformed or repeated Idempotency-Key is 400 INVALID_HEADER") {
    withApi() { api =>
      assertTypedError(
        api.post(
          Question,
          Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "has space")
        ),
        400,
        "INVALID_HEADER"
      )
      assertTypedError(
        api.post(
          Question,
          Seq(
            "Content-Type" -> "application/json",
            "Idempotency-Key" -> "a",
            "Idempotency-Key" -> "b"
          )
        ),
        400,
        "INVALID_HEADER"
      )
      assert(api.workflow.calls.get == 0)
    }
  }

  // ---- unauthorized

  test("a request without the API key is 401 with a challenge, and nothing runs") {
    withApi() { api =>
      val r = api.post(Question, auth = false)
      val e = assertTypedError(r, 401, "UNAUTHORIZED")
      assert(e.message.contains("X-Api-Key"))
      assert(r.header("WWW-Authenticate").contains("""ApiKey header="X-Api-Key""""))
      assertTypedError(api.get("/v1/jobs/q-1", auth = false), 401, "UNAUTHORIZED")
      assertTypedError(api.get("/v1/jobs/q-1/result", auth = false), 401, "UNAUTHORIZED")
      assert(api.workflow.calls.get == 0)
    }
  }

  test("a wrong or repeated API key is 401, and neither key is echoed") {
    withApi() { api =>
      val wrong = TestKey.dropRight(1) + "1"
      val r = api.post(
        Question,
        Seq("Content-Type" -> "application/json", "X-Api-Key" -> wrong),
        auth = false
      )
      assertTypedError(r, 401, "UNAUTHORIZED")
      assert(!r.body.contains(wrong) && !r.body.contains(TestKey))
      assert(r.headers.forall { case (_, v) => !v.contains(wrong) && !v.contains(TestKey) })
      assertTypedError(
        api.post(
          Question,
          Seq("Content-Type" -> "application/json", "X-Api-Key" -> "short"),
          auth = false
        ),
        401,
        "UNAUTHORIZED"
      )
      assertTypedError(
        api.post(
          Question,
          Seq("Content-Type" -> "application/json", "X-Api-Key" -> TestKey, "X-Api-Key" -> TestKey),
          auth = false
        ),
        401,
        "UNAUTHORIZED"
      )
      assert(api.workflow.calls.get == 0)
    }
  }

  test("unknown /v1 paths need the key before they report 404, and a wrong method is 405") {
    withApi() { api =>
      assertTypedError(api.get("/v1/nothing", auth = false), 401, "UNAUTHORIZED")
      assertTypedError(api.get("/v1/nothing"), 404, "NOT_FOUND")
      val m = api.get("/v1/query")
      assertTypedError(m, 405, "METHOD_NOT_ALLOWED")
      assert(m.header("Allow").contains("POST"))
      assertTypedError(api.get("/query"), 404, "NOT_FOUND")
    }
  }

  // ---- job not found

  test("an unknown, malformed, or over-long job ID is 404 JOB_NOT_FOUND on both job routes") {
    withApi() { api =>
      for (id <- Vector("q-404", "bad%20id", "-leading", "q" * 129)) {
        assertTypedError(api.get(s"/v1/jobs/$id"), 404, "JOB_NOT_FOUND")
        assertTypedError(api.get(s"/v1/jobs/$id/result"), 404, "JOB_NOT_FOUND")
      }
    }
  }

  // ---- deadlines, failures, and capacity

  test(
    "a synchronous query past its deadline is 504 TIMEOUT with its job ID, and the job is FAILED"
  ) {
    withApi() { api =>
      val gate = api.workflow.block()
      val r = api.post("""{"question": "q?", "constraints": {"timeoutMillis": 150}}""")
      val e = assertTypedError(r, 504, "TIMEOUT")
      assert(e.jobId.contains("q-1"))
      val s = upickle.default.read[JobStatusView](api.get("/v1/jobs/q-1").body)
      assert(
        s.state == "FAILED" && s.error.map(_.code).contains("TIMEOUT") && s.finishedAt.isDefined
      )
      gate.countDown()
      Thread.sleep(100)
      // the late outcome is discarded: a terminal state never changes
      assert(upickle.default.read[JobStatusView](api.get("/v1/jobs/q-1").body).state == "FAILED")
      val res = assertTypedError(api.get("/v1/jobs/q-1/result"), 409, "JOB_FAILED")
      assert(res.details == Vector(ErrorDetail("job.error.code", "TIMEOUT")))
    }
  }

  test("an asynchronous job past its deadline becomes FAILED with TIMEOUT") {
    withApi() { api =>
      val gate = api.workflow.block()
      val ref = json(
        api.post("""{"question": "q?", "mode": "ASYNC", "constraints": {"timeoutMillis": 100}}""")
      )
      val s = api.awaitTerminal(ref("jobId").str)
      assert(s("state").str == "FAILED" && s("error")("code").str == "TIMEOUT")
      gate.countDown()
    }
  }

  test("a job waiting for a worker is QUEUED; past its deadline it never starts") {
    withApi("scholarchain.api.jobs.worker-threads = 1") { api =>
      val gate = api.workflow.block()
      assert(api.post("""{"question": "q?", "mode": "ASYNC"}""").status == 202)
      assert(api.workflow.started.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
      // a deadline far above scheduling delays under full-build load: the QUEUED reads below
      // must happen before it (a 100 ms deadline could pass first and made this case flaky)
      val queued = api.post(
        """{"question": "q?", "mode": "ASYNC", "constraints": {"timeoutMillis": 2000}}"""
      )
      assert(json(queued)("state").str == "QUEUED")
      val s = upickle.default.read[JobStatusView](api.get("/v1/jobs/q-2").body)
      assert(s.state == "QUEUED" && s.stage == "queued" && s.startedAt.isEmpty)
      val ended = api.awaitTerminal("q-2")
      assert(ended("state").str == "FAILED" && ended("error")("code").str == "TIMEOUT")
      assert(ended("stage").str == "queued" && ended("startedAt").isNull)
      gate.countDown()
      api.awaitTerminal("q-1")
      Thread.sleep(100)
      assert(api.workflow.calls.get == 1, "the expired queued job never ran")
    }
  }

  test(
    "a workflow failure is 502 DOWNSTREAM_FAILURE without the exception message, and the job is FAILED"
  ) {
    withApi() { api =>
      api.workflow.behavior = FakeWorkflow.Fail
      val r = api.post(Question)
      val e = assertTypedError(r, 502, "DOWNSTREAM_FAILURE")
      assert(e.jobId.contains("q-1"))
      assert(!r.body.contains("example.internal") && !r.body.contains("IllegalStateException"))
      val s = upickle.default.read[JobStatusView](api.get("/v1/jobs/q-1").body)
      assert(s.state == "FAILED" && s.error.map(_.code).contains("DOWNSTREAM_FAILURE"))
      assert(s.stage == "graph-rag-workflow")
    }
  }

  test(
    "a full executor is 429 CAPACITY_EXCEEDED with Retry-After, and the refused key can be retried"
  ) {
    withApi("scholarchain.api.jobs.worker-threads = 1\nscholarchain.api.jobs.queue-capacity = 1") {
      api =>
        val gate = api.workflow.block()
        val body = """{"question": "q?", "mode": "ASYNC"}"""
        assert(api.post(body).status == 202)
        assert(api.workflow.started.tryAcquire(5, java.util.concurrent.TimeUnit.SECONDS))
        assert(api.post(body).status == 202)
        val h = Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "retry-me")
        val refused = api.post(body, h)
        assertTypedError(refused, 429, "CAPACITY_EXCEEDED")
        assert(refused.header("Retry-After").contains("1"))
        assert(api.app.jobs.size == 2, "the refused job is not kept")
        gate.countDown()
        api.awaitTerminal("q-1")
        api.awaitTerminal("q-2")
        val retried = api.post(body, h)
        assert(retried.status == 202, retried.body)
        assert(retried.header("Idempotent-Replayed").isEmpty)
        api.awaitTerminal(json(retried)("jobId").str)
        assert(api.workflow.calls.get == 3)
    }
  }

  // ---- request and trace IDs

  test("a caller's X-Request-Id and W3C traceparent are used; unsafe ones are replaced") {
    withApi() { api =>
      val trace = "4bf92f3577b34da6a3ce929d0e0e4736"
      val r = api.post(
        """{"question": 1}""",
        Seq(
          "Content-Type" -> "application/json",
          "X-Request-Id" -> "client-req-9",
          "traceparent" -> s"00-$trace-00f067aa0ba902b7-01"
        )
      )
      val e = assertTypedError(r, 400, "INVALID_REQUEST")
      assert(e.requestId == "client-req-9" && e.traceId == trace)
      val bad = api.post(
        """{"question": 1}""",
        Seq(
          "Content-Type" -> "application/json",
          "X-Request-Id" -> "bad id\r\nx",
          "traceparent" -> s"00-${"0" * 32}-00f067aa0ba902b7-01"
        )
      )
      val b = errorOf(bad)
      assert(b.requestId.startsWith("req-") && b.traceId != "0" * 32)
      val ok = api.post(Question)
      assert(ok.header("X-Request-Id").isDefined && ok.header("X-Trace-Id").isDefined)
      assert(ok.header("Cache-Control").contains("no-store"))
    }
  }
}
