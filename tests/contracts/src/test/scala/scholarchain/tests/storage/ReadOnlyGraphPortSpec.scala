package scholarchain.tests.storage

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.storage.graph.*
import scholarchain.storage.ports.*
import scholarchain.tests.storage.StorageKit.*

/**
 * Category 5b, the read-only graph port (Phase 7 Neptune adapter: "Use idempotent identifiers and
 * parameterized openCypher queries. Give runtime services read-only graph credentials").
 *
 * Requirements covered:
 *   - R-RO-GUARD: `CypherGuard.readOnly` refuses every mutating or procedure clause, in any case,
 *     hidden behind comments, glued to punctuation, after string literals that try to close early,
 *     and chained with `;`. Its own contract: "a false refusal of a read is acceptable; a false
 *     acceptance is not".
 *   - R-RO-PORT: runtime code can run only allowlisted template IDs; parameter values never reach
 *     the query text; malformed, missing, extra, or out-of-bound parameters are refused before the
 *     executor is called; a result larger than the requested limit is refused.
 */
class ReadOnlyGraphPortSpec extends AnyFunSuite {

  private def refused(q: String): Boolean = CypherGuard.readOnly(q).isLeft

  test("R-RO-GUARD: plain write and procedure clauses are refused") {
    Vector(
      "CREATE (n:RESEARCHER {name: 'x'})",
      "MATCH (n) CREATE (m) RETURN m",
      "MATCH (n) SET n.name = 'x'",
      "MATCH (n) SET n += {a: 1}",
      "MATCH (n) DELETE n",
      "MATCH (n) DETACH DELETE n",
      "MATCH (n) REMOVE n.name",
      "MERGE (n:RESEARCHER {id: 1})",
      "MATCH (n) MERGE (n)-[:COAUTHORED_WITH]->(m)",
      "CALL db.labels()",
      "MATCH (n) CALL { CREATE (m) } RETURN n",
      "UNWIND [1, 2] AS x CREATE (n {v: x})",
      "MATCH (n) FOREACH (x IN [1] | CREATE (m))",
      "LOAD CSV FROM 'https://example.invalid/x.csv' AS row CREATE (n)",
      "USING PERIODIC COMMIT 500 LOAD CSV FROM 'x' AS r CREATE (n)",
      "MATCH (n) WITH n CALL neptune.algo.x(n) YIELD v RETURN v",
      "MATCH (n) RETURN n UNION CREATE (m) RETURN m"
    ).foreach(q => assert(refused(q), q))
  }

  test("R-RO-GUARD: case games do not hide a write keyword") {
    Vector(
      "match (n) create (m)",
      "MaTcH (n) SeT n.x = 1",
      "match (n) dEtAcH dElEtE n",
      "Match (n) ReMoVe n.x",
      "match (n) mErGe (m)",
      "match (n) cAlL db.labels()"
    ).foreach(q => assert(refused(q), q))
  }

  test("R-RO-GUARD: a write glued to punctuation or whitespace variants is refused") {
    Vector(
      "MATCH (n)CREATE(m)",
      "MATCH (n)\nCREATE (m)",
      "MATCH (n)\tSET\tn.x=1",
      "MATCH (n) SET n.x = 1",
      "MATCH (n),(m) WITH n,m SET n.x=m.x",
      "MATCH (n) WHERE n.x=1 DELETE(n)"
    ).foreach(q => assert(refused(q), q))
  }

  test("R-RO-GUARD: comments do not hide a write and cannot open a hidden region") {
    Vector(
      "MATCH (n) /* harmless */ CREATE (m)",
      "MATCH (n) // comment\nCREATE (m)",
      "MATCH (n) /* a /* b */ CREATE (m) */ RETURN n",
      "/* RETURN */ CREATE (n)",
      "MATCH (n) RETURN n /* unterminated CREATE (m)",
      "MATCH (n) RETURN n //\nDETACH DELETE n"
    ).foreach(q => assert(refused(q), q))
  }

