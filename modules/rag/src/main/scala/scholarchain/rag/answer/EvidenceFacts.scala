package scholarchain.rag.answer

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

import scala.util.Try

import scholarchain.core.{EvidenceItem, StableId}

/**
 * The facts a `graph-evidence-v1` (or `identity-evidence-v1`) source URI binds: its scheme, path
 * segments, and query parameters, URL-decoded. These URIs are written by the graph agents and the
 * evidence builder from typed store reads, and the evidence ID binds them, so a parameter is a
 * stored fact (for example a ranking position, an edge's endpoints and joint count, a component
 * size). Malformed parts are skipped, never guessed.
 */
final case class SourceUriFacts(
    scheme: String,
    segments: Vector[String],
    params: Map[String, String]
) {
  def param(k: String): Option[String] = params.get(k)
  def long(k: String): Option[Long] = params.get(k).flatMap(_.toLongOption)
}

object SourceUriFacts {
  private def dec(s: String): String =
    Try(URLDecoder.decode(s, StandardCharsets.UTF_8)).getOrElse(s)

  def of(uri: String): SourceUriFacts = {
    val u = Option(uri).getOrElse("")
    val colon = u.indexOf(':')
    val scheme = if (colon < 0) "" else u.substring(0, colon)
    val rest = if (colon < 0) u else u.substring(colon + 1)
    val q = rest.indexOf('?')
    val path = if (q < 0) rest else rest.substring(0, q)
    val query = if (q < 0) "" else rest.substring(q + 1)
    val params = query
      .split('&')
      .toVector
      .filter(_.nonEmpty)
      .flatMap { kv =>
        val i = kv.indexOf('=')
        if (i <= 0) None else Some(dec(kv.substring(0, i)) -> dec(kv.substring(i + 1)))
      }
    // a repeated key is not a stored fact; drop it rather than choose
    val grouped = params.groupBy(_._1).collect { case (k, Vector((_, v))) => k -> v }
    SourceUriFacts(scheme, path.split('/').toVector.filter(_.nonEmpty).map(dec), grouped)
  }

  def ofItem(i: EvidenceItem): SourceUriFacts = of(i.sourceUri)

  /** True for a ranking-position METRIC item (`serving:<table>/rankings/<METRIC>?...`). */
  def isRanking(i: EvidenceItem): Boolean = ofItem(i).segments.contains("rankings")

  /** The two endpoints of a COAUTHOR_EDGE item (graph or cross-community edge). */
  def edgeEndpoints(i: EvidenceItem): Option[Set[String]] = {
    val f = ofItem(i)
    for (a <- f.param("researcherA"); b <- f.param("researcherB")) yield Set(a, b)
  }
}

/**
 * The well-formed stable IDs written in a text (`<namespace>:v1:...`, readable or hashed, as core
 * [[scholarchain.core.StableId]] accepts them). A candidate span starts at a lowercase namespace
 * that is not part of a larger word and runs over ID characters; trailing `.`, `:`, `-`, `/`, `~`,
 * and `_` are dropped until the span is well formed (so an ID ending a sentence is found). Spans
 * that never become well formed are not IDs.
 */
object TextIds {
  final case class At(start: Int, end: Int, id: String)

  private val Span = "(?<![A-Za-z0-9_-])[a-z][a-z-]*:[A-Za-z0-9._~/:%-]+".r

  def in(text: String): Vector[At] = {
    val t = Option(text).getOrElse("")
    Span
      .findAllMatchIn(t)
      .flatMap { m =>
        var s = m.matched
        while (s.nonEmpty && !StableId.isWellFormed(s) && ".:-/~_".indexOf(s.last.toInt) >= 0)
          s = s.dropRight(1)
        if (StableId.isWellFormed(s)) Some(At(m.start, m.start + s.length, s)) else None
      }
      .toVector
  }

  /** `text` with every span replaced by spaces of the same length (positions are kept). */
  def mask(text: String, spans: Vector[(Int, Int)]): String = {
    val b = new java.lang.StringBuilder(Option(text).getOrElse(""))
    spans.foreach { case (s, e) =>
      (s until math.min(e, b.length)).foreach(i => b.setCharAt(i, ' '))
    }
    b.toString
  }

  /** `text` without its stable IDs. */
  def strip(text: String): String = mask(text, in(text).map(a => a.start -> a.end))
}

