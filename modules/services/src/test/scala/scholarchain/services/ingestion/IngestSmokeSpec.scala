package scholarchain.services.ingestion

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.retrieval.RetrievalSmokeCases
import scholarchain.storage.embedding.EmbeddingRunSummary

/**
 * The query-to-evidence lifecycle with fakes: ingest the fixture run through storage's queue and
 * rag's renderer into in-memory stores, rerun it, then run the nine smoke cases against the same
 * stores and check every hit's text through its S3 pointer.
 */
class IngestSmokeSpec extends AnyFunSuite {

  private def planDocuments(env: TestEnv): Int =
    Output.done(env.run(new ForbiddenBackends)._2)("documents").toInt

  test(
    "ingest writes every planned document, prints the summary and the DONE line, and reruns idempotently"
  ) {
    val env = new TestEnv()
    val documents = planDocuments(env)
    val backends = new MemoryBackends(MemoryBackends.specs)
    val (code, out) = env.run(backends, "ingest", "--execute")
    assert(code == ExitCode.Ok, out.mkString("\n"))
    val done = Output.done(out)
    assert(done("mode") == "ingest" && done("status") == "COMPLETE")
    assert(done("runId") == SparkRunFixture.RunIdValue)
    assert(done("itemsPlanned") == "103" && done("itemsProcessed") == "103")
    assert(done("embedded").toInt == documents)
    assert(done("unchanged") == "0" && done("resumed") == "0")
    assert(done("inIndexes").toInt == documents && done("rejected") == "0")
    assert(done("inputTokens").toLong > 0)
    assert(done("ledgerErrors") == "0" && done("ledgerItems").toInt > 0)
    assert(done("cost") == "UNPRICED")
    assert(backends.vectors.count == documents)
    assert(backends.objects.texts.size == documents)
    assert(backends.items.written.forall(_._1 == "test-RunLedger"))
    val summaryJson = out.find(_.contains("\"batchesTotal\"")).get
    val summary = upickle.default.read[EmbeddingRunSummary](summaryJson)
    assert(summary.status == EmbeddingRunSummary.Complete)
    assert(summary.modelVersion.contains("token-hash-v1"))
    val cost = Output.json(out, "cost-estimate")
    assert(cost("status").str == "UNPRICED" && cost("unpriced").arr.size == 7)
    assert(cost("label").str.startsWith("ESTIMATE"))

    val putsBefore = backends.vectors.puts
    val objectsBefore = backends.objects.objects.size
    val (code2, out2) = env.run(backends, "ingest", "--execute")
    assert(code2 == ExitCode.Ok, out2.mkString("\n"))
    val again = Output.done(out2)
    assert(again("status") == "COMPLETE" && again("planId") == done("planId"))
    assert(again("embedded") == "0" && again("inputTokens") == "0")
    assert(again("unchanged").toInt + again("resumed").toInt == documents)
    assert(again("inIndexes").toInt == documents)
    assert(backends.vectors.puts == putsBefore && backends.objects.objects.size == objectsBefore)
  }

  test("the cost estimate multiplies the counts by the configured prices") {
    val env = new TestEnv(
      """scholarchain.ingestion.pricing {
        |  currency = "USD"
        |  bedrock-titan-v2-per-1k-input-tokens = "0.00002"
        |  s3vectors-put-per-gb = "0.2"
        |  s3vectors-storage-per-gb-month = "0.06"
        |  s3vectors-query-per-1k-requests = "0.0025"
        |  s3vectors-get-per-1k-requests = "0.055"
        |  s3-put-per-1k = "0.005"
        |  s3-get-per-1k = "0.0004"
        |  dynamodb-write-per-million = "0.625"
        |}""".stripMargin
    )
    val backends = new MemoryBackends(MemoryBackends.specs)
    val (code, out) = env.run(backends, "ingest", "--execute")
    assert(code == ExitCode.Ok)
    val s = upickle.default.read[EmbeddingRunSummary](out.find(_.contains("\"batchesTotal\"")).get)
    val done = Output.done(out)
    val gb = BigDecimal(1L << 30)
    val expected =
      BigDecimal(s.bedrock.inputTokens) / 1000 * BigDecimal("0.00002") +
        BigDecimal(s.vectors.putBytes) / gb * BigDecimal("0.2") +
        BigDecimal(s.vectors.putBytes) / gb * BigDecimal("0.06") +
        BigDecimal(s.vectors.getRequests + 5) / 1000 * BigDecimal("0.055") +
        BigDecimal(s.objects.writeRequests) / 1000 * BigDecimal("0.005") +
        BigDecimal(s.objects.headRequests + s.objects.readRequests) / 1000 * BigDecimal("0.0004") +
        BigDecimal(done("ledgerItems").toLong) / 1000000 * BigDecimal("0.625")
    assert(
      done(
        "cost"
      ) == s"ESTIMATE:USD:${expected.setScale(6, BigDecimal.RoundingMode.HALF_UP).bigDecimal.toPlainString}"
    )
    val cost = Output.json(out, "cost-estimate")
    assert(cost("status").str == "PRICED" && cost("unpriced").arr.isEmpty)
    assert(cost("lines").arr.size == 7)
  }

