package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{EntityKeyId, ExternalIdScheme, IdNamespace, ResearcherId, SourceType}
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io._
import scholarchain.spark.jobs.{CanonicalAuthorshipJob, ResearcherIdentityExport}

/**
 * The `researcher-identity` table on a hand-checkable identity fixture, through identity
 * resolution, job 1, and the export. Needs the Spark runtime.
 *
 * {{{
 *   w1 2001 (dblp): h1 "Jie Liu 0001" (dblp key l/Liu:Jie:0001), x1 "Maria Garcia" (ORCID X,
 *                   dblp key g/Garcia:Maria)
 *   w2 2003 (dblp): h2 "Jie Liu 0002" (dblp key l/Liu:Jie:0002), u1 "Sam Park"
 *   w3 2004 (dblp): u2 "S. Park"
 *   cr2 2004 (crossref): c1 "Lee Kim"
 *   x2 (OpenAlex work oa1, no authorship): "María García" (ORCID X, OpenAlex author A123)
 *   x3 (Crossref work cr1, no authorship): "Maria Garcia"
 * }}}
 * Decisions: x1~x2 ACCEPTED with confidence 0.55; x1~x3 ACCEPTED with confidence 0.8; u1~u2
 * UNRESOLVED.
 *
 * Researchers: H1 {h1}, H2 {h2} (homonyms, never merged: no decision), X {x1, x2, x3} (MERGED,
 * ORCID researcher ID, three external IDs), U1 {u1}, U2 {u2} (UNRESOLVED, kept apart), C {c1}.
 *
 * Affiliation records (core AuthorAffiliation rows):
 * {{{
 *   x2 (OpenAlex): institutions [instA, instB], raw ["Universidad Uno"]  (instB has no record)
 *   x3 (Crossref): raw-only ["Dept. of CS, Universidad Uno", "Instituto Dos"]
 *   c1 (Crossref): raw-only ["A Lab", "B Center", "C Institute"]
 *   u2 with work w1 (not u2's work w3): work mismatch, ignored
 *   mention:zz (no such mention): unknown mention, ignored
 * }}}
 * Institutions: instA "Universidad Uno", instZ "Unused Institute".
 */
class ResearcherIdentityExportSpec extends AnyFunSuite with BeforeAndAfterAll {

  override def afterAll(): Unit = SparkTestSupport.releaseCaches()

  private val s = SparkTestSupport.settings
  private val policy = s.identityPolicyVersion
  private val ctx = SparkTestSupport.ctx
  private val orcidX = SparkTestSupport.orcid("000000021825009")

  private def m(
      id: String,
      work: String,
      pos: Int,
      name: String,
      source: String = "DBLP",
      orcid: Option[String] = None,
      key: Option[String] = None
  ) =
    MentionRow(
      s"mention:$id",
      s"work:$work",
      source,
      s"key/$work",
      pos,
      name,
      orcid,
      key,
      "snap",
      ctx.hadoopRunId
    )

  private val years = Map("w1" -> 2001, "w2" -> 2003, "w3" -> 2004, "cr2" -> 2004)
  private val workSource = Map("cr2" -> "CROSSREF").withDefaultValue("DBLP")

  private val mentions = Seq(
    m("h1", "w1", 1, "Jie Liu 0001", key = Some("l/Liu:Jie:0001")),
    m("x1", "w1", 2, "Maria Garcia", orcid = Some(orcidX), key = Some("g/Garcia:Maria")),
    m("h2", "w2", 1, "Jie Liu 0002", key = Some("l/Liu:Jie:0002")),
    m("u1", "w2", 2, "Sam Park"),
    m("u2", "w3", 1, "S. Park"),
    m("c1", "cr2", 1, "Lee Kim", source = "CROSSREF"),
    m(
      "x2",
      "oa1",
      1,
      "María García",
      source = "OPENALEX",
      orcid = Some(orcidX),
      key = Some("https://openalex.org/A123")
    ),
    m("x3", "cr1", 1, "Maria Garcia", source = "CROSSREF")
  )

  /** Mentions with no authorship record (so no researchers row of their own). */
  private val unauthored = Set("mention:x2", "mention:x3")

