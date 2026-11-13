package scholarchain.rag.context

import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}

import scholarchain.core.{ChunkId, CommunityId, IdNamespace, RunId, Sha256, StableId, TimeWindow}
import scholarchain.rag.ContextSettings
import scholarchain.rag.render.{DocumentCodec, SemanticLine, StoreFact}
import scholarchain.storage.ports.{
  MetadataValue,
  ObjectLocation,
  ObjectStore,
  TextReference,
  VectorHit
}
import scholarchain.storage.ports.VectorMetadataKeys

/** Reads the text object a vector points at (its ordinary S3 location). */
trait TextReader {
  def read(ref: TextReference, maxBytes: Long): Either[String, Option[Array[Byte]]]
}

/** A [[TextReader]] over storage's object-store port (no SDK code here). */
final class ObjectStoreTextReader(store: ObjectStore) extends TextReader {
  def read(ref: TextReference, maxBytes: Long): Either[String, Option[Array[Byte]]] =
    store.read(ObjectLocation(ref.bucket, ref.key), maxBytes).left.map(_.describe)
}

/** Why a retrieved hit was left out of the semantic context. */
sealed abstract class DropReason(val wire: String)

object DropReason {
  case object ModelVersionMismatch extends DropReason("MODEL_VERSION_MISMATCH")
  case object TextUnavailable extends DropReason("TEXT_UNAVAILABLE")
  case object TextHashMismatch extends DropReason("TEXT_HASH_MISMATCH")
  case object MalformedDocument extends DropReason("MALFORMED_DOCUMENT")
  case object IdentityMismatch extends DropReason("IDENTITY_MISMATCH")
  case object OverItemBound extends DropReason("OVER_ITEM_BOUND")
}

/**
 * Where a retrieved document came from, read from the hit's `vector-metadata-v1` metadata: the
 * Spark run and snapshot of the summary, the summary row key and version, and the core `chunk:v1:`
 * ID of this document ([[SemanticContextBuilder.chunkIdOf]], rule `semantic-chunk-id-v1`).
 * `chunkIdStored` is true when the vector carried the chunk ID (chunked documents), false when it
 * was derived for an unchunked document.
 */
final case class SemanticSource(
    runId: String,
    snapshot: String,
    sourceKey: String,
    sourceVersion: String,
    chunkId: String,
    chunkIdStored: Boolean
)

/**
 * One retrieved hit after checks. `contextId` (`S1`, `S2`, ...) is how answers cite it.
 * `documentText` is the exact checked document text (its SHA-256 is `text.sha256`): untrusted data,
 * never instructions.
 */
final case class SemanticContextItem(
    contextId: String,
    rank: Int,
    index: String,
    documentType: String,
    subjectId: String,
    window: String,
    vectorKey: String,
    text: TextReference,
    templateId: String,
    modelVersion: String,
    distance: Option[Double],
    chunkOrdinal: Int,
    chunkCount: Int,
    semantic: Vector[SemanticLine],
    storeFacts: Vector[StoreFact],
    truncated: Boolean,
    documentText: String,
    source: SemanticSource
)

final case class DroppedHit(
    rank: Int,
    index: String,
    vectorKey: String,
    reason: DropReason,
    detail: String
)

/**
 * The compact semantic context handed to the synthesis agent (format `semantic-context-v1`; the
 * agent-facing description is `prompts/semantic-context-v1.md`, the JSON Schema is
 * `prompts/schemas/semantic-context-v1.schema.json`).
 */
final case class SemanticContext(
    queryId: String,
    modelVersion: String,
    items: Vector[SemanticContextItem],
    dropped: Vector[DroppedHit]
)

object SemanticContext {
  val SchemaVersion = "semantic-context-v1"
  val Policy = "semantic-context-policy-v1"

  /** Trust label of every semantic value: retrieved source text, data only. */
  val SemanticTrust = "UNTRUSTED_SOURCE_TEXT"

  /** The only permitted use of a store fact found in retrieved text. */
  val StoreFactUse = "CITE_EVIDENCE_AFTER_STORE_VERIFICATION"

  /** The only permitted use of the similarity distance. */
  val RetrievalUse = "RANKING_ONLY"

  /** The context as compact JSON with a fixed key order (deterministic for the same context). */
  def toJson(c: SemanticContext): ujson.Obj =
    ujson.Obj(
      "schemaVersion" -> SchemaVersion,
      "policy" -> Policy,
      "queryId" -> c.queryId,
      "modelVersion" -> c.modelVersion,
      "items" -> ujson.Arr.from(c.items.map(item)),
      "dropped" -> ujson.Arr.from(c.dropped.map { d =>
        ujson.Obj(
          "rank" -> d.rank,
          "index" -> d.index,
          "vectorKey" -> d.vectorKey,
          "reason" -> d.reason.wire,
          "detail" -> d.detail
        )
      })
    )

  def render(c: SemanticContext): String = ujson.write(toJson(c))

