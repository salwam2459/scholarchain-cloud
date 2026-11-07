package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.resolution._

/** Validation rules of the Phase 5 entity-resolution inputs: MatchCandidate and OrcidProfile. */
class EntityResolutionInputsSpec extends AnyFunSuite {
  import Fixtures._

  private def errorsOf[A](a: A)(implicit v: Validator[A]): Vector[ValidationError] = v.errors(a)

  private def has[A](a: A, path: String, code: ValidationCode)(implicit v: Validator[A]): Unit = {
    val errors = errorsOf(a)
    assert(errors.exists(e => e.path == path && e.code == code), errors)
  }

  test("the Phase 5 contracts live in subpackages, so `import scholarchain.core._` cannot clash") {
    val names = Vector(
      "MatchCandidate",
      "MatchCandidateKind",
      "OrcidProfile",
      "OrcidEmployment",
      "TextNormalization",
      "Identifiers"
    )
    names.foreach { n =>
      Vector("", "$").foreach { suffix =>
        assert(scala.util.Try(Class.forName("scholarchain.core." + n + suffix)).isFailure, n)
      }
    }
    assert(Class.forName("scholarchain.core.resolution.MatchCandidate") != null)
    assert(Class.forName("scholarchain.core.normalization.TextNormalization$") != null)
  }

  // ---- MatchCandidate

  test("the mention and work candidate fixtures are valid") {
    assert(errorsOf(matchCandidate).isEmpty)
    assert(errorsOf(workCandidate).isEmpty)
  }

  test("the schema version string is the one the Phase 4 stand-in wrote") {
    assert(SchemaVersions.MatchCandidate.current == "hadoop-match-candidate-v1")
    has(
      matchCandidate.copy(schemaVersion = "match-candidate-v1"),
      "$.schemaVersion",
      ValidationCode.UnsupportedSchemaVersion
    )
  }

  test("a candidate carries features only: no decision, outcome, threshold, or confidence") {
    val keys = ujson.read(Wire.encode(matchCandidate)).obj.keySet
    Vector("decision", "outcome", "threshold", "confidence", "score", "accepted").foreach { k =>
      assert(!keys.exists(_.toLowerCase(java.util.Locale.ROOT).contains(k)), k)
    }
  }

  test("candidate key must be entityA|entityB") {
    assert(MatchCandidate.keyOf("a", "b") == "a|b")
    val swapped = matchCandidate.copy(
      candidateKey = MatchCandidate.keyOf(matchCandidate.entityB, matchCandidate.entityA)
    )
    has(swapped, "$.candidateKey", ValidationCode.IdMismatch)
    has(matchCandidate.copy(candidateKey = " "), "$.candidateKey", ValidationCode.InvalidValue)
  }

  test("pair order: entityA must sort strictly before entityB; self pairs are rejected") {
    val reversed = matchCandidate.copy(
      candidateKey = MatchCandidate.keyOf(matchCandidate.entityB, matchCandidate.entityA),
      entityA = matchCandidate.entityB,
      entityB = matchCandidate.entityA
    )
    has(reversed, "$.entityB", ValidationCode.NonCanonicalPair)
    val self = matchCandidate.copy(
      candidateKey = MatchCandidate.keyOf(matchCandidate.entityA, matchCandidate.entityA),
      entityB = matchCandidate.entityA
    )
    has(self, "$.entityB", ValidationCode.NonCanonicalPair)
  }

  test("mention candidates need mention IDs and two different works") {
    has(matchCandidate.copy(entityA = workId), "$.entityA", ValidationCode.MalformedId)
    has(matchCandidate.copy(workA = workId), "$.workB", ValidationCode.InvalidValue)
    has(matchCandidate.copy(workA = "W0000000001"), "$.workA", ValidationCode.MalformedId)
  }

