package scholarchain.core

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Stable-ID namespaces. The namespace is the first segment of every stable ID.
 *
 * Two namespaces are readable (`work`, `researcher`); every other namespace is hashed. This file
 * and Runs.scala are scanned by StableIdSpec: they must never read a clock or generate randomness.
 */
object IdNamespace {
  val Work = "work"
  val Mention = "mention"
  val Researcher = "researcher"
  val ResearcherIdentity = "researcher-identity"
  val CoauthorEdge = "coauthor-edge"
  val GraphEdge = "graph-edge"
  val Evidence = "evidence"
  val EvidenceBundle = "evidence-bundle"
  val Chunk = "chunk"
  val Run = "run"
  val Venue = "venue"
  val Institution = "institution"
  val Topic = "topic"
  val DatasetSnapshot = "dataset-snapshot"
  val MatchDecision = "match-decision"
  val Community = "community"

  val all: Vector[String] = Vector(
    Work,
    Mention,
    Researcher,
    ResearcherIdentity,
    CoauthorEdge,
    GraphEdge,
    Evidence,
    EvidenceBundle,
    Chunk,
    Run,
    Venue,
    Institution,
    Topic,
    DatasetSnapshot,
    MatchDecision,
    Community
  )

  /** Namespaces whose IDs are readable (`<namespace>:v1:<scheme>:<value>`), not hashed. */
  val readable: Vector[String] = Vector(Work, Researcher)

  /** Namespaces whose IDs are `<namespace>:v1:<64 lowercase hex>`. */
  val hashed: Vector[String] = all.filterNot(readable.contains)

  /** Both researcher namespaces: a validated ORCID iD or a ScholarChain identity. */
  val researcherNamespaces: Vector[String] = Vector(Researcher, ResearcherIdentity)
}

/** SHA-256 helpers (JDK only). */
object Sha256 {

  def hex(bytes: Array[Byte]): String = {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = new StringBuilder(digest.length * 2)
    digest.foreach(b => sb.append(String.format("%02x", Integer.valueOf(b & 0xff))))
    sb.toString
  }

  def hexOfUtf8(text: String): String = hex(text.getBytes(StandardCharsets.UTF_8))

  /** Content hash in the wire form `sha256:<64 lowercase hex>` of the UTF-8 bytes of `text`. */
  def contentHash(text: String): String = "sha256:" + hexOfUtf8(text)

  private val ContentHashPattern = "sha256:[0-9a-f]{64}".r.pattern

  def isContentHash(value: String): Boolean =
    value != null && ContentHashPattern.matcher(value).matches()
}

/**
 * Percent-encoding of the value segment of readable IDs (work and researcher IDs).
 *
 * Rule (formula version v1):
 *
 *   - The text is first converted to UTF-8 bytes. Text that is not well-formed UTF-16 (an unpaired
 *     surrogate) is rejected, so the conversion never silently substitutes a character.
 *   - A byte that is an ASCII letter (`A-Z`, `a-z`), an ASCII digit, or one of `. _ ~ - / :` is
 *     written as that character.
 *   - Every other byte, including `%` itself (`%25`), space (`%20`), every other ASCII character,
 *     and every byte of a non-ASCII character, is written as `%` followed by two UPPERCASE hex
 *     digits. Example: `ü` (U+00FC) is `%C3%BC`.
 *
 * The encoded form is plain ASCII and canonical: [[decode]] accepts only text that [[encode]] could
 * have produced (uppercase hex, no escaped unreserved byte, valid UTF-8), so `decode(encode(s)) ==
 * s` for every well-formed `s` and every ID value has exactly one spelling.
 */
object IdEncoding {
  private val HexDigits = "0123456789ABCDEF"

  def isUnreserved(c: Int): Boolean =
    (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
      c == '.' || c == '_' || c == '~' || c == '-' || c == '/' || c == ':'

  def encode(text: String): Either[String, String] =
    if (text == null) Left("value to encode is null")
    else {
      val encoder = StandardCharsets.UTF_8
        .newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
      try {
        val bytes = encoder.encode(CharBuffer.wrap(text))
        val sb = new StringBuilder(bytes.remaining() * 3)
        while (bytes.hasRemaining) {
          val b = bytes.get() & 0xff
          if (isUnreserved(b)) sb.append(b.toChar)
          else sb.append('%').append(HexDigits.charAt(b >> 4)).append(HexDigits.charAt(b & 0xf))
        }
        Right(sb.toString)
      } catch {
        case _: CharacterCodingException => Left("value is not well-formed UTF-16 text")
      }
    }

  private def hexValue(c: Char): Int =
    if (c >= '0' && c <= '9') c - '0' else if (c >= 'A' && c <= 'F') c - 'A' + 10 else -1

  def decode(encoded: String): Either[String, String] =
    if (encoded == null) Left("encoded value is null")
    else {
      val out = new java.io.ByteArrayOutputStream(encoded.length)
      var i = 0
      var problem: Option[String] = None
      while (problem.isEmpty && i < encoded.length) {
        val c = encoded.charAt(i)
        if (c == '%') {
          if (i + 2 >= encoded.length) problem = Some(s"truncated escape at offset $i")
          else {
            val hi = hexValue(encoded.charAt(i + 1))
            val lo = hexValue(encoded.charAt(i + 2))
            if (hi < 0 || lo < 0) problem = Some(s"escape at offset $i is not %<2 uppercase hex>")
            else out.write((hi << 4) | lo)
            i += 3
          }
        } else if (isUnreserved(c)) { out.write(c.toInt); i += 1 }
        else problem = Some(s"character at offset $i must be percent-encoded")
      }
      problem match {
        case Some(p) => Left(p)
        case None =>
          val decoder = StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
          val decoded =
            try Right(decoder.decode(ByteBuffer.wrap(out.toByteArray)).toString)
            catch {
              case _: CharacterCodingException => Left("escapes do not form valid UTF-8")
            }
          decoded.flatMap(d =>
            if (encode(d) == Right(encoded)) Right(d)
            else Left("not the canonical encoding (escaped unreserved character)")
          )
      }
    }
}

/**
 * The hashed stable-ID scheme, formula version `v1`.
 *
 * A hashed stable ID has the form `<namespace>:v1:<hex>` where `<hex>` is the lowercase hex SHA-256
 * of the UTF-8 bytes of
 *
 * {{{
 * namespace + US + "v1" + US + part_1 + US + part_2 + ... + US + part_n
 * }}}
 *
 * and `US` is the ASCII unit separator U+001F. Parts may not contain U+001F, so the encoding is
 * unambiguous. Hashing the namespace and version too gives domain separation. A hand check for
 * parts `a`, `b` in namespace `mention`: `printf 'mention\x1fv1\x1fa\x1fb' | sha256sum`.
 *
 * Work and researcher IDs are readable instead (see [[WorkId]] and [[ResearcherId]]). Every stable
 * ID, readable or hashed, is pure ASCII, so plain `String` comparison, UTF-8 byte order (Spark
 * SQL), and Hadoop `Text` order all agree on them.
 */
object StableId {
  val FormulaVersion = "v1"
  val Separator = '\u001f'

