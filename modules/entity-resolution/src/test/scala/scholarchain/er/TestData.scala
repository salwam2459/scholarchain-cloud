package scholarchain.er

import scholarchain.core._
import scholarchain.core.resolution.{
  MatchCandidate,
  MatchCandidateKind,
  OrcidEmployment,
  OrcidProfile
}
import scholarchain.er.context.EntityContext
import scholarchain.er.policy.{ErPolicy, RunStamp}

/** Hand-built records for the entity-resolution feature tests. No value comes from a gold set. */
object TestData {

  /** The environment the policy loader needs for core's always-required group (dummy values). */
  val env: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test",
    "SCHOLARCHAIN_AWS_REGION" -> "test-region-placeholder"
  )

  lazy val policy: ErPolicy =
    ErPolicy.load(env).fold(e => throw new IllegalStateException(e.mkString("; ")), identity)

  private def right[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalArgumentException(m), identity)

  val upstreamRunId: String =
    right(
      RunId.of("test.upstream", "v1", Sha256.contentHash("in"), Sha256.contentHash("cfg"), "0" * 32)
    )
  val erRunId: String =
    right(
      RunId.of("test.er", "v1", Sha256.contentHash("in2"), Sha256.contentHash("cfg2"), "1" * 32)
    )
  val stamp: RunStamp = RunStamp(erRunId, "2026-11-07T00:00:00Z")

  def prov(source: SourceType, recordId: String): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      source,
      recordId,
      "test-snapshot",
      upstreamRunId,
      "test.producer",
      None,
      Vector.empty
    )

  /** An author slot: raw name, ORCID, source person key. */
  final case class Author(
      name: String,
      orcid: Option[String] = None,
      personKey: Option[String] = None
  )

  def work(
      source: SourceType,
      recordId: String,
      title: String,
      year: Option[Int],
      authors: Vector[Author],
      venue: Option[String] = None,
      doi: Option[String] = None,
      arxiv: Option[String] = None
  ): WorkRecord = {
    val ns = source match {
      case SourceType.OpenAlex => WorkIdNamespace.OpenAlexWork
      case SourceType.Crossref => WorkIdNamespace.Doi
      case _                   => WorkIdNamespace.DblpKey
    }
    val workId = right(WorkId.of(ns, recordId))
    val mentions = authors.zipWithIndex.map { case (a, i) =>
      AuthorMention(
        SchemaVersions.AuthorMention.current,
        right(MentionId.of(source, recordId, i + 1)),
        workId,
        source,
        recordId,
        i + 1,
        a.name,
        normalization.TextNormalization.normalizeName(a.name),
        a.orcid,
        a.personKey,
        prov(source, recordId)
      )
    }
    WorkRecord(
      SchemaVersions.WorkRecord.current,
      workId,
      ns,
      recordId,
      source,
      recordId,
      title,
      normalization.TextNormalization.normalizeTitle(title),
      year,
      venue.map(v => right(EntityKeyId.of(IdNamespace.Venue, "dblp-venue", v))),
      doi,
      arxiv,
      mentions,
      None,
      prov(source, recordId)
    )
  }

  /** A J06-shaped candidate between author `i` of `wa` and author `j` of `wb` (1-based). */
  def mentionCandidate(
      wa: WorkRecord,
      i: Int,
      wb: WorkRecord,
      j: Int,
      features: Map[String, Double]
  ): MatchCandidate = {
    val ma = wa.authors(i - 1)
    val mb = wb.authors(j - 1)
    val (a, b) = if (ma.mentionId < mb.mentionId) (ma, mb) else (mb, ma)
    val key = MatchCandidate.keyOf(a.mentionId, b.mentionId)
    MatchCandidate(
      SchemaVersions.MatchCandidate.current,
      key,
      MatchCandidateKind.Mention,
      a.mentionId,
      b.mentionId,
      a.source,
      b.source,
      a.workId,
      b.workId,
      Vector("M0|test|t"),
      features.toVector.sortBy(_._1),
      "hadoop-candidate-features-v1",
      prov(SourceType.ScholarChain, key)
    )
  }

  def workCandidate(
      wa: WorkRecord,
      wb: WorkRecord,
      features: Map[String, Double]
  ): MatchCandidate = {
    val (a, b) = if (wa.workId < wb.workId) (wa, wb) else (wb, wa)
    val key = MatchCandidate.keyOf(a.workId, b.workId)
    MatchCandidate(
      SchemaVersions.MatchCandidate.current,
      key,
      MatchCandidateKind.Work,
      a.workId,
      b.workId,
      a.source,
      b.source,
      a.workId,
      b.workId,
      Vector("W0|test|title"),
      features.toVector.sortBy(_._1),
      "hadoop-candidate-features-v1",
      prov(SourceType.ScholarChain, key)
    )
  }

  /** J06 mention features of an identical-name, no-context-evidence pair. */
  val nameOnlyJ06: Map[String, Double] = Map(
    "blockCount" -> 1.0,
    "coauthorJaccard" -> 0.0,
    "coauthorOverlap" -> 0.0,
    "firstInitialEqual" -> 1.0,
    "firstTokenEqual" -> 1.0,
    "lastNameEqual" -> 1.0,
    "nameExact" -> 1.0,
    "nameJaroWinkler" -> 1.0,
    "nameTokenJaccard" -> 1.0,
    "orcidBothKnown" -> 0.0,
    "orcidEqual" -> 0.0,
    "sameSource" -> 1.0,
    "sameVenue" -> 0.0,
    "titleTokenJaccard" -> 0.0,
    "venueKnown" -> 0.0,
    "yearGap" -> -1.0,
    "yearKnown" -> 0.0
  )

  def profile(
      orcid: String,
      name: String,
      dois: Vector[String],
      orgs: Vector[String]
  ): OrcidProfile =
    OrcidProfile(
      SchemaVersions.OrcidProfile.current,
      orcid,
      right(ResearcherId.orcid(orcid)),
      None,
      None,
      None,
      normalization.TextNormalization.normalizeName(name),
      orgs.map(o => OrcidEmployment(None, o, None, None, None)),
      dois.sorted,
      dois.size,
      None,
      None,
      prov(SourceType.Orcid, orcid)
    )

  def context(
      works: Vector[WorkRecord],
      profiles: Vector[OrcidProfile] = Vector.empty
  ): EntityContext =
    EntityContext.build(works.iterator, profiles.iterator, Map.empty)

  // Valid ORCID iDs (MOD 11-2 check digits verified by Orcid.isValid in the tests).
  val OrcidA = "0000-0002-1825-0097"
  val OrcidB = "0000-0001-5109-3700"
}
