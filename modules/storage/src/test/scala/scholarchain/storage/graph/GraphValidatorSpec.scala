package scholarchain.storage.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core._
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.fakes.{SparkRunFixture, TestSupport}
import scholarchain.storage.ports.{CellValue, ExportRow, RejectReason}

/** Node, edge, and evidence validation before any Neptune load. */
class GraphValidatorSpec extends AnyFunSuite {
  private val settings = TestSupport.settings().neptune
  private val provenance = SparkRunFixture.build().runManifest.provenance

  private def validate(built: Built): GraphBatch =
    new GraphValidator(settings, provenance).validate(
      built.manifest,
      (t, w) => Some(built.rows.getOrElse((t.table, w), Vector.empty)),
      built.supportTable
    )

  private def validate(rows: Map[(String, String), Vector[ExportRow]]): GraphBatch =
    validate(build(rows))

  private def coauthorIds(b: GraphBatch) =
    b.edges
      .filter(_.edgeType == EdgeType.CoauthoredWith)
      .map(e => (e.fromId, e.toId, e.properties("window").text))

  private def rejectsOf(b: GraphBatch, reason: RejectReason) = b.rejects.filter(_.reason == reason)

  test("the fixture graph validates with no rejects; IDs are the exported core IDs") {
    val b = validate(build())
    assert(b.rejects.isEmpty, b.rejects)
    assert(b.nodes.map(_.id).toSet == Set(A, B, C, D, W1, W2, W3, V1))
    assert(b.nodes.find(_.id == A).get.properties("name") == PropertyValue.Text(names(A)))
    // AUTHORED rows repeat per window but have one ID each: 2 + 3 + 2 authorships.
    val authored = b.edges.filter(_.edgeType == EdgeType.Authored)
    assert(authored.size == 7)
    authored.foreach { e =>
      val expected = GraphEdgeId
        .of(EdgeType.Authored, e.fromId, e.toId, ErPolicy, e.properties("sourceEvidence").text)
      assert(expected == Right(e.id))
    }
    // COAUTHORED_WITH is per window: 3 pairs in 2001-2002, 1 in 2003-2004, 4 in 2001-2004.
    assert(coauthorIds(b).size == 8)
    val ab = b.edges
      .find(e =>
        e.edgeType == EdgeType.CoauthoredWith && e.fromId == A &&
          e.toId == B && e.properties("window") == PropertyValue.Text("2001-2002")
      )
      .get
    assert(ab.properties("jointPublicationCount") == PropertyValue.Int64(2L))
    assert(ab.properties("firstCollaborationYear") == PropertyValue.Int32(2001))
    assert(ab.properties("lastCollaborationYear") == PropertyValue.Int32(2002))
    assert(ab.properties("sourceEvidence") == PropertyValue.Text(coauthorEdgeId(A, B, "2001-2002")))
    assert(ab.properties("evidenceTable") == PropertyValue.Text(SupportTable))
    assert(GraphRecords.edgeIdProblem(ab).isEmpty)
  }

  test("researcher metrics of the metrics window become node properties") {
    val b = validate(build())
    val a = b.nodes.find(_.id == A).get.properties
    assert(a("publicationCount") == PropertyValue.Int64(2L))
    assert(a("coreness") == PropertyValue.Int32(1))
    assert(a("participationCoefficient") == PropertyValue.Float64(0.25))
    assert(a("metricsWindow") == PropertyValue.Text("2001-2004"))
    assert(!b.nodes.find(_.id == W1).get.properties.contains("metricsWindow"))
  }

  test("a coauthor edge to a researcher that is not a loaded node is DANGLING_EDGE") {
    val rows = replace(build().rows, "coauthor-edges", "2003-2004")(rs =>
      rs :+ coauthorRow(D, E, Vector(W3), "2003-2004")
    )
    val b = validate(rows)
    val r = rejectsOf(b, RejectReason.DanglingEdge)
    assert(r.size == 1 && r.head.detail.contains(s"to endpoint $E is not an accepted node"), r)
    assert(!coauthorIds(b).contains((D, E, "2003-2004")))
  }

