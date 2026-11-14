package scholarchain.tests.adversarial.api

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.http.{ApiRequest, ApiResponse}
import scholarchain.tests.adversarial.api.ApiKit.*

/**
 * Phase 11 adversarial category 19 (first half): API authentication and authorization, health
 * endpoint exposure, malformed bodies, and unbounded pagination (spec Phase 10 "Authentication and
 * authorization appropriate to the course deployment", "JSON request and response contracts",
 * "Typed error model", "Bound depth, edge types, result count, and timeout"). Owner of the code
 * under test: service-engineer.
 */
class AuthAndMalformedSpec extends AnyFunSuite {

  private def code(r: ApiResponse): String = error(r)("code").str

  private def assertTyped(r: ApiResponse, status: Int, c: String): Unit = {
    assert(r.status == status, s"expected $status $c, got ${r.status}: ${r.body}")
    val e = error(r)
    assert(e("code").str == c, r.body)
    assert(e("schemaVersion").str == "api-error-v1")
    assert(r.header("X-Trace-Id").contains(e("traceId").str))
    assert(r.header("X-Request-Id").contains(e("requestId").str))
  }

  // ------------------------------------------------------------------ authentication

  test("R-ADV19-AUTH: every business route refuses each hostile credential with 401 and no call") {
    withApi() { api =>
      val hostile: Vector[(String, Seq[(String, String)])] = Vector(
        "missing" -> Seq.empty,
        "empty value" -> Seq("X-Api-Key" -> ""),
        "whitespace-padded" -> Seq("X-Api-Key" -> s" $TestKey "),
        "upper-cased value" -> Seq("X-Api-Key" -> TestKey.toUpperCase),
        "prefix only" -> Seq("X-Api-Key" -> TestKey.dropRight(1)),
        "key plus suffix" -> Seq("X-Api-Key" -> (TestKey + "x")),
        "bearer in Authorization" -> Seq("Authorization" -> s"Bearer $TestKey"),
        "basic in Authorization" -> Seq("Authorization" -> s"Basic $TestKey"),
        "wrong header name" -> Seq("X-Api-Token" -> TestKey),
        "valid key repeated" -> Seq("X-Api-Key" -> TestKey, "X-Api-Key" -> TestKey),
        "valid then wrong" -> Seq("X-Api-Key" -> TestKey, "X-Api-Key" -> "wrong"),
        "NUL-suffixed" -> Seq("X-Api-Key" -> (TestKey + "\u0000"))
      )
      for ((method, path) <- BusinessRoutes; (label, hs) <- hostile) {
        val r = api.request(method, path, hs :+ Json, """{"question":"q?"}""")
        assertTyped(r, 401, "UNAUTHORIZED")
        assert(r.header("WWW-Authenticate").exists(_.contains("X-Api-Key")), s"$label $path")
        assert(!r.body.contains(TestKey) && !r.headers.exists(_._2.contains(TestKey)), label)
      }
      assert(api.downstreamCalls == 0, "no downstream port may be reached without a valid key")
      assert(api.app.jobs.size == 0, "no job may be created without a valid key")
    }
  }

  test("R-ADV19-AUTH: a key in the query string or the body never authenticates") {
    withApi() { api =>
      assertTyped(api.get(s"/v1/jobs/q-1?X-Api-Key=$TestKey", auth = false), 401, "UNAUTHORIZED")
      assertTyped(api.get(s"/v1/jobs/q-1?api_key=$TestKey", auth = false), 401, "UNAUTHORIZED")
      val r = api.post(s"""{"question":"q?","X-Api-Key":"$TestKey"}""", Seq(Json), auth = false)
      assertTyped(r, 401, "UNAUTHORIZED")
      assert(api.workflow.calls.get == 0)
    }
  }

  test("R-ADV19-ROTATE: a rotated (expired) key is refused; only the current key authenticates") {
    val rotated = "adv-rotated-api-key-111111111111111111111"
    val api = new Api(env = Map(KeyEnvVar -> rotated))
    try {
      assertTyped(api.get("/v1/jobs/q-1"), 401, "UNAUTHORIZED") // the old TestKey
      val ok = api.get("/v1/jobs/q-1", Seq("X-Api-Key" -> rotated), auth = false)
      assertTyped(ok, 404, "JOB_NOT_FOUND")
    } finally api.close()
  }

