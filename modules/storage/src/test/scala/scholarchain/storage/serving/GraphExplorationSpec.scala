package scholarchain.storage.serving

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{EdgeType, GraphEdgeId, NodeType, ResearcherId}
import scholarchain.storage.config.GraphExplorationSettings
import scholarchain.storage.fakes._
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.graph.{
  AllowlistedGraphReader,
  CollaborationTemplates,
  CypherGuard,
  ReadTemplates
}
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._

/**
 * Evaluates the graph exploration templates (`coauthors-of`, `coauthors-after`, `researcher-node`,
 * `work-node`) with openCypher semantics over coauthor edges and node rows. Any other text is
 * refused. `delayMillis` sleeps before answering; `failure` answers every call with an error;
 * `tamper` rewrites rows.
 */
final class FakeExplorationGraph(
    templates: ReadTemplates,
    edges: Vector[CoauthorEdge],
    names: Map[String, String],
    nodeRows: Map[String, ujson.Obj],
    delayMillis: Long = 0,
    failure: Option[StorageError] = None,
    tamper: ujson.Obj => ujson.Obj = identity
) extends OpenCypherExecutor {
  val calls: mutable.Buffer[(String, ujson.Obj)] = mutable.Buffer.empty
  private val byText = templates.all.values.map(t => t.text -> t.id).toMap

  private def edgeJson(e: CoauthorEdge): ujson.Obj = ujson.Obj(
    "edgeId" -> e.graphEdgeId,
    "coauthorEdgeId" -> e.coauthorEdgeId,
    "window" -> e.window,
    "jointPublicationCount" -> e.jointPublicationCount.toDouble,
    "firstCollaborationYear" -> e.firstCollaborationYear.toDouble,
    "lastCollaborationYear" -> e.lastCollaborationYear.toDouble,
    "policyVersion" -> e.provenance.policyVersion,
    "evidenceTable" -> e.provenance.evidenceTable.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
    "runId" -> e.provenance.runId,
    "snapshot" -> e.provenance.snapshot
  )

  def execute(query: String, p: ujson.Obj): Either[StorageError, ujson.Value] = {
    if (delayMillis > 0) Thread.sleep(delayMillis)
    val id = byText.getOrElse(query, "")
    calls += ((id, p))
    def other(e: CoauthorEdge, r: String) = if (e.researcherA == r) e.researcherB else e.researcherA
    def coauthors(after: Option[(Long, String)]) = {
      val r = p("researcherId").str
      edges
        .filter(e => e.window == p("window").str && (e.researcherA == r || e.researcherB == r))
        .filter(e =>
          after.forall { case (n, x) =>
            e.jointPublicationCount < n || (e.jointPublicationCount == n && other(e, r) > x)
          }
        )
        .sortBy(e => (-e.jointPublicationCount, other(e, r)))
        .take(p("fetchLimit").num.toInt)
        .map(e =>
          ujson.Obj(
            "coauthorId" -> other(e, r),
            "name" -> names.get(other(e, r)).fold[ujson.Value](ujson.Null)(ujson.Str(_)),
            "edge" -> edgeJson(e),
            "jointPublicationCount" -> e.jointPublicationCount.toDouble
          )
        )
    }
    val rows: Option[Vector[ujson.Obj]] = id match {
      case CollaborationTemplates.CoauthorsOf => Some(coauthors(None))
      case CollaborationTemplates.CoauthorsAfter =>
        Some(coauthors(Some((p("afterCount").num.toLong, p("afterId").str))))
      case CollaborationTemplates.ResearcherNode =>
        Some(
          nodeRows.get(p("researcherId").str).filter(_.value.contains("researcherId")).toVector
        )
      case CollaborationTemplates.WorkNode =>
        Some(nodeRows.get(p("workId").str).filter(_.value.contains("workId")).toVector)
      case _ => None
    }
    failure match {
      case Some(e) => Left(e)
      case None =>
        rows match {
          case None =>
            Left(StorageError.Permanent("execute", "the fake evaluates only exploration templates"))
          case Some(rs) => Right(ujson.Obj("results" -> ujson.Arr.from(rs.map(tamper))))
        }
    }
  }
}

