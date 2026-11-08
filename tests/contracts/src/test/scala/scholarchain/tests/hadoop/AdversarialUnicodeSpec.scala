package scholarchain.tests.hadoop

import java.text.Normalizer

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.matching.{Blocking, BlockMember}
import scholarchain.core.normalization.TextNormalization
import scholarchain.tests.hadoop.AdversarialSupport.*

/**
 * Adversarial Unicode in names, titles, and identifiers.
 *
 * Requirements covered:
 *   - R-UNI-1 (`hadoop-normalization-v1`, TextNormalization): stored text is NFC and lossless; keys
 *     use NFKC, strip diacritics, lowercase with Locale.ROOT; every function is deterministic.
 *   - R-UNI-2 (Phase 4 work order, adversarial gate): canonically equivalent spellings (NFC and
 *     NFD) give the same keys and stable IDs, and distinct entities are not merged wrongly by key
 *     functions or stable IDs.
 *   - R-UNI-3 (J05 blocking keys): blocking keys come from normalized names and titles, so
 *     invisible format characters must not change a key.
 */
class AdversarialUnicodeSpec extends AnyFunSuite {

  private def nfd(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD)
  private def nfc(s: String) = Normalizer.normalize(s, Normalizer.Form.NFC)

  private def member(name: String, entity: String = "m1"): BlockMember =
    BlockMember(
      entity,
      Blocking.MentionFamily,
      "DBLP",
      "w1",
      name,
      "",
      Some(2020),
      None,
      Vector.empty,
      None,
      None,
      1
    )

  private def m0(rawName: String): Option[String] =
    Blocking
      .mentionKeys(member(TextNormalization.normalizeName(rawName)), 5, 100)
      .find(_.level == 0)
      .map(_.key)

  private val diacriticNames = Vector(
    "Jürgen Müller",
    "José Ñúñez",
    "Zoë Brontë",
    "Nguyễn Thị Minh Khai",
    "Ångström Øresund",
    "Đặng Văn Lâm",
    "Çağla Şahin"
  )

  test("R-UNI-2: NFC and NFD spellings of a name give the same stored text and blocking keys") {
    diacriticNames.foreach { n =>
      val c = nfc(n)
      val d = nfd(n)
      assert(c != d || n.forall(_ < 0x80), s"fixture $n must differ in NFD")
      assert(TextNormalization.clean(d) == c, s"stored raw name is NFC for $n")
      assert(TextNormalization.normalizeName(c) == TextNormalization.normalizeName(d), n)
      assert(m0(c) == m0(d), n)
    }
    assert(TextNormalization.normalizeName("Jürgen Müller") == "jurgen muller")
    assert(TextNormalization.normalizeName(nfd("Nguyễn Thị Minh Khai")) == "nguyen thi minh khai")
    assert(m0(nfd("Jürgen Müller")) == Some("M0|muller|j"))
  }

  test("R-UNI-2: NFC and NFD titles give the same normalized title and work keys") {
    val t = "Über die Größe naïver Café-Algorithmen"
    assert(TextNormalization.normalizeTitle(nfc(t)) == TextNormalization.normalizeTitle(nfd(t)))
    assert(TextNormalization.normalizeTitle(t) == "uber die große naiver cafe algorithmen")
    val wk = (title: String) =>
      Blocking.workKeys(
        member("x")
          .copy(family = Blocking.WorkFamily, title = TextNormalization.normalizeTitle(title))
      )
    assert(wk(nfc(t)) == wk(nfd(t)))
    assert(wk(t).head.key == "W0|uber|große")
  }

  test(
    "R-UNI-2: a DBLP record spelled in NFD and in NFC (key included) gives byte-identical JSON"
  ) {
    val fields = authors(Vector("Jürgen Müller", "Zoë Brontë")) +
      "<title>Naïve Größe.</title><year>2020</year><journal>Revue Française</journal>" +
      "<ee>https://doi.org/10.0000/Café.1</ee>"
    val a = accepted(article("journals/adv/Müller20", nfc(fields)))
    val b = accepted(article(nfd("journals/adv/Müller20"), nfd(fields)))
    assert(a.work.workId == b.work.workId)
    assert(a.work.authors.map(_.mentionId) == b.work.authors.map(_.mentionId))
    assert(a.work.doi == Some("10.0000/café.1") && b.work.doi == a.work.doi)
    // J01 groups copies of one key by their JSON: identical JSON is a DUPLICATE, not a CONFLICT.
    assert(Wire.encode(a.work) == Wire.encode(b.work))
    assert(upickle.default.write(a.links) == upickle.default.write(b.links))
  }

