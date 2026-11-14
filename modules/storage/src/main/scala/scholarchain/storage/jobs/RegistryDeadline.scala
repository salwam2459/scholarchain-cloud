package scholarchain.storage.jobs

import java.util.concurrent.{
  Callable,
  ExecutionException,
  LinkedBlockingQueue,
  RejectedExecutionException,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeoutException,
  TimeUnit
}
import java.util.concurrent.atomic.AtomicInteger

import scholarchain.storage.ports.RegistryError

/**
 * Runs each job-registry call on a bounded pool and waits at most `timeoutMillis` for it (the
 * configured `job-registry.timeout-ms`; retries included). On timeout the task is cancelled and
 * removed from the queue, and the caller gets [[RegistryError.Timeout]]; a full queue is refused at
 * once as [[RegistryError.Throttled]]. Threads are daemon threads; [[close]] stops them.
 */
final class RegistryDeadline(val timeoutMillis: Long, maxConcurrent: Int, maxQueued: Int)
    extends AutoCloseable {
  require(timeoutMillis >= 1 && maxConcurrent >= 1 && maxQueued >= 1, "bounds must be >= 1")

  private val pool = {
    val n = new AtomicInteger(0)
    val factory: ThreadFactory = (r: Runnable) => {
      val t = new Thread(r, s"scholarchain-job-registry-${n.incrementAndGet()}")
      t.setDaemon(true)
      t
    }
    new ThreadPoolExecutor(
      maxConcurrent,
      maxConcurrent,
      60L,
      TimeUnit.SECONDS,
      new LinkedBlockingQueue[Runnable](maxQueued),
      factory
    )
  }

  def run[A](operation: String)(body: => Either[RegistryError, A]): Either[RegistryError, A] = {
    val task: Callable[Either[RegistryError, A]] = () => body
    try {
      val f = pool.submit(task)
      def abandon(): Unit = {
        f.cancel(true)
        f match {
          case r: Runnable => pool.remove(r)
          case _           => pool.purge()
        }
        ()
      }
      try f.get(timeoutMillis, TimeUnit.MILLISECONDS)
      catch {
        case _: TimeoutException =>
          abandon()
          Left(RegistryError.Timeout(operation, timeoutMillis))
        case e: ExecutionException =>
          val c = Option(e.getCause).getOrElse(e)
          Left(
            RegistryError.StoreFailure(operation, s"${c.getClass.getSimpleName}: ${c.getMessage}")
          )
        case _: InterruptedException =>
          abandon()
          Thread.currentThread().interrupt()
          Left(RegistryError.Timeout(operation, timeoutMillis))
      }
    } catch {
      case _: RejectedExecutionException =>
        Left(
          RegistryError.Throttled(operation, "registry call capacity exhausted (max-queued-calls)")
        )
    }
  }

  def close(): Unit = { pool.shutdownNow(); () }
}
