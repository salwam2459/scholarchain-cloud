package scholarchain.storage.serving

import scala.collection.mutable

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{EdgeType, GraphEdgeId}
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
 * Evaluates the collaboration templates over a set of COAUTHORED_WITH edges with openCypher
 * semantics (undirected match, no edge repeated within a path, exactly d hops for
 * `shortest-paths-d<d>`, LIMIT `$fetchLimit`). Any other text is refused. `delayMillis` sleeps
 * before answering; `tamper` rewrites rows.
 */
final class FakeCollaborationGraph(
    templates: ReadTemplates,
    edges: Vector[CoauthorEdge],
    names: Map[String, String],
    delayMillis: Long = 0,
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
    val rows: Option[Vector[ujson.Obj]] = id match {
      case CollaborationTemplates.CoauthorsOf =>
        val r = p("researcherId").str
        Some(
          edges
            .filter(e => e.window == p("window").str && (e.researcherA == r || e.researcherB == r))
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
        )
      case CollaborationTemplates.CoauthorEdge =>
        Some(
          edges
            .filter(_.graphEdgeId == p("edgeId").str)
            .map(e =>
              ujson.Obj(
                "researcherA" -> e.researcherA,
                "researcherB" -> e.researcherB,
                "edge" -> edgeJson(e)
              )
            )
        )
      case s if s.startsWith("shortest-paths-d") =>
        val d = s.stripPrefix("shortest-paths-d").toInt
        val w = p("window").str
        val to = p("toResearcherId").str
        val out = mutable.Buffer.empty[ujson.Obj]
        val limit = p("fetchLimit").num.toInt
        def walk(u: String, nodes: Vector[String], used: Vector[CoauthorEdge]): Unit =
          if (out.size < limit) {
            if (used.size == d) {
              if (u == to)
                out += ujson.Obj(
                  "researcherIds" -> ujson.Arr.from(nodes.map(ujson.Str(_))),
                  "hops" -> ujson.Arr.from(used.map(edgeJson))
                )
            } else
              edges
                .filter(e =>
                  e.window == w && (e.researcherA == u || e.researcherB == u) && !used.contains(e)
                )
                .sortBy(other(_, u))
                .foreach(e => walk(other(e, u), nodes :+ other(e, u), used :+ e))
          }
        val from = p("fromResearcherId").str
        walk(from, Vector(from), Vector.empty)
        Some(out.toVector)
      case _ => None
    }
    rows match {
      case None =>
        Left(StorageError.Permanent("execute", "the fake evaluates only collaboration templates"))
      case Some(rs) => Right(ujson.Obj("results" -> ujson.Arr.from(rs.map(tamper))))
    }
  }
}

class NeptuneCollaborationReadsSpec extends AnyFunSuite {
  private val settings = TestSupport.settings().neptune
  private val templates = ReadTemplates.fromSettings(settings).fold(e => fail(e.mkString), identity)
  private val W = "2001-2004"
  private val Run = SparkRunFixture.RunIdValue
  private val read = ServingFixtures.readSettings()
  private val limits = read.limits(settings.maxPathDepth)

  def edge(
      a: String,
      b: String,
      w: String,
      works: Vector[String],
      run: String = Run
  ): CoauthorEdge = {
    val ce = coauthorEdgeId(a, b, w)
    val years = works.map(workInfo(_)._2)
    CoauthorEdge(
      GraphEdgeId.of(EdgeType.CoauthoredWith, a, b, CoauthorPolicy, ce).toOption.get,
      ce,
      a,
      b,
      w,
      works.size.toLong,
      years.min,
      years.max,
      GraphProvenance(run, SparkRunFixture.Snapshot, CoauthorPolicy, ce, Some(SupportTable))
    )
  }

  private val graphEdges: Vector[CoauthorEdge] =
    GraphFixtures.Windows.flatMap(w => pairsIn(w).map { case ((a, b), ws) => edge(a, b, w, ws) })

  /** A diamond A-B-D, A-C-D in 2001-2004 (two shortest A-D paths). */
  private val diamond: Vector[CoauthorEdge] =
    Vector((A, B), (A, C), (B, D), (C, D)).map { case (a, b) => edge(a, b, W, Vector(W2)) }

