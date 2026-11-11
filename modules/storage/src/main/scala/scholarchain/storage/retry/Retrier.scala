package scholarchain.storage.retry

import java.util.concurrent.ThreadLocalRandom

import scholarchain.storage.ports.StorageError

/**
 * A bounded retry budget with exponential backoff and full jitter, shared by every storage adapter
 * and loader. Values come from configuration (`StorageLoaderSettings`), never from code.
 *
 * @param maxAttempts
 *   total attempts including the first (at least 1; 1 means no retry)
 * @param baseDelayMillis
 *   backoff ceiling before the first retry
 * @param maxDelayMillis
 *   upper bound of every backoff ceiling
 */
final case class RetryPolicy(maxAttempts: Int, baseDelayMillis: Long, maxDelayMillis: Long) {

  /**
   * The backoff ceiling before retry number `retry` (1-based): `min(maxDelay, base * 2^(retry-1))`,
   * computed without overflow.
   */
  def ceilingMillis(retry: Int): Long = {
    val shift = math.max(0, retry - 1)
    if (baseDelayMillis == 0L) 0L
    else if (shift >= 62 || baseDelayMillis > (maxDelayMillis >> math.min(shift, 62)))
      maxDelayMillis
    else math.min(maxDelayMillis, baseDelayMillis << shift)
  }
}

object RetryPolicy {
  def validated(
      maxAttempts: Int,
      baseDelayMillis: Long,
      maxDelayMillis: Long
  ): Either[Vector[String], RetryPolicy] = {
    val errors =
      (if (maxAttempts < 1) Vector(s"max-attempts must be >= 1, got $maxAttempts")
       else Vector.empty) ++
        (if (baseDelayMillis < 0) Vector(s"base-delay-ms must be >= 0, got $baseDelayMillis")
         else Vector.empty) ++
        (if (maxDelayMillis < baseDelayMillis)
           Vector(s"max-delay-ms ($maxDelayMillis) must be >= base-delay-ms ($baseDelayMillis)")
         else Vector.empty)
    if (errors.isEmpty) Right(RetryPolicy(maxAttempts, baseDelayMillis, maxDelayMillis))
    else Left(errors)
  }
}

/** Waits between attempts. Tests inject a recording sleeper. */
trait Sleeper {
  def sleep(millis: Long): Unit
}

object Sleeper {
  val thread: Sleeper = (millis: Long) => if (millis > 0) Thread.sleep(millis)
}

/** Draws a delay uniformly from `[0, ceiling]` (full jitter). Tests inject a fixed source. */
trait Jitter {
  def draw(ceilingMillis: Long): Long
}

object Jitter {
  val uniform: Jitter = (ceiling: Long) =>
    if (ceiling <= 0) 0L else ThreadLocalRandom.current().nextLong(ceiling + 1)
}

/** One scheduled retry: the failed attempt number, the chosen delay, and the error. */
final case class RetryAttempt(
    operation: String,
    attempt: Int,
    delayMillis: Long,
    error: StorageError
)

/**
 * Runs an operation under a [[RetryPolicy]]. Only [[StorageError.Transient]] errors are retried;
 * every other error returns at once. When the budget is used up the result is
 * [[StorageError.RetriesExhausted]] wrapping the last error. `onRetry` is called before each sleep
 * so that loaders can record retries in the run ledger.
 */
final class Retrier(val policy: RetryPolicy, sleeper: Sleeper, jitter: Jitter) {

  def run[A](operation: String, onRetry: RetryAttempt => Unit)(
      call: => Either[StorageError, A]
  ): Either[StorageError, A] = {
    @annotation.tailrec
    def loop(attempt: Int): Either[StorageError, A] =
      call match {
        case Left(e) if e.transient =>
          if (attempt >= policy.maxAttempts)
            Left(StorageError.RetriesExhausted(operation, attempt, e))
          else {
            val ceiling = policy.ceilingMillis(attempt)
            val delay = math.max(0L, math.min(ceiling, jitter.draw(ceiling)))
            onRetry(RetryAttempt(operation, attempt, delay, e))
            sleeper.sleep(delay)
            loop(attempt + 1)
          }
        case other => other
      }
    loop(1)
  }
}

object Retrier {
  def apply(policy: RetryPolicy): Retrier = new Retrier(policy, Sleeper.thread, Jitter.uniform)
}
