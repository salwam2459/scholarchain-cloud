package scholarchain.rag.llm

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

import scholarchain.core.Sha256

/**
 * A versioned prompt template loaded from a classpath resource (the reviewed copy lives under
 * `prompts/`; a test keeps both identical).
 *
 * Template format: the first line is `prompt-version: <version>`; the body follows. The body holds
 * fixed instructions with `{{NAME}}` placeholders that the code fills with fixed vocabulary (never
 * with user or retrieved text), and exactly one data section: the begin delimiter, the data
 * placeholder, and the end delimiter, each exactly once, in that order. Only the data placeholder
 * receives untrusted content, and that content is JSON written by [[StrictJson.forPrompt]], which
 * cannot contain a delimiter.
 */
final case class PromptTemplate(
    promptVersion: String,
    body: String,
    dataBegin: String,
    dataEnd: String,
    dataPlaceholder: String
) {

  /** SHA-256 of the template body (recorded in every audit record). */
  def templateHash: String = Sha256.contentHash(body)

  /**
   * The prompt: placeholders filled with fixed vocabulary, then the data JSON in the data section.
   * `dataJson` must come from [[StrictJson.forPrompt]].
   */
  def render(fixed: Vector[(String, String)], dataJson: String): String = {
    val head = fixed.foldLeft(body) { case (b, (k, v)) => b.replace(k, v) }
    val i = head.indexOf(dataPlaceholder)
    head.substring(0, i) + dataJson + head.substring(i + dataPlaceholder.length)
  }
}

object PromptTemplate {
  private val Header = "prompt-version: "

  private def count(text: String, part: String): Int =
    if (part.isEmpty) 0
    else {
      var n = 0
      var i = text.indexOf(part)
      while (i >= 0) { n += 1; i = text.indexOf(part, i + 1) }
      n
    }

  /** Reads a UTF-8 classpath resource. */
  def resourceText(resource: String): Either[String, String] =
    Option(getClass.getClassLoader.getResourceAsStream(resource)) match {
      case None => Left(s"$resource: prompt resource not found")
      case Some(in) =>
        try {
          val out = new ByteArrayOutputStream()
          val buf = new Array[Byte](8192)
          var n = in.read(buf)
          while (n >= 0) { out.write(buf, 0, n); n = in.read(buf) }
          Right(new String(out.toByteArray, StandardCharsets.UTF_8))
        } finally in.close()
    }

  /**
   * Checks and builds a template: the header names `expectedVersion`, every fixed placeholder
   * occurs, and the data section is well formed.
   */
  def parse(
      expectedVersion: String,
      raw: String,
      fixedPlaceholders: Vector[String],
      dataBegin: String,
      dataEnd: String,
      dataPlaceholder: String
  ): Either[Vector[String], PromptTemplate] = {
    val text = raw.replace("\r\n", "\n")
    val nl = text.indexOf('\n')
    val first = if (nl < 0) text else text.substring(0, nl)
    val body = if (nl < 0) "" else text.substring(nl + 1)
    val errors = Vector.newBuilder[String]
    if (first != Header + expectedVersion)
      errors += s"first line must be '$Header$expectedVersion', got '$first'"
    fixedPlaceholders.foreach { p =>
      if (count(body, p) < 1) errors += s"placeholder $p is missing"
    }
    Vector(dataBegin, dataEnd, dataPlaceholder).foreach { m =>
      val n = count(body, m)
      if (n != 1) errors += s"$m must occur exactly once, found $n"
    }
    val b = body.indexOf(dataBegin)
    val d = body.indexOf(dataPlaceholder)
    val e = body.indexOf(dataEnd)
    if (!(b >= 0 && b < d && d < e)) errors += s"$dataPlaceholder must lie between the delimiters"
    val found = errors.result()
    if (found.nonEmpty) Left(found)
    else Right(PromptTemplate(expectedVersion, body, dataBegin, dataEnd, dataPlaceholder))
  }

  /** [[resourceText]] then [[parse]], with the resource name on every error. */
  def load(
      resource: String,
      expectedVersion: String,
      fixedPlaceholders: Vector[String],
      dataBegin: String,
      dataEnd: String,
      dataPlaceholder: String
  ): Either[Vector[String], PromptTemplate] =
    resourceText(resource).left
      .map(Vector(_))
      .flatMap(t =>
        parse(expectedVersion, t, fixedPlaceholders, dataBegin, dataEnd, dataPlaceholder).left
          .map(_.map(e => s"$resource: $e"))
      )
}
