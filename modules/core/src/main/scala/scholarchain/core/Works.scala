package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

/**
 * One author slot on one source work, before identity resolution.
 *
 * `mentionId` must equal [[MentionId.of]](source, sourceRecordId, position), where `sourceRecordId`
 * is the source ID of the work and `position` is the 1-based author order. `orcid`, when present,
 * is a normalized ORCID iD that passes the MOD 11-2 check. A matching name is never identity
 * evidence on its own.
 */
final case class AuthorMention(
    schemaVersion: String,
    mentionId: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    position: Int,
    rawName: String,
    normalizedName: String,
    orcid: Option[String],
    sourcePersonKey: Option[String],
    provenance: Provenance
)

object AuthorMention {
  implicit val rw: ReadWriter[AuthorMention] = macroRW

  implicit val validator: Validator[AuthorMention] = Validator.instance[AuthorMention] {
    (m, path) =>
      import Checks._
      schemaVersion(s"$path.schemaVersion", m.schemaVersion, SchemaVersions.AuthorMention) ++
        stableId(s"$path.mentionId", m.mentionId, Vector(IdNamespace.Mention)) ++
        stableId(s"$path.workId", m.workId, Vector(IdNamespace.Work)) ++
        present(s"$path.source", m.source) ++
        nonEmpty(s"$path.sourceRecordId", m.sourceRecordId) ++
        atLeast(s"$path.position", m.position.toLong, 1L) ++
        nonEmpty(s"$path.rawName", m.rawName) ++
        nonEmpty(s"$path.normalizedName", m.normalizedName) ++
        (if (m.orcid eq null) present(s"$path.orcid", m.orcid)
         else
           m.orcid.fold(none)(o =>
             when(!Orcid.isValid(o))(
               error(s"$path.orcid", ValidationCode.MalformedId, s"not a normalized ORCID iD: $o")
             )
           )) ++
        optionalNonEmpty(s"$path.sourcePersonKey", m.sourcePersonKey) ++
        when(
          StableId.isWellFormed(m.mentionId) && (m.source ne null) && (m.sourceRecordId ne null)
        )(
          recomputedId(
            s"$path.mentionId",
            m.mentionId,
            MentionId.of(m.source, m.sourceRecordId, m.position)
          )
        ) ++
        provenance(s"$path.provenance", m.provenance)
  }
}

/**
 * A source publication record after parsing and normalization.
 *
 * `workId` must equal [[WorkId.of]](workIdNamespace, workIdSource): the namespace and source ID
 * that the ID was derived from are kept so the ID can be audited. `authors` are in author order
 * with positions exactly 1..n, and every author carries this record's `workId`. `doi`, when
 * present, is in normalized form (lowercase, no resolver prefix).
 */
final case class WorkRecord(
    schemaVersion: String,
    workId: String,
    workIdNamespace: WorkIdNamespace,
    workIdSource: String,
    source: SourceType,
    sourceRecordId: String,
    title: String,
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[String],
    doi: Option[String],
    arxivId: Option[String],
    authors: Vector[AuthorMention],
    abstractTextRef: Option[String],
    provenance: Provenance
)

object WorkRecord {
  implicit val rw: ReadWriter[WorkRecord] = macroRW

  implicit val validator: Validator[WorkRecord] = Validator.instance[WorkRecord] { (w, path) =>
    import Checks._
    val authorChecks =
      each(s"$path.authors", w.authors) { (a, at) =>
        nested(at, a) ++
          when((a ne null) && (a.workId ne null) && a.workId != w.workId)(
            error(s"$at.workId", ValidationCode.InvalidValue, "author workId differs from workId")
          )
      } ++
        when(
          (w.authors ne null) && !w.authors.contains(null) &&
            w.authors.map(_.position) != (1 to w.authors.size).toVector
        )(
          error(s"$path.authors", ValidationCode.InvalidValue, "author positions must be 1..n")
        )
    schemaVersion(s"$path.schemaVersion", w.schemaVersion, SchemaVersions.WorkRecord) ++
      stableId(s"$path.workId", w.workId, Vector(IdNamespace.Work)) ++
      present(s"$path.workIdNamespace", w.workIdNamespace) ++
      nonEmpty(s"$path.workIdSource", w.workIdSource) ++
      when(
        StableId.isWellFormed(w.workId) && (w.workIdNamespace ne null) && (w.workIdSource ne null)
      )(recomputedId(s"$path.workId", w.workId, WorkId.of(w.workIdNamespace, w.workIdSource))) ++
      present(s"$path.source", w.source) ++
      nonEmpty(s"$path.sourceRecordId", w.sourceRecordId) ++
      nonEmpty(s"$path.title", w.title) ++
      present(s"$path.normalizedTitle", w.normalizedTitle) ++
      present(s"$path.year", w.year) ++
      optionalStableId(s"$path.venueId", w.venueId, Vector(IdNamespace.Venue)) ++
      (if (w.doi eq null) present(s"$path.doi", w.doi)
       else
         w.doi.fold(none)(d =>
           when(!Doi.isNormalized(d))(
             error(s"$path.doi", ValidationCode.MalformedId, s"not a normalized DOI: $d")
           )
         )) ++
      optionalNonEmpty(s"$path.arxivId", w.arxivId) ++
      authorChecks ++
      optionalNonEmpty(s"$path.abstractTextRef", w.abstractTextRef) ++
      provenance(s"$path.provenance", w.provenance)
  }
}

