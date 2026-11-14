package scholarchain.rag.resolver

import scala.collection.mutable
import scala.util.control.NonFatal

import scholarchain.core.{QueryPlan, ResearcherId, TimeWindow}
import scholarchain.core.normalization.TextNormalization
import scholarchain.rag.agents.ResolverSettings
import scholarchain.rag.planner.PlanAllowlist
import scholarchain.storage.ports.{
  GraphReadError,
  GraphReadPort,
  NameKeyParam,
  QueryParam,
  ResearcherCandidates,
  ResearcherIdentity
}

/** One coauthor shown as disambiguation context. `name` is untrusted source text. */
final case class CoauthorContextEntry(
    coauthorId: String,
    name: Option[String],
    jointPublicationCount: Option[Long],
    edgeId: Option[String]
)

/** The coauthors of a candidate in the window its identity row came from, or why there are none. */
sealed trait CoauthorContext

object CoauthorContext {

  /**
   * At most `limit` coauthors, by joint publication count (storage's `coauthors` order).
   * `mayHaveMore` is true when exactly `limit` came back.
   */
  final case class Available(window: String, coauthors: Vector[CoauthorContextEntry], limit: Int)
      extends CoauthorContext {
    def mayHaveMore: Boolean = coauthors.size >= limit
  }

  /** `reason` is a closed-vocabulary code (`COAUTHORS_*`). */
  final case class Unavailable(reason: String) extends CoauthorContext
}

/**
 * One candidate identity with its disambiguation context and, when it could not be resolved even
 * alone, why (`blockers`, `IDENTITY_*` codes). Everything in `identity` is store data; its display
 * name and raw affiliation strings are untrusted text. Affiliations are context for a human, never
 * identity evidence: the resolver does not read them.
 */
final case class ResolverCandidate(
    identity: ResearcherIdentity,
    coauthorContext: CoauthorContext,
    blockers: Vector[String]
) {
  def researcherId: String = identity.researcherId
}

/** The outcome class of one name. Only RESOLVED gives a researcher ID to later stages. */
sealed abstract class ResolutionStatus(val wire: String)

object ResolutionStatus {
  case object Resolved extends ResolutionStatus("RESOLVED")

  /** More than one identity may be meant: every candidate is returned, none is chosen. */
  case object Ambiguous extends ResolutionStatus("AMBIGUOUS")

  /** No identity can be given (none found, store failure, or the only candidate is blocked). */
  case object Abstained extends ResolutionStatus("ABSTAINED")
}

/**
 * The resolution of one requested name.
 *
 * @param nameKey
 *   core `TextNormalization.normalizeName` of the name (empty when the name is invalid)
 * @param homonymNumber
 *   the dblp homonym number the user wrote (`Jie Liu 0002` gives `0002`), if any
 * @param excluded
 *   candidates set aside by the homonym number, with the reason
 * @param truncated
 *   the store holds more candidates than were read
 * @param reasons
 *   closed-vocabulary codes (`RESOLVER_*`) that explain the status
 */
final case class NameResolution(
    requestedName: String,
    nameKey: String,
    homonymNumber: Option[String],
    status: ResolutionStatus,
    researcherId: Option[String],
    candidates: Vector[ResolverCandidate],
    excluded: Vector[(String, String)],
    truncated: Boolean,
    reasons: Vector[String]
)

/** The resolutions of every name of a plan, with the policy and threshold used. */
final case class ResolutionReport(
    policyVersion: String,
    minIdentityConfidence: Double,
    names: Vector[NameResolution]
) {
  def allResolved: Boolean = names.forall(_.status == ResolutionStatus.Resolved)
  def resolvedIds: Vector[String] = names.flatMap(_.researcherId)
}