/**
 * The numbers a claim's text states (rule `claim-numbers-v2`). Fail closed: every numeric-looking
 * token is either read as an exact value or reported as a number no evidence can state (value
 * `None`, which always fails coverage). Nothing numeric is ignored.
 *
 * Before reading, well-formed stable IDs ([[TextIds]]) and the stored metric names (for example
 * `MAXIMUM_COAUTHORS_ON_ONE_PAPER`) are removed, because they are identifiers, not quantities.
 *
 * Digit tokens: a token is a maximal run of letters, digits, and `_`, possibly joined by single
 * `.`, `,`, `:`, `/`, or apostrophes; `-` separates tokens, so `2020-2026` gives 2020 and 2026. A
 * token containing any digit (any Unicode number character) is read only when it is ASCII and one
 * of: an integer or decimal (`4`, `0.67`), an integer with thousands separators (`1,234`), or an
 * integer with an ordinal suffix (`1st`, `2nd`, `3rd`, `999th`, read as the integer). A leading
 * `-`, `+`, or `−` that does not follow a letter or digit is the sign. Every other digit-bearing
 * token is rejected: scaled or suffixed forms (`42k`, `10M`, `1.5bn`, `3x`, `1990s`), version-like
 * tokens (`v1`, `B21`), ratios and times (`3:1`, `10:30`), fractions (`3/4`), lists without spaces
 * (`1,2`), a leading-dot decimal (`.5`), non-ASCII digits, and any number followed by `%`.
 *
 * Number words (case-insensitive, whole words; `_` and `-` separate words): the cardinals `zero` to
 * `nineteen` and the tens `twenty` to `ninety`; compounds of a ten and a unit joined by `-` or
 * spaces (`twenty-one`, `thirty two`) read as one value; the ordinals `zeroth` to `nineteenth`, the
 * tens ordinals (`twentieth` ... `ninetieth`), and compound ordinals (`twenty-first`); and `once`,
 * `twice`, `thrice` (1, 2, 3). `hundred`, `thousand`, `million`, `billion`, `trillion`, `dozen`
 * (and plurals and ordinals), `percent`, `percentage`, and `pct` are rejected. Known limit: `a`,
 * `an`, `both`, `pair`, `couple`, `half`, `single`, and Roman numerals are not read; so `one of`
 * reads as 1 (over-strict, never under-strict).
 */
object TextNumbers {
  val Version = "claim-numbers-v2"

  final case class Found(text: String, value: Option[java.math.BigDecimal])

