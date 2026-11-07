package scholarchain.er.features

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.SourceType
import scholarchain.er.TestData
import scholarchain.er.TestData.Author
import scholarchain.er.context.Affiliations
import scholarchain.er.identifiers.{IdComparison, IdScheme}
import scholarchain.er.normalization.ErNormalization.parseName

class ResearcherFeaturesSpec extends AnyFunSuite {
  import ResearcherFeatures._

  private def near(a: Double, b: Double, eps: Double = 1e-3): Boolean = math.abs(a - b) < eps

  // ---- similarity measures

  test("Jaro-Winkler hand-checked values") {
    assert(near(Similarity.jaroWinkler("martha", "marhta"), 0.961))
    assert(near(Similarity.jaroWinkler("dwayne", "duane"), 0.84))
    assert(near(Similarity.jaroWinkler("dixon", "dicksonx"), 0.813))
    assert(Similarity.jaroWinkler("", "") == 1.0)
    assert(Similarity.jaroWinkler("a", "") == 0.0)
    assert(Similarity.jaroWinkler("abc", "xyz") == 0.0)
  }

  test("Jaccard: shared over union, undefined for two empty sets") {
    assert(Similarity.jaccard(Set(1, 2), Set(2, 3)).contains(1.0 / 3))
    assert(Similarity.jaccard(Set.empty[Int], Set.empty[Int]).isEmpty)
  }

  // ---- each feature function

  test("nameSimilarity: identical names give 1, different given names reduce it") {
    assert(nameSimilarity(parseName("John Smith"), parseName("Smith, John"), 0.9).contains(1.0))
    val johnJoan = nameSimilarity(parseName("John Smith"), parseName("Joan Smith"), 0.9).get
    assert(johnJoan < 0.9 && johnJoan > 0.8)
    assert(nameSimilarity(parseName(""), parseName("John Smith"), 0.9).isEmpty)
  }

  test(
    "nameSimilarity: an initial matches with the abbreviation discount, a wrong initial gives 0"
  ) {
    assert(nameSimilarity(parseName("J. Smith"), parseName("John Smith"), 0.9).contains(0.9))
    assert(nameSimilarity(parseName("K. Smith"), parseName("John Smith"), 0.9).contains(0.0))
    assert(nameSimilarity(parseName("Smith"), parseName("John Smith"), 0.9).contains(0.9))
  }

  test(
    "initialsCompatibility levels: equal 1.0, subsequence 0.8, same first 0.2, different first 0"
  ) {
    assert(
      initialsCompatibility(parseName("J. R. Smith"), parseName("John R. Smith")).contains(1.0)
    )
    assert(
      initialsCompatibility(parseName("J. Smith"), parseName("John Ronald Smith")).contains(0.8)
    )
    assert(initialsCompatibility(parseName("J. K. Smith"), parseName("J. R. Smith")).contains(0.2))
    assert(initialsCompatibility(parseName("K. Smith"), parseName("J. Smith")).contains(0.0))
    assert(initialsCompatibility(parseName("Smith"), parseName("J. Smith")).isEmpty)
  }

  test("authorOrderSimilarity: relative position in the team") {
    assert(authorOrderSimilarity(1, 3, 1, 5).contains(1.0))
    assert(authorOrderSimilarity(1, 3, 3, 3).contains(0.0))
    assert(authorOrderSimilarity(2, 3, 1, 1).contains(0.5))
    assert(authorOrderSimilarity(4, 3, 1, 1).isEmpty)
  }

  test("coauthorOverlap saturates at the configured count") {
    assert(coauthorOverlap(0, 2).contains(0.0))
    assert(coauthorOverlap(1, 2).contains(0.5))
    assert(coauthorOverlap(5, 2).contains(1.0))
    assert(coauthorOverlap(-1, 2).isEmpty)
  }

  test(
    "affiliationCompatibility: shared institution or organization key, else 0; unknown is None"
  ) {
    val a = Affiliations(Set("institution:v1:x"), Set("mit"))
    assert(
      affiliationCompatibility(Some(a), Some(Affiliations(Set("institution:v1:x"), Set())))
        .contains(1.0)
    )
    assert(affiliationCompatibility(Some(a), Some(Affiliations(Set(), Set("mit")))).contains(1.0))
    assert(
      affiliationCompatibility(Some(a), Some(Affiliations(Set("y"), Set("cmu")))).contains(0.0)
    )
    assert(affiliationCompatibility(Some(a), None).isEmpty)
    assert(affiliationCompatibility(Some(a), Some(Affiliations(Set(), Set()))).isEmpty)
  }

  test("orcidAgreement and externalIdAgreement read the exact-ID comparison") {
    val orcidDiffers = IdComparison(Vector(), Vector(IdScheme.Orcid))
    assert(orcidAgreement(orcidDiffers).contains(0.0))
    assert(orcidAgreement(IdComparison(Vector(IdScheme.Orcid), Vector())).contains(1.0))
    assert(orcidAgreement(IdComparison.none).isEmpty)
    assert(
      externalIdAgreement(IdComparison(Vector(IdScheme.OpenAlexAuthor), Vector())).contains(1.0)
    )
    assert(externalIdAgreement(IdComparison(Vector(), Vector(IdScheme.DblpPerson))).contains(0.0))
    assert(
      externalIdAgreement(
        IdComparison(Vector(IdScheme.OpenAlexAuthor), Vector(IdScheme.DblpPerson))
      )
        .contains(0.5)
    )
    assert(externalIdAgreement(orcidDiffers).isEmpty, "ORCID is decided by rules, not this feature")
  }