  private def decision(a: String, b: String, outcome: String, confidence: Double) =
    DecisionRow(
      s"match-decision:$a-$b",
      s"mention:$a",
      s"mention:$b",
      outcome,
      confidence,
      s.acceptedErPolicyVersion,
      ctx.erRunId,
      adjudicated = false
    )

  private def inst(key: String) =
    EntityKeyId.of(IdNamespace.Institution, "synthetic-institution", key).toOption.get
  private lazy val instA = inst("a")
  private lazy val instB = inst("b")
  private lazy val instZ = inst("z")

  private def aff(
      mention: String,
      work: String,
      source: String,
      ids: Seq[String],
      raw: Seq[String]
  ) =
    AffiliationRow(s"mention:$mention", s"work:$work", source, ids, raw, "snap", ctx.hadoopRunId)

  private lazy val affiliations = Seq(
    aff("x2", "oa1", "OPENALEX", Seq(instA, instB).sorted, Seq("Universidad Uno")),
    aff("x3", "cr1", "CROSSREF", Seq.empty, Seq("Dept. of CS, Universidad Uno", "Instituto Dos")),
    aff("c1", "cr2", "CROSSREF", Seq.empty, Seq("A Lab", "B Center", "C Institute")),
    aff("u2", "w1", "DBLP", Seq.empty, Seq("Mismatched Work Lab")),
    aff("zz", "w1", "CROSSREF", Seq.empty, Seq("Unknown Mention Lab"))
  )

  private lazy val institutions = Seq(
    EntityRow(
      instA,
      "synthetic-institution",
      "a",
      "Universidad Uno",
      Some("ES"),
      "OPENALEX",
      "snap",
      ctx.hadoopRunId
    ),
    EntityRow(
      instZ,
      "synthetic-institution",
      "z",
      "Unused Institute",
      None,
      "OPENALEX",
      "snap",
      ctx.hadoopRunId
    )
  )

  private def rid(anchor: String) = ResearcherId.identity(policy, s"mention:$anchor").toOption.get
  private lazy val H1 = rid("h1")
  private lazy val H2 = rid("h2")
  private lazy val U1 = rid("u1")
  private lazy val U2 = rid("u2")
  private lazy val C = rid("c1")
  private lazy val X = ResearcherId.orcid(orcidX).toOption.get

  private lazy val fixture: IdentityExportFixture = {
    val spark = SparkTestSupport.spark
    import spark.implicits._
    val identity = IdentityResolution.resolve(
      mentions.toDS(),
      Seq(
        decision("x1", "x2", "ACCEPTED", 0.55),
        decision("x1", "x3", "ACCEPTED", 0.8),
        decision("u1", "u2", "UNRESOLVED", 0.5)
      ).toDS(),
      IdentityResolution.Settings(
        s.acceptedErPolicyVersion,
        policy,
        s.identityMaxIterations,
        s.checkpointInterval
      )
    )
    val works = years.toSeq.sorted.map { case (w, y) =>
      WorkRow(
        s"work:$w",
        workSource(w),
        s"key/$w",
        s"Title $w",
        Some(y),
        None,
        None,
        mentions.count(_.workId == s"work:$w"),
        "snap",
        ctx.hadoopRunId
      )
    }
    val authorPaper = mentions.filterNot(x => unauthored.contains(x.mentionId)).map { x =>
      AuthorPaperRow(
        x.mentionId,
        x.workId,
        x.source,
        x.sourceRecordId,
        x.position,
        Some(years(x.workId.stripPrefix("work:"))),
        "snap",
        ctx.hadoopRunId
      )
    }
    val empty = spark.emptyDataset[EntityRow]
    val j1 = CanonicalAuthorshipJob.run(
      identity,
      works.toDS(),
      authorPaper.toDS(),
      empty,
      empty,
      institutions.toDS(),
      Windows.frame(spark, s.windows),
      policy,
      ctx
    )
    IdentityExportFixture(
      j1.tables("researchers").checkpoint(),
      identity.mentionIdentity,
      affiliations.toDS().toDF(),
      institutions.toDS().toDF()
    )
  }

  private def rows(b: IdentityExportSettings, window: String): Map[String, Row] = {
    SparkTestSupport.requireSparkRuntime(this)
    fixture
      .build(b)
      .where(s"window = '$window'")
      .collect()
      .map(r => r.getAs[String]("researcherId") -> r)
      .toMap
  }

