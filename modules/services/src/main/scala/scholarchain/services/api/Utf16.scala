package scholarchain.services.api

import java.io.ByteArrayOutputStream
import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}

/**
 * Well-formed UTF-16 checks and lossless encodings for untrusted text.
 *
 * `String.getBytes(UTF_8)` replaces every unpaired surrogate with `?`, so two different strings can
 * encode to the same bytes. Untrusted text that is hashed, used as a key, or compared must
 * therefore be checked with [[unpairedSurrogateAt]] (and refused) or encoded with [[strictUtf8]],
 * which fails rather than substitutes.
 */
object Utf16 {

  /** The index of the first unpaired surrogate in `s`, or -1 when `s` is well-formed UTF-16. */
  def unpairedSurrogateAt(s: String): Int = {
    var i = 0
    var found = -1
    while (found < 0 && i < s.length) {
      val c = s.charAt(i)
      if (Character.isHighSurrogate(c)) {
        if (i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1))) i += 2
        else found = i
      } else if (Character.isLowSurrogate(c)) found = i
      else i += 1
    }
    found
  }

  def isWellFormed(s: String): Boolean = unpairedSurrogateAt(s) < 0

  /** `s` with every unpaired surrogate replaced by U+FFFD, for echoing untrusted names safely. */
  def printable(s: String): String =
    if (isWellFormed(s)) s
    else {
      val sb = new StringBuilder(s.length)
      var i = 0
      while (i < s.length) {
        val c = s.charAt(i)
        if (
          Character
            .isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1))
        ) {
          sb.append(c).append(s.charAt(i + 1)); i += 2
        } else if (Character.isSurrogate(c)) { sb.append('�'); i += 1 }
        else { sb.append(c); i += 1 }
      }
      sb.toString
    }

  /**
   * The UTF-8 bytes of `s`, or Left when `s` has an unpaired surrogate (never a substitution).
   */
  def strictUtf8(s: String): Either[String, Array[Byte]] =
    try {
      val buf = StandardCharsets.UTF_8
        .newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .encode(CharBuffer.wrap(s))
      val out = new Array[Byte](buf.remaining())
      buf.get(out)
      Right(out)
    } catch {
      case _: CharacterCodingException =>
        Left(s"the text has an unpaired UTF-16 surrogate at index ${unpairedSurrogateAt(s)}")
    }

  /** `bytes` decoded as UTF-8, or Left when they are not valid UTF-8 (never a substitution). */
  def strictDecode(bytes: Array[Byte]): Either[String, String] =
    try
      Right(
        StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString
      )
    catch {
      case _: CharacterCodingException => Left("the bytes are not valid UTF-8")
    }

  /**
   * A lossless byte form of any Java string (generalized UTF-8): well-formed text is its UTF-8
   * encoding, and an unpaired surrogate is its own 3-byte form, which no strict UTF-8 decoder
   * accepts. Used where a string must become request bytes without changing what was sent.
   */
  def losslessBytes(s: String): Array[Byte] =
    strictUtf8(s) match {
      case Right(b) => b
      case Left(_) =>
        val out = new ByteArrayOutputStream(s.length * 3)
        var i = 0
        while (i < s.length) {
          val cp = s.codePointAt(i)
          val n = Character.charCount(cp)
          if (Character.isSurrogate(s.charAt(i)) && n == 1) {
            out.write(0xe0 | (cp >> 12))
            out.write(0x80 | ((cp >> 6) & 0x3f))
            out.write(0x80 | (cp & 0x3f))
          } else out.write(s.substring(i, i + n).getBytes(StandardCharsets.UTF_8))
          i += n
        }
        out.toByteArray
    }
}