  private val HashedPattern = "([a-z][a-z-]*):v1:([0-9a-f]{64})".r.pattern

  /** Lowercase hex SHA-256 of `domain`, `v1`, and the parts, joined by U+001F. */
  private[core] def hashParts(domain: String, parts: Vector[String]): Either[String, String] =
    if (parts.exists(_ == null)) Left(s"$domain ID part is null")
    else if (parts.exists(_.indexOf(Separator) >= 0))
      Left(s"$domain ID part contains the reserved separator U+001F")
    else
      Right(
        Sha256.hexOfUtf8((Vector(domain, FormulaVersion) ++ parts).mkString(Separator.toString))
      )

  /** Derives `<namespace>:v1:<sha256 hex>` from ordered parts (hashed namespaces only). */
  def derive(namespace: String, parts: Vector[String]): Either[String, String] =
    if (!IdNamespace.hashed.contains(namespace))
      Left(s"not a hashed stable-ID namespace: $namespace")
    else hashParts(namespace, parts).map(h => s"$namespace:$FormulaVersion:$h")

  /** The namespace of a well-formed stable ID (readable or hashed). */
  def namespaceOf(id: String): Option[String] =
    if (id == null) None
    else {
      val colon = id.indexOf(':')
      if (colon <= 0) None
      else
        id.substring(0, colon) match {
          case IdNamespace.Work => if (WorkId.parse(id).isRight) Some(IdNamespace.Work) else None
          case IdNamespace.Researcher =>
            if (ResearcherId.orcidOf(id).isDefined) Some(IdNamespace.Researcher) else None
          case ns if IdNamespace.hashed.contains(ns) =>
            if (HashedPattern.matcher(id).matches()) Some(ns) else None
          case _ => None
        }
    }

  def isWellFormed(id: String): Boolean = namespaceOf(id).isDefined

  def isWellFormed(id: String, namespaces: Vector[String]): Boolean =
    namespaceOf(id).exists(namespaces.contains)

  private[core] def requireText(label: String, value: String): Either[String, String] =
    if (value == null || value.trim.isEmpty) Left(s"$label is empty") else Right(value)

  private[core] def noControlChars(label: String, value: String): Either[String, String] =
    if (value.exists(c => Character.isISOControl(c))) Left(s"$label contains a control character")
    else Right(value)
}

/**
 * Identifier text hygiene (Phase 11, repair 01), shared by the normalizers of external, typed or
 * copied identifiers in core: DOIs, OpenAlex work IDs, and arXiv IDs (through
 * [[WorkId.normalize]]), ORCID iDs ([[Orcid.normalize]]), and OpenAlex author IDs
 * ([[ResearcherId.normalizeExternal]]). The `Identifiers` join-key normalizers (Hadoop) and the ER
 * DOI normalizer inherit it. Two spellings of one identifier that differ only by invisible
 * characters or edge spaces normalize to one value, so they meet in one reducer.
 *
 * dblp record keys and dblp person keys are excluded: they are exact source keys (also used as the
 * source record ID in provenance and mention IDs), so they are only trimmed, and two dblp keys that
 * differ by an invisible character stay two different works (the Phase 4 adversarial contract
 * R-UNI-2). The rule:
 *
 *   - [[clean]] removes every default-ignorable code point anywhere in the text ([[isIgnorable]]:
 *     Unicode category Cf, such as U+200B ZERO WIDTH SPACE, U+00AD SOFT HYPHEN, U+FEFF BYTE ORDER
 *     MARK, U+200C, U+200D, and the bidi marks, plus the non-Cf default-ignorables U+115F, U+1160,
 *     U+3164, U+FFA0, U+034F, U+17B4, U+17B5, U+180B-U+180F, U+FE00-U+FE0F, and U+E0000-U+E0FFF),
 *     then strips leading and trailing [[isSpace]] characters (every code point up to U+0020, as
 *     `String.trim` does, plus all Unicode whitespace and space separators such as U+00A0, U+2009,
 *     U+202F, and U+3000).
 *   - [[nonAsciiSpaceError]] rejects a space other than U+0020 that remains inside the value (for
 *     example a no-break space between two DOI characters): it looks like an ASCII space but would
 *     be a second, distinct spelling. An interior U+0020 is unchanged (it was accepted before and
 *     stays accepted).
 *
 * Identifiers that were already free of these characters normalize exactly as before, so no
 * existing well-formed ID changes. Unpaired surrogates pass through [[clean]] unchanged and are
 * rejected later by [[IdEncoding]].
 */
object IdentifierText {

  def isIgnorable(cp: Int): Boolean =
    Character.getType(cp) == Character.FORMAT ||
      cp == 0x115f || cp == 0x1160 || cp == 0x3164 || cp == 0xffa0 || cp == 0x034f ||
      cp == 0x17b4 || cp == 0x17b5 || (cp >= 0x180b && cp <= 0x180f) ||
      (cp >= 0xfe00 && cp <= 0xfe0f) || (cp >= 0xe0000 && cp <= 0xe0fff)

  def isSpace(cp: Int): Boolean =
    cp <= 0x20 || Character.isWhitespace(cp) || Character.isSpaceChar(cp)

  /** Removes default-ignorable code points, then strips leading and trailing spaces. */
  def clean(value: String): String =
    if (value == null) null
    else {
      val sb = new java.lang.StringBuilder(value.length)
      var i = 0
      while (i < value.length) {
        val cp = value.codePointAt(i)
        if (!isIgnorable(cp)) sb.appendCodePoint(cp)
        i += Character.charCount(cp)
      }
      val kept = sb.toString
      var start = 0
      while (start < kept.length && isSpace(kept.codePointAt(start)))
        start += Character.charCount(kept.codePointAt(start))
      var end = kept.length
      while (end > start && isSpace(kept.codePointBefore(end)))
        end -= Character.charCount(kept.codePointBefore(end))
      kept.substring(start, end)
    }

