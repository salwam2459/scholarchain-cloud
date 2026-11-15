package scholarchain.services.api.http

import java.util.concurrent.{
  ConcurrentHashMap,
  Executor,
  Executors,
  ScheduledExecutorService,
  ThreadFactory,
  TimeUnit
}
import java.util.concurrent.atomic.AtomicLong

/**
 * Transport deadlines of the JDK HTTP server (Phase 13, finding R-P13-API-TIMEOUT): a client may
 * take at most `readTimeoutMillis` to send its request (line, headers, and body) and the server
 * spends at most `writeTimeoutMillis` writing a response, so a stalled client (slowloris) holds a
 * handler thread for a bounded time only.
 *
 * Why this shape: `com.sun.net.httpserver` reads the request line and headers on the executor
 * thread, before any handler runs, with no time limit. Its only knobs (`sun.net.httpserver.
 * maxReqTime` and `maxRspTime`) are system properties read once per JVM into static fields, so they
 * cannot be configured per server, and they are fixed by whichever server starts first in the JVM.
 * So the server's executor is wrapped instead: every exchange the server submits runs under an
 * [[ExchangeDeadline]] that starts in its read phase. A single watchdog thread checks the open
 * deadlines every `checkMillis`; when one has passed, it interrupts that exchange's thread. The
 * server's connections are blocking NIO `SocketChannel`s (interruptible channels), so the blocked
 * read or write fails with `ClosedByInterruptException`, the channel closes, and the server closes
 * the connection. The thread then returns to the pool.
 *
 * Phases are switched by the handler on the exchange's own thread under the deadline's lock, and
 * the watchdog interrupts only under the same lock and only a deadline that is still open, so an
 * interrupt never reaches the router (which has its own timeouts) or a later exchange that reuses
 * the thread.
 */
final class RequestDeadlines(
    readTimeoutMillis: Long,
    writeTimeoutMillis: Long,
    checkMillis: Long,
    nanoTime: () => Long = () => System.nanoTime()
) extends AutoCloseable {

  private val open = ConcurrentHashMap.newKeySet[ExchangeDeadline]()
  private val current = new ThreadLocal[ExchangeDeadline]

  private val watchdog: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor(new ThreadFactory {
      def newThread(r: Runnable): Thread = {
        val t = new Thread(r, "api-http-deadlines")
        t.setDaemon(true)
        t
      }
    })
  watchdog.scheduleAtFixedRate(() => expire(), checkMillis, checkMillis, TimeUnit.MILLISECONDS)

  private val expiredCount = new AtomicLong()

  /** Exchanges timed out so far (closed by the watchdog). */
  def expired: Long = expiredCount.get()

  /** Interrupts every open exchange whose deadline has passed. */
  private[http] def expire(): Unit = {
    val now = nanoTime()
    open.forEach { d =>
      if (d.expireIfDue(now)) { expiredCount.incrementAndGet(); () }
    }
  }

  /** Wraps `pool` so that every exchange runs under a deadline that starts in its read phase. */
  def wrap(pool: Executor): Executor = (task: Runnable) =>
    pool.execute(() => {
      val d = new ExchangeDeadline(Thread.currentThread(), nanoTime() + millis(readTimeoutMillis))
      open.add(d)
      current.set(d)
      try task.run()
      finally {
        d.finish()
        open.remove(d)
        current.remove()
        Thread.interrupted() // a late interrupt never leaks into the next exchange
        ()
      }
    })

  private def millis(m: Long): Long = TimeUnit.MILLISECONDS.toNanos(m)

  /** The deadline of the exchange running on this thread (a free one outside the server). */
  def exchange(): ExchangeDeadline =
    Option(current.get()).getOrElse(ExchangeDeadline.unbounded)

  /** Ends the read phase: the router runs with no transport deadline. False when already late. */
  def handling(d: ExchangeDeadline): Boolean = d.enter(Long.MaxValue, unbounded = true)

  /** Starts the write phase. False when the exchange already timed out. */
  def writing(d: ExchangeDeadline): Boolean = d.enter(nanoTime() + millis(writeTimeoutMillis))

  /** Starts a phase of at most `ms` from now. False when the exchange already timed out. */
  def within(d: ExchangeDeadline, ms: Long): Boolean = d.enter(nanoTime() + millis(ms))

  def close(): Unit = { watchdog.shutdownNow(); () }
}

/** The deadline of one exchange; its methods are called under its own lock. */
final class ExchangeDeadline private[http] (thread: Thread, initialDeadline: Long) {
  private var deadline = initialDeadline
  private var unbounded = false
  private var finished = false
  private var timedOut = false

  /** True once the watchdog closed this exchange. */
  def expired: Boolean = synchronized(timedOut)

  private[http] def enter(newDeadline: Long, unbounded: Boolean = false): Boolean = synchronized {
    if (timedOut || finished) false
    else {
      deadline = newDeadline
      this.unbounded = unbounded
      true
    }
  }

  private[http] def finish(): Unit = synchronized { finished = true }

  private[http] def expireIfDue(now: Long): Boolean = synchronized {
    if (finished || timedOut || unbounded || now - deadline < 0) false
    else {
      timedOut = true
      if (thread ne null) thread.interrupt()
      true
    }
  }
}

object ExchangeDeadline {

  /** For code that runs outside the server's executor: never expires. */
  private[http] def unbounded: ExchangeDeadline = {
    val d = new ExchangeDeadline(null, Long.MaxValue)
    d.enter(Long.MaxValue, unbounded = true)
    d
  }
}
