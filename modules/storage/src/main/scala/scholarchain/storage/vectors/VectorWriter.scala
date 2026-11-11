package scholarchain.storage.vectors

import java.nio.charset.StandardCharsets

import scala.collection.mutable

import scholarchain.core.{LoadTarget, Sha256, SourceType, TimeWindow}
import scholarchain.storage.config.{S3Buckets, StorageLoaderSettings, VectorIndexSettings}
import scholarchain.storage.objects._
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/**
 * One already rendered and embedded document, as the embedding stage hands it to storage.
 *
 * @param index
 *   the logical index (one of `S3VectorsSettings.RequiredIndexes`)
 * @param sourceKey
 *   the source record ID (the export's `vectorKeyColumn` value)
 * @param sourceVersion
 *   the source schema version (for example `summaryVersion`)
 * @param sourceRef
 *   where the source came from, relative to the producing run (for example `<table>/window=<w>`)
 * @param chunkId
 *   a core `chunk:v1:` ID for a chunk of a longer document; None for an unchunked document
 * @param textFormatVersion
 *   the rendering template version (rag-engineer); it is the schema segment of the text object key
 * @param modelVersion
 *   the embedding model version (rag-engineer)
 */
final case class VectorDocument(
    index: String,
    documentType: String,
    subjectId: String,
    window: TimeWindow,
    sourceKey: String,
    sourceVersion: String,
    sourceRef: String,
    chunkId: Option[String],
    text: String,
    textFormatVersion: String,
    embedding: Vector[Float],
    modelVersion: String,
    attributes: FilterAttributes
)

/** The run a batch of documents belongs to; it becomes the text objects' provenance. */
final case class VectorLoadContext(
    runId: String,
    snapshot: String,
    producer: String,
    sourceDataset: SourceType,
    policyVersion: Option[String]
)

/**
 * What happened to one document. `subject` is `<index name>/<vector key>` when the key is known.
 */
sealed trait VectorOutcome {
  def subject: String
}

object VectorOutcome {
  final case class Stored(subject: String, key: String, text: ObjectLocation, textSha256: String)
      extends VectorOutcome

  /** The key already holds this text embedded with this model version; nothing was written. */
  final case class Unchanged(subject: String, key: String, textSha256: String) extends VectorOutcome

  final case class Rejected(subject: String, reason: RejectReason, detail: String)
      extends VectorOutcome
}

final case class VectorWriteReport(outcomes: Vector[VectorOutcome], ledgerErrors: Vector[String]) {
  def stored: Int = outcomes.count(_.isInstanceOf[VectorOutcome.Stored])
  def unchanged: Int = outcomes.count(_.isInstanceOf[VectorOutcome.Unchanged])
  def rejected: Vector[VectorOutcome.Rejected] = outcomes.collect {
    case r: VectorOutcome.Rejected => r
  }
}

/**
 * Writes embedded documents: the text to the ordinary S3 semantic-context zone, the vector with
 * compact metadata (a text reference, never the text) to S3 Vectors.
 *
 * Steps for one call (one load):
 *
 *   1. Validate each document: known index and document type, dimension, finite components (and a
 *      direction for cosine), text present and at most `max-text-bytes`, a valid vector key, and
 *      metadata that passes [[VectorMetadataSchema]] and fits every budget. A failure is a reject
 *      with a reason; nothing is truncated.
 *   2. Refuse every document whose (index, key) occurs more than once in the call
 *      ([[RejectReason.DuplicateKey]]), before anything is sent.
 *   3. Read the stored metadata of the remaining keys (GetVectors, `max-get-keys` per call).
 *   4. Idempotency and replace policy (storage law 3): a key that holds the same text hash and
 *      model version is [[VectorOutcome.Unchanged]] and is not written. A key that holds a
 *      different text is [[RejectReason.KeyConflict]]; the same text under a different model
 *      version is [[RejectReason.ModelVersionConflict]]; a key whose stored metadata fails the
 *      schema is a KeyConflict. In every conflict the stored vector stays as it is. There is no
 *      replace policy: PutVectors overwrites unconditionally, and overwriting a vector index is
 *      data destruction that needs written human approval (docs/agents.md, section 8). New text or
 *      a new model goes into a new versioned index (for example `researcher-profile-v2`).
 *   5. Write new documents in batches of at most `batch-size` vectors and `max-request-bytes`
 *      (estimated): first each text object, create-only and content-addressed, under
 *      `<root>/semantic-context/<logical index>/snapshot=<s>/schema=<textFormatVersion>/run=<r>/sha256-<hex>.txt`,
 *      then one PutVectors per batch, so a stored vector never points at a missing text. A batch
 *      that fails permanently, or after the shared Retrier's bounded attempts, rejects its
 *      documents ([[RejectReason.StoreFailure]]); a rerun writes them (their text objects are
 *      Unchanged).
 *
 * Every outcome and every retry is recorded in the run ledger (target `s3-vectors`). The caller
 * records the `Finished` event. One writer per index at a time: PutVectors has no conditional form,
 * so the GetVectors check cannot exclude a concurrent writer.
 */
