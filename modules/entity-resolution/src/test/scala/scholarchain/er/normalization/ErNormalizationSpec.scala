package scholarchain.er.normalization

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.normalization.TextNormalization

class ErNormalizationSpec extends AnyFunSuite {
  import ErNormalization._

  test("versions: er normalization builds on the core normalization and identifier versions") {
    assert(Version == "er-normalization-v2")
    assert(BuildsOn == Vector("hadoop-normalization-v2", "hadoop-identifiers-v1"))
  }

  // ---- titles

  test("inline tags join their neighbours, block tags separate words") {
    assert(stripTitleMarkup("H<sub>2</sub>O splitting") == "H2O splitting")
    assert(
      titleKey("Deep <i>Learning</i> for <mml:math><mml:mi>x</mml:mi></mml:math> data") ==
        "deep learning for x data"
    )
    assert(titleKey("Part one<br/>part two") == "part one part two")
  }

  test("HTML entities are decoded, and &amp; is decoded last") {
    assert(stripTitleMarkup("Smith &amp; Wesson &#233;t&#xE9;") == "Smith & Wesson été")
    assert(stripTitleMarkup("&amp;lt;i&amp;gt;") == "&lt;i&gt;")
    assert(titleKey("Caf&eacute; &lt;b&gt;") == TextNormalization.normalizeTitle("Caf&eacute; <b>"))
  }

  test("TeX math, commands, and BibTeX case braces are removed") {
    assert(titleKey("$\\alpha$-Shapes of {B}ayesian Nets") == "alpha shapes of bayesian nets")
    assert(titleKey("The \\emph{Fast} Way") == "the fast way")
  }

  test("a title without markup gets exactly core's normalizeTitle key") {
    val t = "Efficient   Müller–Synth Graphs: A Study!"
    assert(titleKey(t) == TextNormalization.normalizeTitle(t))
    assert(titleKey(null) == "")
  }

  test("titleTokens are the distinct key tokens") {
    assert(titleTokens("graph <i>graph</i> mining") == Set("graph", "mining"))
  }

  // ---- names

  test("name order: 'Family, Given' becomes 'Given Family'") {
    val p = parseName("Müller, Hans Peter")
    assert(p.givenNames == Vector("hans", "peter"))
    assert(p.family == "muller")
    assert(p.key == "hans peter muller")
    assert(parseName("Hans Peter Müller") == p)
  }

  test("generational suffixes are dropped in either position") {
    assert(parseName("Smith, Jr.").family == "smith")
    assert(parseName("John Smith Jr.").family == "smith")
    assert(parseName("Smith, John, III").key == "john smith")
  }

  test("initials: dotted, capital runs, and hyphenated given names") {
    assert(parseName("J.R.R. Tolkien").initials == "jrr")
    assert(parseName("JR Smith").initials == "jr")
    assert(parseName("Jean-Pierre Serre").initials == "jp")
    assert(parseName("J. Smith").firstGivenIsInitial)
    assert(!parseName("John Smith").firstGivenIsInitial)
    assert(parseName("John Ronald Smith").abbreviatedKey == "j r smith")
  }

  test("capital-initial runs in fullwidth or mathematical letters expand like ASCII (NFKC first)") {
    val ascii = parseName("JR Smith")
    assert(ascii.givenNames == Vector("j", "r") && ascii.key == "j r smith")
    Vector(
      "ＪＲ Smith", // fullwidth JR
      "𝐉𝐑 Smith", // mathematical bold JR
      "ＪＲ Ｓｍｉｔｈ", // fullwidth JR Smith
      "J​R Smith" // zero width space inside the run
    ).foreach { n =>
      val p = parseName(n)
      assert(p.key == ascii.key, n)
      assert(p.initials == "jr", n)
      assert(p.givenNames == ascii.givenNames, n)
    }
    assert(parseName("Chen" + 0xff0c.toChar + " Li").key == "li chen", "a fullwidth comma")
  }

