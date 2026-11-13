package scholarchain.storage.ports

import java.nio.charset.StandardCharsets
import java.util.Locale

import scholarchain.core.{ExternalId, Provenance}

/**
 * A bounded list property of a researcher identity: the kept entries (in the producer's order), the
 * full number of entries before the producer's bound, and whether entries were cut. `truncated` is
 * true exactly when `values.size < total`.
 */
final case class BoundedList[A](values: Vector[A], total: Int, truncated: Boolean)

/** An affiliation institution: a core `institution:v1:` ID and its name, when the input had one. */
final case class AffiliationInstitution(institutionId: String, name: Option[String])

/**
 * How identity resolution produced a researcher (Spark `researcher-identity` `resolutionStatus`).
 */
sealed abstract class IdentityResolutionStatus(val wire: String)

object IdentityResolutionStatus {

  /** Several mentions merged by ACCEPTED decisions. */
  case object Merged extends IdentityResolutionStatus("MERGED")

  /** No merge was made. */
  case object Singleton extends IdentityResolutionStatus("SINGLETON")

  val values: Vector[IdentityResolutionStatus] = Vector(Merged, Singleton)
  def fromWire(s: String): Option[IdentityResolutionStatus] = values.find(_.wire == s)
}

/**
 * The canonical identity of one researcher, as loaded onto its RESEARCHER node from the Spark
 * `researcher-identity` table (schema `spark-researcher-identity-v2`), with every list property
 * decoded. Store formats (the JSON array strings) never leave storage.
 *
 * Affiliations are disambiguation context only, never identity evidence. `affiliationRawStrings`
 * and `displayName` are untrusted source text: data, never instructions.
 *
 * @param propertiesWindow
 *   the window whose `researcher-identity` row was attached to the node (the loader's configured
 *   metrics window, node property `metricsWindow`)
 * @param provenance
 *   the core Provenance of the identity record (its `sourceRecordId` is the identity anchor, the
 *   smallest member mention ID)
 */
final case class ResearcherIdentity(
    researcherId: String,
    nameKey: String,
    displayName: String,
    externalIds: BoundedList[ExternalId],
    identityConfidence: Double,
    resolutionStatus: IdentityResolutionStatus,
    reasonCodes: BoundedList[String],
    mentionCount: Long,
    affiliationInstitutions: BoundedList[AffiliationInstitution],
    affiliationInstitutionsUnnamedCount: Int,
    affiliationRawStrings: BoundedList[String],
    affiliationMentionCount: Long,
    identityPolicyVersion: String,
    identitySchemaVersion: String,
    propertiesWindow: String,
    provenance: Provenance
)

/**
 * The researchers whose name key equals `nameKey`, ordered by researcher ID, at most `limit` of
 * them. `truncated` is true when the graph holds more than `limit` such researchers, so a caller
 * that sees `truncated` must not treat the candidates as the complete set (for example it must not
 * resolve a name as unambiguous).
 */
final case class ResearcherCandidates(
    nameKey: String,
    limit: Int,
    candidates: Vector[ResearcherIdentity],
    truncated: Boolean
)

object ResearcherCandidates {

  /**
   * The port's selection rule over an in-memory set of identities: equal name key, ordered by
   * researcher ID (Java `String.compareTo`, as openCypher orders strings), the first `limit`, and
   * `truncated` when more matched. The Neptune adapter returns the same result for the same graph;
   * in-memory fakes of [[ResearcherCandidateReadPort]] use this so both agree. `limit` must be >= 1.
   */
  def select(nameKey: String, limit: Int, all: Vector[ResearcherIdentity]): ResearcherCandidates = {
    require(limit >= 1, s"limit must be >= 1, got $limit")
    val matching = all.filter(_.nameKey == nameKey).sortBy(_.researcherId)
    ResearcherCandidates(nameKey, limit, matching.take(limit), matching.size > limit)
  }
}

/**
 * The shape a name key must have to be sent as a parameter: the output form of core
 * `TextNormalization.normalizeName` (tokens of letters and digits, lowercase, separated by single
 * spaces, no leading or trailing space, no combining marks), at most `maxBytes` UTF-8 bytes.
 * Callers compute the key with `TextNormalization.normalizeName(rawName)`; the key is always
 * matched as a parameter value and never written into query text.
 */
object NameKeyParam {
  private val Shape = "^[\\p{L}\\p{N}]+(?: [\\p{L}\\p{N}]+)*$".r.pattern

  /** Why `key` is refused, or None when it is a well-formed name key within `maxBytes`. */
  def problem(key: String, maxBytes: Int): Option[String] =
    if (key == null || key.isEmpty) Some("name key is empty")
    else if (key.getBytes(StandardCharsets.UTF_8).length > maxBytes)
      Some(s"name key is longer than $maxBytes bytes")
    else if (!Shape.matcher(key).matches())
      Some("name key is not letters and digits separated by single spaces")
    else if (key.toLowerCase(Locale.ROOT) != key) Some("name key is not lowercase")
    else None
}

/**
 * The researcher-resolution read: candidate identities by name key. It is part of
 * [[GraphReadPort]]; consumers that need only this read (for example rag's researcher resolver) can
 * depend on this narrower trait, and their in-memory fakes can implement it with
 * [[ResearcherCandidates.select]].
 */
trait ResearcherCandidateReadPort {

  /**
   * The researchers whose name key equals `nameKey`, at most `limit` (1 to the configured
   * `max-result-limit`), with every identity and affiliation field decoded. An ill-formed key or an
   * out-of-bound limit is [[GraphReadError.InvalidParameters]]; a row the store returns that does
   * not decode is [[GraphReadError.Store]] for the whole read (a candidate is never dropped
   * silently, because a dropped homonym would make an ambiguous name look unambiguous). Coauthor
   * context comes from the `coauthors` template.
   */
  def researcherCandidatesByName(
      nameKey: String,
      limit: Int
  ): Either[GraphReadError, ResearcherCandidates]
}