  private val bounds = s.identityExport // max 2 of every list
  private val wide = IdentityExportSettings(8, 8, 8, 8)

  private def ids(r: Row): Vector[(String, String)] =
    ujson
      .read(r.getAs[String]("externalIds"))
      .arr
      .toVector
      .map(o => (o("scheme").str, o("value").str))
  private def codes(r: Row): Vector[String] =
    ujson.read(r.getAs[String]("reasonCodes")).arr.toVector.map(_.str)
  private def institutionsOf(r: Row): Vector[(String, Option[String])] =
    ujson
      .read(r.getAs[String]("affiliationInstitutions"))
      .arr
      .toVector
      .map(o => (o("institutionId").str, o("name").strOpt))
  private def rawOf(r: Row): Vector[String] =
    ujson.read(r.getAs[String]("affiliationRawStrings")).arr.toVector.map(_.str)

  test("one row per researchers row and window, with exactly the documented scalar columns") {
    SparkTestSupport.requireSparkRuntime(this)
    val f = fixture
    val out = f.build(bounds)
    assert(
      out.schema.fields.toVector.map(x => x.name -> x.dataType.simpleString) ==
        ResearcherIdentityExport.Columns
    )
    def keys(df: DataFrame) =
      df.select(Windows.Label, "researcherId")
        .collect()
        .map(r => (r.getString(0), r.getString(1)))
        .toSet
    assert(keys(out) == keys(f.researchers))
    assert(out.count() == f.researchers.count())
    assert(keys(out).filter(_._1 == "2001-2004").map(_._2) == Set(H1, H2, X, U1, U2, C))
    assert(keys(out).filter(_._1 == "2001-2002").map(_._2) == Set(H1, X))
    assert(keys(out).filter(_._1 == "2003-2004").map(_._2) == Set(H2, U1, U2, C))
  }

  test("homonyms: Jie Liu 0001 and 0002 share the name key and stay two researchers") {
    val r = rows(bounds, "2001-2004")
    assert(H1 != H2)
    Seq(H1 -> "Jie Liu 0001", H2 -> "Jie Liu 0002").foreach { case (id, name) =>
      assert(r(id).getAs[String]("nameKey") == "jie liu")
      assert(r(id).getAs[String]("displayName") == name)
      assert(r(id).getAs[String]("resolutionStatus") == IdentityResolution.Singleton)
      assert(r(id).getAs[Long]("mentionCount") == 1L)
      assert(codes(r(id)) == Vector("NO_MATCH_CANDIDATE"))
    }
    assert(ids(r(H1)) == Vector(ExternalIdScheme.DblpPerson.wire -> "l/Liu:Jie:0001"))
    assert(ids(r(H2)) == Vector(ExternalIdScheme.DblpPerson.wire -> "l/Liu:Jie:0002"))
    assert(r.values.count(_.getAs[String]("nameKey") == "jie liu") == 2)
  }

  test("multi-ID researcher: ORCID, dblp, and OpenAlex IDs, merge confidence, bounded list") {
    val all = Vector(
      ExternalIdScheme.DblpPerson.wire -> "g/Garcia:Maria",
      ExternalIdScheme.OpenAlexAuthor.wire -> "A123",
      ExternalIdScheme.Orcid.wire -> orcidX
    )
    val full = rows(wide, "2001-2004")(X)
    assert(ids(full) == all)
    assert(full.getAs[Int]("externalIdCount") == 3 && !full.getAs[Boolean]("externalIdsTruncated"))
    assert(full.getAs[String]("resolutionStatus") == IdentityResolution.Merged)
    assert(full.getAs[Long]("mentionCount") == 3L)
    assert(full.getAs[Double]("identityConfidence") == 0.55)
    assert(codes(full).isEmpty && full.getAs[Int]("reasonCodeCount") == 0)
    assert(full.getAs[String]("displayName") == "Maria Garcia")
    assert(full.getAs[String]("nameKey") == "maria garcia")
    // The configured bound (2) keeps the first two in order and records the cut.
    val cut = rows(bounds, "2001-2004")(X)
    assert(ids(cut) == all.take(2))
    assert(cut.getAs[Int]("externalIdCount") == 3 && cut.getAs[Boolean]("externalIdsTruncated"))
  }

