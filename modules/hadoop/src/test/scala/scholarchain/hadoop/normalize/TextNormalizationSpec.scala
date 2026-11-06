package scholarchain.hadoop.normalize

import org.scalatest.funsuite.AnyFunSuite

class TextNormalizationSpec extends AnyFunSuite {
  import TextNormalization.*

  test("collapse: NFKC, whitespace runs including line breaks become one space, trimmed") {
    assert(collapse("  A <i>\n  Study\tof\r\n x ") == "A <i> Study of x")
    assert(collapse("ﬁne") == "fine") // NFKC folds the ligature
    assert(collapse(null) == "")
  }

  test("clean is lossless (NFC only): compatibility characters survive, whitespace collapses") {
    assert(clean(" Ωmega\n 𝔘  ﬁne x² ") == "Ωmega 𝔘 ﬁne x²")
    assert(clean("Müller") == "Müller") // NFC composes, which changes no visible character
    assert(collapse("Ωmega 𝔘 ﬁne x²") == "Ωmega U fine x2", "collapse folds; keys only")
    assert(clean(null) == "")
  }

  test("names: homonym number dropped, diacritics folded, punctuation split, lowercase") {
    assert(normalizeName("Jürgen Müller 0001") == "jurgen muller")
    assert(normalizeName("  Jean-Pierre   O'Neil ") == "jean pierre o neil")
    assert(normalizeName("ZOË ÅNGSTRÖM") == "zoe angstrom")
    assert(normalizeName("Wei Wang 0001") == normalizeName("Wei Wang"))
    assert(
      normalizeName("Agent 007") == "agent 007",
      "only a four-digit suffix is a homonym number"
    )
    assert(normalizeName("李 小龙") == "李 小龙", "non-Latin letters are kept")
  }

  test("homonym number is extracted from the raw name") {
    assert(homonymNumber("Wei Wang 0001").contains("0001"))
    assert(homonymNumber("Wei Wang").isEmpty)
  }

  test("titles: markup text and punctuation removed, case and diacritics folded") {
    assert(
      normalizeTitle("A Synthetic Study of\n  Multiline Titles.") ==
        "a synthetic study of multiline titles"
    )
    assert(normalizeTitle("Über-Graphs: A Café Study!") == "uber graphs a cafe study")
    assert(normalizeTitle("...") == "")
  }

  test("venue source key is the first two key segments") {
    assert(venueSourceKey("conf/kdd/Smith19").contains("conf/kdd"))
    assert(venueSourceKey("journals/tkde/X20").contains("journals/tkde"))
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

  test("arXiv links give the arXiv ID") {
    assert(arxivFromLink("https://arxiv.org/abs/0000.00001").contains("0000.00001"))
    assert(arxivFromLink("http://www.arxiv.org/abs/cs/0000001v2").contains("cs/0000001v2"))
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
}
