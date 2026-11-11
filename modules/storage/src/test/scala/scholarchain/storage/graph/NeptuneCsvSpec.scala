package scholarchain.storage.graph

import java.nio.charset.StandardCharsets

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.{EdgeType, GraphEdgeId, NodeType}
import scholarchain.storage.fakes.GraphFixtures._

/** Neptune openCypher CSV writing and parsing, with real core IDs. */
class NeptuneCsvSpec extends AnyFunSuite {
  private def text(s: String) = PropertyValue.Text(s)

  private val researcherA = NodeRecord(
    A,
    NodeType.Researcher,
    Map(
      "name" -> text("Ada \"A\" Example, PhD"),
      "coreness" -> PropertyValue.Int32(2),
      "publicationCount" -> PropertyValue.Int64(12L),
      "participationCoefficient" -> PropertyValue.Float64(0.25),
      "active" -> PropertyValue.Bool(true)
    )
  )
  private val researcherB = NodeRecord(B, NodeType.Researcher, Map("name" -> text("Bo, B.")))
  private val work = NodeRecord(W1, NodeType.Work, Map("name" -> text("Graphs, \"Quoted\"")))

  private def coauthor(window: String): EdgeRecord = {
    val evidence = coauthorEdgeId(A, B, window)
    val id = GraphEdgeId.of(EdgeType.CoauthoredWith, A, B, CoauthorPolicy, evidence).toOption.get
    EdgeRecord(
      id,
      EdgeType.CoauthoredWith,
      A,
      B,
      Map(
        "policyVersion" -> text(CoauthorPolicy),
        "sourceEvidence" -> text(evidence),
        "jointPublicationCount" -> PropertyValue.Int64(2L),
        "firstCollaborationYear" -> PropertyValue.Int32(2001),
        "lastCollaborationYear" -> PropertyValue.Int32(2002),
        "window" -> text(window)
      )
    )
  }

  test("node files have the openCypher header, typed property columns, and quoted strings") {
    val files = NeptuneCsv.nodeFiles(Vector(researcherA), 10)
    assert(files.size == 1)
    val (name, file) = files.head
    assert(name.startsWith("RESEARCHER.h") && name.endsWith(".part-00000.csv"))
    val lines = new String(file.body, StandardCharsets.UTF_8).split("\n").toVector
    assert(
      lines.head ==
        ":ID,:LABEL,active:Bool,coreness:Int,name:String,participationCoefficient:Double," +
        "publicationCount:Long"
    )
    assert(lines(1) == s""""$A","RESEARCHER",true,2,"Ada ""A"" Example, PhD",0.25,12""")
  }

  test("edge files have :ID, :START_ID, :END_ID, :TYPE and the coauthor-edge properties") {
    val (_, file) = NeptuneCsv.edgeFiles(Vector(coauthor("2001-2002")), 10).head
    val lines = new String(file.body, StandardCharsets.UTF_8).split("\n").toVector
    assert(
      lines.head ==
        ":ID,:START_ID,:END_ID,:TYPE,firstCollaborationYear:Int,jointPublicationCount:Long," +
        "lastCollaborationYear:Int,policyVersion:String,sourceEvidence:String,window:String"
    )
    assert(lines(1).startsWith(s""""${coauthor(
        "2001-2002"
      ).id}","$A","$B","COAUTHORED_WITH",2001,2,2002,"""))
  }

  test("serialization round trip: parsed records equal the written records") {
    val nodes = Vector(researcherA, researcherB, work)
    val parsedNodes =
      NeptuneCsv.nodeFiles(nodes, 2).flatMap(f => NeptuneCsv.parseNodes(f._2.body).toOption.get)
    assert(parsedNodes.sortBy(_.id) == nodes.sortBy(_.id))
    val edges = Vector(coauthor("2001-2002"), coauthor("2001-2004"))
    val parsedEdges =
      NeptuneCsv.edgeFiles(edges, 1).flatMap(f => NeptuneCsv.parseEdges(f._2.body).toOption.get)
    assert(parsedEdges.sortBy(_.id) == edges.sortBy(_.id))
    assert(parsedEdges.forall(e => GraphRecords.edgeIdProblem(e).isEmpty))
  }

  test("files are deterministic, grouped by property set, and split at max-rows-per-file") {
    val nodes = Vector(work, researcherB, researcherA)
    val a = NeptuneCsv.nodeFiles(nodes, 1)
    val b = NeptuneCsv.nodeFiles(nodes.reverse, 1)
    assert(a.map(_._1) == b.map(_._1))
    assert(a.map(_._2.body.toVector) == b.map(_._2.body.toVector))
    // researcherA and researcherB have different property sets, so they never share a file; the
    // WORK file has the same header as researcherB's but is a separate file of its own type.
    assert(a.size == 3)
    assert(a.map(_._1).distinct.size == 3)
    assert(a.count(_._1.startsWith("RESEARCHER.")) == 2 && a.count(_._1.startsWith("WORK.")) == 1)
    val split = NeptuneCsv.edgeFiles(Vector(coauthor("2001-2002"), coauthor("2001-2004")), 1)
    assert(split.map(_._1.takeRight(9)) == Vector("00000.csv", "00001.csv"))
  }

  test("the parser refuses unquoted strings, quoted numbers, bad types, and ragged rows") {
    def nodes(s: String) = NeptuneCsv.parseNodes(s.getBytes(StandardCharsets.UTF_8))
    assert(nodes(s""":ID,:LABEL,name:String\n"$A","RESEARCHER",bare\n""").isLeft)
    assert(nodes(s""":ID,:LABEL,n:Int\n"$A","RESEARCHER","3"\n""").isLeft)
    assert(nodes(s""":ID,:LABEL,n:Int\n"$A","RESEARCHER",x\n""").isLeft)
    assert(nodes(s""":ID,:LABEL,n:Date\n"$A","RESEARCHER",1\n""").isLeft)
    assert(nodes(s""":ID,:LABEL,n:Int\n"$A","RESEARCHER"\n""").isLeft)
    assert(nodes(s""":ID,:LABEL\n"$A","NOT_A_TYPE"\n""").isLeft)
    assert(nodes(s""":ID,:LABEL\n"$A","RESEARCHER"""").isLeft)
    assert(nodes(s""":ID,:LABEL\n"$A","RESEARCHER"\n""").map(_.map(_.id)) == Right(Vector(A)))
  }

  test("values with control characters, oversize strings, bad names, or NaN are refused") {
    assert(NeptuneCsv.valueProblem("name", text("two\nlines"), 100).nonEmpty)
    assert(NeptuneCsv.valueProblem("name", text("x" * 101), 100).nonEmpty)
    assert(NeptuneCsv.valueProblem("bad-name", text("x"), 100).nonEmpty)
    assert(NeptuneCsv.valueProblem("score", PropertyValue.Float64(Double.NaN), 100).nonEmpty)
    assert(NeptuneCsv.valueProblem("name", text("fine, \"quoted\""), 100).isEmpty)
  }

  test("an edge whose ID is not the recomputed GraphEdgeId is detected") {
    val e = coauthor("2001-2002")
    assert(GraphRecords.edgeIdProblem(e).isEmpty)
    val tampered = e.copy(id = coauthor("2001-2004").id)
    assert(GraphRecords.edgeIdProblem(tampered).exists(_.contains("differs from recomputed")))
    val noPolicy = e.copy(properties = e.properties - "policyVersion")
    assert(GraphRecords.edgeIdProblem(noPolicy).exists(_.contains("cannot be recomputed")))
  }
}
