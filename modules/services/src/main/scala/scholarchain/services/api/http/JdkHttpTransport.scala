package scholarchain.services.api.http

import java.io.{ByteArrayOutputStream, InputStream, IOException}
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ArrayBlockingQueue, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.services.api.ServerSettings

/**
 * The HTTP transport on the JDK's built-in server (`com.sun.net.httpserver`, module
 * `jdk.httpserver`; no extra library). It only converts between [[HttpExchange]] and
 * [[ApiRequest]]/[[ApiResponse]] and enforces the body bound and the transport deadlines; all
 * behavior is in [[Router]].
 *
 * Requests run on a bounded pool (`handler-threads`, queue `handler-queue-capacity`); when both are
 * full the connection is refused by the server instead of queueing without bound.
 *
 * Deadlines ([[RequestDeadlines]]): a client has `request-read-timeout-millis` to send its request
 * line, headers, and body, and a response is written within `response-write-timeout-millis`; past
 * either, the connection is closed and the handler thread is free again. So a stalled client cannot
 * hold the pool and `/healthz` stays answerable.
 *
 * A body larger than `max-request-bytes` is not read past the bound: the request reaches the router
 * with `bodyOverLimit` set and an empty body, and the router answers 413. The 413 carries
 * `Connection: close`; after it, the rest of the body is read and dropped for at most
 * `oversize-linger-millis` (a deadline, so a stalled or endless body is cut off there; this keeps a
 * client that is still sending from being reset before it reads the 413; 0 skips it), and then the
 * connection is closed. A declared body is never awaited past that deadline.
 */
final class JdkHttpTransport private (
    server: HttpServer,
    pool: ThreadPoolExecutor,
    active: AtomicInteger,
    deadlines: RequestDeadlines
) extends AutoCloseable {
  def port: Int = server.getAddress.getPort

  /** HTTP exchanges being handled or written right now. */
  def inFlight: Int = active.get()

  /** Exchanges closed so far because a client exceeded a transport deadline. */
  def timedOut: Long = deadlines.expired

  /** Stops at once: the listener and every open connection close, handlers are interrupted. */
  def close(): Unit = {
    server.stop(0)
    pool.shutdownNow()
    deadlines.close()
    ()
  }

  /**
   * Graceful stop within `graceMillis`: the listener closes at once (new connections are refused),
   * exchanges in flight may finish and write their response, and as soon as none is left (or the
   * grace has passed) every connection, idle keep-alive ones included, closes and the handler pool
   * stops. Returns the exchanges still in flight when the grace ended (0 when all finished).
   *
   * `HttpServer.stop(delay)` closes the listener first and then waits up to `delay` seconds, but it
   * keeps waiting while idle keep-alive connections are open; so it runs on its own thread, this
   * method watches the in-flight count, and a second `stop(0)` ends the wait early.
   */
  def drain(graceMillis: Long): Int = {
    val grace = math.max(0L, graceMillis)
    val stopper = new Thread(
      () => server.stop(math.max(1L, (grace + 999L) / 1000L).toInt),
      "api-http-drain"
    )
    stopper.setDaemon(true)
    stopper.start()
    val deadline = System.nanoTime() + grace * 1000000L
    while (active.get() > 0 && System.nanoTime() < deadline)
      Thread.sleep(JdkHttpTransport.DrainPollMillis)
    val left = active.get()
    server.stop(0)
    stopper.join(JdkHttpTransport.PoolStopMillis)
    pool.shutdown()
    if (!pool.awaitTermination(JdkHttpTransport.PoolStopMillis, TimeUnit.MILLISECONDS))
      pool.shutdownNow()
    deadlines.close()
    left
  }
}

object JdkHttpTransport {

  /** How long the handler pool may take to stop after the HTTP server stopped. */
  val PoolStopMillis = 200L

  /** How often a graceful stop checks the in-flight count. */
  val DrainPollMillis = 20L

  /**
   * Thrown out of the handler to make the server close the connection without draining the rest of
   * the request body (the server closes a connection whose handler failed before the response was
   * complete).
   */
  final private class CloseConnection(why: String) extends IOException(why)

