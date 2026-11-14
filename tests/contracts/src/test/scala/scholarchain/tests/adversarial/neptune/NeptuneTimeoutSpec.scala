package scholarchain.tests.adversarial.neptune

import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}

import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.storage.ports.*
import scholarchain.storage.ports.CollaborationReadError.*
import scholarchain.storage.serving.{NeptuneCollaborationReads, ReadDeadline}
import scholarchain.tests.storage.StorageKit

/**
 * Phase 11 adversarial category 15: Neptune timeout (owner of the code under test:
 * storage-engineer).
 *
 * Requirements (spec Phase 11; CLAUDE.md "Bounded by default"; `ReadDeadline` and
 * `NeptuneCollaborationReads` contracts):
 *
 *   - R-ADV15-BOUND: a graph read that hangs, even one that ignores interrupts, returns a typed
 *     Timeout naming the template in flight within the configured deadline (plus scheduling slack);
 *     the late result is dropped and never returned to a later caller.
 *   - R-ADV15-NOPARTIAL: a timeout or a store failure at a deeper path depth is never reported as
 *     "no path within the depth" (a false negative presented as a complete answer), and no partial
 *     path list is returned.
 *   - R-ADV15-NORETRY: a timed-out template is not silently re-sent.
 *   - R-ADV15-SATURATION: when every read thread is held by a hung read, later reads still return a
 *     typed failure within the deadline (Timeout, or a transient capacity error), never hang; once
 *     the hung read ends, reads succeed again.
 *   - R-ADV15-TYPED: an exception inside the read is a typed store error, not a success and not a
 *     timeout; an interrupted caller gets a Timeout and keeps its interrupt flag.
 */
class NeptuneTimeoutSpec extends AnyFunSuite {

  private val A = StorageKit.r(0)
  private val B = StorageKit.r(1)
  private val W = StorageKit.Window

  private val Deadline = 150L

  /** Scheduling slack on a loaded CI machine; a hang would exceed it by far. */
  private val Slack = 3000L

  private val limits = CollaborationReadLimits(10, 10, 3, 100, 100, 256)

  /** Blocks until released, swallowing interrupts (as a stuck socket read can). */
  private def hangUninterruptibly(release: CountDownLatch): Unit =
    while (release.getCount > 0)
      try release.await()
      catch { case _: InterruptedException => () }

  /** A graph port answering per template; every call is recorded. */
  final private class ScriptedGraph(answer: String => Either[GraphReadError, Vector[ujson.Obj]])
      extends GraphReadPort {
    val reads = new ConcurrentLinkedQueue[String]()
    def researcherCandidatesByName(
        k: String,
        l: Int
    ): Either[GraphReadError, ResearcherCandidates] =
      Left(GraphReadError.InvalidParameters("not used by this suite"))
    def read(t: String, p: Map[String, QueryParam]): Either[GraphReadError, Vector[ujson.Obj]] = {
      reads.add(t)
      answer(t)
    }
    def count(t: String): Int = reads.asScala.count(_ == t)
  }

  private def reads(g: GraphReadPort, d: ReadDeadline): NeptuneCollaborationReads =
    NeptuneCollaborationReads(g, StorageKit.Settings.neptune, StorageKit.RunIdValue, limits, d)
      .fold(e => fail(e), identity)

  private def timed[A](f: => A): (A, Long) = {
    val t0 = System.nanoTime()
    val a = f
    (a, (System.nanoTime() - t0) / 1000000L)
  }

  // ------------------------------------------------------------------ no false "no path"

  test("R-ADV15-NOPARTIAL: a hang at depth 2 is a Timeout, never 'no path within the depth'") {
    val release = new CountDownLatch(1)
    val g = new ScriptedGraph({
      case "shortest-paths-d1" => Right(Vector.empty)
      case _                   => hangUninterruptibly(release); Right(Vector.empty)
    })
    val d = new ReadDeadline(Deadline, 2, 2)
    try {
      val (out, ms) = timed(reads(g, d).shortestPaths(A, B, W, 3, 5))
      assert(out == Left(Timeout("shortestPaths/shortest-paths-d2", Deadline)), out)
      assert(ms < Deadline + Slack, s"took $ms ms")
      assert(
        g.count("shortest-paths-d2") == 1,
        "R-ADV15-NORETRY: the timed-out template is not re-sent"
      )
      assert(g.count("shortest-paths-d3") == 0, "no deeper template after the timeout")
    } finally { release.countDown(); d.close() }
  }