  /** An error when a space character other than U+0020 occurs in the value. */
  def nonAsciiSpaceError(label: String, value: String): Option[String] = {
    var i = 0
    var found: Option[String] = None
    while (found.isEmpty && value != null && i < value.length) {
      val cp = value.codePointAt(i)
      if (cp > 0x20 && isSpace(cp))
        found = Some(s"$label contains the non-ASCII space U+${"%04X".format(cp)} at offset $i")
      i += Character.charCount(cp)
    }
    found
  }

  /** True when [[clean]] leaves the value unchanged and no non-ASCII space is inside it. */
  def isClean(value: String): Boolean =
    value != null && clean(value) == value && nonAsciiSpaceError("value", value).isEmpty

  /** [[clean]] followed by the [[nonAsciiSpaceError]] check. */
  def normalize(label: String, value: String): Either[String, String] =
    if (value == null) Left(s"$label is null")
    else {
      val c = clean(value)
      nonAsciiSpaceError(label, c) match {
        case Some(e) => Left(e)
        case None    => Right(c)
      }
    }
}

/** Lowercase source-namespace tokens such as `dblp-venue` or `openalex-institution`. */
object SourceNamespaceToken {
  private val Pattern = "[a-z0-9][a-z0-9-]*".r.pattern
  def isValid(token: String): Boolean = token != null && Pattern.matcher(token).matches()
}

/**
 * Work IDs (readable): namespace plus authoritative source ID.
 *
 * Formula: `work:v1:<source>:<value>` where `<source>` is the [[WorkIdNamespace]] token (`doi`,
 * `dblp`, `openalex`, or `arxiv`) and `<value>` is the normalized source ID encoded by
 * [[IdEncoding]]. Example: `work:v1:doi:10.0000/synthetic.work.1`. Which authoritative ID to use
 * for a given work (for example DOI before dblp key) is decided upstream; the namespace and source
 * ID are kept on the WorkRecord so the ID can be recomputed.
 *
 * Normalization (DOI, OpenAlex, arXiv): the value is cleaned by [[IdentifierText.clean]]
 * (default-ignorable code points such as U+200B, U+00AD, and U+FEFF removed; leading and trailing
 * ASCII and Unicode spaces such as U+00A0 and U+3000 stripped), then known prefixes are stripped
 * and the value cleaned again, repeatedly, until neither changes the value (so
 * `arXiv: arXiv:0000.00001`, the OpenAlex prefix followed by a space, and `doi:` followed by a
 * resolver prefix all normalize). The prefixes, matched in any case, are: DOI `https://doi.org/`,
 * `http://doi.org/`, `https://dx.doi.org/`, `http://dx.doi.org/`, `doi:`; OpenAlex
 * `https://openalex.org/`; arXiv `arXiv:`. dblp keys have no prefix and are only trimmed
 * (`String.trim`, no [[IdentifierText]] cleaning: they are exact source keys, see
 * [[IdentifierText]]). A DOI is then lowercased (DOI names are ASCII case-insensitive) and must
 * start with `10.` and contain `/`. Control characters, a non-ASCII space left inside the value
 * (see [[IdentifierText]]), and malformed UTF-16 are rejected.
 *
 * A work ID is well-formed only when its value decodes canonically and is already in normalized
 * form for its source, so each work has exactly one ID spelling. [[of]] never returns an ID that
 * [[parse]] rejects: it checks its own result and returns `Left` instead.
 */
object WorkId {

  private val Prefix = IdNamespace.Work + ":" + StableId.FormulaVersion + ":"

  private val DoiPrefixes =
    Vector(
      "https://doi.org/",
      "http://doi.org/",
      "https://dx.doi.org/",
      "http://dx.doi.org/",
      "doi:"
    )

  private val OpenAlexPrefixes = Vector("https://openalex.org/")
  private val ArxivPrefixes = Vector("arxiv:")

  private def prefixesFor(namespace: WorkIdNamespace): Vector[String] =
    namespace match {
      case WorkIdNamespace.Doi          => DoiPrefixes
      case WorkIdNamespace.OpenAlexWork => OpenAlexPrefixes
      case WorkIdNamespace.Arxiv        => ArxivPrefixes
      case WorkIdNamespace.DblpKey      => Vector.empty
    }

  /**
   * Cleans ([[IdentifierText.clean]]) and strips known prefixes until neither changes the value (a
   * fixed point).
   */
  private def stripAll(value: String, prefixes: Vector[String]): String = {
    var current = IdentifierText.clean(value)
    var stripped = stripPrefixIgnoreCase(current, prefixes)
    while (stripped != current) {
      current = IdentifierText.clean(stripped)
      stripped = stripPrefixIgnoreCase(current, prefixes)
    }
    current
  }

  def normalize(namespace: WorkIdNamespace, sourceId: String): Either[String, String] =
    if (namespace == null) Left("work ID namespace is missing")
    else
      StableId.requireText("work source ID", sourceId).flatMap { raw =>
        val exactKey = namespace == WorkIdNamespace.DblpKey
        val stripped = if (exactKey) raw.trim else stripAll(raw, prefixesFor(namespace))
        val normalized =
          if (namespace == WorkIdNamespace.Doi) stripped.toLowerCase(Locale.ROOT) else stripped
        if (normalized.isEmpty)
          Left(s"${namespace.wire} work source ID is empty after normalization: '$raw'")
        else if (
          !exactKey && IdentifierText.nonAsciiSpaceError("work source ID", normalized).isDefined
        )
          Left(IdentifierText.nonAsciiSpaceError("work source ID", normalized).get)
        else if (namespace == WorkIdNamespace.Doi && !Doi.isNormalized(normalized))
          Left(s"not a DOI (must start with 10. and contain /): '$raw'")
        else StableId.noControlChars("work source ID", normalized)
      }

  def of(namespace: WorkIdNamespace, sourceId: String): Either[String, String] =
    normalize(namespace, sourceId)
      .flatMap(n => IdEncoding.encode(n).left.map(reason => s"work source ID: $reason"))
      .map(e => Prefix + namespace.wire + ":" + e)
      .flatMap(id =>
        parse(id) match {
          case Right(_) => Right(id)
          case Left(reason) =>
            Left(s"work source ID '$sourceId' does not give a canonical work ID: $reason")
        }
      )

  /** Splits a work ID into its source namespace and normalized (decoded) source ID. */
  def parse(id: String): Either[String, (WorkIdNamespace, String)] =
    if (id == null || !id.startsWith(Prefix)) Left(s"not a work:v1: ID: $id")
    else {
      val rest = id.substring(Prefix.length)
      val colon = rest.indexOf(':')
      if (colon <= 0) Left(s"work ID has no source token: $id")
      else
        WorkIdNamespace.fromWire(rest.substring(0, colon)) match {
          case None => Left(s"unknown work ID source token in $id")
          case Some(ns) =>
            val encoded = rest.substring(colon + 1)
            if (encoded.isEmpty) Left(s"work ID value is empty: $id")
            else
              IdEncoding.decode(encoded).flatMap { value =>
                normalize(ns, value).flatMap(n =>
                  if (n == value) Right((ns, value))
                  else Left(s"work ID value is not in normalized form: $id")
                )
              }
        }
    }