  def start(settings: ServerSettings, handle: ApiRequest => ApiResponse): JdkHttpTransport = {
    val server =
      HttpServer.create(new InetSocketAddress(settings.host, settings.port), settings.backlog)
    val n = new AtomicInteger()
    val active = new AtomicInteger()
    val pool = new ThreadPoolExecutor(
      settings.handlerThreads,
      settings.handlerThreads,
      0L,
      TimeUnit.MILLISECONDS,
      new ArrayBlockingQueue[Runnable](settings.handlerQueueCapacity),
      new ThreadFactory {
        def newThread(r: Runnable): Thread = {
          val t = new Thread(r, s"api-http-${n.incrementAndGet()}")
          t.setDaemon(true)
          t
        }
      },
      new ThreadPoolExecutor.AbortPolicy()
    )
    val deadlines = new RequestDeadlines(
      settings.requestReadTimeoutMillis,
      settings.responseWriteTimeoutMillis,
      settings.timeoutCheckMillis
    )
    server.setExecutor(deadlines.wrap(pool))
    server.createContext(
      "/",
      (ex: HttpExchange) => {
        active.incrementAndGet()
        try exchange(ex, settings, deadlines, handle)
        finally { active.decrementAndGet(); () }
      }
    )
    server.start()
    new JdkHttpTransport(server, pool, active, deadlines)
  }

  /**
   * One exchange. Any failure (a deadline passed, the client went away, the body is over the bound)
   * leaves this method by an exception before the response is complete, so the server closes the
   * connection instead of reusing or draining it.
   */
  private def exchange(
      ex: HttpExchange,
      settings: ServerSettings,
      deadlines: RequestDeadlines,
      handle: ApiRequest => ApiResponse
  ): Unit = {
    val d = deadlines.exchange()
    val maxBytes = settings.maxRequestBytes
    val headers = ex.getRequestHeaders.asScala.toMap.map { case (k, v) =>
      k.toLowerCase -> v.asScala.toVector
    }
    val declared =
      headers.get("content-length").flatMap(_.headOption).flatMap(_.trim.toLongOption)
    // Read phase (started when the server began reading the request line).
    val body =
      if (declared.exists(_ > maxBytes)) None else readBounded(ex.getRequestBody, maxBytes)
    if (!deadlines.handling(d)) throw new CloseConnection("request read deadline passed")
    val req = ApiRequest(
      ex.getRequestMethod,
      ex.getRequestURI.getRawPath,
      headers,
      body.getOrElse(Array.emptyByteArray),
      bodyOverLimit = body.isEmpty,
      query = Option(ex.getRequestURI.getRawQuery).getOrElse("")
    )
    val resp = handle(req)
    if (!deadlines.writing(d)) throw new CloseConnection("request timed out")
    body match {
      case Some(_) =>
        write(ex, resp)
        ex.close()
      case None =>
        // 413: answer, drop the tail until the linger deadline at most, then close.
        ex.getResponseHeaders.set("Connection", "close")
        write(ex, resp, closeBody = false)
        if (settings.oversizeLingerMillis > 0 && deadlines.within(d, settings.oversizeLingerMillis))
          discard(ex.getRequestBody)
        throw new CloseConnection("request body above max-request-bytes")
    }
  }

  private def readBounded(in: InputStream, maxBytes: Int): Option[Array[Byte]] = {
    val out = new ByteArrayOutputStream()
    val buf = new Array[Byte](8192)
    var total = 0L
    var n = in.read(buf)
    while (n >= 0 && total <= maxBytes) {
      total += n
      if (total <= maxBytes) out.write(buf, 0, n)
      if (total <= maxBytes) n = in.read(buf)
    }
    if (total > maxBytes) None else Some(out.toByteArray)
  }

  /**
   * Reads and drops the body until its end. Bounded by the exchange deadline: the watchdog closes
   * the connection at `oversize-linger-millis`, which ends the read with an exception.
   */
  private def discard(in: InputStream): Unit = {
    val buf = new Array[Byte](8192)
    while (in.read(buf) >= 0) ()
  }

  private def write(ex: HttpExchange, resp: ApiResponse, closeBody: Boolean = true): Unit = {
    val bytes = resp.body.getBytes(StandardCharsets.UTF_8)
    resp.headers.foreach { case (k, v) => ex.getResponseHeaders.add(k, v) }
    ex.sendResponseHeaders(resp.status, if (bytes.isEmpty) -1L else bytes.length.toLong)
    val os = ex.getResponseBody
    if (bytes.nonEmpty) os.write(bytes)
    if (closeBody) { if (bytes.nonEmpty) os.close() }
    else os.flush()
  }
}
