package scholarchain.hadoop.common

import java.nio.charset.StandardCharsets

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.mapreduce.Counters

/**
 * Reads a finished job's counters with `Job.getCounters()` and writes them, with job statistics, as
 * one JSON file (`<job root>/_reports/counters.json`, schema `hadoop-counters-report-v1`). The
 * `_reports` directory starts with `_`, so Hadoop and Spark input listings ignore it.
 *
 * Counters are written as `{group: {counter: value}}` with groups and counters sorted by name, so
 * two runs over the same input give the same `counters` object (framework counters such as timings
 * or bytes spilled can still differ; the `scholarchain.*` groups cannot).
 */
object CountersReport {
  val SchemaVersion = "hadoop-counters-report-v1"

  /** Every counter as group -> (name -> value), sorted. */
  def toMap(counters: Counters): Vector[(String, Vector[(String, Long)])] =
    counters.asScala.toVector
      .map(g => g.getName -> g.asScala.toVector.map(c => c.getName -> c.getValue).sortBy(_._1))
      .sortBy(_._1)

  def countersJson(counters: Vector[(String, Vector[(String, Long)])]): ujson.Obj =
    ujson.Obj.from(counters.map { case (g, cs) =>
      g -> (ujson.Obj.from(cs.map { case (n, v) => n -> ujson.Num(v.toDouble) }): ujson.Value)
    })

  /** Writes `report` atomically (temporary file, then rename) and returns its path. */
  def write(fs: FileSystem, target: Path, report: ujson.Value): Path = {
    val tmp = new Path(target.getParent, s".${target.getName}.tmp")
    fs.mkdirs(target.getParent)
    val out = fs.create(tmp, true)
    try out.write(ujson.write(report, indent = 2).getBytes(StandardCharsets.UTF_8))
    finally out.close()
    if (fs.exists(target))
      throw new IllegalStateException(s"counters report already exists: $target")
    if (!fs.rename(tmp, target)) throw new IllegalStateException(s"cannot rename $tmp to $target")
    target
  }

  def read(fs: FileSystem, target: Path): ujson.Value = {
    val in = fs.open(target)
    try ujson.read(new String(in.readAllBytes(), StandardCharsets.UTF_8))
    finally in.close()
  }
}
