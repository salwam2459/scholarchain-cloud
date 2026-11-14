package scholarchain.services.api

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.EdgeType
import scholarchain.services.api.ApiTestSupport.*
import scholarchain.services.api.GraphFixtures.*
import scholarchain.services.api.graph.NeighborCursor
import scholarchain.storage.ports.{CollaborationReadError, StorageError}

/** Feature tests of the Graph exploration API over storage's in-memory exploration port. */
class GraphApiSpec extends AnyFunSuite {

  private def error(r: http.ApiResponse, status: Int, code: String): ErrorBody = {
    assert(r.status == status, r.body)
    val e = upickle.default.read[ErrorEnvelope](r.body).error
    assert(e.code == code && e.status == status)
    assert(r.header("X-Trace-Id").contains(e.traceId))
    e
  }

  private def neighbors(api: TestApi, node: String, query: String): NeighborsResponse = {
    val r = api.get(s"/v1/graph/nodes/$node/neighbors${if (query.isEmpty) "" else "?" + query}")
    assert(r.status == 200, r.body)
    upickle.default.read[NeighborsResponse](r.body)
  }

  private def ordered(items: Vector[NeighborView]): Boolean =
    items
      .map(i => (i.depth, -i.pathEdges.last.jointPublicationCount, i.neighborId))
      .sliding(2)
      .forall {
        case Vector(a, b) => Ordering[(Int, Long, String)].lt(a, b)
        case _            => true
      }

  // ---- nodes

  test("a researcher node is returned with its name, identity, load source, and neighbors link") {
    withApi() { api =>
      val r = api.get(s"/v1/graph/nodes/$Hub")
      assert(r.status == 200, r.body)
      val n = upickle.default.read[GraphNodeResponse](r.body)
      assert(n.schemaVersion == GraphSchemas.GraphNode)
      assert(n.nodeId == Hub && n.nodeType == "RESEARCHER" && n.name == "Name HUB")
      val id = n.identity.get
      assert(id.researcherId == Hub && id.resolutionStatus == "MERGED" && id.mentionCount == 3L)
      assert(
        id.reasonCodes == Vector("NO_MATCH_CANDIDATE") && id.provenance == HubIdentity.provenance
      )
      assert(n.source == GraphSourceView(ServingRun, Snapshot))
      assert(n.links == NodeLinks(s"/v1/graph/nodes/$Hub", Some(s"/v1/graph/nodes/$Hub/neighbors")))
      // the port gets the time left of the 3000 ms request deadline
      assert(api.graph.nodeCalls.last._1 == Hub)
      assert(api.graph.nodeCalls.last._2.exists(t => t > 2000L && t <= 3000L))
    }
  }

  test("a work node has its title and no neighbors link (no allowlisted edge type joins it)") {
    withApi() { api =>
      val n = upickle.default.read[GraphNodeResponse](api.get(s"/v1/graph/nodes/$Work").body)
      assert(n.nodeType == "WORK" && n.name == "A stored work title" && n.identity.isEmpty)
      assert(n.links.neighbors.isEmpty)
      error(api.get(s"/v1/graph/nodes/$Work/neighbors"), 422, "UNSUPPORTED_NODE_TYPE")
    }
  }

  test(
    "an unknown node is 404; a malformed ID is 404 and a community ID is 422, both without a read"
  ) {
    withApi() { api =>
      error(api.get(s"/v1/graph/nodes/${rid("ghost")}"), 404, "NODE_NOT_FOUND")
      error(api.get(s"/v1/graph/nodes/${rid("ghost")}/neighbors"), 404, "NODE_NOT_FOUND")
      val calls = api.graph.nodeCalls.size
      error(api.get("/v1/graph/nodes/not-an-id"), 404, "NODE_NOT_FOUND")
      error(api.get(s"/v1/graph/nodes/$Community"), 422, "UNSUPPORTED_NODE_TYPE")
      error(api.get(s"/v1/graph/nodes/$Community/neighbors"), 422, "UNSUPPORTED_NODE_TYPE")
      assert(api.graph.nodeCalls.size == calls && api.graph.requests.size == 1)
      error(api.get(s"/v1/graph/nodes/$Hub?timeoutMillis=3001"), 422, "UNSUPPORTED_CONSTRAINT")
      error(api.get(s"/v1/graph/nodes/$Hub?depth=1"), 400, "INVALID_REQUEST")
    }
  }