final class VectorWriter(
    store: VectorStore,
    textWriter: VersionedObjectWriter,
    buckets: S3Buckets,
    settings: StorageLoaderSettings,
    retrier: Retrier,
    ledger: LoadLedger
) {
  val Target: String = LoadTarget.S3Vectors.wire
  private val limits = settings.s3vectors

  final private case class Prepared(
      doc: VectorDocument,
      index: VectorIndexSettings,
      key: String,
      text: Array[Byte],
      textSha256: String,
      textLocation: ObjectLocation,
      vector: StoredVector,
      requestBytes: Long
  ) {
    def subject: String = s"${index.spec.name}/$key"
  }

  def write(context: VectorLoadContext, documents: Vector[VectorDocument]): VectorWriteReport = {
    val ledgerErrors = Vector.newBuilder[String]
    def log(e: LoadEvent): Unit = ledger.record(e).left.foreach(err => ledgerErrors += err.describe)
    def onRetry(subject: String)(a: RetryAttempt): Unit =
      log(
        LoadEvent.Retried(
          context.runId,
          Target,
          subject,
          a.operation,
          a.attempt,
          a.delayMillis,
          a.error.describe
        )
      )

    val outcomes = mutable.LinkedHashMap.empty[Int, VectorOutcome]
    val prepared = documents.zipWithIndex.flatMap { case (d, i) =>
      prepare(context, d) match {
        case Left(r)  => outcomes(i) = r; None
        case Right(p) => Some(i -> p)
      }
    }

    // Duplicate keys in this call: refuse every occurrence before anything is sent.
    val duplicates = prepared.groupBy(_._2.subject).filter(_._2.size > 1)
    val unique = prepared.filterNot { case (i, p) =>
      duplicates.get(p.subject).exists { group =>
        outcomes(i) = VectorOutcome.Rejected(
          p.subject,
          RejectReason.DuplicateKey,
          s"${group.size} documents of this load derive the key (sources ${group.map(_._2.doc.sourceKey).distinct.mkString(", ")})"
        )
        true
      }
    }

    // Existing vectors, per index, in GetVectors-sized groups.
    val toWrite = Vector.newBuilder[(Int, Prepared)]
    unique.groupBy(_._2.index.spec.name).toVector.sortBy(_._1).foreach { case (indexName, group) =>
      group.grouped(limits.maxGetKeys).foreach { part =>
        val keys = part.map(_._2.key)
        retrier.run("GetVectors", onRetry(s"$indexName/${keys.head}"))(
          store.get(indexName, keys)
        ) match {
          case Left(e) =>
            part.foreach { case (i, p) =>
              outcomes(i) = VectorOutcome.Rejected(p.subject, RejectReason.StoreFailure, e.describe)
            }
          case Right(existing) =>
            val byKey = existing.map(v => v.key -> v).toMap
            part.foreach { case (i, p) =>
              byKey.get(p.key) match {
                case None    => toWrite += (i -> p)
                case Some(v) => outcomes(i) = compare(p, v)
              }
            }
        }
      }
    }

    batches(toWrite.result()).foreach { batch =>
      val ready = batch.flatMap { case (i, p) =>
        textWriter.write(
          p.textLocation,
          ObjectSource.bytes(p.text),
          Some(p.textSha256),
          Some(p.text.length.toLong),
          provenance(context, p),
          onRetry(p.textLocation.toString)
        ) match {
          case WriteOutcome.Rejected(l, reason, detail) =>
            outcomes(i) = VectorOutcome.Rejected(p.subject, reason, s"text object $l: $detail")
            None
          case _ => Some(i -> p)
        }
      }
      if (ready.nonEmpty) {
        val indexName = ready.head._2.index.spec.name
        retrier.run("PutVectors", onRetry(s"$indexName/${ready.head._2.key}"))(
          store.put(indexName, ready.map(_._2.vector))
        ) match {
          case Right(()) =>
            ready.foreach { case (i, p) =>
              outcomes(i) = VectorOutcome.Stored(p.subject, p.key, p.textLocation, p.textSha256)
            }
          case Left(e) =>
            ready.foreach { case (i, p) =>
              outcomes(i) = VectorOutcome.Rejected(p.subject, RejectReason.StoreFailure, e.describe)
            }
        }
      }
    }

    val ordered = documents.indices.toVector.map(outcomes)
    val bytesOf = prepared.map { case (_, p) => p.subject -> p.text.length.toLong }.toMap
    ordered.foreach {
      case VectorOutcome.Stored(s, _, _, sha) =>
        log(LoadEvent.Stored(context.runId, Target, s, sha, bytesOf.getOrElse(s, 0L)))
      case VectorOutcome.Unchanged(s, _, sha) =>
        log(LoadEvent.Unchanged(context.runId, Target, s, sha, bytesOf.getOrElse(s, 0L)))
      case VectorOutcome.Rejected(s, reason, detail) =>
        log(LoadEvent.Rejected(context.runId, Target, s, reason, detail))
    }
    VectorWriteReport(ordered, ledgerErrors.result())
  }

  private def compare(p: Prepared, existing: ExistingVector): VectorOutcome =
    VectorMetadataSchema.decode(existing.metadata, limits) match {
      case Left(errors) =>
        VectorOutcome.Rejected(
          p.subject,
          RejectReason.KeyConflict,
          s"the key holds a vector without valid ${VectorMetadataSchema.Version} metadata: ${errors.mkString("; ")}"
        )
      case Right(m) if m.textSha256 != p.textSha256 =>
        VectorOutcome.Rejected(
          p.subject,
          RejectReason.KeyConflict,
          s"the key holds text ${m.textSha256} (${m.textKey}); the new text is ${p.textSha256}; the stored vector is kept"
        )
      case Right(m) if m.modelVersion != p.doc.modelVersion =>
        VectorOutcome.Rejected(
          p.subject,
          RejectReason.ModelVersionConflict,
          s"the key holds this text embedded with ${m.modelVersion}, not ${p.doc.modelVersion}; the stored vector is kept"
        )
      case Right(_) => VectorOutcome.Unchanged(p.subject, p.key, p.textSha256)
    }

  /** Consecutive groups of one index, bounded by `batch-size` and `max-request-bytes`. */
  private def batches(items: Vector[(Int, Prepared)]): Vector[Vector[(Int, Prepared)]] = {
    val out = Vector.newBuilder[Vector[(Int, Prepared)]]
    items.groupBy(_._2.index.spec.name).toVector.sortBy(_._1).foreach { case (_, group) =>
      var current = Vector.empty[(Int, Prepared)]
      var bytes = 0L
      group.sortBy(_._1).foreach { item =>
        val n = item._2.requestBytes
        if (
          current.nonEmpty && (current.size >= limits.batchSize || bytes + n > limits.maxRequestBytes)
        ) {
          out += current; current = Vector.empty; bytes = 0L
        }
        current :+= item; bytes += n
      }
      if (current.nonEmpty) out += current
    }
    out.result()
  }

  private def provenance(c: VectorLoadContext, p: Prepared): ObjectProvenance =
    ObjectProvenance(
      c.sourceDataset,
      p.doc.sourceKey,
      p.doc.sourceRef,
      c.snapshot,
      c.runId,
      c.producer,
      p.doc.textFormatVersion,
      c.policyVersion
    )

  private def prepare(
      c: VectorLoadContext,
      d: VectorDocument
  ): Either[VectorOutcome.Rejected, Prepared] = {
    val pending = s"${d.index}/${d.sourceKey}${d.chunkId.fold("")("#" + _)}"
    def reject(subject: String, reason: RejectReason, detail: String) =
      Left(VectorOutcome.Rejected(subject, reason, detail))
    limits.index(d.index) match {
      case None => reject(pending, RejectReason.InvalidRecord, s"unknown index '${d.index}'")
      case Some(idx) =>
        val textBytes = Option(d.text).map(_.getBytes(StandardCharsets.UTF_8))
        if (!idx.documentTypes.contains(d.documentType))
          reject(
            pending,
            RejectReason.InvalidMetadata,
            s"document type '${d.documentType}' is not one of ${idx.logicalName}'s ${idx.documentTypes.mkString(", ")}"
          )
        else if (textBytes.forall(_.isEmpty) || d.text.trim.isEmpty)
          reject(pending, RejectReason.InvalidRecord, "the document has no text")
        else if (textBytes.get.length > limits.maxTextBytes)
          reject(
            pending,
            RejectReason.TooLarge,
            s"text is ${textBytes.get.length} bytes, above max-text-bytes ${limits.maxTextBytes}"
          )
        else
          VectorChecks.problem(d.embedding, idx.spec) match {
            case Some((reason, detail)) => reject(pending, reason, detail)
            case None =>
              VectorKeys.of(
                idx.logicalName,
                d.documentType,
                d.subjectId,
                s"${d.window.startYear}-${d.window.endYear}",
                d.sourceKey,
                d.chunkId
              ) match {
                case Left(e) => reject(pending, RejectReason.InvalidKey, e)
                case Right(key)
                    if key.getBytes(StandardCharsets.UTF_8).length > limits.maxKeyBytes =>
                  reject(pending, RejectReason.InvalidKey, s"key is longer than max-key-bytes")
                case Right(key) =>
                  val subject = s"${idx.spec.name}/$key"
                  val body = textBytes.get
                  val sha = "sha256:" + Sha256.hex(body)
                  val location = ObjectLayout
                    .contentAddressedName(sha, "txt")
                    .flatMap(name =>
                      ObjectLayout.location(
                        settings.s3.rootPrefix,
                        buckets,
                        VersionedKey(
                          S3Zone.SemanticContext,
                          idx.logicalName,
                          c.snapshot,
                          d.textFormatVersion,
                          c.runId,
                          name
                        ),
                        settings.s3.maxKeyBytes
                      )
                    )
                  location match {
                    case Left(e) => reject(subject, RejectReason.InvalidKey, s"text object key: $e")
                    case Right(loc) =>
                      val metadata = VectorMetadataSchema.encode(
                        VectorMetadata(
                          d.documentType,
                          d.subjectId,
                          d.window,
                          d.attributes.researcherIds,
                          d.attributes.communityIds,
                          d.attributes.topicIds,
                          d.attributes.institutionIds,
                          d.attributes.sources,
                          loc.key,
                          sha,
                          d.modelVersion,
                          c.runId,
                          c.snapshot,
                          d.sourceKey,
                          d.sourceVersion,
                          d.chunkId
                        )
                      )
                      VectorMetadataSchema.decode(metadata, limits) match {
                        case Left(errors) =>
                          reject(subject, RejectReason.InvalidMetadata, errors.mkString("; "))
                        case Right(_) =>
                          VectorMetadataSchema.budgetProblems(
                            metadata,
                            idx.spec.nonFilterableKeys,
                            limits
                          ) match {
                            case problems if problems.nonEmpty =>
                              reject(subject, RejectReason.TooLarge, problems.mkString("; "))
                            case _ =>
                              val requestBytes = key.length.toLong + 4L * d.embedding.size +
                                VectorMetadataSchema.sizes(metadata, idx.spec.nonFilterableKeys)._1
                              if (requestBytes > limits.maxRequestBytes)
                                reject(
                                  subject,
                                  RejectReason.TooLarge,
                                  s"one vector needs $requestBytes request bytes, above max-request-bytes ${limits.maxRequestBytes}"
                                )
                              else
                                Right(
                                  Prepared(
                                    d,
                                    idx,
                                    key,
                                    body,
                                    sha,
                                    loc,
                                    StoredVector(key, d.embedding, metadata),
                                    requestBytes
                                  )
                                )
                          }
                      }
                  }
              }
          }
    }
  }
}
