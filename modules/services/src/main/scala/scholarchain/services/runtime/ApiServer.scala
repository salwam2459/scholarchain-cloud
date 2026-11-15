package scholarchain.services.runtime

import java.io.{FileDescriptor, FileOutputStream, PrintStream}
import java.time.Clock
import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import scholarchain.services.api.ApiApplication
import scholarchain.services.api.http.{IdGenerator, JdkHttpTransport}

/** What one graceful shutdown did. */
final case class ShutdownReport(
    httpLeftInFlight: Int,
    jobsLeftRunning: Int,
    elapsedMillis: Long
) {
  def clean: Boolean = httpLeftInFlight == 0 && jobsLeftRunning == 0
}

/**
 * A started API server: the application served on the JDK HTTP transport. [[shutdown]] is the
 * graceful path SIGTERM takes (through the JVM shutdown hook installed by [[ApiServerMain]]); it is
 * idempotent and bounded by `drainSeconds`:
 *
 *   1. the listener closes at once, so new connections are refused (on ECS the task was already
 *      deregistered from the load balancer before SIGTERM);
 *   1. HTTP exchanges in flight (including synchronous queries) finish and write their response,
 *      within the drain budget;
 *   1. accepted asynchronous query jobs still running or queued get the rest of the budget;
 *   1. the application (executor, probes, guard pools, job registry) and the adapters close.
 */
final class RunningServer private[runtime] (
    app: ApiApplication,
    transport: JdkHttpTransport,
    drainSeconds: Int,
    resources: Vector[AutoCloseable],
    nanoTime: () => Long
) {
  private val log = LoggerFactory.getLogger(classOf[RunningServer])
  private val started = new AtomicBoolean(false)
  private val done = new CountDownLatch(1)
  @volatile private var report: Option[ShutdownReport] = None

  def port: Int = transport.port

  /** True once [[shutdown]] has completed. */
  def stopped: Boolean = done.getCount == 0

  /** Blocks until [[shutdown]] has completed. */
  def awaitStopped(): Unit = done.await()

  /** Blocks at most `millis`; true when [[shutdown]] has completed. */
  def awaitStopped(millis: Long): Boolean = done.await(millis, TimeUnit.MILLISECONDS)

  private def jobs: Int =
    try app.runner.activeRuns + app.runner.queuedRuns
    catch { case NonFatal(_) => 0 }

  /** The longest a concurrent [[shutdown]] call waits for the first one to finish. */
  private[runtime] def waitBudgetMillis: Long =
    drainSeconds.toLong * 1000L + RunningServer.CloseBudgetMillis + RunningServer.PollMillis

  /**
   * The graceful stop, bounded whatever happens: at most `drainSeconds` of draining plus
   * [[RunningServer.CloseBudgetMillis]] of closing. An interrupt (for example the hook's thread
   * pool shut down) ends the drain at once and still closes everything; a close that blocks is
   * abandoned at the close budget. The first call always completes the stop, so a concurrent or
   * later call never waits past [[waitBudgetMillis]] (it then reports what is still in flight).
   */
  def shutdown(): ShutdownReport =
    if (!started.compareAndSet(false, true)) awaitFirst()
    else {
      val t0 = nanoTime()
      var interrupted = false
      try {
        val budgetNanos = drainSeconds.toLong * 1000000000L
        log.info(s"shutdown: draining (budget ${drainSeconds}s)")
        val http =
          try transport.drain(drainSeconds * 1000L)
          catch {
            case _: InterruptedException =>
              interrupted = true
              stopTransportNow()
              transport.inFlight
            case NonFatal(_) => stopTransportNow(); -1
          }
        try
          while (!interrupted && jobs > 0 && nanoTime() - t0 < budgetNanos)
            Thread.sleep(RunningServer.PollMillis)
        catch { case _: InterruptedException => interrupted = true }
        val left = jobs
        if (closeWithin(RunningServer.CloseBudgetMillis)) interrupted = true
        val r = ShutdownReport(math.max(http, 0), left, (nanoTime() - t0) / 1000000L)
        log.info(
          s"shutdown: done httpLeftInFlight=${r.httpLeftInFlight} jobsLeftRunning=${r.jobsLeftRunning} millis=${r.elapsedMillis}"
        )
        report = Some(r)
        r
      } finally {
        if (report.isEmpty)
          report = Some(
            ShutdownReport(
              math.max(transport.inFlight, 0),
              jobs,
              (nanoTime() - t0) / 1000000L
            )
          )
        done.countDown()
        if (interrupted) Thread.currentThread().interrupt()
      }
    }

  private def awaitFirst(): ShutdownReport = {
    val finished =
      try done.await(waitBudgetMillis, TimeUnit.MILLISECONDS)
      catch { case _: InterruptedException => Thread.currentThread().interrupt(); false }
    report match {
      case Some(r) if finished => r
      case _ =>
        log.warn("shutdown: the first stop did not finish within its budget")
        ShutdownReport(math.max(transport.inFlight, 0), jobs, waitBudgetMillis)
    }
  }

  private def stopTransportNow(): Unit =
    try transport.close()
    catch { case NonFatal(_) => () }

  /**
   * Closes the application and the adapters on a daemon thread, waiting at most `millis` (a close
   * that blocks longer is abandoned and logged). True when this thread was interrupted meanwhile.
   */
  private def closeWithin(millis: Long): Boolean = {
    val closer = new Thread(
      () => {
        try app.close()
        catch {
          case NonFatal(e) => log.warn(s"shutdown: close failed ${e.getClass.getName}")
        }
        resources.foreach(r =>
          try r.close()
          catch { case NonFatal(_) => () }
        )
      },
      "api-shutdown-close"
    )
    closer.setDaemon(true)
    closer.start()
    val interrupted =
      try { closer.join(millis); false }
      catch { case _: InterruptedException => true }
    if (closer.isAlive)
      log.warn(s"shutdown: closing did not finish within ${millis} ms; abandoned")
    interrupted
  }
}