  test("R-ADV15-NOPARTIAL: a store failure at depth 2 is that failure, never an empty result") {
    val throttled = StorageError.Transient("ExecuteOpenCypherQuery", "ThrottlingException")
    val g = new ScriptedGraph({
      case "shortest-paths-d1" => Right(Vector.empty)
      case _                   => Left(GraphReadError.Store(throttled))
    })
    val d = new ReadDeadline(Deadline, 2, 2)
    try {
      val out = reads(g, d).shortestPaths(A, B, W, 3, 5)
      assert(out == Left(Store(throttled)), out)
      assert(g.count("shortest-paths-d3") == 0)
    } finally d.close()
  }

  test("R-ADV15-NOPARTIAL: the control case: all depths empty is distance None, not an error") {
    val g = new ScriptedGraph(_ => Right(Vector.empty))
    val d = new ReadDeadline(Deadline, 2, 2)
    try {
      val out = reads(g, d).shortestPaths(A, B, W, 3, 5)
      assert(out.map(_.distance) == Right(None), out)
      assert(out.map(_.paths.items) == Right(Vector.empty))
      assert((1 to 3).forall(i => g.count(s"shortest-paths-d$i") == 1))
    } finally d.close()
  }

  test("R-ADV15-BOUND: a hung coauthor read is a typed Timeout naming the operation") {
    val release = new CountDownLatch(1)
    val g = new ScriptedGraph(_ => { hangUninterruptibly(release); Right(Vector.empty) })
    val d = new ReadDeadline(Deadline, 1, 1)
    try {
      val (out, ms) = timed(reads(g, d).coauthorsOf(A, W, 5))
      assert(
        out match {
          case Left(Timeout(op, Deadline)) => op.startsWith("coauthorsOf")
          case _                           => false
        },
        out
      )
      assert(ms < Deadline + Slack, s"took $ms ms")
    } finally { release.countDown(); d.close() }
  }

  // ------------------------------------------------------------------ the deadline itself

  test("R-ADV15-BOUND: a late result after a timeout is dropped and never reaches a later caller") {
    val release = new CountDownLatch(1)
    val d = new ReadDeadline(Deadline, 1, 4)
    try {
      val (first, ms) = timed(d.run[String]("graphRead") { step =>
        step("slow-template")
        hangUninterruptibly(release)
        Right("late")
      })
      assert(first == Left(Timeout("graphRead/slow-template", Deadline)), first)
      assert(ms < Deadline + Slack, s"took $ms ms")
      release.countDown()
      // The next read on the (now free) single thread returns its own result only.
      val second = d.runWithin[String]("graphRead", Deadline + Slack)(_ => Right("fresh"))
      assert(second == Right("fresh"), second)
    } finally { release.countDown(); d.close() }
  }

