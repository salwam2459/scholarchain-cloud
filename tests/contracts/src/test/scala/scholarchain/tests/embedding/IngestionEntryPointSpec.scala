package scholarchain.tests.embedding

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.services.ingestion.ExitCode
import scholarchain.storage.ports.ObjectLocation

/**
 * services' embedding-ingestion entry point, black box through `IngestionApp.run` with this suite's
 * own backends and synthetic run (owner: service-engineer).
 *
 * Requirements covered:
 *   - R-P8-SVC-1: plan mode is offline: it constructs no backend at all, and it reports the stored
 *     model version (the exact `embedding-model-v1` string of the production Titan setting).
 *   - R-P8-SVC-2: ingest and smoke refuse to run without `--execute` (exit 2, no backend), and plan
 *     refuses `--execute`.
 *   - R-P8-SVC-3: a configuration cross-check failure (dimensions, routing of
 *     TOPIC_INSTITUTION_SUMMARY) refuses the start with exit 2 before any backend exists.
 *   - R-P8-SVC-4: every run ends with exactly one DONE line, last; the ingest DONE counts equal the
 *     printed summary JSON and the stores' actual contents; no output line holds rendered text.
 *   - R-P8-SVC-5: cost is reported: UNPRICED when prices are unset, and the DONE token equals the
 *     cost JSON total when they are set.
 *   - R-P8-SVC-6: smoke verifies every hit's text through its S3 pointer and reports a tampered
 *     text as MISMATCH.
 */
class IngestionEntryPointSpec extends AnyFunSuite {

  private def doneCount(lines: Vector[String]) = lines.count(_.startsWith("DONE "))

  test("R-P8-SVC-1: plan mode constructs no backend and reports the plan offline") {
    val e = new IngestionEnv()
    val b = new ContractBackends(forbidden = true)
    val (code, out) = e.run(b, "plan")
    assert(b.calls.isEmpty, b.calls)
    assert(code == ExitCode.Ok, out.mkString("\n"))
    val done = Output.done(out)
    assert(doneCount(out) == 1 && done("status") == "PLANNED" && done("cost") == "NONE")
    val plan = Output.json(out, "plan-summary")
    assert(plan("offline").bool && done("itemsPlanned") == plan("itemsPlanned").num.toInt.toString)
    assert(plan("itemsPlanned").num.toInt == IngestionRunFixture.summaries.size)
    assert(done("documents") == plan("render")("documents").num.toLong.toString)
    assert(
      plan("modelVersion").str.startsWith(
        "embedding-model-v1|local-hashing|token-hash-v1|dim=1024|"
      )
    )
  }

  test("R-P8-SVC-1: the production model version string is exact, still with no backend") {
    val e = new IngestionEnv(localModel = false)
    val b = new ContractBackends(forbidden = true)
    val (code, out) = e.run(b, "plan")
    assert(b.calls.isEmpty && code == ExitCode.Ok, out.mkString("\n"))
    assert(
      Output.json(out, "plan-summary")("modelVersion").str ==
        "embedding-model-v1|bedrock|amazon.titan-embed-text-v2:0|dim=1024|normalized|embedding-input-v1"
    )
  }

  test("R-P8-SVC-2: --execute is required for ingest and smoke, and refused for plan") {
    val e = new IngestionEnv()
    Vector(Vector("ingest"), Vector("smoke"), Vector("plan", "--execute")).foreach { args =>
      val b = new ContractBackends(forbidden = true)
      val (code, out) = e.run(b, args*)
      assert(code == ExitCode.Refused, s"$args: ${out.mkString("\n")}")
      assert(b.calls.isEmpty && Output.done(out)("status") == "REFUSED" && doneCount(out) == 1)
    }
  }

  test("R-P8-SVC-3: a dimension cross-check failure exits 2 before any backend") {
    val e = new IngestionEnv("scholarchain.rag.embedding.dimensions = 512")
    val b = new ContractBackends(forbidden = true)
    val (code, out) = e.run(b, "ingest", "--execute")
    assert(code == ExitCode.Refused && b.calls.isEmpty, out.mkString("\n"))
    assert(Output.json(out, "refusal")("problems").arr.exists(_.str.contains("dimension")))
    assert(Output.done(out)("status") == "REFUSED")
  }

