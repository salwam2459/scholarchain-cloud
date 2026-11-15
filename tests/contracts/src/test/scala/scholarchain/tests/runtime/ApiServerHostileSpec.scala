package scholarchain.tests.runtime

import java.nio.charset.StandardCharsets
import java.util.concurrent.{Executors, TimeUnit}

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.runtime.*
import scholarchain.tests.adversarial.api.ApiKit
import scholarchain.tests.runtime.RuntimeKit.*

/**
 * Phase 13 adversarial suite for the runnable API server
 * `scholarchain.services.runtime.ApiServerMain` (`ApiServerApp`, `ApiServer`, `RunningServer`) over
 * the JDK HTTP transport, composed from the packaged template with in-memory fakes (owner of the
 * code under test: service-engineer; WO-13-01). Every request goes over a real loopback socket.
 *
 * Requirements:
 *   - R-P13-API-AUTH: a missing, wrong, near-miss, duplicated, or misplaced X-Api-Key is 401
 *     UNAUTHORIZED with a challenge and a trace ID, on every /v1 path (existing or not); neither
 *     the presented nor the configured key is ever echoed in a response, the status line, or a log.
 *   - R-P13-API-SIZE: a body above `server.max-request-bytes` is 413 PAYLOAD_TOO_LARGE (the
 *     documented code) with a trace ID, without the server waiting for a declared huge body.
 *   - R-P13-API-MALFORMED: a malformed or schema-invalid body is 400 with a trace ID that equals
 *     the X-Trace-Id header; hostile trace and request ID headers are never echoed unbounded.
 *   - R-P13-API-TIMEOUT: a slow workflow is cut off at the sync timeout (504) over HTTP; clients
 *     that stall mid-request do not stop the health check from being served.
 *   - R-P13-API-DRAIN: the captured shutdown hook (the SIGTERM path) closes the listener at once,
 *     lets an in-flight exchange finish within `drain-seconds`, cuts a stuck one off at that
 *     budget, and is idempotent.
 *   - R-P13-API-METRICS: with `metrics.enabled = false` (the template), /metrics is 404 exactly
 *     like an unknown path, with or without the key.
 *   - R-P13-API-USAGE: hostile command lines exit USAGE (2) before anything is built.
 */
class ApiServerHostileSpec extends AnyFunSuite {

  private val Local = "scholarchain.api.server.host = \"127.0.0.1\""

  final private case class Started(
      server: RunningServer,
      out: mutable.Buffer[String],
      hooks: mutable.Buffer[Runnable],
      backends: KitApiBackends
  )

  private def start(overrides: String = ""): Started = {
    val out = mutable.Buffer.empty[String]
    val hooks = mutable.Buffer.empty[Runnable]
    val b = new KitApiBackends
    val app = new ApiServerApp(Env, b, l => out.synchronized { out += l; () }, h => hooks += h)
    val conf = overlay(s"$Local\n$overrides").toString
    val server = app.start(Vector("--config", conf)).fold(c => fail(s"exit $c: $out"), identity)
    Started(server, out, hooks, b)
  }

  private def withServer[A](overrides: String = "")(f: Started => A): A = {
    val s = start(overrides)
    try f(s)
    finally { s.server.shutdown(); () }
  }

  /** One hand-built HTTP/1.1 request on a fresh connection; the full response text. */
  private def raw(
      port: Int,
      method: String,
      path: String,
      headers: Seq[(String, String)],
      body: Array[Byte] = Array.emptyByteArray
  ): String = {
    val c = new RawConnection(port, 20000)
    try {
      val hs = (Seq("Host" -> "127.0.0.1", "Connection" -> "close") ++ headers ++
        (if (body.nonEmpty || method == "POST") Seq("Content-Length" -> body.length.toString)
         else Seq.empty)).map { case (k, v) => s"$k: $v\r\n" }.mkString
      c.send(s"$method $path HTTP/1.1\r\n$hs\r\n")
      if (body.nonEmpty) { c.socket.getOutputStream.write(body); c.socket.getOutputStream.flush() }
      c.readAll().fold(e => fail(s"$method $path: $e"), identity)
    } finally c.close()
  }

  private def headerOf(rawResponse: String, name: String): Option[String] =
    rawResponse
      .split("\r\n\r\n", 2)
      .head
      .linesIterator
      .drop(1)
      .collectFirst {
        case l if l.toLowerCase.startsWith(name.toLowerCase + ":") => l.drop(name.length + 1).trim
      }

  private def errorOf(rawResponse: String): ujson.Value = ujson.read(bodyOf(rawResponse))("error")