  test("R-ADV19-PATH: path tricks never bypass auth or reach another route") {
    withApi() { api =>
      val tricks = Vector(
        "/v1/query/",
        "/v1//query",
        "/v1/../healthz",
        "/v1/./query",
        "/v1/jobs/q-1/../../query",
        "/v1/%2e%2e/healthz",
        "/v1",
        "/v1/"
      )
      tricks.foreach { p =>
        val r = api.request("GET", p, Seq.empty, "")
        assertTyped(r, 401, "UNAUTHORIZED")
      }
      // with the key, none of them is an existing route
      tricks.foreach { p =>
        val r = api.get(p)
        assert(Set(404, 405).contains(r.status), s"$p -> ${r.status} ${r.body}")
        assert(!r.body.contains("\"UP\"") && !r.body.contains("READY"), p)
      }
      assert(api.downstreamCalls == 0)
    }
  }

  test("R-ADV19-SCOPE: the single API key grants exactly the documented business routes") {
    // The course deployment has one API key and no per-route scopes (FORBIDDEN is reserved); this
    // pins that model: every /v1 route is authenticated and no other route is open.
    withApi("scholarchain.api.metrics.enabled = true") { api =>
      val open = api.app.routes.filterNot(_.authenticated).map(r => s"${r.method} ${r.template}")
      assert(open.toSet == Set("GET /healthz", "GET /readyz"), open)
      assert(api.app.routes.filter(_.template.startsWith("/v1/")).forall(_.authenticated))
      val metrics = api.get("/metrics", auth = false)
      assertTyped(metrics, 401, "UNAUTHORIZED")
    }
  }

  // ------------------------------------------------------------------ health exposure

  test("R-ADV19-HEALTH: health and readiness bodies expose no config, key, or store detail") {
    val canary = "arn:aws:secretsmanager:us-east-1:000000000000:secret:adv-canary-AbCdEf"
    withApi() { api =>
      api.evidence.throwMessage = Some(s"connect failed to $canary at adv-host.internal")
      api.audits.failWith =
        Some(scholarchain.storage.ports.StorageError.Transient("Query", s"table $canary throttled"))
      val health = api.request("GET", "/healthz", Seq.empty, "")
      val ready = api.request("GET", "/readyz", Seq.empty, "")
      assert(health.status == 200 && json(health)("status").str == "UP")
      assert(ready.status == 503 && json(ready)("status").str == "NOT_READY", ready.body)
      val reasons = json(ready)("checks").arr.flatMap(_("reason").strOpt).toSet
      assert(
        reasons.subsetOf(
          Set("UNAVAILABLE", "FAILED", "TIMEOUT", "CIRCUIT_OPEN", "REFUSED", "BUSY", "INTERRUPTED")
        )
      )
      for (
        r <- Vector(health, ready);
        s <- Vector(
          canary,
          "adv-host",
          "secretsmanager",
          TestKey,
          KeyEnvVar,
          "127.0.0.1",
          "IllegalStateException",
          "Exception",
          "at scholarchain"
        )
      )
        assert(!r.body.contains(s) && !r.headers.exists(_._2.contains(s)), s"'$s' in ${r.body}")
      // health takes no body or method games
      assert(api.request("POST", "/healthz", Seq.empty, "").status == 405)
      assert(api.request("GET", "/healthz/", Seq.empty, "").status == 404)
    }
  }

  // ------------------------------------------------------------------ malformed bodies

