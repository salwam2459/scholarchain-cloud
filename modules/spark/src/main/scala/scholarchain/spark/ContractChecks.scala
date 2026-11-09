package scholarchain.spark

import org.apache.spark.sql.{DataFrame, Row}
import scholarchain.core._

/**
 * Validates output rows against the core contracts, on the executors (no rows reach the driver;
 * only the count of invalid rows and their first error codes).
 *
 *   - `coauthor-edges` rows as core `CoauthorEdge` (recomputed edge ID, canonical pair, years
 *     inside the window, 1..jointPublicationCount representative works).
 *   - `researchers` rows as core `CanonicalResearcher` (recomputed researcher ID from the ORCID iD
 *     or the identity anchor, normalized external IDs, at most one ORCID).
 *   - `authored` rows as core `AuthorshipRecord`.
 */
object ContractChecks {

  final case class Result(checked: Long, invalid: Long, codes: Map[String, Long])

  def provenance(r: Row): Provenance =
    Provenance(
      r.getAs[String]("schemaVersion"),
      SourceType.fromWire(r.getAs[String]("sourceDataset")).orNull,
      r.getAs[String]("sourceRecordId"),
      r.getAs[String]("snapshot"),
      r.getAs[String]("runId"),
      r.getAs[String]("producer"),
      Option(r.getAs[String]("policyVersion")),
      r.getAs[Seq[String]]("derivedFrom").toVector
    )

  private def window(r: Row): TimeWindow =
    TimeWindow(r.getAs[Int](Windows.Start), r.getAs[Int](Windows.End))

  def edgeErrors(r: Row): Vector[ValidationError] =
    Wire
      .validate(
        CoauthorEdge(
          SchemaVersions.CoauthorEdge.current,
          r.getAs[String]("edgeId"),
          r.getAs[String]("researcherA"),
          r.getAs[String]("researcherB"),
          window(r),
          r.getAs[String]("policyVersion"),
          r.getAs[Long]("jointPublicationCount"),
          r.getAs[Int]("firstCollaborationYear"),
          r.getAs[Int]("lastCollaborationYear"),
          r.getAs[Seq[String]]("representativeWorkIds").toVector,
          provenance(r.getAs[Row]("provenance"))
        )
      )
      .fold(e => e, _ => Vector.empty)

  def researcherErrors(r: Row): Vector[ValidationError] = {
    val orcid = Option(r.getAs[String]("orcid"))
    val kindIsOrcid = r.getAs[String]("idKind") == "ORCID"
    val externalIds = r
      .getAs[Seq[Row]]("externalIds")
      .map(e =>
        ExternalId(
          ExternalIdScheme.fromWire(e.getAs[String]("scheme")).orNull,
          e.getAs[String]("value")
        )
      )
      .toVector
    Wire
      .validate(
        CanonicalResearcher(
          SchemaVersions.CanonicalResearcher.current,
          r.getAs[String]("researcherId"),
          if (kindIsOrcid) orcid.map(o => ExternalId(ExternalIdScheme.Orcid, o)) else None,
          if (kindIsOrcid) None else Option(r.getAs[String]("identityAnchor")),
          r.getAs[String]("identityPolicyVersion"),
          r.getAs[String]("displayName"),
          externalIds,
          r.getAs[Seq[String]]("mentionIds").toVector,
          r.getAs[Double]("confidence"),
          provenance(r.getAs[Row]("provenance"))
        )
      )
      .fold(e => e, _ => Vector.empty)
  }

  def authoredErrors(r: Row): Vector[ValidationError] =
    Wire
      .validate(
        AuthorshipRecord(
          SchemaVersions.AuthorshipRecord.current,
          r.getAs[String]("workId"),
          r.getAs[String]("researcherId"),
          r.getAs[String]("mentionId"),
          r.getAs[Int]("authorPosition"),
          Option(r.getAs[Any]("year")).map(_.asInstanceOf[Int]),
          r.getAs[Double]("matchConfidence"),
          None,
          provenance(r.getAs[Row]("provenance"))
        )
      )
      .fold(e => e, _ => Vector.empty)

  /** Counts rows of `df` that fail `errors`, by error code. */
  def check(df: DataFrame, errors: Row => Vector[ValidationError]): Result = {
    val perPartition = df.rdd
      .mapPartitions { it =>
        var checked = 0L
        val codes = scala.collection.mutable.Map.empty[String, Long]
        var invalid = 0L
        it.foreach { row =>
          checked += 1
          val e = errors(row)
          if (e.nonEmpty) {
            invalid += 1
            e.map(_.code.wire).distinct.foreach(c => codes(c) = codes.getOrElse(c, 0L) + 1)
          }
        }
        Iterator((checked, invalid, codes.toMap))
      }
      .collect()
    Result(
      perPartition.map(_._1).sum,
      perPartition.map(_._2).sum,
      perPartition.flatMap(_._3.toSeq).groupBy(_._1).map { case (k, v) => k -> v.map(_._2).sum }
    )
  }
}