  test("R-UNI-2: Latin/Cyrillic/Greek confusables stay distinct in names, keys, and work IDs") {
    val latin = "Ana Synth"
    val cyrillic = "Аna Sуnth" // Cyrillic A and u
    val greek = "Ana Synthο" // trailing Greek omicron instead of nothing
    val names = Vector(latin, cyrillic, greek)
    assert(names.map(TextNormalization.normalizeName).distinct.size == 3)
    assert(names.map(m0).distinct.size == 3)
    assert(m0(latin) == Some("M0|synth|a"))
    val ids = Vector("journals/adv/Synth20", "journals/adv/Synth20", "journals/adv/Ѕynth20")
      .map(k => WorkId.of(WorkIdNamespace.DblpKey, k).toOption.get)
    assert(ids(0) == ids(1), "same ASCII key")
    assert(ids(0) != ids(2), "Cyrillic DZE (looks like S) is another key")
  }

  test("R-UNI-1: NFKC compatibility forms fold to the same key (documented, intended)") {
    assert(TextNormalization.normalizeName("Ｗｅｉ Ｗａｎｇ") == "wei wang") // fullwidth
    assert(TextNormalization.normalizeName("𝐖𝐞𝐢 Wang") == "wei wang") // math bold
    assert(
      TextNormalization.normalizeTitle("Eﬃcient ﬁle systems") == "efficient file systems"
    ) // ligatures
    // Stored text stays lossless (NFC only): compatibility characters survive in raw fields.
    assert(TextNormalization.clean("Ｗｅｉ") == "Ｗｅｉ")
  }

  test("R-UNI-1: non-Latin scripts give the documented, deterministic names and keys") {
    assert(TextNormalization.normalizeName("王伟") == "王伟")
    assert(m0("王伟") == Some("M0|王伟|_"))
    assert(m0("王伟") != m0("王维"), "two different CJK given names")
    assert(TextNormalization.normalizeName("محمد علي") == "محمد علي")
    assert(m0("محمد علي") == Some("M0|علي|م"))
    assert(TextNormalization.normalizeName("Γιώργος Παπαδόπουλος") == "γιωργος παπαδοπουλος")
    // Documented rule: combining marks are stripped after NFD. Cyrillic short i (U+0439) is
    // canonically i (U+0438) + breve, so it folds like a Latin accent (as transliteration does).
    assert(TextNormalization.normalizeName("Сергей Иванов") == "сергеи иванов")
    assert(
      TextNormalization.normalizeName("İnan Işık") == "inan isık",
      "dotted I folds; dotless ı stays"
    )
  }

  test("R-UNI-1: known limit D3: distinct Devanagari names merge (vowel signs stripped as marks)") {
    // KNOWN LIMIT D3 (accepted by the human, Phase 4; no production change): the documented rule
    // strips every \p{M} after NFD, and Devanagari vowel signs (matras) are category M. So
    // "कुमार" (Kumar) and "कमर" (Kamar), two distinct names, normalize to one name and one M0 key.
    // This test pins the current documented behavior; it must be revisited if the rule changes.
    val kumar = "अनिल कुमार"
    val kamar = "अनिल कमर"
    assert(TextNormalization.normalizeName(kumar) == "अनल कमर")
    assert(TextNormalization.normalizeName(kumar) == TextNormalization.normalizeName(kamar))
    assert(m0(kumar) == Some("M0|कमर|अ"))
    assert(m0(kumar) == m0(kamar))
  }

  test("R-UNI-1: bidi controls and marks around a name do not change its key") {
    val plain = "Salma Haddad"
    Vector("‫" + plain + "‬", "‏" + plain + "‎", "⁧" + plain + "⁩")
      .foreach { s =>
        assert(TextNormalization.normalizeName(s) == "salma haddad", s.map(_.toInt.toHexString))
        assert(m0(s) == m0(plain))
      }
  }

