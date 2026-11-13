package scholarchain.storage.graph

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.storage.fakes.{IdentityFixtures, RecordingExecutor, TestSupport}
import scholarchain.storage.fakes.GraphFixtures._
import scholarchain.storage.ports._

/**
 * The `researcher-candidates-by-name` template and the typed candidate read: the name key is a
 * bounded parameter that never reaches the query text, the fetch limit is the result limit plus
 * one, and every row is decoded strictly or the whole read is refused.
 */
class ResearcherCandidateReadSpec extends AnyFunSuite {
  private val settings = TestSupport.settings().neptune
  private val templates = ReadTemplates.fromSettings(settings).fold(e => fail(e.mkString), identity)
  private val template = templates.all(ReadTemplates.CandidatesByName)
  private val W = settings.metricsWindow
  private val Key = "jie liu"
  private val max = settings.maxResultLimit

  private def reader(rows: Vector[ujson.Obj]): (AllowlistedGraphReader, RecordingExecutor) = {
    val ex = new RecordingExecutor(ujson.Obj("results" -> ujson.Arr.from(rows)))
    (new AllowlistedGraphReader(ex, templates), ex)
  }
  private val homonyms = Vector(C, D).sorted.map(IdentityFixtures.resultRow(_, W))

  test("the template is fixed read-only text over the identity properties, bounded by config") {
    assert(CypherGuard.readOnly(template.text) == Right(()))
    assert(template.text.startsWith("MATCH (r:RESEARCHER) WHERE r.nameKey = $nameKey\nRETURN "))
    assert(template.text.endsWith("\nORDER BY researcherId\nLIMIT $fetchLimit"))
    ResearcherIdentityRows.Columns.foreach(c => assert(template.text.contains(s" AS $c"), c))
    assert(template.text.contains("r.metricsWindow AS propertiesWindow"))
    assert(
      template.parameters == Map(
        "nameKey" -> ParamKind.NameKey(settings.maxPropertyValueBytes),
        "fetchLimit" -> ParamKind.FetchLimit
      )
    )
    // The ID-keyed template list is unchanged; the allowlist from settings adds this one.
    assert(!ReadTemplates.templates(3).exists(_.id == ReadTemplates.CandidatesByName))
    val bad =
      ReadTemplate("k", "MATCH (r) WHERE r.k = $k RETURN r", Map("k" -> ParamKind.NameKey(0)))
    assert(ReadTemplates.build(Vector(bad), 10).left.exists(_.exists(_.contains("bound"))))
    val two = ReadTemplate(
      "two",
      "MATCH (r) RETURN r LIMIT $a",
      Map("a" -> ParamKind.Limit, "b" -> ParamKind.FetchLimit)
    )
    assert(
      ReadTemplates
        .build(Vector(two.copy(text = two.text + " // $b")), 10)
        .left
        .exists(_.exists(_.contains("more than one limit")))
    )
  }

  test("well-formed name keys pass; hostile or ill-formed keys never reach the store") {
    val (port, ex) = reader(Vector.empty)
    val accepted =
      Vector("jie liu", "ada a example", "li", "wei wang 0001", "李 杰", "muller", "o brien 2")
    accepted.foreach { k =>
      assert(port.researcherCandidatesByName(k, 3).isRight, k)
      val (text, sent) = ex.calls.last
      // The exact allowlisted text is sent, so the key cannot have been written into it.
      assert(text == template.text && sent("nameKey") == ujson.Str(k), k)
    }
    val bytes = settings.maxPropertyValueBytes
    val refused = Vector(
      "",
      " jie liu",
      "jie liu ",
      "jie  liu",
      "Jie Liu",
      "jie-liu",
      "jie\nliu",
      "jie\tliu",
      "jie' OR 1=1 //",
      "x\"}) DETACH DELETE r //",
      "$nameKey",
      "müller",
      "jie​liu",
      "a" * (bytes + 1),
      "李" * (bytes / 3 + 1),
      null
    )
    val before = ex.calls.size
    refused.foreach { k =>
      val r = port.researcherCandidatesByName(k, 3)
      assert(r.left.exists(_.isInstanceOf[GraphReadError.InvalidParameters]), String.valueOf(k))
    }
    assert(port.researcherCandidatesByName("a" * bytes, 3).isRight, "the bound is inclusive")
    assert(ex.calls.size == before + 1)
  }

  test("the limit is 1 to max-result-limit and is sent as fetchLimit = limit + 1") {
    val (port, ex) = reader(Vector.empty)
    Vector(0, -1, max + 1, Int.MaxValue).foreach { n =>
      val r = port.researcherCandidatesByName(Key, n)
      assert(r.left.exists(_.isInstanceOf[GraphReadError.InvalidParameters]), n)
    }
    assert(ex.calls.isEmpty)
    assert(port.researcherCandidatesByName(Key, max).isRight)
    assert(ex.calls.last._2("fetchLimit") == ujson.Num((max + 1).toDouble))
    // Through the generic read the fetch limit is bounded too.
    Vector(1L, max.toLong + 2).foreach { n =>
      val r = port.read(
        ReadTemplates.CandidatesByName,
        Map("nameKey" -> QueryParam.Text(Key), "fetchLimit" -> QueryParam.Integer(n))
      )
      assert(r.left.exists(_.isInstanceOf[GraphReadError.InvalidParameters]), n)
    }
  }

