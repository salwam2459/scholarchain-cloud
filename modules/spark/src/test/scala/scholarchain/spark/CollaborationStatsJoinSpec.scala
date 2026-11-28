package scholarchain.spark

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.types.{LongType, StringType}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.jobs.{CanonicalAuthorshipJob, CoauthorGraphJob, CollaborationStatsJob}

/**
 * WO-16-S2 regression: the two sides of the job 3 researcher metrics LeftOuter join on (window,
 * researcherId) share no attribute IDs. Checked on the analyzed plans of the two sides before the
 * join is formed, because Apache Spark's analyzer deduplicates the right side once the join exists
 * and would hide the shared reference (Amazon's EMR 3.5.0-amzn-0 runtime failed on it with
 * `Conflicting attributes: "window"`). The sides come from jobs 1 and 2 on the [[KnownGraph]]
 * fixture, so `window` reaches both through the same `Windows.frame` and the checkpointed job
 * frames, as in the pipeline. Needs the Spark runtime.
 */
class CollaborationStatsJoinSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val s = SparkTestSupport.settings

  final private class Sides(val edges: DataFrame, val sides: CollaborationStatsJob.JoinSides)

  private lazy val run: Sides = {
    val spark = SparkTestSupport.spark
    val d = KnownGraph.data(spark)
    val windows = Windows.frame(spark, s.windows)
    val identity = IdentityResolution.resolve(
      d.mentions,
      d.decisions,
      IdentityResolution.Settings(
        s.acceptedErPolicyVersion,
        s.identityPolicyVersion,
        s.identityMaxIterations,
        s.checkpointInterval
      )
    )
    val j1 = CanonicalAuthorshipJob.run(
      identity,
      d.works,
      d.authorPaper,
      d.empty,
      d.empty,
      d.empty,
      windows,
      s.identityPolicyVersion,
      SparkTestSupport.ctx
    )
    val j2 = CoauthorGraphJob.run(
      d.pairs,
      identity.mentionIdentity,
      j1.workNodes,
      windows,
      s.coauthorPolicyVersion,
      s.maxRepresentativeWorkIds,
      SparkTestSupport.ctx
    )
    new Sides(
      j2.edges,
      CollaborationStatsJob.joinSides(j1.authored, j2.edges, s.maxResponsibleWorkIds)
    )
  }

  /** (name, exprId) of every output attribute of the analyzed plan. */
  private def outputIds(df: DataFrame): Seq[(String, Long)] =
    df.queryExecution.analyzed.output.map(a => (a.name, a.exprId.id))

  private def shared(left: DataFrame, right: DataFrame): Seq[(String, Long)] = {
    val leftIds = outputIds(left).map(_._2).toSet
    outputIds(right).filter(a => leftIds.contains(a._2))
  }

  test("fixture precondition: the left side carries the window attribute of the job 2 edges") {
    SparkTestSupport.requireSparkRuntime(this)
    // Without this shared lineage the disjointness test below could pass vacuously.
    assert(shared(run.sides.researcherMetrics, run.edges).map(_._1) == Seq(Windows.Label))
  }

  test("job 3: the researcher metrics join sides share no attribute IDs") {
    SparkTestSupport.requireSparkRuntime(this)
    val left = run.sides.researcherMetrics
    val right = run.sides.endpoints
    assert(
      shared(left, right).isEmpty,
      s"left ${outputIds(left)} and right ${outputIds(right)} share attribute IDs"
    )
  }

  test("job 3: every column the endpoints side exposes has an ID fresh from the edges") {
    SparkTestSupport.requireSparkRuntime(this)
    assert(shared(run.edges, run.sides.endpoints).isEmpty)
  }

  test("job 3: the endpoints side keeps its names, order, types and nullability") {
    SparkTestSupport.requireSparkRuntime(this)
    val fields = run.sides.endpoints.schema.fields.map(f => (f.name, f.dataType, f.nullable)).toSeq
    val edgeSchema = run.edges.schema
    assert(
      fields == Seq(
        (Windows.Label, StringType, edgeSchema(Windows.Label).nullable),
        ("researcherId", StringType, edgeSchema("researcherA").nullable),
        ("distinctCoauthorCount", LongType, false),
        ("weightedDegreeLong", LongType, true)
      )
    )
  }
}