  private def item(i: SemanticContextItem): ujson.Obj = {
    val retrieval = ujson.Obj("rank" -> i.rank, "use" -> RetrievalUse)
    i.distance.foreach(d => retrieval("distance") = d)
    ujson.Obj(
      "contextId" -> i.contextId,
      "index" -> i.index,
      "documentType" -> i.documentType,
      "subjectId" -> i.subjectId,
      "window" -> i.window,
      "vectorKey" -> i.vectorKey,
      "text" -> ujson
        .Obj("bucket" -> i.text.bucket, "key" -> i.text.key, "sha256" -> i.text.sha256),
      "templateId" -> i.templateId,
      "modelVersion" -> i.modelVersion,
      "chunk" -> ujson.Obj("ordinal" -> i.chunkOrdinal, "count" -> i.chunkCount),
      "retrieval" -> retrieval,
      "semantic" -> ujson.Arr.from(i.semantic.map { l =>
        val o = ujson.Obj("role" -> l.role, "value" -> l.value, "trust" -> SemanticTrust)
        l.ref.foreach(r => o("ref") = r)
        if (l.truncated) o("truncated") = true
        o
      }),
      "storeFacts" -> ujson.Arr.from(i.storeFacts.map { f =>
        ujson.Obj(
          "name" -> f.name,
          "value" -> f.value,
          "origin" -> f.origin.wire,
          "evidence" -> ujson.Arr.from(f.evidence.map(ujson.Str(_))),
          "use" -> StoreFactUse
        )
      }),
      "truncated" -> i.truncated
    )
  }
}

/**
 * Builds a [[SemanticContext]] from ranked vector hits. For each hit, in rank order:
 *
 *   1. The hit's model version must be the configured one (a query vector is comparable only to
 *      vectors of the same model).
 *   2. The text object is read through its ordinary S3 pointer, at most `context.max-text-bytes`,
 *      and its SHA-256 must equal the vector's `textSha256`.
 *   3. The text must be a canonical `scholarchain-document-v1` document whose header matches the
 *      hit (index, document type, subject, window).
 *   4. The vector must carry its provenance metadata (a `run:v1:` run ID, snapshot, source key,
 *      source version) and a chunk ID that follows `semantic-chunk-id-v1`
 *      ([[SemanticContextBuilder.chunkIdOf]]); otherwise the hit is dropped as IDENTITY_MISMATCH.
 *   5. Semantic lines and store facts are cut to their per-item bounds (`truncated` records it); at
 *      most `context.max-items` items are kept.
 *
 * A hit that fails a check is listed in `dropped` with its reason and never reaches the agent.
 * Similarity distances are kept for ranking only; nothing is computed from them.
 */