  test("merged researcher: OpenAlex institution IDs with resolved names and Crossref raw strings") {
    val r = rows(wide, "2001-2004")(X)
    // x2's institutions, sorted by ID; instB has no institutions record, so its name is null.
    assert(
      institutionsOf(r) == Vector(instA -> Some("Universidad Uno"), instB -> None).sortBy(_._1)
    )
    assert(r.getAs[Int]("affiliationInstitutionCount") == 2)
    assert(!r.getAs[Boolean]("affiliationInstitutionsTruncated"))
    assert(r.getAs[Int]("affiliationInstitutionsUnnamedCount") == 1)
    // Raw strings only from x3's raw-only Crossref record: x2's raw string is not exported because
    // x2 carries institution IDs.
    assert(rawOf(r) == Vector("Dept. of CS, Universidad Uno", "Instituto Dos"))
    assert(r.getAs[Int]("affiliationRawStringCount") == 2)
    assert(!r.getAs[Boolean]("affiliationRawStringsTruncated"))
    // Two of X's three mentions have an affiliation record (x1 has none).
    assert(r.getAs[Long]("affiliationMentionCount") == 2L)
    // Affiliations are context only: identity values are those of the same run without them.
    val none = fixture
      .copy(affiliations = fixture.affiliations.limit(0))
      .build(wide)
      .where(s"window = '2001-2004' and researcherId = '$X'")
      .head()
    Seq(
      "researcherId",
      "nameKey",
      "externalIds",
      "identityConfidence",
      "resolutionStatus",
      "reasonCodes",
      "mentionCount"
    ).foreach(c => assert(none.getAs[Any](c) == r.getAs[Any](c), c))
    assert(none.getAs[String]("affiliationInstitutions") == "[]")
  }

  test("raw-only Crossref researcher: raw strings, no institutions, truncation recorded") {
    val full = rows(wide, "2001-2004")(C)
    assert(full.getAs[String]("affiliationInstitutions") == "[]")
    assert(full.getAs[Int]("affiliationInstitutionCount") == 0)
    assert(full.getAs[Int]("affiliationInstitutionsUnnamedCount") == 0)
    assert(rawOf(full) == Vector("A Lab", "B Center", "C Institute"))
    assert(full.getAs[Int]("affiliationRawStringCount") == 3)
    assert(!full.getAs[Boolean]("affiliationRawStringsTruncated"))
    assert(full.getAs[Long]("affiliationMentionCount") == 1L)
    // The configured bounds (2) keep the first two in sort order and record the full counts.
    val cut = rows(bounds, "2001-2004")(C)
    assert(rawOf(cut) == Vector("A Lab", "B Center"))
    assert(cut.getAs[Int]("affiliationRawStringCount") == 3)
    assert(cut.getAs[Boolean]("affiliationRawStringsTruncated"))
    val instCut = rows(IdentityExportSettings(8, 8, 1, 8), "2001-2004")(X)
    val first = Seq(instA, instB).min
    assert(
      institutionsOf(instCut) ==
        Vector(first -> (if (first == instA) Some("Universidad Uno") else None))
    )
    assert(instCut.getAs[Int]("affiliationInstitutionCount") == 2)
    assert(instCut.getAs[Boolean]("affiliationInstitutionsTruncated"))
    assert(instCut.getAs[Int]("affiliationInstitutionsUnnamedCount") == 1)
  }

  test("researchers with no affiliation, or only an unusable one, get empty lists and zeros") {
    val r = rows(bounds, "2001-2004")
    // u2's record names work w1, not u2's work w3, so it is not used.
    Seq(H1, H2, U1, U2).foreach { id =>
      assert(r(id).getAs[String]("affiliationInstitutions") == "[]", id)
      assert(r(id).getAs[String]("affiliationRawStrings") == "[]", id)
      assert(r(id).getAs[Int]("affiliationInstitutionCount") == 0, id)
      assert(r(id).getAs[Int]("affiliationRawStringCount") == 0, id)
      assert(r(id).getAs[Int]("affiliationInstitutionsUnnamedCount") == 0, id)
      assert(!r(id).getAs[Boolean]("affiliationInstitutionsTruncated"), id)
      assert(!r(id).getAs[Boolean]("affiliationRawStringsTruncated"), id)
      assert(r(id).getAs[Long]("affiliationMentionCount") == 0L, id)
    }
  }

