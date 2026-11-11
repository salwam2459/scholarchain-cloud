package scholarchain.tests.storage

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.storage.graph.*
import scholarchain.storage.loaders.StagingStatus
import scholarchain.storage.ports.*
import scholarchain.tests.storage.StorageKit.*
import scholarchain.tests.storage.SyntheticRun.*

/**
 * Category 5a, Neptune COAUTHORED_WITH endpoint and evidence validation (Phase 7 "Required tests":
 * Neptune coauthor-edge endpoint and evidence validation; Gate: "Neptune graph identifiers match
 * Spark output identifiers" and "COAUTHORED_WITH edges can be traced to supporting work evidence").
 *
 * Requirements covered:
 *   - R-NEP-OK: the hand-checkable graph is accepted whole; node IDs are the Spark IDs unchanged,
 *     every edge ID equals an independently recomputed `GraphEdgeId.of`, and every coauthor edge
 *     names its support table.
 *   - R-NEP-END: a dangling endpoint and an endpoint of the wrong node type are DANGLING_EDGE; a
 *     non-canonical or self pair is refused.
 *   - R-NEP-EV: a missing, empty, or forged evidence pointer, a count that disagrees with the
 *     supporting works, a supporting work not authored by both endpoints, a missing support table,
 *     and collaboration years that disagree with the works are EVIDENCE_UNRESOLVED.
 *   - R-NEP-YEAR: year inversion and years outside the window are refused.
 *   - R-NEP-ID: an edge whose ID is not the recomputed ID is detected; a node ID that is not a core
 *     stable ID of its type is refused; conflicting node rows are KEY_CONFLICT.
 *   - R-NEP-LOAD: refused rows never reach staged CSV, are in the ledger, and make the load
 *     Incomplete with no registration.
 */
class NeptuneEdgeValidationSpec extends AnyFunSuite {

  private val base = SyntheticRun.build()
  private val validator = new GraphValidator(Settings.neptune, base.runManifest.provenance)

  private def validate(rows: Rows, support: Boolean = true): GraphBatch =
    validator.validate(
      base.neptune,
      (t, w) =>
        if (w == Window) Some(rows.getOrElse(t.table, Vector.empty)) else Some(Vector.empty),
      if (support) Some(base.tables("coauthor-edge-support")) else None
    )

  private def withCoauthor(rows: ExportRow*): Rows =
    defaultRows + ("coauthor-edges" -> rows.toVector)

  private def coauthorRejects(b: GraphBatch): Vector[RowReject] =
    b.rejects.filter(_.subject.startsWith("coauthor-edges/"))

  private def coauthorEdges(b: GraphBatch): Vector[EdgeRecord] =
    b.edges.filter(_.edgeType == EdgeType.CoauthoredWith)

  private def onlyReason(b: GraphBatch, reason: RejectReason): Unit = {
    val rs = coauthorRejects(b)
    assert(rs.size == 1 && rs.head.reason == reason, b.rejects)
  }

  test("R-NEP-OK: the hand-checkable graph is accepted with Spark IDs and recomputable edge IDs") {
    val b = validate(defaultRows)
    assert(b.rejects.isEmpty, b.rejects)
    assert(b.nodes.map(_.id).toSet == Set(r(0), r(1), r(2), W1, W2))
    val co = coauthorEdges(b)
    assert(co.size == 2)
    co.foreach { e =>
      val pointer = coauthorEdgeId(e.fromId, e.toId)
      val expected =
        GraphEdgeId.of(EdgeType.CoauthoredWith, e.fromId, e.toId, CoauthorPolicy, pointer)
      assert(Right(e.id) == expected)
      assert(e.properties(GraphRecords.SourceEvidence) == PropertyValue.Text(pointer))
      assert(
        e.properties(GraphRecords.EvidenceTable) == PropertyValue.Text(
          Settings.neptune.coauthorSupportTable
        )
      )
      assert(GraphRecords.edgeIdProblem(e).isEmpty)
    }
    val e01 = co.find(e => e.fromId == r(0) && e.toId == r(1)).get
    assert(e01.properties("jointPublicationCount") == PropertyValue.Int64(2L))
    assert(e01.properties("firstCollaborationYear") == PropertyValue.Int32(2001))
    assert(e01.properties("lastCollaborationYear") == PropertyValue.Int32(2002))
    assert(e01.properties("window") == PropertyValue.Text(Window))
    // Metrics from the node-property mapping are attached with their window.
    val n0 = b.nodes.find(_.id == r(0)).get
    assert(n0.properties.get("degree").contains(PropertyValue.Int64(1L)))
    assert(n0.properties.get(GraphRecords.MetricsWindow).contains(PropertyValue.Text(Window)))
  }