class GraphExplorationSpec extends AnyFunSuite {
  private val neptune = TestSupport.settings().neptune
  private val templates = ReadTemplates.fromSettings(neptune).fold(e => fail(e.mkString), identity)
  private val W = "2001-2004"
  private val Run = SparkRunFixture.RunIdValue
  private val Snap = SparkRunFixture.Snapshot
  private val Limits = GraphExplorationLimits(
    maxDepth = 3,
    maxResultLimit = 10,
    maxFanout = 10,
    maxExpandedNodes = 30,
    maxCursorBytes = 1024,
    timeoutMillis = 2000
  )
  private val Coauthored = Vector(EdgeType.CoauthoredWith)

  /** A valid ORCID-based researcher ID for `n` (ISO 7064 MOD 11-2 check digit). */
  private def researcher(n: Int): String = {
    val base = f"$n%015d"
    val total = base.foldLeft(0)((t, ch) => ((t + (ch - '0')) * 2) % 11)
    val r = (12 - total) % 11
    val digits = base + (if (r == 10) "X" else r.toString)
    val orcid = digits.grouped(4).mkString("-")
    ResearcherId.orcid(orcid).fold(e => fail(e), identity)
  }

  private def edge(a0: String, b0: String, count: Long, w: String = W, run: String = Run) = {
    val (a, b) = if (a0 < b0) (a0, b0) else (b0, a0)
    val ce = coauthorEdgeId(a, b, w)
    val year = windowOf(w).startYear
    CoauthorEdge(
      GraphEdgeId.of(EdgeType.CoauthoredWith, a, b, CoauthorPolicy, ce).toOption.get,
      ce,
      a,
      b,
      w,
      count,
      year,
      year,
      GraphProvenance(run, Snap, CoauthorPolicy, ce, Some(SupportTable))
    )
  }

  private def researcherRow(id: String, name: String, run: String = Run): ujson.Obj =
    ujson.Obj(
      "researcherId" -> id,
      "name" -> name,
      "runId" -> run,
      "snapshot" -> Snap
    )

  private def withIdentity(id: String): ujson.Obj = {
    val row = researcherRow(id, names(id))
    IdentityFixtures.resultRow(id, W).value.foreach { case (k, v) => row(k) = v }
    row
  }

  private val workRow: ujson.Obj =
    ujson.Obj("workId" -> W1, "title" -> workInfo(W1)._1, "runId" -> Run, "snapshot" -> Snap)

  /**
   * The fixture graph in 2001-2004: A-B (2), A-C (1), B-C (1), C-D (1), plus D-E (3) and E-F (1) so
   * a depth-3 neighborhood of A exists. A carries its identity properties; B, C, D, E, F not.
   */
  private val F = researcher(77)
  private val baseEdges: Vector[CoauthorEdge] =
    Vector(edge(A, B, 2), edge(A, C, 1), edge(B, C, 1), edge(C, D, 1), edge(D, E, 3), edge(E, F, 1))
  private val nodeNames: Map[String, String] = names ++ Map(E -> "Eve E", F -> "Fay F")
  private val baseRows: Map[String, ujson.Obj] =
    Map(A -> withIdentity(A), W1 -> workRow) ++
      Vector(B, C, D, E, F).map(r => r -> researcherRow(r, nodeNames(r))).toMap

  /**
   * A star: S joined to 12 researchers (counts 1..3), and each leaf L_i joined to one more node.
   */
  private val S = researcher(1000)
  private val leaves = (1 to 12).map(i => researcher(1000 + i)).toVector
  private val outer = (1 to 12).map(i => researcher(2000 + i)).toVector
  private val starEdges: Vector[CoauthorEdge] =
    leaves.zipWithIndex.map { case (l, i) => edge(S, l, (i % 3 + 1).toLong) } ++
      leaves.zip(outer).map { case (l, o) => edge(l, o, 1) }
  private val starRows: Map[String, ujson.Obj] =
    (S +: (leaves ++ outer)).map(r => r -> researcherRow(r, s"R ${r.takeRight(6)}")).toMap

  private def adapter(
      edges: Vector[CoauthorEdge] = baseEdges,
      rows: Map[String, ujson.Obj] = baseRows,
      limits: GraphExplorationLimits = Limits,
      delay: Long = 0,
      failure: Option[StorageError] = None,
      tamper: ujson.Obj => ujson.Obj = identity
  ) = {
    val exec = new FakeExplorationGraph(templates, edges, nodeNames, rows, delay, failure, tamper)
    val p = NeptuneGraphExploration(
      new AllowlistedGraphReader(exec, templates),
      neptune,
      Run,
      GraphExplorationSettings(limits, 2, 4)
    ).fold(e => fail(e), identity)
    (p, exec)
  }

