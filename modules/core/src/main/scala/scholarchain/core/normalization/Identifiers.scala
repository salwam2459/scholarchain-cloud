package scholarchain.core.normalization

import java.util.Locale
import java.util.regex.Pattern

import scholarchain.core.{Doi, IdentifierText, Orcid, WorkId, WorkIdNamespace}

/**
 * Exact-identifier schemes and their join-key normalization (version [[Identifiers.Version]]),
 * shared by the Hadoop stage and entity resolution. Moved unchanged from the Phase 4 Hadoop module,
 * including the version string and the scheme tokens, so Phase 4 index keys are reproducible. The
 * value of an index key is always the normalized form below, so two spellings of one identifier
 * meet in one reducer.
 *
 *   - `doi`: core's [[Doi.normalize]] (resolver and `doi:` prefixes stripped, trimmed, lowercased;
 *     must start with `10.` and contain `/`).
 *   - `arxiv`: an `arXiv:` prefix or an arxiv.org abs/pdf URL is stripped, the text is lowercased,
 *     and a trailing version (`v2`) is removed, so `arXiv:2101.00001v2` and `2101.00001` agree.
 *   - `openalex-work` and `openalex-author`: the `https://openalex.org/` prefix (either scheme) is
 *     stripped and the ID is uppercased (`W123`, `A123`); it must be one letter followed by digits.
 *   - `orcid`: core's [[Orcid.normalize]] (check digit verified).
 *   - `dblp-key`: core's work-ID normalization of the dblp key (trimmed).
 *
 * Every scheme except `dblp-key` first applies core's identifier hygiene
 * ([[scholarchain.core.IdentifierText]], Phase 11 repair 01) where the list above says "trimmed" or
 * "stripped": default-ignorable code points (U+200B, U+00AD, U+FEFF, ...) are removed and leading
 * and trailing ASCII and Unicode spaces are stripped; a non-ASCII space left inside the value is
 * refused. dblp keys are exact source keys and are only trimmed, so keys that differ by an
 * invisible character stay different works (R-UNI-2). The version string is unchanged because every
 * identifier free of those characters normalizes exactly as before; only noisy spellings that used
 * to give a second, distinct key now give the clean key or `Left`.
 *
 * Semantic Scholar, PubMed, and MAG IDs are not selected sources in Phase 4; PubMed and MAG IDs are
 * kept in the source extras but not indexed.
 */
object Identifiers {
  val Version = "hadoop-identifiers-v1"

  val Doi_ = "doi"
  val Arxiv = "arxiv"
  val OpenAlexWork = "openalex-work"
  val OpenAlexAuthor = "openalex-author"
  val OrcidScheme = "orcid"
  val DblpKey = "dblp-key"

  /** Schemes that identify a work (one per work per source; more is a conflict). */
  val WorkSchemes: Set[String] = Set(Doi_, Arxiv, OpenAlexWork, DblpKey)

  /** Schemes that identify a person (many mentions may legitimately share one). */
  val PersonSchemes: Set[String] = Set(OrcidScheme, OpenAlexAuthor)

  val all: Vector[String] = Vector(Doi_, Arxiv, OpenAlexWork, OpenAlexAuthor, OrcidScheme, DblpKey)

  private val ArxivUrl =
    Pattern.compile(
      "^https?://(?:www\\.)?arxiv\\.org/(?:abs|pdf)/(.+?)(?:\\.pdf)?$",
      Pattern.CASE_INSENSITIVE
    )
  private val ArxivVersion = Pattern.compile("v[0-9]+$")
  private val ArxivShape =
    Pattern.compile("^(?:[0-9]{4}\\.[0-9]{4,5}|[a-z-]+(?:\\.[a-z]{2})?/[0-9]{7})$")
  private val OpenAlexShape = Pattern.compile("^[WA][0-9]+$")

  /** Strips the first matching prefix, ignoring case. */
  def stripPrefix(value: String, prefixes: Vector[String]): String =
    prefixes
      .find(p => value.regionMatches(true, 0, p, 0, p.length))
      .map(p => value.substring(p.length))
      .getOrElse(value)

  def doi(raw: String): Either[String, String] = Doi.normalize(raw)

  def arxiv(raw: String): Either[String, String] =
    if (raw == null || raw.trim.isEmpty) Left("arXiv ID is empty")
    else {
      val t = IdentifierText.clean(raw)
      val m = ArxivUrl.matcher(t)
      val bare = if (m.matches()) m.group(1) else stripPrefix(t, Vector("arxiv:"))
      val lower = IdentifierText.clean(bare).toLowerCase(Locale.ROOT)
      val noVersion = ArxivVersion.matcher(lower).replaceAll("")
      if (ArxivShape.matcher(noVersion).matches()) Right(noVersion)
      else Left(s"not an arXiv identifier: '$raw'")
    }

  private def openAlex(raw: String, letter: Char): Either[String, String] =
    if (raw == null || raw.trim.isEmpty) Left("OpenAlex ID is empty")
    else {
      val t = stripPrefix(
        IdentifierText.clean(raw),
        Vector("https://openalex.org/", "http://openalex.org/")
      )
      val u = IdentifierText.clean(t).toUpperCase(Locale.ROOT)
      if (OpenAlexShape.matcher(u).matches() && u.charAt(0) == letter) Right(u)
      else Left(s"not an OpenAlex ${if (letter == 'W') "work" else "author"} ID: '$raw'")
    }

  def openAlexWork(raw: String): Either[String, String] = openAlex(raw, 'W')
  def openAlexAuthor(raw: String): Either[String, String] = openAlex(raw, 'A')
  def orcid(raw: String): Either[String, String] = Orcid.normalize(raw)
  def dblpKey(raw: String): Either[String, String] = WorkId.normalize(WorkIdNamespace.DblpKey, raw)

  def normalize(scheme: String, raw: String): Either[String, String] = scheme match {
    case Doi_           => doi(raw)
    case Arxiv          => arxiv(raw)
    case OpenAlexWork   => openAlexWork(raw)
    case OpenAlexAuthor => openAlexAuthor(raw)
    case OrcidScheme    => orcid(raw)
    case DblpKey        => dblpKey(raw)
    case other          => Left(s"unknown identifier scheme '$other'")
  }

  /** The index key of an identifier: `<scheme>|<normalized value>`. */
  def key(scheme: String, normalized: String): String = s"$scheme|$normalized"
}
