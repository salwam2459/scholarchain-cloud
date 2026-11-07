package scholarchain.core.normalization

import java.text.Normalizer
import java.util.Locale
import java.util.regex.Pattern

import scholarchain.core.{Doi, Orcid}

/**
 * Text normalization and key functions shared by the Hadoop stage and entity resolution (version
 * [[TextNormalization.Version]]). Moved unchanged from the Phase 4 Hadoop module, including the
 * version string, so blocking keys and name keys written in Phase 4 are reproducible. Every
 * function is pure and deterministic: no locale other than `Locale.ROOT`, no clock, no randomness,
 * and no shared mutable state.
 *
 * Rules (version `hadoop-normalization-v2`; v2 differs from v1 only in the removal of
 * default-ignorable characters from keys, described under `normalizeName`):
 *
 *   - `clean`: Unicode NFC (canonical, lossless), then every run of whitespace (including line
 *     breaks inside multiline XML text) becomes one space, then trim. Used for every stored source
 *     value (titles, raw author names, venue names, keys), so no character is folded away.
 *   - `collapse`: like `clean` but with NFKC (compatibility folding: ligatures, mathematical
 *     letters, superscripts). Used only to build matching keys, never for stored source text.
 *   - `normalizeName`: `collapse`, drop a trailing dblp homonym number (a space and exactly four
 *     digits, as in `Wei Wang 0001`), **remove** default-ignorable characters (every format
 *     character, Unicode category Cf, such as U+200B zero width space, U+200C and U+200D zero width
 *     non-joiner and joiner, U+2060 word joiner, U+00AD soft hyphen, U+FEFF BOM, and the bidi
 *     controls; plus the Hangul fillers, the Mongolian free variation selectors, U+034F, U+17B4,
 *     U+17B5, the variation selectors, and the tag characters), so that they never split a token
 *     (`Syn<U+200B>th` gives `synth`), strip combining marks after NFD (`Müller` gives `muller`),
 *     lowercase with `Locale.ROOT`, turn every character that is not a letter or a digit into a
 *     space, collapse spaces. The raw name, with its homonym number, is always kept next to it.
 *   - `normalizeTitle`: `collapse`, remove default-ignorable characters (as above, so
 *     `Ef<U+00AD>ficient` gives `efficient`), strip combining marks, lowercase, turn every
 *     character that is not a letter or a digit into a space, collapse spaces.
 *   - Known limit D3 (accepted): every `\p{M}` is stripped after NFD, including the vowel signs of
 *     Indic scripts, so some distinct Devanagari names share a key.
 *   - `venueSourceKey`: the first two `/`-separated segments of a dblp record key that has at least
 *     three segments (`conf/kdd/Smith19` gives `conf/kdd`), otherwise none.
 *   - `doiFromLink` / `arxivFromLink`: a DOI from a `doi.org` resolver link, or an arXiv ID from an
 *     `arxiv.org/abs/` link. DOIs are normalized by core's [[Doi.normalize]].
 *
 * Results depend on the Unicode tables of the JVM (NFKC, NFD, and the `\p{..}` classes); every
 * stage runs on the Java release pinned by the build.
 */
object TextNormalization {

  val Version = "hadoop-normalization-v2"

  private val Whitespace = Pattern.compile("\\s+")
  private val CombiningMarks = Pattern.compile("\\p{M}+")

  /**
   * Default-ignorable code points: removed from keys (never turned into a space). Category Cf plus
   * the non-Cf default-ignorables of Unicode (Hangul fillers, U+034F, U+17B4, U+17B5, Mongolian
   * free variation selectors, variation selectors, and the tag block).
   */
  private val DefaultIgnorable = Pattern.compile(
    "[\\p{Cf}\\u115F\\u1160\\u3164\\uFFA0\\u034F\\u17B4\\u17B5\\u180B-\\u180F" +
      "\\uFE00-\\uFE0F\\x{E0000}-\\x{E0FFF}]+"
  )
  private val NonAlphanumeric = Pattern.compile("[^\\p{L}\\p{N}]+")
  private val HomonymSuffix = Pattern.compile(" [0-9]{4}$")
  private val DoiLink =
    Pattern.compile("^https?://(?:dx\\.)?doi\\.org/(.+)$", Pattern.CASE_INSENSITIVE)
  private val ArxivLink =
    Pattern.compile("^https?://(?:www\\.)?arxiv\\.org/abs/([^?#]+)$", Pattern.CASE_INSENSITIVE)

