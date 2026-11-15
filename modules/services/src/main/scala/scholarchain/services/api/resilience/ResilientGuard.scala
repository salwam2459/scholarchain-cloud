package scholarchain.services.api.resilience

import java.util.concurrent.{
  Callable,
  ExecutionException,
  RejectedExecutionException,
  SynchronousQueue,
  ThreadLocalRandom,
  ThreadPoolExecutor,
  TimeoutException,
  TimeUnit
}
import java.util.concurrent.atomic.AtomicInteger

import scala.util.Try
import scala.util.control.NonFatal

import com.typesafe.config.Config

import scholarchain.core.config.ConfigLoader
import scholarchain.services.api.{DownstreamFailure, DownstreamGuard}

/**
 * Retry policy of one dependency: at most `maxAttempts` attempts; before retry number `n` the guard
 * waits a full-jitter backoff drawn from `[0, min(maxBackoffMillis, baseBackoffMillis * 2^(n-1))]`;
 * the whole call (attempts and waits) stays within `callBudgetMillis` and the caller's request
 * deadline.
 */
final case class RetryPolicy(
    maxAttempts: Int,
    baseBackoffMillis: Long,
    maxBackoffMillis: Long,
    callBudgetMillis: Long
)

/**
 * Circuit breaker of one dependency: `failureThreshold` consecutive failed attempts open it; it
 * stays open `openMillis`; then up to `halfOpenMaxCalls` trial calls run at once, and the first
 * success closes it while a failure reopens it. A call refused because the trials are all in flight
 * is told to retry after `halfOpenRetryAfterMillis` (about one trial call long).
 */
final case class BreakerPolicy(
    failureThreshold: Int,
    openMillis: Long,
    halfOpenMaxCalls: Int,
    halfOpenRetryAfterMillis: Long
)

/**
 * Isolation of one dependency's attempts: each runs on this dependency's own pool of
 * `maxConcurrentCalls` threads (no queue: a call beyond them is refused at once as BUSY) and is
 * abandoned after `attemptTimeoutMillis` (not interrupted; storage adapters hold their own
 * deadlines). None runs attempts inline on the caller's thread: used for the Graph-RAG workflow,
 * which already runs on the bounded query executor under the job deadline.
 */
final case class Isolation(attemptTimeoutMillis: Long, maxConcurrentCalls: Int)

final case class DependencyPolicy(
    retry: RetryPolicy,
    breaker: BreakerPolicy,
    isolation: Option[Isolation]
)

/**
 * The per-dependency resilience settings, `scholarchain.api.resilience.<dependency>`, every number
 * required (no code default):
 *
 * {{{
 * <dependency> {
 *   max-attempts, base-backoff-millis, max-backoff-millis, call-budget-millis,
 *   failure-threshold, open-millis, half-open-max-calls, half-open-retry-after-millis,
 *   attempt-timeout-millis, max-concurrent-calls  # not for the inline ones (workflow, registry)
 * }
 * }}}
 *
 * `graph-rag-workflow` must have `max-attempts = 1`: a workflow start is not idempotent (it calls
 * models and writes the session, bundle, and write-once audit of its query ID), so it is never
 * retried by the guard.
 */
object ResilienceSettings {
  val Root = "scholarchain.api.resilience"
  val Workflow = "graph-rag-workflow"

  /** Every dependency the services call, and whether its attempts are isolated on a pool. */
  val Dependencies: Vector[(String, Boolean)] = Vector(
    Workflow -> false,
    "evidence-bundle-store" -> true,
    "evidence-lookup" -> true,
    "graph-exploration" -> true,
    "query-audit-lookup" -> true,
    "job-registry" -> false
  )

