package scholarchain.hadoop.sources

import scholarchain.core.*
import scholarchain.core.normalization.TextNormalization

/**
 * Turns the hadoop-local [[MentionAffiliation]] entries of one J02 [[SourceWorkExtras]] record into
 * core `author-affiliation-v1` records ([[AuthorAffiliation]]). Pure: no Hadoop runtime. J09 calls
 * it for every accepted `source-extras` line. Contract:
 * `modules/hadoop/docs/J09-graph-candidate-export.md`, table `author-affiliations`.
 *
 * Lists always go through [[AuthorAffiliation.canonicalInstitutionIds]] and
 * [[AuthorAffiliation.canonicalRawAffiliations]], so every producer bounds the same way. Every
 * built record is checked with the core validator; a record that fails is returned in `invalid`,
 * never in `records`.
 */
object AffiliationExport {

  /**
   * The outcome for one extras record.
   *
   * @param records
   *   valid records, in mention-ID order
   * @param invalid
   *   records that failed core validation, with the validation messages, in mention-ID order
   * @param unusable
   *   when the extras record itself cannot yield records (for example an unknown source token): the
   *   reasons. `records` and `invalid` are then empty.
   * @param withoutAffiliation
   *   mention entries whose canonical lists are both empty (no record written)
   * @param institutionIdsTruncated
   *   distinct well-formed institution IDs dropped by the [[AuthorAffiliation.MaxInstitutionIds]]
   *   bound
   * @param rawAffiliationsTruncated
   *   distinct canonical raw affiliations dropped by the [[AuthorAffiliation.MaxRawAffiliations]]
   *   bound
   * @param rawAffiliationsShortened
   *   raw affiliation strings cut to [[AuthorAffiliation.MaxRawAffiliationLength]] code points
   */
  final case class Derivation(
      records: Vector[AuthorAffiliation],
      invalid: Vector[(AuthorAffiliation, Vector[String])],
      unusable: Vector[String],
      withoutAffiliation: Long,
      institutionIdsTruncated: Long,
      rawAffiliationsTruncated: Long,
      rawAffiliationsShortened: Long
  )

  private val empty = Derivation(Vector.empty, Vector.empty, Vector.empty, 0L, 0L, 0L, 0L)

  /** Distinct entries that survive canonicalization on their own, before the list bound. */
  private def beforeBound(xs: Vector[String], one: Vector[String] => Vector[String]): Long =
    if (xs eq null) 0L else xs.flatMap(x => one(Vector(x))).distinct.size.toLong

  private def overLength(raw: Vector[String]): Long =
    if (raw eq null) 0L
    else
      raw.count { s =>
        (s ne null) && {
          val c = TextNormalization.clean(s)
          c.codePointCount(0, c.length) > AuthorAffiliation.MaxRawAffiliationLength
        }
      }.toLong

  /**
   * @param runId
   *   the run that produces the records (provenance `runId`)
   * @param producer
   *   the producing stage (provenance `producer`)
   */
  def derive(e: SourceWorkExtras, runId: String, producer: String): Derivation =
    SourceType.fromWire(e.source) match {
      case None =>
        empty.copy(unusable = Vector(s"source '${e.source}' is not a SourceType wire token"))
      case Some(_) if e.provenance eq null =>
        empty.copy(unusable = Vector("source-extras record has no provenance"))
      case Some(source) =>
        val entries = Option(e.affiliations).getOrElse(Vector.empty).filter(_ ne null)
        val built = entries.map { a =>
          val ids = AuthorAffiliation.canonicalInstitutionIds(a.institutionIds)
          val raw = AuthorAffiliation.canonicalRawAffiliations(a.rawAffiliations)
          val idsDropped =
            beforeBound(a.institutionIds, AuthorAffiliation.canonicalInstitutionIds) - ids.size
          val rawDropped =
            beforeBound(a.rawAffiliations, AuthorAffiliation.canonicalRawAffiliations) - raw.size
          val record =
            if (ids.isEmpty && raw.isEmpty) None
            else
              Some(
                AuthorAffiliation(
                  SchemaVersions.AuthorAffiliation.current,
                  a.mentionId,
                  e.workId,
                  source,
                  e.sourceRecordId,
                  a.position,
                  ids,
                  raw,
                  Provenance(
                    SchemaVersions.Provenance.current,
                    source,
                    e.sourceRecordId,
                    e.provenance.snapshot,
                    runId,
                    producer,
                    e.provenance.policyVersion,
                    Vector(e.workId)
                  )
                )
              )
          (record, idsDropped, rawDropped, overLength(a.rawAffiliations))
        }
        val checked = built.flatMap(_._1).sortBy(_.mentionId).map { r =>
          r -> AuthorAffiliation.validator
            .errors(r)
            .map(x => s"${x.path} ${x.code.wire}: ${x.message}")
        }
        Derivation(
          checked.collect { case (r, errs) if errs.isEmpty => r },
          checked.filter(_._2.nonEmpty),
          Vector.empty,
          built.count(_._1.isEmpty).toLong,
          built.map(_._2).sum,
          built.map(_._3).sum,
          built.map(_._4).sum
        )
    }
}
