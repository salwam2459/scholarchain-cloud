package scholarchain.hadoop.matching

import scholarchain.core.Provenance
import upickle.default.{macroRW, ReadWriter}

/*
 * Hadoop-local records of J03 to J06. Core has no exact-identifier index, block, or match-candidate
 * record. MatchCandidate below is a stand-in for the missing core contract (reported to
 * domain-engineer); it carries features only and never a match decision, threshold, or outcome.
 */

/** One entity that carries one identifier. `kind` is work, mention, profile, or request. */
final case class IdentifierPosting(
    scheme: String,
    value: String,
    kind: String,
    entityId: String,
    source: String,
    sourceRecordId: String,
    workId: Option[String]
)
object IdentifierPosting {
  implicit val rw: ReadWriter[IdentifierPosting] = macroRW
  val Work = "work"
  val Mention = "mention"
  val Profile = "profile"
  val Request = "request"
}

/**
 * Schema `identifier-index-v1` (J03 `index/scheme=<scheme>/`): every posting of one normalized
 * identifier, sorted and distinct. `conflict` is true when one source gives this work-level
 * identifier to more than one work; J04 never links through a conflicting identifier.
 */
final case class IdentifierIndexEntry(
    schemaVersion: String,
    scheme: String,
    value: String,
    postings: Vector[IdentifierPosting],
    sources: Vector[String],
    conflict: Boolean,
    provenance: Provenance
)
object IdentifierIndexEntry {
  val SchemaVersion = "identifier-index-v1"
  implicit val rw: ReadWriter[IdentifierIndexEntry] = macroRW
}

/**
 * Schema `identifier-conflict-v1` (J03 `conflicts/`): one source, one identifier, several works.
 */
final case class IdentifierConflict(
    schemaVersion: String,
    scheme: String,
    value: String,
    source: String,
    entityIds: Vector[String],
    provenance: Provenance
)
object IdentifierConflict {
  val SchemaVersion = "identifier-conflict-v1"
  implicit val rw: ReadWriter[IdentifierConflict] = macroRW
}

/**
 * Schema `oversize-identifier-v1` (J03 `oversize-identifiers/`): an identifier with more postings
 * than `scholarchain.hadoop.identifier.max-postings`. It is not indexed, so J04 creates no links
 * through it; `sampleEntityIds` holds the first postings (at most the bound).
 */
final case class OversizeIdentifier(
    schemaVersion: String,
    scheme: String,
    value: String,
    postings: Long,
    maxPostings: Int,
    sampleEntityIds: Vector[String],
    provenance: Provenance
)
object OversizeIdentifier {
  val SchemaVersion = "oversize-identifier-v1"
  implicit val rw: ReadWriter[OversizeIdentifier] = macroRW
}

/** J04 internal: one identifier shared by `self` and `other`. */
final case class LinkHalf(
    self: String,
    selfKind: String,
    selfSource: String,
    other: String,
    otherKind: String,
    otherSource: String,
    identifier: String
)
object LinkHalf { implicit val rw: ReadWriter[LinkHalf] = macroRW }

/**
 * Schema `exact-match-v1` (J04 `exact-matches/kind=<kind>/`): two entities that share at least one
 * exact identifier. `entityA` sorts before `entityB`. Evidence for entity resolution, not a
 * decision.
 */
final case class ExactMatch(
    schemaVersion: String,
    kind: String,
    entityA: String,
    entityB: String,
    sourceA: String,
    sourceB: String,
    identifiers: Vector[String],
    provenance: Provenance
)
object ExactMatch {
  val SchemaVersion = "exact-match-v1"
  implicit val rw: ReadWriter[ExactMatch] = macroRW
  val WorkWork = "WORK_WORK"
  val MentionMention = "MENTION_MENTION"
  val MentionProfile = "MENTION_PROFILE"
}

/**
 * Schema `exact-conflict-v1` (J04 `exact-conflicts/`): one work exactly linked to several works of
 * one other source.
 */
final case class ExactConflict(
    schemaVersion: String,
    entityId: String,
    otherSource: String,
    others: Vector[String],
    identifiers: Vector[String],
    provenance: Provenance
)
object ExactConflict {
  val SchemaVersion = "exact-conflict-v1"
  implicit val rw: ReadWriter[ExactConflict] = macroRW
}

