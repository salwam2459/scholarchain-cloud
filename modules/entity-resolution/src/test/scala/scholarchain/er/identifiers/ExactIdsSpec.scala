package scholarchain.er.identifiers

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.er.TestData

class ExactIdsSpec extends AnyFunSuite {
  import IdScheme._

  test("the six required exact identifier families exist, with ORCID, DOI, arXiv authoritative") {
    val tokens = IdScheme.all.map(_.token).toSet
    Vector(
      "doi",
      "arxiv",
      "orcid",
      "openalex-author",
      "openalex-work",
      "s2-author",
      "s2-paper",
      "repository-url"
    )
      .foreach(t => assert(tokens.contains(t), t))
    assert(IdScheme.all.filter(_.authoritative).toSet == Set(Orcid, Doi, Arxiv))
  }

  test("test ORCID fixtures are valid iDs") {
    assert(scholarchain.core.Orcid.isValid(TestData.OrcidA))
    assert(scholarchain.core.Orcid.isValid(TestData.OrcidB))
  }

  test("each scheme normalizes its spellings to one value") {
    assert(Orcid.normalize(" https://orcid.org/0000-0002-1825-0097 ") == Right(TestData.OrcidA))
    assert(Doi.normalize("https://doi.org/10.1/AB") == Right("10.1/ab"))
    assert(Arxiv.normalize("arXiv:2101.00001v2") == Right("2101.00001"))
    assert(OpenAlexAuthor.normalize("https://openalex.org/a123") == Right("A123"))
    assert(OpenAlexWork.normalize("W99") == Right("W99"))
    assert(RepositoryUrl.normalize("https://github.com/A/B.git") == Right("github.com/a/b"))
    assert(SemanticScholarAuthor.normalize("042") == Right("42"))
    assert(DblpPerson.normalize("Wei Wang 0001") == Right("wei wang|0001"))
    assert(DblpPerson.normalize("Wei Wang").isLeft)
  }

  test("an invalid raw value is kept for audit and never matches") {
    val s = IdSet.empty.add(Orcid, Some("0000-0000-0000-0000"))
    assert(s.get(Orcid).isEmpty)
    assert(s.invalid == Vector("orcid" -> "0000-0000-0000-0000"))
    assert(ExactIds.compare(s, s, IdFamily.Person) == IdComparison.none)
  }

  test("same value agrees, different values disagree, one-sided gives no evidence") {
    val a = IdSet.empty.add(Orcid, Some(TestData.OrcidA)).add(OpenAlexAuthor, Some("A1"))
    val b = IdSet.empty.add(Orcid, Some(TestData.OrcidB)).add(OpenAlexAuthor, Some("A1"))
    val c = IdSet.empty.add(OpenAlexAuthor, Some("A2"))
    val ab = ExactIds.compare(a, b, IdFamily.Person)
    assert(ab.agreements == Vector(OpenAlexAuthor))
    assert(ab.disagreements == Vector(Orcid))
    assert(ab.hasAuthoritativeConflict)
    val ac = ExactIds.compare(a, c, IdFamily.Person)
    assert(ac.agreements.isEmpty && ac.disagreements == Vector(OpenAlexAuthor))
    assert(!ac.hasAuthoritativeConflict)
    assert(ExactIds.compare(a, IdSet.empty, IdFamily.Person) == IdComparison.none)
  }

  test("a shared value among several agrees (preprint and published DOI)") {
    val a = IdSet.empty.add(Doi, Some("10.1/a")).add(Doi, Some("10.1/b"))
    val b = IdSet.empty.add(Doi, Some("10.1/B"))
    assert(ExactIds.compare(a, b, IdFamily.Work).agreements == Vector(Doi))
  }

  test("comparison is limited to the requested family") {
    val a = IdSet.empty.add(Doi, Some("10.1/a")).add(Orcid, Some(TestData.OrcidA))
    val b = IdSet.empty.add(Doi, Some("10.1/b")).add(Orcid, Some(TestData.OrcidA))
    assert(ExactIds.compare(a, b, IdFamily.Person) == IdComparison(Vector(Orcid), Vector.empty))
    assert(ExactIds.compare(a, b, IdFamily.Work) == IdComparison(Vector.empty, Vector(Doi)))
  }

  test("merge is sorted and distinct") {
    val m = IdComparison(Vector(Orcid), Vector()).merge(
      IdComparison(Vector(DblpPerson, Orcid), Vector(Doi))
    )
    assert(m.agreements == Vector(DblpPerson, Orcid))
    assert(m.disagreements == Vector(Doi))
  }
}
