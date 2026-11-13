package scholarchain.rag.llm

import java.nio.charset.StandardCharsets

import scala.util.control.NonFatal

import scholarchain.core.Sha256

/**
 * The bounded retry and token policy of one structured model call.
 *
 * @param maxAttempts
 *   total attempts (1 + configured retries); never more
 * @param maxPromptTokens
 *   the largest estimated prompt (see [[TokenEstimate]]); a larger prompt is never sent
 * @param maxOutputTokens
 *   passed to the client as its output bound
 * @param maxResponseChars
 *   the longest response text accepted
 * @param bytesPerToken
 *   the divisor of the conservative token estimate
 */
final case class CallPolicy(
    maxAttempts: Int,
    maxPromptTokens: Int,
    maxOutputTokens: Int,
    maxResponseChars: Int,
    bytesPerToken: Int
)

/**
 * The token estimate used for budgets: ceil(UTF-8 bytes / `bytesPerToken`). With no tokenizer in
 * the runtime this is an estimate; a small `bytesPerToken` makes it conservative (common tokenizers
 * average more than three bytes per token on English text). Reported counts from the client, when
 * present, are recorded next to it.
 */
object TokenEstimate {
  def of(text: String, bytesPerToken: Int): Int = {
    val bytes = text.getBytes(StandardCharsets.UTF_8).length.toLong
    val per = math.max(1, bytesPerToken).toLong
    math.min(Int.MaxValue.toLong, (bytes + per - 1) / per).toInt
  }
}

/** The result class of one attempt. */
sealed abstract class AttemptStatus(val wire: String)

object AttemptStatus {
  case object Valid extends AttemptStatus("VALID")
  case object Invalid extends AttemptStatus("INVALID")
  case object CallFailed extends AttemptStatus("CALL_FAILED")
  case object ModelVersionMismatch extends AttemptStatus("MODEL_VERSION_MISMATCH")
  case object OverTokenBudget extends AttemptStatus("OVER_TOKEN_BUDGET")
}

/**
 * The audit record of one attempt. It never holds the response text: only its SHA-256 and length,
 * the validation codes, and token counts. No model reasoning is requested or stored.
 */
final case class AttemptRecord(
    attempt: Int,
    status: AttemptStatus,
    codes: Vector[String],
    estimatedPromptTokens: Int,
    usage: LlmUsage,
    respondedModelVersion: Option[String],
    responseSha256: Option[String],
    responseChars: Option[Int]
)

/** The outcome of a bounded structured call: the first valid value, if any, and every attempt. */
final case class StructuredResult[A](
    value: Option[A],
    attempts: Vector[AttemptRecord],
    declaredModelVersion: String
) {
  def callsMade: Int = attempts.count(_.status != AttemptStatus.OverTokenBudget)
}

/**
 * Runs one structured model call with bounded retries.
 *
 * Per attempt: estimate the prompt tokens (an attempt over `maxPromptTokens` is not sent and ends
 * the call, because retrying cannot shrink it); call the client (an exception is a failed call);
 * refuse a reply stamped with another model version; validate the text with `parse`. The first
 * valid value ends the call. Otherwise the next attempt sends the base prompt plus a fixed retry
 * note that lists only the validation codes (closed vocabulary, never model or user text). After
 * `maxAttempts` the result has no value and the caller falls back or abstains.
 */
object StructuredCall {

  /** The fixed text appended on a retry; `codes` come from the caller's closed vocabulary. */
  def retryNote(codes: Vector[String]): String =
    "\n\nYour previous reply was rejected by the validator with these codes: " +
      codes.distinct.sorted.mkString(", ") +
      ". Reply again with one JSON object that follows the response schema exactly."

  def run[A](
      basePrompt: String,
      metadata: Int => LlmCallMetadata,
      client: LlmPort,
      policy: CallPolicy,
      parse: String => Either[Vector[String], A]
  ): StructuredResult[A] = {
    val declared = client.modelVersion
    val attempts = Vector.newBuilder[AttemptRecord]
    var value: Option[A] = None
    var lastCodes = Vector.empty[String]
    var attempt = 1
    var stop = false
    while (!stop && value.isEmpty && attempt <= policy.maxAttempts) {
      val prompt = if (attempt == 1) basePrompt else basePrompt + retryNote(lastCodes)
      val estimate = TokenEstimate.of(prompt, policy.bytesPerToken)
      if (estimate > policy.maxPromptTokens) {
        attempts += AttemptRecord(
          attempt,
          AttemptStatus.OverTokenBudget,
          Vector("PROMPT_OVER_TOKEN_BUDGET"),
          estimate,
          LlmUsage.Unknown,
          None,
          None,
          None
        )
        stop = true
      } else {
        val reply =
          try client.complete(LlmCall(prompt, metadata(attempt)))
          catch { case NonFatal(e) => Left(e.getClass.getSimpleName) }
        reply match {
          case Left(_) =>
            lastCodes = Vector("CALL_FAILED")
            attempts += AttemptRecord(
              attempt,
              AttemptStatus.CallFailed,
              lastCodes,
              estimate,
              LlmUsage.Unknown,
              None,
              None,
              None
            )
          case Right(r) =>
            val text = Option(r.text).getOrElse("")
            val hash = Some(Sha256.contentHash(text))
            val usage = Option(r.usage).getOrElse(LlmUsage.Unknown)
            if (r.modelVersion != declared) {
              lastCodes = Vector("MODEL_VERSION_MISMATCH")
              attempts += AttemptRecord(
                attempt,
                AttemptStatus.ModelVersionMismatch,
                lastCodes,
                estimate,
                usage,
                Option(r.modelVersion),
                hash,
                Some(text.length)
              )
            } else
              parse(text) match {
                case Right(v) =>
                  value = Some(v)
                  attempts += AttemptRecord(
                    attempt,
                    AttemptStatus.Valid,
                    Vector.empty,
                    estimate,
                    usage,
                    Some(r.modelVersion),
                    hash,
                    Some(text.length)
                  )
                case Left(codes) =>
                  lastCodes = if (codes.isEmpty) Vector("RESPONSE_INVALID") else codes
                  attempts += AttemptRecord(
                    attempt,
                    AttemptStatus.Invalid,
                    lastCodes,
                    estimate,
                    usage,
                    Some(r.modelVersion),
                    hash,
                    Some(text.length)
                  )
              }
        }
        attempt += 1
      }
    }
    StructuredResult(value, attempts.result(), declared)
  }
}