  test("the extra fetched row means truncated; rows above fetchLimit are refused") {
    val one = reader(homonyms)._1.researcherCandidatesByName(Key, 1).toOption.get
    assert(
      one.truncated && one.candidates.map(_.researcherId) == Vector(
        homonyms.head("researcherId").str
      )
    )
    val two = reader(homonyms)._1.researcherCandidatesByName(Key, 2).toOption.get
    assert(!two.truncated && two.candidates.size == 2)
    assert(two.candidates == Vector(C, D).sorted.map(IdentityFixtures.expected(_, W)))
    val three = reader(homonyms :+ homonyms.head)._1.researcherCandidatesByName(Key, 1)
    assert(three.left.exists(_.message.contains("exceed the requested limit 2")), three)
  }

  test("a row that does not decode refuses the whole read, never dropping a candidate") {
    val c = Vector(C, D).sorted.head
    def withField(k: String, v: ujson.Value): Vector[ujson.Obj] =
      homonyms.map(r =>
        if (r("researcherId").str == c) ujson.Obj.from(r.value.toVector :+ (k -> v)) else r
      )
    def without(k: String): Vector[ujson.Obj] =
      homonyms.map(r =>
        if (r("researcherId").str == c) ujson.Obj.from(r.value.toVector.filterNot(_._1 == k)) else r
      )
    val cases: Vector[(String, Vector[ujson.Obj])] = Vector(
      "externalIds is not JSON" -> withField("externalIds", ujson.Str("[{")),
      "externalIds is not a JSON array" -> withField("externalIds", ujson.Str("{}")),
      "is not an object {scheme, value}" -> withField("externalIds", ujson.Str("[\"orcid\"]")),
      "not a core ExternalIdScheme" ->
        withField("externalIds", ujson.Str("""[{"scheme":"isni","value":"1"}]""")),
      "externalIdsTruncated is true" -> withField("externalIdsTruncated", ujson.Bool(true)),
      "externalIdCount is 0" -> withField("externalIdCount", ujson.Num(0)),
      "reasonCodes[0] is not a string" -> withField("reasonCodes", ujson.Str("[1]")),
      "not a core institution ID" -> withField(
        "affiliationInstitutions",
        ujson.Str("""[{"institutionId":"venue:v1:x","name":null}]""")
      ),
      "affiliationInstitutionsUnnamedCount" ->
        withField("affiliationInstitutionsUnnamedCount", ujson.Num(9)),
      "identityConfidence is not a number in [0, 1]" ->
        withField("identityConfidence", ujson.Num(1.5)),
      "resolutionStatus 'MAYBE'" -> withField("resolutionStatus", ujson.Str("MAYBE")),
      "mentionCount is not a non-negative integer" -> withField("mentionCount", ujson.Num(1.5)),
      "identitySchemaVersion 'spark-researcher-identity-v1'" ->
        withField("identitySchemaVersion", ujson.Str("spark-researcher-identity-v1")),
      "displayName is missing or null" -> without("displayName"),
      "nameKey is missing or null" -> withField("nameKey", ujson.Null),
      "has another name key" -> withField("nameKey", ujson.Str("jie")),
      "researcherId is not a core researcher ID" -> withField("researcherId", ujson.Str(W1)),
      "provenance:" -> withField("provenanceRunId", ujson.Str("not-a-run")),
      "provenanceSourceDataset 'X'" -> withField("provenanceSourceDataset", ujson.Str("X")),
      "propertiesWindow is missing or null" -> without("propertiesWindow"),
      "not ordered by researcher ID" -> homonyms.reverse,
      "more than one row" -> Vector(homonyms.head, homonyms.head)
    )
    cases.foreach { case (why, rows) =>
      val r = reader(rows)._1.researcherCandidatesByName(Key, 5)
      r match {
        case Left(GraphReadError.Store(StorageError.Malformed(op, msg))) =>
          assert(op == ReadTemplates.CandidatesByName)
          assert(msg.contains(why), s"$why: $msg")
        case other => fail(s"$why: $other")
      }
    }
  }

  test("ResearcherCandidates.select is the in-memory rule fakes of the port use") {
    val all = Vector(A, B, C, D).map(IdentityFixtures.expected(_, W))
    val two = ResearcherCandidates.select(Key, 5, all.reverse)
    assert(two.candidates.map(_.researcherId) == Vector(C, D).sorted && !two.truncated)
    val one = ResearcherCandidates.select(Key, 1, all)
    assert(one.candidates.size == 1 && one.truncated)
    assert(
      ResearcherCandidates.select("nobody", 1, all) == ResearcherCandidates(
        "nobody",
        1,
        Vector.empty,
        false
      )
    )
    assertThrows[IllegalArgumentException](ResearcherCandidates.select(Key, 0, all))
    // A fake of the narrow port needs only this one method.
    val fake: ResearcherCandidateReadPort =
      (k: String, n: Int) => Right(ResearcherCandidates.select(k, n, all))
    assert(fake.researcherCandidatesByName(Key, 5) == Right(two))
  }
}