  test("smoke passes all nine cases against the ingested index and checks every hit's text") {
    val env = new TestEnv()
    val backends = new MemoryBackends(MemoryBackends.specs)
    assert(env.run(backends, "ingest", "--execute")._1 == ExitCode.Ok)
    val (code, out) = env.run(backends, "smoke", "--execute")
    assert(code == ExitCode.Ok, out.mkString("\n"))
    val done = Output.done(out)
    assert(done("mode") == "smoke" && done("status") == "PASSED")
    assert(done("cases") == "9" && done("passed") == "9" && done("failed") == "0")
    assert(done("queries") == "9")
    assert(done("hits").toInt == done("textVerified").toInt && done("textFailed") == "0")
    assert(done("hits").toInt >= 9)
    val cases = out.filter(_.contains("\"kind\":\"smoke-case\"")).map(ujson.read(_))
    assert(cases.size == 9)
    cases.foreach { c =>
      assert(c("status").str == "PASSED", c.toString)
      assert(c("assertion").str == "IN_TOP_K" && c("k").num == 5)
      assert(c("hits").arr.forall(_("textCheck").str == "VERIFIED"))
    }
    val summary = Output.json(out, "smoke-summary")
    assert(summary("samples").arr.size == 9)
    assert(summary("latency")("count").num == 9)
    assert(
      summary(
        "latencyByIndex"
      ).obj.keySet == scholarchain.core.config.VectorIndexNames.LogicalNames.toSet
    )
    assert(summary("bedrock")("invocations").num == 9)
    assert(Output.json(out, "cost-estimate")("status").str == "UNPRICED")
  }

  test("smoke fails when a hit's text no longer matches its SHA-256, and refuses missing indexes") {
    val env = new TestEnv()
    val backends = new MemoryBackends(MemoryBackends.specs)
    assert(env.run(backends, "ingest", "--execute")._1 == ExitCode.Ok)
    val (location, _) = backends.objects.texts.head
    backends.objects.replace(location, "tampered".getBytes(StandardCharsets.UTF_8))
    backends.objects.texts.foreach { case (l, _) =>
      backends.objects.replace(l, "tampered".getBytes(StandardCharsets.UTF_8))
    }
    val (code, out) = env.run(backends, "smoke", "--execute")
    assert(code == ExitCode.Failed)
    val done = Output.done(out)
    assert(done("status") == "FAILED" && done("textVerified") == "0")
    assert(Output.json(out, "smoke-summary")("textChecks")("mismatch").num == done("hits").toDouble)

    val empty = new MemoryBackends(MemoryBackends.specs.drop(1))
    val (c2, o2) = env.run(empty, "smoke", "--execute")
    assert(c2 == ExitCode.Refused && Output.done(o2)("status") == "REFUSED")
  }

  test("no output of any mode contains embedding input, rendered text, query text, or label text") {
    val env = new TestEnv()
    val backends = new MemoryBackends(MemoryBackends.specs)
    val all = env.run(new ForbiddenBackends)._2 ++
      env.run(backends, "ingest", "--execute")._2 ++
      env.run(backends, "smoke", "--execute")._2
    val output = all.mkString("\n")
    val textLines = backends.objects.texts
      .flatMap(_._2.split("\n").toVector)
      .map(_.trim)
      .filter(_.length >= 16)
      .distinct
    assert(textLines.nonEmpty)
    textLines.foreach(l => assert(!output.contains(l), s"rendered text leaked: $l"))
    RetrievalSmokeCases.load().toOption.get.cases.foreach { c =>
      assert(!output.contains(c.query), s"query text leaked: ${c.id}")
    }
    SparkRunFixture.displayNames.filter(_.length >= 8).foreach { n =>
      assert(!output.contains(n), "a researcher display name leaked")
    }
  }
}