  test("an edge whose endpoint is a node of the wrong type is DANGLING_EDGE") {
    val rows = replace(build().rows, "authored", "2001-2002")(rs =>
      rs :+ set(authoredRow(A, W1, "2001-2002"), "workId" -> CellValue.Text(V1))
    )
    val b = validate(rows)
    val r = rejectsOf(b, RejectReason.DanglingEdge)
    assert(r.size == 1 && r.head.detail.contains("is a VENUE node; the edge type needs WORK"), r)
  }

  test("a missing or empty evidence pointer is EVIDENCE_UNRESOLVED") {
    Vector[CellValue](CellValue.Null, CellValue.Text(""), CellValue.Text("  ")).foreach { cell =>
      val rows = replace(build().rows, "coauthor-edges", "2003-2004")(rs =>
        rs.map(r => set(r, "edgeId" -> cell))
      )
      val b = validate(rows)
      val r = rejectsOf(b, RejectReason.EvidenceUnresolved)
      assert(r.size == 1 && r.head.detail.contains("missing or empty"), r)
      assert(!coauthorIds(b).contains((C, D, "2003-2004")))
    }
  }

  test(
    "an evidence pointer that is not this pair's coauthor edge ID (edge ID mismatch) is refused"
  ) {
    // Spark's edgeId computed with another policy, and one taken from another window.
    Vector(coauthorEdgeId(C, D, "2003-2004", "other-policy"), coauthorEdgeId(C, D, "2001-2004"))
      .foreach { wrong =>
        val rows = replace(build().rows, "coauthor-edges", "2003-2004")(rs =>
          rs.map(r => set(r, "edgeId" -> CellValue.Text(wrong)))
        )
        val r = rejectsOf(validate(rows), RejectReason.EvidenceUnresolved)
        assert(r.size == 1 && r.head.detail.contains("is not the coauthor edge ID"), r)
      }
  }

  test("an evidence pointer without supporting works, or without the support table, is refused") {
    val rows = replace(build().rows, SupportTable, "2003-2004")(_ => Vector.empty)
    val r = rejectsOf(validate(rows), RejectReason.EvidenceUnresolved)
    assert(r.size == 1 && r.head.detail.contains("no supporting works"), r)
    val noTable = validate(build(withSupport = false))
    val all = rejectsOf(noTable, RejectReason.EvidenceUnresolved)
    assert(all.size == 8 && all.forall(_.detail.contains("is not in the run's S3 load manifest")))
    assert(coauthorIds(noTable).isEmpty)
  }

  test("supporting works must be authored by both endpoints in the window") {
    // Drop B's AUTHORED row for W1 in 2001-2002: the A-B edge of that window loses its evidence.
    val rows = replace(build().rows, "authored", "2001-2002")(rs =>
      rs.filterNot(r =>
        r.at("researcherId") == CellValue.Text(B) && r.at("workId") == CellValue.Text(W1)
      )
    )
    val b = validate(rows)
    val r = rejectsOf(b, RejectReason.EvidenceUnresolved)
    assert(r.size == 1 && r.head.detail.contains("without an accepted AUTHORED edge"), r)
    assert(!coauthorIds(b).contains((A, B, "2001-2002")))
    assert(coauthorIds(b).contains((A, B, "2001-2004")))
  }

  test("firstCollaborationYear after lastCollaborationYear is refused") {
    val rows = replace(build().rows, "coauthor-edges", "2001-2002")(rs =>
      rs.map(r =>
        if (r.at("researcherB") == CellValue.Text(B))
          set(
            r,
            "firstCollaborationYear" -> CellValue.Integral(2002),
            "lastCollaborationYear" -> CellValue.Integral(2001)
          )
        else r
      )
    )
    val r = validate(rows).rejects
    assert(r.size == 1 && r.head.reason == RejectReason.InvalidRecord, r)
    assert(r.head.detail.contains("firstCollaborationYear is after lastCollaborationYear"))
  }

