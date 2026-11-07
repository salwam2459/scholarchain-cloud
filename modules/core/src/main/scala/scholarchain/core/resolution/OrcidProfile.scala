package scholarchain.core
package resolution

import upickle.default.{macroRW, ReadWriter}

/**
 * One ORCID employment as the source lists it, linked to an [[Institution]] record when the
 * organization was identified (`institutionId`, an `institution:v1:` ID).
 *
 * The years are source data, kept as given: they are optional, and an end year before the start
 * year is not corrected or rejected here (it is a data-quality signal for entity resolution).
 * `organizationName` is non-empty. `rorId`, when present, is the ROR ID with the resolver prefix
 * removed, as the source normalizer wrote it.
 */
final case class OrcidEmployment(
    institutionId: Option[String],
    organizationName: String,
    rorId: Option[String],
    startYear: Option[Int],
    endYear: Option[Int]
)

object OrcidEmployment {
  implicit val rw: ReadWriter[OrcidEmployment] = macroRW

  implicit val validator: Validator[OrcidEmployment] = Validator.instance[OrcidEmployment] {
    (e, path) =>
      import Checks._
      optionalStableId(s"$path.institutionId", e.institutionId, Vector(IdNamespace.Institution)) ++
        nonEmpty(s"$path.organizationName", e.organizationName) ++
        present(s"$path.rorId", e.rorId) ++
        present(s"$path.startYear", e.startYear) ++
        present(s"$path.endYear", e.endYear)
  }
}

/**
 * One minimized ORCID record (schema `orcid-profile-v1`, written by Hadoop J02 and read by entity
 * resolution as authoritative researcher evidence).
 *
 * Wire shape: identical to the Phase 4 Hadoop stand-in (same field names, order, and JSON types).
 *
 * Rules checked by the validator:
 *
 *   - `orcid` is a normalized, valid ORCID iD (hyphenated, uppercase `X`, MOD 11-2 check).
 *   - `researcherId` equals [[ResearcherId.orcid]](orcid).
 *   - `givenNames`, `familyName`, `creditName`, `lastModified`, and `retrievedAtUtc` are non-empty
 *     when present. `lastModified` and `retrievedAtUtc` are source text, not parsed instants.
 *   - `normalizedName` is present; it may be empty when the record has no name. It is the name key
 *     of [[scholarchain.core.normalization.TextNormalization.normalizeName]] applied by the
 *     producer.
 *   - `employments` are valid [[OrcidEmployment]]s.
 *   - `workDois` are normalized DOIs ([[Doi.isNormalized]]) in strictly ascending order.
 *   - `workCount` (the number of works the profile lists, with or without a DOI) is at least 0.
 *   - provenance is mandatory and its `sourceDataset` is `ORCID`.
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
  implicit val rw: ReadWriter[OrcidProfile] = macroRW

  implicit val validator: Validator[OrcidProfile] = Validator.instance[OrcidProfile] { (p, path) =>
    import Checks._
    val orcidErrors: Errors =
      nonEmpty(s"$path.orcid", p.orcid) match {
        case e if e.nonEmpty => e
        case _ =>
          when(!Orcid.isValid(p.orcid))(
            error(
              s"$path.orcid",
              ValidationCode.MalformedId,
              s"not a normalized ORCID iD: ${p.orcid}"
            )
          )
      }
    schemaVersion(s"$path.schemaVersion", p.schemaVersion, SchemaVersions.OrcidProfile) ++
      orcidErrors ++
      stableId(s"$path.researcherId", p.researcherId, Vector(IdNamespace.Researcher)) ++
      when(orcidErrors.isEmpty && StableId.isWellFormed(p.researcherId))(
        recomputedId(s"$path.researcherId", p.researcherId, ResearcherId.orcid(p.orcid))
      ) ++
      optionalNonEmpty(s"$path.givenNames", p.givenNames) ++
      optionalNonEmpty(s"$path.familyName", p.familyName) ++
      optionalNonEmpty(s"$path.creditName", p.creditName) ++
      present(s"$path.normalizedName", p.normalizedName) ++
      each(s"$path.employments", p.employments)((e, at) => nested(at, e)) ++
      each(s"$path.workDois", p.workDois)((d, at) =>
        if (d eq null) error(at, ValidationCode.MissingField, "DOI is missing or null")
        else
          when(!Doi.isNormalized(d))(
            error(at, ValidationCode.InvalidValue, s"not a normalized DOI: $d")
          )
      ) ++
      strictlyAscending(s"$path.workDois", p.workDois) ++
      atLeast(s"$path.workCount", p.workCount.toLong, 0L) ++
      optionalNonEmpty(s"$path.lastModified", p.lastModified) ++
      optionalNonEmpty(s"$path.retrievedAtUtc", p.retrievedAtUtc) ++
      provenance(s"$path.provenance", p.provenance) ++
      when(
        (p.provenance ne null) && (p.provenance.sourceDataset ne null) &&
          p.provenance.sourceDataset != SourceType.Orcid
      )(
        error(
          s"$path.provenance.sourceDataset",
          ValidationCode.InvalidValue,
          "an ORCID profile comes from the ORCID dataset"
        )
      )
  }
}
