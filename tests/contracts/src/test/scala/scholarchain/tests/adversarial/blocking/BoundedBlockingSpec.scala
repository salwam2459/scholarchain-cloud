package scholarchain.tests.adversarial.blocking

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.normalization.TextNormalization
import scholarchain.hadoop.matching.{Blocking, BlockMember}
import scholarchain.hadoop.teams.PairExpansion
import scholarchain.tests.hadoop.AdversarialSupport.*

/**
 * Phase 11, category 5: very large blocking groups (extends `AdversarialCommonNameSpec`, which
 * covers the mention-family level-0 overflow of one common name and the coauthor-key cap).
 *
 * The J05 reducer's streaming cap and the `oversize-blocks/` side output need the Hadoop runtime,
 * which the `contractTests` classpath does not carry (Hadoop is `Provided`). These tests therefore
 * model the J05 grouping with the production key functions and the configured bound, and check the
 * properties the documented oversize policy relies on.
 *
 * Requirements (modules/hadoop/docs/J05-J06-blocking-candidates.md, "Oversize policy"):
 *   - R-BLK-1 the number of keys one member emits is bounded by configuration (at most 3 +
 *     max-coauthor-keys for a mention, 3 for a work), whatever its team size or coauthor list, so
 *     no member can multiply its key fan-out.
 *   - R-BLK-2 a key with more distinct members than `block.max-size` is oversize and is not
 *     expanded; the pairs J06 can expand are at most `max-size * (max-size - 1) / 2` per block.
 *   - R-BLK-3 "A member whose every key is oversize gets no candidate. That loss is visible": a
 *     common title, year, and first author give a member whose every work key is oversize.
 *   - R-BLK-4 block keys are built only from normalized tokens, so hostile names and titles cannot
 *     forge a separator and land in another member's block or a catch-all block.
 *   - R-BLK-5 Unicode spelling variants of one common name cannot escape the oversize level-0 block
 *     into a fresh, unbounded key (NFKC / invisible-character variants share one key).
 */
