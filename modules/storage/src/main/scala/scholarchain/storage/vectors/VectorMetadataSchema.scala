package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets

import scholarchain.core.{IdNamespace, RunId, Sha256, SourceType, StableId, TimeWindow}
import scholarchain.storage.config.S3VectorsSettings
import scholarchain.storage.ports.MetadataValue

/**
 * The typed metadata of one vector (schema `vector-metadata-v1`). Long text is never metadata: the
 * text lives in the ordinary S3 semantic-context zone and the metadata carries only its key and
 * content hash.
 */
final case class VectorMetadata(
    documentType: String,
    subjectId: String,
    window: TimeWindow,
    researcherIds: Vector[String],
    communityIds: Vector[String],
    topicIds: Vector[String],
    institutionIds: Vector[String],
    sources: Vector[String],
    textKey: String,
    textSha256: String,
    modelVersion: String,
    runId: String,
    snapshot: String,
    sourceKey: String,
    sourceVersion: String,
    chunkId: Option[String]
)

/**
 * Metadata schema `vector-metadata-v1`, identical for the five indexes.
 *
 * Filterable keys (compact, used by [[VectorFilters]]):
 *
 * | key            | type        | required | content                                       |
 * |:---------------|:------------|:---------|:----------------------------------------------|
 * | docType        | string      | yes      | document type, one of the index's types       |
 * | subjectId      | string      | yes      | researcher, community, path query, or work ID |
 * | windowStart    | number      | yes      | first year of the summary window              |
 * | windowEnd      | number      | yes      | last year of the summary window               |
 * | sources        | string list | yes      | SourceType tokens of the underlying records   |
 * | researcherIds  | string list | no       | researcher IDs (`researcher` namespaces)      |
 * | communityIds   | string list | no       | community IDs                                 |
 * | topicIds       | string list | no       | `topic:v1:` IDs                               |
 * | institutionIds | string list | no       | `institution:v1:` IDs                         |
 *
 * Non-filterable keys (declared `nonFilterableMetadataKeys` at index creation):
 *
 * | key           | type   | required | content                                            |
 * |:--------------|:-------|:---------|:---------------------------------------------------|
 * | schema        | string | yes      | `vector-metadata-v1`                               |
 * | textKey       | string | yes      | S3 key of the text object (semantic-context zone)  |
 * | textSha256    | string | yes      | `sha256:<hex>` of the text object                  |
 * | modelVersion  | string | yes      | embedding model version                            |
 * | runId         | string | yes      | `run:v1:` ID of the producing run                  |
 * | snapshot      | string | yes      | dataset snapshot label                             |
 * | sourceKey     | string | yes      | export `vectorKeyColumn` value (source record ID)  |
 * | sourceVersion | string | yes      | source schema version (for example summaryVersion) |
 * | chunkId       | string | no       | `chunk:v1:` ID for chunked documents               |
 *
 * Optional lists are omitted when empty. Every string (and list element) is non-empty, has no
 * control character, and is at most `max-value-bytes` UTF-8 bytes; every list has at most
 * `max-list-values` distinct elements. Unknown keys are refused. Size estimate (budgets
 * `max-metadata-bytes` and `max-filterable-metadata-bytes`): key UTF-8 bytes plus value UTF-8
 * bytes, 8 per number, 1 per boolean, the sum of the elements for a list. Over budget is refused,
 * never truncated.
 */
object VectorMetadataSchema {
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

  def encode(m: VectorMetadata): Map[String, MetadataValue] = {
    def list(k: String, vs: Vector[String]) =
      if (vs.isEmpty) Map.empty[String, MetadataValue] else Map(k -> MetadataValue.StrList(vs))
    Map[String, MetadataValue](
      DocType -> MetadataValue.Str(m.documentType),
      SubjectId -> MetadataValue.Str(m.subjectId),
      WindowStart -> MetadataValue.Num(m.window.startYear.toLong),
      WindowEnd -> MetadataValue.Num(m.window.endYear.toLong),
      Sources -> MetadataValue.StrList(m.sources),
      Schema -> MetadataValue.Str(Version),
      TextKey -> MetadataValue.Str(m.textKey),
      TextSha256 -> MetadataValue.Str(m.textSha256),
      ModelVersion -> MetadataValue.Str(m.modelVersion),
      RunIdKey -> MetadataValue.Str(m.runId),
      Snapshot -> MetadataValue.Str(m.snapshot),
      SourceKey -> MetadataValue.Str(m.sourceKey),
      SourceVersion -> MetadataValue.Str(m.sourceVersion)
    ) ++ list(ResearcherIds, m.researcherIds) ++ list(CommunityIds, m.communityIds) ++
      list(TopicIds, m.topicIds) ++ list(InstitutionIds, m.institutionIds) ++
      m.chunkId.map(c => ChunkId -> (MetadataValue.Str(c): MetadataValue))
  }