  // ------------------------------------------------------------------ endpoints

  test("R-NEP-END: an endpoint that is not an accepted node is DANGLING_EDGE") {
    val b = validate(
      withCoauthor(coauthorRow(r(0), r(1), 2, 2001, 2002), coauthorRow(r(1), r(4), 1, 2002, 2002))
    )
    onlyReason(b, RejectReason.DanglingEdge)
    assert(!coauthorEdges(b).exists(_.toId == r(4)))
  }

  test("R-NEP-END: a COAUTHORED_WITH endpoint that is a WORK node is refused") {
    val (a, z) = if (r(0) < W1) (r(0), W1) else (W1, r(0))
    val b = validate(
      withCoauthor(
        coauthorRow(r(0), r(1), 2, 2001, 2002),
        coauthorRow(a, z, 1, 2001, 2001, T("coauthor-edge:v1:" + "a" * 64))
      )
    )
    val rs = coauthorRejects(b)
    assert(
      rs.size == 1 && Set(RejectReason.DanglingEdge, RejectReason.InvalidRecord)
        .contains(rs.head.reason),
      rs
    )
    assert(coauthorEdges(b).size == 1)
  }

  test("R-NEP-END: an AUTHORED edge whose target is a RESEARCHER node is DANGLING_EDGE") {
    val bad = authoredRow(r(0), r(1), "conf/adv/X", 1)
    val b = validate(defaultRows + ("authored" -> (authoredRows :+ bad)))
    val rs = b.rejects.filter(_.subject.startsWith("authored/"))
    assert(rs.map(_.reason) == Vector(RejectReason.DanglingEdge), b.rejects)
  }

  test("R-NEP-END: a non-canonical pair and a self pair are refused, never reordered") {
    val reversed = coauthorRow(r(1), r(0), 2, 2001, 2002, T(coauthorEdgeId(r(0), r(1))))
    val b = validate(withCoauthor(reversed, coauthorRow(r(1), r(2), 1, 2002, 2002)))
    onlyReason(b, RejectReason.InvalidRecord)
    assert(!coauthorEdges(b).exists(e => Set(e.fromId, e.toId) == Set(r(0), r(1))))
    val self = coauthorRow(r(1), r(1), 1, 2002, 2002, T("coauthor-edge:v1:" + "b" * 64))
    val s = validate(withCoauthor(self, coauthorRow(r(1), r(2), 1, 2002, 2002)))
    onlyReason(s, RejectReason.InvalidRecord)
  }

  // ------------------------------------------------------------------ evidence

  test("R-NEP-EV: a null or empty evidence pointer is EVIDENCE_UNRESOLVED") {
    val nullPtr = coauthorRow(r(0), r(1), 2, 2001, 2002).cells + ("edgeId" -> CellValue.Null)
    val emptyPtr = coauthorRow(r(0), r(1), 2, 2001, 2002, T("   "))
    Vector(ExportRow(nullPtr), emptyPtr).foreach { row =>
      val b = validate(withCoauthor(row, coauthorRow(r(1), r(2), 1, 2002, 2002)))
      onlyReason(b, RejectReason.EvidenceUnresolved)
    }
  }

  test(
    "R-NEP-EV: a forged pointer (another pair's, another window's, another policy's) is refused"
  ) {
    val forged = Vector(
      coauthorEdgeId(r(1), r(2)),
      coauthorEdgeId(r(0), r(1), TimeWindow(2001, 2004)),
      coauthorEdgeId(r(0), r(1), TW, "coauthor-v2"),
      "coauthor-edge:v1:" + "c" * 64,
      W1
    )
    forged.foreach { p =>
      val b = validate(
        withCoauthor(
          coauthorRow(r(0), r(1), 2, 2001, 2002, T(p)),
          coauthorRow(r(1), r(2), 1, 2002, 2002)
        )
      )
      onlyReason(b, RejectReason.EvidenceUnresolved)
      assert(coauthorEdges(b).map(e => (e.fromId, e.toId)) == Vector((r(1), r(2))), p)
    }
  }