  test("R-UNI-3: an invisible format character inside a name does not split the name") {
    val plain = "Ana Synth"
    val invisible = Vector(
      "​" -> "zero width space",
      "‌" -> "zero width non-joiner",
      "‍" -> "zero width joiner",
      "⁠" -> "word joiner",
      "­" -> "soft hyphen",
      "﻿" -> "zero width no-break space (BOM)"
    )
    val broken = invisible.flatMap { case (ch, label) =>
      val s = "Ana Syn" + ch + "th"
      val got = TextNormalization.normalizeName(s)
      if (got == "ana synth" && m0(s) == m0(plain)) None else Some(s"$label -> '$got' ${m0(s)}")
    }
    assert(broken.isEmpty, broken.mkString("; "))
  }

  test("R-UNI-3: a soft hyphen inside a title word does not change the work blocking key") {
    val t1 = "Efficient Graph Algorithms"
    val t2 = "Ef­ficient Graph Algo­rithms"
    val wk = (title: String) =>
      Blocking
        .workKeys(
          member("x")
            .copy(family = Blocking.WorkFamily, title = TextNormalization.normalizeTitle(title))
        )
        .map(_.key)
    assert(
      TextNormalization.normalizeTitle(t2) == TextNormalization.normalizeTitle(t1),
      s"'${TextNormalization.normalizeTitle(t2)}'"
    )
    assert(wk(t2) == wk(t1))
  }

  test("R-UNI-1: stored raw names and titles keep invisible characters (lossless clean)") {
    assert(TextNormalization.clean("Ana​Synth") == "Ana​Synth")
    assert(
      TextNormalization.clean("  A B \n C ") == "A B C",
      "NBSP is kept, whitespace runs collapse"
    )
  }

  test("R-UNI-2: an author name made only of invisible characters is a SCHEMA_FAILURE, not kept") {
    val r =
      rejected(article("journals/adv/Zw1", "<author>&#8203;&#8288;</author><title>T.</title>"))
    assert(r.code == "SCHEMA_FAILURE")
    assert(r.key == Some("journals/adv/Zw1"))
    assert(r.reasons.exists(_.contains("normalizedName")), r.reasons)
    assert(Blocking.nameParts(TextNormalization.normalizeName("​⁠")).isEmpty)
  }

  test("R-UNI-2: dblp keys that differ by an invisible character are different works (no merge)") {
    val a = accepted(article("journals/adv/Key20", "<title>T.</title>"))
    val b = accepted(article("journals/adv/Key​20", "<title>T.</title>"))
    assert(a.work.workId != b.work.workId)
    assert(a.work.workId == WorkId.of(WorkIdNamespace.DblpKey, "journals/adv/Key20").toOption.get)
  }

  test("R-UNI-1: mention IDs depend only on source, key, and position, never on name spelling") {
    val k = "journals/adv/Pos20"
    val a = accepted(article(k, authors(Vector("Ana Synth", "王伟")) + "<title>T.</title>"))
    val b = accepted(article(k, authors(Vector(nfd("Ána Sÿnth"), "Сергей")) + "<title>T.</title>"))
    assert(a.work.authors.map(_.mentionId) == b.work.authors.map(_.mentionId))
    assert(
      a.work.authors.map(_.mentionId) ==
        Vector(1, 2).map(p => MentionId.of(SourceType.Dblp, k, p).toOption.get)
    )
  }

  test("R-UNI-1: normalization of every adversarial string is deterministic across calls") {
    val inputs = diacriticNames ++ diacriticNames.map(nfd) ++
      Vector("王伟", "Ｗｅｉ", "Ana​Synth", "‫Salma‬", "İnan", "Eﬃcient", "𝔘nicode")
    val first = inputs.map(s =>
      (TextNormalization.normalizeName(s), TextNormalization.normalizeTitle(s), m0(s))
    )
    (1 to 5).foreach { _ =>
      assert(
        inputs.map(s =>
          (TextNormalization.normalizeName(s), TextNormalization.normalizeTitle(s), m0(s))
        ) == first
      )
    }
  }
}