  private def memory(
      edges: Vector[CoauthorEdge] = baseEdges,
      rows: Map[String, ujson.Obj] = baseRows,
      limits: GraphExplorationLimits = Limits
  ): InMemoryGraphExploration = {
    val (neptunePort, _) = adapter(edges, rows)
    val nodes = rows.keys.toVector.sorted.flatMap(id => ok(neptunePort.node(id, None)))
    neptunePort.close()
    new InMemoryGraphExploration(
      nodes,
      CollaborationSnapshot(
        neptune.windows,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        Vector.empty,
        edges,
        nodeNames,
        Vector.empty
      ),
      Run,
      limits
    )
  }

  private def ok[A](e: Either[CollaborationReadError, A]): A =
    e.fold(x => fail(x.message), identity)

  private def req(
      node: String,
      depth: Int,
      limit: Int,
      after: Option[String] = None,
      window: String = W,
      types: Vector[EdgeType] = Coauthored,
      timeout: Option[Long] = None
  ) = NeighborRequest(node, window, types, depth, limit, after, timeout)

  /** Every page of a request, following `next` (bounded by `maxPages`). */
  private def allPages(
      port: GraphExplorationPort,
      node: String,
      depth: Int,
      limit: Int,
      maxPages: Int = 50
  ): Vector[NeighborPage] = {
    val out = Vector.newBuilder[NeighborPage]
    var cursor: Option[String] = None
    var pages = 0
    var more = true
    while (more) {
      val page = ok(port.neighbors(req(node, depth, limit, cursor))).getOrElse(fail("no page"))
      out += page
      pages += 1
      assert(pages <= maxPages, "pagination did not end")
      assert(page.truncated == page.next.isDefined)
      cursor = page.next
      more = page.next.isDefined
    }
    out.result()
  }

  // ---- Templates

  test("the exploration templates are allowlisted, read-only, and use only their parameters") {
    Vector(
      CollaborationTemplates.CoauthorsAfter,
      CollaborationTemplates.ResearcherNode,
      CollaborationTemplates.WorkNode
    ).foreach { id =>
      val t = templates.all.getOrElse(id, fail(s"$id is not allowlisted"))
      assert(CypherGuard.readOnly(t.text) == Right(()), id)
    }
    val after = templates.all(CollaborationTemplates.CoauthorsAfter)
    assert(after.text.contains("e.jointPublicationCount < $afterCount"))
    assert(after.text.contains("id(c) > $afterId"))
    val bad = new AllowlistedGraphReader(
      new FakeExplorationGraph(templates, Vector.empty, Map.empty, Map.empty),
      templates
    )
    val params = Map(
      "researcherId" -> QueryParam.Text(A),
      "window" -> QueryParam.Text(W),
      "afterCount" -> QueryParam.Integer(0),
      "afterId" -> QueryParam.Text(B),
      "fetchLimit" -> QueryParam.Integer(2)
    )
    assert(
      bad
        .read(CollaborationTemplates.CoauthorsAfter, params)
        .left
        .exists(_.isInstanceOf[GraphReadError.InvalidParameters])
    )
  }

  // ---- Node reads

  test(
    "node: a researcher with identity, one without, and a work are typed views with provenance"
  ) {
    val (p, exec) = adapter()
    val a = ok(p.node(A, None)).getOrElse(fail("A not found"))
    assert(
      a == ResearcherNodeView(
        A,
        names(A),
        Some(IdentityFixtures.expected(A, W)),
        GraphNodeSource(Run, Snap)
      )
    )
    assert(a.nodeType == NodeType.Researcher)
    val b = ok(p.node(B, None)).getOrElse(fail("B not found"))
    assert(b == ResearcherNodeView(B, names(B), None, GraphNodeSource(Run, Snap)))
    val w = ok(p.node(W1, Some(500))).getOrElse(fail("W1 not found"))
    assert(w == WorkNodeView(W1, workInfo(W1)._1, GraphNodeSource(Run, Snap)))
    assert(
      exec.calls.map(_._1).toVector == Vector(
        CollaborationTemplates.ResearcherNode,
        CollaborationTemplates.ResearcherNode,
        CollaborationTemplates.WorkNode
      )
    )
    p.close()
  }

