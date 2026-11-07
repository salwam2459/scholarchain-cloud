package scholarchain.hadoop.sources

import scholarchain.core.Provenance
import upickle.default.{macroRW, ReadWriter}

/*
 * Hadoop-local side records of J02 SourceNormalizeJob. Core has WorkRecord, AuthorMention, Venue,
 * Institution, and Topic, and J02 emits those. The records below carry what those contracts have no
 * field for. They are Hadoop output formats (each schema is versioned and documented in
 * modules/hadoop/docs/J02-source-normalize.md), not cross-stage core contracts. OrcidProfile is a
 * stand-in for a missing core "source person" record (reported as a gap to domain-engineer).
 */

/** One author slot's affiliations on a source work. */
final case class MentionAffiliation(
    mentionId: String,
    position: Int,
    institutionIds: Vector[String],
    rawAffiliations: Vector[String]
)
object MentionAffiliation { implicit val rw: ReadWriter[MentionAffiliation] = macroRW }

/** A topic assigned to a work by the source, with the source's score. */
final case class TopicRef(topicId: String, sourceKey: String, score: Double)
object TopicRef { implicit val rw: ReadWriter[TopicRef] = macroRW }

/**
 * Schema `source-work-extras-v1`: one per accepted OpenAlex or Crossref work, keyed by `workId`.
 *
 * @param requestedDois
 *   the DOIs the subset fetcher requested for this record (sorted, distinct). The join key.
 * @param returnedDoi
 *   the DOI the source itself reports, normalized; it may differ from every requested DOI
 * @param doiMatch
 *   true when `returnedDoi` is one of `requestedDois`
 * @param externalIds
 *   every identifier the source lists for the work, as `scheme -> value` (sorted by scheme)
 */
final case class SourceWorkExtras(
    schemaVersion: String,
    workId: String,
    source: String,
    sourceRecordId: String,
    requestedDois: Vector[String],
    returnedDoi: Option[String],
    doiMatch: Boolean,
    workType: Option[String],
    externalIds: Vector[(String, String)],
    topics: Vector[TopicRef],
    affiliations: Vector[MentionAffiliation],
    retrievedAtUtc: Vector[String],
    provenance: Provenance
)
object SourceWorkExtras {
  val SchemaVersion = "source-work-extras-v1"
  implicit val rw: ReadWriter[SourceWorkExtras] = macroRW
}

/**
 * Schema `source-abstract-v1`: an abstract kept as untrusted text data. `textHash` is core's
 * content hash of `text` and equals the WorkRecord's `abstractTextRef`.
 */
final case class SourceAbstract(
    schemaVersion: String,
    workId: String,
    source: String,
    sourceRecordId: String,
    textHash: String,
    text: String,
    provenance: Provenance
)
object SourceAbstract {
  val SchemaVersion = "source-abstract-v1"
  implicit val rw: ReadWriter[SourceAbstract] = macroRW
}

/** One ORCID employment, linked to an Institution record when the organization is identified. */
final case class OrcidEmployment(
    institutionId: Option[String],
    organizationName: String,
    rorId: Option[String],
    startYear: Option[Int],
    endYear: Option[Int]
)
object OrcidEmployment { implicit val rw: ReadWriter[OrcidEmployment] = macroRW }

/**
 * Schema `orcid-profile-v1` (hadoop-local stand-in; see the core gap in the J02 contract): one
 * minimized ORCID record. `researcherId` is core's `ResearcherId.orcid`. `workDois` are the
 * normalized `self` DOIs of the profile's works (sorted, distinct).
 */
final case class OrcidProfile(
    schemaVersion: String,
    orcid: String,
    researcherId: String,
    givenNames: Option[String],
    familyName: Option[String],
    creditName: Option[String],
    normalizedName: String,
    employments: Vector[OrcidEmployment],
    workDois: Vector[String],
    workCount: Int,
    lastModified: Option[String],
    retrievedAtUtc: Option[String],
    provenance: Provenance
)
object OrcidProfile {
  val SchemaVersion = "orcid-profile-v1"
  implicit val rw: ReadWriter[OrcidProfile] = macroRW
}

/**
 * Schema `doi-request-v1`: one row of a DBLP DOI slice (`slice/dois.tsv`): the DOI the enrichment
 * fetchers requested and the DBLP record it came from.
 */
final case class DoiRequest(
    schemaVersion: String,
    doi: String,
    dblpKey: String,
    dblpWorkId: String,
    recordType: String,
    year: Option[Int],
    authorCount: Option[Int],
    provenance: Provenance
)
object DoiRequest {
  val SchemaVersion = "doi-request-v1"
  implicit val rw: ReadWriter[DoiRequest] = macroRW
}

/**
 * Schema `fetch-gap-v1`: one requested item the subset fetcher did not turn into a record
 * (`status.tsv` state other than `ok`, for example `miss` or `error-too-large`).
 */
final case class FetchGap(
    schemaVersion: String,
    source: String,
    item: String,
    state: String,
    httpStatus: String,
    attempts: Option[Int],
    provenance: Provenance
)
object FetchGap {
  val SchemaVersion = "fetch-gap-v1"
  implicit val rw: ReadWriter[FetchGap] = macroRW
}
