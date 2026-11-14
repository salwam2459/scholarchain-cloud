package scholarchain.tests.adversarial.unicode

import java.text.Normalizer

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.normalization.TextNormalization
import scholarchain.er.features.ResearcherFeatures
import scholarchain.er.normalization.ErNormalization

/**
 * Phase 11, category 2: Unicode normalization and confusable characters in the entity-resolution
 * normalizers (`er-normalization-v1`). `AdversarialUnicodeSpec` covers the Hadoop side; this suite
 * attacks `ErNormalization.parseName`, `titleKey`, and `doi`, and checks that entity resolution and
 * Hadoop agree on keys where they must.
 *
 * Requirements (modules/entity-resolution/src/main/scala/.../ErNormalization.scala scaladoc and
 * modules/entity-resolution/docs/er-v1-policy.md):
 *   - R-ERU-1 canonical equivalence: NFC and NFD spellings give the same name key, initials, and
 *     title key (core `normalizeName` / `normalizeTitle` are NFKC based).
 *   - R-ERU-2 compatibility equivalence: ER "builds on core" NFKC keys, so NFKC-equivalent inputs
 *     (fullwidth, mathematical alphanumerics) give the same ER keys and initials.
 *   - R-ERU-3 confusables are distinct: a Latin name or title and its Cyrillic or Greek look-alike
 *     never share a key (no merge on visual similarity).
 *   - R-ERU-4 invisible characters (default-ignorables, bidi controls) never split or change a key.
 *   - R-ERU-5 for plain inputs (no markup, comma order, suffix, or capital-initial run) the ER keys
 *     equal the core keys Hadoop blocks on, so J05/J06 and ER see one spelling.
 */
class ErUnicodeConfusableSpec extends AnyFunSuite {

