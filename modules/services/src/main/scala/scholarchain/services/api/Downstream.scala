package scholarchain.services.api

import scala.util.control.NonFatal

import scholarchain.storage.ports.{CollaborationReadError, StorageError}

/**
 * A downstream call that did not produce a value. `reason` is a closed, caller-safe description (an
 * exception class name or a storage error class), never a store message.
 *
 *   - `Unavailable`: worth trying later. `retryable` is true only for a transient failure the
 *     storage layer did not already retry (a plain `Transient`); `RetriesExhausted` means storage
 *     spent its own attempt budget, so the services guard does not retry it again.
 *   - `Failed`: final for this call (a non-retryable store error, malformed data, an exception).
 *   - `TimedOut`: the deadline was reached; never retried (the time is spent).
 *   - `CircuitOpen`: refused without a call; `retryAfterMillis` until the breaker half-opens.
 */
sealed trait DownstreamFailure {
  def dependency: String
  def reason: String
  def toApiError: ApiError
  def retryable: Boolean = false
}

object DownstreamFailure {
  final case class Unavailable(dependency: String, reason: String, override val retryable: Boolean)
      extends DownstreamFailure {
    def toApiError: ApiError =
      ApiError(ErrorCode.DownstreamUnavailable, s"the $dependency dependency is unavailable")
  }

  object Unavailable {
    def apply(dependency: String, reason: String): Unavailable =
      Unavailable(dependency, reason, false)
  }

  final case class Failed(dependency: String, reason: String) extends DownstreamFailure {
    def toApiError: ApiError =
      ApiError(ErrorCode.DownstreamFailure, s"the $dependency dependency failed")
  }

  /** The dependency did not answer within its deadline (504). */
  final case class TimedOut(dependency: String, reason: String) extends DownstreamFailure {
    def toApiError: ApiError =
      ApiError(ErrorCode.Timeout, s"the $dependency dependency did not answer within its deadline")
  }

  /** The dependency's circuit is open: 503 CIRCUIT_OPEN with Retry-After. */
  final case class CircuitOpen(dependency: String, retryAfterMillis: Long)
      extends DownstreamFailure {
    def reason: String = "CircuitOpen"
    def toApiError: ApiError =
      ApiError(
        ErrorCode.CircuitOpen,
        s"the $dependency dependency is failing; calls are paused",
        retryAfterSeconds = Some(math.max(1L, (retryAfterMillis + 999L) / 1000L))
      )
  }

  /**
   * Storage errors: `Transient` is Unavailable and retryable; `RetriesExhausted` is Unavailable and
   * not retryable (storage already retried); every other one is Failed.
   */
  def ofStorage(dependency: String, e: StorageError): DownstreamFailure = e match {
    case _: StorageError.Transient => Unavailable(dependency, e.getClass.getSimpleName, true)
    case _: StorageError.RetriesExhausted =>
      Unavailable(dependency, e.getClass.getSimpleName, false)
    case _ => Failed(dependency, e.getClass.getSimpleName)
  }

  /**
   * A typed read result split into what the guard counts as a dependency failure (store failure,
   * timeout, malformed stored data) and what is the caller's problem (returned inside Right, for
   * the service to map to a 4xx; never retried and never counted against a circuit).
   */
  def ofRead[A](
      dependency: String,
      r: Either[CollaborationReadError, A]
  ): Either[DownstreamFailure, Either[CollaborationReadError, A]] =
    r match {
      case Left(CollaborationReadError.Store(e))        => Left(ofStorage(dependency, e))
      case Left(CollaborationReadError.Timeout(_, _))   => Left(TimedOut(dependency, "Timeout"))
      case Left(CollaborationReadError.Malformed(_, _)) => Left(Failed(dependency, "Malformed"))
      case other                                        => Right(other)
    }
}

/**
 * Every downstream call of the services goes through a guard, named by its dependency. The
 * production guard is [[scholarchain.services.api.resilience.ResilientGuard]] (per-dependency
 * attempt timeout, bounded retries with backoff, circuit breaker). `budgetMillis` is the caller's
 * remaining request deadline: the guard never starts an attempt or a retry that cannot finish
 * within it. [[DownstreamGuard.direct]] (one attempt, exceptions become `Failed`) is for tests of
 * components that do not exercise resilience.
 */
trait DownstreamGuard {
  def call[A](dependency: String, budgetMillis: Option[Long] = None)(
      f: => Either[DownstreamFailure, A]
  ): Either[DownstreamFailure, A]

  /**
   * The dependencies whose circuit is open (calls are refused without being made). Readiness
   * reports the service not ready while any is open.
   */
  def openCircuits: Vector[String] = Vector.empty

  /** Milliseconds until `dependency`'s open circuit half-opens, or None when it is not open. */
  def openFor(dependency: String): Option[Long] = None
}

object DownstreamGuard {
  val direct: DownstreamGuard = new DownstreamGuard {
    def call[A](dependency: String, budgetMillis: Option[Long] = None)(
        f: => Either[DownstreamFailure, A]
    ): Either[DownstreamFailure, A] =
      try f
      catch { case NonFatal(e) => Left(DownstreamFailure.Failed(dependency, e.getClass.getName)) }
  }
}
