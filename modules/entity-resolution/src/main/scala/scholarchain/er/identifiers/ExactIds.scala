package scholarchain.er.identifiers

import scholarchain.core.normalization.Identifiers
import scholarchain.er.normalization.ErNormalization

/** Which entity family an identifier scheme identifies. */
sealed abstract class IdFamily(val token: String)
object IdFamily {
  case object Person extends IdFamily("person")
  case object Work extends IdFamily("work")
}

/**
 * An exact identifier scheme (rules version [[ExactIds.Version]]).
 *
 * `authoritative` schemes are globally unique, externally assigned identifiers: two different
 * values mean the records claim two different entities, so a disagreement is a CONFLICT and is
 * never merged. They are ORCID (person), DOI and arXiv ID (work).
 *
 * Non-authoritative schemes are identifiers assigned by one source's own clustering (OpenAlex
 * author ID, Semantic Scholar author ID, the dblp person key formed by a name and its homonym
 * number) or record-level identifiers (OpenAlex work ID, Semantic Scholar paper ID, repository
 * URL). Agreement is exact-ID evidence; disagreement is only scoring evidence, because these
 * sources split one entity across several IDs.
 */
sealed abstract class IdScheme(
    val token: String,
    val family: IdFamily,
    val authoritative: Boolean
) {
  def normalize(raw: String): Either[String, String]
}

object IdScheme {
  case object Orcid extends IdScheme("orcid", IdFamily.Person, true) {
    def normalize(raw: String): Either[String, String] = Identifiers.orcid(raw)
  }
  case object OpenAlexAuthor extends IdScheme("openalex-author", IdFamily.Person, false) {
    def normalize(raw: String): Either[String, String] = Identifiers.openAlexAuthor(raw)
  }
  case object SemanticScholarAuthor extends IdScheme("s2-author", IdFamily.Person, false) {
    def normalize(raw: String): Either[String, String] = ErNormalization.semanticScholarAuthor(raw)
  }

  /** dblp person key `<normalized name>|<homonym number>`; only defined with a homonym number. */
  case object DblpPerson extends IdScheme("dblp-person", IdFamily.Person, false) {
    def normalize(raw: String): Either[String, String] =
      ErNormalization.homonymNumber(raw) match {
        case None => Left(s"no dblp homonym number in '$raw'")
        case Some(n) =>
          val key = ErNormalization.parseName(raw).key
          if (key.isEmpty) Left(s"no name in '$raw'") else Right(s"$key|$n")
      }
  }
  case object Doi extends IdScheme("doi", IdFamily.Work, true) {
    def normalize(raw: String): Either[String, String] = ErNormalization.doi(raw)
  }
  case object Arxiv extends IdScheme("arxiv", IdFamily.Work, true) {
    def normalize(raw: String): Either[String, String] = Identifiers.arxiv(raw)
  }
  case object OpenAlexWork extends IdScheme("openalex-work", IdFamily.Work, false) {
    def normalize(raw: String): Either[String, String] = Identifiers.openAlexWork(raw)
  }
  case object SemanticScholarPaper extends IdScheme("s2-paper", IdFamily.Work, false) {
    def normalize(raw: String): Either[String, String] = ErNormalization.semanticScholarPaper(raw)
  }
  case object RepositoryUrl extends IdScheme("repository-url", IdFamily.Work, false) {
    def normalize(raw: String): Either[String, String] = ErNormalization.repositoryUrl(raw)
  }

  val all: Vector[IdScheme] = Vector(
    Orcid,
    OpenAlexAuthor,
    SemanticScholarAuthor,
    DblpPerson,
    Doi,
    Arxiv,
    OpenAlexWork,
    SemanticScholarPaper,
    RepositoryUrl
  )
}

/**
 * The normalized identifiers of one entity, per scheme. Values that fail normalization are kept in
 * `invalid` (scheme token and raw value) so they can be audited; they never take part in a match.
 */
final case class IdSet(values: Map[IdScheme, Set[String]], invalid: Vector[(String, String)]) {
  def get(scheme: IdScheme): Set[String] = values.getOrElse(scheme, Set.empty)

  def add(scheme: IdScheme, raw: Option[String]): IdSet = raw match {
    case None => this
    case Some(r) =>
      scheme.normalize(r) match {
        case Right(n) => IdSet(values.updated(scheme, get(scheme) + n), invalid)
        case Left(_)  => IdSet(values, invalid :+ (scheme.token -> r))
      }
  }

  /** Adds an already normalized value (for example a J06 flag-derived or core-normalized ID). */
  def addNormalized(scheme: IdScheme, normalized: String): IdSet =
    IdSet(values.updated(scheme, get(scheme) + normalized), invalid)
}

object IdSet {
  val empty: IdSet = IdSet(Map.empty, Vector.empty)
}

/** The result of comparing two IdSets, scheme by scheme (schemes sorted by token). */
final case class IdComparison(agreements: Vector[IdScheme], disagreements: Vector[IdScheme]) {
  def authoritativeAgreements: Vector[IdScheme] = agreements.filter(_.authoritative)
  def authoritativeDisagreements: Vector[IdScheme] = disagreements.filter(_.authoritative)
  def sourceAgreements: Vector[IdScheme] = agreements.filterNot(_.authoritative)
  def sourceDisagreements: Vector[IdScheme] = disagreements.filterNot(_.authoritative)

  /** Authoritative identifiers disagree: the pair is a CONFLICT and is never merged. */
  def hasAuthoritativeConflict: Boolean = authoritativeDisagreements.nonEmpty

  def merge(other: IdComparison): IdComparison =
    IdComparison(
      (agreements ++ other.agreements).distinct.sortBy(_.token),
      (disagreements ++ other.disagreements).distinct.sortBy(_.token)
    )
}

object IdComparison {
  val none: IdComparison = IdComparison(Vector.empty, Vector.empty)
}

/**
 * Exact identifier rules (version `er-exact-id-rules-v1`).
 *
 * For each scheme of the requested family that both sides carry: the scheme **agrees** when the two
 * value sets share a value, and **disagrees** when they share none. A scheme that only one side (or
 * neither side) carries gives no evidence. One side with several values for one scheme agrees if
 * any value is shared (sources sometimes list a preprint and a published DOI).
 */
object ExactIds {
  val Version = "er-exact-id-rules-v1"

  def compare(a: IdSet, b: IdSet, family: IdFamily): IdComparison = {
    val schemes = IdScheme.all.filter(_.family == family).sortBy(_.token)
    val both = schemes.filter(s => a.get(s).nonEmpty && b.get(s).nonEmpty)
    val (agree, disagree) = both.partition(s => a.get(s).intersect(b.get(s)).nonEmpty)
    IdComparison(agree, disagree)
  }
}
