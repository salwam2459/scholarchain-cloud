package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * Mention-level collaboration records (Phase 4).
 *
 * These are written by Hadoop before entity resolution, when the only person-level identifiers are
 * author-mention IDs (`mention:v1:...`). Spark later maps them onto canonical researcher IDs and
 * builds the researcher-level records (PublicationTeam, CoauthorPairCandidate, AuthorshipRecord).
 *
 * Every mention ID in these records is checked against the mention-ID formula: it must equal
 * [[MentionId.of]](source, sourceRecordId, position), where `source` and `sourceRecordId` identify
 * the source work the mentions were extracted from. So author order and positions are auditable
 * from the record alone, and a position can never drift away from its mention.
 *
 * `year`, when present, is a calendar year of at least 1 (see [[MentionYear]]). An absent year is
 * `null` on the wire; a source work without a usable year still yields a team and its pairs.
 */
object MentionYear {

  /** Smallest accepted year: there is no year 0 or negative year in the source calendars. */
  val Minimum: Int = 1

  def check(path: String, year: Option[Int]): Vector[ValidationError] = {
    import Checks._
    if (year eq null) present(path, year)
    else
      year.fold(none)(y =>
        when(y < Minimum)(
          error(path, ValidationCode.InvalidValue, s"year $y is below the minimum $Minimum")
        )
      )
  }
}

/** Shared checks for records that carry the source work of their mentions. */
private[core] object MentionChecks {
  import Checks._

  def source(path: String, source: SourceType, sourceRecordId: String): Errors =
    present(s"$path.source", source) ++ nonEmpty(s"$path.sourceRecordId", sourceRecordId)

  /** The mention ID recomputed at `position`; skipped when an input is already reported. */
  def mentionAt(
      path: String,
      mentionId: String,
      source: SourceType,
      sourceRecordId: String,
      position: Int
  ): Errors =
    when(
      StableId.isWellFormed(mentionId, Vector(IdNamespace.Mention)) && (source ne null) &&
        (sourceRecordId ne null) && sourceRecordId.trim.nonEmpty && position >= 1
    )(recomputedId(path, mentionId, MentionId.of(source, sourceRecordId, position)))
}

/**
 * The author team of one source work, as ordered author mentions, before entity resolution.
 *
 * `memberMentionIds` holds every author slot of the work in source author order: element `i`
 * (0-based) is the mention at 1-based position `i + 1`, so it must equal [[MentionId.of]](source,
 * sourceRecordId, i + 1). The list is non-empty and distinct, and its size is the team size.
 */
final case class MentionPublicationTeam(
    schemaVersion: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    year: Option[Int],
    memberMentionIds: Vector[String],
    provenance: Provenance
) {

  /** Number of author slots on the work. */
  def teamSize: Int = memberMentionIds.size
}

object MentionPublicationTeam {
  implicit val rw: ReadWriter[MentionPublicationTeam] = macroRW

  implicit val validator: Validator[MentionPublicationTeam] =
    Validator.instance[MentionPublicationTeam] { (t, path) =>
      import Checks._
      schemaVersion(
        s"$path.schemaVersion",
        t.schemaVersion,
        SchemaVersions.MentionPublicationTeam
      ) ++
        stableId(s"$path.workId", t.workId, Vector(IdNamespace.Work)) ++
        MentionChecks.source(path, t.source, t.sourceRecordId) ++
        MentionYear.check(s"$path.year", t.year) ++
        each(s"$path.memberMentionIds", t.memberMentionIds)((m, at) =>
          stableId(at, m, Vector(IdNamespace.Mention))
        ) ++
        when((t.memberMentionIds ne null) && t.memberMentionIds.isEmpty)(
          error(s"$path.memberMentionIds", ValidationCode.InvalidValue, "team has no members")
        ) ++
        distinct(s"$path.memberMentionIds", t.memberMentionIds) ++
        (if (t.memberMentionIds eq null) none
         else
           t.memberMentionIds.zipWithIndex.flatMap { case (m, i) =>
             MentionChecks.mentionAt(
               s"$path.memberMentionIds[$i]",
               m,
               t.source,
               t.sourceRecordId,
               i + 1
             )
           }) ++
        provenance(s"$path.provenance", t.provenance)
    }
}

/**
 * One author-paper record: the author mention at `authorPosition` (1-based) on one work, keyed by
 * (`mentionId`, `workId`). `mentionId` must equal [[MentionId.of]](source, sourceRecordId,
 * authorPosition).
 */
final case class AuthorPaperRecord(
    schemaVersion: String,
    mentionId: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    authorPosition: Int,
    year: Option[Int],
    provenance: Provenance
)

