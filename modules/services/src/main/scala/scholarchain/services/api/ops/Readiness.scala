package scholarchain.services.api.ops

import java.util.concurrent.{
  ArrayBlockingQueue,
  Callable,
  Future,
  RejectedExecutionException,
  ThreadPoolExecutor,
  TimeoutException,
  TimeUnit
}
import java.util.concurrent.atomic.AtomicInteger

import scala.util.control.NonFatal

import upickle.default.{macroRW, ReadWriter}

import scholarchain.core.{IdNamespace, ResearcherId, StableId}
import scholarchain.services.api.{DownstreamFailure, DownstreamGuard}
import scholarchain.services.api.jobs.{JobRunner, RegistryJobs, StoredAnswers}
import scholarchain.services.api.query.QueryWorkflow
import scholarchain.storage.ports.{
  AuditLookupError,
  EvidenceLookupPort,
  GraphExplorationPort,
  JobRegistry,
  QueryAuditLookupPort,
  RegistryError
}

/**
 * One readiness probe of a dependency: a bounded, cheap call whose failure is a closed reason code
 * (never a store message). Probes call ports directly, not through the guard, so readiness traffic
 * never opens a circuit; an open circuit is reported separately.
 */
trait ReadinessCheck {
  def name: String
  def probe(timeoutMillis: Long): Either[String, Unit]
}

object ReadinessCheck {
  def apply(n: String)(f: Long => Either[String, Unit]): ReadinessCheck = new ReadinessCheck {
    val name: String = n
    def probe(timeoutMillis: Long): Either[String, Unit] = f(timeoutMillis)
  }

  /** The closed reason code of a dependency failure. */
  def reason(f: DownstreamFailure): String = f match {
    case _: DownstreamFailure.Unavailable => "UNAVAILABLE"
    case _: DownstreamFailure.Failed      => "FAILED"
    case _: DownstreamFailure.TimedOut    => "TIMEOUT"
    case _: DownstreamFailure.CircuitOpen => "CIRCUIT_OPEN"
  }
}

/**
 * The standard probes over the API's ports. Each reads a fixed sentinel key that never exists (a
 * miss is a successful, cheap read): the workflow's own check, `evidence-bundle-store` (GetItem of
 * a sentinel bundle), `evidence-lookup` (a sentinel evidence ID), and `graph-exploration` (a
 * sentinel researcher node, under the probe deadline), and `query-audit-lookup` (a sentinel query
 * ID), and `job-registry` (a GetItem of a sentinel job ID). A store failure, timeout, or malformed
 * answer is DOWN; a refusal of the sentinel's parameters is a contract break and DOWN too.
 */
object ReadinessChecks {
  private def id(ns: String): String =
    StableId.derive(ns, Vector("scholarchain-readiness-probe")).fold(e => sys.error(e), identity)

  val SentinelQueryId = "readiness-probe"
  val SentinelBundleId: String = id(IdNamespace.EvidenceBundle)
  val SentinelEvidenceId: String = id(IdNamespace.Evidence)
  val SentinelResearcherId: String =
    ResearcherId.identity("readiness-probe", "readiness-probe").fold(e => sys.error(e), identity)

  def standard(
      workflow: QueryWorkflow,
      answers: StoredAnswers,
      evidence: EvidenceLookupPort,
      graph: GraphExplorationPort,
      audits: QueryAuditLookupPort,
      registry: JobRegistry,
      clock: java.time.Clock
  ): Vector[ReadinessCheck] = {
    def read[A](dep: String, r: => Either[scholarchain.storage.ports.CollaborationReadError, A]) =
      DownstreamFailure.ofRead(dep, r) match {
        case Left(f)         => Left(ReadinessCheck.reason(f))
        case Right(Left(_))  => Left("REFUSED")
        case Right(Right(_)) => Right(())
      }
    Vector(
      ReadinessCheck(JobRunner.WorkflowDependency)(_ => workflow.ready()),
      ReadinessCheck("evidence-bundle-store")(_ =>
        answers
          .find(SentinelQueryId, SentinelBundleId)
          .left
          .map(e => ReadinessCheck.reason(DownstreamFailure.ofStorage("evidence-bundle-store", e)))
          .map(_ => ())
      ),
      ReadinessCheck("evidence-lookup")(_ =>
        read("evidence-lookup", evidence.evidence(SentinelEvidenceId))
      ),
      ReadinessCheck("graph-exploration")(t =>
        read(
          "graph-exploration",
          graph.node(SentinelResearcherId, Some(math.min(t, graph.limits.timeoutMillis)))
        )
      ),
      ReadinessCheck("query-audit-lookup")(_ =>
        audits.getByQueryId(SentinelQueryId) match {
          case Right(_) => Right(())
          case Left(AuditLookupError.Store(e)) =>
            Left(ReadinessCheck.reason(DownstreamFailure.ofStorage("query-audit-lookup", e)))
          case Left(_) => Left("REFUSED")
        }
      ),
      ReadinessCheck(RegistryJobs.Dependency)(_ =>
        registry.getJob(SentinelQueryId, clock.instant()) match {
          case Right(_)                            => Right(())
          case Left(_: RegistryError.Timeout)      => Left("TIMEOUT")
          case Left(_: RegistryError.Throttled)    => Left("UNAVAILABLE")
          case Left(_: RegistryError.StoreFailure) => Left("FAILED")
          case Left(_)                             => Left("REFUSED")
        }
      )
    )
  }
}

