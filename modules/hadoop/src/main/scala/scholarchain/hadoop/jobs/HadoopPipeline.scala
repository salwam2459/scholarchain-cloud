package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.{RunFingerprint, RunId}
import scholarchain.hadoop.common.{
  CountersReport,
  HadoopKeys,
  JobDriver,
  JobResult,
  JobSettings,
  OutputLayout
}

/**
 * Runs the local bounded pipeline J01 -> J07 -> J08 under one run ID and snapshot.
 *
 * J07 reads `<J01 root>/works` and J08 reads `<J07 root>/teams` unless
 * `scholarchain.hadoop.j07.input` or `scholarchain.hadoop.j08.input` is set. Each job keeps its own
 * idempotency rule, so a rerun with the same run ID reuses finished jobs and continues after the
 * last one. The summary (job roots and counters-report paths) is written to
 * `<output-root>/pipeline/snapshot=<s>/run_id=<t>/_reports/pipeline.json`.
 */
object HadoopPipeline {
  val Name = "pipeline"

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new HadoopPipeline, args))

  def run(conf: Configuration): Either[Vector[String], Vector[(String, JobResult)]] =
    for {
      j01 <- DblpExtractJob.run(conf)
      c7 = withDefault(conf, HadoopKeys.J07Input, new Path(j01.jobRoot, DblpExtractJob.WorksDir))
      j07 <- PublicationTeamJob.run(c7)
      c8 = withDefault(c7, HadoopKeys.J08Input, new Path(j07.jobRoot, PublicationTeamJob.TeamsDir))
      j08 <- CoauthorPairExpansionJob.run(c8)
      results = Vector(
        DblpExtractJob.Name -> j01,
        PublicationTeamJob.Name -> j07,
        CoauthorPairExpansionJob.Name -> j08
      )
      _ <- writeSummary(c8, results)
    } yield results

  private def withDefault(conf: Configuration, key: String, value: Path): Configuration = {
    val c = new Configuration(conf)
    if (Option(c.getTrimmed(key)).forall(_.isEmpty)) c.set(key, value.toString)
    c
  }

  private def writeSummary(
      conf: Configuration,
      results: Vector[(String, JobResult)]
  ): Either[Vector[String], Unit] =
    JobSettings.j07(conf).map { s =>
      val root = JobDriver.jobRoot(s.stage, Name)
      val file = new Path(new Path(root, OutputLayout.ReportsDir), "pipeline.json")
      val fs = file.getFileSystem(conf)
      if (!fs.exists(file)) {
        val summary = ujson.Obj(
          "schemaVersion" -> "hadoop-pipeline-summary-v1",
          "runId" -> s.stage.runId,
          "snapshot" -> s.stage.snapshot,
          "jobs" -> ujson.Arr.from(results.map { case (n, r) =>
            ujson.Obj(
              "job" -> n,
              "jobRoot" -> r.jobRoot.toString,
              "countersReport" -> r.reportPath.toString,
              "reused" -> r.reused
            )
          })
        )
        CountersReport.write(fs, file, summary)
      }
      ()
    }
}

final class HadoopPipeline extends Configured with Tool {
  override def run(args: Array[String]): Int =
    HadoopPipeline.run(getConf) match {
      case Left(errors) =>
        errors.foreach(e => System.err.println(s"${HadoopPipeline.Name}: $e"))
        2
      case Right(results) =>
        results.foreach { case (n, r) =>
          val verb = if (r.reused) "reused" else "completed"
          System.out.println(s"$n $verb: ${r.jobRoot}")
          System.out.println(s"$n counters report: ${r.reportPath}")
        }
        0
    }
}

/**
 * Prints a run ID computed by core's [[RunId.of]]:
 * `RunIdTool <stage> <code version> <input manifest digest> <config digest> <attempt nonce>`.
 * Digests are `sha256:<64 hex>`; the nonce is 32 lowercase hex characters that the caller generates
 * (for example `openssl rand -hex 16`). This tool generates nothing and reads no clock.
 */
object RunIdTool {
  def main(args: Array[String]): Unit =
    if (args.length != 5) {
      System.err.println(
        "usage: RunIdTool <stage> <code-version> <input-digest> <config-digest> <nonce>"
      )
      sys.exit(2)
    } else
      RunFingerprint
        .of(args(0), args(1), args(2), args(3))
        .flatMap(f =>
          RunId.of(args(0), args(1), args(2), args(3), args(4)).map(id => (f, id))
        ) match {
        case Left(e) =>
          System.err.println(s"RunIdTool: $e")
          sys.exit(2)
        case Right((fingerprint, id)) =>
          System.out.println(s"fingerprint=$fingerprint")
          System.out.println(s"runId=$id")
      }
}