  /** Every key [[fromConfig]] reads, relative to [[Root]]. */
  val Keys: Set[String] = Dependencies.flatMap { case (d, isolated) =>
    (Vector(
      "max-attempts",
      "base-backoff-millis",
      "max-backoff-millis",
      "call-budget-millis",
      "failure-threshold",
      "open-millis",
      "half-open-max-calls",
      "half-open-retry-after-millis"
    ) ++ (if (isolated) Vector("attempt-timeout-millis", "max-concurrent-calls")
          else Vector.empty)).map(k => s"$d.$k")
  }.toSet

  def fromConfig(c: Config): Either[Vector[String], Map[String, DependencyPolicy]] = {
    val errors = Vector.newBuilder[String]
    def num(k: String, lo: Long): Long = {
      val key = s"$Root.$k"
      Try(c.getString(key).trim).toEither match {
        case Left(e) => errors += s"$key: ${e.getMessage}"; lo
        case Right(v) if v == ConfigLoader.Placeholder =>
          errors += s"$key: still ${ConfigLoader.Placeholder}"; lo
        case Right(v) =>
          v.toLongOption match {
            case None              => errors += s"$key: not an integer"; lo
            case Some(n) if n < lo => errors += s"$key: must be >= $lo, got $n"; lo
            case Some(n)           => n
          }
      }
    }
    val policies = Dependencies.map { case (d, isolated) =>
      val retry = RetryPolicy(
        num(s"$d.max-attempts", 1L).toInt,
        num(s"$d.base-backoff-millis", 0L),
        num(s"$d.max-backoff-millis", 0L),
        num(s"$d.call-budget-millis", 1L)
      )
      val breaker = BreakerPolicy(
        num(s"$d.failure-threshold", 1L).toInt,
        num(s"$d.open-millis", 1L),
        num(s"$d.half-open-max-calls", 1L).toInt,
        num(s"$d.half-open-retry-after-millis", 1L)
      )
      val isolation =
        if (isolated)
          Some(
            Isolation(
              num(s"$d.attempt-timeout-millis", 1L),
              num(s"$d.max-concurrent-calls", 1L).toInt
            )
          )
        else None
      if (retry.baseBackoffMillis > retry.maxBackoffMillis)
        errors += s"$Root.$d.base-backoff-millis ${retry.baseBackoffMillis} is above max-backoff-millis ${retry.maxBackoffMillis}"
      isolation.foreach(i =>
        if (i.attemptTimeoutMillis > retry.callBudgetMillis)
          errors += s"$Root.$d.attempt-timeout-millis ${i.attemptTimeoutMillis} is above call-budget-millis ${retry.callBudgetMillis}"
      )
      if (breaker.halfOpenRetryAfterMillis > breaker.openMillis)
        errors += s"$Root.$d.half-open-retry-after-millis ${breaker.halfOpenRetryAfterMillis} is above open-millis ${breaker.openMillis}"
      if (d == Workflow && retry.maxAttempts != 1)
        errors += s"$Root.$d.max-attempts must be 1: a workflow start is not idempotent and is never retried"
      d -> DependencyPolicy(retry, breaker, isolation)
    }
    val all = errors.result()
    if (all.nonEmpty) Left(all) else Right(policies.toMap)
  }
}

/** The breaker of one dependency (thread-safe). Times are `nanoTime` readings. */
final class CircuitBreaker(p: BreakerPolicy, nanoTime: () => Long) {
  sealed private trait State
  private case object Closed extends State
  final private case class Open(since: Long) extends State
  private case object HalfOpen extends State

  private var state: State = Closed
  private var failures = 0
  private var trials = 0

  private def elapsedMillis(since: Long) = (nanoTime() - since) / 1000000L

  /** Right(()) to make an attempt (release it with `record`), or Left(ms until a trial). */
  def acquire(): Either[Long, Unit] = synchronized {
    state match {
      case Closed => Right(())
      case Open(since) =>
        val left = p.openMillis - elapsedMillis(since)
        if (left > 0) Left(left)
        else { state = HalfOpen; trials = 1; Right(()) }
      case HalfOpen =>
        if (trials < p.halfOpenMaxCalls) { trials += 1; Right(()) }
        else Left(p.halfOpenRetryAfterMillis)
    }
  }

