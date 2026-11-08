package scholarchain.tests.hadoop

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.matching.{Blocking, BlockMember}
import scholarchain.core.normalization.TextNormalization
import scholarchain.hadoop.teams.PairExpansion
import scholarchain.tests.hadoop.AdversarialSupport.*

/**
 * Common names and common titles against the J05 blocking keys and the documented block bound.
 *
 * Requirements covered (modules/hadoop/docs/J05-J06-blocking-candidates.md, "Oversize policy"):
 *   - R-CN-1 "Prevent pathological common-name or title blocks from overwhelming reducers": a key
 *     with more distinct members than `block.max-size` is an oversize block, and its members are
 *     compared only through their narrower level-1 (fallback) keys.
 *   - R-CN-2 "A member whose every key is oversize gets no candidate"; J06 "expands at most
 *     max-size * (max-size - 1) / 2 pairs per block".
 *   - R-CN-3 coauthor fallback keys: at most `block.max-coauthor-keys`, none for teams above
 *     `team.oversize-threshold`.
 *
 * The J05 reducer's streaming bound, the `oversize-blocks/` output, the OVERSIZE_BLOCK counters,
 * and J06's refusal to expand an oversize block need the Hadoop runtime and are not exercised here
 * (see the test report: BLOCKED-ON build-engineer).
 */
class AdversarialCommonNameSpec extends AnyFunSuite {

  private val maxSize = confInt(BlockMaxSizeKey)
  private val maxCoauthorKeys = confInt(MaxCoauthorKeysKey)
  private val oversizeTeam = confInt(OversizeThresholdKey)

  private def mention(
      i: Int,
      raw: String,
      year: Option[Int],
      venue: Option[String],
      coauthors: Vector[String],
      teamSize: Int
  ): BlockMember =
    BlockMember(
      f"mention:adv:$i%05d",
      Blocking.MentionFamily,
      "DBLP",
      f"work:adv:$i%05d",
      TextNormalization.normalizeName(raw),
      "",
      year,
      venue,
      coauthors.map(TextNormalization.normalizeName).sorted,
      None,
      None,
      teamSize
    )

