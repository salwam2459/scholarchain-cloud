package scholarchain.core.normalization

import org.scalatest.funsuite.AnyFunSuite

/**
 * Pins the behavior of `hadoop-identifiers-v1`, moved from the Hadoop module. The first group of
 * tests is ported from the Phase 4 Hadoop IdentifiersSpec (same inputs, same outputs).
 */
class IdentifiersSpec extends AnyFunSuite {
  import Identifiers._

  test("the version string and scheme tokens are unchanged from Phase 4") {
    assert(Version == "hadoop-identifiers-v1")
    assert(all == Vector("doi", "arxiv", "openalex-work", "openalex-author", "orcid", "dblp-key"))
    assert(WorkSchemes == Set("doi", "arxiv", "openalex-work", "dblp-key"))
    assert(PersonSchemes == Set("orcid", "openalex-author"))
  }

  test("DOI: case, resolver, and doi: prefix forms meet on one key") {
    val forms = Vector(
      "10.0000/SYNTH.Alpha",
      "https://doi.org/10.0000/synth.alpha",
      "http://dx.doi.org/10.0000/Synth.Alpha",
      "doi:10.0000/synth.alpha",
      " 10.0000/synth.alpha "
    )
    assert(forms.map(doi).distinct == Vector(Right("10.0000/synth.alpha")))
    assert(doi("not-a-doi").isLeft)
  }

  test("arXiv: prefix, URL, and version forms meet; malformed IDs are refused") {
    val forms = Vector(
      "arXiv:0000.00001v2",
      "0000.00001",
      "https://arxiv.org/abs/0000.00001v1",
      "http://arxiv.org/pdf/0000.00001v3.pdf",
      "ARXIV:0000.00001",
      " https://www.arxiv.org/abs/0000.00001v12 "
    )
    assert(forms.map(arxiv).distinct == Vector(Right("0000.00001")))
    assert(arxiv("cs/0000001v2") == Right("cs/0000001"))
    assert(arxiv("12345").isLeft)
  }

  test("arXiv: old-style IDs with a subject class, five-digit new IDs, and empty input") {
    assert(arxiv("math.AG/0000001") == Right("math.ag/0000001"))
    assert(arxiv("hep-th/0000001v3") == Right("hep-th/0000001"))
    assert(arxiv("0000.12345v1") == Right("0000.12345"))
    assert(arxiv("0000.123").isLeft)
    assert(arxiv("").isLeft && arxiv("   ").isLeft && arxiv(null).isLeft)
  }

  test("OpenAlex IDs: prefix stripped, uppercase, letter checked") {
    assert(openAlexWork("https://openalex.org/w123") == Right("W123"))
    assert(openAlexAuthor("A9") == Right("A9"))
    assert(openAlexWork("A9").isLeft && openAlexAuthor("W1").isLeft && openAlexWork("Wx").isLeft)
  }

  test("OpenAlex IDs: both schemes and any prefix case, whitespace, and malformed shapes") {
    assert(openAlexWork("http://openalex.org/W5") == Right("W5"))
    assert(openAlexWork("HTTPS://OPENALEX.ORG/w5") == Right("W5"))
    assert(openAlexAuthor("  a77 ") == Right("A77"))
    assert(openAlexWork("https://openalex.org/W").isLeft)
    assert(openAlexWork("W12a").isLeft)
    assert(openAlexWork("https://openalex.org/works/W1").isLeft)
    assert(openAlexWork("").isLeft && openAlexAuthor(null).isLeft)
  }

  test("ORCID and dblp keys use core normalization; unknown schemes fail") {
    assert(orcid("https://orcid.org/0000-0000-0000-001x") == Right("0000-0000-0000-001X"))
    assert(orcid("0000-0000-0000-0000").isLeft)
    assert(dblpKey(" conf/x/Y20 ") == Right("conf/x/Y20"))
    assert(normalize("s2", "1").isLeft)
    assert(key(Doi_, "10.0000/a") == "doi|10.0000/a")
  }

  test("normalize dispatches every scheme to its function") {
    assert(normalize(Doi_, "DOI:10.0000/X") == Right("10.0000/x"))
    assert(normalize(Arxiv, "arXiv:0000.00001v2") == Right("0000.00001"))
    assert(normalize(OpenAlexWork, "w1") == Right("W1"))
    assert(normalize(OpenAlexAuthor, "a1") == Right("A1"))
    assert(normalize(OrcidScheme, "0000-0000-0000-0028") == Right("0000-0000-0000-0028"))
    assert(normalize(DblpKey, "conf/x/Y20") == Right("conf/x/Y20"))
    assert(normalize(OpenAlexWork, "a1").isLeft, "the scheme decides the letter")
  }

  test("stripPrefix removes the first matching prefix, ignoring case, once") {
    assert(stripPrefix("HTTPS://ror.org/0abc", Vector("https://ror.org/")) == "0abc")
    assert(stripPrefix("arxiv:arxiv:1", Vector("arxiv:")) == "arxiv:1")
    assert(stripPrefix("x", Vector.empty) == "x")
  }
}
