package scholarchain.er.normalization

import java.util.Locale
import java.util.regex.{Matcher, Pattern}

import scholarchain.core.{Doi, IdentifierText}
import scholarchain.core.normalization.{Identifiers, TextNormalization}

/**
 * Entity-resolution normalization (version [[ErNormalization.Version]]). It builds on core's
 * `TextNormalization` (`hadoop-normalization-v2`) and `Identifiers` (`hadoop-identifiers-v1`) and
 * adds only what core lacks. Nothing here copies a core rule; every key is produced by a core
 * function after the additions below.
 *
 *   - Title markup: [[stripTitleMarkup]] removes XML/HTML/MathML tags, decodes HTML entities, and
 *     removes TeX math delimiters, BibTeX case braces, TeX font and emphasis commands, and the
 *     backslash of other TeX commands. [[titleKey]] then applies core
 *     `TextNormalization.normalizeTitle` (Unicode NFKC, default-ignorable removal, accent
 *     stripping, lowercase, punctuation to space, whitespace collapse).
 *   - Name order and initials: [[parseName]] (on NFKC text without default-ignorables since
 *     `er-normalization-v2`) turns `Family, Given` into `Given Family`, drops a trailing
 *     generational suffix (`Jr`, `Sr`, `II`, `III`, `IV`), expands an all-capital given token of
 *     two or three letters (`JR Smith`) into initials, and then applies core
 *     `TextNormalization.normalizeName` (which also drops a dblp homonym number). The family name
 *     is the last token; initials are the first letters of the given-name tokens.
 *   - DOI prefixes: [[doi]] cleans the text with core `IdentifierText.clean` (invisible characters
 *     removed, edge spaces stripped, since `er-normalization-v2`), also strips `doi ` and `DOI: `
 *     with a space, and `https://www.doi.org/` style hosts, then delegates to core `Doi.normalize`.
 *   - Semantic Scholar IDs (core has none): [[semanticScholarPaper]] and [[semanticScholarAuthor]],
 *     on text cleaned by core `IdentifierText.clean` (since `er-normalization-v2`).
 *   - Repository URLs (core has none): [[repositoryUrl]].
 *
 * Every function is pure and deterministic (`Locale.ROOT`, no clock, no shared mutable state).
 */
object ErNormalization {
  val Version = "er-normalization-v2"

  /** The core normalization versions this version builds on (recorded in provenance). */
  val BuildsOn: Vector[String] = Vector(TextNormalization.Version, Identifiers.Version)

  // ---- titles

  /** Inline tags join their neighbours (`H<sub>2</sub>O` gives `H2O`); other tags separate. */
  private val InlineTags: Set[String] =
    Set("i", "b", "em", "strong", "sub", "sup", "span", "scp", "tt", "u", "small", "a")
  private val Tag = Pattern.compile("</?\\s*([A-Za-z][A-Za-z0-9:_-]*)[^<>]{0,500}>")
  private val NumericEntity = Pattern.compile("&#([xX]?)([0-9A-Fa-f]{1,6});")
  private val NamedEntities: Vector[(String, String)] = Vector(
    "&lt;" -> "<",
    "&gt;" -> ">",
    "&quot;" -> "\"",
    "&apos;" -> "'",
    "&nbsp;" -> " ",
    "&ndash;" -> "-",
    "&mdash;" -> "-",
    "&amp;" -> "&"
  )
  private val TexCommand = Pattern.compile("\\\\([A-Za-z]+)\\s*")

  /** TeX font and emphasis commands: removed with their name (their argument stays). */
  private val TexFormatting: Set[String] = Set(
    "emph",
    "textit",
    "textbf",
    "textsc",
    "texttt",
    "textrm",
    "textsf",
    "textup",
    "mathrm",
    "mathbf",
    "mathit",
    "mathcal",
    "mathbb",
    "mathsf",
    "mathtt",
    "it",
    "bf",
    "em",
    "rm",
    "sc",
    "tt",
    "sf"
  )

