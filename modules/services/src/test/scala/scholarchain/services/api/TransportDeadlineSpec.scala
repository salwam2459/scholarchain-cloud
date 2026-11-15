package scholarchain.services.api

import java.io.{ByteArrayOutputStream, InputStream}
import java.net.{InetSocketAddress, Socket, SocketTimeoutException}
import java.nio.charset.StandardCharsets
import java.util.concurrent.{Executors, TimeUnit}

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.http.{ApiRequest, ApiResponse, JdkHttpTransport}

/**
 * Transport deadlines of the JDK HTTP server (Phase 13 repair of R-P13-API-TIMEOUT): a client that
 * stalls in its headers, in its body, or after the 413 of an oversized declared body is cut off at
 * its configured deadline, so one handler thread is enough to keep `/healthz` answering.
 */
class TransportDeadlineSpec extends AnyFunSuite {

  private val ReadMillis = 400L

  private def settings(linger: Long = 100L) = ServerSettings(
    host = "127.0.0.1",
    port = 0,
    backlog = 8,
    handlerThreads = 1,
    handlerQueueCapacity = 4,
    maxRequestBytes = 1024,
    requestReadTimeoutMillis = ReadMillis,
    responseWriteTimeoutMillis = ReadMillis,
    oversizeLingerMillis = linger,
    timeoutCheckMillis = 20L
  )

  /** 413 for an oversized body, otherwise 200 with the body length. */
  private val handler: ApiRequest => ApiResponse = r =>
    if (r.bodyOverLimit) ApiResponse.json(413, """{"error":{"code":"PAYLOAD_TOO_LARGE"}}""")
    else ApiResponse.json(200, s"""{"path":"${r.path}","bytes":${r.body.length}}""")

  private def withTransport[A](s: ServerSettings)(f: JdkHttpTransport => A): A = {
    val t = JdkHttpTransport.start(s, handler)
    try f(t)
    finally t.close()
  }

  final private class Raw(port: Int, soTimeoutMillis: Int) extends AutoCloseable {
    val socket = new Socket()
    socket.connect(new InetSocketAddress("127.0.0.1", port), 5000)
    socket.setSoTimeout(soTimeoutMillis)
    private val in: InputStream = socket.getInputStream
    def send(text: String): Unit = {
      socket.getOutputStream.write(text.getBytes(StandardCharsets.UTF_8))
      socket.getOutputStream.flush()
    }

    /** Everything until the server closes; None when the read timed out first. */
    def untilClosed(): Option[String] = {
      val buf = new ByteArrayOutputStream()
      val chunk = new Array[Byte](4096)
      try {
        var n = in.read(chunk)
        while (n >= 0) { buf.write(chunk, 0, n); n = in.read(chunk) }
        Some(buf.toString(StandardCharsets.UTF_8))
      } catch {
        case _: SocketTimeoutException => None
        case _: java.io.IOException    => Some(buf.toString(StandardCharsets.UTF_8))
      }
    }
    def close(): Unit = socket.close()
  }

