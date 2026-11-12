package scholarchain.rag.render

import java.nio.charset.StandardCharsets

import scholarchain.core.{SourceType, TimeWindow}
import scholarchain.rag.RenderingSettings
import scholarchain.storage.ports.{FilterAttributes, MetadataValue}
import scholarchain.storage.ports.VectorMetadataKeys

/** The filter-attribute list an ID goes into. */
sealed abstract class FilterList(val key: String)

object FilterList {
  case object Researchers extends FilterList(VectorMetadataKeys.ResearcherIds)
  case object Communities extends FilterList(VectorMetadataKeys.CommunityIds)
  case object Topics extends FilterList(VectorMetadataKeys.TopicIds)
  case object Institutions extends FilterList(VectorMetadataKeys.InstitutionIds)
  val values: Vector[FilterList] = Vector(Researchers, Communities, Topics, Institutions)
}

/** One candidate filter ID, in the priority order of its template. */
final case class FilterId(list: FilterList, id: String)

/**
 * Which filter IDs a document keeps (rule `filter-ids-v1`).
 *
 * Filter attributes are a retrieval aid, not facts: every ID they could hold is also in the
 * document's store facts, with evidence. They are bounded so that the vector's filterable metadata
 * always fits storage's budget, and the choice is a pure function of the row and the settings.
 *
 * Each template lists its candidate IDs in priority order. The first one is the anchor:
 *
 * | document type      | candidates, in order                                                  |
 * |:-------------------|:----------------------------------------------------------------------|
 * | RESEARCHER_PROFILE | the subject researcher (anchor), its community                        |
 * | COMMUNITY          | the subject community (anchor), the representative, members by index  |
 * | COLLABORATION_PATH | source researcher (anchor), target researcher, hop researchers by hop |
 * | WORK               | authors by author position (`author[i]`, anchor `author[0]`)          |
 * | INSTITUTION        | the subject institution (anchor)                                      |
 *
 * Selection:
 *
 *   1. Malformed and repeated IDs are skipped (the first occurrence counts).
 *   2. At most `rendering.max-filter-ids` IDs per list, in candidate order.
 *   3. At most `rendering.max-filter-ids-total` IDs in all lists together, in candidate order.
 *   4. Byte guard: while the filterable metadata (storage's `vector-metadata-v1` estimate: docType,
 *      subjectId, windowStart, windowEnd, sources, and the non-empty lists) is above
 *      `rendering.max-filterable-bytes`, the last kept ID is dropped, never the anchor. A document
 *      whose anchor alone does not fit is refused.
 *
 * So the subject, the endpoints of a path, and the first authors of a work are always filterable;
 * the IDs dropped are the lowest in the template's order (later members, later hops, later
 * authors). The kept lists keep candidate order.
 */
object FilterIds {
  val Version = "filter-ids-v1"

  /**
   * The longest ID shape a template puts into a filter list or uses as a subject: a community ID,
   * `community:<YYYY-YYYY>:researcher-identity:v1:<64 hex>` (107 bytes). Researcher-identity IDs
   * are 87 bytes, institution IDs 79, path-query IDs at most 40 on run 9f597a61.
   */
  val LongestIdBytes = 107

  /** The longest document type token rag renders. */
  private val LongestDocumentType = DocumentTypes.indexOf.keys.map(utf8).max

  def select(
      documentType: String,
      subjectId: String,
      window: TimeWindow,
      candidates: Vector[FilterId],
      sources: Vector[String],
      r: RenderingSettings
  ): Either[String, FilterAttributes] = {
    val distinct = candidates
      .filter(c => c.id != null && c.id.nonEmpty)
      .foldLeft(Vector.empty[FilterId])((acc, c) => if (acc.contains(c)) acc else acc :+ c)
    val perList = distinct
      .foldLeft((Vector.empty[FilterId], Map.empty[FilterList, Int])) { case ((kept, n), c) =>
        val used = n.getOrElse(c.list, 0)
        if (used < r.maxFilterIds) (kept :+ c, n.updated(c.list, used + 1)) else (kept, n)
      }
      ._1
    val capped = perList.take(r.maxFilterIdsTotal)

    @annotation.tailrec
    def fit(kept: Vector[FilterId]): Either[String, Vector[FilterId]] = {
      val bytes = filterableBytes(documentType, subjectId, window, attributesOf(kept, sources))
      if (bytes <= r.maxFilterableBytes) Right(kept)
      else if (kept.size <= 1)
        Left(
          s"the $documentType filterable metadata is $bytes bytes with only its anchor filter ID, above rendering.max-filterable-bytes ${r.maxFilterableBytes}"
        )
      else fit(kept.init)
    }
    fit(capped).map(attributesOf(_, sources))
  }

  def attributesOf(kept: Vector[FilterId], sources: Vector[String]): FilterAttributes = {
    def ids(l: FilterList) = kept.collect { case FilterId(`l`, id) => id }
    FilterAttributes(
      ids(FilterList.Researchers),
      ids(FilterList.Communities),
      ids(FilterList.Topics),
      ids(FilterList.Institutions),
      sources
    )
  }

  /**
   * The filterable metadata bytes of a vector with these attributes, by storage's own
   * `vector-metadata-v1` estimate (key bytes plus value bytes, 8 per number; empty optional lists
   * are omitted).
   */
  def filterableBytes(
      documentType: String,
      subjectId: String,
      window: TimeWindow,
      a: FilterAttributes
  ): Int = {
    def list(k: String, vs: Vector[String]) =
      if (vs.isEmpty) Map.empty[String, MetadataValue] else Map(k -> MetadataValue.StrList(vs))
    val m = Map[String, MetadataValue](
      VectorMetadataKeys.DocType -> MetadataValue.Str(documentType),
      VectorMetadataKeys.SubjectId -> MetadataValue.Str(subjectId),
      VectorMetadataKeys.WindowStart -> MetadataValue.Num(window.startYear.toLong),
      VectorMetadataKeys.WindowEnd -> MetadataValue.Num(window.endYear.toLong),
      VectorMetadataKeys.Sources -> MetadataValue.StrList(a.sources)
    ) ++ list(VectorMetadataKeys.ResearcherIds, a.researcherIds) ++
      list(VectorMetadataKeys.CommunityIds, a.communityIds) ++
      list(VectorMetadataKeys.TopicIds, a.topicIds) ++
      list(VectorMetadataKeys.InstitutionIds, a.institutionIds)
    VectorMetadataKeys.sizes(m, Set.empty)._2
  }

  /**
   * The most filterable bytes `totalIds` filter IDs can need when every ID and the subject have the
   * longest shape ([[LongestIdBytes]]), the document type is the longest, every source is listed,
   * and all four list keys are present.
   */
  def worstCaseBytes(totalIds: Int): Int = {
    val fixed =
      Vector(
        VectorMetadataKeys.DocType,
        VectorMetadataKeys.SubjectId,
        VectorMetadataKeys.WindowStart,
        VectorMetadataKeys.WindowEnd,
        VectorMetadataKeys.Sources
      ).map(utf8).sum + LongestDocumentType + LongestIdBytes + 8 + 8 +
        SourceType.values.map(s => utf8(s.wire)).sum
    fixed + FilterList.values.map(l => utf8(l.key)).sum + math.max(0, totalIds) * LongestIdBytes
  }

  private def utf8(s: String): Int = s.getBytes(StandardCharsets.UTF_8).length
}