  /** Removes the local part of a tag name (`mml:mi` gives `mi`). */
  private def localName(tag: String): String = {
    val c = tag.lastIndexOf(':')
    (if (c >= 0) tag.substring(c + 1) else tag).toLowerCase(Locale.ROOT)
  }

  private def replaceAll(p: Pattern, text: String)(f: Matcher => String): String = {
    val m = p.matcher(text)
    val sb = new java.lang.StringBuilder(text.length)
    var last = 0
    while (m.find()) {
      sb.append(text, last, m.start())
      sb.append(f(m))
      last = m.end()
    }
    sb.append(text, last, text.length)
    sb.toString
  }

  private def decodeEntities(text: String): String = {
    val numeric = replaceAll(NumericEntity, text) { m =>
      val radix = if (m.group(1).isEmpty) 10 else 16
      val digits = m.group(2)
      val valid = radix == 16 || digits.forall(c => c >= '0' && c <= '9')
      if (!valid) m.group(0)
      else {
        val cp = Integer.parseInt(digits, radix)
        if (Character.isValidCodePoint(cp)) new String(Character.toChars(cp)) else m.group(0)
      }
    }
    // `&amp;` is decoded last so that `&amp;lt;` becomes the text `&lt;`, not `<`.
    NamedEntities.foldLeft(numeric) { case (t, (entity, value)) => t.replace(entity, value) }
  }

  /**
   * The title text without markup. Tags are removed first (so an entity-encoded `&lt;i&gt;` stays
   * text), then entities are decoded, then TeX: `$` delimiters and `{`/`}` are removed, a font or
   * emphasis command (`\emph`, `\textbf`, `\mathrm`, ...) is removed, and any other command keeps
   * its name (`$\alpha$-shapes` gives `alpha-shapes`). Null gives "".
   */
  def stripTitleMarkup(raw: String): String =
    if (raw == null) ""
    else {
      val noTags = replaceAll(Tag, raw) { m =>
        if (InlineTags.contains(localName(m.group(1)))) "" else " "
      }
      val decoded = decodeEntities(noTags)
      val noCommands = replaceAll(TexCommand, decoded) { m =>
        if (TexFormatting.contains(m.group(1))) "" else m.group(1)
      }
      noCommands.replace("$", "").replace("{", "").replace("}", "")
    }

  /** The matching key of a title: markup removed, then core `normalizeTitle`. */
  def titleKey(raw: String): String = TextNormalization.normalizeTitle(stripTitleMarkup(raw))

  /** The distinct tokens of a title key. */
  def titleTokens(raw: String): Set[String] =
    titleKey(raw).split(' ').iterator.filter(_.nonEmpty).toSet

  // ---- names

  /**
   * A personal name in `Given Family` order. `givenNames` are the normalized given-name tokens (an
   * initial is a one-letter token); `family` is the last normalized token; `key` is the full
   * order-normalized name key.
   */
  final case class ParsedName(givenNames: Vector[String], family: String, key: String) {
    def initials: String = givenNames.map(_.take(1)).mkString

    def isEmpty: Boolean = family.isEmpty

    /** True when the first given-name token is a bare initial (`j smith`). */
    def firstGivenIsInitial: Boolean = givenNames.headOption.exists(_.length == 1)

    /** The key with every given-name token reduced to its initial (`j r smith`). */
    def abbreviatedKey: String =
      (givenNames.map(_.take(1)) :+ family).filter(_.nonEmpty).mkString(" ")
  }

  private val Suffixes: Set[String] = Set("jr", "sr", "ii", "iii", "iv")
  private val CapitalInitials = Pattern.compile("^[A-Z]{2,3}$")

  private def isSuffix(token: String): Boolean =
    Suffixes.contains(TextNormalization.normalizeName(token).replace(" ", ""))

  /** Splits `JR` into `J R` (only an all-capital token of two or three letters). */
  private def expandCapitalInitials(givenPart: String): String =
    givenPart
      .split(' ')
      .iterator
      .map(t => if (CapitalInitials.matcher(t).matches()) t.toCharArray.mkString(" ") else t)
      .mkString(" ")