  private def get(port: Int, path: String): String = {
    val c = new Raw(port, 10000)
    try {
      c.send(s"GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
      c.untilClosed().getOrElse(fail(s"GET $path: no answer"))
    } finally c.close()
  }

  private def healthWhileStalled(t: JdkHttpTransport, stall: String): (String, Long) = {
    val staller = new Raw(t.port, 10000)
    val pool = Executors.newSingleThreadExecutor()
    try {
      staller.send(stall)
      Thread.sleep(100)
      val t0 = System.nanoTime()
      val f = pool.submit(() => get(t.port, "/healthz"))
      val r = f.get(10, TimeUnit.SECONDS)
      (r, (System.nanoTime() - t0) / 1000000L)
    } finally { staller.close(); pool.shutdownNow(); () }
  }

  test("a client stalled in its headers is closed at the read deadline; /healthz is answered") {
    withTransport(settings()) { t =>
      val (r, ms) = healthWhileStalled(t, "GET /healthz HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Part: ")
      assert(r.startsWith("HTTP/1.1 200"), r)
      assert(ms < ReadMillis + 3000L, s"$ms ms")
      assert(t.timedOut >= 1L)
    }
  }

  test("a client stalled in its body is closed at the read deadline, and gets no response") {
    withTransport(settings()) { t =>
      val c = new Raw(t.port, 5000)
      try {
        val t0 = System.nanoTime()
        c.send(
          "POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 100\r\n\r\n{\"question\""
        )
        val got = c.untilClosed()
        val ms = (System.nanoTime() - t0) / 1000000L
        assert(got.contains(""), s"the stalled request got '$got'")
        assert(ms >= ReadMillis - 50L && ms < ReadMillis + 3000L, s"closed after $ms ms")
      } finally c.close()
      assert(get(t.port, "/healthz").startsWith("HTTP/1.1 200"))
      assert(t.timedOut == 1L)
    }
  }

  test("after the 413 of a huge declared body the connection closes; the body is never awaited") {
    withTransport(settings(linger = 100L)) { t =>
      val c = new Raw(t.port, 5000)
      try {
        val t0 = System.nanoTime()
        c.send(
          "POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
            "Content-Length: 1000000000000\r\n\r\n{\"q\""
        )
        val got = c.untilClosed().getOrElse(fail("the connection stayed open"))
        val ms = (System.nanoTime() - t0) / 1000000L
        assert(got.startsWith("HTTP/1.1 413"), got)
        assert(got.toLowerCase.contains("connection: close"), got)
        assert(ms < ReadMillis + 3000L, s"closed after $ms ms")
      } finally c.close()
      val (r, _) = healthWhileStalled(
        t,
        "POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 1000000000000\r\n\r\n{"
      )
      assert(r.startsWith("HTTP/1.1 200"), r)
    }
  }

  test("a client still sending a body far above the bound reads its whole 413 (no reset)") {
    // The tail is many times max-request-bytes; it is dropped within the linger, so the server
    // closes with nothing unread and the client gets the complete response, never a reset.
    withTransport(settings(linger = 2000L)) { t =>
      (1 to 5).foreach { i =>
        val body = "a" * (64 * 1024)
        val c = new Raw(t.port, 5000)
        try {
          c.send(
            s"POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: ${body.length}\r\n\r\n$body"
          )
          val got = c.untilClosed().getOrElse(fail(s"round $i: no answer"))
          assert(got.startsWith("HTTP/1.1 413"), s"round $i: '$got'")
          assert(got.endsWith("""{"error":{"code":"PAYLOAD_TOO_LARGE"}}"""), s"round $i: '$got'")
        } finally c.close()
      }
      assert(t.timedOut == 0L, "a body that ends within the linger is no timeout")
    }
  }

  test("with oversize-linger-millis = 0 the connection closes right after the 413") {
    withTransport(settings(linger = 0L)) { t =>
      val c = new Raw(t.port, 5000)
      try {
        c.send(
          "POST /v1/query HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 999999\r\n\r\n{\"q\""
        )
        val got = c.untilClosed().getOrElse(fail("the connection stayed open"))
        assert(got.startsWith("HTTP/1.1 413"), got)
      } finally c.close()
      assert(t.timedOut == 0L, "closing after a 413 is not a timeout")
    }
  }

  test("a slow client within the deadline is served, and keep-alive requests each get a deadline") {
    withTransport(settings()) { t =>
      val c = new Raw(t.port, 5000)
      try {
        val body = "{\"question\":\"q\"}"
        c.send(s"POST /p HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: ${body.length}\r\n\r\n")
        Thread.sleep(ReadMillis / 4)
        c.send(body.take(5))
        Thread.sleep(ReadMillis / 4)
        c.send(body.drop(5))
        // A second request on the same connection, after an idle pause longer than the deadline:
        // the deadline starts with each request, not with the connection.
        Thread.sleep(ReadMillis + 200L)
        c.send("GET /second HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n")
        val got = c.untilClosed().getOrElse(fail("no answer"))
        assert(got.split("HTTP/1.1 200").length == 3, got)
        assert(got.contains(s""""bytes":${body.length}"""), got)
        assert(got.contains("/second"), got)
      } finally c.close()
      assert(t.timedOut == 0L)
    }
  }

  test("the deadline settings are required, bounded, and cross-checked") {
    def load(over: String) =
      ApiSettings.fromConfig(
        ConfigFactory.parseString(configText(over)).resolve(),
        Map(KeyEnvVar -> TestKey)
      )
    val ok = load("").fold(e => fail(e.mkString("\n")), _._1.server)
    assert(ok.requestReadTimeoutMillis == 5000L && ok.responseWriteTimeoutMillis == 5000L)
    assert(ok.oversizeLingerMillis == 1000L && ok.timeoutCheckMillis == 100L)
    val bad = Vector(
      "scholarchain.api.server.request-read-timeout-millis = 0" -> "request-read-timeout-millis",
      "scholarchain.api.server.request-read-timeout-millis = 300001" -> "request-read-timeout-millis",
      "scholarchain.api.server.response-write-timeout-millis = 0" -> "response-write-timeout-millis",
      "scholarchain.api.server.oversize-linger-millis = -1" -> "oversize-linger-millis",
      "scholarchain.api.server.oversize-linger-millis = 6000" -> "oversize-linger-millis",
      "scholarchain.api.server.timeout-check-millis = 0" -> "timeout-check-millis",
      "scholarchain.api.server.timeout-check-millis = 6000" -> "timeout-check-millis",
      "scholarchain.api.server.request-read-timeout-millis = __UNSET__" ->
        "request-read-timeout-millis"
    )
    bad.foreach { case (line, key) =>
      val problems = load(line).left.getOrElse(fail(s"$line was accepted"))
      assert(problems.exists(_.contains(s"scholarchain.api.server.$key")), s"$line: $problems")
    }
  }
}