  test("the graph routes need the API key") {
    withApi() { api =>
      error(api.get(s"/v1/graph/nodes/$Hub", auth = false), 401, "UNAUTHORIZED")
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors", auth = false), 401, "UNAUTHORIZED")
      assert(api.graph.nodeCalls.isEmpty && api.graph.requests.isEmpty)
    }
  }

  // ---- neighbors and bounds

  test("depth-1 neighbors use the configured defaults, in the port order, with witness edges") {
    withApi() { api =>
      val page = neighbors(api, Hub, "")
      assert(page.schemaVersion == GraphSchemas.Neighbors)
      assert(page.window == Window && page.depth == 1 && page.limit == 20)
      assert(page.edgeTypes == Vector("COAUTHORED_WITH"))
      assert(page.items.map(_.neighborId).toSet == Set("a1", "a2", "a3", "a4", "a5").map(rid))
      assert(page.items.forall(_.depth == 1) && ordered(page.items))
      assert(page.items.head.neighborId == rid("a1") && page.items.head.name.contains("Name A1"))
      assert(page.items.head.pathEdges.size == 1)
      val e = page.items.head.pathEdges.head
      assert(page.items.head.pathNodeIds == Vector(Hub, rid("a1")))
      assert(e.jointPublicationCount == 5L && e.edgeType == "COAUTHORED_WITH" && e.window == Window)
      assert(e.provenance.runId == ServingRun && e.provenance.policyVersion == "coauthor-policy-v1")
      assert(!page.truncated && page.nextCursor.isEmpty && page.links.next.isEmpty)
      val req = api.graph.requests.last
      assert(
        req.maxDepth == 1 && req.limit == 20 && req.edgeTypes == Vector(EdgeType.CoauthoredWith)
      )
      assert(req.timeoutMillis.exists(t => t > 2000L && t <= 3000L) && req.startAfter.isEmpty)
      assert(neighbors(api, Lonely, "").items.isEmpty)
    }
  }

  test(
    "depth is bounded: depth 2 adds second-degree neighbors; above max-depth is 422 without a read"
  ) {
    withApi() { api =>
      val page = neighbors(api, Hub, "depth=2")
      val x1 = page.items.find(_.neighborId == rid("x1")).get
      assert(x1.depth == 2 && x1.pathNodeIds == Vector(Hub, rid("a1"), rid("x1")))
      assert(!page.items.exists(_.neighborId == rid("y1")), "y1 is at depth 3")
      assert(ordered(page.items))
      val reads = api.graph.requests.size
      val e =
        error(api.get(s"/v1/graph/nodes/$Hub/neighbors?depth=3"), 422, "UNSUPPORTED_CONSTRAINT")
      assert(e.details == Vector(ErrorDetail("query.depth", "must be in 1..2")))
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors?depth=0"), 422, "UNSUPPORTED_CONSTRAINT")
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors?depth=two"), 400, "INVALID_REQUEST")
      assert(api.graph.requests.size == reads, "refused before any read; never clamped")
    }
  }

  test("edge types are bounded by the allowlist") {
    withApi() { api =>
      assert(neighbors(api, Hub, "edgeTypes=COAUTHORED_WITH").items.size == 5)
      val reads = api.graph.requests.size
      val e = error(
        api.get(s"/v1/graph/nodes/$Hub/neighbors?edgeTypes=AUTHORED"),
        422,
        "UNSUPPORTED_CONSTRAINT"
      )
      assert(
        e.details.head.field == "query.edgeTypes" && e.details.head.issue
          .contains("COAUTHORED_WITH")
      )
      error(
        api.get(s"/v1/graph/nodes/$Hub/neighbors?edgeTypes=KNOWS"),
        422,
        "UNSUPPORTED_CONSTRAINT"
      )
      error(
        api.get(s"/v1/graph/nodes/$Hub/neighbors?edgeTypes=COAUTHORED_WITH,COAUTHORED_WITH"),
        400,
        "INVALID_REQUEST"
      )
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors?edgeTypes="), 400, "INVALID_REQUEST")
      assert(api.graph.requests.size == reads)
    }
  }