  private val UnitWords = Vector(
    "zero",
    "one",
    "two",
    "three",
    "four",
    "five",
    "six",
    "seven",
    "eight",
    "nine",
    "ten",
    "eleven",
    "twelve",
    "thirteen",
    "fourteen",
    "fifteen",
    "sixteen",
    "seventeen",
    "eighteen",
    "nineteen"
  )
  private val UnitOrdinals = Vector(
    "zeroth",
    "first",
    "second",
    "third",
    "fourth",
    "fifth",
    "sixth",
    "seventh",
    "eighth",
    "ninth",
    "tenth",
    "eleventh",
    "twelfth",
    "thirteenth",
    "fourteenth",
    "fifteenth",
    "sixteenth",
    "seventeenth",
    "eighteenth",
    "nineteenth"
  )
  private val TensWords =
    Vector("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
  private val TensOrdinals = Vector(
    "twentieth",
    "thirtieth",
    "fortieth",
    "fiftieth",
    "sixtieth",
    "seventieth",
    "eightieth",
    "ninetieth"
  )

  /** Every number word read as a value. */
  val WordValues: Map[String, Long] =
    (UnitWords.zipWithIndex ++ UnitOrdinals.zipWithIndex).map { case (w, i) =>
      w -> i.toLong
    }.toMap ++
      (TensWords.zipWithIndex ++ TensOrdinals.zipWithIndex).map { case (w, i) =>
        w -> (i + 2) * 10L
      } ++ Map("fourty" -> 40L, "once" -> 1L, "twice" -> 2L, "thrice" -> 3L)

  /** Number words that no evidence can state as written (always uncovered). */
  val RejectedWords: Set[String] = Set(
    "hundred",
    "hundreds",
    "hundredth",
    "thousand",
    "thousands",
    "thousandth",
    "million",
    "millions",
    "millionth",
    "billion",
    "billions",
    "billionth",
    "trillion",
    "trillions",
    "dozen",
    "dozens",
    "percent",
    "percentage",
    "percentages",
    "pct"
  )

  private val CompoundUnits: Vector[(String, Long)] =
    UnitWords.slice(1, 10).zipWithIndex.map { case (w, i) => w -> (i + 1L) } ++
      UnitOrdinals.slice(1, 10).zipWithIndex.map { case (w, i) => w -> (i + 1L) }

  private val Compound = (
    "(?iu)(?<![\\p{L}\\p{N}])(" + (TensWords :+ "fourty").mkString("|") + ")(?:\\s*-\\s*|\\s+)(" +
      CompoundUnits.map(_._1).mkString("|") + ")(?![\\p{L}\\p{N}])"
  ).r

  private val Word = "(?<!\\p{L})(\\p{L}+)(?!\\p{L})".r

  private val Token = "[\\p{L}\\p{N}_]+(?:[.,:/'’][\\p{L}\\p{N}_]+)*".r

  private val Plain = "[0-9]+(?:\\.[0-9]+)?".r
  private val Grouped = "[0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]+)?".r
  private val Ordinal = "([0-9]+)(?i:st|nd|rd|th)".r

  private def isWordChar(c: Char): Boolean = Character.isLetterOrDigit(c) || c == '_'

  private def lower(s: String): String = s.toLowerCase(java.util.Locale.ROOT)

  /** Text without stable IDs and stored metric names. */
  private def identifiersRemoved(text: String): String = {
    val noIds = TextIds.strip(text)
    scholarchain.core.CollaborationMetric.values
      .map(_.wire)
      .sortBy(w => -w.length)
      .foldLeft(noIds)((t, w) => t.replace(w, " " * w.length))
  }

  private def digitToken(t: String, start: Int, end: Int): Found = {
    val tok = t.substring(start, end)
    val before = if (start > 0) Some(t.charAt(start - 1)) else None
    val beforeThat = if (start > 1) Some(t.charAt(start - 2)) else None
    val signed = before.exists(c => c == '-' || c == '+' || c == '−') &&
      !beforeThat.exists(isWordChar)
    val leadingDot = before.contains('.') && !beforeThat.exists(isWordChar)
    val percent = end < t.length && t.charAt(end) == '%'
    val ascii = tok.forall(_ < 128)
    val magnitude: Option[java.math.BigDecimal] =
      if (!ascii || leadingDot || percent) None
      else
        tok match {
          case Plain()      => Some(new java.math.BigDecimal(tok))
          case Grouped()    => Some(new java.math.BigDecimal(tok.replace(",", "")))
          case Ordinal(num) => Some(new java.math.BigDecimal(num))
          case _            => None
        }
    val negative = signed && before.exists(c => c == '-' || c == '−')
    val shown = if (signed) s"${before.get}$tok" else tok
    Found(shown, magnitude.map(v => if (negative) v.negate else v))
  }

  def in(text: String): Vector[Found] = {
    val t0 = identifiersRemoved(Option(text).getOrElse(""))
    val compounds = Compound.findAllMatchIn(t0).toVector
    val compoundFound = compounds.map { m =>
      val tens = WordValues(lower(m.group(1)))
      val unit = CompoundUnits.find(_._1 == lower(m.group(2))).map(_._2).getOrElse(0L)
      Found(m.matched, Some(java.math.BigDecimal.valueOf(tens + unit)))
    }
    val t = TextIds.mask(t0, compounds.map(m => m.start -> m.end))
    val digits = Token
      .findAllMatchIn(t)
      .filter(m => m.matched.exists(Character.isDigit) || m.matched.exists(c => numberChar(c)))
      .map(m => digitToken(t, m.start, m.end))
      .toVector
    val words = Word
      .findAllMatchIn(t)
      .flatMap { m =>
        val w = lower(m.group(1))
        WordValues.get(w) match {
          case Some(n) => Some(Found(m.group(1), Some(java.math.BigDecimal.valueOf(n))))
          case None if RejectedWords.contains(w) => Some(Found(m.group(1), None))
          case None                              => None
        }
      }
      .toVector
    compoundFound ++ digits ++ words
  }

  private def numberChar(c: Char): Boolean = {
    val ty = Character.getType(c)
    ty == Character.DECIMAL_DIGIT_NUMBER || ty == Character.OTHER_NUMBER ||
    ty == Character.LETTER_NUMBER
  }

  /**
   * Whether a stated number is covered by a stored value: equal as exact decimals, or (for a stored
   * value with more decimal places than written) the stored value rounded half-up to the written
   * number of places, when that is at least `minRoundedDecimals`.
   */
  def covers(
      stored: java.math.BigDecimal,
      stated: java.math.BigDecimal,
      minRoundedDecimals: Int
  ): Boolean =
    stored.compareTo(stated) == 0 || {
      val places = math.max(0, stated.scale)
      places >= minRoundedDecimals && stored.scale > places &&
      stored.setScale(places, java.math.RoundingMode.HALF_UP).compareTo(stated) == 0
    }
}

/**
 * Comparative and superlative wording (rule `claim-wording-v1`): a closed list of words that state
 * an order or a comparison the typed assertions do not express. A claim using one is not VERIFIED
 * ([[ClaimVerificationAgent]] code COMPARISON_NOT_VERIFIED), with two exceptions bound to a
 * supported assertion: `shortest` beside a supported PATH (the stored path is a shortest path), and
 * the top-of-ranking words ([[TopWords]]) beside a supported RANK at competition rank 1. Metric
 * names and stable IDs are removed first; matching is case-insensitive on whole words.
 */
object ClaimWording {
  val Version = "claim-wording-v1"

