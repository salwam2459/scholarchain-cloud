package scholarchain.hadoop.teams

import org.scalatest.funsuite.AnyFunSuite

class PairExpansionSpec extends AnyFunSuite {

  private def slots(ids: String*): Vector[TeamSlot] =
    ids.toVector.zipWithIndex.map { case (id, i) => TeamSlot(id, i + 1) }

  private def ids(e: Expansion): Vector[(String, Int, String, Int)] =
    e.pairs.map(p => (p.a.memberId, p.a.position, p.b.memberId, p.b.position))

  test("n * (n - 1) / 2 for small and very large n, without Int overflow") {
    assert(PairExpansion.expectedPairCount(0) == 0L)
    assert(PairExpansion.expectedPairCount(1) == 0L)
    assert(PairExpansion.expectedPairCount(2) == 1L)
    assert(PairExpansion.expectedPairCount(3) == 3L)
    assert(PairExpansion.expectedPairCount(100000) == 4999950000L)
  }

  test("one author: no pairs") {
    assert(PairExpansion.expand(slots("m:a")) == Expansion(Vector.empty, 0L))
  }

  test("two authors: exactly one pair, canonical order, positions kept") {
    assert(ids(PairExpansion.expand(slots("m:b", "m:a"))) == Vector(("m:a", 2, "m:b", 1)))
  }

  test("three authors: the three hand-checked pairs") {
    val e = PairExpansion.expand(slots("m:c", "m:a", "m:b"))
    assert(ids(e) == Vector(("m:a", 2, "m:c", 1), ("m:b", 3, "m:c", 1), ("m:a", 2, "m:b", 3)))
    assert(e.selfPairs == 0L)
  }

  test("a large team gives every unordered pair exactly once, canonical, without self pairs") {
    val n = 57
    val e = PairExpansion.expand(slots((1 to n).map(i => f"m:$i%03d")*))
    assert(e.pairs.size.toLong == PairExpansion.expectedPairCount(n))
    assert(e.pairs.forall(p => p.a.memberId.compareTo(p.b.memberId) < 0))
    assert(e.pairs.forall(p => p.a.memberId != p.b.memberId))
    val positionPairs = e.pairs.map(p => Set(p.a.position, p.b.position))
    assert(positionPairs.distinct.size == positionPairs.size)
    assert(positionPairs.toSet == (1 to n).combinations(2).map(_.toSet).toSet)
  }

  test("input order does not change the output") {
    val base = slots("m:d", "m:b", "m:a", "m:c")
    assert(PairExpansion.expand(base) == PairExpansion.expand(base.reverse))
  }

  test("duplicate member IDs: the self pair is dropped and counted, all other pairs remain") {
    val e = PairExpansion.expand(slots("r:x", "r:y", "r:x"))
    assert(e.selfPairs == 1L)
    assert(e.pairs.size.toLong == PairExpansion.expectedPairCount(3) - 1L)
    assert(ids(e) == Vector(("r:x", 1, "r:y", 2), ("r:x", 3, "r:y", 2)))
  }

  test("repeated author names are different mentions, so they still form their pair") {
    // Mention IDs differ by position even when the printed name repeats.
    val e = PairExpansion.expand(slots("mention:1", "mention:2", "mention:3"))
    assert(e.pairs.size == 3 && e.selfPairs == 0L)
  }

  test("slot positions must be distinct") {
    intercept[IllegalArgumentException] {
      PairExpansion.expand(Vector(TeamSlot("a", 1), TeamSlot("b", 1)))
    }
  }

  test("oversize policy: counted above the threshold, not expanded above the expansion cap") {
    val p = TeamSizePolicy(oversizeThreshold = 5, maxExpansionTeamSize = 8)
    assert(!p.isOversize(5) && p.isOversize(6))
    assert(p.mayExpand(8) && !p.mayExpand(9))
    intercept[IllegalArgumentException](TeamSizePolicy(5, 4))
    intercept[IllegalArgumentException](TeamSizePolicy(1, 4))
  }
}
