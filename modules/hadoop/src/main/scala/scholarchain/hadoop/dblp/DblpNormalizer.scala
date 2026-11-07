package scholarchain.hadoop.dblp

import scholarchain.core.{
  AuthorMention,
  EntityKeyId,
  IdNamespace,
  MentionId,
  MentionYear,
  Provenance,
  SchemaVersions,
  SourceType,
  Venue,
  Wire,
  WorkId,
  WorkIdNamespace,
  WorkRecord
}
import scholarchain.core.normalization.TextNormalization

/** Run-level inputs of the DBLP extraction (validated by the job settings). */
final case class DblpExtractContext(
    runId: String,
    snapshot: String,
    selectedElements: Set[String],
    keyPrefixes: Vector[String],
    producer: String
)

/** Codes for field-level issues that do not reject a record (each is a Hadoop counter). */
object FieldIssue {
  val YearMissing = "YEAR_MISSING"
  val YearMalformed = "YEAR_MALFORMED"
  val YearOutOfRange = "YEAR_OUT_OF_RANGE"
  val DoiInvalidDropped = "DOI_INVALID_DROPPED"
  val MultipleDois = "MULTIPLE_DOIS"
  val OrcidInvalidDropped = "ORCID_INVALID_DROPPED"
  val NoAuthors = "NO_AUTHORS"
  val DuplicateAuthorName = "DUPLICATE_AUTHOR_NAME"
  val VenueMissing = "VENUE_MISSING"
  val MultipleTitles = "MULTIPLE_TITLES"

  val all: Vector[String] = Vector(
    YearMissing,
    YearMalformed,
    YearOutOfRange,
    DoiInvalidDropped,
    MultipleDois,
    OrcidInvalidDropped,
    NoAuthors,
    DuplicateAuthorName,
    VenueMissing,
    MultipleTitles
  )
}

/** Reject reason codes of the DBLP extraction. */
object RejectReason {
  val MissingKey = "MISSING_KEY"
  val MissingTitle = "MISSING_TITLE"
  val SchemaFailure = "SCHEMA_FAILURE"
  val MalformedXml = "MALFORMED_XML"
  val UndeclaredEntity = "UNDECLARED_ENTITY"
  val OversizeRecord = "OVERSIZE_RECORD"
  val TruncatedRecord = "TRUNCATED_RECORD"
  val UnclosedRecord = "UNCLOSED_RECORD"
  val DuplicateKeyConflict = "DUPLICATE_KEY_CONFLICT"

  val all: Vector[String] = Vector(
    MissingKey,
    MissingTitle,
    SchemaFailure,
    MalformedXml,
    UndeclaredEntity,
    OversizeRecord,
    TruncatedRecord,
    UnclosedRecord,
    DuplicateKeyConflict
  )
}

/** Why a selected-or-not record was not processed further (not a reject). */
object SkipReason {
  val ElementNotSelected = "SKIPPED_ELEMENT"
  val KeyPrefixNotSelected = "SKIPPED_KEY_PREFIX"
}

/** The outcome of normalizing one parsed record. */
sealed trait DblpOutcome
object DblpOutcome {
  final case class Accepted(
      work: WorkRecord,
      venue: Option[Venue],
      links: DblpWorkLinks,
      issues: Vector[String]
  ) extends DblpOutcome
  final case class Rejected(code: String, key: Option[String], reasons: Vector[String])
      extends DblpOutcome
  final case class Skipped(code: String) extends DblpOutcome
}

/**
 * Maps a parsed [[DblpRecord]] onto core's WorkRecord, AuthorMention, and Venue contracts.
 *
 * Mapping (normalization version [[TextNormalization.Version]]):
 *
 *   - work ID: `WorkId.of(dblp, key)`; the dblp key is the source record ID. Which ID is
 *     authoritative across sources is decided later (entity resolution), not here.
 *   - title: the first `<title>` in NFC with whitespace collapsed (lossless; inline markup
 *     flattened); a missing or blank title rejects the record. More than one title is a field issue
 *     (the first is kept). Raw author names and venue names are cleaned the same way; only
 *     `normalizedTitle` and `normalizedName` use NFKC folding.
 *   - year: the first `<year>` if it is four digits and at least core's MentionYear.Minimum (1);
 *     else None with YEAR_MISSING, YEAR_MALFORMED, or YEAR_OUT_OF_RANGE (for example `0000`). The
 *     record is kept, so a work without a usable year still yields a team and its pairs.
 *   - links: `<ee>`, `<url>`, the record element, `publtype`, and `mdate` go to the hadoop-local
 *     [[DblpWorkLinks]] side record (core WorkRecord has no fields for them).
 *   - authors: `<author>` elements in document order, positions 1..n, mention ID
 *     `MentionId.of(DBLP, key, position)`. A repeated name is kept as its own mention (field
 *     issue). An invalid `orcid` attribute is dropped (field issue), never guessed.
 *   - venue: `venueSourceKey(key)` plus the first `<journal>` (or `<booktitle>`) gives a Venue with
 *     source namespace `dblp-venue`; otherwise no venue (field issue).
 *   - DOI and arXiv ID: from the first `<ee>` resolver link of each kind; further distinct DOIs are
 *     a field issue. Every `<ee>` is also kept verbatim in DblpWorkLinks.
 *   - every produced record is checked by core's validator; any error rejects the whole record.
 */
object DblpNormalizer {

  val VenueNamespace = "dblp-venue"