  test("work candidates need work IDs equal to their work fields") {
    has(
      workCandidate.copy(
        entityA = openAlexMentionId,
        candidateKey = MatchCandidate.keyOf(openAlexMentionId, openAlexWorkId)
      ),
      "$.entityA",
      ValidationCode.MalformedId
    )
    has(
      workCandidate.copy(workA = openAlexWorkId, workB = workId),
      "$.workA",
      ValidationCode.InvalidValue
    )
  }

  test("block keys: non-empty, each non-empty, strictly ascending") {
    has(matchCandidate.copy(blockKeys = Vector.empty), "$.blockKeys", ValidationCode.InvalidValue)
    has(
      matchCandidate.copy(blockKeys = Vector("M1|b", "M0|a")),
      "$.blockKeys[1]",
      ValidationCode.InvalidValue
    )
    has(
      matchCandidate.copy(blockKeys = Vector("M0|a", "M0|a")),
      "$.blockKeys[1]",
      ValidationCode.InvalidValue
    )
    has(matchCandidate.copy(blockKeys = Vector("")), "$.blockKeys[0]", ValidationCode.InvalidValue)
    has(matchCandidate.copy(blockKeys = null), "$.blockKeys", ValidationCode.MissingField)
  }

  test("features: non-empty, names non-empty and strictly ascending, values finite") {
    has(matchCandidate.copy(features = Vector.empty), "$.features", ValidationCode.InvalidValue)
    has(
      matchCandidate.copy(features = Vector("yearGap" -> 1.0, "blockCount" -> 1.0)),
      "$.features[1]",
      ValidationCode.InvalidValue
    )
    has(
      matchCandidate.copy(features = Vector("a" -> 1.0, "a" -> 2.0)),
      "$.features[1]",
      ValidationCode.InvalidValue
    )
    has(
      matchCandidate.copy(features = Vector("" -> 1.0)),
      "$.features[0].name",
      ValidationCode.InvalidValue
    )
    Vector(Double.NaN, Double.PositiveInfinity, Double.NegativeInfinity).foreach { v =>
      has(
        matchCandidate.copy(features = Vector("a" -> v)),
        "$.features[0].value",
        ValidationCode.InvalidValue
      )
    }
    // Negative values are legal features (a missing gap is -1).
    assert(errorsOf(matchCandidate.copy(features = Vector("yearGap" -> -1.0))).isEmpty)
  }

  test("featureVersion, sources, kind, and provenance are mandatory") {
    has(matchCandidate.copy(featureVersion = ""), "$.featureVersion", ValidationCode.InvalidValue)
    has(matchCandidate.copy(sourceA = null), "$.sourceA", ValidationCode.MissingField)
    has(matchCandidate.copy(kind = null), "$.kind", ValidationCode.MissingField)
    has(matchCandidate.copy(provenance = null), "$.provenance", ValidationCode.MissingProvenance)
  }

  test("an unknown kind or source token is a decode failure") {
    val json = Wire.encode(matchCandidate)
    val badKind =
      Wire.decode[MatchCandidate](json.replace("\"kind\":\"mention\"", "\"kind\":\"profile\""))
    assert(badKind.left.toOption.get.map(_.code) == Vector(ValidationCode.DecodeFailure))
    val badSource =
      Wire.decode[MatchCandidate](json.replace("\"sourceB\":\"DBLP\"", "\"sourceB\":\"dblp\""))
    assert(badSource.left.toOption.get.map(_.code) == Vector(ValidationCode.DecodeFailure))
  }

  test("featureMap is a lookup view of the features") {
    assert(matchCandidate.featureMap("nameJaroWinkler") == 0.987654)
    assert(matchCandidate.featureMap.size == matchCandidate.features.size)
  }

  // ---- OrcidProfile

  test("the ORCID profile fixture is valid and uses the Phase 4 version string") {
    assert(errorsOf(orcidProfile).isEmpty)
    assert(SchemaVersions.OrcidProfile.current == "orcid-profile-v1")
  }

