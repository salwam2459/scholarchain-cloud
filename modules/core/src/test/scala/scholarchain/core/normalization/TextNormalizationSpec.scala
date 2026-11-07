package scholarchain.core.normalization

import org.scalatest.funsuite.AnyFunSuite

/**
 * Pins the behavior of `hadoop-normalization-v2`, moved from the Hadoop module. The first group of
 * tests is ported from the Phase 4 Hadoop TextNormalizationSpec (same inputs, same outputs); the
 * golden table adds further inputs.
 *
 * Every non-ASCII character is built from its code point with `u(...)`, so the source is plain
 * ASCII: Scala 2.12 rejects literal bidirectional controls and decodes Unicode escapes everywhere,
 * and invisible characters would not be reviewable.
 */
class TextNormalizationSpec extends AnyFunSuite {
  import TextNormalization._

  /** The string of the given code points. */
  private def u(codePoints: Int*): String =
    codePoints.map(cp => new String(Character.toChars(cp))).mkString

  private val uUml = u(0xfc) // u with diaeresis
  private val bigUUml = u(0xdc)
  private val eAcute = u(0xe9)
  private val fiLigature = u(0xfb01)
  private val omega = u(0x3a9)
  private val frakturU = u(0x1d518)
  private val superTwo = u(0xb2)
  private val combDiaeresis = u(0x308)
  private val combAcute = u(0x301)
  private val nbsp = u(0xa0)

  test("the version string is unchanged from Phase 4") {
    assert(Version == "hadoop-normalization-v2")
  }

  test("collapse: NFKC, whitespace runs including line breaks become one space, trimmed") {
    assert(collapse("  A <i>\n  Study\tof\r\n x ") == "A <i> Study of x")
    assert(collapse(fiLigature + "ne") == "fine") // NFKC folds the ligature
    assert(collapse(null) == "")
  }

  test("clean is lossless (NFC only): compatibility characters survive, whitespace collapses") {
    val raw = s" ${omega}mega\n $frakturU  ${fiLigature}ne x$superTwo "
    val kept = s"${omega}mega $frakturU ${fiLigature}ne x$superTwo"
    assert(clean(raw) == kept)
    assert(clean("Mu" + combDiaeresis + "ller") == "M" + uUml + "ller") // NFC composes
    assert(collapse(kept) == s"${omega}mega U fine x2", "collapse folds; keys only")
    assert(clean(null) == "")
  }

  test("names: homonym number dropped, diacritics folded, punctuation split, lowercase") {
    assert(normalizeName(s"J${uUml}rgen M${uUml}ller 0001") == "jurgen muller")
    assert(normalizeName("  Jean-Pierre   O'Neil ") == "jean pierre o neil")
    assert(normalizeName(s"ZO${u(0xcb)} ${u(0xc5)}NGSTR${u(0xd6)}M") == "zoe angstrom")
    assert(normalizeName("Wei Wang 0001") == normalizeName("Wei Wang"))
    assert(
      normalizeName("Agent 007") == "agent 007",
      "only a four-digit suffix is a homonym number"
    )
    val cjk = u(0x674e) + " " + u(0x5c0f, 0x9f99)
    assert(normalizeName(cjk) == cjk, "non-Latin letters are kept")
  }

  /** Repair D2 (Phase 4): invisible format characters must not split tokens. */
  private val invisibles = Vector(
    0x200b -> "zero width space",
    0x200c -> "zero width non-joiner",
    0x200d -> "zero width joiner",
    0x2060 -> "word joiner",
    0xad -> "soft hyphen",
    0xfeff -> "BOM",
    0x202e -> "right-to-left override",
    0x3164 -> "Hangul filler",
    0x115f -> "Hangul choseong filler",
    0x34f -> "combining grapheme joiner",
    0x17b4 -> "Khmer vowel inherent aq",
    0x180b -> "Mongolian free variation selector one",
    0xfe0f -> "variation selector 16",
    0xe0041 -> "tag latin capital letter a"
  )

  test("default-ignorable characters inside a name are removed, not turned into spaces") {
    invisibles.foreach { case (cp, label) =>
      val ch = u(cp)
      assert(normalizeName("Ana Syn" + ch + "th") == "ana synth", label)
      assert(normalizeName(ch + "Ana " + ch + "Synth" + ch) == "ana synth", label)
      assert(normalizeName("Wei Wang" + ch + " 0001") == "wei wang", label)
      assert(normalizeTitle("Graph" + ch + "s") == "graphs", label)
    }
    // Keys only: stored text stays lossless.
    assert(clean("Syn" + u(0x200b) + "th") == "Syn" + u(0x200b) + "th")
    assert(removeDefaultIgnorables("a" + u(0x200b) + "b" + u(0xad) + "c") == "abc")
  }

  test("a soft hyphen or joiner inside a title word does not change the title key") {
    val shy = u(0xad)
    assert(
      normalizeTitle(s"Ef${shy}ficient Graph Algo${shy}rithms") == "efficient graph algorithms"
    )
    assert(
      normalizeTitle(s"Effi${u(0x200d)}cient${u(0x2060)} Graph Algorithms") ==
        "efficient graph algorithms"
    )
    assert(normalizeTitle("Efficient Graph Algorithms") == "efficient graph algorithms")
    // Visible separators still split words.
    assert(normalizeTitle("Graph-Algorithms") == "graph algorithms")
  }