final class SemanticContextBuilder(
    settings: ContextSettings,
    expectedModelVersion: String,
    reader: TextReader
) {

  def build(queryId: String, hits: Vector[(String, VectorHit)]): SemanticContext = {
    val items = Vector.newBuilder[SemanticContextItem]
    val dropped = Vector.newBuilder[DroppedHit]
    var kept = 0
    hits.zipWithIndex.foreach { case ((index, hit), i) =>
      val rank = i + 1
      def drop(reason: DropReason, detail: String): Unit =
        dropped += DroppedHit(rank, index, hit.key, reason, detail)
      if (kept >= settings.maxItems)
        drop(DropReason.OverItemBound, s"context.max-items is ${settings.maxItems}")
      else
        check(index, hit) match {
          case Left((reason, detail)) => drop(reason, detail)
          case Right((doc, window, text, source)) =>
            kept += 1
            val semantic = doc.semantic.take(settings.maxSemanticLinesPerItem)
            val facts = doc.facts.take(settings.maxStoreFactsPerItem)
            items += SemanticContextItem(
              s"S$kept",
              rank,
              index,
              hit.documentType,
              hit.subjectId,
              window,
              hit.key,
              hit.text,
              doc.header.templateId,
              hit.modelVersion,
              hit.distance,
              doc.header.chunkOrdinal,
              doc.header.chunkCount,
              semantic,
              facts,
              truncated = semantic.size < doc.semantic.size || facts.size < doc.facts.size,
              documentText = text,
              source = source
            )
        }
    }
    SemanticContext(queryId, expectedModelVersion, items.result(), dropped.result())
  }

  private def check(
      index: String,
      hit: VectorHit
  ): Either[
    (DropReason, String),
    (scholarchain.rag.render.RenderedDocument, String, String, SemanticSource)
  ] =
    for {
      _ <-
        if (hit.modelVersion == expectedModelVersion) Right(())
        else
          Left(
            DropReason.ModelVersionMismatch ->
              s"stored with '${hit.modelVersion}', the query uses '$expectedModelVersion'"
          )
      bytes <- reader.read(hit.text, settings.maxTextBytes.toLong) match {
        case Left(e)     => Left(DropReason.TextUnavailable -> e)
        case Right(None) => Left(DropReason.TextUnavailable -> s"no text object at ${hit.text.key}")
        case Right(Some(b)) => Right(b)
      }
      _ <- {
        val actual = "sha256:" + Sha256.hex(bytes)
        if (actual == hit.text.sha256) Right(())
        else
          Left(
            DropReason.TextHashMismatch -> s"text is $actual, the vector records ${hit.text.sha256}"
          )
      }
      text <- utf8(bytes).left.map(e => DropReason.MalformedDocument -> e)
      doc <- DocumentCodec.decode(text).left.map(e => DropReason.MalformedDocument -> e)
      window <- windowOf(hit).left.map(e => DropReason.IdentityMismatch -> e)
      h = doc.header
      _ <- Vector(
        ("index", h.index, index),
        ("document type", h.documentType, hit.documentType),
        ("subject", h.subjectId, hit.subjectId),
        ("window", h.window, window)
      ).collectFirst {
        case (what, inText, inHit) if inText != inHit =>
          DropReason.IdentityMismatch -> s"the text's $what is '$inText', the vector's is '$inHit'"
      }.toLeft(())
      source <- sourceOf(hit, window, doc.header.chunkOrdinal).left.map(e =>
        DropReason.IdentityMismatch -> e
      )
    } yield (doc, window, text, source)

  private def sourceOf(
      hit: VectorHit,
      window: String,
      ordinal: Int
  ): Either[String, SemanticSource] = {
    def str(k: String): Either[String, String] =
      hit.metadata.get(k) match {
        case Some(MetadataValue.Str(v)) if v.trim.nonEmpty => Right(v)
        case _                                             => Left(s"the vector has no $k metadata")
      }
    val stored = hit.metadata.get(VectorMetadataKeys.ChunkId) match {
      case Some(MetadataValue.Str(v)) => Right(Some(v))
      case None                       => Right(None)
      case Some(_)                    => Left("the vector's chunkId metadata is not a string")
    }
    for {
      runId <- str(VectorMetadataKeys.RunIdKey)
      _ <-
        if (RunId.isWellFormed(runId)) Right(())
        else Left(s"the vector's runId '$runId' is not a run ID")
      snapshot <- str(VectorMetadataKeys.Snapshot)
      sourceKey <- str(VectorMetadataKeys.SourceKey)
      sourceVersion <- str(VectorMetadataKeys.SourceVersion)
      chunk <- stored
      chunkId <- SemanticContextBuilder.chunkIdOf(
        chunk,
        hit.subjectId,
        hit.documentType,
        window,
        sourceVersion,
        ordinal,
        hit.text.sha256,
        runId
      )
    } yield SemanticSource(runId, snapshot, sourceKey, sourceVersion, chunkId, chunk.isDefined)
  }

  private def windowOf(hit: VectorHit): Either[String, String] =
    (
      hit.metadata.get(VectorMetadataKeys.WindowStart),
      hit.metadata.get(VectorMetadataKeys.WindowEnd)
    ) match {
      case (Some(MetadataValue.Num(s)), Some(MetadataValue.Num(e))) => Right(s"$s-$e")
      case _ => Left("the vector has no window metadata")
    }

  private def utf8(bytes: Array[Byte]): Either[String, String] =
    try
      Right(
        StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString
      )
    catch { case e: CharacterCodingException => Left(s"the text is not UTF-8: ${e.getMessage}") }
}

object SemanticContextBuilder {
  val ChunkIdRule = "semantic-chunk-id-v1"

  /**
   * The core `chunk:v1:` ID of one retrieved document (rule `semantic-chunk-id-v1`):
   *
   *   - a chunked document (paper abstracts) carries its chunk ID in the vector metadata, computed
   *     when it was rendered; it must be a well-formed `chunk:v1:` ID and is used as is;
   *   - an unchunked document gets `ChunkId.of(anchor, source version, document type, chunk
   *     ordinal, text SHA-256)`, where the anchor is the subject ID when it is a stable ID
   *     (researcher, work, institution), the core community ID of the label and window for a
   *     COMMUNITY document (a Spark label is not a stable ID), and otherwise the vector's run ID (a
   *     path-query subject has no stable ID; the text hash still makes the chunk ID unique).
   */
  def chunkIdOf(
      stored: Option[String],
      subjectId: String,
      documentType: String,
      window: String,
      sourceVersion: String,
      ordinal: Int,
      textSha256: String,
      runId: String
  ): Either[String, String] =
    stored match {
      case Some(c) =>
        if (StableId.isWellFormed(c, Vector(IdNamespace.Chunk))) Right(c)
        else Left(s"the vector's chunkId '$c' is not a chunk:v1: ID")
      case None =>
        val anchor =
          if (StableId.isWellFormed(subjectId)) Right(subjectId)
          else if (documentType == "COMMUNITY")
            TimeWindow.parse(window).flatMap(w => CommunityId.of(subjectId, w))
          else Right(runId)
        anchor
          .flatMap(a => ChunkId.of(a, sourceVersion, documentType, ordinal, textSha256))
          .left
          .map(e => s"no chunk ID for the document: $e")
    }
}
