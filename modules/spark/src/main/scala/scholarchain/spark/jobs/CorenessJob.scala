package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, DataFrame}
import scholarchain.spark.graph.Coreness
import scholarchain.spark.{Producers, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/**
 * Job 8: k-core coreness per researcher and window ([[Coreness]], exact h-index iteration bounded
 * by `kcore.max-iterations`, checkpointed every `checkpoint-interval` passes).
 *
 * Output `researcher-coreness`: one row per (window, researcher) with `degree` (distinct coauthors
 * in the window) and `coreness` (0 for a researcher without coauthors). Coreness says whether a
 * researcher sits in a dense collaboration structure: coreness k means the researcher belongs to a
 * group in which every member has at least k coauthors inside the group. It ignores edge weights,
 * and one large paper (a clique of all its authors) alone gives every author coreness (team size -
 * 1), so coreness also reflects team size, not only repeated collaboration.
 *
 * Integrity (job `j8-kcore`): `CORENESS_EXCEEDS_DEGREE` and `CORENESS_VERTEX_NOT_RESEARCHER`; both
 * must be empty.
 *
 * Shuffles: the coreness passes (see [[Coreness]]) and the left join from the researchers by
 * (window, researcherId).
 */
object CorenessJob {

  final case class Output(
      coreness: DataFrame,
      violations: DataFrame,
      iterationsByWindow: Map[String, Int]
  )

  def run(
      researchers: DataFrame,
      edges: DataFrame,
      maxIterations: Int,
      checkpointInterval: Int,
      ctx: RunContext
  ): Output = {
    val spark = researchers.sparkSession
    import spark.implicits._
    val v = GraphTables.vertices(researchers)
    val out = Coreness.compute(GraphTables.pairs(edges), maxIterations, checkpointInterval)
    val values =
      out.values.select(F.col(Windows.Label), $"vertex".as("researcherId"), $"degree", $"coreness")
    val coreness = v
      .joinFresh(values, Seq(Windows.Label, "researcherId"), "left")
      .select(
        (Windows.columns ++ Seq(
          $"researcherId",
          F.lit(Coreness.MethodVersion).as("methodVersion"),
          F.coalesce($"degree", F.lit(0)).as("degree"),
          F.coalesce($"coreness", F.lit(0)).as("coreness"),
          GraphTables.provenance($"researcherId", Producers.Coreness, Coreness.MethodVersion, ctx)
        )): _*
      )
      .checkpoint()
    val strays = values
      .joinFresh(
        v.select(Windows.Label, "researcherId"),
        Seq(Windows.Label, "researcherId"),
        "left_anti"
      )
      .joinFreshBroadcast(
        edges.select(Windows.Label, Windows.Start, Windows.End).distinct(),
        Seq(Windows.Label)
      )
    val violations = Integrity
      .rows(
        coreness.where($"coreness" > $"degree"),
        "j8-kcore",
        F.lit("CORENESS_EXCEEDS_DEGREE"),
        $"researcherId",
        F.lit(null),
        F.lit(null),
        F.lit(null)
      )
      .unionByName(
        Integrity.rows(
          strays,
          "j8-kcore",
          F.lit("CORENESS_VERTEX_NOT_RESEARCHER"),
          $"researcherId",
          F.lit(null),
          F.lit(null),
          F.lit(null)
        )
      )
    Output(coreness, violations, out.iterationsByWindow)
  }
}
