package scholarchain.storage.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{EdgeType, GraphEdgeId}
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.fakes.{RecordingExecutor, TestSupport}
import scholarchain.storage.ports.{GraphReadError, QueryParam}

/** The read-only graph port: allowlisted templates, parameters only, configured bounds. */
class ReadTemplatesSpec extends AnyFunSuite {
  private val settings = TestSupport.settings().neptune
  private val templates = ReadTemplates.fromSettings(settings).fold(e => fail(e.mkString), identity)
  private val edgeId =
    GraphEdgeId
      .of(EdgeType.CoauthoredWith, A, B, CoauthorPolicy, coauthorEdgeId(A, B, "2001-2002"))
      .toOption
      .get

  private def T(s: String) = QueryParam.Text(s)
  private def N(n: Long) = QueryParam.Integer(n)

  private val validCalls: Map[String, Map[String, QueryParam]] = Map(
    "researcher" -> Map("researcherId" -> T(A)),
    "coauthors" -> Map("researcherId" -> T(A), "window" -> T("2001-2002"), "limit" -> N(10)),
    "coauthor-edge-evidence" -> Map("edgeId" -> T(edgeId)),
    "works-of-researcher" -> Map("researcherId" -> T(A), "limit" -> N(5)),
    "shared-works" -> Map("researcherA" -> T(A), "researcherB" -> T(B), "limit" -> N(5)),
    "collaboration-paths" -> Map(
      "fromResearcherId" -> T(A),
      "toResearcherId" -> T(D),
      "window" -> T("2001-2004"),
      "limit" -> N(3)
    ),
    ReadTemplates.CandidatesByName -> Map("nameKey" -> T("jie liu"), "fetchLimit" -> N(6)),
    CollaborationTemplates.CoauthorsOf -> Map(
      "researcherId" -> T(A),
      "window" -> T("2001-2002"),
      "fetchLimit" -> N(11)
    ),
    CollaborationTemplates.CoauthorEdge -> Map("edgeId" -> T(edgeId)),
    CollaborationTemplates.CoauthorsAfter -> Map(
      "researcherId" -> T(A),
      "window" -> T("2001-2002"),
      "afterCount" -> N(2),
      "afterId" -> T(B),
      "fetchLimit" -> N(11)
    ),
    CollaborationTemplates.ResearcherNode -> Map("researcherId" -> T(A)),
    CollaborationTemplates.WorkNode -> Map("workId" -> T(W1))
  ) ++ (1 to settings.maxPathDepth).map(d =>
    CollaborationTemplates.shortestPaths(d) -> Map[String, QueryParam](
      "fromResearcherId" -> T(A),
      "toResearcherId" -> T(D),
      "window" -> T("2001-2004"),
      "fetchLimit" -> N(4)
    )
  )

  test("every allowlisted template is read-only and every one has a tested call") {
    assert(templates.all.keySet == validCalls.keySet)
    templates.all.values.foreach(t => assert(CypherGuard.readOnly(t.text) == Right(()), t.id))
  }

  test("the guard refuses every mutating, procedure, or multi-statement text") {
    val mutating = Vector(
      "CREATE (n:RESEARCHER {name: $name})",
      "MATCH (n) WHERE id(n) = $id SET n.name = $name",
      "MATCH (n) WHERE id(n) = $id DELETE n",
      "MATCH (n) WHERE id(n) = $id DETACH DELETE n",
      "MATCH (n) WHERE id(n) = $id REMOVE n.name",
      "MERGE (n:RESEARCHER {name: $name}) RETURN n",
      "match (n) merge (m) return m",
      "MATCH (a), (b) WITH a, b CREATE (a)-[:COAUTHORED_WITH]->(b)",
      "LOAD CSV FROM $url AS row RETURN row",
      "CALL db.labels() YIELD label RETURN label",
      "MATCH (n) CALL { WITH n SET n.x = 1 } RETURN n",
      "MATCH (n) FOREACH (x IN [1] | SET n.x = x)",
      "DROP INDEX x",
      "USING PERIODIC COMMIT LOAD CSV FROM $u AS r RETURN r",
      "MATCH (n) RETURN n; MATCH (m) DETACH DELETE m",
      "MATCH (n) RETURN n;",
      "UNWIND $rows AS r MERGE (n {id: r})",
      "RETURN 1 /* unterminated",
      "MATCH (n) WHERE n.name = 'open RETURN n",
      ""
    )
    mutating.foreach(q => assert(CypherGuard.readOnly(q).isLeft, q))
  }