/**
 * ResearcherResolverAgent, policy `researcher-resolution-v1`. Deterministic (no model call): it
 * resolves a name only when exactly one identity can be meant and that identity is clean, and
 * otherwise returns every candidate (AMBIGUOUS) or abstains (ABSTAINED). It never chooses.
 *
 * Per name:
 *
 *   1. The name key is `TextNormalization.normalizeName(name)` (the key Spark wrote on every
 *      RESEARCHER node). A key storage would refuse (`NameKeyParam`) abstains
 *      (`RESOLVER_INVALID_NAME`).
 *   1. Candidates are read through storage's `researcherCandidatesByName` (template
 *      `researcher-candidates-by-name`), at most `max-candidates`. Any store error, including a row
 *      that does not decode, abstains (`RESOLVER_STORE_ERROR:<kind>`). A candidate with another
 *      name key, a malformed researcher ID, or a repeated ID abstains
 *      (`RESOLVER_INCONSISTENT_CANDIDATES`).
 *   1. Every candidate gets coauthor context from the `coauthors` template in its identity row's
 *      window, at most `coauthor-context-limit` coauthors (a failure only marks the context
 *      unavailable), and its blockers:
 *      - `IDENTITY_SCHEMA_NOT_ACCEPTED`: identity schema not in
 *        `accepted-identity-schema-versions`;
 *      - `IDENTITY_CONFIDENCE_INVALID` (not in [0, 1]) or `IDENTITY_CONFIDENCE_BELOW_THRESHOLD`
 *        (below `min-identity-confidence`; a SINGLETON has 1.0, so this alone never blocks it);
 *      - `IDENTITY_REASON_CODES_TRUNCATED`: some reason codes were cut, so they cannot be checked;
 *      - `IDENTITY_REASON_CODE_BLOCKS:<code>`: any reason code not in `non-blocking-reason-codes`
 *        (fail closed: unknown codes block; for example HAS_UNRESOLVED_DECISION,
 *        CLUSTER_CONTRADICTED_BY_*, CLUSTER_ORCID_CONFLICT, ORCID_SHARED_ACROSS_RESEARCHERS, and,
 *        since Spark identity rule `spark-identity-cluster-v2`, CLUSTER_SAME_SOURCE_WORK_MENTIONS:
 *        a candidate cluster held two author slots of one work in one source, so it was not merged
 *        and each mention is a SINGLETON; such an identity is a split, not a clean one, and is
 *        never resolved, while two split singletons sharing a name key stay AMBIGUOUS). The
 *        identity policy version (for example `er-v1+spark-identity-cluster-v1` or
 *        `er-v2+spark-identity-cluster-v2`) is carried through to evidence and is not checked here;
 *        only the identity schema version is gated.
 *   1. Decision, in order:
 *      - no candidate: ABSTAINED `RESOLVER_NO_CANDIDATES`;
 *      - with a homonym number, candidates whose display name carries another number are excluded;
 *        none left: ABSTAINED `RESOLVER_NO_CANDIDATE_WITH_HOMONYM_NUMBER`;
 *      - the read was truncated: AMBIGUOUS `RESOLVER_CANDIDATES_TRUNCATED` (never unambiguous);
 *      - more than one candidate left: AMBIGUOUS `RESOLVER_MULTIPLE_CANDIDATES`;
 *      - one candidate with blockers: ABSTAINED `RESOLVER_CANDIDATE_BLOCKED`;
 *      - one candidate whose display name carries a dblp homonym number the user did not write:
 *        ABSTAINED `RESOLVER_HOMONYM_NUMBER_REQUIRED` (dblp knows other people with this name);
 *      - otherwise RESOLVED `RESOLVER_UNIQUE_CANDIDATE`.
 *
 * Known limit: a researcher with no row in the loader's metrics window has no name key on its node
 * and is invisible by name, so a name can look unique while a homonym exists outside that window.
 */
final class ResearcherResolverAgent(port: GraphReadPort, settings: ResolverSettings) {
  import ResearcherResolverAgent.*

  def resolve(plan: QueryPlan): ResolutionReport = resolveNames(plan.researcherNames)

  def resolveNames(names: Vector[String]): ResolutionReport = {
    val reads = mutable.Map.empty[String, Either[String, ResearcherCandidates]]
    ResolutionReport(
      PolicyVersion,
      settings.minIdentityConfidence,
      names.map(n => resolveOne(n, reads))
    )
  }

  def resolveName(name: String): NameResolution = resolveOne(name, mutable.Map.empty)

