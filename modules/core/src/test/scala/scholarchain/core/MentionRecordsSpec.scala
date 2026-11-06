package scholarchain.core

import org.scalatest.funsuite.AnyFunSuite

import Fixtures._

/**
 * Feature tests for the Phase 4 mention-level records written by Hadoop before entity resolution:
 * MentionPublicationTeam, AuthorPaperRecord, and MentionPairCandidate.
 */
class MentionRecordsSpec extends AnyFunSuite {

  private def codesOf[A](a: A)(implicit v: Validator[A]): Vector[ValidationCode] =
    v.errors(a).map(_.code)

  private def rejectsWith[A](a: A, code: ValidationCode)(implicit v: Validator[A]): Unit = {
    val errors = v.errors(a)
    assert(errors.exists(_.code == code), s"expected $code, got $errors")
  }

  private val M1 = mention1.mentionId
  private val M2 = mention2.mentionId
  private val M3 = mentionId3

  // ---- fixtures

  test("mention-level fixtures are valid") {
    assert(codesOf(mentionTeam).isEmpty, mentionTeam)
    assert(codesOf(authorPaper).isEmpty, authorPaper)
    assert(codesOf(mentionPair).isEmpty, mentionPair)
  }

  test("a single-author team is valid (team size 1, no pairs)") {
    assert(codesOf(mentionTeam.copy(memberMentionIds = Vector(M1))).isEmpty)
    assert(mentionTeam.copy(memberMentionIds = Vector(M1)).teamSize == 1)
    assert(mentionTeam.teamSize == 3)
  }

  // ---- provenance is mandatory

  test("missing provenance is rejected as MISSING_PROVENANCE") {
    assert(codesOf(mentionTeam.copy(provenance = null)) == Vector(ValidationCode.MissingProvenance))
    assert(codesOf(authorPaper.copy(provenance = null)) == Vector(ValidationCode.MissingProvenance))
    assert(codesOf(mentionPair.copy(provenance = null)) == Vector(ValidationCode.MissingProvenance))
  }

  test("null provenance on the wire is rejected") {
    val team =
      Wire.encode(mentionTeam).replaceFirst("\"provenance\":\\{.*\\}\\}$", "\"provenance\":null}")
    assert(team.endsWith("\"provenance\":null}"))
    val r = Wire.decode[MentionPublicationTeam](team)
    assert(r.left.toOption.exists(_.exists(_.code == ValidationCode.MissingProvenance)), r)
  }

  // ---- malformed or non-mention IDs

  test("researcher IDs are not accepted where mention IDs are required") {
    rejectsWith(
      mentionTeam.copy(memberMentionIds = Vector(researcherA)),
      ValidationCode.MalformedId
    )
    rejectsWith(authorPaper.copy(mentionId = researcherA), ValidationCode.MalformedId)
    rejectsWith(mentionPair.copy(mentionA = identityResearcher), ValidationCode.MalformedId)
    rejectsWith(mentionPair.copy(mentionB = workId), ValidationCode.MalformedId)
  }

  test("malformed mention IDs are rejected") {
    val bad = Vector(
      M1.toUpperCase,
      M1.dropRight(1),
      "mention:v2:" + M1.stripPrefix("mention:v1:"),
      "mention-" + M1,
      ""
    )
    bad.foreach { id =>
      rejectsWith(
        mentionTeam.copy(memberMentionIds = Vector(id, M2, M3)),
        ValidationCode.MalformedId
      )
      rejectsWith(authorPaper.copy(mentionId = id), ValidationCode.MalformedId)
      rejectsWith(mentionPair.copy(mentionA = id), ValidationCode.MalformedId)
    }
  }

  test("null IDs are MISSING_FIELD") {
    rejectsWith(mentionTeam.copy(memberMentionIds = null), ValidationCode.MissingField)
    rejectsWith(mentionTeam.copy(memberMentionIds = Vector(M1, null)), ValidationCode.MissingField)
    rejectsWith(authorPaper.copy(mentionId = null), ValidationCode.MissingField)
    rejectsWith(mentionPair.copy(mentionB = null), ValidationCode.MissingField)
  }

  test("a malformed work ID is rejected") {
    rejectsWith(mentionTeam.copy(workId = M1), ValidationCode.MalformedId)
    rejectsWith(authorPaper.copy(workId = "doi:10.0000/x"), ValidationCode.MalformedId)
    rejectsWith(mentionPair.copy(workId = researcherA), ValidationCode.MalformedId)
  }