  test("R-NEP-EV: jointPublicationCount that disagrees with the supporting works is refused") {
    Vector(1L, 3L).foreach { n =>
      val b = validate(
        withCoauthor(coauthorRow(r(0), r(1), n, 2001, 2002), coauthorRow(r(1), r(2), 1, 2002, 2002))
      )
      onlyReason(b, RejectReason.EvidenceUnresolved)
    }
    val zero = validate(
      withCoauthor(coauthorRow(r(0), r(1), 0, 2001, 2002), coauthorRow(r(1), r(2), 1, 2002, 2002))
    )
    assert(coauthorRejects(zero).size == 1 && coauthorEdges(zero).size == 1)
  }

  test("R-NEP-EV: a supporting work that one endpoint did not author is refused") {
    // r(2) never authored W1; forge support saying r(1)-r(2) collaborated on W1 and W2.
    val support = supportRows :+ row(
      "edgeId" -> T(coauthorEdgeId(r(1), r(2))),
      "workId" -> T(W1),
      "window" -> T(Window)
    )
    val b = validate(
      defaultRows + ("coauthor-edge-support" -> support) + ("coauthor-edges" -> Vector(
        coauthorRow(r(0), r(1), 2, 2001, 2002),
        coauthorRow(r(1), r(2), 2, 2001, 2002)
      ))
    )
    onlyReason(b, RejectReason.EvidenceUnresolved)
  }

  test("R-NEP-EV: a supporting ID that is not an accepted WORK node is refused") {
    val support = Vector(
      row("edgeId" -> T(coauthorEdgeId(r(0), r(1))), "workId" -> T(W1), "window" -> T(Window)),
      row(
        "edgeId" -> T(coauthorEdgeId(r(0), r(1))),
        "workId" -> T(work("conf/adv/GHOST")),
        "window" -> T(Window)
      ),
      row("edgeId" -> T(coauthorEdgeId(r(1), r(2))), "workId" -> T(W2), "window" -> T(Window))
    )
    val b = validate(defaultRows + ("coauthor-edge-support" -> support))
    onlyReason(b, RejectReason.EvidenceUnresolved)
  }

  test("R-NEP-EV: without the support table every coauthor edge is unresolved; none is loaded") {
    val b = validate(defaultRows, support = false)
    assert(
      coauthorRejects(b).size == 2 && coauthorRejects(b).forall(
        _.reason == RejectReason.EvidenceUnresolved
      )
    )
    assert(coauthorEdges(b).isEmpty)
    assert(b.edges.count(_.edgeType == EdgeType.Authored) == 5, "other edges still validate")
  }

  test("R-NEP-EV: a pointer with no support rows for its window is refused") {
    val b = validate(defaultRows + ("coauthor-edge-support" -> supportRows.take(2)))
    onlyReason(b, RejectReason.EvidenceUnresolved)
  }

  test("R-NEP-EV: collaboration years that disagree with the supporting works' years are refused") {
    val b = validate(
      withCoauthor(coauthorRow(r(0), r(1), 2, 2002, 2002), coauthorRow(r(1), r(2), 1, 2002, 2002))
    )
    onlyReason(b, RejectReason.EvidenceUnresolved)
  }

  // ------------------------------------------------------------------ years

  test("R-NEP-YEAR: first year after last year is refused") {
    val b = validate(
      withCoauthor(coauthorRow(r(0), r(1), 2, 2002, 2001), coauthorRow(r(1), r(2), 1, 2002, 2002))
    )
    onlyReason(b, RejectReason.InvalidRecord)
  }

  test("R-NEP-YEAR: years outside the row's window, or a window property unlike the partition") {
    val outside = validate(
      withCoauthor(coauthorRow(r(0), r(1), 2, 2000, 2002), coauthorRow(r(1), r(2), 1, 2002, 2002))
    )
    assert(coauthorRejects(outside).size == 1, outside.rejects)
    val wrongWindow = validate(
      withCoauthor(
        coauthorRow(r(0), r(1), 2, 2001, 2002, window = "2001-2004"),
        coauthorRow(r(1), r(2), 1, 2002, 2002)
      )
    )
    onlyReason(wrongWindow, RejectReason.InvalidRecord)
  }

  // ------------------------------------------------------------------ IDs