  test("node: an unknown node is None") {
    val (p, _) = adapter()
    assert(ok(p.node(researcher(4242), None)).isEmpty)
    assert(ok(p.node(W2, None)).isEmpty)
    p.close()
  }

  test(
    "node: a malformed ID, an unsupported node type, or a deadline above the bound is refused before any call"
  ) {
    val (p, exec) = adapter()
    assert(p.node("not-an-id", None).left.exists(_.isInstanceOf[InvalidParameters]))
    assert(p.node(V1, None).left.exists(_.isInstanceOf[InvalidParameters]))
    assert(p.node(A, Some(Limits.timeoutMillis + 1)).left.exists(_.isInstanceOf[InvalidParameters]))
    assert(p.node(A, Some(0)).left.exists(_.isInstanceOf[InvalidParameters]))
    assert(exec.calls.isEmpty)
    assert(p.supportedNodeTypes == Vector(NodeType.Researcher, NodeType.Work))
    p.close()
  }

  test("node: another run, a partial identity, or another node's row refuses the read") {
    val other = baseRows + (B -> researcherRow(B, names(B), SparkRunFixture.UpstreamRunId))
    assert(
      adapter(rows = other)._1
        .node(B, None)
        .left
        .exists(e => e.isInstanceOf[Malformed] && e.message.contains("serving run"))
    )
    val partial = researcherRow(C, names(C))
    partial("nameKey") = "cy c"
    assert(
      adapter(rows = baseRows + (C -> partial))._1
        .node(C, None)
        .left
        .exists(_.isInstanceOf[Malformed])
    )
    assert(
      adapter(rows = baseRows + (D -> researcherRow(C, names(C))))._1
        .node(D, None)
        .left
        .exists(_.isInstanceOf[Malformed])
    )
  }

  test("node: a slow store is a Timeout naming the template; a store failure is Store") {
    val (slow, _) = adapter(delay = 400)
    assert(slow.node(A, Some(50)) == Left(Timeout("node/researcher-node", 50)))
    slow.close()
    val boom = StorageError.Permanent("execute", "AccessDenied")
    val (failing, _) = adapter(failure = Some(boom))
    assert(failing.node(A, None) == Left(Store(boom)))
    failing.close()
  }

  // ---- Neighborhoods

  test("neighbors depth 1: keyset pages in port order, no duplicates, no gaps, store-side cursor") {
    val (p, exec) = adapter(starEdges, starRows)
    val pages = allPages(p, S, 1, 5)
    assert(pages.size == 3 && pages.map(_.items.size) == Vector(5, 5, 2))
    val ids = pages.flatMap(_.items.map(_.neighborId))
    assert(ids.distinct.size == ids.size && ids.toSet == leaves.toSet)
    val all = pages.flatMap(_.items)
    assert(all == all.sorted(GraphExplorationRules.itemOrder))
    assert(all.map(_.edge.jointPublicationCount).take(4) == Vector(3L, 3L, 3L, 3L))
    assert(all.forall(i => i.depth == 1 && i.path.researcherIds == Vector(S, i.neighborId)))
    val used = exec.calls.map(_._1).filter(_ != CollaborationTemplates.ResearcherNode).toVector
    assert(used == Vector("coauthors-of", "coauthors-after", "coauthors-after"))
    val second = exec.calls.filter(_._1 == "coauthors-after").head._2
    assert(
      second("afterCount") == ujson.Num(pages(0).items.last.edge.jointPublicationCount.toDouble)
    )
    assert(second("afterId") == ujson.Str(pages(0).items.last.neighborId))
    assert(second("fetchLimit") == ujson.Num(6))
    p.close()
  }

  test("neighbors depth 2 and 3: exact breadth-first levels, witness paths, ordered pages") {
    val (p, _) = adapter()
    val two = allPages(p, A, 2, 1)
    assert(two.map(_.items.map(_.neighborId)) == Vector(Vector(B), Vector(C), Vector(D)))
    val d = two.last.items.head
    assert(
      d.depth == 2 && d.path.researcherIds == Vector(
        A,
        C,
        D
      ) && d.edge.coauthorEdgeId == coauthorEdgeId(C, D, W)
    )
    val three = allPages(p, A, 3, 2).flatMap(_.items)
    assert(three.map(i => (i.neighborId, i.depth)) == Vector((B, 1), (C, 1), (D, 2), (E, 3)))
    assert(three.last.path.researcherIds == Vector(A, C, D, E))
    assert(three.last.path.hops.map(_.edge.window).distinct == Vector(W))
    assert(three.forall(i => i.path.hops.size == i.depth && i.nodeType == NodeType.Researcher))
    assert(three.find(_.neighborId == B).flatMap(_.name).contains(names(B)))
    p.close()
  }

