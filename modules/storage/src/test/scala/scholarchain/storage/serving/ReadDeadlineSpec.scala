package scholarchain.storage.serving

import java.util.concurrent.CountDownLatch

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.storage.ports.CollaborationReadError.{Store, Timeout}
import scholarchain.storage.ports.StorageError

class ReadDeadlineSpec extends AnyFunSuite {

  /** Holds a read thread until released, swallowing interrupts like a stuck socket. */
  private def hang(release: CountDownLatch): Unit =
    while (release.getCount > 0)
      try release.await()
      catch { case _: InterruptedException => () }

  /**
   * Occupies one read thread of `d` until `release`, from a background caller with a long deadline,
   * and returns once the body is running (so the thread is certainly taken).
   */
  private def occupy(d: ReadDeadline, release: CountDownLatch): Thread = {
    val started = new CountDownLatch(1)
    val t = new Thread(() => {
      d.runWithin[String]("hold", 60000)(_ => { started.countDown(); hang(release); Right("x") })
      ()
    })
    t.setDaemon(true)
    t.start()
    started.await()
    t
  }

  test("a read that times out while still queued names its first step, not only the operation") {
    val release = new CountDownLatch(1)
    val d = new ReadDeadline(50, 1, 2)
    try {
      occupy(d, release)
      // The only thread is held, so this body never starts: the label must still name the step.
      val queued = d.run[String]("shortestPaths", "shortest-paths-d1")(_ => Right("never"))
      assert(queued == Left(Timeout("shortestPaths/shortest-paths-d1", 50)), queued)
      val bare = d.run[String]("hung")(_ => Right("never"))
      assert(bare == Left(Timeout("hung", 50)), "no first step: the operation alone")
    } finally { release.countDown(); d.close() }
  }

  test("a step set by the body replaces the first step in the Timeout label") {
    val release = new CountDownLatch(1)
    val d = new ReadDeadline(50, 1, 1)
    try {
      val r = d.run[String]("shortestPaths", "shortest-paths-d1") { step =>
        step("shortest-paths-d2"); hang(release); Right("late")
      }
      // Either the body set its step before the deadline, or it never started; never "".
      assert(
        r == Left(Timeout("shortestPaths/shortest-paths-d2", 50)) ||
          r == Left(Timeout("shortestPaths/shortest-paths-d1", 50)),
        r
      )
    } finally { release.countDown(); d.close() }
  }

  test("timed-out queued reads release their queue slot at once") {
    val release = new CountDownLatch(1)
    val d = new ReadDeadline(50, 1, 1)
    try {
      val holder = occupy(d, release)
      // With one queue slot and the thread held, each read waits in the slot and times out. If the
      // cancelled task kept the slot, every read after the first would be refused as capacity.
      (1 to 3).foreach { i =>
        val r = d.run[String](s"read-$i")(_ => Right("r"))
        assert(r == Left(Timeout(s"read-$i", 50)), s"read $i: $r")
      }
      release.countDown()
      holder.join(5000)
      // The thread is free; the next read is queued (not refused) and runs.
      val after = d.runWithin[String]("after", 5000)(_ => Right("ok"))
      assert(after == Right("ok"), after)
    } finally { release.countDown(); d.close() }
  }

  test("a full queue is still refused at once as a transient capacity error") {
    val release = new CountDownLatch(1)
    val d = new ReadDeadline(5000, 1, 1)
    try {
      val started = new CountDownLatch(1)
      val hold = new Thread(() => {
        d.run[String]("hold")(_ => { started.countDown(); hang(release); Right("x") }); ()
      })
      hold.start()
      started.await()
      // The thread is busy; this read takes the single queue slot and waits for its deadline.
      val queued = new Thread(() => { d.run[String]("queued")(_ => Right("q")); () })
      queued.start()
      // It waits in Future.get (TIMED_WAITING) only after its submit succeeded, so the slot is taken.
      while (queued.getState != Thread.State.TIMED_WAITING) Thread.sleep(2)
      val r = d.run[String]("refused")(_ => Right("r"))
      assert(
        r match {
          case Left(Store(StorageError.Transient("refused", m))) => m.contains("max-queued-reads")
          case _                                                 => false
        },
        r
      )
      release.countDown()
      hold.join(5000); queued.join(5000)
    } finally { release.countDown(); d.close() }
  }
}
