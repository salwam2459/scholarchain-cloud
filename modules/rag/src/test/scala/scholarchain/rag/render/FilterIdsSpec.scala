package scholarchain.rag.render

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.TimeWindow
import scholarchain.rag.RagTestSupport
import scholarchain.storage.ports.VectorSourceRow
import scholarchain.storage.vectors.{VectorMetadata, VectorMetadataSchema}

/** Rule filter-ids-v1 on real rows of Spark run 9f597a61. */
class FilterIdsSpec extends AnyFunSuite {
  import RagTestSupport.*

  private val w = TimeWindow(2020, 2026)
  private val bigWork = "work:v1:dblp:journals/te/AsfawBBCCCCDDEE22"
  private val moulinesCommunity =
    "community:2020-2026:researcher-identity:v1:19eb8dc5987c15e9a77ae67090655f777a8297df99757972af402dce7baef330"

  private def render(row: VectorSourceRow, overrides: String = "") =
    new DocumentRenderer(settings(overrides), Fixture.labels).render(row)

  private def one(row: VectorSourceRow, overrides: String = "") =
    render(row, overrides).fold(e => fail(e), identity).head

  /** The author IDs of a WORK row in author-position order, straight from Spark's facts. */
  private def authors(row: VectorSourceRow): Vector[String] = {
    val A = "author\\[([0-9]+)\\]\\.researcherId".r
    SummaryFacts
      .parse(row.content)
      .toOption
      .get
      .collect {
        case f if A.matches(f.name) => (A.findFirstMatchIn(f.name).get.group(1).toInt, f.value)
      }
      .sortBy(_._1)
      .map(_._2)
  }

  private def storageFilterable(row: VectorSourceRow, d: PreparedDocument): Int = {
    val m = VectorMetadataSchema.encode(
      VectorMetadata(
        row.documentType,
        row.subjectId,
        w,
        d.attributes.researcherIds,
        d.attributes.communityIds,
        d.attributes.topicIds,
        d.attributes.institutionIds,
        d.attributes.sources,
        "semantic-context/x/sha256-0.txt",
        d.textSha256,
        settings().embedding.modelVersion,
        Fixture.RunId,
        Fixture.Snapshot,
        row.sourceKey,
        row.sourceVersion,
        d.chunkId
      )
    )
    VectorMetadataSchema.sizes(m, VectorMetadataSchema.NonFilterableKeys)._2
  }

  test("the byte estimate is storage's own, and every real fixture row fits 2048 bytes") {
    Fixture.rows.foreach { r =>
      val d = one(r)
      val mine = FilterIds.filterableBytes(r.documentType, r.subjectId, w, d.attributes)
      assert(mine == storageFilterable(r, d), r.subjectId)
      assert(mine <= 2048, s"${r.subjectId}: $mine")
    }
  }

  test("a 37-author work keeps its first authors in author order, bounded per list") {
    val row = Fixture.row("WORK", bigWork)
    val all = authors(row)
    assert(all.size == 37 && all.distinct.size == 37)
    val d = one(row)
    assert(d.attributes.researcherIds == all.take(8), "max-filter-ids 8")
    assert(d.attributes.communityIds.isEmpty && d.attributes.institutionIds.isEmpty)
    val wide = one(row, "scholarchain.rag.rendering.max-filter-ids = 30")
    assert(wide.attributes.researcherIds == all.take(16), "max-filter-ids-total 16")
    // The document text and the embedding input do not depend on the filter caps.
    assert(wide.text == d.text && wide.embeddingInput == d.embeddingInput)
  }

  test("the total cap keeps the anchor first, then the template's priority order") {
    val row = Fixture.row("COMMUNITY", moulinesCommunity)
    val full = one(row)
    val d = one(row, "scholarchain.rag.rendering.max-filter-ids-total = 3")
    assert(d.attributes.communityIds == Vector(moulinesCommunity))
    assert(d.attributes.researcherIds == full.attributes.researcherIds.take(2))
    val facts = SummaryFacts.parse(row.content).toOption.get
    val rep = facts.find(_.name == "representativeResearcherId").get.value
    assert(d.attributes.researcherIds.head == rep, "the representative comes before members")
    val anchorOnly = one(row, "scholarchain.rag.rendering.max-filter-ids-total = 1")
    assert(anchorOnly.attributes.communityIds == Vector(moulinesCommunity))
    assert(anchorOnly.attributes.researcherIds.isEmpty)

    val profile = Fixture.rows.find(_.documentType == "RESEARCHER_PROFILE").get
    val p = one(profile)
    assert(p.attributes.researcherIds == Vector(profile.subjectId))
    assert(p.attributes.communityIds.size == 1)
    val path = Fixture.row("COLLABORATION_PATH", "path-query:2020-2026:all-heaviest-edge")
    val pf = SummaryFacts.parse(path.content).toOption.get
    assert(
      one(path).attributes.researcherIds.take(2) ==
        Vector("sourceResearcherId", "targetResearcherId").map(n => pf.find(_.name == n).get.value)
    )
  }

  test("the byte guard drops the lowest-priority IDs until the document fits") {
    val row = Fixture.row("WORK", bigWork)
    val all = authors(row)
    val sources = one(row).attributes.sources
    val three = FilterIds.filterableBytes(
      row.documentType,
      row.subjectId,
      w,
      FilterIds.attributesOf(all.take(3).map(FilterId(FilterList.Researchers, _)), sources)
    )
    val d = one(row, s"scholarchain.rag.rendering.max-filterable-bytes = $three")
    assert(d.attributes.researcherIds == all.take(3))
    val justBelow = one(row, s"scholarchain.rag.rendering.max-filterable-bytes = ${three - 1}")
    assert(justBelow.attributes.researcherIds == all.take(2))
  }

  test("a document whose anchor alone exceeds the budget is refused, not stripped") {
    val row = Fixture.row("COMMUNITY", moulinesCommunity)
    val why = render(row, "scholarchain.rag.rendering.max-filterable-bytes = 200").left.toOption.get
    assert(why.contains("with only its anchor filter ID, above rendering.max-filterable-bytes 200"))
  }

  test("selection is deterministic and skips malformed and repeated IDs") {
    val r = settings().rendering
    val good = "researcher-identity:v1:" + "a" * 64
    val c = Vector(
      FilterId(FilterList.Researchers, good),
      FilterId(FilterList.Researchers, ""),
      FilterId(FilterList.Researchers, good),
      FilterId(FilterList.Communities, "community:2020-2026:" + good)
    )
    val a = FilterIds.select("COMMUNITY", "community:2020-2026:" + good, w, c, Vector("X"), r)
    assert(a == FilterIds.select("COMMUNITY", "community:2020-2026:" + good, w, c, Vector("X"), r))
    assert(a.toOption.get.researcherIds == Vector(good))
    assert(a.toOption.get.communityIds == Vector("community:2020-2026:" + good))
  }
}