  test("R-ADV19-BODY: structurally hostile JSON is a typed 400 and never runs the workflow") {
    withApi() { api =>
      val cases: Vector[(String, String)] = Vector(
        "[" * 16000 -> "INVALID_JSON", // stack-depth bomb inside the 16 KiB bound
        ("{\"a\":" * 2000) -> "INVALID_JSON",
        "{\"question\": \"q?\"" -> "INVALID_JSON", // truncated
        "{\"question\": \"q?\"} trailing" -> "INVALID_JSON",
        "{\"question\": 'q?'}" -> "INVALID_JSON",
        "{\"question\": \"q?\",}" -> "INVALID_JSON",
        "\u0000" -> "INVALID_JSON",
        "   " -> "INVALID_JSON",
        "null" -> "INVALID_REQUEST",
        "[]" -> "INVALID_REQUEST",
        "\"q?\"" -> "INVALID_REQUEST",
        "42" -> "INVALID_REQUEST",
        "{}" -> "INVALID_REQUEST",
        """{"question": null}""" -> "INVALID_REQUEST",
        """{"question": ["q?"]}""" -> "INVALID_REQUEST",
        """{"question": {"$ne": ""}}""" -> "INVALID_REQUEST",
        """{"question": "q?", "mode": "sync"}""" -> "INVALID_REQUEST",
        """{"question": "q?", "mode": 1}""" -> "INVALID_REQUEST",
        """{"question": "q?", "__proto__": {"admin": true}}""" -> "INVALID_REQUEST",
        """{"question": "q?", "constructor": {}}""" -> "INVALID_REQUEST",
        """{"question": "q?", "sessionId": "../../etc"}""" -> "INVALID_REQUEST",
        """{"question": "q?", "sessionId": "s\r\nX-Injected: 1"}""" -> "INVALID_REQUEST",
        """{"question": "q?", "constraints": []}""" -> "INVALID_REQUEST",
        """{"question": "q?", "constraints": {"timeoutMillis": 1.5}}""" -> "INVALID_REQUEST",
        """{"question": "q?", "constraints": {"timeoutMillis": "100"}}""" -> "INVALID_REQUEST",
        """{"question": "q?", "constraints": {"timeoutMillis": 0}}""" -> "UNSUPPORTED_CONSTRAINT",
        """{"question": "q?", "constraints": {"timeoutMillis": -1}}""" -> "UNSUPPORTED_CONSTRAINT",
        """{"question": "q?", "constraints": {"timeoutMillis": 1e300}}""" -> "UNSUPPORTED_CONSTRAINT",
        """{"question": "q?", "constraints": {"maxPathDepth": 99}}""" -> "UNSUPPORTED_CONSTRAINT",
        """{"question": "q?", "constraints": {"limit": 100000}}""" -> "UNSUPPORTED_CONSTRAINT"
      )
      cases.foreach { case (body, expected) =>
        val r = api.post(body)
        assert(
          r.status == (if (expected == "UNSUPPORTED_CONSTRAINT") 422 else 400),
          s"${body.take(60)} -> ${r.status} ${r.body.take(300)}"
        )
        assert(code(r) == expected, s"${body.take(60)} -> ${r.body.take(300)}")
        assert(!r.body.contains("Exception") && !r.body.contains("at ujson"), r.body.take(300))
      }
      assert(api.workflow.calls.get == 0)
      assert(api.app.jobs.size == 0)
    }
  }

  test("R-ADV19-BODY: an extra field is named in details; every problem is listed at once") {
    withApi() { api =>
      val r = api.post(
        """{"mode": 3, "extra": 1, "debug": true, "constraints": {"timeoutMillis": "x"}}"""
      )
      assertTyped(r, 400, "INVALID_REQUEST")
      val fields = error(r)("details").arr.map(_("field").str).toSet
      assert(
        Set("$.question", "$.mode", "$.extra", "$.debug", "$.constraints.timeoutMillis")
          .subsetOf(fields),
        fields
      )
    }
  }

  test("R-ADV19-UTF8: invalid UTF-8 (overlong, lone surrogate, truncated) is 400 INVALID_JSON") {
    withApi() { api =>
      val prefix = "{\"question\": \"".getBytes(StandardCharsets.UTF_8)
      val suffix = "\"}".getBytes(StandardCharsets.UTF_8)
      val bad: Vector[Array[Byte]] = Vector(
        Array(0xc0, 0xaf).map(_.toByte), // overlong '/'
        Array(0xed, 0xa0, 0x80).map(_.toByte), // UTF-8 encoded lone surrogate
        Array(0xe2, 0x82).map(_.toByte), // truncated sequence
        Array(0xff).map(_.toByte)
      )
      bad.foreach { b =>
        val req = ApiRequest(
          "POST",
          "/v1/query",
          Map("content-type" -> Vector("application/json"), "x-api-key" -> Vector(TestKey)),
          prefix ++ b ++ suffix
        )
        assertTyped(api.app.handle(req), 400, "INVALID_JSON")
      }
      assert(api.workflow.calls.get == 0)
    }
  }

