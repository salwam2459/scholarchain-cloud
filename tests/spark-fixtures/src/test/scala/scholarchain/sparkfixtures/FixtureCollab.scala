package scholarchain.sparkfixtures

import org.apache.spark.sql.{DataFrame, SparkSession}
import scholarchain.core.{ResearcherId, TimeWindow}
import scholarchain.spark.Windows
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io._
import scholarchain.spark.jobs.{CanonicalAuthorshipJob, CoauthorGraphJob, CollaborationStatsJob}

/**
 * Builds the decoded inputs of jobs 1 to 3 (the rows `Inputs.decode` would produce from the Hadoop
 * J09 export and the ER decisions) from a compact description: works with a year and an ordered
 * list of (mention ID, raw name), and ER decisions between mentions. Pair candidates are expanded
 * the way Hadoop J08 does: every pair of mention slots of one work, in author-position order.
 */
object FixtureCollab {

  final case class Work(id: String, year: Int, authors: Seq[(String, String)])

  final case class Decision(source: String, target: String, outcome: String)

  final case class Chain(
      identity: IdentityResolution.Output,
      j1: CanonicalAuthorshipJob.Output,
      j2: CoauthorGraphJob.Output,
      j3: CollaborationStatsJob.Output,
      windows: DataFrame
  ) {

    /** The `researchers` vertex set of the graph jobs (window columns and researcherId). */
    def vertices: DataFrame =
      j1.tables("researchers").select(Windows.Label, Windows.Start, Windows.End, "researcherId")
  }

  private val Source = "DBLP"
  private val Snapshot = "fixture-snapshot"
  private val HadoopRun = "run:fixture-hadoop"
  private val ErRun = "run:fixture-er"

  /** The researcher ID the documented rule gives a cluster whose smallest mention is `anchor`. */
  def researcherOf(anchor: String): String =
    ResearcherId.identity(FixtureSpark.IdentityPolicy, anchor).fold(e => sys.error(e), identity)

  def mentions(works: Seq[Work]): Seq[MentionRow] =
    works.flatMap { w =>
      w.authors.zipWithIndex.map { case ((m, name), i) =>
        MentionRow(m, w.id, Source, s"rec/${w.id}", i + 1, name, None, None, Snapshot, HadoopRun)
      }
    }

  def workRows(works: Seq[Work]): Seq[WorkRow] =
    works.map(w =>
      WorkRow(
        w.id,
        Source,
        s"rec/${w.id}",
        s"Title of ${w.id}",
        Some(w.year),
        None,
        None,
        w.authors.size,
        Snapshot,
        HadoopRun
      )
    )

  def authorPaper(works: Seq[Work], without: Set[String]): Seq[AuthorPaperRow] =
    works.flatMap { w =>
      w.authors.zipWithIndex.collect {
        case ((m, _), i) if !without.contains(m) =>
          AuthorPaperRow(m, w.id, Source, s"rec/${w.id}", i + 1, Some(w.year), Snapshot, HadoopRun)
      }
    }

  def pairs(works: Seq[Work]): Seq[PairRow] =
    works.flatMap { w =>
      val slots = w.authors.map(_._1).zipWithIndex
      for {
        (a, i) <- slots
        (b, j) <- slots
        if i < j
      } yield PairRow(
        a,
        b,
        w.id,
        Source,
        s"rec/${w.id}",
        Some(w.year),
        i + 1,
        j + 1,
        w.authors.size,
        Snapshot,
        HadoopRun
      )
    }

  def decisionRows(ds: Seq[Decision]): Seq[DecisionRow] =
    ds.zipWithIndex.map { case (d, i) =>
      DecisionRow(
        f"decision:$i%03d",
        d.source,
        d.target,
        d.outcome,
        0.9,
        FixtureSpark.ErPolicy,
        ErRun,
        adjudicated = false
      )
    }

  /**
   * Runs identity resolution and jobs 1, 2, 3 exactly as the pipeline wires them.
   * `withoutAuthorPaper` drops the author-paper rows of the named mentions (to plant a defect).
   */
  def run(
      spark: SparkSession,
      works: Seq[Work],
      decisions: Seq[Decision],
      windows: Vector[TimeWindow],
      maxRepresentativeWorkIds: Int,
      maxResponsibleWorkIds: Int,
      withoutAuthorPaper: Set[String] = Set.empty
  ): Chain = {
    import spark.implicits._
    val ctx = FixtureSpark.ctx
    val windowFrame = Windows.frame(spark, windows)
    val identity = IdentityResolution.resolve(
      mentions(works).toDS(),
      decisionRows(decisions).toDS(),
      IdentityResolution.Settings(FixtureSpark.ErPolicy, FixtureSpark.IdentityPolicy, 20, 2)
    )
    val none = spark.emptyDataset[EntityRow]
    val j1 = CanonicalAuthorshipJob.run(
      identity,
      workRows(works).toDS(),
      authorPaper(works, withoutAuthorPaper).toDS(),
      none,
      none,
      none,
      windowFrame,
      FixtureSpark.IdentityPolicy,
      ctx
    )
    val j2 = CoauthorGraphJob.run(
      pairs(works).toDS(),
      identity.mentionIdentity,
      j1.workNodes,
      windowFrame,
      FixtureSpark.CoauthorPolicy,
      maxRepresentativeWorkIds,
      ctx
    )
    val j3 = CollaborationStatsJob.run(j1.authored, j2.edges, maxResponsibleWorkIds, ctx)
    Chain(identity, j1, j2, j3, windowFrame)
  }
}