/**
 * Schema `mention-context-v1` (J04 `unmatched/mentions/`): an author mention with the work context
 * blocking needs. `coauthorNames` are the normalized names at the other positions (sorted,
 * distinct).
 */
final case class MentionContext(
    schemaVersion: String,
    mentionId: String,
    workId: String,
    source: String,
    sourceRecordId: String,
    position: Int,
    rawName: String,
    normalizedName: String,
    orcid: Option[String],
    sourcePersonKey: Option[String],
    normalizedTitle: String,
    year: Option[Int],
    venueId: Option[String],
    coauthorNames: Vector[String],
    teamSize: Int,
    provenance: Provenance
)
object MentionContext {
  val SchemaVersion = "mention-context-v1"
  implicit val rw: ReadWriter[MentionContext] = macroRW
}

/** One block member with the fields candidate features use. `family` is mention or work. */
final case class BlockMember(
    entityId: String,
    family: String,
    source: String,
    workId: String,
    name: String,
    title: String,
    year: Option[Int],
    venueId: Option[String],
    people: Vector[String],
    orcid: Option[String],
    doi: Option[String],
    teamSize: Int
)
object BlockMember { implicit val rw: ReadWriter[BlockMember] = macroRW }

/**
 * Schema `block-v1` (J05 `blocks/family=<family>/`): one bounded candidate block, at most
 * `scholarchain.hadoop.block.max-size` members, sorted by entity ID.
 */
final case class BlockRecord(
    schemaVersion: String,
    blockKey: String,
    family: String,
    level: Int,
    size: Int,
    members: Vector[BlockMember],
    provenance: Provenance
)
object BlockRecord {
  val SchemaVersion = "block-v1"
  implicit val rw: ReadWriter[BlockRecord] = macroRW
}

/**
 * Schema `oversize-block-v1` (J05 `oversize-blocks/`): a block key with more members than the
 * bound. It is not expanded; its members still reach candidates through their other block keys.
 */
final case class OversizeBlock(
    schemaVersion: String,
    blockKey: String,
    family: String,
    level: Int,
    size: Long,
    maxBlockSize: Int,
    provenance: Provenance
)
object OversizeBlock {
  val SchemaVersion = "oversize-block-v1"
  implicit val rw: ReadWriter[OversizeBlock] = macroRW
}

/** J05 stats: the largest blocking group a reducer saw, emitted or oversize. */
final case class BlockStat(blockKey: String, size: Long, oversize: Boolean)
object BlockStat {
  implicit val rw: ReadWriter[BlockStat] = macroRW
  def max(a: BlockStat, b: BlockStat): BlockStat =
    if (a.size != b.size) (if (a.size > b.size) a else b)
    else if (a.blockKey.compareTo(b.blockKey) <= 0) a
    else b
}

/** Schema `block-stats-v1`: one line per J05 reducer. */
final case class BlockStatsLine(
    schemaVersion: String,
    runId: String,
    blocks: Long,
    oversizeBlocks: Long,
    largest: Option[BlockStat]
)
object BlockStatsLine {
  val SchemaVersion = "block-stats-v1"
  implicit val rw: ReadWriter[BlockStatsLine] = macroRW
}

/** J06 internal: one member pair found in one block. */
final case class PairEvidence(blockKey: String, a: BlockMember, b: BlockMember)
object PairEvidence { implicit val rw: ReadWriter[PairEvidence] = macroRW }

/**
 * Schema `hadoop-match-candidate-v1` (J06 `candidates/kind=<kind>/`; hadoop-local stand-in for the
 * missing core MatchCandidate): one candidate pair with deterministic features. `features` is
 * sorted by name. No decision, threshold, or confidence: those belong to entity resolution.
 */
final case class MatchCandidate(
    schemaVersion: String,
    candidateKey: String,
    kind: String,
    entityA: String,
    entityB: String,
    sourceA: String,
    sourceB: String,
    workA: String,
    workB: String,
    blockKeys: Vector[String],
    features: Vector[(String, Double)],
    featureVersion: String,
    provenance: Provenance
)
object MatchCandidate {
  val SchemaVersion = "hadoop-match-candidate-v1"
  implicit val rw: ReadWriter[MatchCandidate] = macroRW
}