  test("orcidProfileListsWork: listed 1, known DOI not listed 0, no DOI None") {
    assert(orcidProfileListsWork(Set("10.1/a"), Some("10.1/a")).contains(1.0))
    assert(orcidProfileListsWork(Set("10.1/a"), Some("10.1/b")).contains(0.0))
    assert(orcidProfileListsWork(Set("10.1/a"), None).isEmpty)
  }

  test(
    "titleSimilarity, yearProximity, venueCompatibility, citationNeighborhood, sourceReliability"
  ) {
    assert(titleSimilarity(Set("a", "b"), Set("b")).contains(0.5))
    assert(titleSimilarity(Set(), Set("b")).isEmpty)
    assert(yearProximity(0, 30).contains(1.0))
    assert(yearProximity(15, 30).contains(0.5))
    assert(yearProximity(45, 30).contains(0.0))
    assert(yearProximity(-1, 30).isEmpty)
    assert(venueCompatibility(Some("v"), Some("v")).contains(1.0))
    assert(venueCompatibility(Some("v"), Some("w")).contains(0.0))
    assert(venueCompatibility(None, Some("w")).isEmpty)
    assert(citationNeighborhood(Some(Set("w1", "w2")), Some(Set("w2"))).contains(0.5))
    assert(citationNeighborhood(None, Some(Set("w2"))).isEmpty)
    val table = Map[SourceType, Double](SourceType.Dblp -> 1.0, SourceType.OpenAlex -> 0.9)
    assert(sourceReliability(SourceType.Dblp, SourceType.OpenAlex, table).contains(0.9))
    assert(sourceReliability(SourceType.Dblp, SourceType.Crossref, table).isEmpty)
  }

  // ---- extraction

  private val params = TestData.policy.features

  test("without context the J06 features are used, and context-only features are unavailable") {
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/A1",
      "Graph Mining",
      Some(2000),
      Vector(Author("Ana Synth"))
    )
    val wb = TestData.work(
      SourceType.Dblp,
      "conf/b/B1",
      "Other Topic",
      Some(2001),
      Vector(Author("Ana Synth"))
    )
    val c = TestData.mentionCandidate(
      wa,
      1,
      wb,
      1,
      TestData.nameOnlyJ06 ++ Map("titleTokenJaccard" -> 0.25)
    )
    val fv = extract(c, scholarchain.er.context.EntityContext.empty, IdComparison.none, params)
    assert(fv.derivation == "j06")
    assert(fv.get(NameSimilarity).contains(1.0))
    assert(fv.get(InitialsCompatibility).contains(1.0))
    assert(fv.get(TitleSimilarity).contains(0.25))
    assert(fv.get(CoauthorOverlap).contains(0.0))
    Vector(
      AuthorOrderSimilarity,
      AffiliationCompatibility,
      OrcidProfileListsWork,
      YearProximity,
      VenueCompatibility,
      CitationNeighborhood
    ).foreach(n => assert(fv.get(n).isEmpty, n))
    assert(fv.values.map(_._1) == ResearcherFeatures.all)
  }

  test("with context the features are recomputed from the source records") {
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/A1",
      "Graph <i>Mining</i>",
      Some(2000),
      Vector(Author("Smith, Ana"), Author("Bo Lee")),
      venue = Some("conf/a")
    )
    val wb = TestData.work(
      SourceType.OpenAlex,
      "W1",
      "Graph Mining",
      Some(2010),
      Vector(Author("Bo Lee"), Author("Ana Smith")),
      venue = Some("conf/a"),
      doi = Some("10.1/x")
    )
    val p = TestData.profile(TestData.OrcidA, "Ana Smith", Vector("10.1/x"), Vector("MIT"))
    val wa2 =
      wa.copy(authors = wa.authors.updated(0, wa.authors(0).copy(orcid = Some(TestData.OrcidA))))
    val c = TestData.mentionCandidate(
      wa2,
      1,
      wb,
      2,
      TestData.nameOnlyJ06 ++ Map("coauthorOverlap" -> 1.0)
    )
    val ctx = TestData.context(Vector(wa2, wb), Vector(p))
    val fv = extract(c, ctx, IdComparison.none, params)
    assert(fv.derivation == "context")
    assert(fv.get(NameSimilarity).contains(1.0), "name order is normalized")
    assert(fv.get(TitleSimilarity).contains(1.0), "markup is stripped")
    assert(fv.get(YearProximity).exists(v => near(v, 1.0 - 10.0 / params.yearHorizon)))
    assert(fv.get(VenueCompatibility).contains(1.0))
    assert(fv.get(AuthorOrderSimilarity).contains(0.0))
    assert(fv.get(CoauthorOverlap).contains(0.5))
    assert(fv.get(OrcidProfileListsWork).contains(1.0))
    assert(fv.get(AffiliationCompatibility).isEmpty, "only one side has affiliations")
    assert(fv.get(SourceReliability).contains(params.sourceReliability(SourceType.OpenAlex)))
  }

  test("with context a single-author team makes coauthor overlap unavailable") {
    val wa =
      TestData.work(SourceType.Dblp, "conf/a/A1", "T one", Some(2000), Vector(Author("Ana Smith")))
    val wb = TestData.work(
      SourceType.Dblp,
      "conf/b/B1",
      "T two",
      Some(2000),
      Vector(Author("Ana Smith"), Author("Bo Lee"))
    )
    val c = TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06)
    val fv = extract(c, TestData.context(Vector(wa, wb)), IdComparison.none, params)
    assert(fv.get(CoauthorOverlap).isEmpty)
  }
}
