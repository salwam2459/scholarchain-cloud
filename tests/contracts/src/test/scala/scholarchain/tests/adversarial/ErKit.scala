package scholarchain.tests.adversarial

import scholarchain.core.*
import scholarchain.core.normalization.TextNormalization
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.er.context.EntityContext
import scholarchain.er.policy.{Decided, DecisionEngine, ErPolicy, RunStamp}
import scholarchain.hadoop.matching.{Blocking, BlockMember, Features}
import scholarchain.tests.hadoop.AdversarialSupport

/**
 * Shared builders for the Phase 11 adversarial data-plane suites (owner: test-engineer).
 *
 * Works and mentions are core records built the way J01 and J02 build them (mention IDs from core's
 * `MentionId.of`, names and titles normalized with core `TextNormalization`). J06 features are
 * computed with the production Hadoop `Features.mention` / `Features.work` from block members built
 * exactly as J03/J04 (`IdentifierJobs.mentionContexts`) and J05 (`BlockingKeyJob.member`) build
 * them, so the entity-resolution decisions below see what a real run would give them. Every name,
 * title, DOI, and ORCID iD is synthetic.
 */
object ErKit {

  /** Core's always-required configuration group, with dummy values (no secret, no account). */
  val env: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test",
    "SCHOLARCHAIN_AWS_REGION" -> "test-region-placeholder"
  )

  /** The versioned er-v1 policy as shipped (thresholds and weights are never restated here). */
  lazy val policy: ErPolicy =
    ErPolicy.load(env).fold(e => throw new IllegalStateException(e.mkString("; ")), identity)

  def right[A](e: Either[String, A]): A =
    e.fold(m => throw new IllegalArgumentException(m), identity)

  private val Zero = Sha256.contentHash("adversarial-input")

  val upstreamRunId: String =
    right(RunId.of("tests.adversarial.upstream", "test-code", Zero, Zero, "a" * 32))

  val erRunId: String =
    right(RunId.of("tests.adversarial.er", "test-code", Zero, Zero, "b" * 32))

  val stamp: RunStamp = RunStamp(erRunId, "2026-11-13T00:00:00Z")

  def prov(source: SourceType, recordId: String): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      source,
      recordId,
      AdversarialSupport.Snapshot,
      upstreamRunId,
      "tests.adversarial.producer",
      None,
      Vector.empty
    )

  /** One author slot: raw name, ORCID attribute, source person key. */
  final case class Author(
      name: String,
      orcid: Option[String] = None,
      personKey: Option[String] = None
  )

  def namespaceOf(source: SourceType): WorkIdNamespace = source match {
    case SourceType.OpenAlex => WorkIdNamespace.OpenAlexWork
    case SourceType.Crossref => WorkIdNamespace.Doi
    case _                   => WorkIdNamespace.DblpKey
  }

  /** A work and its mentions, as J01 (DBLP) or J02 (OpenAlex, Crossref) emit them. */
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
    val ns = namespaceOf(source)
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
        TextNormalization.normalizeName(a.name),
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
      TextNormalization.normalizeTitle(title),
      year,
      venue.map(v => right(EntityKeyId.of(IdNamespace.Venue, "dblp-venue", v))),
      doi,
      arxiv,
      mentions,
      None,
      prov(source, recordId)
    )
  }

  def names(ns: String*): Vector[Author] = ns.map(n => Author(n)).toVector

  /**
   * The J05 block member of author `position` (1-based) of `w`: the J04 mention context (coauthors
   * are the other slots' normalized names, non-empty, distinct, sorted) fed to `BlockingKeyJob`.
   */
  def mentionMember(w: WorkRecord, position: Int): BlockMember = {
    val m = w.authors(position - 1)
    BlockMember(
      m.mentionId,
      Blocking.MentionFamily,
      w.source.wire,
      w.workId,
      m.normalizedName,
      w.normalizedTitle,
      w.year,
      w.venueId,
      w.authors
        .filter(_.position != m.position)
        .map(_.normalizedName)
        .filter(_.nonEmpty)
        .distinct
        .sorted,
      m.orcid,
      None,
      w.authors.size
    )
  }

  /** The J05 block member of a work (`BlockingKeyJob.member(WorkRecord)`). */
  def workMember(w: WorkRecord): BlockMember =
    BlockMember(
      w.workId,
      Blocking.WorkFamily,
      w.source.wire,
      w.workId,
      w.normalizedTitle,
      w.normalizedTitle,
      w.year,
      w.venueId,
      w.authors.sortBy(_.position).map(_.normalizedName),
      None,
      w.doi,
      w.authors.size
    )

  private lazy val maxCoauthorKeys =
    AdversarialSupport.confInt(AdversarialSupport.MaxCoauthorKeysKey)
  private lazy val oversizeTeam =
    AdversarialSupport.confInt(AdversarialSupport.OversizeThresholdKey)

  /**
   * A J06 mention candidate between author `i` of `wa` and author `j` of `wb`, with the features
   * the production `Features.mention` computes and the block keys the two members share.
   */
  def mentionCandidate(wa: WorkRecord, i: Int, wb: WorkRecord, j: Int): MatchCandidate = {
    val (ma, mb) = (mentionMember(wa, i), mentionMember(wb, j))
    val (a, b) = if (ma.entityId < mb.entityId) (ma, mb) else (mb, ma)
    val shared = Blocking
      .mentionKeys(a, maxCoauthorKeys, oversizeTeam)
      .map(_.key)
      .intersect(Blocking.mentionKeys(b, maxCoauthorKeys, oversizeTeam).map(_.key))
      .sorted
    val keys = if (shared.isEmpty) Vector("M0|adversarial|_") else shared
    candidate(MatchCandidateKind.Mention, a, b, keys, Features.mention(a, b, keys.size))
  }

  /** A J06 mention candidate with explicit features (to model a J06 row as written). */
  def mentionCandidateWith(
      wa: WorkRecord,
      i: Int,
      wb: WorkRecord,
      j: Int,
      features: Map[String, Double]
  ): MatchCandidate = {
    val (ma, mb) = (mentionMember(wa, i), mentionMember(wb, j))
    val (a, b) = if (ma.entityId < mb.entityId) (ma, mb) else (mb, ma)
    candidate(
      MatchCandidateKind.Mention,
      a,
      b,
      Vector("M0|adversarial|_"),
      features.toVector.sortBy(_._1)
    )
  }

  /** A J06 work candidate with the production `Features.work` values. */
  def workCandidate(wa: WorkRecord, wb: WorkRecord): MatchCandidate = {
    val (ma, mb) = (workMember(wa), workMember(wb))
    val (a, b) = if (ma.entityId < mb.entityId) (ma, mb) else (mb, ma)
    candidate(MatchCandidateKind.Work, a, b, Vector("W0|adversarial|work"), Features.work(a, b, 1))
  }

  /** A J06 work candidate with explicit features. */
  def workCandidateWith(
      wa: WorkRecord,
      wb: WorkRecord,
      features: Map[String, Double]
  ): MatchCandidate = {
    val (ma, mb) = (workMember(wa), workMember(wb))
    val (a, b) = if (ma.entityId < mb.entityId) (ma, mb) else (mb, ma)
    candidate(
      MatchCandidateKind.Work,
      a,
      b,
      Vector("W0|adversarial|work"),
      features.toVector.sortBy(_._1)
    )
  }

  private def candidate(
      kind: MatchCandidateKind,
      a: BlockMember,
      b: BlockMember,
      keys: Vector[String],
      features: Vector[(String, Double)]
  ): MatchCandidate = {
    val key = MatchCandidate.keyOf(a.entityId, b.entityId)
    val c = MatchCandidate(
      SchemaVersions.MatchCandidate.current,
      key,
      kind,
      a.entityId,
      b.entityId,
      SourceType.fromWire(a.source).get,
      SourceType.fromWire(b.source).get,
      a.workId,
      b.workId,
      keys,
      features,
      Features.Version,
      prov(SourceType.ScholarChain, key)
    )
    Wire.validate(c).fold(e => throw new IllegalArgumentException(e.mkString("; ")), identity)
  }

  def context(works: WorkRecord*): EntityContext =
    EntityContext.build(works.iterator, Iterator.empty, Map.empty)

  /** The production decision; a decision that fails core validation fails the test loudly. */
  def decide(c: MatchCandidate, ctx: EntityContext): Decided =
    DecisionEngine
      .decide(c, ctx, policy, stamp)
      .fold(e => throw new AssertionError(s"decision refused: ${e.mkString("; ")}"), identity)

  /** A compact, comparable view of a decision for assertion messages. */
  def show(d: Decided): String =
    s"${d.decision.decision.wire} path=${d.path.token} conf=${d.decision.confidence} " +
      s"rules=${d.decision.rulesFired.mkString(",")} reasons=${d.decision.reasonCodes.mkString(",")}"

  /** A valid ORCID iD with the given base number (check character computed by core). */
  def orcidFor(n: Int): String = scholarchain.tests.hadoop.SourceEnvelopes.orcidFor(n)
}
