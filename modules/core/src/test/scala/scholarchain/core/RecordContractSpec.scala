package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite
import upickle.default.ReadWriter

/** One record type under test, with its codec and validator captured. */
final case class RecordCase[A](
    name: String,
    record: A,
    schema: SchemaVersions.Schema
)(implicit rw: ReadWriter[A], v: Validator[A]) {
  def encode: String = Wire.encode(record)
  def decode(json: String): Either[Vector[ValidationError], A] = Wire.decode[A](json)
  def validate: Vector[ValidationError] = v.errors(record)

  /** Whether the production provenance registry says this record type carries Provenance. */
  def carriesProvenance: Boolean = ProvenancePolicy.carriesProvenance(schema)

  /** Encodes, applies `edit` to the JSON object, and decodes the result. */
  def decodeEdited(edit: ujson.Value => Unit): Either[Vector[ValidationError], A] = {
    val js = ujson.read(encode)
    edit(js)
    decode(ujson.write(js))
  }
}

object RecordCase {

  /**
   * Every record in the contract: the 20 Phase 3 types, RunManifest, the 3 Phase 4 mention-level
   * types, the 2 Phase 5 entity-resolution inputs, the 2 Phase 7 Spark run descriptors, and the
   * Phase 9 AuthorAffiliation and QueryAudit.
   */
  val all: Vector[RecordCase[_]] = {
    import Fixtures._
    Vector(
      RecordCase("Provenance", provenance, SchemaVersions.Provenance),
      RecordCase("WorkRecord", work, SchemaVersions.WorkRecord),
      RecordCase("AuthorMention", mention1, SchemaVersions.AuthorMention),
      RecordCase("CanonicalResearcher", canonicalResearcher, SchemaVersions.CanonicalResearcher),
      RecordCase("AuthorshipRecord", authorship, SchemaVersions.AuthorshipRecord),
      RecordCase("PublicationTeam", team, SchemaVersions.PublicationTeam),
      RecordCase("CoauthorPairCandidate", pairCandidate, SchemaVersions.CoauthorPairCandidate),
      RecordCase("CoauthorEdge", coauthorEdge, SchemaVersions.CoauthorEdge),
      RecordCase("ResearcherMetrics", metrics, SchemaVersions.ResearcherMetrics),
      RecordCase("Venue", venue, SchemaVersions.Venue),
      RecordCase("Institution", institution, SchemaVersions.Institution),
      RecordCase("Topic", topic, SchemaVersions.Topic),
      RecordCase("MatchDecision", matchDecision, SchemaVersions.MatchDecision),
      RecordCase("GraphNode", graphNode, SchemaVersions.GraphNode),
      RecordCase("GraphEdge", graphEdge, SchemaVersions.GraphEdge),
      RecordCase("EvidenceItem", textEvidence, SchemaVersions.EvidenceItem),
      RecordCase("EvidenceBundle", bundle, SchemaVersions.EvidenceBundle),
      RecordCase("QueryPlan", queryPlan, SchemaVersions.QueryPlan),
      RecordCase("AnswerClaim", claim, SchemaVersions.AnswerClaim),
      RecordCase("AnswerResponse", answer, SchemaVersions.AnswerResponse),
      RecordCase("RunManifest", runManifest, SchemaVersions.RunManifest),
      RecordCase(
        "MentionPublicationTeam",
        mentionTeam,
        SchemaVersions.MentionPublicationTeam
      ),
      RecordCase("AuthorPaperRecord", authorPaper, SchemaVersions.AuthorPaperRecord),
      RecordCase("MentionPairCandidate", mentionPair, SchemaVersions.MentionPairCandidate),
      RecordCase("MatchCandidate", matchCandidate, SchemaVersions.MatchCandidate),
      RecordCase("OrcidProfile", orcidProfile, SchemaVersions.OrcidProfile),
      RecordCase("LoadManifest", SparkManifestFixtures.loadManifestV2, SchemaVersions.LoadManifest),
      RecordCase(
        "ReproductionManifest",
        SparkManifestFixtures.reproductionManifest,
        SchemaVersions.ReproductionManifest
      ),
      RecordCase("AuthorAffiliation", openAlexAffiliation, SchemaVersions.AuthorAffiliation),
      RecordCase("QueryAudit", queryAudit, SchemaVersions.QueryAudit)
    )
  }
}

class RecordContractSpec extends AnyFunSuite {

  private def codes(r: Either[Vector[ValidationError], _]): Vector[ValidationCode] =
    r.left.toOption.getOrElse(Vector.empty).map(_.code)

  test(
    "the contract has 30 record types (21 Phase 3, 3 Phase 4, 2 Phase 5, 2 Phase 7, 2 Phase 9), " +
      "distinct"
  ) {
    assert(RecordCase.all.size == 30)
    assert(RecordCase.all.map(_.name).distinct.size == 30)
    assert(SchemaVersions.all.size == 30)
    assert(SchemaVersions.all.map(_.current).distinct.size == 30)
    assert(RecordCase.all.map(_.schema).toSet == SchemaVersions.all.toSet)
    RecordCase.all.foreach(c => assert(c.schema.recordType == c.name, c.name))
    SchemaVersions.all.foreach(s => assert(s.accepted.contains(s.current), s.recordType))
  }

