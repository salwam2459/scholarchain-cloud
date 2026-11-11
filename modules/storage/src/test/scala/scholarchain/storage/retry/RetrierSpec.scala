package scholarchain.storage.retry

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{CeilingJitter, RecordingSleeper}
import scholarchain.storage.ports.StorageError

class RetrierSpec extends AnyFunSuite {
  private val policy = RetryPolicy(maxAttempts = 4, baseDelayMillis = 100, maxDelayMillis = 300)

  private def scripted[A](
      results: Either[StorageError, A]*
  ): (() => Either[StorageError, A], () => Int) = {
    val queue = scala.collection.mutable.Queue(results: _*)
    var calls = 0
    (() => { calls += 1; queue.dequeue() }, () => calls)
  }

  test("a transient failure followed by success is retried and succeeds within the budget") {
    val sleeper = new RecordingSleeper
    val retries = scala.collection.mutable.Buffer.empty[RetryAttempt]
    val (call, calls) = scripted[Int](
      Left(StorageError.Transient("PutObject", "503")),
      Left(StorageError.Transient("PutObject", "SlowDown")),
      Right(7)
    )
    val r = new Retrier(policy, sleeper, CeilingJitter).run("PutObject", retries += _)(call())
    assert(r == Right(7))
    assert(calls() == 3)
    assert(retries.map(_.attempt) == Seq(1, 2))
    assert(sleeper.delays == Seq(100L, 200L))
  }

  test("persistent transient failures stop after exactly maxAttempts calls") {
    val sleeper = new RecordingSleeper
    var calls = 0
    val r = new Retrier(policy, sleeper, CeilingJitter).run[Int]("UploadPart", _ => ()) {
      calls += 1; Left(StorageError.Transient("UploadPart", "500"))
    }
    assert(calls == 4)
    r match {
      case Left(StorageError.RetriesExhausted("UploadPart", 4, StorageError.Transient(_, "500"))) =>
        succeed
      case other => fail(s"unexpected $other")
    }
    // Backoff doubles and is capped by maxDelayMillis; no sleep after the last attempt.
    assert(sleeper.delays == Seq(100L, 200L, 300L))
  }

  test("non-transient errors are never retried") {
    val nonTransient = Vector(
      StorageError.PreconditionFailed("PutObject", "412"),
      StorageError.Permanent("PutObject", "403"),
      StorageError.Integrity("PutObject", "BadDigest"),
      StorageError.NotFound("HeadObject", "404")
    )
    nonTransient.foreach { e =>
      val sleeper = new RecordingSleeper
      var calls = 0
      val r = new Retrier(policy, sleeper, CeilingJitter).run[Unit]("op", _ => ()) {
        calls += 1; Left(e)
      }
      assert(r == Left(e))
      assert(calls == 1, e)
      assert(sleeper.delays.isEmpty)
    }
  }

  test("jitter stays within [0, ceiling] even when the source misbehaves") {
    val sleeper = new RecordingSleeper
    val wild = new Jitter { def draw(c: Long): Long = c * 10 }
    var calls = 0
    new Retrier(policy, sleeper, wild).run[Int]("op", _ => ()) {
      calls += 1; if (calls < 3) Left(StorageError.Transient("op", "x")) else Right(1)
    }
    assert(sleeper.delays == Seq(100L, 200L))
    (1 to 1000).foreach(_ => assert(Jitter.uniform.draw(50) >= 0 && Jitter.uniform.draw(50) <= 50))
  }

  test("backoff ceilings do not overflow for large attempt numbers") {
    val p = RetryPolicy(100, 1000, 30000)
    assert(p.ceilingMillis(1) == 1000)
    assert(p.ceilingMillis(5) == 16000)
    assert(p.ceilingMillis(6) == 30000)
    assert(p.ceilingMillis(90) == 30000)
    assert(RetryPolicy(3, 0, 0).ceilingMillis(3) == 0)
  }

  test("invalid policies are refused") {
    assert(RetryPolicy.validated(0, 1, 2).isLeft)
    assert(RetryPolicy.validated(1, -1, 2).isLeft)
    assert(RetryPolicy.validated(1, 5, 2).isLeft)
    assert(RetryPolicy.validated(1, 1, 2) == Right(RetryPolicy(1, 1, 2)))
  }
}
