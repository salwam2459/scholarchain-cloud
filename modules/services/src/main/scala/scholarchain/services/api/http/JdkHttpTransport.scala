package scholarchain.services.api.http

import java.io.{ByteArrayOutputStream, InputStream}
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.{ArrayBlockingQueue, ThreadFactory, ThreadPoolExecutor, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.sun.net.httpserver.{HttpExchange, HttpServer}

import scholarchain.services.api.ServerSettings

/**
 * The HTTP transport on the JDK's built-in server (`com.sun.net.httpserver`, module
 * `jdk.httpserver`; no extra library). It only converts between [[HttpExchange]] and
 * [[ApiRequest]]/[[ApiResponse]] and enforces the body bound; all behavior is in [[Router]].
 *
 * Requests run on a bounded pool (`handler-threads`, queue `handler-queue-capacity`); when both are
 * full the connection is refused by the server instead of queueing without bound. A body larger
 * than `max-request-bytes` is not read past the bound: the request reaches the router with
 * `bodyOverLimit` set and an empty body, and the router answers 413.
 */
final class JdkHttpTransport private (server: HttpServer, pool: ThreadPoolExecutor)
    extends AutoCloseable {
  def port: Int = server.getAddress.getPort

  def close(): Unit = {
    server.stop(0)
    pool.shutdownNow()
    ()
  }
}

object JdkHttpTransport {

  def start(settings: ServerSettings, handle: ApiRequest => ApiResponse): JdkHttpTransport = {
    val server =
      HttpServer.create(new InetSocketAddress(settings.host, settings.port), settings.backlog)
    val n = new AtomicInteger()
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
    server.setExecutor(pool)
    server.createContext("/", (ex: HttpExchange) => exchange(ex, settings.maxRequestBytes, handle))
    server.start()
    new JdkHttpTransport(server, pool)
  }

  private def exchange(
      ex: HttpExchange,
      maxBytes: Int,
      handle: ApiRequest => ApiResponse
  ): Unit =
    try {
      val headers = ex.getRequestHeaders.asScala.toMap.map { case (k, v) =>
        k.toLowerCase -> v.asScala.toVector
      }
      val declared =
        headers.get("content-length").flatMap(_.headOption).flatMap(_.trim.toLongOption)
      val body =
        if (declared.exists(_ > maxBytes)) None else readBounded(ex.getRequestBody, maxBytes)
      val req = ApiRequest(
        ex.getRequestMethod,
        ex.getRequestURI.getRawPath,
        headers,
        body.getOrElse(Array.emptyByteArray),
        bodyOverLimit = body.isEmpty,
        query = Option(ex.getRequestURI.getRawQuery).getOrElse("")
      )
      write(ex, handle(req))
    } catch {
      case NonFatal(_) => ex.close()
    } finally ex.close()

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

  private def write(ex: HttpExchange, resp: ApiResponse): Unit = {
    val bytes = resp.body.getBytes(StandardCharsets.UTF_8)
    resp.headers.foreach { case (k, v) => ex.getResponseHeaders.add(k, v) }
    ex.sendResponseHeaders(resp.status, if (bytes.isEmpty) -1L else bytes.length.toLong)
    if (bytes.nonEmpty) {
      val os = ex.getResponseBody
      os.write(bytes)
      os.close()
    }
  }
}
