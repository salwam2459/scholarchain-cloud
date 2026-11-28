package scholarchain.spark

import org.apache.spark.sql.{functions => F, Column, DataFrame, SparkSession}
import scholarchain.core.TimeWindow
import scholarchain.spark.FreshJoins._

/**
 * Configured year windows as a tiny DataFrame, and the one inclusion rule every windowed table
 * uses: a record belongs to window `[start, end]` exactly when its publication year `y` satisfies
 * `start <= y <= end` (both ends inclusive). Records without a year belong to no window. Windows
 * may overlap; a record then appears once in each window that contains its year.
 *
 * Every windowed row carries `window` (`YYYY-YYYY`, also the output partition directory),
 * `windowStartYear`, and `windowEndYear`.
 *
 * Shuffle: assigning windows is a broadcast nested-loop join against the windows table (a handful
 * of rows), so it adds no shuffle.
 */
object Windows {

  val Label = "window"
  val Start = "windowStartYear"
  val End = "windowEndYear"

  /** The inclusion rule, as written into run reports. */
  val InclusionRule: String =
    "publication year y in [windowStartYear, windowEndYear], both inclusive; rows without a year " +
      "belong to no window; overlapping windows each include the row"

  def frame(spark: SparkSession, windows: Vector[TimeWindow]): DataFrame = {
    import spark.implicits._
    windows
      .map(w => (SparkJobSettings.label(w), w.startYear, w.endYear))
      .toDF(Label, Start, End)
  }

  /**
   * `df` joined to every window that contains `yearCol` (rows with a null year drop out). Both
   * inputs are re-aliased ([[FreshJoins]]), so `yearCol` must name a column of `df` by name (for
   * example `$"year"`), not a column bound to `df` itself.
   */
  def assign(df: DataFrame, windows: DataFrame, yearCol: Column): DataFrame =
    FreshJoins.joinFreshOn(df, windows, "inner", broadcastRight = true) { w =>
      yearCol.isNotNull && yearCol >= w(Start) && yearCol <= w(End)
    }

  /** `df` repeated for every window (reference tables that are not year-scoped). */
  def everyWindow(df: DataFrame, windows: DataFrame): DataFrame =
    df.crossJoinFreshBroadcast(windows)

  val columns: Seq[Column] = Seq(F.col(Label), F.col(Start), F.col(End))
}

/** The core Provenance shape as a Spark struct column (field names match core `Provenance`). */
object ProvenanceColumn {
  def apply(
      sourceDataset: Column,
      sourceRecordId: Column,
      snapshot: Column,
      runId: String,
      producer: String,
      policyVersion: Column,
      derivedFrom: Column
  ): Column =
    F.struct(
      F.lit("provenance-v1").as("schemaVersion"),
      sourceDataset.as("sourceDataset"),
      sourceRecordId.as("sourceRecordId"),
      snapshot.as("snapshot"),
      F.lit(runId).as("runId"),
      F.lit(producer).as("producer"),
      policyVersion.as("policyVersion"),
      derivedFrom.as("derivedFrom")
    ).as("provenance")
}
