package scholarchain.tests.runtime

import java.net.http.HttpResponse

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.runtime.{ApiServer, ApiServerApp, RunningServer}
import scholarchain.tests.adversarial.api.ApiKit
import scholarchain.tests.runtime.RuntimeKit.*

/**
 * Phase 13 cross-module contract between `scripts/smoke-test.sh` (owner: infra-engineer) and the
 * HTTP API server (owner: service-engineer). The smoke test is run only against a deployed API, so
 * every behavior it relies on is checked here over a real loopback HTTP server, with the exact
 * request shapes the script sends (read from the script, not executed).
 *
 * Requirements:
 *   - R-P13-IDEM-HTTP: a second POST /v1/query with the same Idempotency-Key and the same body is
 *     200 with `Idempotent-Replayed: true` and the same queryId, jobId, status, and bundle, with
 *     one workflow run; the first response is not marked replayed. ASYNC replays return the same
 *     job (202). The same key with another body is 409 IDEMPOTENCY_KEY_REUSED and runs nothing.
 *   - R-P13-SMOKE-CONTRACT: /healthz 200; /readyz 200 with status READY; GET /v1/jobs/smoke without
 *     a key 401 UNAUTHORIZED; an unknown field 400 INVALID_REQUEST; a SYNC query with
 *     constraints.timeoutMillis answers 200 `query-response-v1`.
 */
class HttpIdempotencySmokeContractSpec extends AnyFunSuite {

  private val Json = "Content-Type" -> "application/json"

  /** The ApiKit composition (scripted workflow) served over the JDK transport. */
  private def withHttpApi[A](f: (ApiKit.Api, RunningServer) => A): A = {
    val api = new ApiKit.Api()
    val server = ApiServer.start(api.app, drainSeconds = 2)
    try f(api, server)
    finally { server.shutdown(); () }
  }

  private def post(
      port: Int,
      body: String,
      idem: Option[String],
      key: String = ApiKit.TestKey
  ): HttpResponse[String] =
    http(
      port,
      "POST",
      "/v1/query",
      Seq(Json, "X-Api-Key" -> key) ++ idem.map("Idempotency-Key" -> _).toSeq,
      Some(body)
    )

  private def replayed(r: HttpResponse[String]): Option[String] = header(r, "Idempotent-Replayed")

  /** The smoke test's `same` projection (jq: queryId, jobId, status, .answer.evidenceBundleId). */
  private def projection(r: HttpResponse[String]): Vector[ujson.Value] = {
    val j = ujson.read(r.body)
    def opt(v: => ujson.Value): ujson.Value = scala.util.Try(v).getOrElse(ujson.Null)
    Vector(
      opt(j("queryId")),
      opt(j("jobId")),
      opt(j("status")),
      opt(j("answer")("evidenceBundleId"))
    )
  }

  /** The smoke test's key shape: smoke-<UTC stamp>-<12 hex>. */
  private val SmokeKey = "smoke-20261114T120000Z-0123456789ab"

  /** The smoke test's query body, as jq -n prints it (pretty, with a final newline). */
  private def smokeBody(question: String, timeoutMillis: Int) =
    s"""{
       |  "question": "$question",
       |  "mode": "SYNC",
       |  "constraints": {
       |    "timeoutMillis": $timeoutMillis
       |  }
       |}
       |""".stripMargin

  test("R-P13-IDEM-HTTP: the same key and body replay over HTTP with Idempotent-Replayed: true") {
    withHttpApi { (api, server) =>
      val body = smokeBody("Who coauthored with P13 Probe?", 4000)
      val first = post(server.port, body, Some(SmokeKey))
      assert(first.statusCode == 200, first.body)
      assert(!replayed(first).contains("true"), "the first response is marked replayed")
      val second = post(server.port, body, Some(SmokeKey))
      assert(second.statusCode == 200, second.body)
      assert(replayed(second).contains("true"), s"headers: ${second.headers.map}")
      assert(projection(first) == projection(second), s"${first.body}\n${second.body}")
      assert(ujson.read(first.body) == ujson.read(second.body), "the replay changed the answer")
      assert(api.workflow.calls.get == 1, "a replay ran the workflow again")
      // A third replay is still a replay of the same run.
      val third = post(server.port, body, Some(SmokeKey))
      assert(replayed(third).contains("true") && api.workflow.calls.get == 1)
    }
  }