  test("R-ADV19-TYPE: wrong, missing, repeated, or look-alike Content-Types are 415") {
    withApi() { api =>
      val bad: Vector[Seq[(String, String)]] = Vector(
        Seq.empty,
        Seq("Content-Type" -> "text/plain"),
        Seq("Content-Type" -> "text/json"),
        Seq("Content-Type" -> "application/json-patch+json"),
        Seq("Content-Type" -> "application/jsonx"),
        Seq("Content-Type" -> "application/x-www-form-urlencoded"),
        Seq("Content-Type" -> "multipart/form-data; boundary=x"),
        Seq("Content-Type" -> "application/json", "Content-Type" -> "text/plain"),
        Seq("Content-Type" -> "")
      )
      bad.foreach { hs =>
        assertTyped(api.post("""{"question":"q?"}""", hs), 415, "UNSUPPORTED_MEDIA_TYPE")
      }
      assert(
        api
          .post("""{"question":"q?"}""", Seq("Content-Type" -> "Application/JSON; charset=utf-8"))
          .status == 200
      )
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-ADV19-SIZE: the body bound is exact, checked before parsing, and after auth") {
    withApi("scholarchain.api.server.max-request-bytes = 512") { api =>
      def bodyOf(n: Int): String = {
        val head = """{"question": """"
        val tail = """"}"""
        head + ("a" * (n - head.length - tail.length)) + tail
      }
      assert(bodyOf(512).getBytes(StandardCharsets.UTF_8).length == 512)
      assert(api.post(bodyOf(512)).status == 200)
      assertTyped(api.post(bodyOf(513)), 413, "PAYLOAD_TOO_LARGE")
      // a malformed body above the bound is 413, not 400: it is never parsed
      assertTyped(api.post("{" * 600), 413, "PAYLOAD_TOO_LARGE")
      // multi-byte characters are counted in bytes, not characters
      assertTyped(api.post(s"""{"question": "${"é" * 250}"}"""), 413, "PAYLOAD_TOO_LARGE")
      // the transport's over-limit flag is honored with an empty body
      val flagged = ApiRequest(
        "POST",
        "/v1/query",
        Map("content-type" -> Vector("application/json"), "x-api-key" -> Vector(TestKey)),
        Array.emptyByteArray,
        bodyOverLimit = true
      )
      assertTyped(api.app.handle(flagged), 413, "PAYLOAD_TOO_LARGE")
      // without a key the answer is 401, so the bound does not reveal the route to strangers
      assertTyped(api.post("{" * 600, Seq(Json), auth = false), 401, "UNAUTHORIZED")
      // an oversized GET body is refused too
      assertTyped(
        api.request("GET", "/v1/jobs/q-1", Seq("X-Api-Key" -> TestKey), "x" * 600),
        413,
        "PAYLOAD_TOO_LARGE"
      )
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-ADV19-CHARS: max-question-chars counts code points (astral characters included)") {
    withApi("scholarchain.api.query.max-question-chars = 10") { api =>
      val astral = "😀" // one code point, two UTF-16 units
      assert(api.post(s"""{"question": "${astral * 10}"}""").status == 200)
      val r = api.post(s"""{"question": "${astral * 11}"}""")
      assertTyped(r, 400, "INVALID_REQUEST")
      assert(api.workflow.calls.get == 1)
    }
  }

  test("R-ADV19-SURROGATE: a lone UTF-16 surrogate escape in the question is 400, never run") {
    // The parser refuses a body that is not valid UTF-8 (INVALID_JSON). A lone surrogate written
    // as a JSON escape is well-formed JSON whose question has no UTF-8 form: it cannot be stored,
    // embedded, or fingerprinted faithfully, so it is an invalid field value (INVALID_REQUEST).
    withApi() { api =>
      Vector("\\ud800", "\\udfff", "Ada \\ud83d", "\\ude00 Ada").foreach { q =>
        val r = api.post(s"""{"question": "$q"}""")
        assertTyped(r, 400, "INVALID_REQUEST")
      }
      assert(api.workflow.calls.get == 0, "no lone-surrogate question reaches the workflow")
    }
  }

  test("R-ADV19-SURROGATE: two different lone-surrogate questions never share one fingerprint") {
    // Consequence of the case above: if lone surrogates are accepted, both questions encode to the
    // same UTF-8 bytes (each surrogate becomes '?'), so a reused Idempotency-Key with a different
    // question would be replayed instead of refused with 409.
    withApi() { api =>
      val a = api.postKeyed("""{"question": "\ud800", "mode": "ASYNC"}""", "idem-surrogate")
      val b = api.postKeyed("""{"question": "\udbff", "mode": "ASYNC"}""", "idem-surrogate")
      val replayedDifferent = a.status == 202 && b.status == 202 &&
        b.header("Idempotent-Replayed").contains("true")
      assert(!replayedDifferent, s"a different question was replayed: ${a.body} / ${b.body}")
    }
  }

  test("R-ADV19-HDR: a malformed, oversized, or repeated Idempotency-Key is 400 before any job") {
    withApi() { api =>
      val bad = Vector(
        Seq(Json, "Idempotency-Key" -> ""),
        Seq(Json, "Idempotency-Key" -> " k"),
        Seq(Json, "Idempotency-Key" -> "k\r\nX: y"),
        Seq(Json, "Idempotency-Key" -> "k/../x"),
        Seq(Json, "Idempotency-Key" -> ("k" * 129)),
        Seq(Json, "Idempotency-Key" -> "été"),
        Seq(Json, "Idempotency-Key" -> "a", "Idempotency-Key" -> "a")
      )
      bad.foreach(hs => assertTyped(api.post("""{"question":"q?"}""", hs), 400, "INVALID_HEADER"))
      assert(
        api.post("""{"question":"q?"}""", Seq(Json, "Idempotency-Key" -> ("k" * 128))).status == 200
      )
      assert(api.workflow.calls.get == 1)
    }
  }

  // ------------------------------------------------------------------ unbounded pagination

  test("R-ADV19-PAGE: unbounded or overflowing graph parameters are refused, never clamped") {
    withApi() { api =>
      val base = s"/v1/graph/nodes/$Hub/neighbors"
      val refused: Vector[(String, Int, String)] = Vector(
        ("limit=0", 422, "UNSUPPORTED_CONSTRAINT"),
        ("limit=-1", 422, "UNSUPPORTED_CONSTRAINT"),
        ("limit=51", 422, "UNSUPPORTED_CONSTRAINT"),
        ("limit=2147483648", 422, "UNSUPPORTED_CONSTRAINT"),
        ("limit=99999999999999999999999", 400, "INVALID_REQUEST"),
        ("limit=1e3", 400, "INVALID_REQUEST"),
        ("limit=", 400, "INVALID_REQUEST"),
        ("limit=10&limit=1", 400, "INVALID_REQUEST"),
        ("depth=3", 422, "UNSUPPORTED_CONSTRAINT"),
        ("depth=0", 422, "UNSUPPORTED_CONSTRAINT"),
        ("depth=9223372036854775807", 422, "UNSUPPORTED_CONSTRAINT"),
        ("timeoutMillis=3001", 422, "UNSUPPORTED_CONSTRAINT"),
        ("timeoutMillis=0", 422, "UNSUPPORTED_CONSTRAINT"),
        ("edgeTypes=COAUTHORED_WITH,COAUTHORED_WITH", 400, "INVALID_REQUEST"),
        ("edgeTypes=AUTHORED", 422, "UNSUPPORTED_CONSTRAINT"),
        ("edgeTypes=", 400, "INVALID_REQUEST"),
        ("window=2026-2020", 400, "INVALID_REQUEST"),
        ("window=2020-2026%00", 400, "INVALID_REQUEST"),
        ("offset=1000000", 400, "INVALID_REQUEST"),
        ("cursor=" + ("A" * 5000), 400, "INVALID_CURSOR"),
        ("cursor=%%%", 400, "INVALID_REQUEST")
      )
      refused.foreach { case (q, status, c) =>
        assertTyped(api.get(s"$base?$q"), status, c)
      }
      assert(api.graph.neighborCalls.get == 0, "no refused request may reach the graph port")
      val ok = api.get(s"$base?limit=50&depth=2&timeoutMillis=3000")
      assert(ok.status == 200, ok.body)
      assert(api.graph.neighborCalls.get == 1)
    }
  }

  test(
    "R-ADV19-PAGE: node lookup refuses unknown parameters and malformed node IDs without a call"
  ) {
    withApi() { api =>
      assertTyped(api.get(s"/v1/graph/nodes/$Hub?limit=5"), 400, "INVALID_REQUEST")
      assertTyped(
        api.get(s"/v1/graph/nodes/$Hub?timeoutMillis=999999"),
        422,
        "UNSUPPORTED_CONSTRAINT"
      )
      assertTyped(api.get("/v1/graph/nodes/not-an-id"), 404, "NODE_NOT_FOUND")
      assertTyped(api.get(s"/v1/graph/nodes/${"r" * 5000}"), 404, "NODE_NOT_FOUND")
      assertTyped(api.get(s"/v1/evidence/${evidenceIdOf("x")}?debug=1"), 400, "INVALID_REQUEST")
      assertTyped(api.get("/v1/explain/q-1?verbose=true"), 400, "INVALID_REQUEST")
      assertTyped(api.get(s"/v1/jobs/${"j" * 129}"), 404, "JOB_NOT_FOUND")
      assert(
        api.graph.nodeCalls.get == 0 && api.evidence.calls.get == 0 && api.audits.calls.get == 0
      )
    }
  }
}