  test("R-P8-SVC-3: routing TOPIC_INSTITUTION_SUMMARY exits 2 before any backend") {
    val e = new IngestionEnv(
      "scholarchain.storage-loader.s3vectors.indexes.topic-institution-summary-v1.document-types = " +
        "[\"INSTITUTION\", \"TOPIC_INSTITUTION_SUMMARY\"]"
    )
    val b = new ContractBackends(forbidden = true)
    val (code, out) = e.run(b, "ingest", "--execute")
    assert(code == ExitCode.Refused && b.calls.isEmpty, out.mkString("\n"))
    assert(
      Output
        .json(out, "refusal")("problems")
        .arr
        .exists(_.str.contains("TOPIC_INSTITUTION_SUMMARY"))
    )
  }

  test("R-P8-SVC-4: the ingest DONE line is last and its counts equal the JSON and the stores") {
    val e = new IngestionEnv()
    val b = new ContractBackends()
    val (code, out) = e.run(b, "ingest", "--execute")
    assert(code == ExitCode.Ok, out.mkString("\n"))
    assert(doneCount(out) == 1)
    val d = Output.done(out)
    val j = Output.runSummary(out)
    def sum(field: String) = j("indexes").arr.map(_(field).num.toLong).sum
    assert(d("status") == j("status").str && d("status") == "COMPLETE")
    assert(d("runId") == j("runId").str && d("planId") == j("planId").str)
    assert(d("itemsPlanned").toLong == j("itemsPlanned").num.toLong)
    assert(d("itemsProcessed").toLong == j("itemsProcessed").num.toLong)
    assert(d("batchesPending").toLong == j("batchesPending").num.toLong)
    assert(d("embedded").toLong == sum("embedded") && d("unchanged").toLong == sum("unchanged"))
    assert(d("resumed").toLong == sum("resumed"))
    assert(d("inIndexes").toLong == sum("embedded") + sum("unchanged") + sum("resumed"))
    assert(d("rejected").toLong == j("rejectsTotal").num.toLong)
    assert(d("duplicates").toLong == j("duplicatesTotal").num.toLong)
    assert(d("inputTokens").toLong == j("bedrock")("inputTokens").num.toLong)
    assert(d("putVectorsRequests").toLong == j("vectors")("putRequests").num.toLong)
    assert(d("s3ObjectsCreated").toLong == j("objects")("objectsCreated").num.toLong)
    // ... and the stores agree with the report.
    assert(d("inIndexes").toLong == b.memVectors.allStored.size)
    assert(b.memVectors.allStored.size == IngestionRunFixture.summaries.size)
    assert(d("s3ObjectsCreated").toLong == b.memObjects.objects.size)
    assert(d("putVectorsRequests").toLong == b.memVectors.count("put"))
    assert(d("ledgerItems").toLong == b.memItems.items("emb-RunLedger").size)
    assert(d("ledgerErrors") == "0" && d("cost") == "UNPRICED")
    assert(Output.json(out, "cost-estimate")("status").str == "UNPRICED")
    val all = out.mkString("\n")
    (IngestionRunFixture.displayNames :+ IngestionRunFixture.InstitutionName).foreach { n =>
      assert(!all.contains(n), s"an output line holds rendered text ($n)")
    }
    // A rerun resumes everything and spends nothing.
    val (code2, out2) = e.run(b, "ingest", "--execute")
    val d2 = Output.done(out2)
    assert(code2 == ExitCode.Ok && d2("embedded") == "0" && d2("inputTokens") == "0")
    assert(
      d2("resumed").toLong == IngestionRunFixture.summaries.size && d2("s3ObjectsCreated") == "0"
    )
  }