  /**
   * Parses a raw author name. Rules, in order: core `removeDefaultIgnorables` then core `collapse`
   * (NFKC, since `er-normalization-v2`, so that fullwidth or mathematical letters such as `ＪＲ` and
   * `𝐉𝐑` reach the capital-initial rule as `JR`, and a fullwidth comma is a comma); a trailing
   * homonym number is kept for core to drop; one comma means `Family, Given` unless the part after
   * the comma is a suffix, and `Family, Given, Suffix` is accepted too; suffix tokens at the end
   * are dropped; capital-initial tokens of the given part are expanded; core `normalizeName` gives
   * the tokens. A name with no letters or digits gives an empty result.
   */
  def parseName(raw: String): ParsedName = {
    val cleaned =
      TextNormalization.collapse(
        TextNormalization.removeDefaultIgnorables(Option(raw).getOrElse(""))
      )
    val homonym = TextNormalization.homonymNumber(cleaned)
    val withoutHomonym = homonym.fold(cleaned)(h => cleaned.dropRight(h.length).trim)
    val commaParts = withoutHomonym.split(',').map(_.trim).filter(_.nonEmpty).toVector
    val (givenPart, familyPart) = commaParts match {
      case Vector(family, givenNames) if !isSuffix(givenNames)    => (givenNames, family)
      case Vector(whole, suffix) if isSuffix(suffix)              => splitGivenFamily(whole)
      case Vector(family, givenNames, suffix) if isSuffix(suffix) => (givenNames, family)
      case _ => splitGivenFamily(commaParts.mkString(" "))
    }
    val ordered = (expandCapitalInitials(givenPart) + " " + familyPart).trim
    val tokens = TextNormalization
      .normalizeName(ordered)
      .split(' ')
      .toVector
      .filter(_.nonEmpty)
    val noSuffix = tokens.reverse.dropWhile(t => Suffixes.contains(t)).reverse
    noSuffix match {
      case Vector() => ParsedName(Vector.empty, "", "")
      case ts       => ParsedName(ts.init, ts.last, ts.mkString(" "))
    }
  }

  private def splitGivenFamily(whole: String): (String, String) = {
    val ts = whole.split(' ').toVector.filter(_.nonEmpty)
    val kept = ts.reverse.dropWhile(isSuffix).reverse
    if (kept.isEmpty) ("", "") else (kept.init.mkString(" "), kept.last)
  }

  /** The dblp homonym number of a raw name, if any (core rule, re-exported for the ID scheme). */
  def homonymNumber(raw: String): Option[String] = TextNormalization.homonymNumber(raw)

  // ---- DOIs

  private val ExtraDoiPrefixes: Vector[String] = Vector(
    "https://www.doi.org/",
    "http://www.doi.org/",
    "doi.org/",
    "doi: ",
    "doi "
  )

  /** A DOI with the extra prefixes above removed, then core `Doi.normalize`. */
  def doi(raw: String): Either[String, String] =
    if (raw == null) Left("DOI is empty")
    else
      Doi.normalize(
        IdentifierText.clean(Identifiers.stripPrefix(IdentifierText.clean(raw), ExtraDoiPrefixes))
      )

  // ---- Semantic Scholar

  private val S2PaperHex = Pattern.compile("^[0-9a-f]{40}$")
  private val S2CorpusId = Pattern.compile("^corpusid:\\s*([0-9]+)$", Pattern.CASE_INSENSITIVE)
  private val S2PaperUrl =
    Pattern.compile(
      "^https?://(?:www\\.|api\\.)?semanticscholar\\.org/(?:graph/v1/)?paper/(?:[^/?#]*/)?" +
        "([0-9A-Fa-f]{40})/?(?:[?#].*)?$",
      Pattern.CASE_INSENSITIVE
    )
  private val S2AuthorUrl =
    Pattern.compile(
      "^https?://(?:www\\.)?semanticscholar\\.org/author/(?:[^/?#]*/)?([0-9]+)/?(?:[?#].*)?$",
      Pattern.CASE_INSENSITIVE
    )
  private val Digits = Pattern.compile("^[0-9]+$")

