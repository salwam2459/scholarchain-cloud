package scholarchain.spark

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{CoauthorEdgeId, CoauthorPair, ResearcherId, TimeWindow}
import scholarchain.spark.identity.{ExternalIdCol, IdentityResolution}
import scholarchain.spark.jobs.CoauthorGraphJob

/** Pure identity and edge rules (no Spark runtime; runs on every OS). */
class IdentityRulesSpec extends AnyFunSuite {

  private def none = Map.empty[String, Long]

  test("a mention without any decision is preserved with NO_MATCH_CANDIDATE") {
    assert(
      IdentityResolution.reasonCodes(false, Nil, false, false, singleton = true, none, false) ==
        Seq("NO_MATCH_CANDIDATE")
    )
  }

  test("a mention with only non-ACCEPTED decisions names each outcome it has") {
    val codes = IdentityResolution.reasonCodes(
      false,
      Nil,
      false,
      false,
      singleton = true,
      Map("UNRESOLVED" -> 2L, "CONFLICT" -> 1L, "REJECTED" -> 0L),
      false
    )
    assert(codes == Seq("HAS_CONFLICT_DECISION", "HAS_UNRESOLVED_DECISION", "NO_ACCEPTED_DECISION"))
  }

  test("a contradicted cluster member names the contradicting outcomes and an ORCID conflict") {
    val codes = IdentityResolution.reasonCodes(
      true,
      Seq("REJECTED", "UNRESOLVED", "REJECTED"),
      true,
      false,
      singleton = true,
      Map("ACCEPTED" -> 1L),
      true
    )
    assert(
      codes == Seq(
        "CLUSTER_CONTRADICTED_BY_REJECTED",
        "CLUSTER_CONTRADICTED_BY_UNRESOLVED",
        "CLUSTER_ORCID_CONFLICT",
        "INVALID_ORCID_IGNORED"
      )
    )
  }

  test("a contradicted cluster with two slots of one source work names that conflict") {
    val codes = IdentityResolution.reasonCodes(
      true,
      Nil,
      false,
      true,
      singleton = true,
      Map("ACCEPTED" -> 1L),
      false
    )
    assert(codes == Seq("CLUSTER_SAME_SOURCE_WORK_MENTIONS"))
  }

  test("a cleanly merged mention has no reason code") {
    assert(
      IdentityResolution
        .reasonCodes(false, Nil, false, false, singleton = false, Map("ACCEPTED" -> 3L), false)
        .isEmpty
    )
  }

  test("researcher IDs come from core: ORCID-based or identity-based") {
    val o = SparkTestSupport.orcid("000000021825009")
    assert(
      IdentityResolution
        .researcherId("ORCID", o, "ignored", "p") == ResearcherId.orcid(o).toOption.get
    )
    assert(
      IdentityResolution.researcherId("IDENTITY", null, "mention:a", "p") ==
        ResearcherId.identity("p", "mention:a").toOption.get
    )
    assertThrows[IllegalArgumentException](
      IdentityResolution.researcherId("ORCID", "bad", "a", "p")
    )
  }

  test("external IDs: normalized ORCID plus the source person key under its scheme") {
    val o = SparkTestSupport.orcid("000000021825009")
    assert(
      IdentityResolution.externalIds("OPENALEX", o, "https://openalex.org/A123") ==
        Seq(ExternalIdCol("orcid", o), ExternalIdCol("openalex-author", "A123"))
    )
    assert(
      IdentityResolution.externalIds("DBLP", null, " homepages/x ") == Seq(
        ExternalIdCol("dblp-person", "homepages/x")
      )
    )
    assert(IdentityResolution.externalIds("CROSSREF", "not-an-orcid", "k").isEmpty)
  }

  test("edge IDs are core CoauthorEdgeId values and reject a non-canonical pair") {
    val a = ResearcherId.identity("p", "a").toOption.get
    val b = ResearcherId.identity("p", "b").toOption.get
    val (lo, hi) = CoauthorPair.canonical(a, b).toOption.get
    assert(
      CoauthorGraphJob.edgeId(lo, hi, 2001, 2004, "c") ==
        CoauthorEdgeId.of(lo, hi, TimeWindow(2001, 2004), "c").toOption.get
    )
    assert(
      CoauthorGraphJob.edgeId(lo, hi, 2001, 2004, "c") != CoauthorGraphJob.edgeId(
        lo,
        hi,
        2001,
        2002,
        "c"
      )
    )
    assertThrows[IllegalArgumentException](CoauthorGraphJob.edgeId(hi, lo, 2001, 2004, "c"))
    assert(CoauthorGraphJob.canonical(a, a).isEmpty)
  }
}
