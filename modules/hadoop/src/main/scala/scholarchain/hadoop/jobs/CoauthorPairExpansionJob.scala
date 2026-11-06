package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.{Configuration, Configured}
import org.apache.hadoop.fs.Path
import org.apache.hadoop.mapreduce.lib.input.{FileInputFormat, TextInputFormat}
import org.apache.hadoop.util.{Tool, ToolRunner}
import scholarchain.core.*
import scholarchain.hadoop.common.{
  HadoopKeys,
  J08Settings,
  JobDriver,
  JobResult,
  JobSettings,
  StageSettings
}
import scholarchain.hadoop.teams.{PairExpansion, TeamPolicy, TeamSizePolicy, TeamSlot}

/**
 * J08 CoauthorPairExpansionJob: J07 MentionPublicationTeam lines -> n * (n - 1) / 2
 * MentionPairCandidate records per team, under the oversize-team policy. Contract:
 * `modules/hadoop/docs/J07-J08-team-and-pairs.md`.
 */
object CoauthorPairExpansionJob {
  val Name = "j08-coauthor-pair-expansion"
  val Producer = "hadoop.j08-coauthor-pair-expansion"
  val Group = "scholarchain.j08"

  val PairsDir = "pair-candidates"
  val OversizeDir = "oversize-teams"

  // Reduce-side counters specific to J08
  val TeamsExpanded = "TEAMS_EXPANDED"
  val TeamsWithoutPairs = "TEAMS_WITHOUT_PAIRS"
  val EmittedPair = "EMITTED_PAIR"
  val SelfPairsDropped = "SELF_PAIRS_DROPPED"
  val OversizeTeamNotExpanded = "OVERSIZE_TEAM_NOT_EXPANDED"
  val PairsNotExpanded = "PAIRS_NOT_EXPANDED"
  val PairExpansionPotential = "PAIR_EXPANSION_POTENTIAL"
  val PairsWithoutYear = "PAIRS_WITHOUT_YEAR"

  val reduceSide: Vector[String] = Vector(
    TeamsExpanded,
    TeamsWithoutPairs,
    EmittedPair,
    SelfPairsDropped,
    OversizeTeamNotExpanded,
    PairsNotExpanded,
    PairExpansionPotential,
    PairsWithoutYear,
    StageCounters.reject(StageRejectReason.SchemaFailure),
    StageCounters.reject(StageRejectReason.DuplicateKeyConflict)
  )

  def main(args: Array[String]): Unit =
    sys.exit(ToolRunner.run(new Configuration(), new CoauthorPairExpansionJob, args))

  def run(conf: Configuration): Either[Vector[String], JobResult] =
    JobSettings.j08(conf).flatMap { s =>
      JobDriver.run(
        conf,
        s.stage,
        Name,
        () => JobDriver.requireInputs(conf, HadoopKeys.J08Input, s.inputs),
        job => {
          job.setJarByClass(classOf[CoauthorPairExpansionJob])
          job.setInputFormatClass(classOf[TextInputFormat])
          s.inputs.foreach(p => FileInputFormat.addInputPath(job, p))
          job.setMapperClass(classOf[PairExpansionMapper])
          job.setReducerClass(classOf[PairExpansionReducer])
        },
        (_, fs, root) =>
          Vector(
            "inputs" -> ujson.Arr
              .from(s.inputs.map(p => ujson.Str(DblpExtractJob.qualified(conf, p)))),
            "outputs" -> ujson.Obj(
              "pairCandidates" -> PairsDir,
              "oversizeTeams" -> OversizeDir,
              "rejects" -> StageKeys.RejectsDir,
              "stats" -> StageKeys.StatsDir
            ),
            "teamStats" -> TeamStatsLine.reportJson(
              TeamStatsLine.readAll(fs, new Path(root, StageKeys.StatsDir), conf),
              "scope" -> ujson.Str("expanded teams only; maxTeam* is the largest expanded team"),
              "oversizeThreshold" -> ujson.Num(s.stage.oversizeThreshold),
              "maxExpansionTeamSize" -> ujson.Num(s.maxExpansionTeamSize)
            ),
            "notApplicable" -> ujson.Obj(
              "OVERSIZE_BLOCK" -> "blocking is J05, outside this job"
            )
          )
      )
    }

  def settings(conf: Configuration): J08Settings =
    JobSettings.j08(conf).fold(e => throw new IllegalStateException(e.mkString("; ")), identity)