  private def port(
      es: Vector[CoauthorEdge] = graphEdges,
      delay: Long = 0,
      timeout: Long = read.timeoutMillis,
      tamper: ujson.Obj => ujson.Obj = identity
  ) = {
    val exec = new FakeCollaborationGraph(templates, es, names, delay, tamper)
    val p = NeptuneCollaborationReads(
      new AllowlistedGraphReader(exec, templates),
      settings,
      Run,
      limits,
      new ReadDeadline(timeout, 2, 4)
    ).fold(e => fail(e), identity)
    (p, exec)
  }
  private def ok[A](e: Either[CollaborationReadError, A]): A =
    e.fold(x => fail(x.message), identity)

  test("the templates are read-only, allowlisted, one per depth, and bounded by fetchLimit") {
    val ids = CollaborationTemplates.templates(settings.maxPathDepth).map(_.id)
    assert(
      ids == Vector("coauthors-of", "coauthor-edge") ++ (1 to settings.maxPathDepth).map(d =>
        s"shortest-paths-d$d"
      ) ++ Vector("coauthors-after", "researcher-node", "work-node")
    )
    ids.foreach { id =>
      val t = templates.all(id)
      assert(CypherGuard.readOnly(t.text) == Right(()), id)
    }
    (1 to settings.maxPathDepth).foreach(d =>
      assert(templates.all(s"shortest-paths-d$d").text.contains(s"*$d..$d]"))
    )
    assert(!templates.all.contains(s"shortest-paths-d${settings.maxPathDepth + 1}"))
  }

  test("coauthors: fetch limit + 1, port order, truncation, every edge field checked") {
    val (p, exec) = port()
    val two = ok(p.coauthorsOf(C, W, 2))
    assert(two.items.map(_.coauthorId) == Vector(A, B) && two.truncated)
    assert(exec.calls.last._2("fetchLimit") == ujson.Num(3))
    val all = ok(p.coauthorsOf(C, W, 5))
    assert(all.items.map(_.coauthorId) == Vector(A, B, D) && !all.truncated)
    val ab = ok(p.coauthorsOf(A, W, 5)).items.head
    assert(
      ab.coauthorId == B && ab.edge.jointPublicationCount == 2 && ab.edge.firstCollaborationYear == 2001
    )
    assert(
      ab.edge.lastCollaborationYear == 2002 && ab.edge.provenance.runId == Run && ab.coauthorName
        .contains(names(B))
    )
    assert(ab.edge.provenance.evidenceTable.contains(SupportTable))
  }

  test("one edge by graph-edge ID, or None") {
    val (p, _) = port()
    val e = graphEdges.find(_.window == W).get
    assert(ok(p.coauthorEdge(e.graphEdgeId)).contains(e))
    val missing = GraphEdgeId
      .of(EdgeType.CoauthoredWith, A, E, CoauthorPolicy, coauthorEdgeId(A, E, W))
      .toOption
      .get
    assert(ok(p.coauthorEdge(missing)).isEmpty)
    assert(p.coauthorEdge(e.coauthorEdgeId).left.exists(_.isInstanceOf[InvalidParameters]))
  }

  test("shortest paths: one template per depth, never deeper than the caller's maxDepth") {
    val (p, exec) = port()
    val r = ok(p.shortestPaths(A, D, W, 3, 5))
    assert(r.distance.contains(2) && r.paths.items.map(_.researcherIds) == Vector(Vector(A, C, D)))
    assert(
      r.paths.items.head.hops.map(_.edge.coauthorEdgeId) == Vector(
        coauthorEdgeId(A, C, W),
        coauthorEdgeId(C, D, W)
      )
    )
    assert(exec.calls.map(_._1).toVector == Vector("shortest-paths-d1", "shortest-paths-d2"))
    exec.calls.clear()
    val shallow = ok(p.shortestPaths(A, D, W, 1, 5))
    assert(
      shallow.distance.isEmpty && shallow.paths.items.isEmpty && !shallow.paths.truncated && shallow.maxDepth == 1
    )
    assert(exec.calls.map(_._1).toVector == Vector("shortest-paths-d1"))
    exec.calls.clear()
    assert(
      p.shortestPaths(A, D, W, settings.maxPathDepth + 1, 5)
        .left
        .exists(_.isInstanceOf[InvalidParameters])
    )
    assert(p.shortestPaths(A, D, W, 0, 5).left.exists(_.isInstanceOf[InvalidParameters]))
    assert(p.shortestPaths(A, A, W, 2, 5).left.exists(_.isInstanceOf[InvalidParameters]))
    assert(exec.calls.isEmpty)
    assert(ok(p.shortestPaths(A, D, "2001-2002", 3, 5)).distance.isEmpty)
  }