  test("R-P8-SVC-4: a run stopped by max-items-per-run exits 3 with a STOPPED DONE line") {
    val e = new IngestionEnv(
      """scholarchain.storage-loader.embedding-queue.embed-batch-size = 1
        |scholarchain.storage-loader.embedding-queue.max-items-per-run = 2""".stripMargin
    )
    val b = new ContractBackends()
    val (code, out) = e.run(b, "ingest", "--execute")
    assert(code == ExitCode.Stopped, out.mkString("\n"))
    val d = Output.done(out)
    assert(d("status") == "STOPPED" && d("itemsProcessed") == "2" && d("embedded") == "2")
    assert(ujson.write(Output.runSummary(out)("stopReason")).contains("MAX_ITEMS_PER_RUN"))
    assert(b.memVectors.allStored.size == 2)
  }

  test("R-P8-SVC-5: with prices set, the DONE cost token equals the cost JSON total") {
    val e = new IngestionEnv(
      """scholarchain.ingestion.pricing {
        |  currency = "USD"
        |  bedrock-titan-v2-per-1k-input-tokens = "0.00002"
        |  s3vectors-put-per-gb = "0.2"
        |  s3vectors-storage-per-gb-month = "0.06"
        |  s3vectors-query-per-1k-requests = "0.0025"
        |  s3vectors-get-per-1k-requests = "0.0004"
        |  s3-put-per-1k = "0.005"
        |  s3-get-per-1k = "0.0004"
        |  dynamodb-write-per-million = "1.25"
        |}""".stripMargin
    )
    val (code, out) = e.run(new ContractBackends(), "ingest", "--execute")
    assert(code == ExitCode.Ok, out.mkString("\n"))
    val cost = Output.json(out, "cost-estimate")
    assert(cost("status").str == "PRICED")
    val total = BigDecimal(cost("total").str)
    val token = Output.done(out)("cost")
    assert(
      token == s"ESTIMATE:USD:${total.setScale(6, BigDecimal.RoundingMode.HALF_UP).bigDecimal.toPlainString}"
    )
    // Exact arithmetic from the printed (exact) quantities, divisors, and prices.
    def exactOf(l: ujson.Value): java.math.BigDecimal =
      new java.math.BigDecimal(l("quantity").str)
        .multiply(new java.math.BigDecimal(l("price").str))
        .divide(new java.math.BigDecimal(l("per").str)) // per is 1000, 10^6, or 2^30: terminating
    def six(x: java.math.BigDecimal): java.math.BigDecimal =
      x.setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros()
    val lines = cost("lines").arr
    lines.foreach { l =>
      assert(new java.math.BigDecimal(l("cost").str).compareTo(six(exactOf(l))) == 0, l)
    }
    val exactTotal = lines.map(exactOf).reduce(_ add _)
    assert(total.bigDecimal.compareTo(six(exactTotal)) == 0, s"$total vs exact $exactTotal")
  }

  test("R-P8-SVC-6: smoke verifies hit texts through their S3 pointers and flags tampering") {
    val e = new IngestionEnv()
    val b = new ContractBackends()
    assert(e.run(b, "ingest", "--execute")._1 == ExitCode.Ok)
    val (_, out) = e.run(b, "smoke", "--execute")
    assert(doneCount(out) == 1 && Output.done(out).contains("textFailed"))
    val hits = out
      .filter(_.startsWith("{"))
      .map(ujson.read(_))
      .filter(_.obj.get("kind").exists(_.str == "smoke-case"))
      .flatMap(_("hits").arr)
    assert(hits.nonEmpty, out.mkString("\n"))
    assert(
      hits.forall(h => h("textCheck").str == "VERIFIED" && h("modelVersionMatches").bool),
      hits
    )
    assert(Output.done(out)("textFailed") == "0")
    // Tamper one stored text; the next smoke run reports it.
    val h0 = hits.head
    b.memObjects.plant(
      ObjectLocation(h0("textBucket").str, h0("textKey").str),
      "tampered\n".getBytes("UTF-8"),
      Map.empty
    )
    val (_, out2) = e.run(b, "smoke", "--execute")
    val summary = Output.json(out2, "smoke-summary")
    assert(summary("textChecks")("mismatch").num.toInt >= 1, summary)
    assert(Output.done(out2)("textFailed").toInt >= 1 && out2.last.startsWith("DONE "))
  }
}