  def isWellFormed(id: String): Boolean = parse(id).isRight

  private[core] def stripPrefixIgnoreCase(value: String, prefixes: Vector[String]): String =
    prefixes
      .find(p => value.regionMatches(true, 0, p, 0, p.length))
      .map(p => value.substring(p.length))
      .getOrElse(value)
}

/** DOI form checks for the normalized (lowercase, prefix-free) representation. */
object Doi {
  def isNormalized(doi: String): Boolean =
    doi != null && doi.startsWith("10.") && doi.indexOf('/') > 3 &&
      doi == doi.toLowerCase(Locale.ROOT) && IdentifierText.isClean(doi)

  def normalize(doi: String): Either[String, String] =
    WorkId.normalize(WorkIdNamespace.Doi, doi)
}

/**
 * ORCID iD checks: the form `dddd-dddd-dddd-dddX` with the ISO 7064 MOD 11-2 check character.
 * Assignment ranges are not checked here (that is data quality, not syntax).
 */
object Orcid {
  private val Pattern = "[0-9]{4}-[0-9]{4}-[0-9]{4}-[0-9]{3}[0-9X]".r.pattern

  def checkCharacter(baseDigits: String): Char = {
    val total = baseDigits.foldLeft(0)((acc, c) => (acc + (c - '0')) * 2)
    val result = (12 - total % 11) % 11
    if (result == 10) 'X' else ('0' + result).toChar
  }

  def isValid(orcid: String): Boolean =
    orcid != null && Pattern.matcher(orcid).matches() && {
      val digits = orcid.replace("-", "")
      checkCharacter(digits.substring(0, 15)) == digits.charAt(15)
    }

  /**
   * Cleans ([[IdentifierText.clean]]), drops a leading `https://orcid.org/` or `http://orcid.org/`,
   * cleans again, and uppercases `x`.
   */
  def normalize(raw: String): Either[String, String] =
    StableId.requireText("ORCID iD", raw).flatMap { r =>
      val n = IdentifierText
        .clean(
          WorkId.stripPrefixIgnoreCase(
            IdentifierText.clean(r),
            Vector("https://orcid.org/", "http://orcid.org/")
          )
        )
        .toUpperCase(Locale.ROOT)
      if (isValid(n)) Right(n) else Left(s"not a valid ORCID iD: $raw")
    }
}

/**
 * Researcher IDs.
 *
 * Validated external identifier (readable): `researcher:v1:orcid:<ORCID iD>`, for example
 * `researcher:v1:orcid:0000-0000-0000-001X`. ORCID is the only validated scheme: the iD is
 * normalized by [[Orcid.normalize]] (hyphenated, uppercase `X`) and must pass the MOD 11-2 check.
 * ORCID iDs contain only digits, `-`, and `X`, so [[IdEncoding]] never changes them. OpenAlex
 * author IDs and dblp person keys are stored as [[ExternalId]] values but never become a researcher
 * ID.
 *
 * ScholarChain identity (hashed): `researcher-identity:v1:` + sha256(`researcher-identity`, `v1`,
 * identity policy version, anchor key). The anchor key is the stable cluster key chosen by the
 * entity-resolution policy; its choice belongs to entity-resolution-engineer.
 */
object ResearcherId {

  private val OrcidPrefix =
    IdNamespace.Researcher + ":" + StableId.FormulaVersion + ":" + ExternalIdScheme.Orcid.wire + ":"

  /** The only scheme whose identifiers become researcher IDs. */
  val validatedSchemes: Vector[ExternalIdScheme] = Vector(ExternalIdScheme.Orcid)

  def normalizeExternal(scheme: ExternalIdScheme, value: String): Either[String, String] =
    if (scheme == null) Left("external ID scheme is missing")
    else
      scheme match {
        case ExternalIdScheme.Orcid => Orcid.normalize(value)
        case ExternalIdScheme.OpenAlexAuthor =>
          StableId
            .requireText("OpenAlex author ID", value)
            .map(v =>
              IdentifierText.clean(
                WorkId
                  .stripPrefixIgnoreCase(IdentifierText.clean(v), Vector("https://openalex.org/"))
              )
            )
            .flatMap(v => StableId.requireText("OpenAlex author ID", v))
            .flatMap(v => IdentifierText.normalize("OpenAlex author ID", v))
            .flatMap(v => StableId.noControlChars("OpenAlex author ID", v))
        case ExternalIdScheme.DblpPerson =>
          StableId
            .requireText("dblp person key", value)
            .map(_.trim)
            .flatMap(v => StableId.noControlChars("dblp person key", v))
      }

  /** `researcher:v1:orcid:<normalized ORCID iD>`. */
  def orcid(raw: String): Either[String, String] =
    Orcid.normalize(raw).flatMap(IdEncoding.encode).map(OrcidPrefix + _)

  /** A researcher ID from an external identifier; only ORCID is accepted. */
  def external(scheme: ExternalIdScheme, value: String): Either[String, String] =
    if (scheme == null) Left("external ID scheme is missing")
    else if (scheme != ExternalIdScheme.Orcid)
      Left(
        s"${scheme.wire} is not a validated researcher ID scheme (only orcid); " +
          "use a researcher-identity ID"
      )
    else orcid(value)

  /** The ORCID iD inside a well-formed readable researcher ID. */
  def orcidOf(id: String): Option[String] =
    if (id == null || !id.startsWith(OrcidPrefix)) None
    else {
      val v = id.substring(OrcidPrefix.length)
      if (Orcid.isValid(v)) Some(v) else None
    }

  def identity(identityPolicyVersion: String, anchorKey: String): Either[String, String] =
    for {
      p <- StableId.requireText("identity policy version", identityPolicyVersion)
      a <- StableId.requireText("identity anchor key", anchorKey)
      id <- StableId.derive(IdNamespace.ResearcherIdentity, Vector(p, a))
    } yield id