  test("R-P13-IDEM-HTTP: an ASYNC replay returns the same job, marked replayed") {
    withHttpApi { (api, server) =>
      val body = """{"question":"async p13?","mode":"ASYNC"}"""
      val a = post(server.port, body, Some("p13-async-key-1"))
      val b = post(server.port, body, Some("p13-async-key-1"))
      assert(a.statusCode == 202 && b.statusCode == 202, s"${a.body} ${b.body}")
      assert(replayed(b).contains("true"))
      assert(ujson.read(a.body)("jobId") == ujson.read(b.body)("jobId"))
      api.awaitTerminal(ujson.read(a.body)("jobId").str)
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-P13-IDEM-HTTP: the same key with another body is 409 and runs nothing more") {
    withHttpApi { (api, server) =>
      val first = post(server.port, smokeBody("first p13?", 4000), Some("p13-reuse-key"))
      assert(first.statusCode == 200, first.body)
      val other = post(server.port, smokeBody("other p13?", 4000), Some("p13-reuse-key"))
      assert(other.statusCode == 409, other.body)
      assert(ujson.read(other.body)("error")("code").str == "IDEMPOTENCY_KEY_REUSED")
      assert(!replayed(other).contains("true"))
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-P13-IDEM-HTTP: without a key, two equal POSTs are two runs, neither marked replayed") {
    withHttpApi { (api, server) =>
      val body = """{"question":"no key p13?","mode":"SYNC"}"""
      val a = post(server.port, body, None)
      val b = post(server.port, body, None)
      assert(a.statusCode == 200 && b.statusCode == 200)
      assert(replayed(a).isEmpty || replayed(a).contains("false"))
      assert(replayed(b).isEmpty || replayed(b).contains("false"))
      assert(api.workflow.calls.get == 2)
      assert(ujson.read(a.body)("queryId") != ujson.read(b.body)("queryId"))
    }
  }

  test(
    "R-P13-IDEM-HTTP: a replay needs the key too: the same Idempotency-Key unauthenticated is 401"
  ) {
    withHttpApi { (api, server) =>
      val body = smokeBody("auth p13?", 4000)
      assert(post(server.port, body, Some("p13-auth-key")).statusCode == 200)
      val r =
        post(server.port, body, Some("p13-auth-key"), key = "p13-not-the-key-000000000000000000")
      assert(r.statusCode == 401, r.body)
      assert(!r.body.contains("evidenceBundleId") && !r.body.contains("queryId"), r.body)
      assert(api.workflow.calls.get == 1)
    }
  }

  test(
    "R-P13-SMOKE-CONTRACT: every non-query check of smoke-test.sh holds on the packaged server"
  ) {
    val out = mutable.Buffer.empty[String]
    val app = new ApiServerApp(Env, new KitApiBackends, l => out += l, _ => ())
    val conf = overlay("scholarchain.api.server.host = \"127.0.0.1\"").toString
    val server = app.start(Vector("--config", conf)).fold(c => fail(s"exit $c $out"), identity)
    try {
      val p = server.port
      assert(http(p, "GET", "/healthz").statusCode == 200)
      val ready = http(p, "GET", "/readyz")
      assert(ready.statusCode == 200, ready.body)
      assert(ujson.read(ready.body)("status").str == "READY", ready.body)
      val unauth = http(p, "GET", "/v1/jobs/smoke")
      assert(unauth.statusCode == 401)
      assert(ujson.read(unauth.body)("error")("code").str == "UNAUTHORIZED")
      val bad = http(
        p,
        "POST",
        "/v1/query",
        Seq(Json, "X-Api-Key" -> ApiKeyValue),
        Some("{\"question\": \"smoke\", \"unexpectedField\": true}\n")
      )
      assert(bad.statusCode == 400, bad.body)
      assert(ujson.read(bad.body)("error")("code").str == "INVALID_REQUEST", bad.body)
    } finally { server.shutdown(); () }
  }

  test("R-P13-SMOKE-CONTRACT: the smoke query shape answers 200 query-response-v1") {
    withHttpApi { (_, server) =>
      val r =
        post(server.port, smokeBody("Who are the coauthors of P13 Probe?", 4000), Some(SmokeKey))
      assert(r.statusCode == 200, r.body)
      assert(ujson.read(r.body)("schemaVersion").str == "query-response-v1", r.body)
    }
  }
}