  test("DOI and Semantic Scholar IDs are cleaned of invisible characters and edge spaces first") {
    val clean = Right("10.1000/abc")
    Vector(
      "​doi 10.1000/ABC", // zero width space before an ER-only prefix
      "﻿DOI: 10.1000/abc", // BOM before an ER-only prefix
      " https://www.doi.org/10.1000/abc　", // no-break and ideographic spaces at the edges
      "doi ​10.1000/abc" // invisible character after the prefix
    ).foreach(d => assert(doi(d) == clean, d.map(c => f"U+${c.toInt}%04X").mkString(" ")))
    // A non-ASCII space inside the value is still refused (core rule), never silently joined.
    assert(doi("10.1000/a bc").isLeft)
    val sha = "0123456789abcdef0123456789abcdef01234567"
    assert(semanticScholarPaper("​" + sha + " ") == Right(sha))
    assert(semanticScholarPaper("﻿CorpusId:0042") == Right("corpusid:42"))
    assert(semanticScholarAuthor(" 1741101​") == Right("1741101"))
    assert(semanticScholarAuthor("​").isLeft)
  }

  test("a dblp homonym number is dropped from the name and still visible") {
    assert(parseName("Wei Wang 0001").key == "wei wang")
    assert(homonymNumber("Wei Wang 0001").contains("0001"))
    assert(homonymNumber("Wei Wang").isEmpty)
  }

  test("a name with no letters gives an empty result") {
    assert(parseName("  ,  ").isEmpty)
    assert(parseName(null).isEmpty)
    assert(parseName("Madonna").givenNames.isEmpty)
    assert(parseName("Madonna").family == "madonna")
  }

  // ---- DOIs

  test("DOI prefixes: core prefixes plus www.doi.org, bare doi.org, and 'doi ' forms") {
    val expected = Right("10.1000/abc")
    Vector(
      "10.1000/ABC",
      "https://doi.org/10.1000/abc",
      "https://dx.doi.org/10.1000/abc",
      "doi:10.1000/abc",
      "https://www.doi.org/10.1000/abc",
      "doi.org/10.1000/abc",
      "DOI: 10.1000/abc",
      "doi 10.1000/abc"
    ).foreach(raw => assert(doi(raw) == expected, raw))
    assert(doi("not a doi").isLeft)
    assert(doi(null).isLeft)
  }

  // ---- Semantic Scholar

  test("Semantic Scholar paper IDs: SHA, URL, and corpus ID forms") {
    val sha = "649def34f8be52c8b66281af98ae884c09aef38b"
    assert(semanticScholarPaper(sha.toUpperCase) == Right(sha))
    assert(
      semanticScholarPaper(s"https://www.semanticscholar.org/paper/Some-Title/$sha") == Right(sha)
    )
    assert(
      semanticScholarPaper(s"https://api.semanticscholar.org/graph/v1/paper/$sha") == Right(sha)
    )
    assert(semanticScholarPaper("CorpusId:0012345") == Right("corpusid:12345"))
    assert(semanticScholarPaper("12345").isLeft)
    assert(semanticScholarPaper("").isLeft)
  }

  test("Semantic Scholar author IDs: digits or an author URL") {
    assert(semanticScholarAuthor("1741101") == Right("1741101"))
    assert(
      semanticScholarAuthor("https://www.semanticscholar.org/author/Jane-Doe/01741101") == Right(
        "1741101"
      )
    )
    assert(semanticScholarAuthor("A123").isLeft)
  }

  // ---- repository URLs

  test("repository URLs: scheme, www, .git, case, deep paths, scp form all agree") {
    val expected = Right("github.com/owner/repo")
    Vector(
      "https://github.com/Owner/Repo",
      "http://www.github.com/owner/repo/",
      "https://github.com/owner/repo.git",
      "git@github.com:owner/repo.git",
      "git+https://github.com/owner/repo",
      "https://github.com/owner/repo/tree/main/src?x=1",
      "github.com/owner/repo#readme"
    ).foreach(raw => assert(repositoryUrl(raw) == expected, raw))
    assert(repositoryUrl("https://gitlab.com/group/project") == Right("gitlab.com/group/project"))
  }

  test("repository URLs on other hosts or without a repository are not identities") {
    assert(repositoryUrl("https://example.org/owner/repo").isLeft)
    assert(repositoryUrl("https://github.com/owner").isLeft)
    assert(repositoryUrl("").isLeft)
  }
}