  private def provenance(ctx: DblpExtractContext, sourceRecordId: String): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.Dblp,
      sourceRecordId,
      ctx.snapshot,
      ctx.runId,
      ctx.producer,
      Some(TextNormalization.Version),
      Vector.empty
    )

  def normalize(record: DblpRecord, ctx: DblpExtractContext): DblpOutcome = {
    val key = record.key.map(TextNormalization.clean).filter(_.nonEmpty)
    if (!ctx.selectedElements.contains(record.element))
      DblpOutcome.Skipped(SkipReason.ElementNotSelected)
    else
      key match {
        case None => DblpOutcome.Rejected(RejectReason.MissingKey, None, Vector("no key attribute"))
        case Some(k) if !TextNormalization.keyHasPrefix(k, ctx.keyPrefixes) =>
          DblpOutcome.Skipped(SkipReason.KeyPrefixNotSelected)
        case Some(k) => normalizeSelected(record, k, ctx)
      }
  }

  private def normalizeSelected(
      record: DblpRecord,
      key: String,
      ctx: DblpExtractContext
  ): DblpOutcome = {
    val issues = Vector.newBuilder[String]
    val title = record.titles.headOption.map(TextNormalization.clean).getOrElse("")
    if (record.titles.size > 1) issues += FieldIssue.MultipleTitles
    if (title.isEmpty)
      DblpOutcome.Rejected(RejectReason.MissingTitle, Some(key), Vector("no non-blank <title>"))
    else
      WorkId.of(WorkIdNamespace.DblpKey, key) match {
        case Left(reason) =>
          DblpOutcome.Rejected(RejectReason.SchemaFailure, Some(key), Vector(reason))
        case Right(workId) =>
          val year = record.years.headOption match {
            case None => issues += FieldIssue.YearMissing; None
            case Some(raw) =>
              TextNormalization.year(raw) match {
                case Right(y) if y >= MentionYear.Minimum => Some(y)
                case Right(_) => issues += FieldIssue.YearOutOfRange; None
                case Left(_)  => issues += FieldIssue.YearMalformed; None
              }
          }
          val doiResults = record.ees.map(TextNormalization.doiFromLink)
          if (doiResults.exists(_.isLeft)) issues += FieldIssue.DoiInvalidDropped
          val dois = doiResults.collect { case Right(Some(d)) => d }.distinct
          if (dois.size > 1) issues += FieldIssue.MultipleDois
          val arxiv = record.ees.flatMap(TextNormalization.arxivFromLink).headOption
          val prov = provenance(ctx, key)
          val names = record.authors.map(a => TextNormalization.clean(a.name))
          if (names.isEmpty) issues += FieldIssue.NoAuthors
          if (names.distinct.size != names.size) issues += FieldIssue.DuplicateAuthorName
          val mentionIds =
            record.authors.indices.map(i => MentionId.of(SourceType.Dblp, key, i + 1))
          mentionIds.collectFirst { case Left(reason) => reason } match {
            case Some(reason) =>
              DblpOutcome.Rejected(RejectReason.SchemaFailure, Some(key), Vector(reason))
            case None =>
              val mentions = record.authors.zipWithIndex.map { case (a, i) =>
                val orcid = a.orcidAttribute.flatMap { raw =>
                  TextNormalization.orcid(raw) match {
                    case Right(o) => Some(o)
                    case Left(_)  => issues += FieldIssue.OrcidInvalidDropped; None
                  }
                }
                AuthorMention(
                  SchemaVersions.AuthorMention.current,
                  mentionIds(i).toOption.get,
                  workId,
                  SourceType.Dblp,
                  key,
                  i + 1,
                  names(i),
                  TextNormalization.normalizeName(names(i)),
                  orcid,
                  None,
                  prov
                )
              }
              val venue = venueOf(record, key, ctx)
              if (venue.isEmpty) issues += FieldIssue.VenueMissing
              val work = WorkRecord(
                SchemaVersions.WorkRecord.current,
                workId,
                WorkIdNamespace.DblpKey,
                key,
                SourceType.Dblp,
                key,
                title,
                TextNormalization.normalizeTitle(title),
                year,
                venue.map(_.venueId),
                dois.headOption,
                arxiv,
                mentions,
                None,
                prov
              )
              val errors =
                Wire.validate(work).left.toOption.getOrElse(Vector.empty) ++
                  venue.flatMap(v => Wire.validate(v).left.toOption).getOrElse(Vector.empty)
              if (errors.nonEmpty)
                DblpOutcome.Rejected(
                  RejectReason.SchemaFailure,
                  Some(key),
                  errors.map(e => s"${e.path} ${e.code.wire}: ${e.message}")
                )
              else {
                val links = DblpWorkLinks(
                  DblpWorkLinks.SchemaVersion,
                  workId,
                  key,
                  record.element,
                  record.publtype.map(TextNormalization.clean).filter(_.nonEmpty),
                  record.mdate.map(TextNormalization.clean).filter(_.nonEmpty),
                  record.ees.map(TextNormalization.clean).filter(_.nonEmpty),
                  record.urls.map(TextNormalization.clean).filter(_.nonEmpty),
                  Vector.empty,
                  prov
                )
                DblpOutcome.Accepted(work, venue, links, issues.result().distinct)
              }
          }
      }
  }

  private def venueOf(record: DblpRecord, key: String, ctx: DblpExtractContext): Option[Venue] = {
    val name = (record.journals ++ record.booktitles)
      .map(TextNormalization.clean)
      .find(_.nonEmpty)
    for {
      sourceKey <- TextNormalization.venueSourceKey(key)
      n <- name
      id <- EntityKeyId.of(IdNamespace.Venue, VenueNamespace, sourceKey).toOption
    } yield Venue(
      SchemaVersions.Venue.current,
      id,
      VenueNamespace,
      sourceKey,
      n,
      provenance(ctx, sourceKey)
    )
  }
}