  test("keywords inside string literals or comments do not hide or fake a clause") {
    assert(CypherGuard.readOnly("MATCH (n) WHERE n.name = 'CREATE' RETURN n").isRight)
    assert(CypherGuard.readOnly("MATCH (n) // DELETE\nRETURN n").isRight)
    assert(CypherGuard.readOnly("MATCH (n) WHERE n.name = 'x' SET n.y = 1").isLeft)
    assert(CypherGuard.readOnly("MATCH (n) WHERE n.name = \"it\\\"s\" DELETE n").isLeft)
  }

  test("an allowlist containing a mutating template cannot be built") {
    val bad = ReadTemplates.templates(3) :+
      ReadTemplate("wipe", "MATCH (n) WHERE id(n) = $id DETACH DELETE n", Map.empty)
    val r = ReadTemplates.build(bad, 10)
    assert(r.left.exists(_.exists(_.startsWith("wipe: mutating"))), r)
    val unused = ReadTemplates.build(
      Vector(ReadTemplate("x", "MATCH (n) RETURN n", Map("id" -> ParamKind.Limit))),
      10
    )
    assert(unused.left.exists(_.exists(_.contains("parameter id is not used"))))
  }

  test("the reader refuses unknown templates without reaching the store") {
    val ex = new RecordingExecutor()
    val reader = new AllowlistedGraphReader(ex, templates)
    val r = reader.read("MATCH (n) DETACH DELETE n", Map.empty)
    assert(r.left.exists(_.isInstanceOf[GraphReadError.UnknownTemplate]))
    assert(reader.read("delete-everything", Map.empty).isLeft)
    assert(ex.calls.isEmpty)
  }

  test("values travel only as parameters: the text sent is exactly the allowlisted text") {
    val ex = new RecordingExecutor(ujson.Arr(ujson.Obj("x" -> 1)))
    val reader = new AllowlistedGraphReader(ex, templates)
    validCalls.toVector.sortBy(_._1).foreach { case (id, params) =>
      assert(reader.read(id, params).isRight, id)
      val (text, sent) = ex.calls.last
      assert(text == templates.all(id).text, id)
      params.foreach {
        case (k, QueryParam.Text(v)) =>
          assert(sent(k) == ujson.Str(v)); assert(!text.contains(v), s"$id interpolated $k")
        case (k, QueryParam.Integer(n)) => assert(sent(k) == ujson.Num(n.toDouble))
      }
      assert(sent.value.keySet == params.keySet)
    }
  }

  test("hostile, mistyped, missing, extra, or out-of-bound parameters are refused") {
    val ex = new RecordingExecutor()
    val reader = new AllowlistedGraphReader(ex, templates)
    val base = validCalls("coauthors")
    val refused = Vector(
      base.updated("researcherId", T("x' }) DETACH DELETE n //")),
      base.updated("researcherId", T(W1)),
      base.updated("window", T("2004-2001")),
      base.updated("window", T("2001 - 2002")),
      base.updated("limit", N(0)),
      base.updated("limit", N(settings.maxResultLimit.toLong + 1)),
      base.updated("limit", T("10")),
      base - "window",
      base + ("extra" -> T("1"))
    )
    refused.foreach { p =>
      val r = reader.read("coauthors", p)
      assert(r.left.exists(_.isInstanceOf[GraphReadError.InvalidParameters]), p)
    }
    assert(ex.calls.isEmpty)
  }

  test("the path depth comes from configuration, and results above the limit are refused") {
    val text = templates.all("collaboration-paths").text
    assert(text.contains(s"*1..${settings.maxPathDepth}]"))
    val two = ReadTemplates
      .fromSettings(
        TestSupport.settings("scholarchain.storage-loader.neptune.max-path-depth = 2").neptune
      )
      .toOption
      .get
    assert(two.all("collaboration-paths").text.contains("*1..2]"))
    val ex = new RecordingExecutor(ujson.Arr(ujson.Obj("a" -> 1), ujson.Obj("a" -> 2)))
    val reader = new AllowlistedGraphReader(ex, templates)
    val r = reader.read("works-of-researcher", Map("researcherId" -> T(A), "limit" -> N(1)))
    assert(r.left.exists(_.message.contains("exceed the requested limit 1")), r)
  }
}
