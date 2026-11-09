package scholarchain.spark.io

import java.nio.charset.StandardCharsets

import org.apache.hadoop.fs.Path
import org.apache.spark.sql.{functions => F, DataFrame, SaveMode, SparkSession}
import scholarchain.spark.Windows

/**
 * Output writing. Every windowed table is Parquet, partitioned by `window=YYYY-YYYY`.
 *
 * Partitioning: each table is hash-repartitioned to the configured `output-partitions` on (window,
 * key columns) and sorted within partitions by the same columns, so files are deterministic in
 * content and order for the same input. This repartition is the last shuffle of each table. Writes
 * use `ErrorIfExists`: an existing output is never overwritten.
 */
object Outputs {

  def writeWindowed(df: DataFrame, dir: String, keyCols: Seq[String], partitions: Int): Unit = {
    val cols = (Windows.Label +: keyCols).map(F.col)
    df.repartition(partitions, cols: _*)
      .sortWithinPartitions(cols: _*)
      .write
      .mode(SaveMode.ErrorIfExists)
      .partitionBy(Windows.Label)
      .parquet(dir)
  }

  /** A table that has no year (input rejects, identity violations): plain Parquet. */
  def writePlain(df: DataFrame, dir: String, keyCols: Seq[String], partitions: Int): Unit = {
    val cols = keyCols.map(F.col)
    df.repartition(partitions, cols: _*)
      .sortWithinPartitions(cols: _*)
      .write
      .mode(SaveMode.ErrorIfExists)
      .parquet(dir)
  }

  /** Writes a small text file (reports, plans) through the Hadoop file system of `path`. */
  def writeText(spark: SparkSession, path: String, text: String): Unit = {
    val p = new Path(path)
    val fs = p.getFileSystem(spark.sparkContext.hadoopConfiguration)
    val out = fs.create(p, false)
    try out.write(text.getBytes(StandardCharsets.UTF_8))
    finally out.close()
  }

  /** Reads a small text file (an upstream report) through the Hadoop file system. */
  def readText(spark: SparkSession, path: String): String = {
    val p = new Path(path)
    val fs = p.getFileSystem(spark.sparkContext.hadoopConfiguration)
    val in = fs.open(p)
    try new String(in.readAllBytes(), StandardCharsets.UTF_8)
    finally in.close()
  }

  def exists(spark: SparkSession, path: String): Boolean = {
    val p = new Path(path)
    p.getFileSystem(spark.sparkContext.hadoopConfiguration).exists(p)
  }

  /**
   * Relative path and length of every data file under `root` (names starting with `_` or `.` are
   * skipped, as Spark skips them). File metadata only, never content: this feeds the run's input
   * digest.
   */
  def listing(spark: SparkSession, root: String): Vector[String] = {
    val base = new Path(root)
    val fs = base.getFileSystem(spark.sparkContext.hadoopConfiguration)
    val prefix = fs.makeQualified(base).toString.stripSuffix("/") + "/"
    val it = fs.listFiles(base, true)
    val out = Vector.newBuilder[String]
    while (it.hasNext) {
      val f = it.next()
      val name = f.getPath.getName
      val rel = f.getPath.toString.stripPrefix(prefix)
      val hidden = rel.split('/').exists(s => s.startsWith("_") || s.startsWith("."))
      if (!hidden && !name.startsWith("_") && !name.startsWith("."))
        out += s"$rel ${f.getLen}"
    }
    out.result().sorted
  }
}
