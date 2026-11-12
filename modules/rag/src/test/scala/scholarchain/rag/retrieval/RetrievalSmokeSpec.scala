package scholarchain.rag.retrieval

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.rag.RagTestSupport

/**
 * Retrieval smoke tests over real rows of Spark run 9f597a61 (window 2020-2026), indexed with the
 * deterministic local-hashing embedder in an in-memory index behind storage's VectorQueryPort.
 * Local assertions are EXACT_TOP_1 (rank 1, strictly ahead of rank 2). The same versioned cases run
 * later against Titan and the real S3 Vectors indexes with IN_TOP_K.
 */
class RetrievalSmokeSpec extends AnyFunSuite {
  import RagTestSupport.*

  private val s = settings()
  private lazy val index = {
    val i = new InMemoryVectorIndex()
    val refused = ingest(i, provider(s), Fixture.rows)
    assert(refused.isEmpty, refused.mkString("\n"))
    i
  }
  private def harness = new RetrievalSmokeHarness(
    new SemanticRetriever(embedder(s), s.embedding, index)
  )
  private lazy val suite = RetrievalSmokeCases.load().fold(e => fail(e.mkString("; ")), identity)

  test("the versioned smoke cases load and name real subjects of the fixture") {
    assert(suite.schemaVersion == "retrieval-smoke-cases-v1")
    assert(suite.runId == Fixture.RunId)
    assert(suite.cases.size == 9)
    assert(
      suite.cases
        .map(_.index)
        .distinct
        .sorted == scholarchain.core.config.VectorIndexNames.LogicalNames.sorted
    )
    val subjects =
      Fixture.rows.map(r => r.documentType -> r.subjectId).toSet
    suite.cases.foreach(c =>
      assert(subjects.contains(c.expectedDocumentType -> c.expectedSubjectId), c.id)
    )
    assert(suite.cases.forall(_.localAssertion == SmokeAssertion.ExactTop1))
    assert(suite.cases.forall(_.liveAssertion == SmokeAssertion.InTopK))
    assert(suite.cases.forall(_.liveEnabled), "the institution cases name real Spark summaries now")
    val institutions = suite.cases.filter(_.expectedDocumentType == "INSTITUTION")
    assert(institutions.size == 2)
    institutions.foreach { c =>
      val row = Fixture.institutionRows.find(_.subjectId == c.expectedSubjectId).get
      assert(
        row.sourceKey == scholarchain.core.Sha256.contentHash(
          s"spark-semantic-summary-v1|INSTITUTION|${row.window}|${row.subjectId}"
        ),
        "the fixture row carries Spark's own INSTITUTION summary ID"
      )
    }
  }

  test("every smoke case passes locally with an exact, strictly separated rank-1 neighbor") {
    assert(index.size("researcher-profile-v1") == 50)
    assert(index.size("topic-institution-summary-v1") == 15)
    val outcomes = harness.run(suite, SmokeMode.Local)
    val failed = outcomes.filterNot(_.status == SmokeStatus.Passed)
    assert(
      failed.isEmpty,
      failed.map(o => s"${o.caseId}: ${o.detail} ${o.ranked.take(3)}").mkString("\n")
    )
    assert(outcomes.forall(_.observedRank.contains(1)))
  }

  test("local outcomes are reproducible run to run") {
    val a = harness.run(suite, SmokeMode.Local)
    val b = harness.run(suite, SmokeMode.Local)
    assert(a == b)
  }