  def isWellFormed(id: String): Boolean =
    StableId.isWellFormed(id, IdNamespace.researcherNamespaces)
}

/**
 * Author-mention IDs: `mention:v1:` + sha256(`mention`, `v1`, source type token, source record ID
 * of the work, 1-based author position).
 */
object MentionId {
  def of(source: SourceType, sourceRecordId: String, position: Int): Either[String, String] =
    if (source == null) Left("mention source is missing")
    else if (position < 1) Left(s"author position must be >= 1, got $position")
    else
      StableId
        .requireText("mention source record ID", sourceRecordId)
        .flatMap(r =>
          StableId.derive(IdNamespace.Mention, Vector(source.wire, r, position.toString))
        )
}

/**
 * Undirected coauthor pair canonicalization.
 *
 * Rule: researcher A must sort strictly before researcher B by plain `String` comparison
 * (`a.compareTo(b) < 0`). Equal IDs are rejected (no self pairs). [[canonical]] orders any two
 * distinct IDs; [[isCanonical]] checks a stored pair.
 *
 * Mixed forms: `researcher-identity:v1:...` and `researcher:v1:orcid:...` first differ at offset
 * 10, where `-` (0x2D) sorts before `:` (0x3A), so every identity ID sorts before every ORCID-based
 * ID. Two ORCID-based IDs sort by their ORCID iD (digits before `X`); two identity IDs sort by hex.
 * All researcher IDs are ASCII and each researcher has exactly one spelling (normalized ORCID,
 * uppercase `X`), so `String`, UTF-8 byte, Spark SQL, and Hadoop `Text` order agree, and the same
 * researcher can never appear as two different strings in a pair.
 */
object CoauthorPair {
  def isCanonical(a: String, b: String): Boolean = a != null && b != null && a.compareTo(b) < 0

  def canonical(x: String, y: String): Either[String, (String, String)] =
    if (x == null || y == null) Left("pair member is missing")
    else {
      val c = x.compareTo(y)
      if (c == 0) Left(s"self pair rejected: $x")
      else if (c < 0) Right((x, y))
      else Right((y, x))
    }
}

/**
 * Coauthor edge IDs: `coauthor-edge:v1:` + sha256(`coauthor-edge`, `v1`, researcher A, researcher
 * B, window start year, window end year, coauthor policy version), with (A, B) in canonical order.
 * A non-canonical pair is rejected, not silently reordered.
 */
object CoauthorEdgeId {
  def of(
      researcherA: String,
      researcherB: String,
      window: TimeWindow,
      policyVersion: String
  ): Either[String, String] =
    if (!ResearcherId.isWellFormed(researcherA)) Left(s"malformed researcher ID: $researcherA")
    else if (!ResearcherId.isWellFormed(researcherB))
      Left(s"malformed researcher ID: $researcherB")
    else if (!CoauthorPair.isCanonical(researcherA, researcherB))
      Left("researcher A must sort strictly before researcher B")
    else if (window == null || !window.isValid) Left(s"invalid window: $window")
    else
      StableId
        .requireText("coauthor policy version", policyVersion)
        .flatMap(p =>
          StableId.derive(
            IdNamespace.CoauthorEdge,
            Vector(
              researcherA,
              researcherB,
              window.startYear.toString,
              window.endYear.toString,
              p
            )
          )
        )
}

/**
 * Graph edge IDs: `graph-edge:v1:` + sha256(`graph-edge`, `v1`, edge type token, endpoint 1,
 * endpoint 2, policy version, source evidence). For undirected edge types the endpoints must be in
 * canonical order (endpoint 1 sorts strictly before endpoint 2).
 */
object GraphEdgeId {
  def of(
      edgeType: EdgeType,
      fromId: String,
      toId: String,
      policyVersion: String,
      sourceEvidence: String
  ): Either[String, String] =
    if (edgeType == null) Left("edge type is missing")
    else if (!StableId.isWellFormed(fromId)) Left(s"malformed endpoint ID: $fromId")
    else if (!StableId.isWellFormed(toId)) Left(s"malformed endpoint ID: $toId")
    else if (edgeType.undirected && !CoauthorPair.isCanonical(fromId, toId))
      Left(s"${edgeType.wire} endpoints must be in canonical order")
    else
      for {
        p <- StableId.requireText("policy version", policyVersion)
        e <- StableId.requireText("source evidence", sourceEvidence)
        id <- StableId.derive(IdNamespace.GraphEdge, Vector(edgeType.wire, fromId, toId, p, e))
      } yield id
}

/**
 * Community IDs (formula v1): `community:v1:` + sha256(`community`, `v1`, window start year, window
 * end year, community label), joined by U+001F as in [[StableId]].
 *
 * The community label is the Spark `communityId` column of the `communities`,
 * `researcher-communities`, and `cross-community-edges` tables (today
 * `community:<window>:<representative researcher ID>`), used exactly as written: it is not trimmed
 * or normalized, and core never parses it. A Spark label is never a well-formed stable ID (its
 * second segment is a window, not `v1`), so a label and a community ID cannot be confused. The
 * window is a part because a label is only unique within its window.
 */
object CommunityId {
  def of(communityLabel: String, window: TimeWindow): Either[String, String] =
    if (window == null || !window.isValid) Left("community window is missing or invalid")
    else
      StableId
        .requireText("community label", communityLabel)
        .flatMap(label =>
          StableId.derive(
            IdNamespace.Community,
            Vector(window.startYear.toString, window.endYear.toString, label)
          )
        )
}

/**
 * Evidence IDs (formula v1, `evidence-item-v2` part list): `evidence:v1:` + sha256 of these parts,
 * joined by U+001F as in [[StableId]]. The `v1` in the prefix is the stable-ID format version
 * shared by every namespace; the part list below is the one for `evidence-item-v2`, which added
 * `value` and `relatedCommunityId`. `evidence-item-v1` items are not accepted, so no accepted item
 * carries an ID computed with the older list. Every field of an [[EvidenceItem]] that can tell two
 * evidence items apart is a part, in record field order; an absent optional value is the empty
 * string, and each list is written as its element count followed by its elements.
 *
 * {{{
 * "evidence", "v1",
 * evidence type token,
 * target ID,
 * work ID                              ("" when absent),
 * source URI,
 * chunk ID                             ("" when absent),
 * graph path node count                ("0" when absent), then node 1, ..., node n,
 * metric token                         ("" when absent),
 * value                                ("" when absent),
 * window start year, window end year   ("", "" when absent),
 * community ID                         ("" when absent),
 * related community ID                 ("" when absent),
 * text hash                            ("" when absent),
 * provenance source dataset token,
 * provenance source record ID,
 * provenance snapshot,
 * provenance run ID,
 * provenance producer,
 * provenance policy version            ("" when absent),
 * provenance derivedFrom count, then derivedFrom 1, ..., derivedFrom m (stored order)
 * }}}
 *
 * Not part of the ID: `schemaVersion` and `provenance.schemaVersion` (versioning, not identity),
 * `evidenceId` itself, `score` (a retrieval-time ranking of the same evidence), and `text` (it is
 * bound through `textHash`, which the validator checks against `text`). The empty string is never a
 * legal present value (present optional IDs must be well-formed, present values canonical
 * [[MetricValue]] strings, present policy versions and community labels non-blank), and lists carry
 * their count, so the part list is unambiguous.
 *
 * Shape rules (checked here and by EvidenceItem's validator; a field not listed for a shape must be
 * absent):
 *
 *   - METRIC: `metric`, `window`, and `value` are set, and `value` is the canonical [[MetricValue]]
 *     form for the metric's kind. A researcher-level metric targets a researcher ID. A
 *     community-level metric (`COMMUNITY_SIZE`, `CROSS_COMMUNITY_EDGE_COUNT`) targets a community
 *     ID and also sets `communityId` to that community's label, with `targetId ==
 *     CommunityId.of(communityId, window)`.
 *   - COMMUNITY, researcher target (membership): `communityId` (the label of the researcher's
 *     community) and `window`.
 *   - COMMUNITY, community target (neighbor): `communityId` (the target's label, bound as above),
 *     `relatedCommunityId` (the label of a different community joined to it by at least one
 *     coauthor edge in the window), and `window`.
 *   - GRAPH_PATH: `graphPath`, at least two well-formed stable IDs whose last node is the target;
 *     `window` is optional.
 *
 * A metric, a value, a community label, a related community label, or a path on any other type is
 * rejected.
 */
object EvidenceId {

