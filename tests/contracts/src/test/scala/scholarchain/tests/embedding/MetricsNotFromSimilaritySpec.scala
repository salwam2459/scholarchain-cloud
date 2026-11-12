package scholarchain.tests.embedding

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.rag.context.SemanticContext
import scholarchain.rag.render.{DocumentCodec, FactOrigin}
import scholarchain.storage.embedding.EmbeddingRunSummary
import scholarchain.storage.ports.*
import scholarchain.tests.embedding.EmbeddingKit.Window
import scholarchain.tests.embedding.RagKit.*

/**
 * Phase 8 gate: "exact counts, shortest paths, components, and bridge metrics come from graph or
 * metric stores, not vector similarity" (owner: rag-engineer).
 *
 * Requirements covered:
 *   - R-P8-MET-1: the embedding input holds no metric value and no metric name; the document text
 *     quotes each metric once, as a store fact with its origin and evidence.
 *   - R-P8-MET-2: two documents that differ only in metric values have the same embedding input and
 *     the same vector (so similarity can never rank by a metric), but different texts and hashes,
 *     so a changed metric is a KEY_CONFLICT, never a silent re-point.
 *   - R-P8-MET-3: semantic-context store facts carry their origin (METRIC_STORE, GRAPH_STORE,
 *     SOURCE_RECORD) and `spark:` evidence and are marked for store verification; distances are
 *     marked for ranking only.
 *   - R-P8-MET-4: a fact citing a table outside the fact-origin rule refuses the row.
 */
class MetricsNotFromSimilaritySpec extends AnyFunSuite {

  private val r1 = researcher("met-1")
  private val w1 = work("met-1")
  private val labelIndex =
    labels(Map(r1 -> "Dana Whitfield"), Map(w1 -> "Sparse attention for long documents"))
  private val metricValues = Vector("48213", "77731", "5931", "60617")
  private val metricNames =
    Vector("publicationCount", "distinctCoauthorCount", "coreness", "componentSize", "communityId")

  private def provider() =
    scholarchain.rag.embedding.SummaryContentProvider.create(rag(), labelIndex)

  private def docs(row: ExportRow) = {
    val src = scholarchain.storage.ports.VectorSourceRow(
      "researcher-profile-v1",
      "RESEARCHER_PROFILE",
      r1,
      Window,
      row.at("summaryId") match { case CellValue.Text(t) => t; case _ => fail() },
      "semantic-summary-v1",
      row.at("facts"),
      Map.empty
    )
    provider().documents(src).fold(e => fail(e), identity)
  }

  test("R-P8-MET-1: the embedding input contains no metric value or name; the text quotes each") {
    val d = docs(profile("summary-m1", r1, "Dana Whitfield", Vector(w1))).head
    metricValues.foreach(v => assert(!d.embeddingInput.contains(v), s"$v in ${d.embeddingInput}"))
    metricNames.foreach(n => assert(!d.embeddingInput.contains(n), s"$n in ${d.embeddingInput}"))
    assert(!d.embeddingInput.contains("community:"))
    assert(d.embeddingInput.contains("Dana Whitfield"))
    assert(d.embeddingInput.contains("Sparse attention for long documents"))
    val factLines = d.text.split("\n").filter(_.startsWith("fact "))
    metricValues.foreach(v => assert(factLines.count(_.contains(s"\"value\":\"$v\"")) == 1, v))
    assert(d.document.facts.map(_.name) == metricNames :+ "maximumCoauthorsWorkIds")
    assert(!d.embeddingInput.contains(w1), "a work ID is a store fact, not embedding input")
  }

  test("R-P8-MET-2: documents differing only in metrics embed identically but hash differently") {
    val a = docs(profile("summary-m1", r1, "Dana Whitfield", Vector(w1))).head
    val b = docs(
      profile("summary-m1", r1, "Dana Whitfield", Vector(w1), Metrics("1", "2", "3", "4"))
    ).head
    assert(a.embeddingInput == b.embeddingInput)
    val m = embedder()
    assert(m.embed(a.embeddingInput).map(_.vector) == m.embed(b.embeddingInput).map(_.vector))
    assert(a.text != b.text && a.textSha256 != b.textSha256)
    assert(a.textSha256 == DocumentCodec.textHash(a.text))
  }

  test("R-P8-MET-2: a changed metric under a stored key is KEY_CONFLICT, the old text is kept") {
    val p =
      new Pipeline(Vector(profile("summary-m1", r1, "Dana Whitfield", Vector(w1))), labelIndex)
    assert(p.ingest().status == EmbeddingRunSummary.Complete)
    val before = p.h.vectorState
    p.h.replaceSummaries(
      Vector(
        profile("summary-m1", r1, "Dana Whitfield", Vector(w1), Metrics(publicationCount = "1"))
      )
    )
    val s = p.h.run()
    assert(s.rejectsByReason.get(RejectReason.KeyConflict.wire).contains(1L), s.toJson)
    assert(p.h.vectorState == before)
  }

  test(
    "R-P8-MET-3: context store facts carry origin and evidence and are marked for verification"
  ) {
    val p =
      new Pipeline(Vector(profile("summary-m1", r1, "Dana Whitfield", Vector(w1))), labelIndex)
    assert(p.ingest().status == EmbeddingRunSummary.Complete)
    val ctx =
      p.context("researcher-profile-v1", p.hits("researcher-profile-v1", "sparse attention", 1))
    val item = ctx.items.head
    val origins = item.storeFacts.map(f => f.name -> f.origin).toMap
    assert(origins("publicationCount") == FactOrigin.MetricStore)
    assert(origins("coreness") == FactOrigin.MetricStore)
    assert(origins("componentSize") == FactOrigin.GraphStore)
    assert(origins("communityId") == FactOrigin.GraphStore)
    item.storeFacts.foreach { f =>
      assert(f.evidence.nonEmpty && f.evidence.forall(_.startsWith(s"spark:")), f)
    }
    assert(
      item.storeFacts.find(_.name == "publicationCount").get.evidence ==
        Vector(s"spark:researcher-collaboration-stats/$Window/$r1#publicationCount")
    )
    val json = SemanticContext.toJson(ctx)
    val jf = json("items")(0)("storeFacts").arr
    assert(jf.nonEmpty && jf.forall(_("use").str == SemanticContext.StoreFactUse))
    assert(SemanticContext.StoreFactUse == "CITE_EVIDENCE_AFTER_STORE_VERIFICATION")
    assert(json("items")(0)("retrieval")("use").str == "RANKING_ONLY")
    assert(json("items")(0)("semantic").arr.forall(_("trust").str == "UNTRUSTED_SOURCE_TEXT"))
    // A store fact is never presented as semantic text and vice versa.
    assert(!json("items")(0)("semantic").arr.exists(s => metricValues.contains(s("value").str)))
  }

  test("R-P8-MET-4: a fact citing a table outside the fact-origin rule refuses the row") {
    val bad = summary(
      "summary-m2",
      "RESEARCHER_PROFILE",
      r1,
      Vector(
        fact("displayName", "Dana Whitfield", true, "researchers", r1, "displayName"),
        fact("similarNeighbours", "7", false, "vector-similarity", r1, "neighbours")
      )
    )
    val src = scholarchain.storage.ports.VectorSourceRow(
      "researcher-profile-v1",
      "RESEARCHER_PROFILE",
      r1,
      Window,
      "summary-m2",
      "semantic-summary-v1",
      bad.at("facts"),
      Map.empty
    )
    val out = provider().prepare(src)
    assert(out.isLeft && out.left.toOption.get.contains("vector-similarity"), out)
  }
}