  /** key -> distinct member entity IDs, as the J05 reducer groups them. */
  private def groups(members: Vector[BlockMember]): Map[Blocking.Key, Set[String]] =
    members
      .flatMap(m => Blocking.mentionKeys(m, maxCoauthorKeys, oversizeTeam).map(_ -> m.entityId))
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.toSet)
      .toMap

  test("R-CN-1: the configured bounds are the documented local values and are coherent") {
    assert(maxSize >= 2, "block.max-size must be >= 2 (J05 contract)")
    assert(maxCoauthorKeys >= 0)
    assert(oversizeTeam >= 2)
    assert(PairExpansion.expectedPairCount(maxSize) == maxSize.toLong * (maxSize - 1) / 2)
  }

  test("R-CN-1: spelling variants of a common name all fall into one level-0 block key") {
    val variants = Vector(
      "Wei Wang",
      "WEI WANG",
      "Wei  Wang 0001",
      "Wei Wang 0042",
      "Ｗｅｉ Ｗａｎｇ",
      "Wéi Wáng",
      "wei-wang"
    )
    val keys = variants.map(v =>
      Blocking.mentionKeys(
        mention(0, v, None, None, Vector.empty, 1),
        maxCoauthorKeys,
        oversizeTeam
      )
    )
    assert(
      keys.map(_.filter(_.level == 0).map(_.key)).distinct == Vector(Vector("M0|wang|w")),
      keys
    )
  }

  test(
    "R-CN-1: max-size + 50 'Wei Wang' mentions overflow the level-0 key; fallbacks stay bounded"
  ) {
    val n = maxSize + 50
    val venues = (0 until 12).map(v => s"venue:adv:$v").toVector
    val members = (0 until n).map { i =>
      mention(
        i,
        f"Wei Wang ${i % 9999 + 1}%04d",
        Some(1990 + (i % 35)), // seven five-year buckets
        Some(venues(i % venues.size)),
        Vector(s"Coauthor Number$i", s"Shared Lab${i % 40}"),
        3
      )
    }.toVector
    val g = groups(members)
    val m0 = g(Blocking.Key("M0|wang|w", 0))
    assert(m0.size == n, "every homonym-numbered Wei Wang shares M0|wang|w")
    assert(m0.size > maxSize, "the common-name level-0 block is oversize")
    val level1 = g.filter(_._1.level == 1)
    val tooBig = level1.filter(_._2.size > maxSize)
    assert(
      tooBig.isEmpty,
      s"fallback keys over the bound: ${tooBig.map { case (k, v) => k.key -> v.size }}"
    )
    // Every member keeps at least one level-1 key, so the oversize M0 block loses nobody.
    val covered = level1.values.flatten.toSet
    assert(covered == members.map(_.entityId).toSet)
    // Members are split by year bucket, venue, and coauthor; the largest fallback is a venue or year.
    assert(level1.keys.exists(_.key.startsWith("M1|wang|w|y1990")))
    assert(level1.keys.exists(_.key == "M1|wang|w|vvenue:adv:0"))
  }

  test("R-CN-2: a common-name member with no year, venue, or usable coauthors keeps only M0") {
    val bare = mention(1, "Wei Wang", None, None, Vector.empty, 1)
    assert(
      Blocking.mentionKeys(bare, maxCoauthorKeys, oversizeTeam).map(_.key) == Vector("M0|wang|w")
    )
    // In an oversize team, coauthor fallbacks are withheld as well.
    val giant = mention(
      2,
      "Wei Wang",
      None,
      None,
      (1 to 10).map(i => s"Co Author$i").toVector,
      oversizeTeam + 1
    )
    assert(
      Blocking.mentionKeys(giant, maxCoauthorKeys, oversizeTeam).map(_.key) == Vector("M0|wang|w")
    )
  }

  test(
    "R-CN-3: coauthor fallbacks are capped at max-coauthor-keys, sorted, and skip the own surname"
  ) {
    val co = Vector(
      "Zed Zulu",
      "Amy Wang",
      "Bob Brown",
      "Cat Clark",
      "Dan Davis",
      "Eve Evans",
      "Fay Ford",
      "Gus Green"
    )
    val m = mention(3, "Wei Wang", None, None, co, co.size + 1)
    val coKeys =
      Blocking.mentionKeys(m, maxCoauthorKeys, oversizeTeam).map(_.key).filter(_.contains("|c"))
    val expected = Vector("brown", "clark", "davis", "evans", "ford", "green", "zulu")
      .take(maxCoauthorKeys)
      .map(c => s"M1|wang|w|c$c")
    assert(coKeys == expected)
    // At the threshold the coauthor keys are still emitted; one above, none.
    val atThreshold = mention(4, "Wei Wang", None, None, co, oversizeTeam)
    val above = mention(5, "Wei Wang", None, None, co, oversizeTeam + 1)
    assert(
      Blocking
        .mentionKeys(atThreshold, maxCoauthorKeys, oversizeTeam)
        .count(_.key.contains("|c")) == maxCoauthorKeys
    )
    assert(
      Blocking.mentionKeys(above, maxCoauthorKeys, oversizeTeam).count(_.key.contains("|c")) == 0
    )
  }

  test("R-CN-1: single-token and one-letter names do not create a catch-all block") {
    val single = Blocking.mentionKeys(
      mention(6, "Madonna", None, None, Vector.empty, 1),
      maxCoauthorKeys,
      oversizeTeam
    )
    assert(single.map(_.key) == Vector("M0|madonna|_"))
    val initials = Blocking.mentionKeys(
      mention(7, "J. W.", None, None, Vector.empty, 1),
      maxCoauthorKeys,
      oversizeTeam
    )
    assert(initials.map(_.key) == Vector("M0|w|j"))
    val empty = Blocking.mentionKeys(
      mention(8, "&@!", None, None, Vector.empty, 1),
      maxCoauthorKeys,
      oversizeTeam
    )
    assert(empty.isEmpty, "an empty normalized name gets no key (MEMBERS_WITHOUT_KEY)")
  }

  test("R-CN-1: common short titles get no work key instead of one giant block") {
    val work = (title: String) =>
      Blocking.workKeys(
        BlockMember(
          "w",
          Blocking.WorkFamily,
          "DBLP",
          "w",
          "",
          TextNormalization.normalizeTitle(title),
          Some(2020),
          None,
          Vector.empty,
          None,
          None,
          0
        )
      )
    Vector("Editorial.", "Preface", "Introduction.", "In Memoriam", "Erratum to: X", "On It")
      .foreach { t =>
        assert(work(t).isEmpty, s"$t -> ${work(t)}")
      }
    assert(work("Introduction to the Special Issue").map(_.key).head == "W0|introduction|special")
  }
}