  test(
    "neighbors: the witness parent is the strongest edge into the previous level, then the smallest ID"
  ) {
    // X has two depth-1 neighbors P and Q that both reach Z; Q-Z is stronger, so Z's path is via Q.
    val X = researcher(501); val P = researcher(502); val Q = researcher(503);
    val Z = researcher(504)
    val es = Vector(edge(X, P, 1), edge(X, Q, 1), edge(P, Z, 1), edge(Q, Z, 2))
    val rows = Vector(X, P, Q, Z).map(r => r -> researcherRow(r, "n")).toMap
    val (p, _) = adapter(es, rows)
    val z = allPages(p, X, 2, 10).flatMap(_.items).find(_.neighborId == Z).get
    assert(z.path.researcherIds == Vector(X, Q, Z) && z.edge.jointPublicationCount == 2)
    val tie = Vector(edge(X, P, 1), edge(X, Q, 1), edge(P, Z, 1), edge(Q, Z, 1))
    val (pt, _) = adapter(tie, rows)
    val zt = allPages(pt, X, 2, 10).flatMap(_.items).find(_.neighborId == Z).get
    assert(zt.path.researcherIds == Vector(X, Vector(P, Q).min, Z))
    p.close(); pt.close()
  }

  test("neighbors: deeper pages are stable across page sizes (no duplicates or gaps)") {
    val (p, _) = adapter(starEdges, starRows, Limits.copy(maxFanout = 12))
    val reference = allPages(p, S, 2, 10).flatMap(_.items)
    assert(reference.size == 24 && reference.map(_.neighborId).distinct.size == 24)
    Vector(1, 3, 7).foreach { n =>
      assert(allPages(p, S, 2, n).flatMap(_.items) == reference, n)
    }
    p.close()
  }

  test("neighbors: an unknown start node is None; a researcher without edges has an empty page") {
    val (p, _) = adapter()
    assert(ok(p.neighbors(req(researcher(4242), 2, 5))).isEmpty)
    val lone = researcher(4343)
    val (q, _) = adapter(rows = baseRows + (lone -> researcherRow(lone, "Lone")))
    val page = ok(q.neighbors(req(lone, 2, 5))).get
    assert(page.items.isEmpty && !page.truncated && page.next.isEmpty)
    p.close(); q.close()
  }

  test("neighbors: bounds and malformed parameters are refused before any store call") {
    val (p, exec) = adapter()
    def refused(r: NeighborRequest) =
      assert(p.neighbors(r).left.exists(_.isInstanceOf[InvalidParameters]), r)
    refused(req(A, 0, 5))
    refused(req(A, Limits.maxDepth + 1, 5))
    refused(req(A, 1, 0))
    refused(req(A, 1, Limits.maxResultLimit + 1))
    refused(req(A, 1, 5, types = Vector.empty))
    refused(req(A, 1, 5, types = Vector(EdgeType.Authored)))
    refused(req(A, 1, 5, types = Vector(EdgeType.CoauthoredWith, EdgeType.CoauthoredWith)))
    refused(req(W1, 1, 5))
    refused(req("researcher:nope", 1, 5))
    refused(req(A, 1, 5, window = "2004-2001"))
    refused(req(A, 1, 5, timeout = Some(Limits.timeoutMillis + 1)))
    refused(req(A, 1, 5, after = Some("not a cursor!")))
    refused(req(A, 1, 5, after = Some("x" * (Limits.maxCursorBytes + 1))))
    assert(exec.calls.isEmpty)
    assert(p.supportedEdgeTypes == Vector(EdgeType.CoauthoredWith))
    assert(
      p.neighbors(req(A, 1, 5, window = "1990-1999")) ==
        Left(WindowNotLoaded("1990-1999", neptune.windows.sorted, "neptune"))
    )
    assert(exec.calls.isEmpty)
    p.close()
  }