  test("a well-formed mention ID from another work or position is rejected (ID mismatch)") {
    val otherWork = ok(MentionId.of(SourceType.Dblp, "synthetic/conf/Example2", 1))
    rejectsWith(mentionTeam.copy(memberMentionIds = Vector(otherWork)), ValidationCode.IdMismatch)
    rejectsWith(authorPaper.copy(authorPosition = 3), ValidationCode.IdMismatch)
    rejectsWith(authorPaper.copy(source = SourceType.OpenAlex), ValidationCode.IdMismatch)
    rejectsWith(
      mentionPair.copy(sourceRecordId = "synthetic/conf/Example2"),
      ValidationCode.IdMismatch
    )
  }

  test("source and sourceRecordId are required") {
    rejectsWith(mentionTeam.copy(source = null), ValidationCode.MissingField)
    rejectsWith(authorPaper.copy(sourceRecordId = null), ValidationCode.MissingField)
    rejectsWith(mentionPair.copy(sourceRecordId = " "), ValidationCode.InvalidValue)
  }

  // ---- team order, emptiness, duplicates

  test("team members must be in source author order") {
    val reordered = mentionTeam.copy(memberMentionIds = Vector(M2, M1, M3))
    assert(codesOf(reordered) == Vector(ValidationCode.IdMismatch, ValidationCode.IdMismatch))
    // Sorted order is not author order here (M3 < M2 < M1), so a sorted team is rejected too.
    val sorted = mentionTeam.copy(memberMentionIds = Vector(M1, M2, M3).sorted)
    assert(sorted.memberMentionIds == Vector(M3, M2, M1))
    rejectsWith(sorted, ValidationCode.IdMismatch)
  }

  test("a team with a gap in author positions is rejected") {
    rejectsWith(mentionTeam.copy(memberMentionIds = Vector(M1, M3)), ValidationCode.IdMismatch)
  }

  test("an empty team is rejected") {
    val empty = mentionTeam.copy(memberMentionIds = Vector.empty)
    assert(codesOf(empty) == Vector(ValidationCode.InvalidValue))
  }

  test("duplicate team members are rejected") {
    val dup = mentionTeam.copy(memberMentionIds = Vector(M1, M1))
    assert(
      v(dup).exists(e =>
        e.code == ValidationCode.InvalidValue && e.message == "list contains duplicates"
      ),
      v(dup)
    )
  }

  private def v[A](a: A)(implicit va: Validator[A]): Vector[ValidationError] = va.errors(a)

  // ---- pair order (the CoauthorPair rule applied to mention IDs)

  test("pair order: reversed mentions (with their positions) are rejected as NON_CANONICAL_PAIR") {
    assert(M3.compareTo(M1) < 0)
    val swapped = mentionPair.copy(
      mentionA = mentionPair.mentionB,
      mentionB = mentionPair.mentionA,
      positionA = mentionPair.positionB,
      positionB = mentionPair.positionA
    )
    assert(codesOf(swapped) == Vector(ValidationCode.NonCanonicalPair))
  }

  test("pair order: equal mention IDs are rejected") {
    val self = mentionPair.copy(mentionB = mentionPair.mentionA)
    rejectsWith(self, ValidationCode.NonCanonicalPair)
  }

  test("pair positions must move with their mentions") {
    val positionsSwapped = mentionPair.copy(positionA = 1, positionB = 3)
    assert(
      codesOf(positionsSwapped) == Vector(ValidationCode.IdMismatch, ValidationCode.IdMismatch)
    )
  }

  test("pair position and team size bounds") {
    rejectsWith(mentionPair.copy(teamSize = 1), ValidationCode.InvalidValue)
    rejectsWith(mentionPair.copy(teamSize = 2), ValidationCode.InvalidValue) // position 3 > 2
    rejectsWith(mentionPair.copy(positionB = 3), ValidationCode.InvalidValue) // equal positions
    rejectsWith(mentionPair.copy(positionA = 0), ValidationCode.InvalidValue)
    rejectsWith(authorPaper.copy(authorPosition = 0), ValidationCode.InvalidValue)
  }