  test(
    "R-ADV15-SATURATION: with every thread hung, later reads fail typed and fast, then recover"
  ) {
    val release = new CountDownLatch(1)
    val started = new CountDownLatch(1)
    val d = new ReadDeadline(Deadline, 1, 1)
    try {
      // Precondition, made deterministic: the one read thread must be inside the hung body. On a
      // loaded machine the thread may not be scheduled within the deadline; ReadDeadline then
      // cancels the queued read and its body never runs (the thread is free). So submit the hung
      // read until its body has started (bounded), and assert each attempt timed out typed and fast.
      val attempts = Iterator
        .continually(
          timed(d.run[String]("hung") { _ =>
            started.countDown(); hangUninterruptibly(release); Right("a")
          })
        )
        .take(20)
        .map { case (a, msA) =>
          assert(a == Left(Timeout("hung", Deadline)), a)
          assert(msA < Deadline + Slack, s"the hung read took $msA ms")
          started.await(1, TimeUnit.SECONDS)
        }
        .find(identity)
      assert(attempts.contains(true), "the hung read never started on the read thread")
      val results = (1 to 3).map { i =>
        timed(d.run[String](s"read-$i")(_ => Right(s"r$i")))
      }
      results.foreach { case (r, ms) =>
        val typed = r match {
          case Left(Timeout(_, Deadline))                => true
          case Left(Store(StorageError.Transient(_, _))) => true
          case _                                         => false
        }
        assert(typed, s"a read behind a hung one must fail typed, got $r")
        assert(ms < Deadline + Slack, s"took $ms ms")
      }
      release.countDown()
      // Recovery: within a few deadlines a read succeeds again (the pool is not poisoned).
      val recovered = (1 to 20).iterator
        .map(_ => d.run[String]("after")(_ => Right("ok")))
        .find(_ == Right("ok"))
      assert(recovered.contains(Right("ok")), "reads never recovered after the hung read ended")
    } finally { release.countDown(); d.close() }
  }

  test("R-ADV15-TYPED: an exception inside a read is a typed store error naming the step") {
    val g = new ScriptedGraph(_ => throw new java.net.SocketTimeoutException("Read timed out"))
    val d = new ReadDeadline(Deadline, 1, 1)
    try {
      val out = reads(g, d).shortestPaths(A, B, W, 3, 5)
      assert(
        out match {
          case Left(Store(e)) => e.describe.contains("shortest-paths-d1")
          case _              => false
        },
        out
      )
    } finally d.close()
  }

  test("R-ADV15-NOPARTIAL: an answer built while a path read timed out says so, never complete") {
    import scholarchain.rag.answer.*
    import scholarchain.rag.evidence.StageGap
    import scholarchain.rag.graph.{MissingCode, MissingEvidence}
    import scholarchain.tests.adversarial.RagAdversarialKit
    import scholarchain.tests.adversarial.RagAdversarialKit.*
    val m = metricItem(A, D, "4")
    val gap = StageGap(
      "path-finder-v1",
      MissingEvidence(
        MissingCode.Timeout,
        "shortestPaths/shortest-paths-d2",
        Some(A),
        Some(W),
        "timed out"
      )
    )
    val e = assembled(Vector(deterministic(m)), gaps = Vector(gap))
    val claims = Vector(
      DraftClaim(
        "c1",
        "Researcher has 4 distinct coauthors.",
        Vector(m.evidenceId),
        Vector(ClaimAssertion.Metric(A, D, TW, "4")),
        None
      )
    )
    val report = new ClaimVerificationAgent(RagAdversarialKit.Verification).verify(claims, e)
    val a = AnswerComposer.compose(
      StorageKit.plan("q-adv-c"),
      e,
      AnswerDraft(claims),
      Vector.empty,
      report,
      Vector("p"),
      Vector("m")
    )
    assert(
      a.response.summary
        .contains(s"Missing evidence: ${MissingCode.Timeout} (shortestPaths/shortest-paths-d2)"),
      a.response.summary
    )
    // No claim about a path or a distance is made from the missing read.
    assert(!a.response.claims.exists(_.text.toLowerCase.contains("no path")))
  }

  test("R-ADV15-TYPED: an interrupted caller gets a Timeout and keeps its interrupt flag") {
    val d = new ReadDeadline(Deadline, 1, 1)
    try {
      Thread.currentThread().interrupt()
      // The body takes a moment, so the caller is waiting (interrupted) before it completes.
      val out = d.run[String]("interrupted")(_ => { Thread.sleep(50); Right("x") })
      val stillInterrupted = Thread.interrupted() // reads and clears the flag
      assert(out == Left(Timeout("interrupted", Deadline)), out)
      assert(stillInterrupted, "the caller's interrupt flag must be preserved")
    } finally { Thread.interrupted(); d.close() }
  }
}