  private val RelatedOnlyOnNeighbor =
    "relatedCommunityId is set only on COMMUNITY evidence that targets a community"

  private def isCommunityTarget(id: String): Boolean =
    StableId.isWellFormed(id, Vector(IdNamespace.Community))

  private def isResearcherTarget(id: String): Boolean =
    StableId.isWellFormed(id, IdNamespace.researcherNamespaces)

  private def boundTo(targetId: String, label: String, window: TimeWindow): Option[String] =
    if (CommunityId.of(label, window) == Right(targetId)) None
    else Some("targetId must equal CommunityId.of(communityId, window)")

  private def metricShape(
      targetId: String,
      metric: CollaborationMetric,
      value: String,
      window: TimeWindow,
      communityId: Option[String],
      relatedCommunityId: Option[String]
  ): Option[String] =
    if (relatedCommunityId.isDefined) Some(RelatedOnlyOnNeighbor)
    else if (!MetricValue.isCanonicalFor(metric, value))
      Some(s"value is not the canonical ${MetricValue.kindName(metric)} form for ${metric.wire}")
    else if (metric.communityLevel) {
      if (!isCommunityTarget(targetId)) Some(s"${metric.wire} evidence targets a community ID")
      else
        communityId match {
          case None        => Some(s"${metric.wire} evidence needs communityId")
          case Some(label) => boundTo(targetId, label, window)
        }
    } else if (communityId.isDefined)
      Some("communityId is set on METRIC evidence only for a community-level metric")
    else if (!isResearcherTarget(targetId)) Some(s"${metric.wire} evidence targets a researcher ID")
    else None

  private def communityShape(
      targetId: String,
      window: TimeWindow,
      communityId: Option[String],
      relatedCommunityId: Option[String]
  ): Option[String] =
    communityId match {
      case None => Some("COMMUNITY evidence needs communityId")
      case Some(label) =>
        if (isResearcherTarget(targetId)) {
          if (relatedCommunityId.isDefined) Some(RelatedOnlyOnNeighbor) else None
        } else if (isCommunityTarget(targetId))
          relatedCommunityId match {
            case None =>
              Some("COMMUNITY evidence that targets a community needs relatedCommunityId")
            case Some(related) if related == label =>
              Some("relatedCommunityId must differ from communityId")
            case Some(_) => boundTo(targetId, label, window)
          }
        else Some("COMMUNITY evidence targets a researcher ID or a community ID")
    }

  /** Shape errors for the type-specific inputs, or None when the combination is allowed. */
  def shapeError(
      evidenceType: EvidenceType,
      targetId: String,
      metric: Option[CollaborationMetric],
      value: Option[String],
      window: Option[TimeWindow],
      communityId: Option[String],
      relatedCommunityId: Option[String],
      graphPath: Option[Vector[String]]
  ): Option[String] = {
    val isMetric = evidenceType == EvidenceType.Metric
    val isCommunity = evidenceType == EvidenceType.Community
    if (evidenceType == null) Some("evidence type is missing")
    else if (
      metric == null || value == null || window == null || communityId == null ||
      relatedCommunityId == null || graphPath == null
    )
      Some("an optional evidence input is null")
    else if (window.exists(w => (w eq null) || !w.isValid)) Some("window is invalid")
    else if (metric.exists(_ eq null)) Some("metric is null")
    else if (value.exists(_ eq null)) Some("value is null")
    else if (isMetric != metric.isDefined) Some("metric is set exactly on METRIC evidence")
    else if (isMetric != value.isDefined) Some("value is set exactly on METRIC evidence")
    else if ((isMetric || isCommunity) && window.isEmpty)
      Some(s"${evidenceType.wire} evidence needs a window")
    else if (communityId.exists(c => (c eq null) || c.trim.isEmpty)) Some("communityId is empty")
    else if (relatedCommunityId.exists(c => (c eq null) || c.trim.isEmpty))
      Some("relatedCommunityId is empty")
    else if ((evidenceType == EvidenceType.GraphPath) != graphPath.isDefined)
      Some("graphPath is set exactly on GRAPH_PATH evidence")
    else if (isMetric)
      metricShape(targetId, metric.get, value.get, window.get, communityId, relatedCommunityId)
    else if (isCommunity) communityShape(targetId, window.get, communityId, relatedCommunityId)
    else if (communityId.isDefined)
      Some("communityId is set only on COMMUNITY and community-level METRIC evidence")
    else if (relatedCommunityId.isDefined) Some(RelatedOnlyOnNeighbor)
    else
      graphPath.flatMap { p =>
        if (p.size < 2) Some("graphPath needs at least two nodes")
        else if (p.exists(n => !StableId.isWellFormed(n))) Some("graphPath has a malformed node ID")
        else if (p.last != targetId) Some("the last graphPath node must be the target ID")
        else None
      }
  }

  private def optionalId(
      label: String,
      value: Option[String],
      namespace: String
  ): Either[String, String] =
    if (value == null) Left(s"$label is null")
    else
      value match {
        case None                                                   => Right("")
        case Some(v) if StableId.isWellFormed(v, Vector(namespace)) => Right(v)
        case Some(v) => Left(s"$label is not a $namespace:v1: ID: $v")
      }

