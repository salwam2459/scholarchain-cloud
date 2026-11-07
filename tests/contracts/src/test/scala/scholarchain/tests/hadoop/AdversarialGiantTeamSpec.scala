package scholarchain.tests.hadoop

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.teams.{PairExpansion, TeamSizePolicy, TeamSlot}
import scholarchain.tests.hadoop.AdversarialSupport.*

/**
 * Giant author teams against the J07/J08 team-size policy and pair expansion.
 *
 * Requirements covered (Phase 4 work order, modules/hadoop/docs/J07-J08-team-and-pairs.md):
 *   - R-GT-1 "A paper with n authors generates n * (n - 1) / 2 candidate pairs before duplicates
 *     are consolidated", canonical (`mentionA < mentionB`), positions move with their mentions.
 *   - R-GT-2 `TeamSizePolicy(oversize-threshold, max-expansion-size)`: n > threshold is
 *     OVERSIZE_AUTHOR_TEAM; n > cap is not expanded, and PAIRS_NOT_EXPANDED += n(n-1)/2.
 *   - R-GT-3 J01 keeps giant teams (they are counted, not rejected), with positions 1..n.
 *
 * Thresholds come from `modules/hadoop/conf/local-bounded.xml`. The J08 reducer's counters and the
 * `oversize-teams/` output need the Hadoop runtime and are not exercised here (see the report).
 */
class AdversarialGiantTeamSpec extends AnyFunSuite {

  private val threshold = confInt(OversizeThresholdKey)
  private val cap = confInt(MaxExpansionKey)
  private val policy = TeamSizePolicy(threshold, cap)

  private def slots(key: String, n: Int): Vector[TeamSlot] =
    (1 to n).map(p => TeamSlot(MentionId.of(SourceType.Dblp, key, p).toOption.get, p)).toVector

  /** Checks every R-GT-1 property of one expansion and returns the pair count. */
  private def checkExpansion(key: String, n: Int): Long = {
    val s = slots(key, n)
    val e = PairExpansion.expand(s)
    val byId = s.map(t => t.memberId -> t.position).toMap
    assert(e.selfPairs == 0L, s"n=$n")
    assert(e.pairs.size.toLong == n.toLong * (n - 1) / 2, s"n=$n")
    assert(e.pairs.size.toLong == PairExpansion.expectedPairCount(n), s"n=$n")
    assert(
      e.pairs.forall(p => CoauthorPair.isCanonical(p.a.memberId, p.b.memberId)),
      s"n=$n canonical"
    )
    assert(
      e.pairs.forall(p => byId(p.a.memberId) == p.a.position && byId(p.b.memberId) == p.b.position),
      s"n=$n"
    )
    assert(
      e.pairs.map(p => (p.a.memberId, p.b.memberId)).distinct.size == e.pairs.size,
      s"n=$n distinct"
    )
    if (n >= 2) {
      val degree = e.pairs
        .flatMap(p => Vector(p.a.memberId, p.b.memberId))
        .groupMapReduce(identity)(_ => 1)(_ + _)
      assert(degree.size == n && degree.values.forall(_ == n - 1), s"n=$n each member in n-1 pairs")
    }
    e.pairs.size.toLong
  }

  test("R-GT-2: the configured threshold and cap are coherent (cap >= threshold >= 2)") {
    assert(threshold >= 2 && cap >= threshold)
  }

  test("R-GT-2: policy boundaries sit exactly at the configured threshold and cap") {
    assert(!policy.isOversize(threshold) && policy.isOversize(threshold + 1))
    assert(policy.mayExpand(cap) && !policy.mayExpand(cap + 1))
    assert(policy.mayExpand(threshold + 1), "oversize but under the cap is still expanded")
    assert(
      intercept[IllegalArgumentException](TeamSizePolicy(threshold, threshold - 1)).getMessage
        .contains("maxExpansionTeamSize")
    )
  }