  test("several shortest paths are ordered and truncated exactly") {
    val (p, _) = port(diamond)
    val one = ok(p.shortestPaths(A, D, W, 2, 1))
    assert(one.paths.items.map(_.researcherIds) == Vector(Vector(A, B, D)) && one.paths.truncated)
    val both = ok(p.shortestPaths(A, D, W, 2, 2))
    assert(
      both.paths.items.map(_.researcherIds) == Vector(
        Vector(A, B, D),
        Vector(A, C, D)
      ) && !both.paths.truncated
    )
  }

  test("a window outside neptune.windows is WindowNotLoaded") {
    val (p, exec) = port()
    assert(
      p.coauthorsOf(A, "1990-1999", 2) == Left(
        WindowNotLoaded("1990-1999", settings.windows.sorted, "neptune")
      )
    )
    assert(exec.calls.isEmpty)
  }

  test("an edge that does not match core IDs, its window, or the serving run refuses the read") {
    def swapEvidence(o: ujson.Obj): ujson.Obj = {
      val e = o("edge").obj.clone()
      e("coauthorEdgeId") = coauthorEdgeId(A, D, W)
      ujson.Obj.from(o.value.toSeq :+ ("edge" -> ujson.Obj.from(e)))
    }
    assert(
      port(tamper = swapEvidence)._1.coauthorsOf(A, W, 5).left.exists(_.isInstanceOf[Malformed])
    )
    val other = GraphFixtures.Windows.flatMap(w =>
      pairsIn(w).map { case ((a, b), ws) => edge(a, b, w, ws, SparkRunFixture.UpstreamRunId) }
    )
    val r = port(other)._1.shortestPaths(A, D, W, 3, 5)
    assert(r.left.exists(x => x.isInstanceOf[Malformed] && x.message.contains("serving run")), r)
  }

  test("a slow graph read is a Timeout naming the template in flight") {
    val (p, _) = port(delay = 400, timeout = 50)
    val r = p.shortestPaths(A, D, W, 3, 5)
    assert(r == Left(Timeout("shortestPaths/shortest-paths-d1", 50)), r)
  }

  test("bounds that do not fit the graph allowlist are refused at construction") {
    val exec = new FakeCollaborationGraph(templates, graphEdges, names)
    val reader = new AllowlistedGraphReader(exec, templates)
    val d = new ReadDeadline(100, 1, 1)
    assert(
      NeptuneCollaborationReads(
        reader,
        settings,
        Run,
        limits.copy(maxResultLimit = settings.maxResultLimit + 1),
        d
      ).isLeft
    )
    assert(
      NeptuneCollaborationReads(
        reader,
        settings,
        Run,
        limits.copy(maxPathDepth = settings.maxPathDepth + 1),
        d
      ).isLeft
    )
    d.close()
  }

  test("the in-memory port agrees with the adapter on coauthors, edges, and paths") {
    Vector(graphEdges, diamond).foreach { es =>
      val (p, _) = port(es)
      val mem = new InMemoryCollaborationReads(
        CollaborationSnapshot(
          settings.windows,
          Vector.empty,
          Vector.empty,
          Vector.empty,
          Vector.empty,
          Vector.empty,
          es,
          names,
          Vector.empty
        ),
        limits
      )
      for { w <- settings.windows; r <- Vector(A, B, C, D, E); n <- Vector(1, 2, 5) }
        assert(mem.coauthorsOf(r, w, n) == p.coauthorsOf(r, w, n), (r, w, n))
      for {
        w <- settings.windows; a <- Vector(A, B, C); b <- Vector(C, D, E) if a != b; d <- 1 to 3;
        n <- Vector(1, 3)
      }
        assert(mem.shortestPaths(a, b, w, d, n) == p.shortestPaths(a, b, w, d, n), (a, b, w, d, n))
      es.foreach(e => assert(mem.coauthorEdge(e.graphEdgeId) == p.coauthorEdge(e.graphEdgeId)))
    }
  }
}
