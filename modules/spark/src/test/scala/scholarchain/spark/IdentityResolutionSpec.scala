package scholarchain.spark

import org.apache.spark.sql.Row
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.ResearcherId
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io.{DecisionRow, MentionRow}

/**
 * Identity rule `spark-identity-cluster-v2` on small fixtures: only ACCEPTED links merge, also
 * after transitive closure; two slots of one source work never merge; ORCID handling; adjudication
 * precedence; unknown mentions. Needs the Spark runtime.
 */
class IdentityResolutionSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val policy = "test-er-policy"
  private val idPolicy = s"$policy+spark-identity-cluster-v2"
  private val settings = IdentityResolution.Settings(policy, idPolicy, 20, 2)
  private val orcidX = SparkTestSupport.orcid("000000021825009")
  private val orcidY = SparkTestSupport.orcid("000000015109370")

  private def m(
      id: String,
      orcid: Option[String] = None,
      source: String = "DBLP",
      key: Option[String] = None,
      work: Option[String] = None,
      slot: Int = 1
  ) =
    MentionRow(
      s"mention:$id",
      s"work:${work.getOrElse(id)}",
      source,
      s"key/$id",
      slot,
      s"Name $id",
      orcid,
      key,
      "snap",
      "run"
    )

  private def d(
      s: String,
      t: String,
      outcome: String,
      adjudicated: Boolean = false,
      p: String = policy
  ) =
    DecisionRow(
      s"match-decision:$s-$t-$adjudicated",
      s"mention:$s",
      s"mention:$t",
      outcome,
      0.9,
      p,
      "run-er",
      adjudicated
    )

  private def resolve(
      mentions: Seq[MentionRow],
      decisions: Seq[DecisionRow]
  ): IdentityResolution.Output = {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    IdentityResolution.resolve(mentions.toDS(), decisions.toDS(), settings)
  }

  private def byMention(o: IdentityResolution.Output): Map[String, Row] =
    o.mentionIdentity
      .collect()
      .map(r => r.getAs[String]("mentionId").stripPrefix("mention:") -> r)
      .toMap

  test("a chain of ACCEPTED links with a REJECTED pair inside is not merged") {
    // p~q ACCEPTED, q~r ACCEPTED, but p~r REJECTED: transitive closure would merge a REJECTED pair.
    val o = resolve(
      Seq(m("p"), m("q"), m("r"), m("s"), m("t")),
      Seq(
        d("p", "q", "ACCEPTED"),
        d("q", "r", "ACCEPTED"),
        d("p", "r", "REJECTED"),
        d("s", "t", "ACCEPTED")
      )
    )
    val x = byMention(o)
    Seq("p", "q", "r").foreach { k =>
      assert(x(k).getAs[String]("resolutionStatus") == "SINGLETON", k)
      assert(x(k).getAs[Seq[String]]("reasonCodes") == Seq("CLUSTER_CONTRADICTED_BY_REJECTED"), k)
    }
    assert(Set("p", "q", "r").map(k => x(k).getAs[String]("researcherId")).size == 3)
    assert(x("s").getAs[String]("researcherId") == x("t").getAs[String]("researcherId"))
    assert(o.stats("contradictedClusters") == 1L && o.stats("mentionsInContradictedClusters") == 3L)
    assert(o.stats("researchers") == 4L)
  }

  test("an UNRESOLVED or CONFLICT pair inside an accepted cluster also blocks the merge") {
    val o = resolve(
      Seq(m("a"), m("b"), m("c"), m("e"), m("f"), m("g")),
      Seq(
        d("a", "b", "ACCEPTED"),
        d("b", "c", "ACCEPTED"),
        d("a", "c", "UNRESOLVED"),
        d("e", "f", "ACCEPTED"),
        d("f", "g", "ACCEPTED"),
        d("e", "g", "CONFLICT")
      )
    )
    val x = byMention(o)
    assert(x("a").getAs[Seq[String]]("reasonCodes") == Seq("CLUSTER_CONTRADICTED_BY_UNRESOLVED"))
    assert(x("g").getAs[Seq[String]]("reasonCodes") == Seq("CLUSTER_CONTRADICTED_BY_CONFLICT"))
    assert(o.stats("researchersMerged") == 0L && o.stats("researchers") == 6L)
  }

  test("one ORCID iD gives an ORCID researcher ID; two ORCID iDs in a cluster block the merge") {
    val o = resolve(
      Seq(m("a", Some(orcidX)), m("b"), m("c", Some(orcidY)), m("e", Some(orcidX))),
      Seq(d("a", "b", "ACCEPTED"), d("c", "e", "ACCEPTED"))
    )
    val x = byMention(o)
    // {c, e} carries Y and X: not merged, so c (Y) and e (X) are singletons. {a, b} carries X, and
    // so does e: X is shared by two researchers, so neither uses it as its ID. c keeps Y.
    assert(x("c").getAs[Seq[String]]("reasonCodes") == Seq("CLUSTER_ORCID_CONFLICT"))
    assert(x("e").getAs[String]("resolutionStatus") == "SINGLETON")
    val researchers = o.researchers.collect().map(r => r.getAs[String]("researcherId") -> r).toMap
    val ab = researchers(x("a").getAs[String]("researcherId"))
    assert(ab.getAs[String]("idKind") == "IDENTITY")
    assert(ab.getAs[Seq[String]]("reasonCodes").contains("ORCID_SHARED_ACROSS_RESEARCHERS"))
    val cId = x("c").getAs[String]("researcherId")
    assert(cId == ResearcherId.orcid(orcidY).toOption.get)
    assert(researchers(cId).getAs[String]("idKind") == "ORCID")
  }

  test("a researcher whose only ORCID iD is its own gets researcher:v1:orcid") {
    val o = resolve(Seq(m("a", Some(orcidX)), m("b")), Seq(d("a", "b", "ACCEPTED")))
    val r = o.researchers.collect()
    assert(r.length == 1)
    assert(r.head.getAs[String]("researcherId") == ResearcherId.orcid(orcidX).toOption.get)
    assert(r.head.getAs[Seq[Row]]("externalIds").map(_.getAs[String]("scheme")) == Seq("orcid"))
  }

  test("an adjudicated decision supersedes the base decision for the same pair") {
    val o = resolve(
      Seq(m("a"), m("b"), m("c"), m("e")),
      Seq(
        d("a", "b", "UNRESOLVED"),
        d("a", "b", "ACCEPTED", adjudicated = true),
        d("c", "e", "ACCEPTED"),
        d("c", "e", "UNRESOLVED", adjudicated = true)
      )
    )
    val x = byMention(o)
    assert(x("a").getAs[String]("researcherId") == x("b").getAs[String]("researcherId"))
    assert(x("c").getAs[String]("researcherId") != x("e").getAs[String]("researcherId"))
    assert(o.stats("decisionsSupersededByAdjudication") == 2L)
  }

  test("a decision naming an unknown mention is an identity violation and merges nothing") {
    val o = resolve(Seq(m("a"), m("b")), Seq(d("a", "zz", "ACCEPTED"), d("a", "b", "REJECTED")))
    val v = o.identityViolations.collect()
    assert(v.map(_.getAs[String]("code")).toSeq == Seq("DECISION_TARGET_MENTION_UNKNOWN"))
    assert(o.stats("identityViolations") == 1L && o.stats("researchers") == 2L)
    assert(
      byMention(o)("a").getAs[Seq[String]]("reasonCodes") == Seq(
        "HAS_REJECTED_DECISION",
        "NO_ACCEPTED_DECISION"
      )
    )
  }

  test("two slots of one source work joined through a third mention are not merged") {
    // dblp work w: p1 (slot 1), p2 (slot 2); OpenAlex q1. p1~q1 and p2~q1 ACCEPTED, no p1~p2.
    val o = resolve(
      Seq(
        m("p1", work = Some("w"), slot = 1),
        m("p2", work = Some("w"), slot = 2),
        m("q1", source = "OPENALEX", work = Some("w")),
        m("s1", work = Some("v"), slot = 1),
        m("s2", source = "OPENALEX", work = Some("v"))
      ),
      Seq(d("p1", "q1", "ACCEPTED"), d("p2", "q1", "ACCEPTED"), d("s1", "s2", "ACCEPTED"))
    )
    val x = byMention(o)
    Seq("p1", "p2", "q1").foreach { k =>
      assert(x(k).getAs[String]("resolutionStatus") == "SINGLETON", k)
      assert(
        x(k).getAs[Seq[String]]("reasonCodes") == Seq(IdentityResolution.SameSourceWorkCode),
        k
      )
    }
    assert(Set("p1", "p2", "q1").map(k => x(k).getAs[String]("researcherId")).size == 3)
    // Control: one dblp slot and one OpenAlex mention of the same work ID still merge (two sources).
    assert(x("s1").getAs[String]("researcherId") == x("s2").getAs[String]("researcherId"))
    assert(x("s1").getAs[String]("resolutionStatus") == "MERGED")
    assert(o.stats("clustersWithSameSourceWorkMentions") == 1L)
    assert(o.stats("contradictedClusters") == 1L && o.stats("researchers") == 4L)
  }

  test("a same-work conflict and a REJECTED pair in one cluster report both reason codes") {
    val o = resolve(
      Seq(m("p1", work = Some("w"), slot = 1), m("p2", work = Some("w"), slot = 2), m("q1")),
      Seq(d("p1", "q1", "ACCEPTED"), d("p2", "q1", "ACCEPTED"), d("p1", "p2", "REJECTED"))
    )
    assert(
      byMention(o)("q1").getAs[Seq[String]]("reasonCodes") == Seq(
        "CLUSTER_CONTRADICTED_BY_REJECTED",
        IdentityResolution.SameSourceWorkCode
      )
    )
  }

  test("decisions under another ER policy version fail the run") {
    SparkTestSupport.requireSparkRuntime(this)
    val e = intercept[IllegalStateException](
      resolve(Seq(m("a"), m("b")), Seq(d("a", "b", "ACCEPTED", p = "other")))
    )
    assert(e.getMessage.contains("not under ER policy"))
  }
}
