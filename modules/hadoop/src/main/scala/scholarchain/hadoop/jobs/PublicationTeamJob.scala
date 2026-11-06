package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, TextInputFormat}
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.*
import scholarchain.hadoop.common.{HadoopKeys, JobDriver, JobResult, JobSettings, StageSettings}
import scholarchain.hadoop.teams.{PairExpansion, TeamPolicy}

/**
 * J07 PublicationTeamJob: J01 WorkRecord lines -> one MentionPublicationTeam per work with at least
 * one author, and one AuthorPaperRecord per author slot. Contract:
 * `modules/hadoop/docs/J07-J08-team-and-pairs.md`.
 */
object PublicationTeamJob {
  val Name = "j07-publication-team"
  val Producer = "hadoop.j07-publication-team"
  val Group = "scholarchain.j07"

  val TeamsDir = "teams"
  val AuthorPaperDir = "author-paper"

  // Reduce-side counters specific to J07
  val AcceptedTeams = "ACCEPTED_TEAMS"
  val AuthorPaperEmitted = "AUTHOR_PAPER_EMITTED"
  val WorksWithoutAuthors = "WORKS_WITHOUT_AUTHORS"
  val TeamsWithoutYear = "TEAMS_WITHOUT_YEAR"
  val PairExpansionPotential = "PAIR_EXPANSION_POTENTIAL"

  val reduceSide: Vector[String] = Vector(
    AcceptedTeams,
    AuthorPaperEmitted,
    WorksWithoutAuthors,
    TeamsWithoutYear,
    PairExpansionPotential,
    StageCounters.reject(StageRejectReason.SchemaFailure),
    StageCounters.reject(StageRejectReason.MixedSourceTeam),
    StageCounters.reject(StageRejectReason.DuplicateKeyConflict)
  )

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new PublicationTeamJob, args))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    JobSettings.j07(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => JobDriver.requireInputs(conf, HadoopKeys.J07Input, s.inputs),
        job => {
          job.setJarByClass(classOf[PublicationTeamJob])
          job.setInputFormatClass(classOf[TextInputFormat])
          s.inputs.foreach(p => FileInputFormat.addInputPath(job, p))
          job.setMapperClass(classOf[PublicationTeamMapper])
          job.setReducerClass(classOf[PublicationTeamReducer])
        },
        (_, fs, root) =>
          Vector(
            "inputs" -> ujson.Arr
              .from(s.inputs.map(p => ujson.Str(DblpExtractJob.qualified(conf, p)))),
            "outputs" -> ujson.Obj(
              "teams" -> TeamsDir,
              "authorPaper" -> AuthorPaperDir,
              "rejects" -> StageKeys.RejectsDir,
              "stats" -> StageKeys.StatsDir
            ),
            "teamStats" -> TeamStatsLine.reportJson(
              TeamStatsLine.readAll(fs, new Path(root, StageKeys.StatsDir), conf),
              "oversizeThreshold" -> ujson.Num(s.stage.oversizeThreshold)
            ),
            "notApplicable" -> ujson.Obj(
              "OVERSIZE_BLOCK" -> "blocking is J05, outside this job",
              "EMITTED_PAIR" -> "pair expansion is J08; J07 only reports PAIR_EXPANSION_POTENTIAL"
            )
          )
      )
    }

  def settings(conf: Configuration): StageSettings =
    JobSettings.j07(conf).fold(e => throw new IllegalStateException(e.mkString("; ")), _.stage)

  def provenance(s: StageSettings, work: WorkRecord): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      work.source,
      work.sourceRecordId,
      s.snapshot,
      s.runId,
      Producer,
      Some(TeamPolicy.Version),
      Vector(work.workId)
    )

  /** Why a valid work cannot be one team, if it cannot. */
  def mixedSource(work: WorkRecord): Option[String] =
    work.authors.find(a => a.source != work.source || a.sourceRecordId != work.sourceRecordId).map {
      a =>
        s"mention at position ${a.position} comes from ${a.source.wire} '${a.sourceRecordId}', " +
          s"the work from ${work.source.wire} '${work.sourceRecordId}'"
    }

  /**
   * The team and author-paper records of one work, or the validation errors. A work with no authors
   * gives no team (`Right(None)`).
   */
  def build(
      s: StageSettings,
      work: WorkRecord
  ): Either[Vector[String], Option[(MentionPublicationTeam, Vector[AuthorPaperRecord])]] =
    if (work.authors.isEmpty) Right(None)
    else {
      val prov = provenance(s, work)
      val ordered = work.authors.sortBy(_.position)
      val team = MentionPublicationTeam(
        SchemaVersions.MentionPublicationTeam.current,
        work.workId,
        work.source,
        work.sourceRecordId,
        work.year,
        ordered.map(_.mentionId),
        prov
      )
      val papers = ordered.map(m =>
        AuthorPaperRecord(
          SchemaVersions.AuthorPaperRecord.current,
          m.mentionId,
          work.workId,
          work.source,
          work.sourceRecordId,
          m.position,
          work.year,
          prov
        )
      )
      val errors = Wire.validate(team).left.toOption.getOrElse(Vector.empty) ++
        papers.flatMap(p => Wire.validate(p).left.toOption.getOrElse(Vector.empty))
      if (errors.nonEmpty) Left(StageRejects.describe(errors)) else Right(Some((team, papers)))
    }
}