  private def provenanceParts(p: Provenance): Either[String, Vector[String]] =
    if (p == null) Left("evidence provenance is missing")
    else if (p.sourceDataset == null) Left("provenance source dataset is missing")
    else if (!RunId.isWellFormed(p.runId)) Left(s"malformed run ID: ${p.runId}")
    else if (p.policyVersion == null || p.policyVersion.exists(v => v == null || v.trim.isEmpty))
      Left("provenance policy version is null or empty")
    else if (p.derivedFrom == null || p.derivedFrom.contains(null))
      Left("provenance derivedFrom is null or holds a null")
    else
      for {
        r <- StableId.requireText("provenance source record ID", p.sourceRecordId)
        s <- StableId.requireText("provenance snapshot", p.snapshot)
        c <- StableId.requireText("provenance producer", p.producer)
      } yield Vector(
        p.sourceDataset.wire,
        r,
        s,
        p.runId,
        c,
        p.policyVersion.getOrElse(""),
        p.derivedFrom.size.toString
      ) ++ p.derivedFrom

  /** The evidence ID of the given fields (see the formula above). */
  def of(
      evidenceType: EvidenceType,
      targetId: String,
      workId: Option[String],
      sourceUri: String,
      chunkId: Option[String],
      graphPath: Option[Vector[String]],
      metric: Option[CollaborationMetric],
      value: Option[String],
      window: Option[TimeWindow],
      communityId: Option[String],
      relatedCommunityId: Option[String],
      textHash: Option[String],
      provenance: Provenance
  ): Either[String, String] =
    if (textHash == null || textHash.exists(h => !Sha256.isContentHash(h)))
      Left("text hash must be sha256:<64 lowercase hex>")
    else if (!StableId.isWellFormed(targetId)) Left(s"malformed evidence target ID: $targetId")
    else
      shapeError(
        evidenceType,
        targetId,
        metric,
        value,
        window,
        communityId,
        relatedCommunityId,
        graphPath
      ) match {
        case Some(reason) => Left(reason)
        case None =>
          val path = graphPath.getOrElse(Vector.empty)
          for {
            w <- optionalId("workId", workId, IdNamespace.Work)
            u <- StableId.requireText("source URI", sourceUri)
            c <- optionalId("chunkId", chunkId, IdNamespace.Chunk)
            p <- provenanceParts(provenance)
            id <- StableId.derive(
              IdNamespace.Evidence,
              Vector(evidenceType.wire, targetId, w, u, c, path.size.toString) ++ path ++
                Vector(
                  metric.map(_.wire).getOrElse(""),
                  value.getOrElse(""),
                  window.map(_.startYear.toString).getOrElse(""),
                  window.map(_.endYear.toString).getOrElse(""),
                  communityId.getOrElse(""),
                  relatedCommunityId.getOrElse(""),
                  textHash.getOrElse("")
                ) ++ p
            )
          } yield id
      }

  /** The evidence ID recomputed from an item's own fields (its stored `evidenceId` is ignored). */
  def ofItem(e: EvidenceItem): Either[String, String] =
    if (e == null) Left("evidence item is null")
    else
      of(
        e.evidenceType,
        e.targetId,
        e.workId,
        e.sourceUri,
        e.chunkId,
        e.graphPath,
        e.metric,
        e.value,
        e.window,
        e.communityId,
        e.relatedCommunityId,
        e.textHash,
        e.provenance
      )
}

/**
 * Evidence bundle IDs: `evidence-bundle:v1:` + sha256(`evidence-bundle`, `v1`, query ID, then the
 * distinct evidence IDs in ascending `String` order). Item order does not change the ID.
 */
object EvidenceBundleId {
  def of(queryId: String, evidenceIds: Vector[String]): Either[String, String] =
    if (evidenceIds == null) Left("evidence IDs are missing")
    else if (evidenceIds.exists(id => !StableId.isWellFormed(id, Vector(IdNamespace.Evidence))))
      Left("malformed evidence ID in bundle")
    else
      StableId
        .requireText("query ID", queryId)
        .flatMap(q => StableId.derive(IdNamespace.EvidenceBundle, q +: evidenceIds.distinct.sorted))
}

/**
 * Chunk or profile IDs: `chunk:v1:` + sha256(`chunk`, `v1`, entity ID, source version, document
 * type, ordinal, text content hash).
 */
object ChunkId {
  def of(
      entityId: String,
      sourceVersion: String,
      documentType: String,
      ordinal: Int,
      textHash: String
  ): Either[String, String] =
    if (!StableId.isWellFormed(entityId)) Left(s"malformed entity ID: $entityId")
    else if (ordinal < 0) Left(s"ordinal must be >= 0, got $ordinal")
    else if (!Sha256.isContentHash(textHash)) Left("text hash must be sha256:<64 lowercase hex>")
    else
      for {
        v <- StableId.requireText("source version", sourceVersion)
        d <- StableId.requireText("document type", documentType)
        id <- StableId.derive(IdNamespace.Chunk, Vector(entityId, v, d, ordinal.toString, textHash))
      } yield id
}

/**
 * The attempt part of a run ID: 128 bits written as exactly 32 lowercase hex characters.
 *
 * The caller generates it (from a cryptographically secure source) once per run attempt and records
 * it in the run manifest. ID code never generates it and never reads a clock, so a run ID is
 * reproducible from its manifest.
 */
object RunNonce {
  private val Pattern = "[0-9a-f]{32}".r.pattern
  def isValid(nonce: String): Boolean = nonce != null && Pattern.matcher(nonce).matches()
}

/**
 * Run input fingerprint: `sha256:` + hex SHA-256 of
 * `run-fingerprint US v1 US stage US code version US input manifest digest US config digest`. Both
 * digests are content hashes (`sha256:<64 lowercase hex>`). Two attempts with identical inputs
 * share a fingerprint. Hand check: `printf 'run-fingerprint\x1fv1\x1f<stage>\x1f...' | sha256sum`.
 */
object RunFingerprint {
  val Domain = "run-fingerprint"

  def of(
      stage: String,
      codeVersion: String,
      inputManifestDigest: String,
      configDigest: String
  ): Either[String, String] =
    for {
      s <- StableId.requireText("stage", stage).flatMap(StableId.noControlChars("stage", _))
      c <- StableId
        .requireText("code version", codeVersion)
        .flatMap(StableId.noControlChars("code version", _))
      i <- digest("input manifest digest", inputManifestDigest)
      g <- digest("config digest", configDigest)
      h <- StableId.hashParts(Domain, Vector(s, c, i, g))
    } yield "sha256:" + h

