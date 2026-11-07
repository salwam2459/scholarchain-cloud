package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.{RunFingerprint, RunId}
import scholarchain.hadoop.common.{
  ChainKeys,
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

  val ScopeKey = "scholarchain.hadoop.pipeline.scope"
  val ScopeTeams = "teams"
  val ScopeFull = "full"

  /** Runs the scope named by [[ScopeKey]] (`teams`: J01, J07, J08; `full`: J01 to J09). */
  def run(conf: Configuration): Either[Vector[String], Vector[(String, JobResult)]] =
    Option(conf.getTrimmed(ScopeKey)).getOrElse("") match {
      case ScopeTeams => runTeams(conf)
      case ScopeFull  => runFull(conf)
      case other => Left(Vector(s"$ScopeKey must be '$ScopeTeams' or '$ScopeFull', got '$other'"))
    }

  /** J01 -> J07 -> J08 (the Phase 4 chunk A chain). */
  def runTeams(conf: Configuration): Either[Vector[String], Vector[(String, JobResult)]] =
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

  /**
   * J01 and J02, then J07 and J08, then J03 -> J04 -> J05 -> J06, then J09. Every downstream input
   * key that is not set is wired from the upstream job roots, using only directories that exist
   * (LazyOutputFormat creates none for an empty output). A kind with no existing directory points
   * at an empty placeholder directory under the pipeline root, so the job runs on zero records.
   */
  def runFull(conf: Configuration): Either[Vector[String], Vector[(String, JobResult)]] = {
    import scholarchain.hadoop.common.ChainKeys.*
    def p(r: JobResult, sub: String) = new Path(r.jobRoot, sub)
    for {
      j01 <- DblpExtractJob.run(conf)
      j02 <- SourceNormalizeJob.run(conf)
      c7 = withDefault(conf, HadoopKeys.J07Input, p(j01, DblpExtractJob.WorksDir))
      j07 <- PublicationTeamJob.run(c7)
      c8 = withDefault(c7, HadoopKeys.J08Input, p(j07, PublicationTeamJob.TeamsDir))
      j08 <- CoauthorPairExpansionJob.run(c8)
      works = Vector(p(j01, DblpExtractJob.WorksDir), p(j02, SourceNormalizeJob.WorksDir))
      c3 <- wire(
        c8,
        Vector(
          J03Works -> works,
          J03Profiles -> Vector(p(j02, SourceNormalizeJob.ProfilesDir)),
          J03Requests -> Vector(p(j02, SourceNormalizeJob.RequestsDir))
        )
      )
      j03 <- ExactIdentifierIndexJob.run(c3)
      c4 <- wire(
        c3,
        Vector(J04Index -> Vector(p(j03, ExactIdentifierIndexJob.IndexDir)), J04Works -> works)
      )
      j04 <- ExactIdentifierJoinJob.run(c4)
      c5 <- wire(
        c4,
        Vector(
          J05Works -> Vector(p(j04, ExactIdentifierJoinJob.UnmatchedWorksDir)),
          J05Mentions -> Vector(p(j04, ExactIdentifierJoinJob.UnmatchedMentionsDir))
        )
      )
      j05 <- BlockingKeyJob.run(c5)
      c6 <- wire(c5, Vector(J06Blocks -> Vector(p(j05, BlockingKeyJob.BlocksDir))))
      j06 <- CandidateJoinJob.run(c6)
      c9 <- wire(
        c6,
        Vector(
          "works" -> works,
          "author-mentions" -> Vector(
            p(j01, DblpExtractJob.MentionsDir),
            p(j02, SourceNormalizeJob.MentionsDir)
          ),
          "venues" -> Vector(
            p(j01, DblpExtractJob.VenuesDir),
            p(j02, SourceNormalizeJob.VenuesDir)
          ),
          "institutions" -> Vector(p(j02, SourceNormalizeJob.InstitutionsDir)),
          "topics" -> Vector(p(j02, SourceNormalizeJob.TopicsDir)),
          "teams" -> Vector(p(j07, PublicationTeamJob.TeamsDir)),
          "author-paper" -> Vector(p(j07, PublicationTeamJob.AuthorPaperDir)),
          "pair-candidates" -> Vector(p(j08, CoauthorPairExpansionJob.PairsDir)),
          "work-links" -> Vector(p(j01, DblpExtractJob.LinksDir)),
          "source-extras" -> Vector(p(j02, SourceNormalizeJob.ExtrasDir)),
          "abstracts" -> Vector(p(j02, SourceNormalizeJob.AbstractsDir)),
          "orcid-profiles" -> Vector(p(j02, SourceNormalizeJob.ProfilesDir)),
          "exact-matches" -> Vector(p(j04, ExactIdentifierJoinJob.MatchesDir)),
          "match-candidates" -> Vector(p(j06, CandidateJoinJob.CandidatesDir))
        ).map { case (t, ps) => ChainKeys.j09Input(t) -> ps }
      )
      j09 <- GraphCandidateExportJob.run(c9)
      results = Vector(
        DblpExtractJob.Name -> j01,
        SourceNormalizeJob.Name -> j02,
        PublicationTeamJob.Name -> j07,
        CoauthorPairExpansionJob.Name -> j08,
        ExactIdentifierIndexJob.Name -> j03,
        ExactIdentifierJoinJob.Name -> j04,
        BlockingKeyJob.Name -> j05,
        CandidateJoinJob.Name -> j06,
        GraphCandidateExportJob.Name -> j09
      )
      _ <- writeSummary(c9, results)
    } yield results
  }

  /** Sets each unset key to the existing paths among `candidates` (or the empty placeholder). */
  private def wire(
      conf: Configuration,
      keys: Vector[(String, Vector[Path])]
  ): Either[Vector[String], Configuration] =
    JobSettings.runId(conf).left.map(Vector(_)).map { _ =>
      val c = new Configuration(conf)
      keys.foreach { case (key, candidates) =>
        if (Option(c.getTrimmed(key)).forall(_.isEmpty)) {
          val existing = candidates.filter(x => x.getFileSystem(c).exists(x))
          val paths = if (existing.nonEmpty) existing else Vector(emptyInput(c))
          c.set(key, paths.map(_.toString).mkString(","))
        }
      }
      c
    }

  /** `<pipeline root>/_empty-input-<n>` (created on demand; holds no files). */
  private def emptyInput(conf: Configuration): Path = {
    val root = OutputLayout.jobRoot(
      new Path(conf.getTrimmed(HadoopKeys.OutputRoot)),
      Name,
      conf.getTrimmed(HadoopKeys.Snapshot),
      conf.getTrimmed(HadoopKeys.RunId)
    )
    val fs = root.getFileSystem(conf)
    val n =
      Iterator.from(0).map(i => new Path(root, s"_empty-input-$i")).find(x => !fs.exists(x)).get
    fs.mkdirs(n)
    n
  }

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