  private def squeeze(text: String, form: Normalizer.Form): String =
    if (text == null) ""
    else Whitespace.matcher(Normalizer.normalize(text, form)).replaceAll(" ").trim

  /** NFC, whitespace runs to one space, trimmed (lossless). Null becomes the empty string. */
  def clean(text: String): String = squeeze(text, Normalizer.Form.NFC)

  /** NFKC, whitespace runs to one space, trimmed (for keys only). Null becomes "". */
  def collapse(text: String): String = squeeze(text, Normalizer.Form.NFKC)

  /** Removes default-ignorable characters, so that they never split a token. */
  def removeDefaultIgnorables(text: String): String =
    DefaultIgnorable.matcher(text).replaceAll("")

  private def foldToKey(text: String): String = {
    val noMarks =
      CombiningMarks
        .matcher(Normalizer.normalize(removeDefaultIgnorables(text), Normalizer.Form.NFD))
        .replaceAll("")
    NonAlphanumeric.matcher(noMarks.toLowerCase(Locale.ROOT)).replaceAll(" ").trim
  }

  /** The dblp homonym number of a raw author name (`0001` in `Wei Wang 0001`), if any. */
  def homonymNumber(rawName: String): Option[String] = {
    val c = clean(rawName)
    val m = HomonymSuffix.matcher(c)
    if (m.find()) Some(c.substring(m.start() + 1)) else None
  }

  def normalizeName(rawName: String): String =
    foldToKey(HomonymSuffix.matcher(collapse(rawName)).replaceAll(""))

  def normalizeTitle(rawTitle: String): String = foldToKey(collapse(rawTitle))

  /** `conf/kdd` for `conf/kdd/Smith19`; None for keys with fewer than three segments. */
  def venueSourceKey(dblpKey: String): Option[String] = {
    val parts = clean(dblpKey).split('/')
    if (parts.length >= 3 && parts(0).nonEmpty && parts(1).nonEmpty)
      Some(s"${parts(0)}/${parts(1)}")
    else None
  }

  /** True when the record key starts with one of the prefixes (an empty list selects every key). */
  def keyHasPrefix(dblpKey: String, prefixes: Vector[String]): Boolean =
    prefixes.isEmpty || prefixes.exists(p => dblpKey.startsWith(p))

  /** The DOI behind a doi.org link: Right(None) when the link is not a DOI link. */
  def doiFromLink(link: String): Either[String, Option[String]] = {
    val m = DoiLink.matcher(clean(link))
    if (!m.matches()) Right(None) else Doi.normalize(m.group(1)).map(Some(_))
  }

  /** The arXiv ID behind an arxiv.org/abs/ link, if the link is one. */
  def arxivFromLink(link: String): Option[String] = {
    val m = ArxivLink.matcher(clean(link))
    if (m.matches()) Some(m.group(1).trim).filter(_.nonEmpty) else None
  }

  /** A normalized ORCID iD, or Left when the attribute is not a valid iD. */
  def orcid(raw: String): Either[String, String] = Orcid.normalize(raw)

  /** A four-digit year, or Left with the reason. */
  def year(raw: String): Either[String, Int] = {
    val c = clean(raw)
    if (c.length == 4 && c.forall(ch => ch >= '0' && ch <= '9')) Right(c.toInt)
    else Left(s"not a four-digit year: '$c'")
  }
}
