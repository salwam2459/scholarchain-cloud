package scholarchain.storage.ports

import java.nio.charset.StandardCharsets

/**
 * The stable, SDK-free names of vector metadata schema `vector-metadata-v1`. This is the single
 * definition: `scholarchain.storage.vectors.VectorMetadataSchema` (the encoder, decoder, and budget
 * checks) delegates every key, key set, the version, and the size estimate to this object.
 * Consumers outside storage (rag, services) use this object, never the schema internals.
 *
 * Filterable keys: [[DocType]], [[SubjectId]], [[WindowStart]] and [[WindowEnd]] (numbers, the
 * summary window), and the string lists [[Sources]], [[ResearcherIds]], [[CommunityIds]],
 * [[TopicIds]], [[InstitutionIds]]. Non-filterable keys: [[Schema]], [[TextKey]], [[TextSha256]],
 * [[ModelVersion]], [[RunIdKey]], [[Snapshot]], [[SourceKey]], [[SourceVersion]], [[ChunkId]]. The
 * full field table is on `VectorMetadataSchema`.
 *
 * Size estimate (the S3 Vectors metadata budgets): key UTF-8 bytes plus value UTF-8 bytes, 8 per
 * number, 1 per boolean, the sum of the elements for a list.
 */
object VectorMetadataKeys {
  val Version = "vector-metadata-v1"

  val DocType = "docType"
  val SubjectId = "subjectId"
  val WindowStart = "windowStart"
  val WindowEnd = "windowEnd"
  val Sources = "sources"
  val ResearcherIds = "researcherIds"
  val CommunityIds = "communityIds"
  val TopicIds = "topicIds"
  val InstitutionIds = "institutionIds"

  val Schema = "schema"
  val TextKey = "textKey"
  val TextSha256 = "textSha256"
  val ModelVersion = "modelVersion"
  val RunIdKey = "runId"
  val Snapshot = "snapshot"
  val SourceKey = "sourceKey"
  val SourceVersion = "sourceVersion"
  val ChunkId = "chunkId"

  val StringKeys: Set[String] = Set(DocType, SubjectId)
  val NumberKeys: Set[String] = Set(WindowStart, WindowEnd)
  val ListKeys: Set[String] = Set(Sources, ResearcherIds, CommunityIds, TopicIds, InstitutionIds)
  val FilterableKeys: Set[String] = StringKeys ++ NumberKeys ++ ListKeys
  val NonFilterableKeys: Set[String] =
    Set(
      Schema,
      TextKey,
      TextSha256,
      ModelVersion,
      RunIdKey,
      Snapshot,
      SourceKey,
      SourceVersion,
      ChunkId
    )
  val AllKeys: Set[String] = FilterableKeys ++ NonFilterableKeys

  /** The estimated size of a value (see the object documentation). */
  def valueBytes(v: MetadataValue): Int = v match {
    case MetadataValue.Str(s)      => utf8Bytes(s)
    case MetadataValue.Num(_)      => 8
    case MetadataValue.Bool(_)     => 1
    case MetadataValue.StrList(vs) => vs.map(utf8Bytes).sum
  }

  /** Estimated (total, filterable) metadata bytes; `nonFilterable` is the index's declared set. */
  def sizes(metadata: Map[String, MetadataValue], nonFilterable: Set[String]): (Int, Int) = {
    val each = metadata.toVector.map { case (k, v) => (k, utf8Bytes(k) + valueBytes(v)) }
    (each.map(_._2).sum, each.filterNot(e => nonFilterable.contains(e._1)).map(_._2).sum)
  }

  /** The UTF-8 byte length of a key or string value, as the size estimate counts it. */
  def utf8Bytes(s: String): Int = s.getBytes(StandardCharsets.UTF_8).length
}