object RunningServer {
  val PollMillis = 50L

  /**
   * How long closing the application and its adapters may take after the drain. The pools close
   * with `shutdownNow`, so this only matters when an adapter's close blocks.
   */
  val CloseBudgetMillis = 3000L
}

object ApiServer {

  /** Serves `app` on its configured host and port. */
  def start(
      app: ApiApplication,
      drainSeconds: Int,
      resources: Vector[AutoCloseable] = Vector.empty,
      nanoTime: () => Long = () => System.nanoTime()
  ): RunningServer =
    new RunningServer(app, app.serve(), drainSeconds, resources, nanoTime)

  /** Serves a composed application with its own drain budget and adapters. */
  def start(composed: ComposedApi): RunningServer =
    start(composed.app, composed.settings.runtime.drainSeconds, composed.resources)
}

/** The exit codes of [[ApiServerMain]] before or instead of serving. */
object ServerExit {

  /** Served and stopped through the graceful path (the JVM reports 143 after SIGTERM). */
  val Ok = 0

  /** An unexpected failure while starting (for example the port is in use). */
  val Failed = 1

  /** The command line is invalid. */
  val Usage = 2

  /** The configuration was refused; every problem is printed (never a configured value). */
  val ConfigRefused = 3
}

/**
 * The API server entry point logic, testable without a JVM exit: parses `[--config <file>]`, loads
 * and composes, starts serving, and installs the shutdown hook through `installHook`.
 */
final class ApiServerApp(
    env: Map[String, String],
    backends: ApiBackends,
    out: String => Unit,
    installHook: Runnable => Unit
) {
  def start(args: Vector[String]): Either[Int, RunningServer] =
    ApiServerApp.parse(args) match {
      case Left(problems) =>
        refuse("USAGE", problems :+ ApiServerApp.Usage); Left(ServerExit.Usage)
      case Right(config) =>
        ApiComposition.loadSettings(env, config).flatMap { s =>
          ApiComposition.compose(
            s,
            backends,
            IdGenerator.random,
            Clock.systemUTC(),
            () => System.nanoTime()
          )
        } match {
          case Left(problems) => refuse("REFUSED", problems); Left(ServerExit.ConfigRefused)
          case Right(composed) =>
            try {
              val server = ApiServer.start(composed)
              installHook(() => { server.shutdown(); () })
              out(
                ujson.write(
                  ujson.Obj(
                    "kind" -> "api-server",
                    "status" -> "SERVING",
                    "port" -> server.port,
                    "drainSeconds" -> composed.settings.runtime.drainSeconds,
                    "jobRegistry" -> composed.settings.api.jobs.registryMode.wire,
                    "llmProvider" -> composed.settings.runtime.llmProvider.wire
                  )
                )
              )
              Right(server)
            } catch {
              case NonFatal(e) =>
                composed.close()
                out(
                  ujson.write(
                    ujson.Obj(
                      "kind" -> "api-server",
                      "status" -> "FAILED",
                      "error" -> e.getClass.getName
                    )
                  )
                )
                Left(ServerExit.Failed)
            }
        }
    }

  private def refuse(status: String, problems: Vector[String]): Unit =
    out(
      ujson.write(
        ujson.Obj(
          "kind" -> "api-server",
          "status" -> status,
          "problems" -> ujson.Arr.from(problems.map(ujson.Str(_)))
        )
      )
    )
}

object ApiServerApp {
  val Usage = "usage: api-server-main [--config <file>]"

  def parse(args: Vector[String]): Either[Vector[String], Option[String]] =
    args match {
      case Vector()                                   => Right(None)
      case Vector("--config", f) if f.trim.nonEmpty   => Right(Some(f))
      case Vector("--config") | Vector("--config", _) => Left(Vector("--config needs a value"))
      case other => Left(other.map(a => s"unexpected argument '${a.take(64)}'"))
    }
}

/**
 * The executable: `scholarchain.services.runtime.ApiServerMain [--config <file>]`. It serves until
 * SIGTERM (or SIGINT), then drains within `scholarchain.api.runtime.shutdown.drain-seconds`. The
 * status line goes to standard output; logs go to standard error.
 */
object ApiServerMain {
  def main(args: Array[String]): Unit = {
    val stdout = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8")
    val app = new ApiServerApp(
      sys.env,
      SdkApiBackends,
      line => stdout.println(line),
      hook => Runtime.getRuntime.addShutdownHook(new Thread(hook, "api-shutdown"))
    )
    app.start(args.toVector) match {
      case Left(code)    => stdout.flush(); sys.exit(code)
      case Right(server) => server.awaitStopped()
    }
  }
}
