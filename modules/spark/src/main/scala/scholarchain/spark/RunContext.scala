package scholarchain.spark

import org.apache.spark.sql.{functions => F, Column}

/**
 * Identity of one Spark run and of its upstream runs, used in every provenance struct.
 *
 * @param runId
 *   the `run:v1:` ID of this Spark run
 * @param snapshot
 *   the Hadoop run's snapshot label (for example the dblp snapshot)
 * @param hadoopRunId
 *   the run ID found on every Hadoop export record
 * @param erRunId
 *   the run ID found on every entity-resolution decision
 */
final case class RunContext(runId: String, snapshot: String, hadoopRunId: String, erRunId: String) {

  /** Upstream runs every Spark record derives from. */
  def derivedFrom: Column = F.array(F.lit(hadoopRunId), F.lit(erRunId))
}

/** Names of the jobs (producers in provenance, Spark job groups in stage metrics). */
object Producers {
  val Identity = "spark.j1-canonical-identity"
  val Canonical = "spark.j1-canonical-authorship"
  val Graph = "spark.j2-coauthor-graph"
  val Stats = "spark.j3-collaboration-stats"
  val Components = "spark.j4-components"
  val Communities = "spark.j6-communities"
  val Bridges = "spark.j7-bridges"
  val Coreness = "spark.j8-kcore"
  val Paths = "spark.j5-paths"
  val Temporal = "spark.j9-temporal"
  val Semantic = "spark.j10-semantic-summaries"
  val Export = "spark.j11-export"

  /** Metric definition version of job 3. */
  val MetricVersion = "spark-collaboration-stats-v1"
}
