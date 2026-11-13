package scholarchain.rag.llm

import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable

/**
 * What one model call is for. It carries keys and versions only, never source records or user text
 * (those travel inside the rendered prompt's delimited data section).
 *
 * @param stage
 *   the runtime stage making the call (for example `query-planner`)
 * @param attempt
 *   1-based attempt number within the bounded retry policy
 * @param maxOutputTokens
 *   the most output tokens the client may request from the model
 * @param maxResponseChars
 *   the longest response text the caller accepts (a longer one is invalid)
 */
final case class LlmCallMetadata(
    queryId: String,
    stage: String,
    promptVersion: String,
    responseSchemaVersion: String,
    attempt: Int,
    maxOutputTokens: Int,
    maxResponseChars: Int
)

/** Input of a client: the rendered prompt and its metadata. */
final case class LlmCall(prompt: String, metadata: LlmCallMetadata)

/** Token counts reported by a client, when it reports them. */
final case class LlmUsage(inputTokens: Option[Long], outputTokens: Option[Long])

object LlmUsage {
  val Unknown: LlmUsage = LlmUsage(None, None)
}

/** Output of a client: the final response text, the model version, and usage when known. */
final case class LlmReply(text: String, modelVersion: String, usage: LlmUsage)

/**
 * The port every runtime LLM call goes through (human scope decision: one swappable client per
 * port, as in the Phase 5 adjudicator). Implementations only turn a prompt into response text. The
 * text is untrusted: every caller validates it against a versioned schema before it can influence
 * anything, and retries only within a bounded policy ([[StructuredCall]]).
 *
 * `modelVersion` is the version the client declares before any call; a reply stamped with another
 * version is refused. A `Left` or a thrown exception is a failed call.
 *
 * Phase 9 has only deterministic fakes ([[ScriptedLlmClient]] and the planner's
 * `FakePlannerModel`). A live client is composed by the services module and takes its model ID from
 * configuration (core `models.llm-model-id`); none is wired here and no AWS call is made.
 *
 * A client must return only the final structured answer. Hidden reasoning is never requested,
 * returned, logged, or stored.
 */
trait LlmPort {
  def modelVersion: String
  def complete(call: LlmCall): Either[String, LlmReply]
}

/** What [[ScriptedLlmClient]] answers to one call. */
sealed trait ScriptedReply

object ScriptedReply {

  /** This exact response text, with the declared model version. */
  final case class Text(text: String, usage: LlmUsage = LlmUsage.Unknown) extends ScriptedReply

  /** This text stamped with another model version (refused by the caller). */
  final case class OtherModelVersion(text: String, version: String) extends ScriptedReply

  /** A failed call (`Left`). */
  final case class Failure(message: String) extends ScriptedReply

  /** The client throws (the caller must treat it as a failed call). */
  final case class Throws(message: String) extends ScriptedReply
}

/**
 * A deterministic fake [[LlmPort]] for tests and benchmarks. It makes no network call and answers
 * what `script` says for each call. Every call is recorded (`calls`).
 */
final class ScriptedLlmClient(
    script: LlmCall => ScriptedReply,
    val modelVersion: String = ScriptedLlmClient.ModelVersion
) extends LlmPort {
  private val counter = new AtomicInteger(0)
  private val received = mutable.ArrayBuffer.empty[LlmCall]

  def callCount: Int = counter.get()
  def calls: Vector[LlmCall] = synchronized(received.toVector)

  def complete(call: LlmCall): Either[String, LlmReply] = {
    counter.incrementAndGet()
    synchronized(received += call)
    script(call) match {
      case ScriptedReply.Text(t, u)              => Right(LlmReply(t, modelVersion, u))
      case ScriptedReply.OtherModelVersion(t, v) => Right(LlmReply(t, v, LlmUsage.Unknown))
      case ScriptedReply.Failure(m)              => Left(m)
      case ScriptedReply.Throws(m)               => throw new IllegalStateException(m)
    }
  }
}

object ScriptedLlmClient {
  val ModelVersion = "fake:scripted-llm-v1"

  /** A client that answers the replies in order, then repeats the last one. */
  def sequence(replies: ScriptedReply*): ScriptedLlmClient = {
    require(replies.nonEmpty, "at least one reply")
    val all = replies.toVector
    new ScriptedLlmClient(c => all(math.min(c.metadata.attempt - 1, all.size - 1)))
  }
}