  test("neighbors: a cursor of another request or another serving run is refused") {
    val (p, exec) = adapter()
    val next = ok(p.neighbors(req(A, 2, 1))).get.next.get
    exec.calls.clear()
    Vector(
      req(B, 2, 1, Some(next)),
      req(A, 3, 1, Some(next)),
      req(A, 2, 1, Some(next), window = "2001-2002")
    ).foreach(r => assert(p.neighbors(r).left.exists(_.isInstanceOf[InvalidParameters]), r))
    val otherRun = NeptuneGraphExploration(
      new AllowlistedGraphReader(exec, templates),
      neptune,
      SparkRunFixture.UpstreamRunId,
      GraphExplorationSettings(Limits, 1, 1)
    ).fold(e => fail(e), identity)
    val r = otherRun.neighbors(req(A, 2, 1, Some(next)))
    assert(
      r.left.exists(e => e.isInstanceOf[InvalidParameters] && e.message.contains("serving run")),
      r
    )
    assert(exec.calls.isEmpty)
    assert(ok(p.neighbors(req(A, 2, 1, Some(next)))).get.items.map(_.neighborId) == Vector(C))
    p.close(); otherRun.close()
  }

  test(
    "neighbors: more than max-fanout edges on an expanded node, or too many expanded nodes, is ScanBoundExceeded"
  ) {
    val (fan, _) = adapter(starEdges, starRows, Limits.copy(maxFanout = 11))
    assert(fan.neighbors(req(S, 2, 5)) == Left(ScanBoundExceeded("neighbors", 12, 11)))
    // depth 1 is keyset-paged, so the fanout bound does not apply to it
    assert(ok(fan.neighbors(req(S, 1, 5))).get.items.size == 5)
    fan.close()
    val (wide, _) = adapter(starEdges, starRows, Limits.copy(maxFanout = 12, maxExpandedNodes = 12))
    assert(wide.neighbors(req(S, 2, 5)) == Left(ScanBoundExceeded("neighbors", 13, 12)))
    wide.close()
    val (enough, _) =
      adapter(starEdges, starRows, Limits.copy(maxFanout = 12, maxExpandedNodes = 13))
    assert(ok(enough.neighbors(req(S, 2, 5))).get.items.size == 5)
    enough.close()
  }

  test(
    "neighbors: a slow graph is a Timeout within the per-call deadline; a store failure is Store"
  ) {
    val (slow, _) = adapter(delay = 300)
    assert(
      slow.neighbors(req(A, 2, 5, timeout = Some(100))) == Left(
        Timeout("neighbors/researcher-node", 100)
      )
    )
    slow.close()
    val boom = StorageError.Transient("execute", "503")
    val (failing, _) = adapter(failure = Some(boom))
    assert(failing.neighbors(req(A, 2, 5)) == Left(Store(boom)))
    failing.close()
  }

  test("neighbors: an edge from another run or with wrong IDs refuses the whole page") {
    val other = baseEdges.map(e =>
      if (e.researcherA == C || e.researcherB == C)
        e.copy(provenance = e.provenance.copy(runId = SparkRunFixture.UpstreamRunId))
      else e
    )
    val r = adapter(other)._1.neighbors(req(A, 2, 5))
    assert(r.left.exists(e => e.isInstanceOf[Malformed] && e.message.contains("serving run")), r)
    def swap(o: ujson.Obj): ujson.Obj =
      if (!o.value.contains("edge")) o
      else {
        val e = o("edge").obj.clone()
        e("coauthorEdgeId") = coauthorEdgeId(A, D, W)
        ujson.Obj.from(o.value.toSeq :+ ("edge" -> ujson.Obj.from(e)))
      }
    assert(adapter(tamper = swap)._1.neighbors(req(A, 1, 5)).left.exists(_.isInstanceOf[Malformed]))
  }

  test("bounds that do not fit the graph allowlist are refused at construction") {
    val exec = new FakeExplorationGraph(templates, baseEdges, nodeNames, baseRows)
    val reader = new AllowlistedGraphReader(exec, templates)
    Vector(
      Limits.copy(maxResultLimit = neptune.maxResultLimit + 1),
      Limits.copy(maxFanout = neptune.maxResultLimit + 1)
    ).foreach(l =>
      assert(
        NeptuneGraphExploration(reader, neptune, Run, GraphExplorationSettings(l, 1, 1)).isLeft,
        l
      )
    )
  }