  test(
    "every schema version is v1, except the load manifest and match decision at v2 (which " +
      "still accept v1) and the query plan, evidence item, and evidence bundle at v2 (which do not)"
  ) {
    val v2Only = Map(
      SchemaVersions.QueryPlan -> "query-plan-v2",
      SchemaVersions.EvidenceItem -> "evidence-item-v2",
      SchemaVersions.EvidenceBundle -> "evidence-bundle-v2"
    )
    SchemaVersions.all
      .filterNot(s =>
        s == SchemaVersions.LoadManifest || s == SchemaVersions.MatchDecision ||
          v2Only.contains(s)
      )
      .foreach { s =>
        assert(s.current.endsWith("-v1"), s.recordType)
        assert(s.accepted == Set(s.current), s.recordType)
      }
    v2Only.foreach { case (s, v) =>
      assert(s.current == v, s.recordType)
      assert(s.accepted == Set(v), s.recordType)
    }
    assert(SchemaVersions.MatchDecision.current == "match-decision-v2")
    assert(
      SchemaVersions.MatchDecision.accepted == Set("match-decision-v1", "match-decision-v2")
    )
    assert(SchemaVersions.LoadManifest.current == "spark-load-manifest-v2")
    assert(
      SchemaVersions.LoadManifest.accepted == Set(
        "spark-load-manifest-v1",
        "spark-load-manifest-v2"
      )
    )
  }

  test("the production provenance registry matches what each record encodes") {
    // The registry names only known record types.
    val known = SchemaVersions.all.map(_.recordType).toSet
    assert(ProvenancePolicy.exemptions.keySet.subsetOf(known), ProvenancePolicy.exemptions.keySet)
    // Every record type encodes a provenance object exactly when the registry says it carries one.
    RecordCase.all.foreach { c =>
      val hasKey = ujson.read(c.encode).obj.contains("provenance")
      assert(hasKey == c.carriesProvenance, s"${c.name}: provenance key $hasKey")
    }
  }

  test("the human-accepted provenance exceptions are exactly the four response or root types") {
    assert(
      ProvenancePolicy.acceptedPhase3 ==
        Set("Provenance", "QueryPlan", "AnswerClaim", "AnswerResponse")
    )
    assert(ProvenancePolicy.acceptedPhase3.subsetOf(ProvenancePolicy.exemptions.keySet))
    assert(!ProvenancePolicy.carriesProvenance(SchemaVersions.QueryPlan))
    assert(ProvenancePolicy.carriesProvenance(SchemaVersions.RunManifest))
    assert(ProvenancePolicy.carriesProvenance(SchemaVersions.WorkRecord))
  }

  test("the only other exceptions are the two Phase 7 run descriptors, accepted by the human") {
    assert(ProvenancePolicy.acceptedPhase7 == Set("LoadManifest", "ReproductionManifest"))
    assert(
      ProvenancePolicy.exemptions.keySet ==
        ProvenancePolicy.acceptedPhase3 ++ ProvenancePolicy.acceptedPhase7
    )
    assert(ProvenancePolicy.accepted == ProvenancePolicy.exemptions.keySet)
    assert(ProvenancePolicy.exemptions.values.forall(r => !r.contains("proposed")))
    assert(ProvenancePolicy.exemptions("LoadManifest").contains("accepted, Phase 7"))
    assert(ProvenancePolicy.exemptions("ReproductionManifest").contains("accepted, Phase 7"))
    assert(!ProvenancePolicy.carriesProvenance(SchemaVersions.LoadManifest))
    assert(!ProvenancePolicy.carriesProvenance(SchemaVersions.ReproductionManifest))
  }

  test("the Phase 4 mention-level records carry provenance (no new exemption)") {
    Vector(
      SchemaVersions.MentionPublicationTeam,
      SchemaVersions.AuthorPaperRecord,
      SchemaVersions.MentionPairCandidate
    ).foreach(s => assert(ProvenancePolicy.carriesProvenance(s), s.recordType))
  }

  RecordCase.all.foreach { c =>
    test(s"${c.name}: fixture is valid") {
      assert(c.validate.isEmpty, c.validate)
    }

    test(s"${c.name}: JSON round trip returns an equal record") {
      assert(c.decode(c.encode) == Right(c.record))
    }

    test(s"${c.name}: the JSON carries the current schema version") {
      assert(ujson.read(c.encode)("schemaVersion").str == c.schema.current)
    }

    test(s"${c.name}: an unsupported schema version is rejected") {
      val r = c.decodeEdited(o => o("schemaVersion") = ujson.Str(c.schema.current + "-unknown"))
      assert(codes(r).contains(ValidationCode.UnsupportedSchemaVersion), r)
    }

    test(s"${c.name}: a missing schema version is rejected") {
      val r = c.decodeEdited(o => o.obj.remove("schemaVersion"))
      assert(codes(r) == Vector(ValidationCode.DecodeFailure), r)
    }

    test(s"${c.name}: a null schema version is rejected") {
      val r = c.decodeEdited(o => o("schemaVersion") = ujson.Null)
      assert(codes(r).contains(ValidationCode.MissingField), r)
    }

    if (c.carriesProvenance) {
      test(s"${c.name}: missing provenance key is rejected") {
        val r = c.decodeEdited(o => o.obj.remove("provenance"))
        assert(codes(r) == Vector(ValidationCode.DecodeFailure), r)
      }

      test(s"${c.name}: null provenance is rejected as MISSING_PROVENANCE") {
        val r = c.decodeEdited(o => o("provenance") = ujson.Null)
        assert(codes(r).contains(ValidationCode.MissingProvenance), r)
      }

      test(s"${c.name}: provenance with a malformed run ID is rejected") {
        val r = c.decodeEdited(o => o("provenance")("runId") = ujson.Str("run-2026-10-31"))
        assert(codes(r).contains(ValidationCode.MalformedId), r)
      }

      test(s"${c.name}: provenance with an empty source record ID is rejected") {
        val r = c.decodeEdited(o => o("provenance")("sourceRecordId") = ujson.Str(" "))
        assert(codes(r).contains(ValidationCode.InvalidValue), r)
      }
    }
  }
}
