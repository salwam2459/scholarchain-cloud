package scholarchain.hadoop.jobs

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
import scholarchain.core.Provenance
import upickle.default.{macroRW, ReadWriter}

/** One team's size and pair expansion. */
final case class TeamStat(
    sourceRecordId: String,
    workId: String,
    authorCount: Int,
    pairExpansion: Long
)

object TeamStat {
  implicit val rw: ReadWriter[TeamStat] = macroRW

  /** The larger team; on equal size, the smaller source record ID (total, order independent). */
  def max(a: TeamStat, b: TeamStat): TeamStat =
    if (a.authorCount != b.authorCount) (if (a.authorCount > b.authorCount) a else b)
    else if (a.sourceRecordId.compareTo(b.sourceRecordId) <= 0) a
    else b
}

/**
 * One line of a job's `stats/` output per reducer (schema `hadoop-team-stats-v1`): how many teams
 * the reducer handled and the largest one. The driver merges the lines into the counters report.
 */
final case class TeamStatsLine(
    schemaVersion: String,
    job: String,
    runId: String,
    snapshot: String,
    teams: Long,
    maxTeam: Option[TeamStat]
)

object TeamStatsLine {
  val SchemaVersion = "hadoop-team-stats-v1"
  implicit val rw: ReadWriter[TeamStatsLine] = macroRW

  def readAll(fs: FileSystem, dir: Path, conf: Configuration): Vector[TeamStatsLine] =
    OutputFiles.readDir(fs, dir, conf).map(l => upickle.default.read[TeamStatsLine](l))

  /** `teamStats` object of a counters report. */
  def reportJson(lines: Vector[TeamStatsLine], extra: (String, ujson.Value)*): ujson.Value = {
    val max = lines.flatMap(_.maxTeam).reduceOption(TeamStat.max)
    ujson.Obj.from(
      Vector[(String, ujson.Value)](
        "teams" -> ujson.Num(lines.map(_.teams).sum.toDouble),
        "maxTeamSize" -> max.map(t => ujson.Num(t.authorCount)).getOrElse(ujson.Null),
        "maxTeamSourceRecordId" -> max.map(t => ujson.Str(t.sourceRecordId)).getOrElse(ujson.Null),
        "maxTeamWorkId" -> max.map(t => ujson.Str(t.workId)).getOrElse(ujson.Null),
        "largestPairExpansion" ->
          max.map(t => ujson.Num(t.pairExpansion.toDouble)).getOrElse(ujson.Null)
      ) ++ extra
    )
  }
}

/**
 * A rejected input line of J07 or J08 (schema `hadoop-stage-reject-v1`, written under
 * `rejects/schema=hadoop-stage-reject-v1/`). `excerpt` is the bounded input line, kept as data.
 */
final case class StageReject(
    schemaVersion: String,
    job: String,
    reasonCode: String,
    reasons: Vector[String],
    workId: Option[String],
    sourceRecordId: Option[String],
    inputFile: String,
    byteOffset: Long,
    excerpt: String,
    provenance: Provenance
)

object StageReject {
  val SchemaVersion = "hadoop-stage-reject-v1"
  implicit val rw: ReadWriter[StageReject] = macroRW
}

/**
 * A team J08 did not expand because it has more authors than
 * `scholarchain.hadoop.team.max-expansion-size` (schema `oversize-team-v1`, output
 * `oversize-teams/`). `pairsNotExpanded` is n * (n - 1) / 2.
 */
final case class OversizeTeam(
    schemaVersion: String,
    workId: String,
    sourceRecordId: String,
    teamSize: Int,
    maxExpansionTeamSize: Int,
    pairsNotExpanded: Long,
    provenance: Provenance
)

object OversizeTeam {
  val SchemaVersion = "oversize-team-v1"
  implicit val rw: ReadWriter[OversizeTeam] = macroRW
}

/**
 * J07 and J08 map-output value: one decoded upstream line and where it came from. The payload is
 * the line exactly as read, so two identical lines are duplicates and two different lines with one
 * work ID are a conflict. Internal.
 */
final case class LineCandidate(payload: String, inputFile: String, byteOffset: Long)

object LineCandidate {
  implicit val rw: ReadWriter[LineCandidate] = macroRW
}