object AuthorPaperRecord {
  implicit val rw: ReadWriter[AuthorPaperRecord] = macroRW

  implicit val validator: Validator[AuthorPaperRecord] =
    Validator.instance[AuthorPaperRecord] { (a, path) =>
      import Checks._
      schemaVersion(s"$path.schemaVersion", a.schemaVersion, SchemaVersions.AuthorPaperRecord) ++
        stableId(s"$path.mentionId", a.mentionId, Vector(IdNamespace.Mention)) ++
        stableId(s"$path.workId", a.workId, Vector(IdNamespace.Work)) ++
        MentionChecks.source(path, a.source, a.sourceRecordId) ++
        atLeast(s"$path.authorPosition", a.authorPosition.toLong, 1L) ++
        MentionChecks.mentionAt(
          s"$path.mentionId",
          a.mentionId,
          a.source,
          a.sourceRecordId,
          a.authorPosition
        ) ++
        MentionYear.check(s"$path.year", a.year) ++
        provenance(s"$path.provenance", a.provenance)
    }
}

/**
 * One undirected coauthor pair of author mentions induced by one work, before entity resolution and
 * before consolidation.
 *
 * The pair follows the [[CoauthorPair]] rule: `mentionA` sorts strictly before `mentionB` by plain
 * `String` comparison, and equal IDs are rejected. `positionA` and `positionB` are the 1-based
 * author positions of A and B and move with them when the pair is reordered; each mention ID must
 * equal [[MentionId.of]](source, sourceRecordId, its position). `teamSize` is the number of authors
 * on the work. `year` is optional.
 */
final case class MentionPairCandidate(
    schemaVersion: String,
    mentionA: String,
    mentionB: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    year: Option[Int],
    positionA: Int,
    positionB: Int,
    teamSize: Int,
    provenance: Provenance
)

object MentionPairCandidate {
  implicit val rw: ReadWriter[MentionPairCandidate] = macroRW

  /**
   * Builds a candidate from two (mention ID, position) slots in any order, applying the pair
   * canonicalization rule. Equal mention IDs are rejected. The result is not validated; call
   * [[Wire.validate]] for the full checks.
   */
  def canonical(
      first: (String, Int),
      second: (String, Int),
      workId: String,
      source: SourceType,
      sourceRecordId: String,
      year: Option[Int],
      teamSize: Int,
      provenance: Provenance
  ): Either[String, MentionPairCandidate] =
    if (first == null || second == null) Left("pair slot is missing")
    else
      CoauthorPair.canonical(first._1, second._1).map { case (a, _) =>
        val (lo, hi) = if (a == first._1) (first, second) else (second, first)
        MentionPairCandidate(
          SchemaVersions.MentionPairCandidate.current,
          lo._1,
          hi._1,
          workId,
          source,
          sourceRecordId,
          year,
          lo._2,
          hi._2,
          teamSize,
          provenance
        )
      }

  implicit val validator: Validator[MentionPairCandidate] =
    Validator.instance[MentionPairCandidate] { (c, path) =>
      import Checks._
      schemaVersion(
        s"$path.schemaVersion",
        c.schemaVersion,
        SchemaVersions.MentionPairCandidate
      ) ++
        stableId(s"$path.mentionA", c.mentionA, Vector(IdNamespace.Mention)) ++
        stableId(s"$path.mentionB", c.mentionB, Vector(IdNamespace.Mention)) ++
        canonicalPair(s"$path.mentionB", c.mentionA, c.mentionB) ++
        stableId(s"$path.workId", c.workId, Vector(IdNamespace.Work)) ++
        MentionChecks.source(path, c.source, c.sourceRecordId) ++
        MentionYear.check(s"$path.year", c.year) ++
        atLeast(s"$path.teamSize", c.teamSize.toLong, 2L) ++
        atLeast(s"$path.positionA", c.positionA.toLong, 1L) ++
        atLeast(s"$path.positionB", c.positionB.toLong, 1L) ++
        when(c.positionA == c.positionB)(
          error(s"$path.positionB", ValidationCode.InvalidValue, "positions must differ")
        ) ++
        when(c.positionA > c.teamSize || c.positionB > c.teamSize)(
          error(s"$path.teamSize", ValidationCode.InvalidValue, "a position exceeds teamSize")
        ) ++
        MentionChecks.mentionAt(
          s"$path.mentionA",
          c.mentionA,
          c.source,
          c.sourceRecordId,
          c.positionA
        ) ++
        MentionChecks.mentionAt(
          s"$path.mentionB",
          c.mentionB,
          c.source,
          c.sourceRecordId,
          c.positionB
        ) ++
        provenance(s"$path.provenance", c.provenance)
    }
}