final case class CheckView(name: String, status: String, reason: Option[String])

object CheckView {
  implicit val rw: ReadWriter[CheckView] = macroRW
}

final case class ExecutorView(saturated: Boolean, activeRuns: Int, queuedRuns: Int)

object ExecutorView {
  implicit val rw: ReadWriter[ExecutorView] = macroRW
}

/**
 * The `/readyz` body (`readiness-v2`, which added `jobRegistry` to the retired `readiness-v1`):
 * READY only when every probe is UP, no circuit is open, and the query executor is not saturated.
 * It holds names, closed codes, and counts only. `jobRegistry` is the configured registry mode
 * (`durable` or `in-process-local`, a closed token from `scholarchain.api.jobs.registry-mode`), so
 * an operator sees a single-process registry.
 */
final case class ReadinessView(
    schemaVersion: String,
    status: String,
    checks: Vector[CheckView],
    executor: ExecutorView,
    jobRegistry: String
)

object ReadinessView {
  implicit val rw: ReadWriter[ReadinessView] = macroRW
}

/** The `/healthz` body (`health-v1`): the process is up. Nothing else. */
final case class HealthView(schemaVersion: String, status: String)

object HealthView {
  implicit val rw: ReadWriter[HealthView] = macroRW
}

/**
 * Runs the readiness probes in parallel on a bounded pool (one thread per probe, a queue of one
 * round), each bounded by `ops.readiness-timeout-millis`. A probe that is still running at the
 * deadline is DOWN with TIMEOUT and is not interrupted; a probe that cannot be scheduled (the pool
 * is busy with earlier probes) is DOWN with BUSY.
 */
final class ReadinessService(
    checks: Vector[ReadinessCheck],
    guard: DownstreamGuard,
    runner: JobRunner,
    timeoutMillis: Long,
    registryMode: String
) extends AutoCloseable {
  private val n = new AtomicInteger()
  private val threads = math.max(1, checks.size)
  private val pool = new ThreadPoolExecutor(
    threads,
    threads,
    0L,
    TimeUnit.MILLISECONDS,
    new ArrayBlockingQueue[Runnable](threads),
    (r: Runnable) => {
      val t = new Thread(r, s"readiness-${n.incrementAndGet()}")
      t.setDaemon(true)
      t
    },
    new ThreadPoolExecutor.AbortPolicy()
  )

  def readiness(): ReadinessView = {
    val started: Vector[(ReadinessCheck, Either[String, Future[Either[String, Unit]]])] =
      checks.map { c =>
        val task: Callable[Either[String, Unit]] = () =>
          try c.probe(timeoutMillis)
          catch { case NonFatal(_) => Left("FAILED") }
        c -> (try Right(pool.submit(task))
        catch { case _: RejectedExecutionException => Left("BUSY") })
      }
    val deadline = System.nanoTime() + timeoutMillis * 1000000L
    val probed = started.map { case (c, f) =>
      val result = f.flatMap { fut =>
        try fut.get(math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        catch {
          case _: TimeoutException => fut.cancel(false); Left("TIMEOUT")
          case _: InterruptedException =>
            Thread.currentThread().interrupt(); Left("INTERRUPTED")
          case NonFatal(_) => Left("FAILED")
        }
      }
      CheckView(c.name, if (result.isRight) "UP" else "DOWN", result.left.toOption)
    }
    val open = guard.openCircuits.distinct.sorted
    val withCircuits = probed.map(v =>
      if (v.status == "UP" && open.contains(v.name))
        v.copy(status = "DOWN", reason = Some("CIRCUIT_OPEN"))
      else v
    ) ++ open
      .filterNot(n => probed.exists(_.name == n))
      .map(CheckView(_, "DOWN", Some("CIRCUIT_OPEN")))
    val executor = ExecutorView(runner.saturated, runner.activeRuns, runner.queuedRuns)
    val ready = withCircuits.forall(_.status == "UP") && !executor.saturated
    ReadinessView(
      ReadinessService.Schema,
      if (ready) "READY" else "NOT_READY",
      withCircuits,
      executor,
      registryMode
    )
  }

  def close(): Unit = { pool.shutdownNow(); () }
}

object ReadinessService {

  /**
   * The only `/readyz` schema this server emits. `readiness-v1` (no `jobRegistry` field) is
   * retired: the server never emits it, and no component in `services` decodes `/readyz` bodies.
   * The `ReadinessView` codec does not check `schemaVersion`, so a reader must compare it to
   * `Schema`.
   */
  val Schema = "readiness-v2"
  val RetiredSchemas: Vector[String] = Vector("readiness-v1")
  val HealthSchema = "health-v1"
}