  private def digest(label: String, value: String): Either[String, String] =
    if (Sha256.isContentHash(value)) Right(value)
    else Left(s"$label must be sha256:<64 lowercase hex>")
}

/**
 * Run IDs (timestamp-independent, one per attempt): `run:v1:` + sha256(`run`, `v1`, input
 * fingerprint, attempt nonce), where the fingerprint is [[RunFingerprint.of]] and the nonce is a
 * caller-supplied [[RunNonce]]. Two attempts with identical inputs get different run IDs (different
 * nonces) and the same fingerprint. The run ID, nonce, and fingerprint are stored in the immutable
 * [[RunManifest]].
 */
object RunId {
  def fromFingerprint(fingerprint: String, attemptNonce: String): Either[String, String] =
    if (!Sha256.isContentHash(fingerprint)) Left("fingerprint must be sha256:<64 lowercase hex>")
    else if (!RunNonce.isValid(attemptNonce))
      Left("attempt nonce must be 32 lowercase hex characters (128 bits)")
    else StableId.derive(IdNamespace.Run, Vector(fingerprint, attemptNonce))

  def of(
      stage: String,
      codeVersion: String,
      inputManifestDigest: String,
      configDigest: String,
      attemptNonce: String
  ): Either[String, String] =
    RunFingerprint
      .of(stage, codeVersion, inputManifestDigest, configDigest)
      .flatMap(fromFingerprint(_, attemptNonce))

  def isWellFormed(id: String): Boolean = StableId.isWellFormed(id, Vector(IdNamespace.Run))
}

/**
 * Venue, institution, and topic IDs: `<namespace>:v1:` + sha256(`<namespace>`, `v1`, source
 * namespace token, source key), where `<namespace>` is `venue`, `institution`, or `topic` and the
 * source namespace token matches `[a-z0-9][a-z0-9-]*` (for example `dblp-venue`).
 */
object EntityKeyId {
  def of(idNamespace: String, sourceNamespace: String, sourceKey: String): Either[String, String] =
    if (
      !Vector(IdNamespace.Venue, IdNamespace.Institution, IdNamespace.Topic).contains(idNamespace)
    )
      Left(s"not an entity-key namespace: $idNamespace")
    else if (!SourceNamespaceToken.isValid(sourceNamespace))
      Left(s"invalid source namespace token: $sourceNamespace")
    else
      StableId
        .requireText("source key", sourceKey)
        .map(_.trim)
        .flatMap(k => StableId.derive(idNamespace, Vector(sourceNamespace, k)))
}

/**
 * Dataset snapshot IDs: `dataset-snapshot:v1:` + sha256(`dataset-snapshot`, `v1`, source type
 * token, snapshot label).
 */
object DatasetSnapshotId {
  def of(source: SourceType, snapshot: String): Either[String, String] =
    if (source == null) Left("snapshot source is missing")
    else
      StableId
        .requireText("snapshot", snapshot)
        .flatMap(s => StableId.derive(IdNamespace.DatasetSnapshot, Vector(source.wire, s)))
}

/**
 * Match decision IDs (`match-decision-v2` part lists; the `v1` in the prefix is the stable-ID
 * format version shared by every namespace). A decision is made at one of two stages, and the stage
 * is part of the ID, so a policy decision and the LLM adjudication that supersedes it never share
 * an ID or an EntityLinkCache key:
 *
 * {{{
 * policy stage      (modelVersion and promptVersion absent), [[of]]:
 *   "match-decision", "v1", source ID, target ID, policy version, run ID
 * adjudicated stage (modelVersion and promptVersion present), [[adjudicated]]:
 *   "match-decision", "v1", source ID, target ID, policy version, run ID,
 *   "llm-adjudication", model version, prompt version
 * }}}
 *
 * The policy-stage list is the `match-decision-v1` formula unchanged, so every existing policy
 * decision keeps its ID. The two lists have different part counts and parts cannot contain U+001F,
 * so no policy ID equals an adjudicated ID. Uniqueness rests on this contract: within one run, a
 * (source, target) pair under one policy version gets at most one policy decision and at most one
 * adjudication per (model version, prompt version). The outcome, confidence, features, and decision
 * time are the decision's content, not its identity: they are deliberately not parts, so two
 * contradictory decisions for one pair, stage, and run collide on one ID (a detectable defect)
 * instead of coexisting under two keys. [[ofDecision]] picks the formula from a record.
 */
object MatchDecisionId {

  /** The stage marker part of an adjudicated decision ID. */
  val AdjudicationStage = "llm-adjudication"

  /** The policy-stage (deterministic, no LLM) decision ID. */
  def of(
      sourceId: String,
      targetId: String,
      policyVersion: String,
      runId: String
  ): Either[String, String] =
    baseParts(sourceId, targetId, policyVersion, runId)
      .flatMap(parts => StableId.derive(IdNamespace.MatchDecision, parts))

  /** The ID of an LLM-adjudicated decision, made by `modelVersion` with `promptVersion`. */
  def adjudicated(
      sourceId: String,
      targetId: String,
      policyVersion: String,
      runId: String,
      modelVersion: String,
      promptVersion: String
  ): Either[String, String] =
    for {
      base <- baseParts(sourceId, targetId, policyVersion, runId)
      m <- StableId.requireText("model version", modelVersion)
      p <- StableId.requireText("prompt version", promptVersion)
      id <- StableId.derive(IdNamespace.MatchDecision, base ++ Vector(AdjudicationStage, m, p))
    } yield id

  /**
   * The decision ID a record must carry: [[adjudicated]] when both `modelVersion` and
   * `promptVersion` are set, [[of]] when neither is, and `Left` when only one is.
   */
  def ofDecision(d: MatchDecision): Either[String, String] =
    if (d == null) Left("match decision is null")
    else if (d.modelVersion == null || d.promptVersion == null)
      Left("modelVersion or promptVersion is null")
    else
      (d.modelVersion, d.promptVersion) match {
        case (None, None) => of(d.sourceId, d.targetId, d.policyVersion, d.runId)
        case (Some(m), Some(p)) =>
          adjudicated(d.sourceId, d.targetId, d.policyVersion, d.runId, m, p)
        case _ => Left("modelVersion and promptVersion must be set together")
      }

  private def baseParts(
      sourceId: String,
      targetId: String,
      policyVersion: String,
      runId: String
  ): Either[String, Vector[String]] =
    if (!RunId.isWellFormed(runId)) Left(s"malformed run ID: $runId")
    else
      for {
        s <- StableId.requireText("source ID", sourceId)
        t <- StableId.requireText("target ID", targetId)
        p <- StableId.requireText("policy version", policyVersion)
      } yield Vector(s, t, p, runId)
}
