package scholarchain.sparkfixtures

import org.apache.spark.sql.{DataFrame, Row, SparkSession}

/** One row of the `researchers` vertex set the graph jobs read (job 1 shape, window columns). */
final case class VertexRow(
    window: String,
    windowStartYear: Int,
    windowEndYear: Int,
    researcherId: String
)

/**
 * One row of the `coauthor-edges` table the graph jobs read (job 2 shape, the columns they use).
 */
final case class EdgeRow(
    window: String,
    windowStartYear: Int,
    windowEndYear: Int,
    edgeId: String,
    researcherA: String,
    researcherB: String,
    jointPublicationCount: Long,
    firstCollaborationYear: Int,
    lastCollaborationYear: Int,
    representativeWorkIds: Seq[String],
    supportTable: String
)

final case class WindowRow(window: String, windowStartYear: Int, windowEndYear: Int)

/** Job 3 column that job 7 cross-checks (distinct coauthors per researcher and window). */
final case class DegreeRow(window: String, researcherId: String, distinctCoauthorCount: Long)

/**
 * Hand-built window graphs for jobs 4 to 8. A graph is one window (label and years), its vertex
 * set, and undirected weighted edges. Edges are stored in canonical order (A sorts before B), as
 * job 2 writes them; the edge ID is the readable `edge:<window>:<A>:<B>` so evidence is easy to
 * check.
 */
object FixtureGraph {

  final case class Graph(
      window: String,
      start: Int,
      end: Int,
      vertices: Seq[String],
      edges: Seq[(String, String, Long)]
  ) {
    def canonicalEdges: Seq[(String, String, Long)] = edges.map { case (x, y, w) =>
      require(x != y, s"fixture self pair $x")
      if (x < y) (x, y, w) else (y, x, w)
    }
  }

  /** Every pair of `vs` with weight `w` (a clique). */
  def clique(vs: Seq[String], w: Long): Seq[(String, String, Long)] =
    for { (a, i) <- vs.zipWithIndex; b <- vs.drop(i + 1) } yield (a, b, w)

  def edgeId(window: String, a: String, b: String): String = s"edge:$window:$a:$b"

  def researchers(spark: SparkSession, gs: Seq[Graph]): DataFrame = {
    import spark.implicits._
    gs.flatMap(g => g.vertices.map(v => VertexRow(g.window, g.start, g.end, v))).toDF()
  }

  def edges(spark: SparkSession, gs: Seq[Graph]): DataFrame = {
    import spark.implicits._
    gs.flatMap { g =>
      g.canonicalEdges.map { case (a, b, w) =>
        EdgeRow(
          g.window,
          g.start,
          g.end,
          edgeId(g.window, a, b),
          a,
          b,
          w,
          g.start,
          g.end,
          Seq(s"work:${g.window}:$a+$b"),
          "coauthor-edge-support"
        )
      }
    }.toDS()
      .toDF()
  }

  def windows(spark: SparkSession, gs: Seq[Graph]): DataFrame = {
    import spark.implicits._
    gs.map(g => WindowRow(g.window, g.start, g.end)).distinct.toDF()
  }

  /** Distinct coauthors per vertex, counted from the fixture edge list itself. */
  def degrees(spark: SparkSession, gs: Seq[Graph]): DataFrame = {
    import spark.implicits._
    gs.flatMap { g =>
      g.vertices.map { v =>
        val n = g.canonicalEdges.collect {
          case (a, b, _) if a == v => b
          case (a, b, _) if b == v => a
        }.distinct
        DegreeRow(g.window, v, n.size.toLong)
      }
    }.toDF()
  }

  /** Rows keyed by (window, researcherId). */
  def byResearcher(df: DataFrame): Map[(String, String), Row] =
    df.collect()
      .map(r => (r.getAs[String]("window"), r.getAs[String]("researcherId")) -> r)
      .toMap
}