  val TopWords: Set[String] =
    Set("most", "highest", "top", "largest", "greatest", "biggest", "leading", "best", "foremost")

  val Ordering: Set[String] = TopWords ++ Set(
    "least",
    "lowest",
    "worst",
    "smallest",
    "fewest",
    "strongest",
    "weakest",
    "longest",
    "shortest",
    "closest",
    "farthest",
    "furthest",
    "earliest",
    "latest",
    "newest",
    "oldest",
    "maximal",
    "minimal",
    "only",
    "sole",
    "unique",
    "unmatched",
    "unrivaled",
    "unrivalled",
    "unparalleled",
    "more",
    "fewer",
    "less",
    "higher",
    "lower",
    "larger",
    "smaller",
    "bigger",
    "greater",
    "better",
    "worse",
    "stronger",
    "weaker",
    "longer",
    "shorter",
    "closer",
    "earlier",
    "later",
    "newer",
    "older",
    "than",
    "exceed",
    "exceeds",
    "exceeded",
    "outrank",
    "outranks",
    "surpass",
    "surpasses",
    "compared",
    "versus",
    "vs"
  )

  private val Word = "(?<!\\p{L})(\\p{L}+)(?!\\p{L})".r

  /** The ordering words of a text (lowercase, in order of appearance). */
  def in(text: String): Vector[String] = {
    val noIds = TextIds.strip(Option(text).getOrElse(""))
    val t = scholarchain.core.CollaborationMetric.values
      .map(_.wire)
      .sortBy(w => -w.length)
      .foldLeft(noIds)((s, w) => s.replace(w, " "))
    Word
      .findAllMatchIn(t)
      .map(_.group(1).toLowerCase(java.util.Locale.ROOT))
      .filter(Ordering.contains)
      .toVector
  }
}

/**
 * Claim text safety (rule `claim-text-safety-v1`): claim and uncertainty text may not carry markup
 * or prompt delimiters (`<`, `>`), template braces (`{{`, `}}`), links (`http://`, `https://`,
 * `www.`), or control characters (including line breaks). Text that does is never shown: the claim
 * is UNSUPPORTED (code TEXT_UNSAFE). This is a containment rule for retrieved-text injection that a
 * model may have copied, not a judge of meaning.
 */
object ClaimTextSafety {
  def problems(text: String): Vector[String] = {
    val t = Option(text).getOrElse("")
    val lower = t.toLowerCase(java.util.Locale.ROOT)
    Vector(
      (t.contains("<") || t.contains(">")) -> "MARKUP",
      (t.contains("{{") || t.contains("}}")) -> "TEMPLATE",
      (lower.contains("http://") || lower.contains("https://") || lower.contains("www.")) -> "LINK",
      t.exists(c => Character.isISOControl(c)) -> "CONTROL"
    ).collect { case (true, c) => c }
  }
}