  /**
   * A Semantic Scholar paper ID: the 40-hex paper SHA (lowercased, from a bare ID or a
   * semanticscholar.org paper URL) or a corpus ID written `CorpusId:<digits>`, normalized to
   * `corpusid:<digits>` without leading zeros. The two forms are different keys.
   */
  def semanticScholarPaper(raw: String): Either[String, String] =
    if (raw == null || IdentifierText.clean(raw).isEmpty) Left("Semantic Scholar paper ID is empty")
    else {
      val t = IdentifierText.clean(raw)
      val url = S2PaperUrl.matcher(t)
      val corpus = S2CorpusId.matcher(t)
      if (url.matches()) Right(url.group(1).toLowerCase(Locale.ROOT))
      else if (corpus.matches()) Right("corpusid:" + BigInt(corpus.group(1)).toString)
      else {
        val lower = t.toLowerCase(Locale.ROOT)
        if (S2PaperHex.matcher(lower).matches()) Right(lower)
        else Left(s"not a Semantic Scholar paper ID: '$raw'")
      }
    }

  /** A Semantic Scholar author ID: digits, from a bare ID or an author URL; no leading zeros. */
  def semanticScholarAuthor(raw: String): Either[String, String] =
    if (raw == null || IdentifierText.clean(raw).isEmpty)
      Left("Semantic Scholar author ID is empty")
    else {
      val t = IdentifierText.clean(raw)
      val url = S2AuthorUrl.matcher(t)
      val digits =
        if (url.matches()) Some(url.group(1)) else Some(t).filter(Digits.matcher(_).matches())
      digits match {
        case Some(d) => Right(BigInt(d).toString)
        case None    => Left(s"not a Semantic Scholar author ID: '$raw'")
      }
    }

  // ---- repository URLs

  /** Code hosts whose `owner/repository` path is a stable repository identity. */
  val RepositoryHosts: Set[String] =
    Set("github.com", "gitlab.com", "bitbucket.org", "codeberg.org")

  private val RepoUrl =
    Pattern.compile(
      "^(?:git\\+)?(?:https?://|git://|ssh://git@)?(?:www\\.)?([A-Za-z0-9.-]+)[/:]" +
        "([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\\.git)?(?:/.*)?(?:[?#].*)?$"
    )
  private val ScpForm = Pattern.compile("^git@([A-Za-z0-9.-]+):(.+)$")

  /**
   * A stable repository key `host/owner/repository`: scheme, `www.`, `git@` and `.git` removed,
   * host lowercased, owner and repository lowercased (the listed hosts treat them
   * case-insensitively), any deeper path (`/tree/main/src`), query, or fragment dropped. Only the
   * hosts in [[RepositoryHosts]] are accepted; any other URL is not a stable repository identity.
   */
  def repositoryUrl(raw: String): Either[String, String] =
    if (raw == null || raw.trim.isEmpty) Left("repository URL is empty")
    else {
      val t0 = raw.trim
      val scp = ScpForm.matcher(t0)
      val t = if (scp.matches()) s"https://${scp.group(1)}/${scp.group(2)}" else t0
      val m = RepoUrl.matcher(t)
      if (!m.matches()) Left(s"not a repository URL: '$raw'")
      else {
        val host = m.group(1).toLowerCase(Locale.ROOT)
        val owner = m.group(2).toLowerCase(Locale.ROOT)
        val repo = m.group(3).toLowerCase(Locale.ROOT)
        if (!RepositoryHosts.contains(host)) Left(s"not a stable repository host: '$host'")
        else if (repo.isEmpty || repo == "." || repo == "..") Left(s"no repository in '$raw'")
        else Right(s"$host/$owner/$repo")
      }
    }
}
