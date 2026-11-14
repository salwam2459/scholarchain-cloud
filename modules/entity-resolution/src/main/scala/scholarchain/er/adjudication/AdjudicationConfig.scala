package scholarchain.er.adjudication

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

import scala.util.Try

import com.typesafe.config.{Config, ConfigFactory, ConfigParseOptions}
import scholarchain.core.Sha256
import scholarchain.core.config.ConfigLoader
import scholarchain.er.policy.ErPolicy

/**
 * The versions and size bounds of LLM adjudication (`adjudication-v1.conf`). The band and the
 * per-run cap are not here: they are core's [[scholarchain.core.config.EntityResolutionSettings]]
 * of the [[ErPolicy]]. Every value comes from configuration; the loader fails closed.
 */
final case class AdjudicationConfig(
    adjudicationVersion: String,
    policyVersion: String,
    promptVersion: String,
    promptResource: String,
    maxFieldChars: Int,
    maxCoauthorsPerSide: Int,
    maxResponseChars: Int,
    maxCitedFields: Int,
    maxCitedIdentifiers: Int,
    maxReasonCodes: Int
)

object AdjudicationConfig {
  val Resource = "scholarchain/er/adjudication-v1.conf"
  val Root = "er-adjudication"

  /** Versions fixed by the code in this module; the configuration must name the same ones. */
  val AdjudicationVersion = "er-adjudication-v1"
  val RequestSchemaVersion: String = AdjudicationRequest.SchemaVersion
  val ResponseSchemaVersion: String = AdjudicationResponse.SchemaVersion
  val SelectionVersion: String = BandSelection.Version
  val CacheKeyVersion: String = AdjudicationCache.KeyVersion

  private val strict = ConfigParseOptions.defaults().setAllowMissing(false)

  type Result[A] = Either[Vector[String], A]

  def load(policy: ErPolicy): Result[AdjudicationConfig] =
    Try(ConfigFactory.parseResources(getClass.getClassLoader, Resource, strict)).toEither.left
      .map(e => Vector(s"$Resource: ${e.getMessage}"))
      .flatMap(c => fromConfig(c, policy))

  def fromConfig(c: Config, policy: ErPolicy): Result[AdjudicationConfig] = {
    val errors = Vector.newBuilder[String]
    def at(k: String) = s"$Root.$k"
    def str(k: String): String =
      Try(c.getString(at(k))).fold(e => { errors += s"${at(k)}: ${e.getMessage}"; "" }, identity)
    def int(k: String, lo: Int): Int =
      Try(c.getInt(at(k))).fold(
        e => { errors += s"${at(k)}: ${e.getMessage}"; 0 },
        n => { if (n < lo) errors += s"${at(k)}: must be >= $lo, got $n"; n }
      )
    // Fail closed: a present version must equal the code's constant exactly. A blank, whitespace,
    // or placeholder value is refused naming the key; it is never kept as an empty version in
    // adjudication provenance.
    def expect(k: String, expected: String): String =
      Try(c.getString(at(k))).fold(
        e => { errors += s"${at(k)}: ${e.getMessage}"; "" },
        v => {
          if (v != expected) errors += s"${at(k)}: expected '$expected', got '$v'"
          v
        }
      )
    def token(k: String): String = {
      val v = str(k)
      if (
        v.isEmpty || v.exists(ch => ch.isWhitespace || ch.isControl) ||
        v == ConfigLoader.Placeholder
      )
        errors += s"${at(k)}: must be non-empty without whitespace and not ${ConfigLoader.Placeholder}"
      v
    }
    val version = expect("adjudication-version", AdjudicationVersion)
    val policyVersion = expect("policy-version", policy.policyVersion)
    val promptVersion = token("prompt-version")
    val promptResource = token("prompt-resource")
    expect("request-schema-version", RequestSchemaVersion)
    expect("response-schema-version", ResponseSchemaVersion)
    expect("selection-version", SelectionVersion)
    expect("cache-key-version", CacheKeyVersion)
    val cfg = AdjudicationConfig(
      version,
      policyVersion,
      promptVersion,
      promptResource,
      int("max-field-chars", 1),
      int("max-coauthors-per-side", 0),
      int("max-response-chars", 1),
      int("max-cited-fields", 1),
      int("max-cited-identifiers", 0),
      int("max-reason-codes", 1)
    )
    // Human scope decision 9: the per-run cap stays, and 0 is not allowed (core checks >= 1 too).
    if (policy.settings.maxAdjudicationsPerRun < 1)
      errors += "scholarchain.entity-resolution.max-adjudications-per-run: must be >= 1"
    val found = errors.result()
    if (found.nonEmpty) Left(found) else Right(cfg)
  }
}