  private def read(key: String): Either[String, ResearcherCandidates] =
    try
      port.researcherCandidatesByName(key, settings.maxCandidates).left.map {
        case GraphReadError.InvalidParameters(_) => "RESOLVER_STORE_ERROR:INVALID_PARAMETERS"
        case GraphReadError.UnknownTemplate(_)   => "RESOLVER_STORE_ERROR:UNKNOWN_TEMPLATE"
        case GraphReadError.Store(_)             => "RESOLVER_STORE_ERROR:STORE"
      }
    catch { case NonFatal(_) => Left("RESOLVER_STORE_ERROR:EXCEPTION") }

  private def resolveOne(
      raw: String,
      reads: mutable.Map[String, Either[String, ResearcherCandidates]]
  ): NameResolution = {
    val name = TextNormalization.collapse(Option(raw).getOrElse(""))
    val key = TextNormalization.normalizeName(name)
    val number = TextNormalization.homonymNumber(name)
    def out(
        status: ResolutionStatus,
        id: Option[String],
        cs: Vector[ResolverCandidate],
        excluded: Vector[(String, String)],
        truncated: Boolean,
        reasons: String*
    ) = NameResolution(name, key, number, status, id, cs, excluded, truncated, reasons.toVector)

    if (NameKeyParam.problem(key, settings.maxNameKeyBytes).nonEmpty)
      out(ResolutionStatus.Abstained, None, Vector.empty, Vector.empty, false, InvalidName)
    else
      reads.getOrElseUpdate(key, read(key)) match {
        case Left(code) =>
          out(ResolutionStatus.Abstained, None, Vector.empty, Vector.empty, false, code)
        case Right(rc) =>
          val ids = rc.candidates.map(_.researcherId)
          val inconsistent = rc.candidates.exists(c => c.nameKey != key) ||
            ids.exists(id => !ResearcherId.isWellFormed(id)) || ids.distinct.size != ids.size ||
            rc.candidates.size > settings.maxCandidates
          if (inconsistent)
            out(
              ResolutionStatus.Abstained,
              None,
              Vector.empty,
              Vector.empty,
              rc.truncated,
              Inconsistent
            )
          else {
            val all = rc.candidates.map(candidate)
            def numberOf(c: ResolverCandidate) =
              TextNormalization.homonymNumber(Option(c.identity.displayName).getOrElse(""))
            val (pool, excluded) = number match {
              case None => (all, Vector.empty[(String, String)])
              case Some(n) =>
                val (keep, drop) = all.partition(c => numberOf(c).contains(n))
                (keep, drop.map(c => c.researcherId -> "HOMONYM_NUMBER_DIFFERS"))
            }
            if (all.isEmpty && rc.truncated)
              out(ResolutionStatus.Abstained, None, all, excluded, true, Inconsistent)
            else if (all.isEmpty)
              out(ResolutionStatus.Abstained, None, all, excluded, false, NoCandidates)
            else if (pool.isEmpty && !rc.truncated)
              out(ResolutionStatus.Abstained, None, all, excluded, false, NoHomonymMatch)
            else if (rc.truncated)
              out(ResolutionStatus.Ambiguous, None, all, excluded, true, Truncated)
            else if (pool.size > 1)
              out(ResolutionStatus.Ambiguous, None, all, excluded, false, Multiple)
            else {
              val only = pool.head
              if (only.blockers.nonEmpty)
                out(ResolutionStatus.Abstained, None, all, excluded, false, Blocked)
              else if (number.isEmpty && numberOf(only).nonEmpty)
                out(ResolutionStatus.Abstained, None, all, excluded, false, NumberRequired)
              else
                out(
                  ResolutionStatus.Resolved,
                  Some(only.researcherId),
                  all,
                  excluded,
                  false,
                  (Unique +: (if (number.nonEmpty) Vector(HomonymMatch) else Vector.empty))*
                )
            }
          }
      }
  }

  private def candidate(i: ResearcherIdentity): ResolverCandidate =
    ResolverCandidate(i, coauthors(i), blockers(i, settings))

