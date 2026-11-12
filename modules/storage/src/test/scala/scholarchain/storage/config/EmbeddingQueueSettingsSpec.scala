package scholarchain.storage.config

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{EmbeddingFixtures, TestSupport}

class EmbeddingQueueSettingsSpec extends AnyFunSuite {
  private val storageHocon = EmbeddingFixtures.S3Overrides
  private val storage = TestSupport.settings(storageHocon)
  private val Q = "scholarchain.storage-loader.embedding-queue"
  private val B = "scholarchain.storage-loader.bedrock"

  private def load(queueOverrides: String, storageOverrides: String = storageHocon) =
    EmbeddingFixtures.ingestion(
      TestSupport.settings(storageOverrides),
      storageOverrides,
      queueOverrides
    )

  private def errors(queueOverrides: String): Vector[String] =
    load(queueOverrides).left.getOrElse(Vector.empty)

  test("every bound is read from configuration") {
    val s = load("").fold(e => fail(e.mkString("; ")), identity)
    assert(s.queue.maxItemsPerRun == 1000 && s.queue.embedBatchSize == 2)
    assert(s.queue.concurrency == 1 && s.queue.timeBudgetMillis == 3600000L)
    assert(s.queue.summaryMaxRecords == 50)
    assert(s.queue.selection.windows == Vector("2001-2002", "2003-2004"))
    assert(s.queue.selection.seed == "test-seed-v1" && s.queue.selection.maxItems == 1000)
    assert(s.queue.selection.perIndexMaxItems.keySet == S3VectorsSettings.RequiredIndexes.toSet)
    assert(s.bedrock.maxInputChars == 50000 && s.bedrock.allowedDimensions == Set(4, 1024))
    assert(
      s.bedrock.apiCallTimeoutMillis == 60000L && s.bedrock.apiCallAttemptTimeoutMillis == 30000L
    )
    assert(s.bedrock.retry == scholarchain.storage.retry.RetryPolicy(3, 100L, 1000L))
  }

  test("missing, placeholder, and out-of-range values fail closed with every problem listed") {
    val missing = EmbeddingQueueSettings.fromConfig(
      com.typesafe.config.ConfigFactory
        .parseString(TestSupport.settingsHocon(storageHocon))
        .resolve(),
      storage
    )
    assert(missing.left.exists(_.exists(_.contains(s"$Q.max-items-per-run"))))
    assert(missing.left.exists(_.exists(_.contains(s"$B.max-input-chars"))))
    assert(errors(s"$Q.concurrency = 0").exists(_.contains("concurrency: must be >= 1")))
    assert(errors(s"""$Q.selection.seed = "__UNSET__"""").exists(_.contains("still __UNSET__")))
    assert(
      errors(s"""$Q.selection.seed = "has space"""").exists(
        _.contains("selection.seed: must match")
      )
    )
    assert(errors(s"""$Q.selection.windows = ["2001-02"]""").nonEmpty)
    assert(
      errors(s"$Q.embed-batch-size = 5\n$Q.max-items-per-run = 4").exists(
        _.contains("below embed-batch-size")
      )
    )
    assert(
      errors(s"$B.api-call-attempt-timeout-ms = 70000").exists(
        _.contains("exceeds api-call-timeout-ms")
      )
    )
    assert(errors(s"$B.allowed-dimensions = [5000]").exists(_.contains("outside s3vectors")))
    assert(errors(s"$B.retry.max-attempts = 0").exists(_.contains("max-attempts must be >= 1")))
  }

  test("per-index caps must be exactly the five logical indexes and select something") {
    assert(
      errors(s"$Q.selection.per-index-max-items.researcher-profile-v2 = 3")
        .exists(_.contains("unknown logical index 'researcher-profile-v2'"))
    )
    val zero = S3VectorsSettings.RequiredIndexes
      .map(i => s"$Q.selection.per-index-max-items.$i = 0")
      .mkString("\n")
    assert(errors(zero).exists(_.contains("every cap is 0")))
  }

  test("a text bound above the object bound is refused (every text is one object)") {
    val tight = "scholarchain.storage-loader.s3.max-object-bytes = 16000"
    assert(
      load("", tight).left.exists(
        _.exists(_.contains("max-text-bytes: 32768 is above s3.max-object-bytes 16000"))
      )
    )
  }
}