  test("orcid must be a normalized valid ORCID iD") {
    has(orcidProfile.copy(orcid = "0000-0000-0000-0010"), "$.orcid", ValidationCode.MalformedId)
    has(orcidProfile.copy(orcid = "0000-0000-0000-001x"), "$.orcid", ValidationCode.MalformedId)
    has(
      orcidProfile.copy(orcid = "https://orcid.org/0000-0000-0000-001X"),
      "$.orcid",
      ValidationCode.MalformedId
    )
    has(orcidProfile.copy(orcid = null), "$.orcid", ValidationCode.MissingField)
  }

  test("researcherId must be ResearcherId.orcid(orcid)") {
    has(orcidProfile.copy(researcherId = researcherB), "$.researcherId", ValidationCode.IdMismatch)
    has(
      orcidProfile.copy(researcherId = identityResearcher),
      "$.researcherId",
      ValidationCode.MalformedId
    )
  }

  test("work DOIs are normalized and strictly ascending; workCount is at least 0") {
    has(
      orcidProfile.copy(workDois = Vector("10.0000/ABC")),
      "$.workDois[0]",
      ValidationCode.InvalidValue
    )
    has(
      orcidProfile.copy(workDois = Vector("https://doi.org/10.0000/abc")),
      "$.workDois[0]",
      ValidationCode.InvalidValue
    )
    has(
      orcidProfile.copy(workDois = Vector("10.0000/b", "10.0000/a")),
      "$.workDois[1]",
      ValidationCode.InvalidValue
    )
    has(orcidProfile.copy(workCount = -1), "$.workCount", ValidationCode.InvalidValue)
    assert(errorsOf(orcidProfile.copy(workDois = Vector.empty, workCount = 0)).isEmpty)
  }

  test("an empty normalized name is allowed (a record with no name); null is not") {
    assert(
      errorsOf(orcidProfile.copy(givenNames = None, familyName = None, normalizedName = "")).isEmpty
    )
    has(orcidProfile.copy(normalizedName = null), "$.normalizedName", ValidationCode.MissingField)
  }

  test("optional names and timestamps are non-empty when present") {
    has(orcidProfile.copy(givenNames = Some(" ")), "$.givenNames", ValidationCode.InvalidValue)
    has(orcidProfile.copy(creditName = Some("")), "$.creditName", ValidationCode.InvalidValue)
    has(orcidProfile.copy(lastModified = Some("")), "$.lastModified", ValidationCode.InvalidValue)
    has(orcidProfile.copy(retrievedAtUtc = null), "$.retrievedAtUtc", ValidationCode.MissingField)
  }

  test("employments: institution IDs are institution stable IDs; organization name required") {
    has(
      orcidProfile.copy(employments = Vector(orcidEmployment.copy(institutionId = Some(venueId)))),
      "$.employments[0].institutionId",
      ValidationCode.MalformedId
    )
    has(
      orcidProfile.copy(employments = Vector(orcidEmployment.copy(organizationName = ""))),
      "$.employments[0].organizationName",
      ValidationCode.InvalidValue
    )
    has(
      orcidProfile.copy(employments = Vector(null)),
      "$.employments[0]",
      ValidationCode.MissingField
    )
    assert(
      errorsOf(
        orcidProfile.copy(employments = Vector(orcidEmployment.copy(institutionId = None)))
      ).isEmpty
    )
  }

  test("employment years are source data: an end year before the start year is kept") {
    val odd = orcidEmployment.copy(startYear = Some(2020), endYear = Some(2010))
    assert(errorsOf(orcidProfile.copy(employments = Vector(odd))).isEmpty)
  }

  test("an ORCID profile's provenance names the ORCID dataset") {
    has(
      orcidProfile.copy(provenance = orcidProfile.provenance.copy(sourceDataset = SourceType.Dblp)),
      "$.provenance.sourceDataset",
      ValidationCode.InvalidValue
    )
    has(orcidProfile.copy(provenance = null), "$.provenance", ValidationCode.MissingProvenance)
  }
}
