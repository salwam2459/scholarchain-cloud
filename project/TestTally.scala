import java.util.concurrent.atomic.AtomicLong

import sbt._
import sbt.testing.Status

/**
 * Counts test results across every project for the markTestRun summary.
 *
 * Registered as a Test / testListeners entry on every project (forked tests report their events
 * back to the sbt process, so they are counted too). ScalaTest drops tests excluded with `-l <tag>`
 * before they run and emits no event for them, so tag-excluded tests cannot be counted here;
 * markTestRun reports the number of test source files that reference the tag instead.
 */
object TestTally {

  private val statuses: Seq[Status] = Status.values().toSeq
  private val counts: Map[Status, AtomicLong] = statuses.map(s => s -> new AtomicLong).toMap

  def reset(): Unit = counts.values.foreach(_.set(0L))

  def count(s: Status): Long = counts(s).get

  def total: Long = counts.values.map(_.get).sum

  /** One line, for example: "tests run: 3 (succeeded 2, failed 1, ...)". */
  def summary: String = {
    val parts = Seq(
      "succeeded" -> Status.Success,
      "failed" -> Status.Failure,
      "errors" -> Status.Error,
      "skipped" -> Status.Skipped,
      "ignored" -> Status.Ignored,
      "canceled" -> Status.Canceled,
      "pending" -> Status.Pending
    ).map { case (label, s) => s"$label ${count(s)}" }
    s"tests reported: $total (${parts.mkString(", ")})"
  }

  val listener: TestReportListener = new TestReportListener {
    def startGroup(name: String): Unit = ()
    def testEvent(event: TestEvent): Unit =
      event.detail.foreach(e => counts(e.status).incrementAndGet())
    def endGroup(name: String, t: Throwable): Unit = ()
    def endGroup(name: String, result: TestResult): Unit = ()
  }
}