  def record(success: Boolean): Unit = synchronized {
    (state, success) match {
      case (HalfOpen, true)  => state = Closed; failures = 0; trials = 0
      case (HalfOpen, false) => state = Open(nanoTime()); trials = 0
      case (Closed, true)    => failures = 0
      case (Closed, false) =>
        failures += 1
        if (failures >= p.failureThreshold) state = Open(nanoTime())
      case (Open(_), _) => ()
    }
  }

  /** Gives back an acquired attempt that did not reach the dependency (it does not count). */
  def release(): Unit = synchronized {
    if (state == HalfOpen && trials > 0) trials -= 1
  }

  /** Milliseconds until a trial call is allowed, when open. */
  def openFor: Option[Long] = synchronized {
    state match {
      case Open(since) =>
        val left = p.openMillis - elapsedMillis(since)
        if (left > 0) Some(left) else None
      case _ => None
    }
  }

  def stateName: String = synchronized {
    state match {
      case Closed   => "CLOSED"
      case Open(_)  => if (openFor.isDefined) "OPEN" else "HALF_OPEN"
      case HalfOpen => "HALF_OPEN"
    }
  }
}

/**
 * The production [[DownstreamGuard]]. For one call of `dependency`:
 *
 *   1. The breaker is asked first; an open circuit fails fast with `CircuitOpen` (503 CIRCUIT_OPEN,
 *      Retry-After) and the dependency is not called.
 *   1. The attempt runs isolated on the dependency's pool under `min(attempt-timeout-millis,
 *      remaining budget)` (or inline for the workflow). An exception is `Failed`; a timeout is
 *      `TimedOut`; a full pool is `Unavailable(BUSY)` and is neither retried nor counted against
 *      the breaker (local saturation is not the dependency failing).
 *   1. The breaker records the attempt: a Right (including a caller-side refusal carried inside it,
 *      such as a 4xx) is a success; any `DownstreamFailure` is a failure.
 *   1. Only a retryable failure (a plain transient store error, which storage did not retry) is
 *      retried, at most `max-attempts` in all, after a full-jitter backoff, and only if the backoff
 *      plus another attempt as long as the last still fits within the budget: `min(call-budget-
 *      millis, the caller's budgetMillis)`.
 *
 * Composition with storage's own retrier: storage retries transient store errors inside one attempt
 * (its `retry` policy) and reports `RetriesExhausted` when its budget is spent; the guard never
 * retries that again. So one guarded call makes at most `max-attempts` attempts at the services
 * layer, each of which makes at most storage's attempts, and the whole call ends within the budget
 * (plus at most one attempt timeout, which is itself capped by the remaining budget).
 *
 * `sleep` and `jitter` are injected so tests are fast and deterministic.
 */
