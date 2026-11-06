package scholarchain.hadoop.jobs

import scholarchain.core.{Provenance, Venue, WorkRecord}
import upickle.default.{macroRW, ReadWriter}

/**
 * One rejected DBLP input record (reject output schema `dblp-reject-v1`, written under
 * `rejects/schema=dblp-reject-v1/`). The excerpt is untrusted source text kept as data, bounded by
 * `scholarchain.hadoop.reject.excerpt-chars`. `byteOffset` is the record's offset in the file (in
 * the decompressed stream for compressed input), or -1 when it is unknown.
 */
final case class DblpReject(
    schemaVersion: String,
    reasonCode: String,
    reasons: Vector[String],
    dblpKey: Option[String],
    element: String,
    inputFile: String,
    byteOffset: Long,
    recordBytes: Long,
    excerpt: String,
    provenance: Provenance
)

object DblpReject {
  val SchemaVersion = "dblp-reject-v1"
  implicit val rw: ReadWriter[DblpReject] = macroRW
}

/**
 * J01 map-output value for a work (`W|<dblp key>`): the normalized WorkRecord plus where it came
 * from. Duplicate detection compares only `work`, so the same record read twice is a duplicate, not
 * a conflict. Internal to J01 (never written as a job output).
 */
final case class WorkCandidate(
    work: WorkRecord,
    element: String,
    inputFile: String,
    byteOffset: Long,
    recordBytes: Long
)

object WorkCandidate {
  implicit val rw: ReadWriter[WorkCandidate] = macroRW
}

/**
 * J01 map-output value for a venue (`V|<venue ID>`): a venue as seen on `count` works. Internal.
 */
final case class VenueTally(venue: Venue, count: Long)

object VenueTally {
  implicit val rw: ReadWriter[VenueTally] = macroRW
}

/** The largest author team one reducer saw (ties broken by the smaller dblp key). */
final case class TeamStat(dblpKey: String, workId: String, authorCount: Int, pairExpansion: Long)

object TeamStat {
  implicit val rw: ReadWriter[TeamStat] = macroRW

  /** The larger team; on equal size, the smaller key (a total, order-independent choice). */
  def max(a: TeamStat, b: TeamStat): TeamStat =
    if (a.authorCount != b.authorCount) (if (a.authorCount > b.authorCount) a else b)
    else if (a.dblpKey.compareTo(b.dblpKey) <= 0) a
    else b
}

/** One line of J01's `stats/` output per reducer (schema `j01-team-stats-v1`). */
final case class J01ReducerStats(
    schemaVersion: String,
    runId: String,
    snapshot: String,
    worksAccepted: Long,
    maxTeam: Option[TeamStat]
)

object J01ReducerStats {
  val SchemaVersion = "j01-team-stats-v1"
  implicit val rw: ReadWriter[J01ReducerStats] = macroRW
}