  /** The error body's trace ID equals the X-Trace-Id header and is 32 lower-case hex digits. */
  private def assertTraced(r: String): Unit = {
    val header = headerOf(r, "X-Trace-Id")
    assert(header.exists(_.matches("[0-9a-f]{32}")), s"X-Trace-Id: $header")
    val e = errorOf(r)
    assert(e("traceId").str == header.get, r)
    assert(e("requestId").str.nonEmpty, r)
  }

  private val Key = "X-Api-Key"
  private val Json = "Content-Type" -> "application/json"
  private val WrongKey = "p13-wrong-key-canary-11111111111111111111111"
  private val q = """{"question":"Who are the coauthors of P13 Probe?","mode":"SYNC"}"""

  // ------------------------------------------------------------------ auth

  test("R-P13-API-AUTH: missing, wrong, near-miss, duplicated, or misplaced keys are 401") {
    withServer() { s =>
      val p = s.server.port
      val bad: Vector[(String, Seq[(String, String)], String)] = Vector(
        ("no header", Seq.empty, "/v1/jobs/smoke"),
        ("wrong key", Seq(Key -> WrongKey), "/v1/jobs/smoke"),
        ("upper-cased key", Seq(Key -> ApiKeyValue.toUpperCase), "/v1/jobs/smoke"),
        ("key minus one char", Seq(Key -> ApiKeyValue.dropRight(1)), "/v1/jobs/smoke"),
        ("key plus one char", Seq(Key -> (ApiKeyValue + "x")), "/v1/jobs/smoke"),
        ("key with a prefix", Seq(Key -> ("x" + ApiKeyValue)), "/v1/jobs/smoke"),
        ("empty key", Seq(Key -> ""), "/v1/jobs/smoke"),
        ("right and wrong key", Seq(Key -> ApiKeyValue, Key -> WrongKey), "/v1/jobs/smoke"),
        ("wrong and right key", Seq(Key -> WrongKey, Key -> ApiKeyValue), "/v1/jobs/smoke"),
        ("bearer token", Seq("Authorization" -> s"Bearer $ApiKeyValue"), "/v1/jobs/smoke"),
        ("other header name", Seq("X-Api-Keys" -> ApiKeyValue), "/v1/jobs/smoke"),
        ("key in the query string", Seq.empty, s"/v1/jobs/smoke?X-Api-Key=$ApiKeyValue"),
        ("unknown /v1 path", Seq(Key -> WrongKey), "/v1/no-such-route"),
        ("graph route", Seq.empty, "/v1/graph/nodes/x"),
        ("explain route", Seq(Key -> WrongKey), "/v1/explain/q-1")
      )
      val (_, logs) = appendedLogs {
        bad.foreach { case (why, hs, path) =>
          val r = raw(p, "GET", path, hs)
          assert(statusOf(r).contains(401), s"$why: $r")
          assert(errorOf(r)("code").str == "UNAUTHORIZED", s"$why: $r")
          assert(headerOf(r, "WWW-Authenticate").exists(_.contains(Key)), s"$why: $r")
          assertTraced(r)
          assert(!r.contains(ApiKeyValue.take(16)), s"$why: the configured key is echoed")
          assert(!r.contains(WrongKey), s"$why: the presented key is echoed")
        }
        val post = raw(p, "POST", "/v1/query", Seq(Json, Key -> WrongKey), q.getBytes)
        assert(statusOf(post).contains(401), post)
      }
      assert(!logs.contains(ApiKeyValue.take(16)), "the configured key reached a log")
      assert(!logs.contains(WrongKey), "a presented key reached a log")
      assert(!s.out.mkString.contains(ApiKeyValue), "the key is in the status line")
    }
  }

  test("R-P13-API-AUTH: control: the right key (header name in any case) is not 401") {
    withServer() { s =>
      Vector(Key, "x-api-key", "X-API-KEY").foreach { h =>
        val r = raw(s.server.port, "GET", "/v1/explain/q-unknown", Seq(h -> ApiKeyValue))
        assert(statusOf(r).contains(404), s"$h: $r")
        assert(errorOf(r)("code").str == "QUERY_NOT_FOUND", r)
        assert(!r.contains(ApiKeyValue.take(16)))
      }
    }
  }

  // ------------------------------------------------------------------ size