  def provenance(s: StageSettings, team: MentionPublicationTeam): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      team.source,
      team.sourceRecordId,
      s.snapshot,
      s.runId,
      Producer,
      Some(TeamPolicy.Version),
      Vector(team.workId)
    )

  /**
   * Every pair candidate of one team, in [[PairExpansion]] order, or the validation errors. Slots
   * are the team's real author positions (1-based), as core's mention-ID check requires.
   */
  def expand(
      s: StageSettings,
      team: MentionPublicationTeam
  ): Either[Vector[String], (Vector[MentionPairCandidate], Long)] = {
    val slots = team.memberMentionIds.zipWithIndex.map { case (m, i) => TeamSlot(m, i + 1) }
    val e = PairExpansion.expand(slots)
    val prov = provenance(s, team)
    val built = e.pairs.map(p =>
      MentionPairCandidate
        .canonical(
          (p.a.memberId, p.a.position),
          (p.b.memberId, p.b.position),
          team.workId,
          team.source,
          team.sourceRecordId,
          team.year,
          team.teamSize,
          prov
        )
        .left
        .map(Vector(_))
        .flatMap(c => Wire.validate(c).left.map(StageRejects.describe))
    )
    val errors = built.collect { case Left(es) => es }.flatten
    if (errors.nonEmpty) Left(errors)
    else Right((built.collect { case Right(c) => c }, e.selfPairs))
  }
}

final class CoauthorPairExpansionJob extends Configured with Tool {
  override def run(args: Array[String]): Int =
    StageTool.report(CoauthorPairExpansionJob.Name, CoauthorPairExpansionJob.run(getConf))
}

/** J08 mapper: decodes a MentionPublicationTeam line and keys it by work ID. */
final class PairExpansionMapper extends LineStageMapper {
  protected def jobName: String = CoauthorPairExpansionJob.Name
  protected def producer: String = CoauthorPairExpansionJob.Producer
  protected def group: String = CoauthorPairExpansionJob.Group
  protected def keyPath: String = "$.workId"
  protected def settingsOf(ctx: Ctx): StageSettings =
    CoauthorPairExpansionJob.settings(ctx.getConfiguration).stage
  protected def decode(line: String): Either[Vector[ValidationError], DecodedLine] =
    Wire
      .decode[MentionPublicationTeam](line)
      .map(t => DecodedLine(t.workId, t.source, t.sourceRecordId, t.provenance.snapshot))
}

/** J08 reducer: one team -> its pair candidates, or an oversize-team record, or a reject. */
final class PairExpansionReducer extends LineStageReducer {
  import CoauthorPairExpansionJob.*

  private var policy: TeamSizePolicy = null

  protected def jobName: String = Name
  protected def producer: String = Producer
  protected def group: String = Group
  protected def reduceSideCounters: Vector[String] = reduceSide
  protected def settingsOf(ctx: Ctx): StageSettings = {
    val s = CoauthorPairExpansionJob.settings(ctx.getConfiguration)
    policy = TeamSizePolicy(s.stage.oversizeThreshold, s.maxExpansionTeamSize)
    s.stage
  }

  protected def process(ctx: Ctx, c: LineCandidate): Option[TeamStat] = {
    val team = Wire
      .decode[MentionPublicationTeam](c.payload)
      .fold(e => throw new IllegalStateException(e.toString), identity)
    val n = team.teamSize
    val potential = PairExpansion.expectedPairCount(n)
    inc(ctx, PairExpansionPotential, potential)
    inc(ctx, J01Counters.teamSizeBucket(n))
    if (policy.isOversize(n)) inc(ctx, StageCounters.OversizeAuthorTeam)
    if (!policy.mayExpand(n)) {
      inc(ctx, OversizeTeamNotExpanded)
      inc(ctx, PairsNotExpanded, potential)
      write(
        OversizeDir,
        upickle.default.write(
          OversizeTeam(
            OversizeTeam.SchemaVersion,
            team.workId,
            team.sourceRecordId,
            n,
            policy.maxExpansionTeamSize,
            potential,
            provenance(settings, team)
          )
        )
      )
      None
    } else
      expand(settings, team) match {
        case Left(reasons) =>
          rejectCandidate(
            ctx,
            c,
            StageRejectReason.SchemaFailure,
            reasons,
            Some(team.workId),
            Some(team.source),
            Some(team.sourceRecordId)
          )
          None
        case Right((pairs, selfPairs)) =>
          pairs.foreach(p => write(PairsDir, Wire.encode(p)))
          inc(ctx, TeamsExpanded)
          if (pairs.isEmpty) inc(ctx, TeamsWithoutPairs)
          inc(ctx, EmittedPair, pairs.size.toLong)
          inc(ctx, SelfPairsDropped, selfPairs)
          if (team.year.isEmpty) inc(ctx, PairsWithoutYear, pairs.size.toLong)
          Some(TeamStat(team.sourceRecordId, team.workId, n, pairs.size.toLong))
      }
  }
}
