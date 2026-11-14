package scholarchain.tests.adversarial

import org.apache.spark.sql.{DataFrame, Row, SparkSession}
import scholarchain.core.TimeWindow
import scholarchain.spark.Windows
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io._
import scholarchain.spark.jobs.{CanonicalAuthorshipJob, CoauthorGraphJob, CollaborationStatsJob}
import scholarchain.sparkfixtures.{FixtureCollab, FixtureSpark}
import scholarchain.sparkfixtures.FixtureCollab.{Chain, Decision, Work}

/**
 * Phase 11 adversarial helpers for the Spark fixture suites (Scala 2.12, test-engineer).
 *
 * [[AdversarialChain.run]] is [[FixtureCollab.run]] (identity resolution and jobs 1, 2, 3 wired as
 * the pipeline wires them) with one difference: the Hadoop J08 pair-candidate rows are given
 * explicitly, so a test can feed hostile pair input (an empty pair table, replayed duplicates,
 * reversed pairs, literal self pairs, unmapped mentions, missing works, wrong or missing years).
 * All identifiers and names are invented.
 */
object AdversarialChain {

  def run(
      spark: SparkSession,
      works: Seq[Work],
      decisions: Seq[Decision],
      pairs: Seq[PairRow],
      windows: Vector[TimeWindow],
      maxRepresentativeWorkIds: Int = 2,
      maxResponsibleWorkIds: Int = 2
  ): Chain = {
    import spark.implicits._
    val ctx = FixtureSpark.ctx
    val windowFrame = Windows.frame(spark, windows)
    val identity = IdentityResolution.resolve(
      FixtureCollab.mentions(works).toDS(),
      FixtureCollab.decisionRows(decisions).toDS(),
      IdentityResolution.Settings(FixtureSpark.ErPolicy, FixtureSpark.IdentityPolicy, 20, 2)
    )
    val none = spark.emptyDataset[EntityRow]
    val j1 = CanonicalAuthorshipJob.run(
      identity,
      FixtureCollab.workRows(works).toDS(),
      FixtureCollab.authorPaper(works, Set.empty).toDS(),
      none,
      none,
      none,
      windowFrame,
      FixtureSpark.IdentityPolicy,
      ctx
    )
    val j2 = CoauthorGraphJob.run(
      pairs.toDS(),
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

  /** One Hadoop J08 pair-candidate row, in the shape `Inputs.decode` produces. */
  def pair(
      a: String,
      b: String,
      workId: String,
      year: Option[Int],
      posA: Int,
      posB: Int,
      teamSize: Int
  ): PairRow =
    PairRow(
      a,
      b,
      workId,
      "DBLP",
      s"rec/$workId",
      year,
      posA,
      posB,
      teamSize,
      "fixture-snapshot",
      "run:fixture-hadoop"
    )

  /** (code, subjectId) of every integrity-violation row. */
  def codes(df: DataFrame): Seq[(String, String)] =
    df.collect().toSeq.map(r => (r.getAs[String]("code"), r.getAs[String]("subjectId")))

  /** Rows keyed by (window, researcherId). */
  def byResearcher(df: DataFrame): Map[(String, String), Row] =
    df.collect()
      .map(r => (r.getAs[String]("window"), r.getAs[String]("researcherId")) -> r)
      .toMap
}