  test(
    "R-P13-API-SIZE: a body above max-request-bytes is 413 with a trace ID; the bound is exact"
  ) {
    withServer() { s =>
      val p = s.server.port
      val limit = 16384 // template scholarchain.api.server.max-request-bytes
      val over =
        raw(p, "POST", "/v1/query", Seq(Json, Key -> ApiKeyValue), Array.fill(limit + 1)('a'))
      assert(statusOf(over).contains(413), over.take(400))
      assert(errorOf(over)("code").str == "PAYLOAD_TOO_LARGE")
      assertTraced(over)
      val at = raw(p, "POST", "/v1/query", Seq(Json, Key -> ApiKeyValue), Array.fill(limit)('a'))
      assert(statusOf(at).contains(400), at.take(400)) // within the bound: parsed, and malformed
      assertTraced(at)
    }
  }

  test("R-P13-API-SIZE: a declared huge body is refused at once, without waiting for it") {
    withServer() { s =>
      val c = new RawConnection(s.server.port, 10000)
      try {
        val t0 = System.nanoTime()
        c.send(
          "POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n" +
            s"Content-Type: application/json\r\n$Key: $ApiKeyValue\r\n" +
            "Content-Length: 1000000000000\r\n\r\n{\"question\":"
        )
        // Only the response is awaited here (status line, headers, Content-Length body); whether
        // the connection is then released is R-P13-API-TIMEOUT's question.
        val r = c.readResponse().fold(e => fail(e), identity)
        val ms = (System.nanoTime() - t0) / 1000000L
        assert(statusOf(r).contains(413), r.take(400))
        assertTraced(r)
        assert(ms < 5000L, s"took $ms ms")
      } finally c.close()
    }
  }

  test("R-P13-API-SIZE: a chunked body above the bound is 413") {
    withServer() { s =>
      val c = new RawConnection(s.server.port, 20000)
      try {
        val chunk = "a" * 8192
        val chunks = (1 to 3).map(_ => f"${chunk.length}%x\r\n$chunk\r\n").mkString
        c.send(
          "POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n" +
            s"Content-Type: application/json\r\n$Key: $ApiKeyValue\r\n" +
            s"Transfer-Encoding: chunked\r\n\r\n${chunks}0\r\n\r\n"
        )
        val r = c.readAll().fold(e => fail(e), identity)
        assert(statusOf(r).contains(413), r.take(400))
        assertTraced(r)
      } finally c.close()
    }
  }

  // ------------------------------------------------------------------ malformed

  test("R-P13-API-MALFORMED: malformed or invalid bodies are 400 with a trace ID, never echoed") {
    withServer() { s =>
      val canary = "p13-body-canary-7f3a"
      val bodies: Vector[Array[Byte]] = Vector(
        "{",
        s"not json $canary",
        "[]",
        "null",
        "\"just a string\"",
        "{\"question\": 5}",
        s"""{"question":"q?","unexpectedField":"$canary"}""",
        """{"question":"q?","mode":"NEVER"}""",
        """{"question":""}""",
        s"""{"question":"${"q" * 700}"}""",
        """{"question":"q?"}garbage"""
      ).map(_.getBytes(StandardCharsets.UTF_8)) ++ Vector(
        Array[Byte](0x7b, 0x22, 0x71, 0x22, 0x3a, 0x22, 0xc3.toByte, 0x28, 0x22, 0x7d), // bad UTF-8
        Array.emptyByteArray
      )
      bodies.foreach { b =>
        val r = raw(s.server.port, "POST", "/v1/query", Seq(Json, Key -> ApiKeyValue), b)
        val shown = new String(b, StandardCharsets.UTF_8).take(60)
        assert(statusOf(r).contains(400), s"'$shown' -> ${r.take(500)}")
        assert(Set("INVALID_JSON", "INVALID_REQUEST").contains(errorOf(r)("code").str), r)
        assertTraced(r)
        assert(!r.contains(canary), s"'$shown': the body is echoed")
      }
      // A well-formed body with an impossible constraint has its own documented code (422).
      val c = raw(
        s.server.port,
        "POST",
        "/v1/query",
        Seq(Json, Key -> ApiKeyValue),
        """{"question":"q?","constraints":{"timeoutMillis":-1}}""".getBytes(StandardCharsets.UTF_8)
      )
      assert(statusOf(c).contains(422), c.take(400))
      assert(errorOf(c)("code").str == "UNSUPPORTED_CONSTRAINT", c)
      assertTraced(c)
    }
  }