final class PublicationTeamJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(PublicationTeamJob.Name, PublicationTeamJob.run(getConf))
}

/** J07 mapper: decodes a WorkRecord line and keys it by work ID. */
final class PublicationTeamMapper extends LineStageMapper {
  protected def jobName: String = PublicationTeamJob.Name
  protected def producer: String = PublicationTeamJob.Producer
  protected def group: String = PublicationTeamJob.Group
  protected def keyPath: String = "$.workId"
  protected def settingsOf(ctx: Ctx): StageSettings =
    PublicationTeamJob.settings(ctx.getConfiguration)
  protected def decode(line: String): Either[Vector[ValidationError], DecodedLine] =
    Wire
      .decode[WorkRecord](line)
      .map(w => DecodedLine(w.workId, w.source, w.sourceRecordId, w.provenance.snapshot))
}

/** J07 reducer: one work -> team and author-paper records (or a reject). */
final class PublicationTeamReducer extends LineStageReducer {
  protected def jobName: String = PublicationTeamJob.Name
  protected def producer: String = PublicationTeamJob.Producer
  protected def group: String = PublicationTeamJob.Group
  protected def reduceSideCounters: Vector[String] = PublicationTeamJob.reduceSide
  protected def settingsOf(ctx: Ctx): StageSettings =
    PublicationTeamJob.settings(ctx.getConfiguration)

  protected def process(ctx: Ctx, c: LineCandidate): Option[TeamStat] = {
    // The mapper already decoded and validated this line, so decoding cannot fail here.
    val work = Wire
      .decode[WorkRecord](c.payload)
      .fold(e => throw new IllegalStateException(e.toString), identity)
    def reject(code: String, reasons: Vector[String]): Option[TeamStat] = {
      rejectCandidate(
        ctx,
        c,
        code,
        reasons,
        Some(work.workId),
        Some(work.source),
        Some(work.sourceRecordId)
      )
      None
    }
    PublicationTeamJob.mixedSource(work) match {
      case Some(reason) => reject(StageRejectReason.MixedSourceTeam, Vector(reason))
      case None =>
        PublicationTeamJob.build(settings, work) match {
          case Left(reasons) => reject(StageRejectReason.SchemaFailure, reasons)
          case Right(None) =>
            inc(ctx, PublicationTeamJob.WorksWithoutAuthors)
            inc(ctx, J01Counters.teamSizeBucket(0))
            None
          case Right(Some((team, papers))) =>
            write(PublicationTeamJob.TeamsDir, Wire.encode(team))
            papers.foreach(p => write(PublicationTeamJob.AuthorPaperDir, Wire.encode(p)))
            val n = team.teamSize
            val pairs = PairExpansion.expectedPairCount(n)
            inc(ctx, PublicationTeamJob.AcceptedTeams)
            inc(ctx, PublicationTeamJob.AuthorPaperEmitted, papers.size.toLong)
            inc(ctx, J01Counters.teamSizeBucket(n))
            inc(ctx, PublicationTeamJob.PairExpansionPotential, pairs)
            if (team.year.isEmpty) inc(ctx, PublicationTeamJob.TeamsWithoutYear)
            if (n > settings.oversizeThreshold) inc(ctx, StageCounters.OversizeAuthorTeam)
            Some(TeamStat(team.sourceRecordId, team.workId, n, pairs))
        }
    }
  }
}