class BoundedBlockingSpec extends AnyFunSuite {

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
      f"mention:adv:$i%06d",
      Blocking.MentionFamily,
      "DBLP",
      f"work:adv:$i%06d",
      TextNormalization.normalizeName(raw),
      "",
      year,
      venue,
      coauthors.map(TextNormalization.normalizeName).filter(_.nonEmpty).distinct.sorted,
      None,
      None,
      teamSize
    )

  private def workM(i: Int, title: String, year: Option[Int], firstAuthors: Vector[String]) =
    BlockMember(
      f"work:adv:$i%06d",
      Blocking.WorkFamily,
      "DBLP",
      f"work:adv:$i%06d",
      TextNormalization.normalizeTitle(title),
      TextNormalization.normalizeTitle(title),
      year,
      None,
      firstAuthors.map(TextNormalization.normalizeName),
      None,
      None,
      firstAuthors.size
    )

  /** key -> distinct member IDs, the J05 grouping. */
  private def group(keys: Vector[(String, String)]): Map[String, Set[String]] =
    keys.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap

  test(
    "R-BLK-1: a mention emits at most 3 + max-coauthor-keys keys for any team or coauthor list"
  ) {
    val bound = 3 + maxCoauthorKeys
    val coauthorLists = Vector(
      Vector.empty[String],
      (1 to 4).map(i => s"Co Author$i").toVector,
      (1 to 5000).map(i => s"Person Number$i").toVector,
      Vector.fill(300)("Same Coauthor")
    )
    val teamSizes = Vector(1, 2, oversizeTeam, oversizeTeam + 1, 10000)
    for {
      cs <- coauthorLists
      t <- teamSizes
    } {
      val keys = Blocking.mentionKeys(
        mention(1, "Wei Wang", Some(2020), Some("venue:adv:1"), cs, t),
        maxCoauthorKeys,
        oversizeTeam
      )
      assert(keys.size <= bound, s"team=$t coauthors=${cs.size}: ${keys.size} keys")
      assert(keys.map(_.key).distinct.size == keys.size, "keys are distinct")
      assert(keys.count(_.level == 0) == 1)
    }
    val w = Blocking.workKeys(workM(1, "Deep Learning Survey", Some(2020), Vector("Wei Wang")))
    assert(
      w.map(_.key) == Vector("W0|deep|learning", "W1|deep|learning|y2020", "W1|deep|learning|awang")
    )
  }

  test("R-BLK-2: oversize groups are exactly those above max-size; expandable pairs stay bounded") {
    // A realistic common-name population: one hot name, many years and venues, small teams.
    val n = 3 * maxSize
    val members = (0 until n).map { i =>
      mention(
        i,
        "Wei Wang",
        Some(2000 + 5 * (i % 3)), // three five-year buckets of exactly maxSize members
        Some(s"venue:adv:${i % 2}"),
        Vector(s"Co Author${i % 7}"),
        2
      )
    }.toVector
    val g = group(
      members.flatMap(m =>
        Blocking.mentionKeys(m, maxCoauthorKeys, oversizeTeam).map(_.key -> m.entityId)
      )
    )
    val (oversize, kept) = g.partition(_._2.size > maxSize)
    assert(oversize.keySet.contains("M0|wang|w"), "the level-0 common-name key overflows")
    // Every year (n/3 = maxSize members) and venue (n/2 > maxSize) fallback key: years fit,
    // venues overflow; coauthor fallbacks are small.
    assert(
      oversize.keySet == Set("M0|wang|w", "M1|wang|w|vvenue:adv:0", "M1|wang|w|vvenue:adv:1"),
      oversize.keySet
    )
    assert(kept.values.forall(_.size <= maxSize))
    val expandable = kept.values.map(s => PairExpansion.expectedPairCount(s.size)).max
    assert(expandable <= PairExpansion.expectedPairCount(maxSize))
    // Nobody is lost: every member keeps at least one key that is not oversize.
    assert(kept.values.flatten.toSet == members.map(_.entityId).toSet)
  }

  test("R-BLK-3: a common title, year, and first author put every work key of a member oversize") {
    val n = maxSize + 50
    val works = (0 until n)
      .map(i =>
        workM(i, "A Survey of Deep Learning", Some(2020), Vector("Wei Wang", s"Other Person$i"))
      )
      .toVector
    val g = group(works.flatMap(w => Blocking.workKeys(w).map(_.key -> w.entityId)))
    assert(
      g.keySet == Set("W0|survey|deep", "W1|survey|deep|y2020", "W1|survey|deep|awang"),
      g.keySet
    )
    assert(g.values.forall(_.size == n) && n > maxSize, "every work key is oversize")
    // The documented consequence: no work of the group can get a candidate (every key oversize).
    val withCandidateKey =
      works.filter(w => Blocking.workKeys(w).exists(k => g(k.key).size <= maxSize))
    assert(withCandidateKey.isEmpty)
    // One different year moves a member to a bounded fallback.
    val odd = workM(n, "A Survey of Deep Learning", Some(2021), Vector("Wei Wang"))
    val g2 = group((works :+ odd).flatMap(w => Blocking.workKeys(w).map(_.key -> w.entityId)))
    assert(g2("W1|survey|deep|y2021") == Set(odd.entityId))
  }

  test("R-BLK-4: hostile names and titles cannot forge block-key separators or keys") {
    val hostileNames = Vector(
      "Wang|w",
      "x|M0|smith|j",
      "M1|wang|w|y2020 Wei",
      "Wei\u001fWang",
      "Wei\tWang\nInjected",
      "||||",
      "Wei Wang|0001"
    )
    hostileNames.foreach { n =>
      val keys = Blocking.mentionKeys(
        mention(2, n, Some(2020), Some("venue:adv:1"), Vector("Co|Author"), 2),
        maxCoauthorKeys,
        oversizeTeam
      )
      keys.foreach { k =>
        val sep = k.key.count(_ == '|')
        assert(if (k.level == 0) sep == 2 else sep == 3, s"'$n' -> ${k.key}")
        assert(k.key.forall(c => c >= 0x20 && c != 0x7f), s"'$n' -> control character in ${k.key}")
      }
    }
    assert(
      Blocking
        .mentionKeys(mention(3, "||||", None, None, Vector.empty, 1), maxCoauthorKeys, oversizeTeam)
        .isEmpty
    )
    val titles =
      Vector("Deep|Learning|Survey|y2020", "W0|deep|learning", "Graph\u0000Mining Methods")
    titles.foreach { t =>
      Blocking.workKeys(workM(4, t, Some(2020), Vector("A|B"))).foreach { k =>
        val sep = k.key.count(_ == '|')
        assert(if (k.level == 0) sep == 2 else sep == 3, s"'$t' -> ${k.key}")
      }
    }
  }

  test("R-BLK-5: spelling variants of a common name cannot escape the oversize level-0 key") {
    val spellings = Vector(
      "Wei Wang",
      "WEI WANG",
      "Ｗｅｉ Ｗａｎｇ",
      "𝐖𝐞𝐢 𝐖𝐚𝐧𝐠",
      "W​ei Wa­ng",
      "‮Wei Wang‬",
      "Wéi Wáng",
      "Wei  Wang 0042"
    )
    val keys = spellings.map(s =>
      Blocking
        .mentionKeys(mention(5, s, None, None, Vector.empty, 1), maxCoauthorKeys, oversizeTeam)
        .map(_.key)
    )
    assert(keys.distinct == Vector(Vector("M0|wang|w")), spellings.zip(keys))
    // A confusable spelling is a different person key, by design, and is bounded on its own.
    val cyr = Blocking.mentionKeys(
      mention(6, "Wei Wаng", None, None, Vector.empty, 1),
      maxCoauthorKeys,
      oversizeTeam
    )
    assert(cyr.map(_.key) != Vector("M0|wang|w"))
  }
}