  test("affiliation input counts: linked, unknown mention, work mismatch, unnamed institutions") {
    SparkTestSupport.requireSparkRuntime(this)
    val f = fixture
    val st = ResearcherIdentityExport.affiliationInputStats(
      f.mentionIdentity,
      f.affiliations,
      f.institutions
    )
    assert(
      st == Map(
        "records" -> 5L,
        "recordsLinked" -> 3L,
        "recordsMentionUnknown" -> 1L,
        "recordsWorkMismatch" -> 1L,
        "recordsWithInstitutionIds" -> 1L,
        "recordsRawOnly" -> 4L,
        "distinctInstitutionIds" -> 2L,
        "institutionIdsWithoutInstitutionRecord" -> 1L
      )
    )
  }

  test("unresolved mentions stay separate researchers with their reason codes") {
    val r = rows(bounds, "2001-2004")
    assert(U1 != U2)
    Seq(U1 -> "sam park", U2 -> "s park").foreach { case (id, key) =>
      assert(r(id).getAs[String]("resolutionStatus") == IdentityResolution.Singleton)
      assert(codes(r(id)) == Vector("HAS_UNRESOLVED_DECISION", "NO_ACCEPTED_DECISION"))
      assert(
        r(id).getAs[Int]("reasonCodeCount") == 2 && !r(id).getAs[Boolean]("reasonCodesTruncated")
      )
      assert(r(id).getAs[Double]("identityConfidence") == 1.0)
      assert(r(id).getAs[String]("nameKey") == key)
      assert(ids(r(id)).isEmpty && r(id).getAs[String]("externalIds") == "[]")
    }
    val cut = rows(IdentityExportSettings(2, 1, 2, 2), "2001-2004")(U1)
    assert(codes(cut) == Vector("HAS_UNRESOLVED_DECISION"))
    assert(cut.getAs[Int]("reasonCodeCount") == 2 && cut.getAs[Boolean]("reasonCodesTruncated"))
  }

  test("provenance and policy columns copy the researchers row; identity is equal across windows") {
    val early = rows(bounds, "2001-2002")
    val all = rows(bounds, "2001-2004")
    val r = all(X)
    assert(r.getAs[String]("identityPolicyVersion") == policy)
    assert(r.getAs[String]("identitySchemaVersion") == ResearcherIdentityExport.SchemaVersion)
    assert(r.getAs[String]("provenanceSchemaVersion") == "provenance-v1")
    assert(r.getAs[String]("provenanceSourceDataset") == SourceType.ScholarChain.wire)
    assert(r.getAs[String]("provenanceSourceRecordId") == "mention:x1")
    assert(r.getAs[String]("provenanceSnapshot") == ctx.snapshot)
    assert(r.getAs[String]("provenanceRunId") == ctx.runId)
    assert(r.getAs[String]("provenanceProducer") == Producers.Identity)
    assert(r.getAs[String]("provenancePolicyVersion") == policy)
    assert(
      ujson.read(r.getAs[String]("provenanceDerivedFrom")).arr.map(_.str).toVector ==
        Vector(ctx.hadoopRunId, ctx.erRunId)
    )
    // Affiliation columns included: X's 2001-2002 row (only x1's work is in that window) still
    // carries the affiliations of x2 and x3.
    Seq(H1, X).foreach { id =>
      def values(x: Row) = x.toSeq.drop(1) // all but window
      assert(values(early(id)) == values(all(id)), id)
    }
    assert(early(X).getAs[Long]("affiliationMentionCount") == 2L)
  }
}

/** The inputs of the `researcher-identity` export in [[ResearcherIdentityExportSpec]]. */
final case class IdentityExportFixture(
    researchers: DataFrame,
    mentionIdentity: DataFrame,
    affiliations: DataFrame,
    institutions: DataFrame
) {
  def build(b: IdentityExportSettings): DataFrame =
    ResearcherIdentityExport.build(researchers, mentionIdentity, affiliations, institutions, b)
}
