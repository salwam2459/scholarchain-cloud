package scholarchain.spark

import java.util.concurrent.ConcurrentHashMap

import scala.collection.JavaConverters._

import org.apache.spark.scheduler.{
  SparkListener,
  SparkListenerJobStart,
  SparkListenerStageCompleted
}

/** Totals of the completed stages of one Spark job group (one pipeline job). */
final case class StageTotals(
    jobs: Long,
    stages: Long,
    tasks: Long,
    shuffleReadBytes: Long,
    shuffleReadRecords: Long,
    shuffleWriteBytes: Long,
    shuffleWriteRecords: Long,
    inputRecords: Long,
    outputRecords: Long
)

/**
 * Collects per-stage task metrics, grouped by the Spark job group that started the stage. The
 * pipeline sets one job group per pipeline job, so the totals give the shuffle volume of each job.
 */
final class StageMetrics extends SparkListener {
  private val groupOfStage = new ConcurrentHashMap[Int, String]()
  private val jobsOfGroup = new ConcurrentHashMap[String, java.lang.Long]()
  private val totals = new ConcurrentHashMap[String, StageTotals]()

  override def onJobStart(e: SparkListenerJobStart): Unit = {
    val group = Option(e.properties)
      .flatMap(p => Option(p.getProperty("spark.jobGroup.id")))
      .getOrElse("ungrouped")
    e.stageIds.foreach(id => groupOfStage.put(id, group))
    jobsOfGroup.merge(group, 1L, (a: java.lang.Long, b: java.lang.Long) => a + b)
  }

  override def onStageCompleted(e: SparkListenerStageCompleted): Unit = {
    val info = e.stageInfo
    val group = Option(groupOfStage.get(info.stageId)).getOrElse("ungrouped")
    val m = info.taskMetrics
    val add =
      if (m == null) StageTotals(0, 1, info.numTasks.toLong, 0, 0, 0, 0, 0, 0)
      else
        StageTotals(
          0,
          1,
          info.numTasks.toLong,
          m.shuffleReadMetrics.totalBytesRead,
          m.shuffleReadMetrics.recordsRead,
          m.shuffleWriteMetrics.bytesWritten,
          m.shuffleWriteMetrics.recordsWritten,
          m.inputMetrics.recordsRead,
          m.outputMetrics.recordsWritten
        )
    totals.merge(
      group,
      add,
      (a: StageTotals, b: StageTotals) =>
        StageTotals(
          0,
          a.stages + b.stages,
          a.tasks + b.tasks,
          a.shuffleReadBytes + b.shuffleReadBytes,
          a.shuffleReadRecords + b.shuffleReadRecords,
          a.shuffleWriteBytes + b.shuffleWriteBytes,
          a.shuffleWriteRecords + b.shuffleWriteRecords,
          a.inputRecords + b.inputRecords,
          a.outputRecords + b.outputRecords
        )
    )
  }

  /** Totals by job group, sorted by group name. */
  def snapshot: Vector[(String, StageTotals)] =
    totals.asScala.toVector
      .map { case (g, t) =>
        g -> t.copy(jobs = Option(jobsOfGroup.get(g)).map(_.longValue).getOrElse(0L))
      }
      .sortBy(_._1)
}