  test("R-RO-GUARD: a line comment ended by a bare carriage return does not hide a write") {
    // In the Cypher grammar a single-line comment ends at CR or LF (~[\r\n]); after a bare CR the
    // rest of the line is code to the database, so the guard must not treat it as comment.
    val q = "MATCH (n) RETURN n // trailing note\rCREATE (m:RESEARCHER {name: 'x'})"
    assert(refused(q), "guard accepted a CREATE that follows a CR-terminated line comment")
  }

  test("R-RO-GUARD: string-literal tricks cannot smuggle a write outside a literal") {
    Vector(
      "MATCH (n) WHERE n.name = 'a' CREATE (m) RETURN n",
      "MATCH (n) WHERE n.name = 'it\\'s' CREATE (m) RETURN n",
      "MATCH (n) WHERE n.name = 'ends with backslash\\\\' CREATE (m) RETURN n",
      "MATCH (n) WHERE n.name = \"x\" SET n.y = 1",
      "MATCH (n) WHERE n.name = \"say \\\"hi\\\"\" DELETE n",
      "MATCH (n:`RESEARCHER`) SET n.x = 1",
      "MATCH (n) WHERE n.name = 'unterminated CREATE (m)",
      "MATCH (n) WHERE n.name = `unterminated SET n.x=1"
    ).foreach(q => assert(refused(q), q))
  }

  test("R-RO-GUARD: chaining with ';' is refused, even when every statement reads") {
    Vector(
      "MATCH (n) RETURN n; MATCH (m) DELETE m",
      "MATCH (n) RETURN n;",
      "MATCH (n) RETURN n ;MATCH (m) RETURN m",
      "MATCH (n) RETURN n /* x */ ; CREATE (m)"
    ).foreach(q => assert(refused(q), q))
  }

  test("R-RO-GUARD: reads with keywords inside literals, names, and comments are accepted") {
    Vector(
      "MATCH (n) WHERE n.name = 'CREATE; DELETE' RETURN n",
      "MATCH (n:`SET`) RETURN n",
      "MATCH (n) RETURN n // CREATE later",
      "MATCH (n) /* DETACH DELETE */ RETURN n",
      "  optional match (n) return n",
      "WITH 1 AS x RETURN x",
      "MATCH (n) WHERE n.name = 'a;b' RETURN n.settings AS createdBy"
    ).foreach(q => assert(CypherGuard.readOnly(q) == Right(()), q))
    assert(
      refused("") && refused("   ") && refused("n.x = 1"),
      "empty text or text not starting a read"
    )
  }

  test("R-RO-GUARD: an allowlist containing a mutating template cannot be built") {
    val bad = ReadTemplate(
      "evil",
      "MATCH (n) WHERE id(n) = $id DETACH DELETE n",
      Map("id" -> ParamKind.Window)
    )
    assert(ReadTemplates.build(ReadTemplates.templates(3) :+ bad, 10).isLeft)
    val unused = ReadTemplate("unused", "MATCH (n) RETURN n", Map("id" -> ParamKind.Window))
    assert(ReadTemplates.build(Vector(unused), 10).isLeft)
    assert(ReadTemplates.fromSettings(Settings.neptune).isRight)
    ReadTemplates
      .templates(Settings.neptune.maxPathDepth)
      .foreach(t => assert(CypherGuard.readOnly(t.text) == Right(()), t.id))
  }

  // ------------------------------------------------------------------ the port

  private def reader(): (AllowlistedGraphReader, RecordingCypherExecutor, ReadTemplates) = {
    val exec = new RecordingCypherExecutor
    val ts = ReadTemplates.fromSettings(Settings.neptune).fold(e => fail(e.mkString), identity)
    (new AllowlistedGraphReader(exec, ts), exec, ts)
  }

  private val coauthors = Map[String, QueryParam](
    "researcherId" -> QueryParam.Text(r(0)),
    "window" -> QueryParam.Text(Window),
    "limit" -> QueryParam.Integer(5)
  )

