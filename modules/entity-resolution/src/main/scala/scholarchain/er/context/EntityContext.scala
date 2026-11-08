package scholarchain.er.context

import scholarchain.core.{SourceType, WorkIdNamespace, WorkRecord}
import scholarchain.core.resolution.OrcidProfile
import scholarchain.er.identifiers.{IdScheme, IdSet}
import scholarchain.er.normalization.ErNormalization
import scholarchain.er.normalization.ErNormalization.ParsedName

/** Affiliation evidence of one person: institution IDs and normalized organization names. */
final case class Affiliations(institutionIds: Set[String], organizationKeys: Set[String]) {
  def isEmpty: Boolean = institutionIds.isEmpty && organizationKeys.isEmpty
}

object Affiliations {

  /** Every employment of an ORCID profile (dates are not used in `er-features-v1`). */
  def of(profile: OrcidProfile): Affiliations =
    Affiliations(
      profile.employments.flatMap(_.institutionId).toSet,
      profile.employments
        .map(e => ErNormalization.titleKey(e.organizationName))
        .filter(_.nonEmpty)
        .toSet
    )
}

/**
 * What entity resolution knows about one source work (read-only view of a core WorkRecord). `title`
 * is the source title as given: untrusted text, used only as data in LLM adjudication requests.
 */
final case class WorkView(
    workId: String,
    source: SourceType,
    title: String,
    titleKey: String,
    titleTokens: Set[String],
    year: Option[Int],
    venueId: Option[String],
    doi: Option[String],
    teamSize: Int,
    ids: IdSet
)

/** What entity resolution knows about one author mention (read-only view of an AuthorMention). */
final case class MentionView(
    mentionId: String,
    workId: String,
    source: SourceType,
    position: Int,
    rawName: String,
    name: ParsedName,
    orcid: Option[String],
    ids: IdSet
)

/**
 * Read-only lookup of source records by ID. Built from core contracts only (WorkRecord with its
 * AuthorMentions, OrcidProfile). It never changes a source record; every view keeps the source ID
 * it came from.
 *
 * `citations` maps a work ID to the work IDs it cites. No Phase 4 contract carries references, so
 * the pipeline builds it empty and the citation-neighborhood feature is unavailable.
 */
final case class EntityContext(
    works: Map[String, WorkView],
    mentions: Map[String, MentionView],
    profiles: Map[String, OrcidProfile],
    citations: Map[String, Set[String]]
) {
  def profileOf(m: MentionView): Option[OrcidProfile] = m.orcid.flatMap(profiles.get)

  def affiliationsOf(m: MentionView): Option[Affiliations] =
    profileOf(m).map(Affiliations.of).filterNot(_.isEmpty)
}

object EntityContext {
  val empty: EntityContext = EntityContext(Map.empty, Map.empty, Map.empty, Map.empty)

  /** Work-level exact identifiers of a record (DOI, arXiv ID, OpenAlex work ID). */
  def workIds(w: WorkRecord): IdSet = {
    val base = IdSet.empty.add(IdScheme.Doi, w.doi).add(IdScheme.Arxiv, w.arxivId)
    if (w.workIdNamespace == WorkIdNamespace.OpenAlexWork)
      base.add(IdScheme.OpenAlexWork, Some(w.workIdSource))
    else base
  }

  /**
   * Person-level exact identifiers of a mention: ORCID; the OpenAlex author ID (the
   * `sourcePersonKey` of an OpenAlex mention); the dblp person key (a dblp raw name with a homonym
   * number).
   */
  def mentionIds(
      source: SourceType,
      rawName: String,
      orcid: Option[String],
      personKey: Option[String]
  ): IdSet = {
    val withOrcid = IdSet.empty.add(IdScheme.Orcid, orcid)
    val withOpenAlex =
      if (source == SourceType.OpenAlex) withOrcid.add(IdScheme.OpenAlexAuthor, personKey)
      else withOrcid
    if (source == SourceType.Dblp && ErNormalization.homonymNumber(rawName).isDefined)
      withOpenAlex.add(IdScheme.DblpPerson, Some(rawName))
    else withOpenAlex
  }

  def workView(w: WorkRecord): WorkView =
    WorkView(
      w.workId,
      w.source,
      w.title,
      ErNormalization.titleKey(w.title),
      ErNormalization.titleTokens(w.title),
      w.year,
      w.venueId,
      w.doi,
      w.authors.size,
      workIds(w)
    )

  /**
   * Builds the context. When one ID occurs twice (a work in two input files), the first record in
   * input order wins, so the result is deterministic for a deterministic input order.
   */
  def build(
      works: Iterator[WorkRecord],
      profiles: Iterator[OrcidProfile],
      citations: Map[String, Set[String]]
  ): EntityContext = {
    val workMap = scala.collection.mutable.LinkedHashMap.empty[String, WorkView]
    val mentionMap = scala.collection.mutable.LinkedHashMap.empty[String, MentionView]
    works.foreach { w =>
      if (!workMap.contains(w.workId)) {
        workMap.update(w.workId, workView(w))
        w.authors.foreach { a =>
          if (!mentionMap.contains(a.mentionId))
            mentionMap.update(
              a.mentionId,
              MentionView(
                a.mentionId,
                a.workId,
                a.source,
                a.position,
                a.rawName,
                ErNormalization.parseName(a.rawName),
                a.orcid,
                mentionIds(a.source, a.rawName, a.orcid, a.sourcePersonKey)
              )
            )
        }
      }
    }
    val profileMap = scala.collection.mutable.LinkedHashMap.empty[String, OrcidProfile]
    profiles.foreach(p => if (!profileMap.contains(p.orcid)) profileMap.update(p.orcid, p))
    EntityContext(workMap.toMap, mentionMap.toMap, profileMap.toMap, citations)
  }
}