  test("R-NEP-ID: an edge record whose ID is not the recomputed GraphEdgeId is detected") {
    val e = coauthorEdges(validate(defaultRows)).head
    val tampered = Vector(
      e.copy(id = "graph-edge:v1:" + "d" * 64),
      e.copy(properties =
        e.properties + (GraphRecords.PolicyVersion -> PropertyValue.Text("coauthor-v9"))
      ),
      e.copy(properties =
        e.properties + (GraphRecords.SourceEvidence -> PropertyValue.Text(
          coauthorEdgeId(r(1), r(2))
        ))
      ),
      e.copy(properties = e.properties - GraphRecords.SourceEvidence),
      e.copy(fromId = e.toId, toId = e.fromId)
    )
    tampered.foreach(t => assert(GraphRecords.edgeIdProblem(t).isDefined, t))
    // A CSV whose :ID column was edited is detected after parsing.
    val (_, file) = NeptuneCsv.edgeFiles(Vector(e), 10).head
    val forgedCsv = text(file.body).replace(e.id, "graph-edge:v1:" + "e" * 64)
    val parsed = NeptuneCsv.parseEdges(utf8(forgedCsv)).fold(fail(_), identity)
    assert(parsed.forall(x => GraphRecords.edgeIdProblem(x).isDefined))
  }

  test("R-NEP-ID: a node ID that is not the core stable ID of its type is refused") {
    val badIds =
      Vector("R1", "researcher:v1:orcid:0000-0000-0000-0000", W1, r(0).toUpperCase, r(0) + " ")
    badIds.foreach { id =>
      val rows = defaultRows + ("researchers" -> (researcherRows :+ row(
        "researcherId" -> T(id),
        "displayName" -> T("Impostor"),
        "window" -> T(Window)
      )))
      val b = validate(rows)
      val rs = b.rejects.filter(_.subject.startsWith("researchers/"))
      assert(rs.map(_.reason) == Vector(RejectReason.InvalidRecord), (id, b.rejects))
      assert(!b.nodes.exists(n => n.id == id && n.nodeType == NodeType.Researcher), id)
    }
  }

  test("R-NEP-ID: one node ID with conflicting labels across rows is KEY_CONFLICT; not loaded") {
    val rows = defaultRows + ("researchers" -> (researcherRows :+ row(
      "researcherId" -> T(r(2)),
      "displayName" -> T("Someone Else"),
      "window" -> T(Window)
    )))
    val b = validate(rows)
    assert(b.rejects.count(_.reason == RejectReason.KeyConflict) == 2, b.rejects)
    assert(!b.nodes.exists(_.id == r(2)))
    // r(2) is gone, so its edges dangle instead of loading against a guessed node.
    assert(!b.edges.exists(e => e.fromId == r(2) || e.toId == r(2)))
  }

  // ------------------------------------------------------------------ loader level

  test("R-NEP-LOAD: refused coauthor rows never reach staged CSV and block registration") {
    val rows = defaultRows + ("coauthor-edges" -> Vector(
      coauthorRow(r(0), r(1), 3, 2001, 2002),
      coauthorRow(r(1), r(2), 1, 2002, 2002)
    ))
    val h = new LoaderHarness(SyntheticRun.build(rows))
    val rep = h.neptuneLoader.load(h.directory)
    assert(rep.status == StagingStatus.Incomplete, rep)
    assert(rep.rejects.map(_.reason) == Vector(RejectReason.EvidenceUnresolved))
    assert(h.ledger.rejected.exists(_.reason == RejectReason.EvidenceUnresolved))
    assert(rep.registrations.isEmpty && h.dy.store.items(h.dy.names.artifactRegistry).isEmpty)
    val staged = h.objects.objects.toVector
      .filter(_._1.key.contains("/edges/"))
      .flatMap(f => NeptuneCsv.parseEdges(f._2.body).fold(fail(_), identity))
    assert(staged.count(_.edgeType == EdgeType.CoauthoredWith) == 1)
    assert(
      !staged.exists(e =>
        e.fromId == r(0) && e.toId == r(1) && e.edgeType == EdgeType.CoauthoredWith
      )
    )
    assert(h.ledger.finished.map(_.complete) == Vector(false))
  }

  test("R-NEP-LOAD: the bulk-load request uses configured options and user-provided edge IDs") {
    val h = new LoaderHarness(SyntheticRun.build())
    assert(h.neptuneLoader.load(h.directory).status == StagingStatus.Complete)
    val req = h.bulk.requests.head
    val opts = Settings.neptune.loader
    assert(req.format == opts.format && req.mode == opts.mode && req.iamRoleArn == opts.loadRoleArn)
    assert(req.parallelism == opts.parallelism && req.failOnError == opts.failOnError)
    assert(req.userProvidedEdgeIds)
    assert(
      req.source.startsWith(s"s3://${Buckets.curated}/adv/test/graph/") && req.source.endsWith(
        "/nodes/"
      )
    )
  }
}