  test("R-RO-PORT: an allowlisted read sends the fixed text and values only as parameters") {
    val (port, exec, ts) = reader()
    exec.result = ujson.Obj("results" -> ujson.Arr(ujson.Obj("coauthorId" -> r(1))))
    assert(port.read("coauthors", coauthors) == Right(Vector(ujson.Obj("coauthorId" -> r(1)))))
    val (sent, params) = exec.executed.head
    assert(sent == ts.all("coauthors").text)
    assert(!sent.contains(r(0)))
    assert(
      params("researcherId").str == r(0) && params("window").str == Window && params(
        "limit"
      ).num == 5
    )
  }

  test("R-RO-PORT: unknown or look-alike template IDs are refused without calling the store") {
    val (port, exec, _) = reader()
    Vector("Coauthors", " coauthors", "coauthors;", "MATCH (n) DELETE n", "", "researcher\u0000")
      .foreach { id =>
        assert(
          port.read(id, coauthors).left.exists(_.isInstanceOf[GraphReadError.UnknownTemplate]),
          id
        )
      }
    assert(exec.executed.isEmpty)
  }

  test("R-RO-PORT: injection through a parameter value is refused before the store is called") {
    val (port, exec, _) = reader()
    val payloads = Vector(
      s"${r(0)}' }) DETACH DELETE n //",
      s"${r(0)}\nCREATE (m)",
      "researcher-identity:v1:" + "0" * 63 + "g",
      ""
    )
    payloads.foreach { p =>
      val res = port.read("coauthors", coauthors + ("researcherId" -> QueryParam.Text(p)))
      assert(res.left.exists(_.isInstanceOf[GraphReadError.InvalidParameters]), p)
    }
    val badWindow =
      port.read("coauthors", coauthors + ("window" -> QueryParam.Text("2001-2002' OR 1=1")))
    assert(badWindow.left.exists(_.isInstanceOf[GraphReadError.InvalidParameters]))
    assert(exec.executed.isEmpty)
  }

  test("R-RO-PORT: limits outside [1, max-result-limit] and wrong parameter sets are refused") {
    val (port, exec, _) = reader()
    val max = Settings.neptune.maxResultLimit.toLong
    Vector(0L, -1L, max + 1, Long.MaxValue).foreach { n =>
      assert(port.read("coauthors", coauthors + ("limit" -> QueryParam.Integer(n))).isLeft, n)
    }
    assert(port.read("coauthors", coauthors - "window").isLeft)
    assert(port.read("coauthors", coauthors + ("depth" -> QueryParam.Integer(9))).isLeft)
    assert(port.read("coauthors", coauthors + ("limit" -> QueryParam.Text("5"))).isLeft)
    assert(port.read("coauthor-edge-evidence", Map("edgeId" -> QueryParam.Text(r(0)))).isLeft)
    assert(exec.executed.isEmpty)
    assert(port.read("coauthors", coauthors + ("limit" -> QueryParam.Integer(max))).isRight)
  }

  test("R-RO-PORT: a result with more rows than the limit, or not a row list, is refused") {
    val (port, exec, _) = reader()
    exec.result = ujson.Obj("results" -> ujson.Arr.from((0 until 6).map(i => ujson.Obj("i" -> i))))
    val over = port.read("coauthors", coauthors)
    assert(over.left.exists(_.isInstanceOf[GraphReadError.Store]), over)
    exec.result = ujson.Obj("results" -> ujson.Arr(ujson.Str("not a row")))
    assert(port.read("coauthors", coauthors).isLeft)
  }

  test("R-RO-PORT: the path template's depth comes from configuration, not from the caller") {
    val ts = ReadTemplates.fromSettings(Settings.neptune).fold(e => fail(e.mkString), identity)
    val t = ts.all("collaboration-paths")
    assert(t.text.contains(s"*1..${Settings.neptune.maxPathDepth}]"))
    assert(!t.parameters.contains("depth"))
  }
}
