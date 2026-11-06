package scholarchain.hadoop.teams

import scholarchain.core.CoauthorPair

/** One author slot of a work: a member ID (for example a mention ID) and its 1-based position. */
final case class TeamSlot(memberId: String, position: Int)

/**
 * One unordered pair of slots of one work, in canonical order: `a.memberId` sorts strictly before
 * `b.memberId` (core's [[CoauthorPair]] rule), and each position stays with its member.
 */
final case class SlotPair(a: TeamSlot, b: TeamSlot)

/** The result of expanding one team. `selfPairs` counts slot pairs dropped as equal member IDs. */
final case class Expansion(pairs: Vector[SlotPair], selfPairs: Long)

/**
 * Coauthor pair expansion for one work (the algorithm of J08, independent of the record contract).
 *
 * A team of n slots yields every unordered pair of distinct slots: n * (n - 1) / 2 pairs before any
 * consolidation. Pairs are canonicalized with [[CoauthorPair.canonical]], so the same two members
 * always give the same (a, b) order whatever their author order. Two slots that carry the same
 * member ID cannot form a pair (core rejects self pairs); they are counted in `selfPairs` instead.
 * Mention IDs are distinct per position, so for mention-level teams `selfPairs` is always 0 and a
 * name that appears twice on one paper still yields its pair; identity-level self pairs are dropped
 * later, after entity resolution.
 *
 * Output order is deterministic: slots are taken in ascending position order and pairs are emitted
 * as (i, j) with i < j in that order.
 */
object PairExpansion {

  /** n * (n - 1) / 2 as a Long (no Int overflow for any Int n >= 0). */
  def expectedPairCount(n: Int): Long =
    if (n < 2) 0L else n.toLong * (n.toLong - 1L) / 2L

  def expand(slots: Vector[TeamSlot]): Expansion = {
    val ordered = slots.sortBy(_.position)
    val positions = ordered.map(_.position)
    require(positions.distinct.size == positions.size, "slot positions must be distinct")
    val out = Vector.newBuilder[SlotPair]
    var selfPairs = 0L
    var i = 0
    while (i < ordered.size) {
      var j = i + 1
      while (j < ordered.size) {
        val x = ordered(i)
        val y = ordered(j)
        CoauthorPair.canonical(x.memberId, y.memberId) match {
          case Left(_) => selfPairs += 1
          case Right((first, _)) =>
            out += (if (first == x.memberId) SlotPair(x, y) else SlotPair(y, x))
        }
        j += 1
      }
      i += 1
    }
    Expansion(out.result(), selfPairs)
  }
}

/**
 * The oversize-team policy (thresholds come from job configuration, never from code).
 *
 *   - `oversizeThreshold`: a team with more authors than this is counted as OVERSIZE_AUTHOR_TEAM
 *     and reported (work key, author count, pair count) in the job's team statistics.
 *   - `maxExpansionTeamSize`: a team with more authors than this is not expanded at all; it is
 *     written to the oversize-team side output with its would-be pair count, so the quadratic blow
 *     up is bounded and still auditable. It must be >= `oversizeThreshold`.
 */
final case class TeamSizePolicy(oversizeThreshold: Int, maxExpansionTeamSize: Int) {
  require(oversizeThreshold >= 2, "oversizeThreshold must be >= 2")
  require(
    maxExpansionTeamSize >= oversizeThreshold,
    "maxExpansionTeamSize must be >= oversizeThreshold"
  )

  def isOversize(teamSize: Int): Boolean = teamSize > oversizeThreshold
  def mayExpand(teamSize: Int): Boolean = teamSize <= maxExpansionTeamSize
}

/** Version of the team and pair rules applied by J07 and J08 (recorded in provenance). */
object TeamPolicy {
  val Version = "hadoop-team-v1"
}
