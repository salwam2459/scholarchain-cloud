package scholarchain.storage.serving

import java.util.concurrent.{
  ExecutionException,
  LinkedBlockingQueue,
  RejectedExecutionException,
  ThreadFactory,
  ThreadPoolExecutor,
  TimeoutException,
  TimeUnit
}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

import scholarchain.storage.ports.{CollaborationReadError, StorageError}

/**
 * Runs each read operation on a bounded pool and waits at most `timeoutMillis` for it (the
 * configured `serving.read.timeout-ms`). Time spent waiting for a thread counts. On timeout the
 * task is interrupted and the caller gets [[CollaborationReadError.Timeout]] naming the operation
 * and the step in flight (for example the template ID); its result, if it arrives later, is
 * dropped. The adapters also give their SDK clients the same API-call timeout, so an abandoned call
 * ends on its own. A full queue is refused at once as a transient store error.
 *
 * The Timeout label is deterministic: a caller that knows its first step before submitting passes
 * it as `firstStep`, so a read that timed out while still queued (or before its thread was
 * scheduled) names the same step as one that timed out inside that step. A timed-out task is
 * cancelled and removed from the queue at once, so abandoned reads never hold queue capacity: once
 * a hung read ends, the next read runs.
 *
 * Threads are daemon threads, so an unclosed deadline never keeps the JVM alive; [[close]] stops
 * them.
 */
final class ReadDeadline(val timeoutMillis: Long, maxConcurrent: Int, maxQueued: Int)
    extends AutoCloseable {
  require(timeoutMillis >= 1 && maxConcurrent >= 1 && maxQueued >= 1, "bounds must be >= 1")

  private val pool = {
    val n = new AtomicInteger(0)
    val factory: ThreadFactory = (r: Runnable) => {
      val t = new Thread(r, s"scholarchain-read-${n.incrementAndGet()}")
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

  /**
   * Runs `body` under the deadline. `body` receives a setter for the step in flight, reported in a
   * Timeout; `firstStep` (empty for none) is reported until `body` sets another step.
   */
  def run[A](operation: String, firstStep: String = "")(
      body: (String => Unit) => Either[CollaborationReadError, A]
  ): Either[CollaborationReadError, A] = runWithin(operation, timeoutMillis, firstStep)(body)

  /**
   * As [[run]], with a per-call deadline `millis` (the caller has checked that it is 1 to the
   * configured `timeoutMillis`).
   */
  def runWithin[A](operation: String, millis: Long, firstStep: String = "")(
      body: (String => Unit) => Either[CollaborationReadError, A]
  ): Either[CollaborationReadError, A] = {
    val step = new AtomicReference[String](Option(firstStep).getOrElse(""))
    val task: java.util.concurrent.Callable[Either[CollaborationReadError, A]] = () =>
      body(s => step.set(s))
    def name = Option(step.get()).filter(_.nonEmpty).fold(operation)(s => s"$operation/$s")
    try {
      val f = pool.submit(task)
      // submit queues the returned FutureTask itself, so a cancelled one can be removed; left in
      // place it would hold a queue slot until a thread drains it.
      def abandon(): Unit = {
        f.cancel(true)
        f match {
          case r: Runnable => pool.remove(r)
          case _           => pool.purge()
        }
        ()
      }
      try f.get(millis, TimeUnit.MILLISECONDS)
      catch {
        case _: TimeoutException =>
          abandon()
          Left(CollaborationReadError.Timeout(name, millis))
        case e: ExecutionException =>
          val c = Option(e.getCause).getOrElse(e)
          Left(
            CollaborationReadError.Store(
              StorageError.Permanent(name, s"${c.getClass.getSimpleName}: ${c.getMessage}")
            )
          )
        case _: InterruptedException =>
          abandon()
          Thread.currentThread().interrupt()
          Left(CollaborationReadError.Timeout(name, millis))
      }
    } catch {
      case _: RejectedExecutionException =>
        Left(
          CollaborationReadError.Store(
            StorageError.Transient(operation, "read capacity exhausted (max-queued-reads)")
          )
        )
    }
  }

  def close(): Unit = { pool.shutdownNow(); () }
}
