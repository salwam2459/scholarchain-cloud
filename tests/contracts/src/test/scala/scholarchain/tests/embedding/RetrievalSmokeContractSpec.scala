package scholarchain.tests.embedding

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.TimeWindow
import scholarchain.rag.retrieval.*
import scholarchain.storage.embedding.EmbeddingRunSummary
import scholarchain.tests.embedding.RagKit.*

/**
 * Phase 8 gate: "retrieval smoke tests pass" (owner: rag-engineer), checked end to end through
 * storage's queue and bounded query with this suite's own synthetic corpus, plus the consistency of
 * the bundled `retrieval-smoke-cases-v1` suite with the storage bounds it runs under.
 *
 * Requirements covered:
 *   - R-P8-SMK-1: the bundled suite parses; ids are unique; every case names a required index and
 *     the one document type rag renders for it; every live `k` fits `s3vectors.max-top-k` of the
 *     example configuration (10); a disabled live case says why.
 *   - R-P8-SMK-2: known researcher and institution neighbours are the exact rank-1 hits of a local
 *     ingestion (local-hashing model), and the harness judges them PASSED.
 *   - R-P8-SMK-3: the harness is not vacuous: a wrong expectation FAILS, a rank-1 tie FAILS
 *     EXACT_TOP_1, and IN_TOP_K passes within k.
 */
class RetrievalSmokeContractSpec extends AnyFunSuite {

  test("R-P8-SMK-1: the bundled smoke suite parses and fits the configured bounds") {
    val suite = RetrievalSmokeCases.load().fold(e => fail(e.mkString("; ")), identity)
    assert(suite.schemaVersion == RetrievalSmokeCases.SchemaVersion)
    assert(suite.cases.nonEmpty)
    assert(suite.cases.map(_.id).distinct.size == suite.cases.size)
    suite.cases.foreach { c =>
      assert(EmbeddingKit.RagDocTypes.get(c.index).contains(c.expectedDocumentType), c)
      assert(c.k >= 1 && c.k <= 10, s"${c.id}: k ${c.k} is above the example max-top-k 10")
      assert(c.liveEnabled || c.liveReason.exists(_.trim.nonEmpty), c)
    }
    assert(suite.cases.exists(_.index == "topic-institution-summary-v1"))
  }

  private val ra = researcher("smk-a")
  private val rb = researcher("smk-b")
  private val rc = researcher("smk-c")
  private val wa = work("smk-a")
  private val wb = work("smk-b")
  private val wc = work("smk-c")
  private val i1 = institution("I-smk-1")
  private val i2 = institution("I-smk-2")
  private val names = Map(ra -> "Alice Kestrel", rb -> "Bruno Okafor", rc -> "Chen Yilin")
  private val titles = Map(
    wa -> "Graph neural networks for molecule property prediction",
    wb -> "Byzantine fault tolerant consensus protocols",
    wc -> "Quantum error correction with surface codes"
  )
  private lazy val pipeline: Pipeline = {
    val p = new Pipeline(
      Vector(
        profile("summary-a", ra, names(ra), Vector(wa)),
        profile("summary-b", rb, names(rb), Vector(wb)),
        profile("summary-c", rc, names(rc), Vector(wc)),
        institutionRow("summary-i1", i1, "Kestrel Institute of Marine Biology"),
        institutionRow("summary-i2", i2, "Okafor Centre for Applied Cryptography")
      ),
      labels(names, titles)
    )
    val s = p.ingest()
    assert(s.status == EmbeddingRunSummary.Complete, s.toJson)
    p
  }

  private def smokeCase(
      id: String,
      index: String,
      query: String,
      kind: String,
      subject: String,
      local: SmokeAssertion = SmokeAssertion.ExactTop1,
      k: Int = 3
  ) =
    SmokeCase(
      id,
      index,
      TimeWindow(2001, 2002),
      query,
      kind,
      subject,
      local,
      SmokeAssertion.InTopK,
      k,
      liveEnabled = false,
      Some("synthetic corpus")
    )

  test("R-P8-SMK-2: known neighbours are the exact rank-1 hits and the suite passes") {
    val suite = SmokeSuite(
      RetrievalSmokeCases.SchemaVersion,
      "run:synthetic",
      "synthetic",
      Vector(
        smokeCase(
          "graph",
          "researcher-profile-v1",
          "graph neural networks molecule",
          "RESEARCHER_PROFILE",
          ra
        ),
        smokeCase(
          "consensus",
          "researcher-profile-v1",
          "byzantine consensus protocols",
          "RESEARCHER_PROFILE",
          rb
        ),
        smokeCase("by-name", "researcher-profile-v1", "Chen Yilin", "RESEARCHER_PROFILE", rc),
        smokeCase(
          "marine",
          "topic-institution-summary-v1",
          "marine biology institute",
          "INSTITUTION",
          i1
        ),
        smokeCase(
          "crypto",
          "topic-institution-summary-v1",
          "applied cryptography centre",
          "INSTITUTION",
          i2
        )
      )
    )
    val out = new RetrievalSmokeHarness(pipeline.retriever).run(suite, SmokeMode.Local)
    assert(out.forall(_.status == SmokeStatus.Passed), out.map(o => (o.caseId, o.status, o.detail)))
    assert(out.forall(_.observedRank.contains(1)))
  }

  test("R-P8-SMK-3: a wrong expectation fails and IN_TOP_K passes within k") {
    val h = new RetrievalSmokeHarness(pipeline.retriever)
    val wrong = h.run(
      smokeCase(
        "wrong",
        "researcher-profile-v1",
        "graph neural networks molecule",
        "RESEARCHER_PROFILE",
        rb
      ),
      SmokeMode.Local
    )
    assert(wrong.status == SmokeStatus.Failed && !wrong.observedRank.contains(1), wrong)
    val topK = h.run(
      smokeCase(
        "topk",
        "researcher-profile-v1",
        "graph neural networks molecule",
        "RESEARCHER_PROFILE",
        rb,
        SmokeAssertion.InTopK,
        3
      ),
      SmokeMode.Local
    )
    assert(topK.status == SmokeStatus.Passed, topK)
  }

  test("R-P8-SMK-3: a rank-1 tie fails EXACT_TOP_1") {
    val twin = researcher("smk-twin")
    val p = new Pipeline(
      Vector(
        profile("summary-a", ra, "Alice Kestrel", Vector(wa)),
        profile("summary-t", twin, "Alice Kestrel", Vector(wa))
      ),
      labels(Map.empty, titles)
    )
    assert(p.ingest().status == EmbeddingRunSummary.Complete)
    val out = new RetrievalSmokeHarness(p.retriever)
      .run(
        smokeCase(
          "tie",
          "researcher-profile-v1",
          "graph neural networks",
          "RESEARCHER_PROFILE",
          ra
        ),
        SmokeMode.Local
      )
    assert(out.status == SmokeStatus.Failed, out)
    assert(out.ranked.size == 2 && out.ranked(0)._2 == out.ranked(1)._2, out.ranked)
  }
}