  test("collaboration years that disagree with the supporting works' years are refused") {
    val rows = replace(build().rows, "coauthor-edges", "2001-2002")(rs =>
      rs.map(r =>
        if (r.at("researcherB") == CellValue.Text(B))
          set(r, "lastCollaborationYear" -> CellValue.Integral(2001))
        else r
      )
    )
    val r = validate(rows).rejects
    assert(r.size == 1 && r.head.reason == RejectReason.EvidenceUnresolved, r)
    assert(r.head.detail.contains("differ from the supporting works' years 2001-2002"))
  }

  test("jointPublicationCount below 1 or inconsistent with the evidence is refused") {
    def withCount(n: Long) = replace(build().rows, "coauthor-edges", "2003-2004")(rs =>
      rs.map(r => set(r, "jointPublicationCount" -> CellValue.Integral(n)))
    )
    val zero = validate(withCount(0)).rejects
    assert(zero.size == 1 && zero.head.reason == RejectReason.InvalidRecord, zero)
    assert(zero.head.detail.contains("must be a positive integer"))
    val two = validate(withCount(2)).rejects
    assert(two.size == 1 && two.head.reason == RejectReason.EvidenceUnresolved, two)
    assert(two.head.detail.contains("differs from the 1 supporting works"))
  }

  test("a non-canonical pair or a window property that is not the partition window is refused") {
    val swapped = replace(build().rows, "coauthor-edges", "2003-2004")(rs =>
      rs.map(r => set(r, "researcherA" -> CellValue.Text(D), "researcherB" -> CellValue.Text(C)))
    )
    val s = validate(swapped).rejects
    assert(s.size == 1 && s.head.reason == RejectReason.InvalidRecord, s)
    val window = replace(build().rows, "coauthor-edges", "2003-2004")(rs =>
      rs.map(r => set(r, "window" -> CellValue.Text("2001-2004")))
    )
    val w = validate(window).rejects
    assert(w.size == 1 && w.head.detail.contains("differs from the row's partition window"), w)
  }

  test("a node whose label differs across windows is a KEY_CONFLICT; its edges then dangle") {
    val rows = replace(build().rows, "researchers", "2003-2004")(rs =>
      rs.map(r =>
        if (r.at("researcherId") == CellValue.Text(D))
          set(r, "displayName" -> CellValue.Text("Other"))
        else r
      )
    )
    val b = validate(rows)
    assert(rejectsOf(b, RejectReason.KeyConflict).size == 2)
    assert(!b.nodes.exists(_.id == D))
    assert(rejectsOf(b, RejectReason.DanglingEdge).nonEmpty)
    assert(!b.edges.exists(e => e.fromId == D || e.toId == D))
  }

  test("an invalid node ID is refused, never rewritten") {
    val rows = replace(build().rows, "works", "2003-2004")(rs =>
      rs :+ set(workRow(W3, "2003-2004"), "workId" -> CellValue.Text("work:not-an-id"))
    )
    val r = validate(rows).rejects.filter(_.reason == RejectReason.InvalidRecord)
    assert(r.size == 1 && r.head.subject.contains("work:not-an-id"), r)
  }

  test("PUBLISHED_IN without a policy-version column is UNSUPPORTED_MAPPING (no invented policy)") {
    val b = validate(build(publishedIn = true))
    val r = rejectsOf(b, RejectReason.UnsupportedMapping)
    assert(r.size == 1 && r.head.subject == "works#PUBLISHED_IN", r)
    assert(r.head.detail.contains("names no policyVersionColumn"))
    assert(!b.edges.exists(_.edgeType == EdgeType.PublishedIn))
  }

  test("a metrics row for a researcher that is not a node is refused") {
    val rows = replace(build().rows, "researcher-collaboration-stats", "2001-2004")(rs =>
      rs :+ statsRow(A, "2001-2004").copy(cells =
        statsRow(A, "2001-2004").cells + ("researcherId" -> CellValue.Text(E))
      )
    )
    val r = rejectsOf(validate(rows), RejectReason.DanglingEdge)
    assert(r.size == 1 && r.head.detail.contains("not an accepted RESEARCHER node"), r)
  }
}