/**
 * A publication venue. `venueId` must equal [[EntityKeyId.of]](`venue`, sourceNamespace,
 * sourceKey).
 */
final case class Venue(
    schemaVersion: String,
    venueId: String,
    sourceNamespace: String,
    sourceKey: String,
    name: String,
    provenance: Provenance
)

object Venue {
  implicit val rw: ReadWriter[Venue] = macroRW

  implicit val validator: Validator[Venue] = Validator.instance[Venue] { (v, path) =>
    import Checks._
    schemaVersion(s"$path.schemaVersion", v.schemaVersion, SchemaVersions.Venue) ++
      EntityKeyChecks.check(
        path,
        "venueId",
        IdNamespace.Venue,
        v.venueId,
        v.sourceNamespace,
        v.sourceKey
      ) ++
      nonEmpty(s"$path.name", v.name) ++
      provenance(s"$path.provenance", v.provenance)
  }
}

/**
 * A research institution. `institutionId` must equal [[EntityKeyId.of]](`institution`,
 * sourceNamespace, sourceKey). `countryCode`, when present, is two uppercase ASCII letters.
 */
final case class Institution(
    schemaVersion: String,
    institutionId: String,
    sourceNamespace: String,
    sourceKey: String,
    name: String,
    countryCode: Option[String],
    provenance: Provenance
)

object Institution {
  implicit val rw: ReadWriter[Institution] = macroRW

  private val CountryPattern = "[A-Z]{2}".r.pattern

  implicit val validator: Validator[Institution] = Validator.instance[Institution] { (i, path) =>
    import Checks._
    schemaVersion(s"$path.schemaVersion", i.schemaVersion, SchemaVersions.Institution) ++
      EntityKeyChecks.check(
        path,
        "institutionId",
        IdNamespace.Institution,
        i.institutionId,
        i.sourceNamespace,
        i.sourceKey
      ) ++
      nonEmpty(s"$path.name", i.name) ++
      (if (i.countryCode eq null) present(s"$path.countryCode", i.countryCode)
       else
         i.countryCode.fold(none)(c =>
           when(!CountryPattern.matcher(c).matches())(
             error(s"$path.countryCode", ValidationCode.InvalidValue, s"not a country code: $c")
           )
         )) ++
      provenance(s"$path.provenance", i.provenance)
  }
}

/**
 * A research topic. `topicId` must equal [[EntityKeyId.of]](`topic`, sourceNamespace, sourceKey).
 */
final case class Topic(
    schemaVersion: String,
    topicId: String,
    sourceNamespace: String,
    sourceKey: String,
    label: String,
    provenance: Provenance
)

object Topic {
  implicit val rw: ReadWriter[Topic] = macroRW

  implicit val validator: Validator[Topic] = Validator.instance[Topic] { (t, path) =>
    import Checks._
    schemaVersion(s"$path.schemaVersion", t.schemaVersion, SchemaVersions.Topic) ++
      EntityKeyChecks.check(
        path,
        "topicId",
        IdNamespace.Topic,
        t.topicId,
        t.sourceNamespace,
        t.sourceKey
      ) ++
      nonEmpty(s"$path.label", t.label) ++
      provenance(s"$path.provenance", t.provenance)
  }
}

/** Shared ID checks for venue, institution, and topic records. */
private[core] object EntityKeyChecks {
  import Checks._

  def check(
      path: String,
      idField: String,
      namespace: String,
      id: String,
      sourceNamespace: String,
      sourceKey: String
  ): Errors =
    stableId(s"$path.$idField", id, Vector(namespace)) ++
      (if (sourceNamespace eq null) present(s"$path.sourceNamespace", sourceNamespace)
       else
         when(!SourceNamespaceToken.isValid(sourceNamespace))(
           error(
             s"$path.sourceNamespace",
             ValidationCode.InvalidValue,
             s"not a lowercase namespace token: $sourceNamespace"
           )
         )) ++
      nonEmpty(s"$path.sourceKey", sourceKey) ++
      when(StableId.isWellFormed(id) && (sourceKey ne null))(
        recomputedId(s"$path.$idField", id, EntityKeyId.of(namespace, sourceNamespace, sourceKey))
      )
}