  private def coauthors(i: ResearcherIdentity): CoauthorContext = {
    val window = Option(i.propertiesWindow)
      .flatMap(w => TimeWindow.parse(w).toOption.map(PlanWindow.label).filter(_ == w))
    window match {
      case None => CoauthorContext.Unavailable("COAUTHORS_NO_WINDOW")
      case Some(w) =>
        val result =
          try
            port.read(
              PlanAllowlist.Coauthors,
              Map(
                "researcherId" -> QueryParam.Text(i.researcherId),
                "window" -> QueryParam.Text(w),
                "limit" -> QueryParam.Integer(settings.coauthorContextLimit.toLong)
              )
            )
          catch { case NonFatal(_) => Left(GraphReadError.InvalidParameters("exception")) }
        result match {
          case Left(_) => CoauthorContext.Unavailable("COAUTHORS_READ_FAILED")
          case Right(rows) =>
            val entries = rows.take(settings.coauthorContextLimit).map { r =>
              def str(k: String) = r.value.get(k).collect { case ujson.Str(s) => s }
              def num(k: String) = r.value.get(k).collect {
                case ujson.Num(d) if d.isWhole && d >= 0 => d.toLong
              }
              CoauthorContextEntry(
                str("coauthorId").getOrElse(""),
                str("name"),
                num("jointPublicationCount"),
                str("edgeId")
              )
            }
            if (entries.exists(e => !ResearcherId.isWellFormed(e.coauthorId)))
              CoauthorContext.Unavailable("COAUTHORS_MALFORMED")
            else CoauthorContext.Available(w, entries, settings.coauthorContextLimit)
        }
    }
  }
}

/** Window labels in the canonical `YYYY-YYYY` form storage accepts. */
private[resolver] object PlanWindow {
  def label(w: TimeWindow): String = s"${w.startYear}-${w.endYear}"
}

object ResearcherResolverAgent {
  val PolicyVersion = "researcher-resolution-v1"

  val InvalidName = "RESOLVER_INVALID_NAME"
  val Inconsistent = "RESOLVER_INCONSISTENT_CANDIDATES"
  val NoCandidates = "RESOLVER_NO_CANDIDATES"
  val NoHomonymMatch = "RESOLVER_NO_CANDIDATE_WITH_HOMONYM_NUMBER"
  val Truncated = "RESOLVER_CANDIDATES_TRUNCATED"
  val Multiple = "RESOLVER_MULTIPLE_CANDIDATES"
  val Blocked = "RESOLVER_CANDIDATE_BLOCKED"
  val NumberRequired = "RESOLVER_HOMONYM_NUMBER_REQUIRED"
  val Unique = "RESOLVER_UNIQUE_CANDIDATE"
  val HomonymMatch = "RESOLVER_HOMONYM_NUMBER_MATCH"

  private val CodeShape = "[A-Z0-9_]{1,64}".r.pattern

  /** Why one identity cannot be resolved even when it is the only candidate (empty when clean). */
  def blockers(i: ResearcherIdentity, s: ResolverSettings): Vector[String] = {
    val c = i.identityConfidence
    val confidence =
      if (c.isNaN || c < 0.0 || c > 1.0) Vector("IDENTITY_CONFIDENCE_INVALID")
      else if (c < s.minIdentityConfidence) Vector("IDENTITY_CONFIDENCE_BELOW_THRESHOLD")
      else Vector.empty
    val schema =
      if (s.acceptedIdentitySchemaVersions.contains(i.identitySchemaVersion)) Vector.empty
      else Vector("IDENTITY_SCHEMA_NOT_ACCEPTED")
    val truncated =
      if (i.reasonCodes.truncated || i.reasonCodes.values.size < i.reasonCodes.total)
        Vector("IDENTITY_REASON_CODES_TRUNCATED")
      else Vector.empty
    val codes = i.reasonCodes.values
      .filterNot(s.nonBlockingReasonCodes.contains)
      .map(code =>
        "IDENTITY_REASON_CODE_BLOCKS:" +
          (if (code != null && CodeShape.matcher(code).matches()) code else "UNRECOGNIZED")
      )
      .distinct
    schema ++ confidence ++ truncated ++ codes
  }
}
