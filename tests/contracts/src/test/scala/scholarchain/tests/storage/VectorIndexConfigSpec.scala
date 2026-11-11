package scholarchain.tests.storage

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.config.{ConfigKeys, VectorIndexNames}
import scholarchain.tests.storage.StorageKit.*

/**
 * Adversarial cases for the five-index vector configuration (Phase 7 repair 02). Physical index
 * names come only from core (`storage.vector-indexes.<logical>`, typed as [[VectorIndexNames]]);
 * the storage-loader section holds only each index's spec, keyed by exactly the five core logical
 * names.
 *
 * Requirements covered:
 *   - R-VIDX-BASE: the suite's own wiring loads, and each logical index carries core's physical
 *     name (not one from the storage-loader section).
 *   - R-VIDX-LEFTOVER: a leftover `index-name` inside a spec is refused, even when it equals core's
 *     physical name.
 *   - R-VIDX-MISSING: a spec set missing one core logical index is refused.
 *   - R-VIDX-EXTRA: a spec set with a logical index core does not define is refused.
 *   - R-VIDX-DUP: duplicate physical names from core are refused.
 *   - R-VIDX-CORE-EMPTY: an empty or malformed physical name from core is refused.
 */
class VectorIndexConfigSpec extends AnyFunSuite {

  private val Logical = VectorIndexNames.LogicalNames

  private def refused(
      label: String,
      result: Either[Vector[String], ?]
  )(mustMention: String*): Vector[String] = {
    val errors = result match {
      case Left(es) => es
      case Right(_) => fail(s"$label: settings loaded but must be refused")
    }
    mustMention.foreach { m =>
      assert(
        errors.exists(_.contains(m)),
        s"$label: no error mentions '$m' in:\n${errors.mkString("\n")}"
      )
    }
    info(s"$label -> ${errors.mkString(" | ").take(200)}")
    errors
  }

  test("R-VIDX-BASE: five indexes load with core's physical names, in core's logical order") {
    val s = loadSettings().fold(e => fail(e.mkString("\n")), identity)
    assert(s.s3vectors.indexes.map(_.logicalName) == Logical)
    Logical.foreach { l =>
      assert(s.s3vectors.index(l).map(_.spec.name).contains(IndexNames(l)), s"index $l")
    }
    // Core alone decides the physical name: a different core name is what the loader uses.
    val renamed = IndexNames.updated("paper-abstract-v1", "core-renamed-abstract-v1")
    val s2 =
      loadSettings(names = vectorIndexNames(renamed)).fold(e => fail(e.mkString("\n")), identity)
    assert(
      s2.s3vectors.index("paper-abstract-v1").map(_.spec.name).contains("core-renamed-abstract-v1")
    )
  }

  test("R-VIDX-LEFTOVER: a leftover index-name in a spec is refused, even when it matches core") {
    Seq(
      "matching core" -> IndexNames("researcher-profile-v1"),
      "differing from core" -> "adv-stale-researcher-index"
    ).foreach { case (label, leftover) =>
      val blocks = Logical.sorted.map { l =>
        if (l == "researcher-profile-v1") indexSpec(l, s""", index-name = "$leftover"""")
        else indexSpec(l)
      }
      refused(s"leftover index-name ($label)", loadSettings(specBlocks = blocks))(
        "s3vectors.indexes.researcher-profile-v1.index-name"
      )
    }
  }

  test("R-VIDX-LEFTOVER: an unknown spec key is refused too (no silent ignore)") {
    val blocks = Logical.sorted.map { l =>
      if (l == "collaboration-path-v1") indexSpec(l, """, physical-name = "x-y-z"""")
      else indexSpec(l)
    }
    refused("unknown spec key", loadSettings(specBlocks = blocks))(
      "s3vectors.indexes.collaboration-path-v1.physical-name"
    )
  }

  test("R-VIDX-MISSING: each one of the five logical specs missing is refused") {
    Logical.foreach { missing =>
      val blocks = Logical.sorted.filterNot(_ == missing).map(l => indexSpec(l))
      refused(s"missing $missing", loadSettings(specBlocks = blocks))(
        s"s3vectors.indexes.$missing"
      )
    }
  }

  test("R-VIDX-MISSING: an empty spec set is refused") {
    refused("no specs", loadSettings(specBlocks = Vector.empty))("s3vectors.indexes")
  }

  test("R-VIDX-EXTRA: a sixth logical spec core does not define is refused") {
    val extra = "author-affiliation-v1 { dimension = 3, distance-metric = \"cosine\", " +
      "data-type = \"float32\", non-filterable-keys = [], document-types = [\"AFFILIATION\"] }"
    refused("extra spec", loadSettings(specBlocks = defaultSpecBlocks :+ extra))(
      "author-affiliation-v1"
    )
  }

  test("R-VIDX-EXTRA: a misspelled logical spec (five keys, one wrong) is refused") {
    val blocks = Logical.sorted.map { l =>
      if (l == "paper-abstract-v1")
        indexSpec(l).replaceFirst("paper-abstract-v1", "paper-abstract-v2")
      else indexSpec(l)
    }
    refused("renamed spec", loadSettings(specBlocks = blocks))(
      "paper-abstract-v2",
      "paper-abstract-v1"
    )
  }

  test("R-VIDX-DUP: duplicate physical names from core are refused") {
    val pairs = Seq(
      ("researcher-profile-v1", "collaboration-community-v1"),
      ("paper-abstract-v1", "topic-institution-summary-v1")
    )
    pairs.foreach { case (a, b) =>
      val dup = IndexNames.updated(b, IndexNames(a))
      refused(s"duplicate $a/$b", loadSettings(names = vectorIndexNames(dup)))(
        ConfigKeys.VectorIndexesPath,
        "distinct"
      )
    }
    val allSame = IndexNames.map { case (l, _) => l -> "adv-one-index" }
    refused("all five the same", loadSettings(names = vectorIndexNames(allSame)))("distinct")
  }

  test("R-VIDX-DUP: names differing only by surrounding whitespace are duplicates") {
    val dup =
      IndexNames.updated("collaboration-path-v1", " " + IndexNames("paper-abstract-v1") + " ")
    refused("whitespace duplicate", loadSettings(names = vectorIndexNames(dup)))("distinct")
  }

  test("R-VIDX-CORE-EMPTY: an empty or malformed physical name from core is refused") {
    Seq("", "   ", "Upper-Case-Index", "a", "bad_underscore", "-leading-hyphen").foreach { bad =>
      val names = IndexNames.updated("topic-institution-summary-v1", bad)
      refused(s"core name '$bad'", loadSettings(names = vectorIndexNames(names)))(
        s"${ConfigKeys.VectorIndexesPath}.topic-institution-summary-v1"
      )
    }
  }
}