  private def nfd(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD)
  private def nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)

  private def nameView(raw: String) = {
    val p = ErNormalization.parseName(raw)
    (p.key, p.givenNames, p.family, p.initials)
  }

  test("R-ERU-1: NFC and NFD names give one ER name key, family, and initials") {
    Vector(
      "José Müller",
      "Ångström, Øyvind",
      "Zoë Ñúñez-Çelik",
      "Đặng Thị Ngọc",
      "Søren Kierkegård"
    )
      .foreach { n =>
        assert(nfc(n) != nfd(n) || n.forall(_ < 0x80), s"$n has decomposable characters")
        assert(nameView(nfc(n)) == nameView(nfd(n)), n)
        assert(ErNormalization.parseName(nfc(n)).key.nonEmpty, n)
      }
    assert(nameView("Müller, José") == nameView(nfd("José Müller")))
    assert(ErNormalization.parseName(nfd("José Müller")).key == "jose muller")
  }

  test("R-ERU-1: NFC and NFD titles, with and without markup, give one ER title key") {
    Vector(
      "Über <i>naïve</i> Bayes für Cœur-Daten",
      "$\\alpha$-Schätzung {\\em effiziente} Graphen",
      "Café &amp; Crème: résumé"
    ).foreach { t =>
      assert(ErNormalization.titleKey(nfc(t)) == ErNormalization.titleKey(nfd(t)), t)
    }
    assert(ErNormalization.titleKey(nfd("Über <i>naïve</i> Bayes")) == "uber naive bayes")
  }

  test("R-ERU-2: fullwidth and mathematical-letter names give the ASCII name key") {
    val ascii = ErNormalization.parseName("Wei Wang")
    Vector("Ｗｅｉ Ｗａｎｇ", "𝐖𝐞𝐢 𝐖𝐚𝐧𝐠", "Wang, Ｗｅｉ").foreach { n =>
      val p = ErNormalization.parseName(n)
      assert(p.key == ascii.key, n)
      assert(p.initials == ascii.initials, n)
    }
  }

  test("R-ERU-2: a capital-initial run is expanded the same way in fullwidth or math letters") {
    // ErNormalization expands an all-capital two- or three-letter given token (`JR Smith` gives
    // initials `j r`). Its NFKC-equivalent spellings must parse the same way.
    val ascii = ErNormalization.parseName("JR Smith")
    assert(ascii.givenNames == Vector("j", "r") && ascii.family == "smith")
    val variants = Vector("ＪＲ Smith", "𝐉𝐑 Smith", "ＪＲ Ｓｍｉｔｈ")
    val diffs = variants.map(v => v -> ErNormalization.parseName(v)).filter { case (_, p) =>
      p.key != ascii.key || p.initials != ascii.initials
    }
    assert(
      diffs.isEmpty,
      s"expected key '${ascii.key}' initials '${ascii.initials}'; got " +
        diffs
          .map { case (v, p) => s"'$v' -> key '${p.key}' initials '${p.initials}'" }
          .mkString("; ")
    )
  }

  test("R-ERU-3: Latin, Cyrillic, and Greek look-alike names never share a key") {
    val latin = "Pavel Kopanov"
    val cyrillicMixed = "Pаvel Kоpanоv" // U+0430, U+043E
    val greekMixed = "Pavel Κopanον" // U+039A, U+03BF, U+03BD
    val keys = Vector(latin, cyrillicMixed, greekMixed).map(ErNormalization.parseName(_).key)
    assert(keys.distinct.size == 3, keys)
    // A confusable first letter also gives a different initial (no initial-compatibility merge).
    val cyrInitial = ErNormalization.parseName("Рavel Kopanov") // U+0420 CYRILLIC ER
    assert(cyrInitial.initials != ErNormalization.parseName(latin).initials)
    assert(
      ResearcherFeatures.initialsCompatibility(cyrInitial, ErNormalization.parseName(latin)) ==
        Some(0.0)
    )
  }

  test("R-ERU-3: confusable titles, also hidden inside markup or entities, stay distinct") {
    val latin = ErNormalization.titleKey("Graph Analysis of Collaboration")
    Vector(
      "Grаph Analysis of Collaboration", // U+0430
      "<i>Grаph</i> Analysis of Collaboration",
      "Gr&#1072;ph Analysis of Collaboration",
      "Graph Αnalysis of Collaboration" // U+0391 GREEK CAPITAL ALPHA
    ).foreach { t =>
      assert(ErNormalization.titleKey(t) != latin, t)
    }
    // The decimal entity of a Latin 'a' is the Latin title.
    assert(ErNormalization.titleKey("Gr&#97;ph Analysis of Collaboration") == latin)
  }

  test("R-ERU-3: a DOI with a confusable character is a different DOI, never the Latin one") {
    val latin = ErNormalization.doi("10.0000/adv.good")
    assert(latin == Right("10.0000/adv.good"))
    Vector("10.0000/adv.gооd", "10.0000/аdv.good", "10.0000/adv.gοod").foreach { d =>
      val got = ErNormalization.doi(d)
      assert(got != latin, s"$d normalized to the Latin DOI")
    }
  }

  test("R-ERU-4: invisible and bidi characters inside a name never change the ER key") {
    val clean = ErNormalization.parseName("Wei Wang")
    Vector(
      "W​ei Wang", // zero width space
      "We­i Wang", // soft hyphen
      "Wei‍ Wang", // zero width joiner (before the space)
      "﻿Wei Wang", // BOM
      "‮Wei Wang‬", // right-to-left override ... pop
      "⁦Wang, Wei⁩" // isolates around a comma-order name
    ).foreach { n =>
      val p = ErNormalization.parseName(n)
      assert(p.key == clean.key, n.map(c => f"U+${c.toInt}%04X").mkString(" "))
      assert(p.initials == clean.initials, n)
    }
  }

  test("R-ERU-4: invisible characters inside title words never change the ER title key") {
    val clean = ErNormalization.titleKey("Efficient Graph Mining")
    Vector("Ef­ficient Graph Mining", "Effi​cient Graph Mining", "Efficient Gr⁠aph Mining")
      .foreach(t => assert(ErNormalization.titleKey(t) == clean, t))
  }

  test("R-ERU-5: for plain names and titles the ER keys equal the core keys Hadoop blocks on") {
    val namesPlain = Vector(
      "Jürgen Müller",
      "Ｗｅｉ Ｗａｎｇ",
      "W​ei Wang",
      "Ana-Maria Synth-Example",
      "Zoë O'Neil",
      "王 伟",
      "Wei Wang 0001"
    )
    namesPlain.foreach { n =>
      assert(ErNormalization.parseName(n).key == TextNormalization.normalizeName(n), n)
    }
    val titlesPlain = Vector("Über naïve Bayes", "Ef­ficient ﬁle systems", "ＧＰＵ kernels: 2nd ed.")
    titlesPlain.foreach { t =>
      assert(ErNormalization.titleKey(t) == TextNormalization.normalizeTitle(t), t)
    }
  }

  test("R-ERU-1: ER normalization is deterministic and idempotent on its own key output") {
    val hostile = Vector(
      "Wang, Ｗｅｉ Jr.",
      "‮Müller, J.‬",
      "Ｊ. Ｒ. R. Tolkien III",
      "<b>Grаph</b> &amp;amp; $\\beta$"
    )
    hostile.foreach { s =>
      val k1 = ErNormalization.parseName(s).key
      assert(ErNormalization.parseName(s).key == k1)
      assert(ErNormalization.parseName(k1).key == k1, s"name key of '$s' is not a fixed point")
      val t1 = ErNormalization.titleKey(s)
      assert(ErNormalization.titleKey(t1) == t1, s"title key of '$s' is not a fixed point")
    }
  }
}