  test("the in-memory port agrees with the adapter on nodes, every page, and every error") {
    Vector((baseEdges, baseRows), (starEdges, starRows)).foreach { case (es, rows) =>
      val (p, _) = adapter(es, rows, Limits.copy(maxFanout = 12, maxExpandedNodes = 20))
      val mem = memory(es, rows, Limits.copy(maxFanout = 12, maxExpandedNodes = 20))
      (rows.keys.toVector :+ researcher(9999)).foreach(id =>
        assert(mem.node(id, None) == p.node(id, None), id)
      )
      for {
        start <- rows.keys.toVector.filter(_.startsWith("researcher")); d <- 1 to 3;
        n <- Vector(1, 4)
      } {
        var cursor: Option[String] = None
        var more = true
        var guard = 0
        while (more && guard < 40) {
          val a = p.neighbors(req(start, d, n, cursor))
          assert(mem.neighbors(req(start, d, n, cursor)) == a, (start, d, n, cursor))
          cursor = a.toOption.flatten.flatMap(_.next)
          more = cursor.isDefined
          guard += 1
        }
      }
      p.close()
    }
    val (tight, _) = adapter(starEdges, starRows, Limits.copy(maxFanout = 11))
    val memTight = memory(starEdges, starRows, Limits.copy(maxFanout = 11))
    assert(memTight.neighbors(req(S, 2, 5)) == tight.neighbors(req(S, 2, 5)))
    assert(
      memTight.neighbors(req(S, 2, 5, window = "1990-1999")) == tight.neighbors(
        req(S, 2, 5, window = "1990-1999")
      )
    )
    tight.close()
  }

  // ---- Cursor length floor (repair-01, finding 2)

  /** Hashed `researcher-identity:v1:` IDs: the longest researcher IDs the core rules allow. */
  private def identityId(n: Int): String =
    scholarchain.core.StableId
      .derive(scholarchain.core.IdNamespace.ResearcherIdentity, Vector(s"cluster-$n"))
      .fold(e => fail(e), identity)

  private val floor = NeighborCursor.floor(Limits.maxDepth, neptune.windows)

  test("the cursor floor is derived from the longest core IDs and refused below it at build") {
    assert(NeighborCursor.LongestResearcherId.length == identityId(1).length)
    assert(NeighborCursor.LongestRunId.length == Run.length)
    assert(floor > 256, floor)
    val exec = new FakeExplorationGraph(templates, baseEdges, nodeNames, baseRows)
    val reader = new AllowlistedGraphReader(exec, templates)
    def build(bytes: Int) =
      NeptuneGraphExploration(
        reader,
        neptune,
        Run,
        GraphExplorationSettings(Limits.copy(maxCursorBytes = bytes), 1, 1)
      )
    Vector(256, floor - 1).foreach { b =>
      val r = build(b)
      assert(r.left.exists(m => m.contains("max-cursor-bytes") && m.contains(s"floor $floor")), r)
    }
    build(floor).fold(e => fail(e), _.close())
    // the floor grows with the digits of max-depth
    assert(NeighborCursor.floor(10, neptune.windows) > floor)
  }

  test("at the floor, a worst-case cursor (longest IDs, largest count) pages end to end") {
    val X = identityId(1)
    val Ys = (2 to 5).map(identityId).toVector
    val huge = ReadTemplates.MaxExactCount
    val es = Ys.map(y => edge(X, y, huge)) :+ edge(Ys.head, identityId(6), huge)
    val rows = (X +: Ys :+ identityId(6)).map(r => r -> researcherRow(r, "n")).toMap
    val (p, _) = adapter(es, rows, Limits.copy(maxCursorBytes = floor))
    val pages = allPages(p, X, Limits.maxDepth, 1)
    val cursors = pages.flatMap(_.next)
    assert(cursors.nonEmpty && cursors.map(_.length).max == floor, cursors.map(_.length))
    assert(pages.flatMap(_.items).map(_.neighborId).toSet == (Ys :+ identityId(6)).toSet)
    p.close()
  }

  test("encode-time check: a cursor longer than max-cursor-bytes is a typed error, never emitted") {
    val mem = memory(limits = Limits.copy(maxCursorBytes = 64))
    val r = mem.neighbors(req(A, 2, 1))
    assert(
      r.left.exists {
        case Store(StorageError.Permanent("neighbors/cursor", m)) =>
          m.contains("above max-cursor-bytes 64")
        case _ => false
      },
      r
    )
    // a last page needs no cursor, so it is still served
    assert(mem.neighbors(req(A, 2, 10)).exists(_.exists(_.next.isEmpty)))
  }
}
