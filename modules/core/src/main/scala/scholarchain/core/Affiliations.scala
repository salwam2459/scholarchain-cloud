package scholarchain.core

import scholarchain.core.normalization.TextNormalization
import upickle.default.{macroRW, ReadWriter}

/**
 * The affiliations one source lists for one author slot on one source work (schema
 * `author-affiliation-v1`, Phase 9). It is the cross-stage form of what Hadoop J02 kept only in its
 * local `source-work-extras-v1` side records, so Spark and the runtime can read affiliations
 * through [[Wire.decode]] and use them as disambiguation context for an [[AuthorMention]].
 *
 * The record is source data about a mention, not about a researcher: it never asserts identity and
 * it is joined to a researcher only through the mention's resolved authorship.
 *
 * Fields:
 *
 *   - `mentionId`, `workId`, `source`, `sourceRecordId`, `position`: the same values as the
 *     [[AuthorMention]] they describe. `mentionId` must equal [[MentionId.of]](source,
 *     sourceRecordId, position), so the link to the mention is auditable without a lookup.
 *   - `institutionIds`: `institution:v1:` IDs of [[Institution]] records the source identified
 *     (OpenAlex fills these; Crossref and DBLP have none). Strictly ascending (so distinct), at
 *     most [[AuthorAffiliation.MaxInstitutionIds]].
 *   - `rawAffiliations`: the affiliation strings exactly as the source wrote them, after
 *     [[TextNormalization.clean]]. Kept because for Crossref they are the only affiliation signal.
 *     They are untrusted text: data, never instructions. Each is non-empty, already in cleaned
 *     form, at most [[AuthorAffiliation.MaxRawAffiliationLength]] code points; the list is strictly
 *     ascending (so distinct) and has at most [[AuthorAffiliation.MaxRawAffiliations]] entries.
 *   - At least one of `institutionIds` and `rawAffiliations` is non-empty: a producer writes no
 *     record for a mention with no affiliation.
 *   - `provenance` is mandatory and its `sourceDataset` equals `source`. `source` is never
 *     `SCHOLARCHAIN`, because an affiliation is source data.
 *
 * The bounds are part of the wire contract (changing one is a schema version change), not tuning
 * parameters. [[AuthorAffiliation.canonicalInstitutionIds]] and
 * [[AuthorAffiliation.canonicalRawAffiliations]] turn source lists into the valid form
 * deterministically, so every producer bounds the same way.
 */
final case class AuthorAffiliation(
    schemaVersion: String,
    mentionId: String,
    workId: String,
    source: SourceType,
    sourceRecordId: String,
    position: Int,
    institutionIds: Vector[String],
    rawAffiliations: Vector[String],
    provenance: Provenance
)

object AuthorAffiliation {
  implicit val rw: ReadWriter[AuthorAffiliation] = macroRW

  /** The most institution IDs one record may carry. */
  val MaxInstitutionIds: Int = 32

  /** The most raw affiliation strings one record may carry. */
  val MaxRawAffiliations: Int = 8

  /** The longest raw affiliation string, in Unicode code points. */
  val MaxRawAffiliationLength: Int = 512

  /** Whether `s` is a raw affiliation in canonical form: cleaned, non-empty, and within bound. */
  def isCanonicalRawAffiliation(s: String): Boolean =
    (s ne null) && s.nonEmpty && TextNormalization.clean(s) == s &&
      s.codePointCount(0, s.length) <= MaxRawAffiliationLength

  /**
   * Source institution IDs in valid form: well-formed `institution:v1:` IDs only, distinct,
   * ascending, and the first [[MaxInstitutionIds]] of that order. Nulls and malformed IDs are
   * dropped.
   */
  def canonicalInstitutionIds(ids: Vector[String]): Vector[String] =
    if (ids eq null) Vector.empty
    else
      ids
        .filter(i => (i ne null) && StableId.isWellFormed(i, Vector(IdNamespace.Institution)))
        .distinct
        .sorted
        .take(MaxInstitutionIds)