  test("the page size and the deadline are bounded; a lower deadline is passed to the port") {
    withApi() { api =>
      val reads = api.graph.requests.size
      for (q <- Vector("limit=51", "limit=0", "timeoutMillis=3001", "timeoutMillis=0"))
        error(api.get(s"/v1/graph/nodes/$Hub/neighbors?$q"), 422, "UNSUPPORTED_CONSTRAINT")
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors?limit=1&limit=2"), 400, "INVALID_REQUEST")
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors?sort=name"), 400, "INVALID_REQUEST")
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors?window=2020"), 400, "INVALID_REQUEST")
      assert(api.graph.requests.size == reads)
      neighbors(api, Hub, "timeoutMillis=500&limit=50")
      assert(api.graph.requests.last.timeoutMillis.exists(t => t > 300L && t <= 500L))
      assert(api.graph.requests.last.limit == 50)
    }
  }

  test("a window that is not loaded is 422 from the port's refusal") {
    withApi() { api =>
      val e = error(
        api.get(s"/v1/graph/nodes/$Hub/neighbors?window=2010-2019"),
        422,
        "UNSUPPORTED_CONSTRAINT"
      )
      assert(
        e.details == Vector(
          ErrorDetail("query.window", "window 2010-2019 is not loaded (loaded: 2020-2026)")
        )
      )
    }
  }

  // ---- pagination

  test("pages follow the cursor across three pages with no duplicates and no gaps") {
    withApi() { api =>
      val all = neighbors(api, Hub, "depth=2&limit=50").items.map(_.neighborId)
      assert(all.size == 6)
      var page = neighbors(api, Hub, "depth=2&limit=2")
      val seen = Vector.newBuilder[String]
      seen ++= page.items.map(_.neighborId)
      var pages = 1
      while (page.truncated) {
        val next = page.links.next.get
        assert(next.contains(QueryParamsEncoded(page.nextCursor.get)))
        val r = api.get(next)
        assert(r.status == 200, r.body)
        page = upickle.default.read[NeighborsResponse](r.body)
        seen ++= page.items.map(_.neighborId)
        pages += 1
      }
      val got = seen.result()
      assert(pages == 3)
      assert(got == all, "concatenated pages equal the single page, in order")
      assert(got.distinct.size == got.size)
      assert(page.nextCursor.isEmpty && page.links.next.isEmpty)
      assert(api.graph.requests.count(_.startAfter.isDefined) == 2)
    }
  }

  private def QueryParamsEncoded(c: String): String = http.QueryParams.encode(c)

  test("a bad cursor is 400 INVALID_CURSOR; a cursor for other parameters is refused too") {
    withApi() { api =>
      val first = neighbors(api, Hub, "depth=2&limit=2")
      val c = http.QueryParams.encode(first.nextCursor.get)
      val reads = api.graph.requests.size
      for (
        q <- Vector(
          "depth=2&limit=2&cursor=not-a-cursor",
          s"depth=1&limit=2&cursor=$c", // other depth
          s"depth=2&limit=3&cursor=$c", // other page size
          s"depth=2&limit=2&window=2010-2019&cursor=$c", // other window
          s"depth=2&limit=2&cursor=${"A" * 2049}"
        )
      ) error(api.get(s"/v1/graph/nodes/$Hub/neighbors?$q"), 400, "INVALID_CURSOR")
      error(
        api.get(s"/v1/graph/nodes/${rid("a1")}/neighbors?depth=2&limit=2&cursor=$c"),
        400,
        "INVALID_CURSOR"
      )
      assert(api.graph.requests.size == reads, "refused before any read")

      // a hand-made cursor with the right binding but a forged storage position: storage refuses it
      val q = graph.NeighborQuery(Hub, Window, Vector(EdgeType.CoauthoredWith), 2, 2, None, None)
      val forged = http.QueryParams.encode(NeighborCursor.encode(q.binding, "Zm9yZ2Vk"))
      error(
        api.get(s"/v1/graph/nodes/$Hub/neighbors?depth=2&limit=2&cursor=$forged"),
        400,
        "INVALID_CURSOR"
      )

      // the bounds are re-checked on a cursor page before the cursor is read
      error(
        api.get(s"/v1/graph/nodes/$Hub/neighbors?depth=3&limit=2&cursor=$c"),
        422,
        "UNSUPPORTED_CONSTRAINT"
      )
    }
  }

  // ---- downstream failures

