package scholarchain.rag.render

/**
 * A rendering template. `id` is the template version: it is the `textFormatVersion` storage records
 * and the `schema=` segment of the text object key, so changing a template's output means a new ID
 * (and, because storage refuses different text under an existing key, a new index version).
 */
sealed abstract class DocumentTemplate(
    val id: String,
    val documentType: String,
    val index: String,
    val kindPhrase: String
)

object DocumentTemplate {

  /** `RESEARCHER_PROFILE` rows into `researcher-profile-v1`. */
  case object ResearcherProfile
      extends DocumentTemplate(
        "researcher-profile-text-v1",
        DocumentTypes.ResearcherProfile,
        "researcher-profile-v1",
        "Researcher profile"
      )

  /** `COMMUNITY` rows into `collaboration-community-v1`. */
  case object Community
      extends DocumentTemplate(
        "collaboration-community-text-v1",
        DocumentTypes.Community,
        "collaboration-community-v1",
        "Collaboration community"
      )

  /** `COLLABORATION_PATH` rows into `collaboration-path-v1`. */
  case object CollaborationPath
      extends DocumentTemplate(
        "collaboration-path-text-v1",
        DocumentTypes.CollaborationPath,
        "collaboration-path-v1",
        "Collaboration path"
      )

  /** `WORK` rows without a permitted abstract: title and venue, into `paper-abstract-v1`. */
  case object PaperTitleVenue
      extends DocumentTemplate(
        "paper-title-venue-text-v1",
        DocumentTypes.Work,
        "paper-abstract-v1",
        "Paper"
      )

  /** `WORK` rows with a permitted abstract: one document per abstract chunk. */
  case object PaperAbstract
      extends DocumentTemplate(
        "paper-abstract-text-v1",
        DocumentTypes.Work,
        "paper-abstract-v1",
        "Paper abstract"
      )

  /** `INSTITUTION` rows into `topic-institution-summary-v1` (institution level only). */
  case object InstitutionSummary
      extends DocumentTemplate(
        "institution-summary-text-v1",
        DocumentTypes.Institution,
        "topic-institution-summary-v1",
        "Institution"
      )

  val values: Vector[DocumentTemplate] =
    Vector(
      ResearcherProfile,
      Community,
      CollaborationPath,
      PaperTitleVenue,
      PaperAbstract,
      InstitutionSummary
    )

  def byId(id: String): Option[DocumentTemplate] = values.find(_.id == id)
}

/**
 * The document types this module renders (the Spark `summaryKind` values) and the one logical index
 * each belongs to. Storage's `s3vectors.indexes.<index>.document-types` configuration must route
 * exactly these (checked by `RagSettings.crossCheck`).
 */
object DocumentTypes {
  val ResearcherProfile = "RESEARCHER_PROFILE"
  val Community = "COMMUNITY"
  val CollaborationPath = "COLLABORATION_PATH"
  val Work = "WORK"

  /**
   * Institution-level summaries (Spark emits them from run 9f597a61 on, one per institution and
   * window): `name` (untrusted), `countryCode` (omitted when null), `sourceNamespace`, `sourceKey`,
   * and `sourceDataset`, each citing the `institutions` table (`sourceDataset` cites the column
   * `provenance.sourceDataset`).
   */
  val Institution = "INSTITUTION"

  val indexOf: Map[String, String] = Map(
    ResearcherProfile -> "researcher-profile-v1",
    Community -> "collaboration-community-v1",
    CollaborationPath -> "collaboration-path-v1",
    Work -> "paper-abstract-v1",
    Institution -> "topic-institution-summary-v1"
  )

  def forIndex(index: String): Vector[String] =
    indexOf.toVector.collect { case (t, i) if i == index => t }.sorted
}