  test("R-P13-API-MALFORMED: hostile trace and request ID headers are never echoed unbounded") {
    withServer() { s =>
      val hostile = Vector(
        "traceparent" -> "00-ZZZZp13hostiletrace0000000000000-0000000000000000-01",
        "traceparent" -> ("00-" + "0" * 32 + "-" + "0" * 16 + "-01"),
        "X-Request-Id" -> ("p13-" + "r" * 5000),
        "X-Request-Id" -> "p13<script>alert(1)</script>"
      )
      hostile.foreach { case (h, v) =>
        val r = raw(s.server.port, "GET", "/healthz", Seq(h -> v))
        val trace = headerOf(r, "X-Trace-Id")
        assert(trace.exists(_.matches("[0-9a-f]{32}")), s"$h: trace $trace")
        assert(!trace.contains("0" * 32), s"$h: an all-zero trace ID was accepted")
        val rid = headerOf(r, "X-Request-Id").getOrElse("")
        assert(rid.length <= 128, s"$h: X-Request-Id of ${rid.length} chars echoed")
        assert(!r.contains("<script>"), s"$h: echoed as is")
      }
    }
  }

  // ------------------------------------------------------------------ timeouts

  test("R-P13-API-TIMEOUT: over HTTP a slow workflow is a 504 TIMEOUT at the sync timeout") {
    val api = new ApiKit.Api("scholarchain.api.query.sync-timeout-millis = 300")
    api.workflow.sleepMillis = 5000L
    val server = ApiServer.start(api.app, drainSeconds = 1)
    try {
      val t0 = System.nanoTime()
      val r = http(
        server.port,
        "POST",
        "/v1/query",
        Seq(Json._1 -> Json._2, Key -> ApiKit.TestKey),
        Some("""{"question":"slow?","mode":"SYNC"}""")
      )
      val ms = (System.nanoTime() - t0) / 1000000L
      assert(r.statusCode == 504, r.body)
      assert(ujson.read(r.body)("error")("code").str == "TIMEOUT")
      assert(ms < 4000L, s"the 300 ms sync timeout took $ms ms over HTTP")
    } finally { server.shutdown(); () }
  }

  test("R-P13-API-TIMEOUT: clients that stall mid-request do not block the health check") {
    // CLAUDE.md "Bounded by default" (timeouts). One handler thread, so one stalled client is
    // enough to show whether the transport bounds the time a client may take to send a request.
    // Each shape is tried on a fresh server; the health check must still answer within 10 s.
    val shapes = Vector(
      "partial headers" -> "GET /healthz HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Partial: ",
      "partial body" -> (s"POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\n$Key: $ApiKeyValue\r\n" +
        "Content-Type: application/json\r\nContent-Length: 100\r\n\r\n{\"question\""),
      "declared huge body, after its 413" ->
        (s"POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\n$Key: $ApiKeyValue\r\n" +
          "Content-Type: application/json\r\nContent-Length: 1000000000000\r\n\r\n{\"q\"")
    )
    val blocked = shapes.flatMap { case (what, text) =>
      withServer(
        "scholarchain.api.server.handler-threads = 1\nscholarchain.api.server.handler-queue-capacity = 4"
      ) { s =>
        val p = s.server.port
        val c = new RawConnection(p, 1000)
        val pool = Executors.newSingleThreadExecutor()
        try {
          c.send(text)
          Thread.sleep(300)
          val f = pool.submit(() => raw(p, "GET", "/healthz", Seq.empty))
          try {
            val r = f.get(10, TimeUnit.SECONDS)
            if (statusOf(r).contains(200)) None else Some(s"$what: /healthz -> ${r.take(100)}")
          } catch {
            case _: java.util.concurrent.TimeoutException =>
              Some(s"$what: GET /healthz got no answer in 10 s")
          }
        } finally { c.close(); pool.shutdownNow(); () }
      }
    }
    assert(
      blocked.isEmpty,
      "a stalled client holds the only handler thread:\n" + blocked.mkString("\n")
    )
  }

  // ------------------------------------------------------------------ SIGTERM drain

  test("R-P13-API-DRAIN: the hook refuses new connections and lets the in-flight request finish") {
    val s = start("scholarchain.api.runtime.shutdown.drain-seconds = 5")
    val p = s.server.port
    assert(s.hooks.size == 1, "exactly one shutdown hook is installed")
    val body = "{\"question\": 5" // completed below as {"question": 5}: a fast 400
    val c = new RawConnection(p, 15000)
    val pool = Executors.newSingleThreadExecutor()
    try {
      // The request is in flight: headers sent, the handler is reading a body that is not complete.
      c.send(
        s"POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n$Key: $ApiKeyValue\r\n" +
          s"Content-Type: application/json\r\nContent-Length: ${body.length + 1}\r\n\r\n$body"
      )
      Thread.sleep(300)
      val t0 = System.nanoTime()
      val stopping = pool.submit(s.hooks.head)
      assert(eventually(3000)(connectionRefused(p)), "new connections were accepted while draining")
      assert(!stopping.isDone, "the drain ended before the in-flight request finished")
      c.send("}") // the body completes; the handler answers at once (schema-invalid: 400)
      val r = c.readAll().fold(e => fail(s"the in-flight request got no response: $e"), identity)
      assert(statusOf(r).contains(400), r.take(400))
      assertTraced(r)
      stopping.get(15, TimeUnit.SECONDS)
      val ms = (System.nanoTime() - t0) / 1000000L
      assert(s.server.stopped)
      assert(ms < 5000L + 3000L, s"the drain took $ms ms for a 5 s budget")
      assert(connectionRefused(p))
    } finally { c.close(); pool.shutdownNow(); s.server.shutdown(); () }
  }

