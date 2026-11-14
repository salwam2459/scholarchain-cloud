package scholarchain.storage.vectors

import scholarchain.storage.config.{S3VectorsSettings, VectorIndexSettings}
import scholarchain.storage.ports._

/** Checks shared by writes and queries. */
object VectorChecks {

  /** None when `v` fits the index: right dimension, finite components, a direction for cosine. */
  def problem(v: Vector[Float], spec: VectorIndexSpec): Option[(RejectReason, String)] =
    if (v == null) Some((RejectReason.InvalidVector, "no vector"))
    else if (v.size != spec.dimension)
      Some(
        (
          RejectReason.DimensionMismatch,
          s"${v.size} components, index ${spec.name} has dimension ${spec.dimension}"
        )
      )
    else
      v.indexWhere(f => f.isNaN || f.isInfinite) match {
        case i if i >= 0 => Some((RejectReason.InvalidVector, s"component $i is ${v(i)}"))
        case _ if spec.distanceMetric == DistanceMetric.Cosine && v.forall(_ == 0f) =>
          Some((RejectReason.InvalidVector, "a zero vector has no cosine distance"))
        case _ => None
      }

  /**
   * Compares an index's live definition with its configured one; None when they agree, else a
   * description of the difference (or of the missing index).
   */
  def indexProblem(configured: VectorIndexSpec, live: Option[VectorIndexSpec]): Option[String] =
    live match {
      case None => Some(s"index ${configured.name} does not exist (it is provisioned by Terraform)")
      case Some(l) if l != configured =>
        Some(s"index ${configured.name} is $l, configuration says $configured")
      case Some(_) => None
    }

  /** Every configured index that is missing or differs from its configuration. */
  def verifyIndexes(
      catalog: VectorIndexCatalog,
      settings: S3VectorsSettings
  ): Vector[String] =
    settings.indexes.flatMap { i =>
      catalog.describe(i.spec.name) match {
        case Left(e)     => Some(s"index ${i.spec.name}: ${e.describe}")
        case Right(live) => indexProblem(i.spec, live)
      }
    }
}

/**
 * The bounded [[VectorQueryPort]]: validates the logical index, the query vector (dimension,
 * finite, non-zero for cosine), topK (1 to `max-top-k`), and the filter (rendered only by
 * [[VectorFilters]]), runs one search, and decodes every result's metadata against
 * [[VectorMetadataSchema]]. A result list longer than topK, one that names the same vector key
 * twice (one stored vector must never become two context items), or a result whose metadata fails
 * the schema or names a document type the index does not hold, is refused as a whole.
 *
 * @param textBucket
 *   the ordinary S3 bucket of the semantic-context zone (the curated bucket); results resolve their
 *   text key against it
 */
final class BoundedVectorQuery(
    executor: VectorSearchExecutor,
    settings: S3VectorsSettings,
    textBucket: String
) extends VectorQueryPort {

  def query(
      index: String,
      vector: Vector[Float],
      topK: Int,
      filter: Option[MetadataCondition]
  ): Either[VectorQueryError, Vector[VectorHit]] =
    for {
      idx <- settings
        .index(index)
        .toRight(
          VectorQueryError.UnknownIndex(
            s"unknown index '$index'; configured: ${settings.indexes.map(_.logicalName).mkString(", ")}"
          )
        )
      _ <- VectorChecks
        .problem(vector, idx.spec)
        .map(p => VectorQueryError.InvalidQuery(p._2))
        .toLeft(())
      _ <-
        if (topK >= 1 && topK <= settings.maxTopK) Right(())
        else Left(VectorQueryError.InvalidQuery(s"topK $topK is outside [1, ${settings.maxTopK}]"))
      rendered <- filter match {
        case None => Right(None)
        case Some(c) =>
          VectorFilters
            .render(c, settings.maxListValues)
            .map(Some(_))
            .left
            .map(VectorQueryError.InvalidQuery(_))
      }
      raw <- executor
        .search(idx.spec.name, vector, topK, rendered)
        .left
        .map(VectorQueryError.Store(_))
      _ <-
        if (raw.size <= topK) Right(())
        else Left(VectorQueryError.MalformedResult(s"${raw.size} results for topK $topK"))
      _ <- duplicateKeys(raw) match {
        case Vector() => Right(())
        case dups =>
          Left(
            VectorQueryError.MalformedResult(
              s"the result names vector key(s) more than once: ${dups.mkString(", ")}"
            )
          )
      }
      hits <- decode(idx, raw)
    } yield hits

  /** Keys that occur more than once, in first-occurrence order. */
  private def duplicateKeys(raw: Vector[RawVectorHit]): Vector[String] = {
    val keys = raw.map(_.key)
    keys.distinct.filter(k => keys.count(_ == k) > 1)
  }

  private def decode(
      idx: VectorIndexSettings,
      raw: Vector[RawVectorHit]
  ): Either[VectorQueryError, Vector[VectorHit]] =
    raw.foldLeft[Either[VectorQueryError, Vector[VectorHit]]](Right(Vector.empty)) { (acc, h) =>
      acc.flatMap { hits =>
        VectorMetadataSchema.decode(h.metadata, settings) match {
          case Left(errors) =>
            Left(VectorQueryError.MalformedResult(s"${h.key}: ${errors.mkString("; ")}"))
          case Right(m) if !idx.documentTypes.contains(m.documentType) =>
            Left(
              VectorQueryError.MalformedResult(
                s"${h.key}: document type ${m.documentType} does not belong to ${idx.logicalName}"
              )
            )
          case Right(m) =>
            Right(
              hits :+ VectorHit(
                h.key,
                h.distance,
                TextReference(textBucket, m.textKey, m.textSha256),
                m.modelVersion,
                m.documentType,
                m.subjectId,
                h.metadata
              )
            )
        }
      }
    }
}
