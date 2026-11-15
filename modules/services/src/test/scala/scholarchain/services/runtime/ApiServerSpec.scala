package scholarchain.services.runtime

import java.net.{ConnectException, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import java.util.concurrent.{Executors, TimeUnit}

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.services.api.{ApiTestSupport, TestApi}
import scholarchain.services.runtime.RuntimeTestSupport.*

/** The runnable API server: composition from configuration, bind, serve, and graceful stop. */
class ApiServerSpec extends AnyFunSuite {

  private def app(env: Map[String, String], backends: ApiBackends = new FakeApiBackends) = {
    val out = mutable.Buffer.empty[String]
    val hooks = mutable.Buffer.empty[Runnable]
    val a = new ApiServerApp(env, backends, line => out += line, h => hooks += h)
    (a, out, hooks)
  }

  test("starts from the packaged template on an ephemeral port and serves the ops routes") {
    val backends = new FakeApiBackends
    val (a, out, hooks) = app(Env, backends)
    val server = a.start(Vector.empty).fold(c => fail(s"exit $c: ${out.mkString}"), identity)
    try {
      assert(server.port > 0)
      val status = ujson.read(out.head)
      assert(status("status").str == "SERVING" && status("port").num.toInt == server.port)
      assert(status("jobRegistry").str == "durable")
      assert(backends.calls.contains("jobRegistry:test-JobRegistry"))
      assert(backends.calls.contains("titan") && backends.calls.contains("graph"))
      val h = http(server.port, "/healthz")
      assert(h.statusCode == 200, h.body)
      assert(h.headers.firstValue("X-Trace-Id").isPresent)
      val r = http(server.port, "/readyz")
      assert(r.statusCode == 200, r.body)
      assert(ujson.read(r.body)("jobRegistry").str == "durable")
      assert(http(server.port, "/metrics").statusCode == 404) // metrics.enabled = false
      val unauth = http(server.port, "/v1/graph/nodes/x")
      assert(unauth.statusCode == 401 && !unauth.body.contains(ApiKeyValue))
      val authed = http(server.port, "/v1/explain/q-unknown", "X-Api-Key" -> ApiKeyValue)
      assert(
        authed.statusCode == 404 && ujson
          .read(authed.body)("error")("code")
          .str == "QUERY_NOT_FOUND"
      )
      assert(hooks.size == 1)
    } finally server.shutdown()
    assert(!out.mkString.contains(ApiKeyValue))
  }

  test("the installed shutdown hook (the SIGTERM path) stops the server and closes the port") {
    val (a, out, hooks) = app(Env)
    val server = a.start(Vector.empty).fold(c => fail(s"exit $c: ${out.mkString}"), identity)
    val port = server.port
    assert(http(port, "/healthz").statusCode == 200)
    val t0 = System.nanoTime()
    hooks.head.run()
    val millis = (System.nanoTime() - t0) / 1000000L
    // idle: the drain ends as soon as nothing is in flight, not after the 20 s budget
    assert(millis < 5000L, s"$millis ms")
    assert(server.stopped)
    intercept[ConnectException](http(port, "/healthz"))
  }

  test("usage and configuration problems exit with their codes before anything is built") {
    val forbidden = new FakeApiBackends
    val (a, out, _) = app(Env, forbidden)
    assert(a.start(Vector("--port", "1")) == Left(ServerExit.Usage))
    assert(a.start(Vector("--config")) == Left(ServerExit.Usage))
    val (b, out2, _) = app(Env - "SCHOLARCHAIN_API_KEY", forbidden)
    assert(b.start(Vector.empty) == Left(ServerExit.ConfigRefused))
    assert(ujson.read(out2.last)("problems").arr.exists(_.str.contains("SCHOLARCHAIN_API_KEY")))
    val (c, out3, _) = app(Env + ("SCHOLARCHAIN_API_KEY" -> "short"), forbidden)
    assert(c.start(Vector.empty) == Left(ServerExit.ConfigRefused))
    assert(!out3.mkString.contains("\"short\""))
    val (d, _, _) = app(Env - "SCHOLARCHAIN_CONFIG_FILE", forbidden)
    assert(d.start(Vector.empty) == Left(ServerExit.ConfigRefused))
    assert(forbidden.calls.isEmpty, forbidden.calls)
    assert(out.size == 2)
  }

  test("a port already in use is a start failure (exit 1), with the adapters closed") {
    val (a, out, _) = app(Env)
    val first = a.start(Vector.empty).toOption.get
    try {
      val (b, out2, _) = app(Env + ("SCHOLARCHAIN_API_PORT" -> first.port.toString))
      assert(b.start(Vector.empty) == Left(ServerExit.Failed))
      assert(ujson.read(out2.last)("status").str == "FAILED")
    } finally first.shutdown()
    assert(out.nonEmpty)
  }

  private def postQuery(port: Int): HttpResponse[String] =
    HttpClient
      .newBuilder()
      .connectTimeout(Duration.ofSeconds(5))
      .build()
      .send(
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:$port/v1/query"))
          .timeout(Duration.ofSeconds(30))
          .header("Content-Type", "application/json")
          .header("X-Api-Key", ApiTestSupport.TestKey)
          .POST(
            HttpRequest.BodyPublishers
              .ofString("""{"question":"Who are the coauthors of Hub Researcher?"}""")
          )
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )

  test("graceful shutdown: new connections are refused, the in-flight query finishes with 200") {
    val api = new TestApi()
    val gate = api.workflow.block()
    val server = ApiServer.start(api.app, drainSeconds = 10)
    val port = server.port
    val pool = Executors.newFixedThreadPool(2)
    try {
      val inFlight = pool.submit(() => postQuery(port))
      assert(api.workflow.started.tryAcquire(10, TimeUnit.SECONDS), "the query never started")
      val stopping = pool.submit(() => server.shutdown())
      // the listener closes at once, while the query is still running
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      var refused = false
      while (!refused && System.nanoTime() < deadline)
        try { http(port, "/healthz"); Thread.sleep(20) }
        catch { case _: java.io.IOException => refused = true }
      assert(refused, "new connections were still accepted while draining")
      assert(!stopping.isDone)
      gate.countDown()
      val r = inFlight.get(20, TimeUnit.SECONDS)
      assert(r.statusCode == 200, r.body)
      val report = stopping.get(20, TimeUnit.SECONDS)
      assert(report.clean, report)
      assert(report.elapsedMillis < 10000L)
    } finally {
      gate.countDown()
      pool.shutdownNow()
      server.shutdown()
    }
  }

  test("graceful shutdown is bounded: a stuck request is cut off after the drain budget") {
    val api = new TestApi()
    val gate = api.workflow.block()
    val server = ApiServer.start(api.app, drainSeconds = 1)
    val pool = Executors.newFixedThreadPool(1)
    try {
      pool.submit(() => postQuery(server.port))
      assert(api.workflow.started.tryAcquire(10, TimeUnit.SECONDS), "the query never started")
      val t0 = System.nanoTime()
      val report = server.shutdown()
      val millis = (System.nanoTime() - t0) / 1000000L
      assert(!report.clean, report)
      assert(millis >= 900L && millis < 5000L, s"$millis ms")
      assert(server.shutdown() == report) // idempotent
    } finally {
      gate.countDown()
      pool.shutdownNow()
    }
  }

  /** Runs `server.shutdown()` on its own thread; None when it did not return within `millis`. */
  private def shutdownWithin(server: RunningServer, millis: Long): Option[ShutdownReport] = {
    val pool = Executors.newSingleThreadExecutor()
    try Some(pool.submit(() => server.shutdown()).get(millis, TimeUnit.MILLISECONDS))
    catch { case _: java.util.concurrent.TimeoutException => None }
    finally { pool.shutdownNow(); () }
  }

  test("R-P13-API-DRAIN: an interrupted drain still stops the server; a later call never hangs") {
    val api = new TestApi()
    val gate = api.workflow.block()
    val server = ApiServer.start(api.app, drainSeconds = 20)
    val pool = Executors.newFixedThreadPool(2)
    try {
      pool.submit(() => postQuery(server.port))
      assert(api.workflow.started.tryAcquire(10, TimeUnit.SECONDS), "the query never started")
      val stopping = pool.submit(() => server.shutdown())
      Thread.sleep(300) // the hook thread is now waiting inside the drain
      val t0 = System.nanoTime()
      stopping.cancel(true) // what shutting down the hook's pool does: interrupt the drain
      // Before the fix the interrupt escaped the drain, the stop never completed, and every later
      // call waited on it forever (the hang seen in RunningServer.shutdown).
      val later = shutdownWithin(server, 10000L)
      val millis = (System.nanoTime() - t0) / 1000000L
      assert(later.isDefined, "a later shutdown() hung after an interrupted drain")
      assert(server.stopped)
      assert(millis < 5000L, s"the interrupted drain took $millis ms (20 s budget)")
      intercept[java.io.IOException](http(server.port, "/healthz"))
    } finally {
      gate.countDown()
      pool.shutdownNow()
      shutdownWithin(server, 10000L)
      ()
    }
  }

  test("R-P13-API-DRAIN: a blocking adapter close is abandoned at the close budget") {
    val api = new TestApi()
    val release = new java.util.concurrent.CountDownLatch(1)
    val stuck: AutoCloseable = () => { release.await(); () }
    val server = ApiServer.start(api.app, drainSeconds = 1, resources = Vector(stuck))
    try {
      val t0 = System.nanoTime()
      val first = shutdownWithin(server, 1000L + RunningServer.CloseBudgetMillis + 5000L)
      val millis = (System.nanoTime() - t0) / 1000000L
      assert(first.isDefined, "shutdown() blocked on an adapter's close")
      assert(millis < 1000L + RunningServer.CloseBudgetMillis + 2000L, s"$millis ms")
      assert(server.stopped)
      val again = shutdownWithin(server, 1000L)
      assert(again == first, "a second call returns the first report at once")
      assert(server.waitBudgetMillis <= 1000L + RunningServer.CloseBudgetMillis + 1000L)
    } finally { release.countDown(); () }
  }
}
