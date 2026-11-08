package scholarchain.er.adjudication

import java.util.concurrent.atomic.AtomicInteger

import scala.collection.mutable
import scala.util.Try

/** Metadata sent with one rendered prompt. It carries no source record, only keys and versions. */
final case class LlmRequestMetadata(
    cacheKey: String,
    inputHash: String,
    candidateKey: String,
    promptVersion: String,
    responseSchemaVersion: String,
    policyVersion: String,
    runId: String,
    maxResponseChars: Int
)

/** Input of a client: the rendered prompt and its metadata. */
final case class LlmRequest(prompt: String, metadata: LlmRequestMetadata)

/** Output of a client: the raw response text and the model version that produced it. */
final case class LlmResponse(text: String, modelVersion: String)

/**
 * An LLM adjudication client. Implementations only turn a prompt into response text: they never see
 * or write source records, and their text is validated by [[AdjudicationResponse.parse]] before it
 * can influence a decision.
 *
 * `modelVersion` is the model version the client declares before any call (it is part of the cache
 * key). A response whose `modelVersion` differs is treated as invalid. A `Left` (or a thrown
 * exception) is a failed call; the pair stays UNRESOLVED.
 *
 * Phase 5 has only [[FakeLlmClient]] (human scope decision 3). A later live client must take its
 * model ID from configuration (core `models.llm-model-id`, `SCHOLARCHAIN_LLM_MODEL_ID`).
 */
trait LlmClient {
  def modelVersion: String
  def complete(request: LlmRequest): Either[String, LlmResponse]
}

/** What [[FakeLlmClient]] answers to one request. */
sealed trait FakeReply
object FakeReply {

  /** A schema-valid response with this outcome and confidence. */
  final case class Verdict(outcome: LlmOutcome, confidence: Double) extends FakeReply

  /** This exact response text (malformed JSON, extra members, prose, and so on). */
  final case class Raw(text: String) extends FakeReply

  /** A schema-valid accept whose second candidate ID is not one of the request's candidates. */
  case object FabricatedCandidateId extends FakeReply

  /** A schema-valid accept that cites an identifier absent from the request. */
  case object FabricatedIdentifier extends FakeReply

  /** A schema-valid response stamped with a model version other than the declared one. */
  final case class OtherModelVersion(version: String) extends FakeReply

  /** A failed call (`Left`). */
  final case class Failure(message: String) extends FakeReply
}

/**
 * A deterministic fake adjudicator for tests and the first evaluation. It makes no network call.
 *
 * It reads the request's data section back out of the rendered prompt (between the delimiters),
 * takes the candidate IDs and the first field name from it, and answers what `script` says for the
 * request metadata. The default script abstains on every pair, so an evaluation with the default
 * fake measures the pipeline with no LLM evidence; it never invents a match.
 *
 * Every request it receives is recorded (`requests`), and `calls` counts them.
 */
final class FakeLlmClient(
    script: LlmRequestMetadata => FakeReply,
    val modelVersion: String = FakeLlmClient.ModelVersion
) extends LlmClient {
  private val counter = new AtomicInteger(0)
  private val received = mutable.ArrayBuffer.empty[LlmRequest]

  def calls: Int = counter.get()
  def requests: Vector[LlmRequest] = synchronized(received.toVector)

  def complete(request: LlmRequest): Either[String, LlmResponse] = {
    counter.incrementAndGet()
    synchronized(received += request)
    val data = FakeLlmClient.dataSection(request.prompt)
    val ids = data.flatMap(d => Try(d("candidateIds").arr.toVector.map(_.str)).toOption)
    val firstField = data.flatMap(d => Try(d("fields").obj.keys.head).toOption)
    def valid(o: LlmOutcome, c: Double, idsOut: Vector[String], cited: Vector[String]): String =
      ujson.write(
        ujson.Obj(
          "schemaVersion" -> AdjudicationResponse.SchemaVersion,
          "candidateIds" -> ujson.Arr.from(idsOut.map(ujson.Str(_))),
          "outcome" -> o.wire,
          "confidence" -> c,
          "citedFields" -> ujson.Arr.from(firstField.toVector.map(ujson.Str(_))),
          "citedIdentifiers" -> ujson.Arr.from(cited.map(ujson.Str(_))),
          "reasonCodes" -> ujson.Arr(
            if (o == LlmOutcome.Abstain) "INSUFFICIENT_EVIDENCE" else "COAUTHOR_OVERLAP"
          )
        )
      )
    val realIds = ids.getOrElse(Vector.empty)
    script(request.metadata) match {
      case FakeReply.Failure(m) => Left(m)
      case FakeReply.Raw(t)     => Right(LlmResponse(t, modelVersion))
      case FakeReply.Verdict(o, c) =>
        Right(LlmResponse(valid(o, c, realIds, Vector.empty), modelVersion))
      case FakeReply.FabricatedCandidateId =>
        val fake = realIds.take(1) :+ FakeLlmClient.FabricatedMentionId
        Right(LlmResponse(valid(LlmOutcome.Accept, 0.99, fake, Vector.empty), modelVersion))
      case FakeReply.FabricatedIdentifier =>
        val cited = Vector(FakeLlmClient.FabricatedOrcid)
        Right(LlmResponse(valid(LlmOutcome.Accept, 0.99, realIds, cited), modelVersion))
      case FakeReply.OtherModelVersion(v) =>
        Right(LlmResponse(valid(LlmOutcome.Accept, 0.99, realIds, Vector.empty), v))
    }
  }
}

object FakeLlmClient {

  /** The model version the fake records on every decision it influences. */
  val ModelVersion = "fake:er-adjudicator-fake-v1"

  val FabricatedMentionId = "mention:v1:fabricated-by-fake-client"
  val FabricatedOrcid = "0000-0000-0000-0000"

  /** The fake used by the first evaluation: abstains on every pair. */
  def abstainAll(): FakeLlmClient =
    new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Abstain, 0.0))

  /** The JSON data section of a rendered prompt, when the prompt has exactly one. */
  def dataSection(prompt: String): Option[ujson.Value] = {
    val b = prompt.indexOf(AdjudicationPrompt.DataBegin)
    val e = prompt.indexOf(AdjudicationPrompt.DataEnd)
    val once = b >= 0 && e > b &&
      prompt.indexOf(AdjudicationPrompt.DataBegin, b + 1) < 0 &&
      prompt.indexOf(AdjudicationPrompt.DataEnd, e + 1) < 0
    if (!once) None
    else Try(ujson.read(prompt.substring(b + AdjudicationPrompt.DataBegin.length, e))).toOption
  }
}
