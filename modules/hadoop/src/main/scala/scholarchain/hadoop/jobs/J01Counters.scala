package scholarchain.hadoop.jobs

import org.apache.hadoop.mapreduce.TaskInputOutputContext
import scholarchain.hadoop.dblp.{FieldIssue, RejectReason, SkipReason}

/**
 * J01 counter names (group [[J01Counters.Group]]). Each task registers every name at setup, so the
 * counters report always lists all of them, zeros included.
 *
 * Mapping to the required operational counters: input = INPUT_RECORDS, accepted = ACCEPTED_WORKS,
 * rejected = REJECTED_RECORDS, duplicate = DUPLICATE_RECORDS, conflict = CONFLICT_KEYS, oversize
 * author team = OVERSIZE_AUTHOR_TEAM, missing key = REJECT_MISSING_KEY, schema failure =
 * REJECT_SCHEMA_FAILURE (every reject reason has a REJECT_<reason> counter). Oversize block (J05)
 * and emitted pair (J08) do not apply to J01; the report says so explicitly.
 */
object J01Counters {
  val Group = "scholarchain.j01"

  // Map side
  val InputRecords = "INPUT_RECORDS"
  val MapAccepted = "MAP_ACCEPTED"
  val SkippedElement: String = SkipReason.ElementNotSelected
  val SkippedKeyPrefix: String = SkipReason.KeyPrefixNotSelected
  val MapRejected = "MAP_REJECTED"

  // Reduce side
  val AcceptedWorks = "ACCEPTED_WORKS"
  val AuthorMentionsEmitted = "AUTHOR_MENTIONS_EMITTED"
  val VenuesEmitted = "VENUES_EMITTED"
  val WorkLinksEmitted = "WORK_LINKS_EMITTED"
  val VenueNameVariants = "VENUE_NAME_VARIANTS"
  val RejectedRecords = "REJECTED_RECORDS"
  val DuplicateRecords = "DUPLICATE_RECORDS"
  val ConflictKeys = "CONFLICT_KEYS"
  val OversizeAuthorTeam = "OVERSIZE_AUTHOR_TEAM"
  val PairExpansionPotential = "PAIR_EXPANSION_POTENTIAL"

  /** Team-size histogram buckets: (inclusive lower bound, label). Labels, not thresholds. */
  val TeamSizeBuckets: Vector[(Int, String)] = Vector(
    0 -> "TEAM_SIZE_0",
    1 -> "TEAM_SIZE_1",
    2 -> "TEAM_SIZE_2",
    3 -> "TEAM_SIZE_3",
    4 -> "TEAM_SIZE_4_5",
    6 -> "TEAM_SIZE_6_10",
    11 -> "TEAM_SIZE_11_20",
    21 -> "TEAM_SIZE_21_50",
    51 -> "TEAM_SIZE_51_100",
    101 -> "TEAM_SIZE_101_500",
    501 -> "TEAM_SIZE_501_1000",
    1001 -> "TEAM_SIZE_GT_1000"
  )

  def teamSizeBucket(n: Int): String = TeamSizeBuckets.filter(_._1 <= n).last._2

  def rejectCounter(reason: String): String = s"REJECT_$reason"

  val mapSide: Vector[String] =
    Vector(InputRecords, MapAccepted, SkippedElement, SkippedKeyPrefix, MapRejected) ++
      RejectReason.all.map(rejectCounter) ++ FieldIssue.all

  val reduceSide: Vector[String] = Vector(
    AcceptedWorks,
    AuthorMentionsEmitted,
    VenuesEmitted,
    WorkLinksEmitted,
    VenueNameVariants,
    RejectedRecords,
    DuplicateRecords,
    ConflictKeys,
    OversizeAuthorTeam,
    PairExpansionPotential
  ) ++ TeamSizeBuckets.map(_._2)

  val all: Vector[String] = (mapSide ++ reduceSide).distinct

  /** Per-input counters (group [[InputGroup]]): index i is the i-th configured input path. */
  val InputGroup = "scholarchain.j01.inputs"
  def inputRecords(i: Int): String = f"INPUT_$i%02d_RECORDS"
  def inputAccepted(i: Int): String = f"INPUT_$i%02d_MAP_ACCEPTED"

  def register(ctx: TaskInputOutputContext[?, ?, ?, ?], names: Vector[String]): Unit =
    names.foreach(n => ctx.getCounter(Group, n).increment(0L))

  def inc(ctx: TaskInputOutputContext[?, ?, ?, ?], name: String, by: Long = 1L): Unit =
    ctx.getCounter(Group, name).increment(by)
}