final class ResilientGuard(
    policies: Map[String, DependencyPolicy],
    nanoTime: () => Long,
    sleep: Long => Unit = ms => Thread.sleep(ms),
    jitter: Long => Long = ceiling =>
      if (ceiling <= 0) 0L else ThreadLocalRandom.current.nextLong(ceiling + 1)
) extends DownstreamGuard
    with AutoCloseable {

  private val breakers: Map[String, CircuitBreaker] =
    policies.map { case (d, p) => d -> new CircuitBreaker(p.breaker, nanoTime) }

  private val pools: Map[String, ThreadPoolExecutor] = policies.collect {
    case (d, DependencyPolicy(_, _, Some(i))) =>
      val n = new AtomicInteger()
      d -> new ThreadPoolExecutor(
        i.maxConcurrentCalls,
        i.maxConcurrentCalls,
        60L,
        TimeUnit.SECONDS,
        new SynchronousQueue[Runnable](),
        (r: Runnable) => {
          val t = new Thread(r, s"guard-$d-${n.incrementAndGet()}")
          t.setDaemon(true)
          t
        },
        new ThreadPoolExecutor.AbortPolicy()
      )
  }

  override def openCircuits: Vector[String] =
    breakers.collect { case (d, b) if b.openFor.isDefined => d }.toVector.sorted

  override def openFor(dependency: String): Option[Long] =
    breakers.get(dependency).flatMap(_.openFor)

  /** The breaker state of each dependency (for tests and diagnostics). */
  def states: Map[String, String] = breakers.map { case (d, b) => d -> b.stateName }

  private def millisSince(t0: Long) = (nanoTime() - t0) / 1000000L

  def call[A](dependency: String, budgetMillis: Option[Long] = None)(
      f: => Either[DownstreamFailure, A]
  ): Either[DownstreamFailure, A] =
    (policies.get(dependency), breakers.get(dependency)) match {
      case (Some(p), Some(breaker)) =>
        val t0 = nanoTime()
        val budget =
          budgetMillis.fold(p.retry.callBudgetMillis)(math.min(_, p.retry.callBudgetMillis))
        def attempt(n: Int): Either[DownstreamFailure, A] =
          breaker.acquire() match {
            case Left(retryAfter) => Left(DownstreamFailure.CircuitOpen(dependency, retryAfter))
            case Right(()) =>
              val a0 = nanoTime()
              val (result, counted) = run(dependency, p, math.max(1L, budget - millisSince(t0)), f)
              if (counted) breaker.record(result.isRight) else breaker.release()
              result match {
                case Left(failure) if failure.retryable && n < p.retry.maxAttempts =>
                  val ceiling =
                    math.min(
                      p.retry.maxBackoffMillis,
                      p.retry.baseBackoffMillis << math.min(n - 1, 30)
                    )
                  val backoff = math.max(0L, math.min(ceiling, jitter(ceiling)))
                  val lastMillis = millisSince(a0)
                  if (millisSince(t0) + backoff + lastMillis >= budget) result
                  else {
                    if (backoff > 0) sleep(backoff)
                    attempt(n + 1)
                  }
                case other => other
              }
          }
        attempt(1)
      case _ => Left(DownstreamFailure.Failed(dependency, "UnconfiguredDependency"))
    }

  /** One attempt, and whether it counts for the breaker. */
  private def run[A](
      dependency: String,
      p: DependencyPolicy,
      remainingMillis: Long,
      f: => Either[DownstreamFailure, A]
  ): (Either[DownstreamFailure, A], Boolean) =
    (p.isolation, pools.get(dependency)) match {
      case (Some(i), Some(pool)) =>
        val task: Callable[Either[DownstreamFailure, A]] = () => f
        try {
          val fut = pool.submit(task)
          val timeout = math.min(i.attemptTimeoutMillis, remainingMillis)
          try (fut.get(timeout, TimeUnit.MILLISECONDS), true)
          catch {
            case _: TimeoutException =>
              fut.cancel(false)
              (Left(DownstreamFailure.TimedOut(dependency, "AttemptTimeout")), true)
            case e: ExecutionException =>
              (
                Left(
                  DownstreamFailure
                    .Failed(dependency, Option(e.getCause).getOrElse(e).getClass.getName)
                ),
                true
              )
            case _: InterruptedException =>
              Thread.currentThread().interrupt()
              (Left(DownstreamFailure.Failed(dependency, "Interrupted")), false)
          }
        } catch {
          case _: RejectedExecutionException =>
            (Left(DownstreamFailure.Unavailable(dependency, "Busy", false)), false)
        }
      case _ =>
        try (f, true)
        catch {
          case NonFatal(e) => (Left(DownstreamFailure.Failed(dependency, e.getClass.getName)), true)
        }
    }

  def close(): Unit = pools.values.foreach(_.shutdownNow())
}