  /**
   * Source affiliation strings in valid form: each cleaned, cut to [[MaxRawAffiliationLength]] code
   * points (never inside a surrogate pair) and cleaned again; empty results dropped; then distinct,
   * ascending, and the first [[MaxRawAffiliations]] of that order.
   */
  def canonicalRawAffiliations(raw: Vector[String]): Vector[String] =
    if (raw eq null) Vector.empty
    else
      raw
        .filter(_ ne null)
        .map(s => TextNormalization.clean(truncateCodePoints(TextNormalization.clean(s))))
        .filter(isCanonicalRawAffiliation)
        .distinct
        .sorted
        .take(MaxRawAffiliations)

  private def truncateCodePoints(s: String): String =
    if (s.codePointCount(0, s.length) <= MaxRawAffiliationLength) s
    else s.substring(0, s.offsetByCodePoints(0, MaxRawAffiliationLength))

  implicit val validator: Validator[AuthorAffiliation] = Validator.instance[AuthorAffiliation] {
    (a, path) =>
      import Checks._
      def maxSize(at: String, items: Vector[String], max: Int): Errors =
        when((items ne null) && items.size > max)(
          error(at, ValidationCode.InvalidValue, s"${items.size} entries exceed the maximum $max")
        )
      schemaVersion(s"$path.schemaVersion", a.schemaVersion, SchemaVersions.AuthorAffiliation) ++
        stableId(s"$path.mentionId", a.mentionId, Vector(IdNamespace.Mention)) ++
        stableId(s"$path.workId", a.workId, Vector(IdNamespace.Work)) ++
        present(s"$path.source", a.source) ++
        when(a.source == SourceType.ScholarChain)(
          error(s"$path.source", ValidationCode.InvalidValue, "an affiliation is source data")
        ) ++
        nonEmpty(s"$path.sourceRecordId", a.sourceRecordId) ++
        atLeast(s"$path.position", a.position.toLong, 1L) ++
        when(
          StableId.isWellFormed(a.mentionId) && (a.source ne null) && (a.sourceRecordId ne null)
        )(
          recomputedId(
            s"$path.mentionId",
            a.mentionId,
            MentionId.of(a.source, a.sourceRecordId, a.position)
          )
        ) ++
        each(s"$path.institutionIds", a.institutionIds)((i, at) =>
          stableId(at, i, Vector(IdNamespace.Institution))
        ) ++
        strictlyAscending(s"$path.institutionIds", a.institutionIds) ++
        maxSize(s"$path.institutionIds", a.institutionIds, MaxInstitutionIds) ++
        each(s"$path.rawAffiliations", a.rawAffiliations)((s, at) =>
          nonEmpty(at, s) match {
            case e if e.nonEmpty => e
            case _ =>
              when(!isCanonicalRawAffiliation(s))(
                error(
                  at,
                  ValidationCode.InvalidValue,
                  "raw affiliation must be in cleaned form and at most " +
                    s"$MaxRawAffiliationLength code points"
                )
              )
          }
        ) ++
        strictlyAscending(s"$path.rawAffiliations", a.rawAffiliations) ++
        maxSize(s"$path.rawAffiliations", a.rawAffiliations, MaxRawAffiliations) ++
        when(
          (a.institutionIds ne null) && (a.rawAffiliations ne null) &&
            a.institutionIds.isEmpty && a.rawAffiliations.isEmpty
        )(
          error(
            path,
            ValidationCode.MissingField,
            "an affiliation record needs at least one institution ID or raw affiliation"
          )
        ) ++
        provenance(s"$path.provenance", a.provenance) ++
        when(
          (a.provenance ne null) && (a.provenance.sourceDataset ne null) && (a.source ne null) &&
            a.provenance.sourceDataset != a.source
        )(
          error(
            s"$path.provenance.sourceDataset",
            ValidationCode.InvalidValue,
            "provenance sourceDataset must equal source"
          )
        )
  }
}