  /** Reads and validates stored or returned metadata. Every problem is listed. */
  def decode(
      metadata: Map[String, MetadataValue],
      limits: S3VectorsSettings
  ): Either[Vector[String], VectorMetadata] = {
    val errors = Vector.newBuilder[String]
    metadata.keySet.diff(AllKeys).toVector.sorted.foreach(k => errors += s"$k: unknown key")

    def text(k: String, v: String): Option[String] =
      if (v == null || v.trim.isEmpty) { errors += s"$k: empty"; None }
      else if (v.exists(Character.isISOControl(_))) {
        errors += s"$k: contains a control character"; None
      } else if (bytes(v) > limits.maxValueBytes) {
        errors += s"$k: ${bytes(v)} bytes, above max-value-bytes ${limits.maxValueBytes}"; None
      } else Some(v)
    def str(k: String, required: Boolean): Option[String] = metadata.get(k) match {
      case None                       => if (required) errors += s"$k: missing"; None
      case Some(MetadataValue.Str(v)) => text(k, v)
      case Some(other) => errors += s"$k: expected a string, got ${kind(other)}"; None
    }
    def num(k: String): Option[Long] = metadata.get(k) match {
      case None                       => errors += s"$k: missing"; None
      case Some(MetadataValue.Num(n)) => Some(n)
      case Some(other) => errors += s"$k: expected a number, got ${kind(other)}"; None
    }
    def list(k: String, required: Boolean)(valid: String => Boolean): Vector[String] =
      metadata.get(k) match {
        case None => if (required) errors += s"$k: missing"; Vector.empty
        case Some(MetadataValue.StrList(vs)) =>
          if (vs.isEmpty) errors += s"$k: empty list"
          if (vs.size > limits.maxListValues)
            errors += s"$k: ${vs.size} values, above max-list-values ${limits.maxListValues}"
          if (vs.distinct.size != vs.size) errors += s"$k: values not distinct"
          vs.foreach { v =>
            text(k, v).foreach(t => if (!valid(t)) errors += s"$k: malformed value '$t'")
          }
          vs
        case Some(other) =>
          errors += s"$k: expected a string list, got ${kind(other)}"; Vector.empty
      }

    val docType = str(DocType, required = true)
    docType.foreach(t =>
      if (!S3VectorsSettings.DocumentType.matches(t)) errors += s"$DocType: malformed '$t'"
    )
    val subject = str(SubjectId, required = true)
    val start = num(WindowStart)
    val end = num(WindowEnd)
    val window = for { s <- start; e <- end } yield (s, e)
    window.foreach { case (s, e) =>
      if (!s.isValidInt || !e.isValidInt || s > e)
        errors += s"$WindowStart..$WindowEnd: not a window: $s..$e"
    }
    val sources = list(Sources, required = true)(s => SourceType.fromWire(s).isDefined)
    val researchers = list(ResearcherIds, required = false)(id =>
      StableId.isWellFormed(id, IdNamespace.researcherNamespaces)
    )
    val communities = list(CommunityIds, required = false)(_ => true)
    val topics =
      list(TopicIds, required = false)(StableId.isWellFormed(_, Vector(IdNamespace.Topic)))
    val institutions = list(InstitutionIds, required = false)(
      StableId.isWellFormed(_, Vector(IdNamespace.Institution))
    )
    str(Schema, required = true).foreach(v =>
      if (v != Version) errors += s"$Schema: unsupported '$v'"
    )
    val textKey = str(TextKey, required = true)
    val sha = str(TextSha256, required = true)
    sha.foreach(h => if (!Sha256.isContentHash(h)) errors += s"$TextSha256: not a content hash")
    val model = str(ModelVersion, required = true)
    val run = str(RunIdKey, required = true)
    run.foreach(r => if (!RunId.isWellFormed(r)) errors += s"$RunIdKey: not a run ID")
    val snapshot = str(Snapshot, required = true)
    val sourceKey = str(SourceKey, required = true)
    val sourceVersion = str(SourceVersion, required = true)
    val chunk = str(ChunkId, required = false)
    chunk.foreach(c =>
      if (!StableId.isWellFormed(c, Vector(IdNamespace.Chunk)))
        errors += s"$ChunkId: not a chunk ID"
    )
    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else
      Right(
        VectorMetadata(
          docType.get,
          subject.get,
          TimeWindow(window.get._1.toInt, window.get._2.toInt),
          researchers,
          communities,
          topics,
          institutions,
          sources,
          textKey.get,
          sha.get,
          model.get,
          run.get,
          snapshot.get,
          sourceKey.get,
          sourceVersion.get,
          chunk
        )
      )
  }

  /** The estimated size of a value (see the object documentation). */
  def valueBytes(v: MetadataValue): Int = v match {
    case MetadataValue.Str(s)      => bytes(s)
    case MetadataValue.Num(_)      => 8
    case MetadataValue.Bool(_)     => 1
    case MetadataValue.StrList(vs) => vs.map(bytes).sum
  }

  /** Estimated (total, filterable) metadata bytes; `nonFilterable` is the index's declared set. */
  def sizes(metadata: Map[String, MetadataValue], nonFilterable: Set[String]): (Int, Int) = {
    val each = metadata.toVector.map { case (k, v) => (k, bytes(k) + valueBytes(v)) }
    (each.map(_._2).sum, each.filterNot(e => nonFilterable.contains(e._1)).map(_._2).sum)
  }

  /** The budget problems of a metadata map (empty when it fits every configured bound). */
  def budgetProblems(
      metadata: Map[String, MetadataValue],
      nonFilterable: Set[String],
      limits: S3VectorsSettings
  ): Vector[String] = {
    val (total, filterable) = sizes(metadata, nonFilterable)
    Vector(
      (metadata.size > limits.maxMetadataKeys) ->
        s"${metadata.size} metadata keys, above max-metadata-keys ${limits.maxMetadataKeys}",
      (total > limits.maxMetadataBytes) ->
        s"metadata is $total bytes, above max-metadata-bytes ${limits.maxMetadataBytes}",
      (filterable > limits.maxFilterableMetadataBytes) ->
        s"filterable metadata is $filterable bytes, above max-filterable-metadata-bytes ${limits.maxFilterableMetadataBytes}"
    ).collect { case (true, m) => m }
  }

  private def kind(v: MetadataValue): String = v match {
    case _: MetadataValue.Str     => "string"
    case _: MetadataValue.Num     => "number"
    case _: MetadataValue.Bool    => "boolean"
    case _: MetadataValue.StrList => "string list"
  }

  private def bytes(s: String): Int = s.getBytes(StandardCharsets.UTF_8).length
}
