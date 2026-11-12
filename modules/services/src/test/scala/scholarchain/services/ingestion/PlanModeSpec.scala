package scholarchain.services.ingestion

import org.scalatest.funsuite.AnyFunSuite

/** The offline plan mode and the startup refusals. */
class PlanModeSpec extends AnyFunSuite {

  test("plan (the default mode) builds the plan offline and constructs no AWS client") {
    val env = new TestEnv()
    val backends = new ForbiddenBackends
    val (code, out) = env.run(backends)
    assert(backends.calls.isEmpty, "plan mode obtained a backend")
    assert(code == ExitCode.Ok, out.mkString("\n"))
    val done = Output.done(out)
    assert(done("mode") == "plan")
    assert(done("status") == "PLANNED")
    assert(done("runId") == SparkRunFixture.RunIdValue)
    assert(done("itemsPlanned") == "103")
    assert(done("scannedRows") == "103")
    assert(done("batches") == "5", "one batch of at most 50 rows per index")
    assert(done("scanRejects") == "0" && done("duplicates") == "0")
    assert(done("renderRefused") == "0")
    assert(done("smokeInPlan") == "9/9")
    assert(done("cost") == "NONE")
    val plan = Output.json(out, "plan-summary")
    assert(plan("offline").bool && !plan("indexesVerified").bool)
    assert(plan("itemsByIndex")("researcher-profile-v1").num == 50)
    assert(plan("itemsByIndex")("topic-institution-summary-v1").num == 15)
    assert(plan("labels")("researchers").num == 364)
    assert(plan("selection")("seed").str == "phase-08-bounded-v1")
    assert(plan("render")("documents").num == done("documents").toDouble)
    assert(plan("render")("maxEmbeddingInputChars").num <= 2048)
    assert(plan("modelVersion").str.contains("token-hash-v1|dim=1024|normalized"))
  }

  test("plan is deterministic: the same inputs give the same plan ID") {
    val env = new TestEnv()
    val a = Output.done(env.run(new ForbiddenBackends)._2)
    val b = Output.done(env.run(new ForbiddenBackends, "plan")._2)
    assert(a("planId") == b("planId") && a("planId").matches("[0-9a-f]{64}"))
    val other = new TestEnv(
      "scholarchain.storage-loader.embedding-queue.selection.seed = \"another-seed\""
    )
    assert(Output.done(other.run(new ForbiddenBackends)._2)("planId") != a("planId"))
  }

  test("the selection caps bound the plan and the smoke coverage reports missing subjects") {
    val env = new TestEnv(
      """scholarchain.storage-loader.embedding-queue.selection.per-index-max-items {
        |  researcher-profile-v1 = 3
        |  topic-institution-summary-v1 = 0
        |}""".stripMargin
    )
    val (code, out) = env.run(new ForbiddenBackends)
    assert(code == ExitCode.Ok)
    val plan = Output.json(out, "plan-summary")
    assert(plan("itemsByIndex")("researcher-profile-v1").num == 3)
    assert(plan("itemsByIndex")("topic-institution-summary-v1").num == 0)
    assert(plan("itemsPlanned").num == 3 + 20 + 10 + 8)
    val institutionCases = scholarchain.rag.retrieval.RetrievalSmokeCases
      .load()
      .toOption
      .get
      .cases
      .filter(_.expectedDocumentType == "INSTITUTION")
      .map(_.id)
    assert(institutionCases.size == 2)
    val missing = plan("smokeCoverage")("missing").arr.map(_.str).toSet
    assert(institutionCases.forall(missing.contains))
    assert(Output.done(out)("smokeInPlan").endsWith("/9"))
  }

  test("ingest and smoke refuse to start without --execute, before any backend exists") {
    val env = new TestEnv()
    Vector("ingest", "smoke").foreach { mode =>
      val backends = new ForbiddenBackends
      val (code, out) = env.run(backends, mode)
      assert(code == ExitCode.Refused)
      assert(backends.calls.isEmpty)
      val done = Output.done(out)
      assert(done("mode") == mode && done("status") == "REFUSED")
      assert(Output.json(out, "refusal")("problems").arr.exists(_.str.contains("--execute")))
    }
    val (code, out) = env.run(new ForbiddenBackends, "plan", "--execute")
    assert(code == ExitCode.Refused && Output.done(out)("status") == "REFUSED")
    assert(env.run(new ForbiddenBackends, "plan", "--bogus")._1 == ExitCode.Refused)
  }

  test("a configuration cross-check failure refuses to start with a non-zero exit") {
    val dims = new TestEnv("scholarchain.rag.embedding.dimensions = 512")
    val b1 = new ForbiddenBackends
    val (c1, o1) = dims.run(b1, "ingest", "--execute")
    assert(c1 == ExitCode.Refused && b1.calls.isEmpty)
    assert(Output.json(o1, "refusal")("problems").arr.exists(_.str.contains("dimension 1024")))

    val chars = new TestEnv("scholarchain.rag.embedding.max-input-chars = 60000")
    val b2 = new ForbiddenBackends
    val (c2, o2) = chars.run(b2, "smoke", "--execute")
    assert(c2 == ExitCode.Refused && b2.calls.isEmpty)
    assert(
      Output.json(o2, "refusal")("problems").arr.exists(_.str.contains("bedrock.max-input-chars"))
    )

    val routing = new TestEnv(
      "scholarchain.storage-loader.s3vectors.indexes.topic-institution-summary-v1.document-types = [\"TOPIC\"]"
    )
    val (c3, o3) = routing.run(new ForbiddenBackends)
    assert(c3 == ExitCode.Refused && Output.done(o3)("status") == "REFUSED")

    val price = new TestEnv("scholarchain.ingestion.pricing.s3-put-per-1k = \"-1\"")
    assert(price.run(new ForbiddenBackends)._1 == ExitCode.Refused)
  }

  test("plan refuses an S3 run directory and a missing one, offline") {
    val env = new TestEnv()
    val b = new ForbiddenBackends
    val (c1, o1) = env.run(b, "plan", "--run-dir", "s3://test-curated-bucket/runs/r1")
    assert(c1 == ExitCode.Refused && b.calls.isEmpty)
    assert(Output.json(o1, "refusal")("problems").arr.exists(_.str.contains("offline")))
    val (c2, _) = env.run(b, "plan", "--run-dir", env.root.resolve("nope").toString)
    assert(c2 == ExitCode.Refused && b.calls.isEmpty)
  }

  test("a tampered JSON Lines file is refused by the plan") {
    val env = new TestEnv()
    val f =
      env.runDir.resolve("jsonl/semantic-summaries/window=2020-2026/part-00000-fixture-c000.json")
    val bytes = java.nio.file.Files.readAllBytes(f)
    bytes(10) = (bytes(10) ^ 1).toByte
    java.nio.file.Files.write(f, bytes)
    val (code, out) = env.run(new ForbiddenBackends)
    assert(code == ExitCode.Refused)
    assert(Output.json(out, "refusal")("problems").arr.exists(_.str.contains("Integrity")))
  }
}