  test("R-P13-API-DRAIN: a stuck in-flight request is cut off at the drain budget, idempotently") {
    val s = start("scholarchain.api.runtime.shutdown.drain-seconds = 1")
    val c = new RawConnection(s.server.port, 15000)
    try {
      c.send(
        s"POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\n$Key: $ApiKeyValue\r\n" +
          "Content-Type: application/json\r\nContent-Length: 500\r\n\r\n{\"question\""
      )
      Thread.sleep(300)
      val t0 = System.nanoTime()
      s.hooks.head.run()
      val ms = (System.nanoTime() - t0) / 1000000L
      assert(s.server.stopped)
      assert(ms >= 800L && ms < 1000L + 4000L, s"a 1 s drain took $ms ms")
      // the stuck connection was closed by the server, not left open
      val t1 = System.nanoTime()
      c.readAll()
      assert((System.nanoTime() - t1) / 1000000L < 10000L)
      val t2 = System.nanoTime()
      s.hooks.head.run()
      assert((System.nanoTime() - t2) / 1000000L < 1000L, "a second SIGTERM drains again")
    } finally { c.close(); s.server.shutdown(); () }
  }

  test("R-P13-API-DRAIN: an idle server drains at once, not after the 20 s template budget") {
    val s = start()
    assert(statusOf(raw(s.server.port, "GET", "/healthz", Seq.empty)).contains(200))
    val t0 = System.nanoTime()
    s.hooks.head.run()
    val ms = (System.nanoTime() - t0) / 1000000L
    assert(s.server.stopped && ms < 5000L, s"$ms ms")
    assert(connectionRefused(s.server.port))
  }

  // ------------------------------------------------------------------ metrics

  test("R-P13-API-METRICS: /metrics is 404 like an unknown path while metrics are disabled") {
    withServer() { s =>
      val p = s.server.port
      val unknown = raw(p, "GET", "/no-such-ops-route", Seq.empty)
      Vector(Seq.empty, Seq(Key -> ApiKeyValue), Seq(Key -> WrongKey)).foreach { hs =>
        Vector("GET", "POST").foreach { m =>
          val r = raw(p, m, "/metrics", hs)
          assert(statusOf(r).contains(404), s"$m /metrics $hs: $r")
          assert(errorOf(r)("code").str == errorOf(unknown)("code").str, r)
          assertTraced(r)
          assert(!r.contains("# TYPE"), "Prometheus text served while disabled")
        }
      }
    }
  }

  test("R-P13-API-METRICS: control: enabled metrics need the key and serve Prometheus text") {
    withServer("scholarchain.api.metrics.enabled = true") { s =>
      val p = s.server.port
      assert(statusOf(raw(p, "GET", "/metrics", Seq.empty)).contains(401))
      val r = raw(p, "GET", "/metrics", Seq(Key -> ApiKeyValue))
      assert(statusOf(r).contains(200), r.take(400))
      assert(!r.contains(ApiKeyValue.take(16)))
    }
  }

  // ------------------------------------------------------------------ usage

  test("R-P13-API-USAGE: hostile command lines exit 2 before anything is built, bounded output") {
    val huge = "z" * (1 << 20)
    Vector(
      Vector("--config"),
      Vector("--config", ""),
      Vector("--config", "   "),
      Vector("--config", "a", "--config", "b"),
      Vector("--port", "8080"),
      Vector("--config=a"),
      Vector(huge),
      Vector("--config", Template.toString, "--execute")
    ).foreach { args =>
      val out = mutable.Buffer.empty[String]
      val b = new KitApiBackends
      val r = new ApiServerApp(Env, b, l => out += l, _ => ()).start(args)
      r.foreach(_.shutdown())
      assert(r == Left(ServerExit.Usage), s"${args.map(_.take(30))} -> $r")
      assert(b.obtained.isEmpty, b.obtained)
      assert(out.forall(_.length < 8192), "an over-long argument is echoed whole")
      assert(ujson.read(out.last)("status").str == "USAGE")
    }
  }
}
