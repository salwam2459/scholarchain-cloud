package scholarchain.services.api

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.VerificationStatus
import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.ops.ReadinessView

/**
 * The spec's required test list (Phase 10), one test per item, named as the spec names it. Items
 * that need an answer run the real rag pipeline over bounded fixtures. "timeout and downstream
 * failure" is covered in depth by [[ResilienceSpec]] and "full query-to-evidence lifecycle with
 * fakes" by [[LifecycleSpec]]; each also has a test here.
 */
class RequiredBehaviorSpec extends AnyFunSuite {

  private val question = s"""{"question": ${ujson.write(LifecycleFixtures.Question)}}"""

  private def code(r: http.ApiResponse): String =
    upickle.default.read[ErrorEnvelope](r.body).error.code

  test("successful synchronous query") {
    withApi(realPipeline = true) { api =>
      val r = api.post(question)
      assert(r.status == 200, r.body)
      val q = upickle.default.read[QueryResponse](r.body)
      assert(q.mode == "SYNC" && q.status == "ANSWERED")
      assert(q.answer.exists(_.overallStatus == VerificationStatus.Verified))
      assert(q.answer.exists(_.claims.exists(_.text.contains("DISTINCT_COAUTHOR_COUNT 4"))))
    }
  }

  test("asynchronous query path") {
    withApi(realPipeline = true) { api =>
      val r = api.post(question.dropRight(1) + """, "mode": "ASYNC"}""")
      assert(r.status == 202 && r.header("Location").contains("/v1/jobs/q-1"))
      val done = api.awaitTerminal("q-1")
      assert(done("state").str == "SUCCEEDED" && done("finishedAt").str.nonEmpty)
      val q = upickle.default.read[QueryResponse](api.get("/v1/jobs/q-1/result").body)
      assert(q.mode == "ASYNC" && q.answer.exists(_.overallStatus == VerificationStatus.Verified))
    }
  }

  test("invalid JSON") {
    withApi(realPipeline = true) { api =>
      val r = api.post("""{"question": "Who are""")
      assert(r.status == 400 && code(r) == "INVALID_JSON")
      assert(api.app.jobs.size == 0)
    }
  }

  test("unsupported query constraint") {
    withApi(realPipeline = true) { api =>
      val r = api.post(question.dropRight(1) + """, "constraints": {"maxPathDepth": 99}}""")
      assert(r.status == 422 && code(r) == "UNSUPPORTED_CONSTRAINT")
      assert(r.body.contains("$.constraints.maxPathDepth") && api.app.jobs.size == 0)
    }
  }

  test("missing evidence") {
    withApi(realPipeline = true) { api =>
      val unknown = EvidenceFixtures.metricItem("12345").evidenceId
      val r = api.get(s"/v1/evidence/$unknown")
      assert(r.status == 404 && code(r) == "EVIDENCE_NOT_FOUND")
    }
  }

  test("idempotent repeated request") {
    withApi(realPipeline = true) { api =>
      val h = Seq("Content-Type" -> "application/json", "Idempotency-Key" -> "req-key-1")
      val first = api.post(question, h)
      val again = api.post(question, h)
      assert(first.status == 200 && again.status == 200)
      assert(json(again) == json(first) && again.header("Idempotent-Replayed").contains("true"))
      assert(api.app.jobs.size == 1, "the workflow ran once")
      val other = api.post("""{"question": "Who are the coauthors of \"Ada One\"?"}""", h)
      assert(other.status == 409 && code(other) == "IDEMPOTENCY_KEY_REUSED")
    }
  }

  test("timeout and downstream failure") {
    withApi() { api =>
      api.workflow.block()
      val t = api.post("""{"question": "q?", "constraints": {"timeoutMillis": 100}}""")
      assert(t.status == 504 && code(t) == "TIMEOUT")
      api.workflow.gate.foreach(_.countDown())
      api.workflow.gate = None
      api.workflow.behavior = FakeWorkflow.Fail
      val f = api.post("""{"question": "q?"}""")
      assert(f.status == 502 && code(f) == "DOWNSTREAM_FAILURE")
    }
  }

  test("unauthorized request") {
    withApi(realPipeline = true) { api =>
      val missing = api.post(question, auth = false)
      val wrong = api.post(
        question,
        Seq(
          "Content-Type" -> "application/json",
          "X-Api-Key" -> "nope-nope-nope-nope-nope-nope-nope-1"
        ),
        auth = false
      )
      assert(missing.status == 401 && wrong.status == 401 && code(missing) == "UNAUTHORIZED")
      assert(api.app.jobs.size == 0)
    }
  }

  test("health and readiness distinction") {
    withApi() { api =>
      assert(api.get("/healthz", auth = false).status == 200)
      assert(api.get("/readyz", auth = false).status == 200)
      api.workflow.readiness = Left("NOT_CONFIGURED")
      val r = api.get("/readyz", auth = false)
      assert(r.status == 503 && upickle.default.read[ReadinessView](r.body).status == "NOT_READY")
      assert(
        api.get("/healthz", auth = false).status == 200,
        "liveness is independent of dependencies"
      )
    }
  }

  test("full query-to-evidence lifecycle with fakes") {
    withApi(realPipeline = true) { api =>
      val q = upickle.default.read[QueryResponse](api.post(question).body)
      val cited = q.answer.get.claims
        .filter(_.verificationStatus == VerificationStatus.Verified)
        .flatMap(_.evidenceIds)
      assert(cited.nonEmpty)
      val e = upickle.default.read[EvidenceResponse](api.get(s"/v1/evidence/${cited.head}").body)
      assert(e.citedIn.exists(_.queryId == q.queryId))
      val x = api.get(s"/v1/explain/${q.queryId}")
      assert(x.status == 200 && json(x)("evidenceIds").arr.map(_.str).contains(cited.head))
    }
  }

  // ---- spec gate: thin routes

  /** The repository root (the nearest ancestor holding modules/services). */
  private lazy val root: Path = {
    var p = Paths.get("").toAbsolutePath
    while (p != null && !Files.isDirectory(p.resolve("modules/services/src/main/scala")))
      p = p.getParent
    assert(p != null, "repository root not found")
    p
  }

  test("routes and services embed no retrieval or graph algorithm (they only call ports)") {
    val dir = root.resolve("modules/services/src/main/scala/scholarchain/services/api")
    val files = Files.walk(dir).iterator.asScala.filter(_.toString.endsWith(".scala")).toVector
    assert(files.size > 10)
    // the read and model ports the rag workflow and storage use for retrieval and traversal
    val forbidden = Vector(
      "CollaborationReadPort",
      "coauthorsOf",
      "shortestPaths",
      "rankResearchers",
      "VectorQueryPort",
      "LlmPort",
      "GraphReadPort",
      "OpenCypherExecutor",
      "mutable.Queue"
    )
    val hits = for {
      f <- files
      text = new String(Files.readAllBytes(f), "UTF-8")
      w <- forbidden if text.contains(w)
    } yield s"${dir.relativize(f)}: $w"
    assert(hits.isEmpty, hits.mkString("; "))
    // routes delegate: every route file handler body calls a service, never a port
    val routes = new String(Files.readAllBytes(dir.resolve("routes/Routes.scala")), "UTF-8")
    assert(!routes.contains("storage.ports") && !routes.contains("scholarchain.rag"))
  }
}
