package scholarchain.hadoop.common

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.io.{NullWritable, Text}
import org.apache.hadoop.io.compress.CompressionCodec
import org.apache.hadoop.mapreduce.Job
import org.apache.hadoop.mapreduce.lib.output.{FileOutputFormat, LazyOutputFormat, TextOutputFormat}

/** The result of one driver invocation. */
final case class JobResult(jobRoot: Path, reportPath: Path, report: ujson.Value, reused: Boolean)

/**
 * Driver plumbing shared by J01, J07, and J08.
 *
 * Idempotency rule: the job root is a pure function of (output root, job name, snapshot, run ID).
 *
 *   - Root holds `_SUCCESS` and a counters report: the job is not run again; the stored report is
 *     returned (`reused = true`).
 *   - Root exists without `_SUCCESS` (a failed or running attempt): refused. Nothing is deleted
 *     (deleting data is a human decision); a new attempt uses a new run ID.
 *   - Otherwise the job runs. Map output is always compressed with the configured codec; final
 *     output uses the configured codec or none. After success the counters are read with
 *     `Job.getCounters()` and the report is written atomically to `_reports/counters.json`.
 */
object JobDriver {

  def jobRoot(stage: StageSettings, jobName: String): Path =
    OutputLayout.jobRoot(stage.outputRoot, jobName, stage.snapshot, stage.runId)

  /**
   * Runs `configure` and the job unless the root is already complete. `report` builds the job
   * specific part of the counters report from the finished job.
   */
  def run(
      baseConf: Configuration,
      stage: StageSettings,
      jobName: String,
      preflight: () => Either[Vector[String], Unit],
      configure: Job => Unit,
      report: (Job, FileSystem, Path) => Vector[(String, ujson.Value)]
  ): Either[Vector[String], JobResult] = {
    val root = jobRoot(stage, jobName)
    val fs = root.getFileSystem(baseConf)
    val reportPath = OutputLayout.countersReport(root)
    if (fs.exists(new Path(root, "_SUCCESS")))
      if (fs.exists(reportPath))
        Right(JobResult(root, reportPath, CountersReport.read(fs, reportPath), reused = true))
      else Left(Vector(s"$root has _SUCCESS but no counters report; inspect it by hand"))
    else if (fs.exists(root))
      Left(
        Vector(
          s"$root exists without _SUCCESS (a failed or running attempt). It is not deleted; " +
            "start a new attempt with a new run ID."
        )
      )
    else
      preflight().flatMap { _ =>
        val conf = new Configuration(baseConf)
        conf.setBoolean("mapreduce.map.output.compress", true)
        conf.set("mapreduce.map.output.compress.codec", stage.intermediateCodec)
        val job = Job.getInstance(conf, s"$jobName ${OutputLayout.runToken(stage.runId)}")
        job.setPartitionerClass(classOf[TaggedKeyPartitioner])
        job.setMapOutputKeyClass(classOf[Text])
        job.setMapOutputValueClass(classOf[Text])
        job.setOutputKeyClass(classOf[NullWritable])
        job.setOutputValueClass(classOf[Text])
        job.setNumReduceTasks(stage.reducers)
        LazyOutputFormat.setOutputFormatClass(job, classOf[TextOutputFormat[NullWritable, Text]])
        FileOutputFormat.setOutputPath(job, root)
        stage.outputCodec.foreach { c =>
          FileOutputFormat.setCompressOutput(job, true)
          FileOutputFormat.setOutputCompressorClass(
            job,
            conf.getClassByName(c).asSubclass(classOf[CompressionCodec])
          )
        }
        configure(job)
        if (!job.waitForCompletion(true))
          Left(Vector(s"$jobName failed: ${job.getStatus.getFailureInfo}"))
        else {
          val counters = CountersReport.toMap(job.getCounters)
          val common: Vector[(String, ujson.Value)] = Vector(
            "schemaVersion" -> ujson.Str(CountersReport.SchemaVersion),
            "job" -> ujson.Str(jobName),
            "runId" -> ujson.Str(stage.runId),
            "snapshot" -> ujson.Str(stage.snapshot),
            "hadoopJobId" -> ujson.Str(job.getJobID.toString),
            "jobRoot" -> ujson.Str(root.toString),
            "reducers" -> ujson.Num(stage.reducers),
            "partitioner" -> ujson.Str(classOf[TaggedKeyPartitioner].getName),
            "intermediateCodec" -> ujson.Str(stage.intermediateCodec),
            "outputCodec" -> ujson.Str(stage.outputCodec.getOrElse(HadoopKeys.NoCodec))
          )
          val body = common ++ report(job, fs, root) :+
            ("counters" -> (CountersReport.countersJson(counters): ujson.Value))
          val obj = ujson.Obj.from(body)
          val written = CountersReport.write(fs, reportPath, obj)
          Right(JobResult(root, written, obj, reused = false))
        }
      }
  }

  /** Fails when a configured input path does not exist (before any job is submitted). */
  def requireInputs(
      conf: Configuration,
      key: String,
      inputs: Vector[Path]
  ): Either[Vector[String], Unit] = {
    val missing = inputs.filterNot(p => p.getFileSystem(conf).exists(p))
    if (missing.isEmpty) Right(())
    else Left(missing.map(p => s"$key: not found: $p"))
  }
}