/**
 * The versioned adjudication prompt template. The resource's first line is `prompt-version: <v>`
 * and must equal the configured prompt version; the body must hold each placeholder exactly once.
 * `{{CANDIDATE_DATA}}` is substituted last and only once, so data text is never read as a
 * placeholder. Line endings are normalized to LF before hashing and rendering.
 */
final case class AdjudicationPrompt(promptVersion: String, body: String) {

  /** SHA-256 of the template body (recorded in every adjudication audit record). */
  def templateHash: String = Sha256.contentHash(body)

  /** The prompt for one request: fixed instructions, then the delimited data section. */
  def render(request: AdjudicationRequest): String = {
    val head = body
      .replace(AdjudicationPrompt.SchemaPlaceholder, AdjudicationResponse.SchemaVersion)
      .replace(AdjudicationPrompt.ReasonCodesPlaceholder, AdjudicationPrompt.reasonCodeList)
    val i = head.indexOf(AdjudicationPrompt.DataPlaceholder)
    head.substring(0, i) + request.dataJson +
      head.substring(i + AdjudicationPrompt.DataPlaceholder.length)
  }
}

object AdjudicationPrompt {
  val SchemaPlaceholder = "{{RESPONSE_SCHEMA_VERSION}}"
  val ReasonCodesPlaceholder = "{{REASON_CODES}}"
  val DataPlaceholder = "{{CANDIDATE_DATA}}"
  val DataBegin = "<candidate_data>"
  val DataEnd = "</candidate_data>"
  private val Header = "prompt-version: "

  def reasonCodeList: String =
    AdjudicationResponse.ReasonCodes.map(c => "\"" + c + "\"").mkString(", ")

  private def count(text: String, part: String): Int =
    text.sliding(part.length).count(_ == part)

  def load(config: AdjudicationConfig): Either[Vector[String], AdjudicationPrompt] =
    Option(getClass.getClassLoader.getResourceAsStream(config.promptResource)) match {
      case None => Left(Vector(s"${config.promptResource}: prompt resource not found"))
      case Some(in) =>
        val text =
          try {
            val out = new ByteArrayOutputStream()
            val buf = new Array[Byte](8192)
            var n = in.read(buf)
            while (n >= 0) { out.write(buf, 0, n); n = in.read(buf) }
            new String(out.toByteArray, StandardCharsets.UTF_8)
          } finally in.close()
        parse(config.promptVersion, text).left.map(_.map(e => s"${config.promptResource}: $e"))
    }

  /** Checks and builds a template from its resource text (exposed for tests). */
  def parse(expectedVersion: String, raw: String): Either[Vector[String], AdjudicationPrompt] = {
    val text = raw.replace("\r\n", "\n")
    val nl = text.indexOf('\n')
    val first = if (nl < 0) text else text.substring(0, nl)
    val body = if (nl < 0) "" else text.substring(nl + 1)
    val errors = Vector.newBuilder[String]
    if (first != Header + expectedVersion)
      errors += s"first line must be '$Header$expectedVersion', got '$first'"
    Vector(SchemaPlaceholder, ReasonCodesPlaceholder).foreach { p =>
      if (count(body, p) < 1) errors += s"placeholder $p is missing"
    }
    val dataCount = count(body, DataPlaceholder)
    if (dataCount != 1)
      errors += s"placeholder $DataPlaceholder must occur exactly once, found $dataCount"
    Vector(DataBegin, DataEnd).foreach { m =>
      val n = count(body, m)
      if (n != 1) errors += s"delimiter $m must occur exactly once, found $n"
    }
    val b = body.indexOf(DataBegin)
    val d = body.indexOf(DataPlaceholder)
    val e = body.indexOf(DataEnd)
    if (!(b >= 0 && b < d && d < e)) errors += s"$DataPlaceholder must lie between the delimiters"
    val found = errors.result()
    if (found.nonEmpty) Left(found) else Right(AdjudicationPrompt(expectedVersion, body))
  }
}
