package scholarchain.storage.loaders

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{FakeNeptune, InMemoryObjectStore, RecordingSleeper, TestSupport}
import scholarchain.storage.ports.{BulkLoadRequest, LoadErrorEntry, StorageError}
import scholarchain.storage.retry.RetryAttempt

/** Bounded status polling of Neptune load jobs. */
class LoadJobPollerSpec extends AnyFunSuite {
  private val settings = TestSupport.settings()
  private val request =
    BulkLoadRequest(
      "s3://b/p/",
      "opencypher",
      "r",
      "arn",
      "AUTO",
      true,
      "MEDIUM",
      false,
      true,
      true
    )

  final private class Env {
    val fake = new FakeNeptune(new InMemoryObjectStore)
    val sleeper = new RecordingSleeper
    val retrySleeper = new RecordingSleeper
    val retries: mutable.Buffer[RetryAttempt] = mutable.Buffer.empty
    val poller =
      new LoadJobPoller(
        fake,
        TestSupport.retrier(settings.retry, retrySleeper),
        sleeper,
        settings.neptune
      )
    def run(): JobOutcome = poller.await(fake.start(request).toOption.get, retries += _)
  }

  test("a job that never finishes stops at max-polls, sleeping the poll interval between polls") {
    val env = new Env
    env.fake.neverFinish = true
    val out = env.run()
    val max = settings.neptune.maxPolls
    assert(out == JobOutcome.NotFinished("load-1", "LOAD_IN_PROGRESS", max))
    assert(env.fake.statusCalls.size == max)
    assert(env.sleeper.delays.toVector == Vector.fill(max - 1)(settings.neptune.pollIntervalMillis))
  }

  test("a job that completes within the bound stops polling at completion") {
    val env = new Env
    env.fake.pendingPolls = 2
    val out = env.run()
    assert(out.isInstanceOf[JobOutcome.Completed] && out.polls == 3)
    assert(env.fake.statusCalls.size == 3 && env.sleeper.delays.size == 2)
  }

  test("a failed job's error log is captured, bounded by errors-per-page") {
    val env = new Env
    val log =
      Vector.tabulate(15)(i => LoadErrorEntry("PARSING_ERROR", s"bad $i", "f.csv", i.toLong))
    env.fake.forcedFailure = Some(("LOAD_FAILED", log))
    env.run() match {
      case JobOutcome.Failed(s, polls, None) =>
        assert(s.status == "LOAD_FAILED" && polls == 1)
        assert(s.errors == log.take(settings.neptune.errorsPerPage))
      case other => fail(other.toString)
    }
    assert(env.fake.statusCalls.toVector == Vector(("load-1", false), ("load-1", true)))
  }

  test("an unknown status is a terminal failure, not a reason to keep polling") {
    val env = new Env
    env.fake.forcedFailure = Some(("LOAD_SOMETHING_NEW", Vector.empty))
    assert(env.run().isInstanceOf[JobOutcome.Failed])
  }

  test("transient status errors are retried within the budget and reported; then it gives up") {
    val env = new Env
    env.fake.statusFaults.enqueue(StorageError.Transient("GetLoaderJobStatus", "throttled"))
    assert(env.run().isInstanceOf[JobOutcome.Completed])
    assert(env.retries.size == 1 && env.retries.head.operation == "GetLoaderJobStatus")
    val env2 = new Env
    (1 to settings.retry.maxAttempts).foreach(_ =>
      env2.fake.statusFaults.enqueue(StorageError.Transient("GetLoaderJobStatus", "throttled"))
    )
    env2.run() match {
      case JobOutcome.StatusUnavailable(_, e: StorageError.RetriesExhausted, 1) =>
        assert(e.attempts == settings.retry.maxAttempts)
      case other => fail(other.toString)
    }
  }
}