  test("pair builder canonicalizes and moves positions with mentions") {
    val built = MentionPairCandidate.canonical(
      (M1, 1),
      (M3, 3),
      workId,
      SourceType.Dblp,
      DblpKey,
      Some(2020),
      3,
      mentionPair.provenance
    )
    assert(built == Right(mentionPair))
    val reversed = MentionPairCandidate.canonical(
      (M3, 3),
      (M1, 1),
      workId,
      SourceType.Dblp,
      DblpKey,
      Some(2020),
      3,
      mentionPair.provenance
    )
    assert(reversed == Right(mentionPair))
  }

  test("pair builder rejects equal and missing mention IDs") {
    def build(a: (String, Int), b: (String, Int)) =
      MentionPairCandidate.canonical(
        a,
        b,
        workId,
        SourceType.Dblp,
        DblpKey,
        None,
        3,
        mentionPair.provenance
      )
    assert(build((M1, 1), (M1, 2)).isLeft)
    assert(build((null, 1), (M1, 2)).isLeft)
    assert(build(null, (M1, 2)).isLeft)
  }

  test("every pair the builder makes from a valid team validates") {
    val team = mentionTeam.memberMentionIds.zipWithIndex.map { case (m, i) => (m, i + 1) }
    val pairs = for {
      i <- team.indices
      j <- team.indices if i < j
    } yield ok(
      MentionPairCandidate.canonical(
        team(i),
        team(j),
        workId,
        SourceType.Dblp,
        DblpKey,
        None,
        team.size,
        mentionPair.provenance
      )
    )
    assert(pairs.size == 3)
    pairs.foreach(p => assert(codesOf(p).isEmpty, p))
  }

  // ---- year: optional, and a present year must be valid

  test("year absent is valid on every mention-level record") {
    assert(codesOf(mentionTeam.copy(year = None)).isEmpty)
    assert(codesOf(authorPaper.copy(year = None)).isEmpty)
    assert(codesOf(mentionPair.copy(year = None)).isEmpty)
  }

  test("year present is valid, including the minimum year 1") {
    Vector(1, 1936, 2020).foreach { y =>
      assert(codesOf(mentionTeam.copy(year = Some(y))).isEmpty, y)
      assert(codesOf(authorPaper.copy(year = Some(y))).isEmpty, y)
      assert(codesOf(mentionPair.copy(year = Some(y))).isEmpty, y)
    }
  }

  test("an invalid year (0 or negative) is rejected") {
    Vector(0, -1, Int.MinValue).foreach { y =>
      assert(codesOf(mentionTeam.copy(year = Some(y))) == Vector(ValidationCode.InvalidValue), y)
      assert(codesOf(authorPaper.copy(year = Some(y))) == Vector(ValidationCode.InvalidValue), y)
      assert(codesOf(mentionPair.copy(year = Some(y))) == Vector(ValidationCode.InvalidValue), y)
    }
  }

  test("a null year is MISSING_FIELD (the key is always written, as null when absent)") {
    rejectsWith(mentionTeam.copy(year = null), ValidationCode.MissingField)
    rejectsWith(authorPaper.copy(year = null), ValidationCode.MissingField)
    rejectsWith(mentionPair.copy(year = null), ValidationCode.MissingField)
  }

  test("year on the wire: null decodes to None, an invalid year and a missing key are rejected") {
    val json = Wire.encode(mentionPair)
    assert(json.contains("\"year\":2020"))
    assert(
      Wire.decode[MentionPairCandidate](json.replace("\"year\":2020", "\"year\":null")) ==
        Right(mentionPair.copy(year = None))
    )
    val zero = Wire.decode[MentionPairCandidate](json.replace("\"year\":2020", "\"year\":0"))
    assert(zero.left.toOption.exists(_.exists(_.code == ValidationCode.InvalidValue)), zero)
    val missing = Wire.decode[MentionPairCandidate](json.replace("\"year\":2020,", ""))
    assert(missing.left.toOption.exists(_.exists(_.code == ValidationCode.DecodeFailure)), missing)
  }

  // ---- the researcher-level records are unchanged

  test("researcher-level records still reject mention IDs") {
    rejectsWith(team.copy(memberResearcherIds = Vector(M1, M2)), ValidationCode.MalformedId)
    rejectsWith(pairCandidate.copy(researcherA = M3, researcherB = M1), ValidationCode.MalformedId)
    rejectsWith(authorship.copy(researcherId = M1), ValidationCode.MalformedId)
  }
}
