package scholarchain.tests.adversarial.teams

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.teams.{PairExpansion, TeamSizePolicy, TeamSlot}
import scholarchain.tests.adversarial.ErKit.*
import scholarchain.tests.hadoop.AdversarialSupport.*

/**
 * Phase 11, category 9 (first half): large-team pair expansion, end to end through the core
 * mention-level contracts that J07 and J08 write (`AdversarialGiantTeamSpec` covers the pure
 * expansion counts and the team-size policy boundaries).
 *
 * J08's `CoauthorPairExpansionJob.expand` takes Hadoop `StageSettings` (a Hadoop `Path`), which is
 * not on this suite's classpath, so the J08 step is reproduced from its documented parts:
 * `PairExpansion.expand` over the team's slots (1-based positions), then
 * `MentionPairCandidate.canonical` and `Wire.validate` for every pair.
 *
 * Requirements (modules/hadoop/docs/J07-J08-team-and-pairs.md; core MentionCollaboration scaladoc):
 *   - R-LT-1 a team of n mentions written by J07 validates, and expands into exactly n(n-1)/2
 *     valid, canonical, distinct `MentionPairCandidate` records whose positions match their mention
 *     IDs, up to and including the configured expansion cap.
 *   - R-LT-2 pair candidates carry the team size, so a consumer can recompute n(n-1)/2 per work;
 *     every member appears in exactly n - 1 pairs.
 *   - R-LT-3 a team record whose member list is reordered, has a gap, or repeats a mention is
 *     refused by core validation, so J08 never expands it with wrong positions.
 *   - R-LT-4 duplicate slot positions are refused by the expansion (no silent double counting).
 *   - R-LT-5 the pair count of the largest expandable team, and the would-be count of one above the
 *     cap, are exact and bounded by configuration.
 */
class LargeTeamPairExpansionSpec extends AnyFunSuite {

  private val threshold = confInt(OversizeThresholdKey)
  private val cap = confInt(MaxExpansionKey)
  private val teamPolicy = TeamSizePolicy(threshold, cap)

  private def team(key: String, n: Int): MentionPublicationTeam =
    MentionPublicationTeam(
      SchemaVersions.MentionPublicationTeam.current,
      right(WorkId.of(WorkIdNamespace.DblpKey, key)),
      SourceType.Dblp,
      key,
      Some(2020),
      (1 to n).map(p => right(MentionId.of(SourceType.Dblp, key, p))).toVector,
      prov(SourceType.Dblp, key)
    )

  /** J08 for one team, as documented: expansion, canonical candidate, validation. */
  private def j08(t: MentionPublicationTeam): (Vector[MentionPairCandidate], Vector[String]) = {
    val slots = t.memberMentionIds.zipWithIndex.map { case (m, i) => TeamSlot(m, i + 1) }
    val e = PairExpansion.expand(slots)
    assert(e.selfPairs == 0L)
    val built = e.pairs.map(p =>
      MentionPairCandidate
        .canonical(
          (p.a.memberId, p.a.position),
          (p.b.memberId, p.b.position),
          t.workId,
          t.source,
          t.sourceRecordId,
          t.year,
          t.teamSize,
          t.provenance
        )
        .left
        .map(Vector(_))
        .flatMap(c => Wire.validate(c).left.map(_.map(_.toString)))
    )
    (built.collect { case Right(c) => c }, built.collect { case Left(es) => es }.flatten)
  }

  test("R-LT-1: teams of 2, 3, threshold, threshold + 1, and the cap expand into valid pairs") {
    Vector(2, 3, threshold, threshold + 1, cap).distinct.foreach { n =>
      val t = team(s"journals/adv/Big$n", n)
      assert(Wire.validate(t).isRight, s"n=$n team")
      assert(teamPolicy.mayExpand(n), s"n=$n")
      val (pairs, errs) = j08(t)
      assert(errs.isEmpty, s"n=$n: ${errs.take(3)}")
      assert(pairs.size.toLong == n.toLong * (n - 1) / 2, s"n=$n")
      assert(pairs.forall(p => CoauthorPair.isCanonical(p.mentionA, p.mentionB)), s"n=$n")
      val keys = pairs.map(p => s"${p.mentionA}|${p.mentionB}|${p.workId}")
      assert(keys.distinct.size == keys.size, s"n=$n distinct export keys")
      assert(pairs.forall(_.teamSize == n), s"n=$n")
    }
  }

  test("R-LT-2: in a team at the cap every member is in exactly n - 1 pairs, positions intact") {
    val t = team("journals/adv/Cap", cap)
    val (pairs, _) = j08(t)
    val pos = t.memberMentionIds.zipWithIndex.map { case (m, i) => m -> (i + 1) }.toMap
    val degree = pairs
      .flatMap(p => Vector(p.mentionA, p.mentionB))
      .groupMapReduce(identity)(_ => 1)(_ + _)
    assert(degree.size == cap && degree.values.forall(_ == cap - 1))
    assert(pairs.forall(p => pos(p.mentionA) == p.positionA && pos(p.mentionB) == p.positionB))
    // A consumer recomputes the expected count per work from the records alone.
    val byWork = pairs.groupBy(_.workId)
    assert(byWork.forall { case (_, ps) =>
      ps.size.toLong == PairExpansion.expectedPairCount(ps.head.teamSize)
    })
  }

  test("R-LT-3: a reordered, gapped, or repeating team member list is refused by core") {
    val good = team("journals/adv/Bad", 5)
    val ids = good.memberMentionIds
    val reordered = good.copy(memberMentionIds = Vector(ids(1), ids(0)) ++ ids.drop(2))
    val gapped = good.copy(memberMentionIds = ids.patch(2, Nil, 1)) // positions 1, 2, 4, 5
    val repeated = good.copy(memberMentionIds = ids :+ ids(0))
    val foreign = good.copy(memberMentionIds =
      ids.updated(4, right(MentionId.of(SourceType.Dblp, "journals/adv/Other", 5)))
    )
    Vector(
      "reordered" -> reordered,
      "gapped" -> gapped,
      "repeated" -> repeated,
      "foreign" -> foreign
    )
      .foreach { case (label, t) =>
        assert(Wire.validate(t).isLeft, s"$label team accepted")
      }
    assert(Wire.validate(good.copy(memberMentionIds = Vector.empty)).isLeft, "empty team")
  }

  test("R-LT-4: duplicate slot positions are refused by the expansion") {
    val m = (1 to 3).map(p => right(MentionId.of(SourceType.Dblp, "journals/adv/Dup", p)))
    val refused = intercept[IllegalArgumentException] {
      PairExpansion.expand(Vector(TeamSlot(m(0), 1), TeamSlot(m(1), 2), TeamSlot(m(2), 2)))
    }
    assert(refused.getMessage.contains("slot positions must be distinct"))
  }

  test("R-LT-5: the expansion bound is exact at the cap and the would-be count above it") {
    assert(PairExpansion.expectedPairCount(cap) == cap.toLong * (cap - 1) / 2)
    assert(!teamPolicy.mayExpand(cap + 1))
    assert(PairExpansion.expectedPairCount(cap + 1) == PairExpansion.expectedPairCount(cap) + cap)
    // The largest team any single work can expand bounds the pairs one J08 reducer call writes.
    assert(PairExpansion.expectedPairCount(cap) <= Int.MaxValue.toLong)
    // A paper with 5000 authors (ATLAS-style) is far beyond the cap and is counted, not expanded.
    assert(!teamPolicy.mayExpand(5000) && teamPolicy.isOversize(5000))
    assert(PairExpansion.expectedPairCount(5000) == 12497500L)
  }
}