  test("the window filter keeps other windows out of the results") {
    val other = new InMemoryVectorIndex()
    val wanli = Fixture.json(
      "RESEARCHER_PROFILE",
      "researcher-identity:v1:97e3c2e33ecb466fd85c4dab9d0638e26510ad64194ccfc6ea766f8b5415d7dc"
    )
    wanli("window") = "1964-2026"
    wanli("summaryId") = "sha256:" + "0" * 64
    assert(ingest(other, provider(s), Fixture.rows ++ Vector(sourceRow(wanli))).isEmpty)
    val r = new SemanticRetriever(embedder(s), s.embedding, other)
    val inWindow = r
      .search(
        "researcher-profile-v1",
        "Wanli Chang",
        5,
        Some(scholarchain.core.TimeWindow(2020, 2026))
      )
      .toOption
      .get
    assert(
      inWindow.forall(
        _.metadata(scholarchain.storage.vectors.VectorMetadataSchema.WindowStart) ==
          scholarchain.storage.ports.MetadataValue.Num(2020L)
      )
    )
    val wide = r
      .search(
        "researcher-profile-v1",
        "Wanli Chang",
        5,
        Some(scholarchain.core.TimeWindow(1964, 2026))
      )
      .toOption
      .get
    assert(wide.map(_.subjectId).headOption.contains(wanli("subjectId").str))
    assert(
      wide.size == 1,
      "a 1964-2026 window filter matches that window only, not its sub-windows"
    )
  }

  test(
    "the harness is not vacuous: a missing neighbor, a tie, and a disabled live case are reported"
  ) {
    val c = suite.cases.find(_.id == "researcher-by-name-wanli-chang").get
    val missing = harness.run(
      c.copy(expectedSubjectId = "researcher:v1:orcid:0000-0002-1825-0097"),
      SmokeMode.Local
    )
    assert(missing.status == SmokeStatus.Failed && missing.observedRank.isEmpty)

    val tieIndex = new InMemoryVectorIndex()
    val row = Fixture.json("RESEARCHER_PROFILE", c.expectedSubjectId)
    val twin = ujson.read(ujson.write(row)).obj
    twin("summaryId") = "sha256:" + "1" * 64
    twin("subjectId") = "researcher-identity:v1:" + "f" * 64
    twin("facts").arr.foreach(f =>
      f("evidence").arr.foreach(e => e("key") = "researcher-identity:v1:" + "f" * 64)
    )
    assert(
      ingest(
        tieIndex,
        provider(s, scholarchain.rag.render.LabelIndex.empty),
        Vector(sourceRow(row), sourceRow(twin))
      ).isEmpty
    )
    val tie = new RetrievalSmokeHarness(new SemanticRetriever(embedder(s), s.embedding, tieIndex))
      .run(c, SmokeMode.Local)
    assert(
      tie.status == SmokeStatus.Failed,
      "identical documents tie; a rank-1 pass by tie-break is not a pass"
    )

    val live = harness.run(suite, SmokeMode.Live)
    assert(
      live.forall(_.status == SmokeStatus.Passed),
      "every live case is enabled since run 9f597a61"
    )
    val disabled = c.copy(liveEnabled = false, liveReason = Some("index not loaded yet"))
    val skipped = harness.run(disabled, SmokeMode.Live)
    assert(skipped.status == SmokeStatus.Skipped && skipped.detail == "index not loaded yet")
    assert(harness.run(disabled, SmokeMode.Local).status == SmokeStatus.Passed)
  }

  test("malformed case files are refused with every problem listed") {
    val bad = """{"schemaVersion":"retrieval-smoke-cases-v1","source":{"runId":"r","snapshot":"s"},
      "cases":[{"id":"a","index":"topics-v9","window":"2020","query":"q",
      "expected":{"documentType":"WORK","subjectId":"x"},
      "local":{"assertion":"EXACT"},"live":{"assertion":"IN_TOP_K","k":0,"enabled":false}},
      {"id":"a","index":"paper-abstract-v1","window":"2020-2026","query":"q",
      "expected":{"documentType":"WORK","subjectId":"x"},
      "local":{"assertion":"EXACT_TOP_1"},"live":{"assertion":"IN_TOP_K","k":3,"enabled":true}}]}"""
    val errors = RetrievalSmokeCases.parse(bad).left.toOption.get
    assert(errors.exists(_.contains("'topics-v9' is not a required index")))
    assert(errors.exists(_.contains("window")))
    assert(errors.exists(_.contains("unknown 'EXACT'")))
    assert(errors.exists(_.contains("live.k")))
    assert(errors.exists(_.contains("a disabled live case must say why")))
    assert(errors.exists(_.contains("duplicate id 'a'")))
  }
}