  test("graph timeouts are 504, store failures 503 or 502, and neither leaks store messages") {
    withApi() { api =>
      api.graph.failWith = Some(CollaborationReadError.Timeout("neighbors", 3000L))
      val t = api.get(s"/v1/graph/nodes/$Hub/neighbors")
      error(t, 504, "TIMEOUT")
      assert(t.body.contains("graph-exploration"))
      error(api.get(s"/v1/graph/nodes/$Hub"), 504, "TIMEOUT")
      api.graph.failWith = Some(
        CollaborationReadError.Store(StorageError.Transient("Neptune", "endpoint example.internal"))
      )
      val u = api.get(s"/v1/graph/nodes/$Hub/neighbors")
      error(u, 503, "DOWNSTREAM_UNAVAILABLE")
      assert(!u.body.contains("example.internal"))
      api.graph.failWith =
        Some(CollaborationReadError.Malformed("neighbors", "row 3 does not decode"))
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors"), 502, "DOWNSTREAM_FAILURE")
      api.graph.failWith = Some(CollaborationReadError.ScanBoundExceeded("neighbors", 40L, 20))
      error(api.get(s"/v1/graph/nodes/$Hub/neighbors?depth=2"), 422, "NEIGHBORHOOD_TOO_LARGE")
      api.graph.failWith = None
      api.graph.throwIt = true
      val x = api.get(s"/v1/graph/nodes/$Hub/neighbors")
      error(x, 502, "DOWNSTREAM_FAILURE")
      assert(!x.body.contains("example.internal") && !x.body.contains("IllegalStateException"))
    }
  }

  // ---- startup cross-check

  test("graph settings that do not fit the port refuse the start") {
    val (s, _) = loadSettings(
      """scholarchain.api.graph.max-depth = 4
        |scholarchain.api.graph.max-limit = 60
        |scholarchain.api.graph.max-timeout-millis = 6000
        |scholarchain.api.graph.max-cursor-chars = 100
        |""".stripMargin
    )
    val p = GraphApiSettings.problems(s.graph, Vector(EdgeType.CoauthoredWith), PortLimits)
    assert(p.exists(_.contains("max-depth 4 is above the graph port's max-depth 3")))
    assert(p.exists(_.contains("max-limit 60 is above the graph port's max-result-limit 50")))
    assert(
      p.exists(_.contains("max-timeout-millis 6000 is above the graph port's timeout-ms 5000"))
    )
    assert(p.exists(_.contains("max-cursor-chars 100 cannot hold")))
    val (a, _) =
      loadSettings("""scholarchain.api.graph.edge-types = ["COAUTHORED_WITH", "AUTHORED"]""")
    assert(
      GraphApiSettings.problems(a.graph, Vector(EdgeType.CoauthoredWith), PortLimits) ==
        Vector(
          "scholarchain.api.graph.edge-types: AUTHORED is not supported by the graph port (COAUTHORED_WITH)"
        )
    )
    val (ok, _) = loadSettings()
    assert(GraphApiSettings.problems(ok.graph, Vector(EdgeType.CoauthoredWith), PortLimits).isEmpty)
    val unknown = ApiSettings
      .fromConfig(
        com.typesafe.config.ConfigFactory
          .parseString(configText("""scholarchain.api.graph.edge-types = ["KNOWS"]"""))
          .resolve(),
        Map(KeyEnvVar -> TestKey)
      )
      .swap
      .toOption
      .get
    assert(
      unknown.exists(
        _.startsWith("scholarchain.api.graph.edge-types: an entry is not an edge type")
      )
    )
    assert(!unknown.mkString.contains("KNOWS"), "the configured value is not echoed")
  }

  test("the application is not built on a graph port whose bounds are below the API's") {
    val (s, key) = loadSettings()
    val small = GraphFixtures.exploration(PortLimits.copy(maxDepth = 1, maxResultLimit = 10))
    val built = ApiApplication.build(
      s,
      key,
      ApiPorts(
        new FakeWorkflow(null),
        (_, _) => Right(None),
        (_, _) => Right(None),
        _ => Right(None),
        small,
        _ => Right(None)
      ),
      new SequentialIds,
      java.time.Clock.systemUTC(),
      () => System.nanoTime()
    )
    assert(built.isLeft)
    assert(built.swap.toOption.get.size == 2)
  }
}
