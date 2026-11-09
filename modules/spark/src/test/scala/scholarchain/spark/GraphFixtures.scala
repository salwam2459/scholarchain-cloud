package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row, SparkSession}

/**
 * Hand-checkable window graphs for the graph-analytics specs (jobs 4, 6, 7, 8). A graph is a window
 * label with its years, a vertex list (researcher IDs, invented), and weighted undirected edges.
 * The builders produce the shapes of the `researchers` vertex set and the `coauthor-edges` table
 * that the jobs read.
 */
object GraphFixtures {

  final case class G(
      window: String,
      start: Int,
      end: Int,
      vertices: Seq[String],
      edges: Seq[(String, String, Long)]
  )

  def clique(vs: Seq[String], weight: Long): Seq[(String, String, Long)] =
    for { (a, i) <- vs.zipWithIndex; b <- vs.drop(i + 1) } yield (a, b, weight)

  def researchers(spark: SparkSession, gs: Seq[G]): DataFrame = {
    import spark.implicits._
    gs.flatMap(g => g.vertices.map(v => (g.window, g.start, g.end, v)))
      .toDF(Windows.Label, Windows.Start, Windows.End, "researcherId")
  }

  def edges(spark: SparkSession, gs: Seq[G]): DataFrame = {
    import spark.implicits._
    gs.flatMap { g =>
      g.edges.map { case (x, y, w) =>
        val (a, b) = if (x < y) (x, y) else (y, x)
        require(a != b, s"self pair $a")
        (g.window, g.start, g.end, s"edge:${g.window}:$a:$b", a, b, w, g.start, g.end)
      }
    }.toDF(
      Windows.Label,
      Windows.Start,
      Windows.End,
      "edgeId",
      "researcherA",
      "researcherB",
      "jointPublicationCount",
      "firstCollaborationYear",
      "lastCollaborationYear"
    )
  }

  /** `stats` with the job 3 column the bridge job checks against (distinct coauthors). */
  def stats(spark: SparkSession, gs: Seq[G]): DataFrame = {
    import spark.implicits._
    gs.flatMap { g =>
      g.vertices.map { v =>
        val n = g.edges
          .flatMap { case (a, b, _) => if (a == v) Seq(b) else if (b == v) Seq(a) else Nil }
          .distinct
          .size
        (g.window, v, n.toLong)
      }
    }.toDF(Windows.Label, "researcherId", "distinctCoauthorCount")
  }

  /** Rows keyed by (window, researcherId). */
  def byResearcher(df: DataFrame): Map[(String, String), Row] =
    df.collect()
      .map(r => (r.getAs[String](Windows.Label), r.getAs[String]("researcherId")) -> r)
      .toMap
}