  test("homonym number is extracted from the raw name") {
    assert(homonymNumber("Wei Wang 0001") == Some("0001"))
    assert(homonymNumber("  Wei   Wang\n0002 ") == Some("0002"))
    assert(homonymNumber("Wei Wang").isEmpty)
    assert(homonymNumber("Agent 007").isEmpty)
    assert(homonymNumber(null).isEmpty)
  }

  test("titles: markup text and punctuation removed, case and diacritics folded") {
    assert(
      normalizeTitle("A Synthetic Study of\n  Multiline Titles.") ==
        "a synthetic study of multiline titles"
    )
    assert(
      normalizeTitle(s"${bigUUml}ber-Graphs: A Caf$eAcute Study!") == "uber graphs a cafe study"
    )
    assert(normalizeTitle("...") == "")
  }

  test("combining marks are stripped whether the input is composed or decomposed") {
    assert(normalizeName("M" + uUml + "ller") == "muller")
    assert(normalizeName("Mu" + combDiaeresis + "ller") == "muller")
    assert(normalizeTitle("Cafe" + combAcute) == "cafe")
  }

  test("known limit D3: Indic vowel signs are stripped, so distinct names can share a key") {
    // DEVANAGARI KA plus VOWEL SIGN I, versus KA alone.
    assert(normalizeName(u(0x915, 0x93f)) == normalizeName(u(0x915)))
  }

  test("venue source key is the first two key segments") {
    assert(venueSourceKey("conf/kdd/Smith19") == Some("conf/kdd"))
    assert(venueSourceKey("journals/tkde/X20") == Some("journals/tkde"))
    assert(venueSourceKey("conf/kdd").isEmpty)
    assert(venueSourceKey("//x").isEmpty)
  }

  test("key prefixes: any match selects; an empty list selects every key") {
    assert(keyHasPrefix("journals/a/b", Vector("journals/", "conf/")))
    assert(keyHasPrefix("conf/a/b", Vector("journals/", "conf/")))
    assert(!keyHasPrefix("phd/a/b", Vector("journals/", "conf/")))
    assert(keyHasPrefix("phd/a/b", Vector.empty))
  }

  test("DOI links: resolver forms normalize to lowercase DOIs; other links are not DOIs") {
    assert(doiFromLink("https://doi.org/10.0000/ABC.Def") == Right(Some("10.0000/abc.def")))
    assert(doiFromLink("http://dx.doi.org/10.0000/x") == Right(Some("10.0000/x")))
    assert(doiFromLink(" HTTPS://DOI.ORG/10.0000/y ") == Right(Some("10.0000/y")))
    assert(doiFromLink("https://example.org/10.0000/x") == Right(None))
    assert(doiFromLink("https://doi.org/not-a-doi").isLeft)
  }

  test("arXiv links give the arXiv ID, version included (links are not join keys)") {
    assert(arxivFromLink("https://arxiv.org/abs/0000.00001") == Some("0000.00001"))
    assert(arxivFromLink("http://www.arxiv.org/abs/cs/0000001v2") == Some("cs/0000001v2"))
    assert(arxivFromLink("https://arxiv.org/pdf/0000.00001").isEmpty)
  }

  test("years must be exactly four digits") {
    assert(year(" 2020 ") == Right(2020))
    assert(year("20x2").isLeft)
    assert(year("202").isLeft)
  }

  test("ORCID attributes normalize through core and invalid ones are refused") {
    assert(orcid("https://orcid.org/0000-0000-0000-001x") == Right("0000-0000-0000-001X"))
    assert(orcid("0000-0000-0000-0000").isLeft)
  }

  /** Golden table: raw name to name key. A changed row is a normalization version change. */
  private val nameGolden = Vector(
    "Ada Example" -> "ada example",
    "ADA  EXAMPLE 0042" -> "ada example",
    "Ada Example 12345" -> "ada example 12345",
    s"Ada${nbsp}Example" -> "ada example", // NFKC turns NO-BREAK SPACE into a space
    s"Wei Wang${nbsp}0001" -> "wei wang", // after NFKC the suffix is a homonym number
    s"${u(0x1d400)}da" -> "ada", // MATHEMATICAL BOLD CAPITAL A folds to a
    s"O${u(0x2019)}Neil, Ann" -> "o neil ann",
    s"Bj${u(0xf8)}rn ${u(0xd8)}stergaard" -> s"bj${u(0xf8)}rn ${u(0xf8)}stergaard", // no mark
    s"${u(0xc9)}mile Zola" -> "emile zola",
    "  " -> "",
    "" -> ""
  )

  test("golden name keys") {
    nameGolden.foreach { case (raw, key) => assert(normalizeName(raw) == key, raw) }
    assert(normalizeName(null) == "")
  }

  test("homonym number on NO-BREAK SPACE: clean keeps it, so no number is extracted") {
    assert(homonymNumber(s"Wei Wang${nbsp}0001").isEmpty)
  }
}