  test("R-GT-1: hand-checkable and boundary team sizes give exactly n(n-1)/2 canonical pairs") {
    val sizes = Vector(0, 1, 2, 3, 4, 7, threshold, threshold + 1)
    val counts = sizes.map(n => checkExpansion(s"journals/adv/Team$n", n))
    assert(counts.take(6) == Vector(0L, 0L, 1L, 3L, 6L, 21L))
    assert(counts(6) == threshold.toLong * (threshold - 1) / 2)
  }

  test("R-GT-1: a team exactly at the expansion cap is fully expanded") {
    assert(policy.mayExpand(cap))
    assert(checkExpansion("journals/adv/AtCap", cap) == cap.toLong * (cap - 1) / 2)
  }

  test("R-GT-2: a team one above the cap is not expanded; its would-be pairs are n(n-1)/2") {
    val n = cap + 1
    assert(policy.isOversize(n) && !policy.mayExpand(n))
    assert(PairExpansion.expectedPairCount(n) == n.toLong * (n - 1) / 2)
  }

  test("R-GT-1: pair counts never overflow, even for teams beyond Int pair range") {
    assert(PairExpansion.expectedPairCount(65536) == 2147450880L)
    assert(PairExpansion.expectedPairCount(65537) == 2147516416L)
    assert(PairExpansion.expectedPairCount(Int.MaxValue) == 2305843005992468481L)
    assert(PairExpansion.expectedPairCount(-5) == 0L)
  }

  test("R-GT-1: slot input order does not change the expansion (deterministic output)") {
    val s = slots("journals/adv/Order", 60)
    val expected = PairExpansion.expand(s)
    val rnd = new scala.util.Random(8L)
    (1 to 5).foreach(_ => assert(PairExpansion.expand(rnd.shuffle(s)) == expected))
  }

  test(
    "R-GT-1: a giant team of one repeated name still yields n(n-1)/2 pairs (mention IDs differ)"
  ) {
    val n = threshold + 1
    val key = "journals/adv/SameName"
    val a = accepted(
      article(
        key,
        authors(Vector.fill(n)("Wei Wang")) + "<title>Same name team.</title><year>2020</year>"
      )
    )
    assert(a.issues.contains("DUPLICATE_AUTHOR_NAME"))
    val e = PairExpansion.expand(a.work.authors.map(m => TeamSlot(m.mentionId, m.position)))
    assert(e.selfPairs == 0L && e.pairs.size.toLong == n.toLong * (n - 1) / 2)
  }

  test("R-GT-1: identity-level duplicates become self pairs and are dropped, not emitted") {
    // After entity resolution two slots can carry one member; the pair rule rejects self pairs.
    val s = Vector(TeamSlot("r:a", 1), TeamSlot("r:b", 2), TeamSlot("r:a", 3), TeamSlot("r:c", 4))
    val e = PairExpansion.expand(s)
    assert(e.selfPairs == 1L)
    assert(e.pairs.size == 5)
    assert(e.pairs.forall(p => p.a.memberId < p.b.memberId))
    assert(
      intercept[IllegalArgumentException](
        PairExpansion.expand(Vector(TeamSlot("x", 1), TeamSlot("y", 1)))
      ) != null
    )
  }

  test("R-GT-3: J01 keeps a team one above the cap with positions 1..n and distinct mention IDs") {
    val n = cap + 1
    val key = "journals/adv/Giant"
    val names = (1 to n).map(i => s"Author Number$i")
    val a = accepted(
      article(key, authors(names) + "<title>A giant collaboration.</title><year>2021</year>")
    )
    assert(a.work.authors.size == n)
    assert(a.work.authors.map(_.position) == (1 to n).toVector)
    assert(a.work.authors.map(_.mentionId).distinct.size == n)
    assert(a.work.authors.map(_.mentionId) == slots(key, n).map(_.memberId))
    assert(Wire.validate(a.work).isRight)
  }
}
