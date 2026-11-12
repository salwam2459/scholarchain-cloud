package scholarchain.storage.embedding

import java.util.concurrent.{
  Callable,
  ExecutionException,
  Executors,
  ExecutorService,
  ThreadFactory
}

import scala.collection.mutable

import scholarchain.core.LoadTarget
import scholarchain.storage.config.{
  EmbeddingIngestionSettings,
  S3Buckets,
  S3VectorsSettings,
  StorageLoaderSettings
}
import scholarchain.storage.loaders.VectorManifestHeader
import scholarchain.storage.metrics._
import scholarchain.storage.objects.VersionedObjectWriter
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}
import scholarchain.storage.vectors._

/**
 * The ports the embedding queue uses. Production wiring (services' ingestion entry point):
 * `vectors` and `catalog` are one `S3VectorsLoaderStore`, `objects` an `S3ObjectStore`, `scanner` a
 * `JsonLinesRowSource`, `texts` rag's renderer adapted to [[VectorTextProvider]], `embedding` a
 * `scholarchain.storage.bedrock.TitanEmbeddingAdapter`, and `ledger` a `RunLedgerTable`.
 */
final case class EmbeddingQueuePorts(
    vectors: VectorStore,
    catalog: VectorIndexCatalog,
    objects: ObjectStore,
    scanner: ExportRowScanner,
    texts: VectorTextProvider,
    embedding: EmbeddingPort,
    ledger: LoadLedger
)

/**
 * The bounded, manifest-driven embedding work queue (no SQS): a deterministic plan
 * ([[EmbeddingPlanner]]) plus create-only checkpoints ([[ObjectStoreCheckpointStore]]).
 *
 * One invocation ([[run]]):
 *
 *   1. Refuses to start unless the embedding port's dimensions equal every index dimension, its
 *      model version fits `max-value-bytes`, the manifest header verifies, and every index exists
 *      as configured. A refusal attempts nothing and is recorded as `ManifestRefused`.
 *   2. Plans (scan, rank, cap, batch) and records the plan descriptor create-only; scan rejects and
 *      duplicates are recorded in the run ledger.
 *   3. Walks the batches in plan order. A batch with a checkpoint is resumed (not touched). Before
 *      any other batch starts, the time budget and `max-items-per-run` are checked; when one is
 *      reached the invocation stops (`STOPPED`) and the rest stays pending for the next one.
 *   4. A batch is rendered ([[VectorTextProvider]]), then written by [[VectorWriter.writeDrafts]]:
 *      duplicates, unchanged text (same text hash and model version, skipped with no model call),
 *      and key or model conflicts are settled first; only the remaining keys are embedded, at most
 *      `concurrency` calls at a time, each under the Bedrock retry budget (full jitter, transient
 *      errors only); then text objects and PutVectors batches of at most `s3vectors.batch-size`.
 *   5. A batch whose every vector is stored or unchanged is checkpointed; any other batch stays
 *      pending, and a rerun re-checks it (its finished vectors resolve to unchanged, no tokens).
 *
 * Idempotency: a rerun after a crash at any point re-does nothing that completed. Checkpointed
 * batches are skipped; a vector written but not yet checkpointed is found by GetVectors with the
 * same text hash and model version and is not embedded again; text objects are content-addressed
 * and create-only. A vector key never silently points at different text: changed text under an
 * existing key is a KeyConflict and a new model version a ModelVersionConflict (the stored vector
 * is kept).
 *
 * Ledger (target `s3-vectors`): every vector outcome (`Stored`, `Unchanged`, `Rejected` with its
 * reason), every retry (`Retried`, with the operation, among them `InvokeModel`), one `Summary` per
 * processed batch, one `Summary` for the invocation, and `Finished`. Input text never reaches the
 * ledger, the summary, or an error message: subjects are index names and vector keys.
 *
 * One queue per vector bucket at a time (PutVectors is unconditional; see [[VectorWriter]]).
 */
final class EmbeddingQueue(
    ports: EmbeddingQueuePorts,
    buckets: S3Buckets,
    storage: StorageLoaderSettings,
    settings: EmbeddingIngestionSettings,
    retrier: Retrier,
    embedRetrier: Retrier,
    ticker: Ticker
) {
  import EmbeddingRunSummary._

  val Target: String = LoadTarget.S3Vectors.wire
  val Producer: String = ObjectStoreCheckpointStore.Producer
  private val queue = settings.queue
  private val vectors = storage.s3vectors

  def run(run: RunDirectory): EmbeddingRunSummary = {
    val start = ticker.nanos()
    val ledger = new CountingLedger(ports.ledger)
    val ledgerErrors = Vector.newBuilder[String]
    def log(e: LoadEvent): Unit = ledger.record(e).left.foreach(err => ledgerErrors += err.describe)
    val vstore = new MeteredVectorStore(ports.vectors)
    val textObjects = new MeteredObjectStore(ports.objects)
    val checkpointObjects = new MeteredObjectStore(ports.objects)
    val port = ports.embedding

    def refuse(runId: String, errors: Vector[String]): EmbeddingRunSummary = {
      log(LoadEvent.ManifestRefused(runId, Target, s"${run.describe}/embedding-queue", errors))
      ledger.flush().left.foreach(err => ledgerErrors += err.describe)
      summaryOf(
        Refused,
        None,
        "",
        runId,
        "",
        Option(port.modelVersion).getOrElse(""),
        None,
        Accumulator.empty,
        ledger,
        vstore,
        textObjects,
        checkpointObjects,
        start,
        0L,
        None,
        errors,
        ledgerErrors.result()
      )
    }

    val portProblems =
      vectors.indexes.collect {
        case i if i.spec.dimension != port.dimensions =>
          s"index ${i.logicalName} has dimension ${i.spec.dimension}, the embedding port gives ${port.dimensions}"
      } ++ Vector(
        Option(port.modelVersion).forall(
          _.trim.isEmpty
        ) -> "the embedding port has no model version",
        (Option(port.modelVersion).exists(_.length > vectors.maxValueBytes)) ->
          s"the model version is longer than s3vectors.max-value-bytes ${vectors.maxValueBytes}"
      ).collect { case (true, m) => m }

    val headerOrRefusal =
      if (portProblems.nonEmpty) Left(portProblems)
      else
        VectorManifestHeader.read(
          run,
          storage,
          ports.catalog,
          queue.selection.windows,
          "embedding-queue.selection.windows"
        )

    headerOrRefusal match {
      case Left(errors) => refuse("", errors)
      case Right(header) =>
        val m = header.manifest
        val planned = EmbeddingPlanner.plan(
          run,
          header,
          ports.scanner,
          storage,
          queue,
          port.modelVersion
        )
        planned match {
          case Left(errors) => refuse(m.runId, errors)
          case Right(plan) =>
            val planSubject = s"embedding-plan/${plan.descriptor.planId}"
            def onRetry(subject: String)(a: RetryAttempt): Unit =
              log(
                LoadEvent.Retried(
                  m.runId,
                  Target,
                  subject,
                  a.operation,
                  a.attempt,
                  a.delayMillis,
                  a.error.describe
                )
              )
            val checkpoints = new ObjectStoreCheckpointStore(
              checkpointObjects,
              new VersionedObjectWriter(checkpointObjects, retrier, storage.s3),
              buckets,
              storage.s3,
              retrier,
              onRetry(planSubject)
            )
            checkpoints.recordPlan(plan.descriptor) match {
              case Left(e) =>
                refuse(m.runId, Vector(s"the plan descriptor cannot be recorded: $e"))
              case Right(()) =>
                val planNanos = ticker.nanos() - start
                execute(
                  run,
                  header,
                  plan,
                  checkpoints,
                  vstore,
                  textObjects,
                  checkpointObjects,
                  ledger,
                  log,
                  ledgerErrors,
                  start,
                  planNanos
                )
            }
        }
    }
  }

  /** Mutable tallies of one invocation. */
  final private class Accumulator {
    val embedded: mutable.Map[String, Int] = mutable.Map.empty[String, Int].withDefaultValue(0)
    val unchanged: mutable.Map[String, Int] = mutable.Map.empty[String, Int].withDefaultValue(0)
    val resumed: mutable.Map[String, Int] = mutable.Map.empty[String, Int].withDefaultValue(0)
    val rejected: mutable.Map[String, Int] = mutable.Map.empty[String, Int].withDefaultValue(0)
    val duplicates: mutable.Map[String, Int] = mutable.Map.empty[String, Int].withDefaultValue(0)
    val rejectRecords: mutable.ArrayBuffer[RejectRecord] = mutable.ArrayBuffer.empty
    val duplicateRecords: mutable.ArrayBuffer[DuplicateRecord] = mutable.ArrayBuffer.empty
    var batchesResumed = 0
    var batchesProcessed = 0
    var batchesCheckpointed = 0
    var itemsProcessed = 0
    var invocations = 0L
    var failedInvocations = 0L
    var inputTokens = 0L
    var retries = 0L
    var embedNanos = 0L
  }

  private object Accumulator {
    def empty: Accumulator = new Accumulator
  }

  private def execute(
      run: RunDirectory,
      header: VectorManifestHeader,
      plan: EmbeddingPlan,
      checkpoints: EmbeddingCheckpointStore,
      vstore: MeteredVectorStore,
      textObjects: MeteredObjectStore,
      checkpointObjects: MeteredObjectStore,
      ledger: CountingLedger,
      log: LoadEvent => Unit,
      ledgerErrors: mutable.Builder[String, Vector[String]],
      start: Long,
      planNanos: Long
  ): EmbeddingRunSummary = {
    val m = header.manifest
    val desc = plan.descriptor
    val acc = new Accumulator
    val port = ports.embedding

    plan.scanRejects.foreach { r =>
      log(LoadEvent.Rejected(m.runId, Target, r.subject, r.reason, r.detail))
      acc.rejectRecords += RejectRecord(r.subject, r.reason.wire, r.detail)
    }
    plan.duplicates.foreach { d =>
      val detail =
        s"${d.occurrences} rows share this identity; every occurrence is refused, none is merged"
      log(
        LoadEvent.Rejected(
          m.runId,
          Target,
          s"${d.index}/${d.subject}",
          RejectReason.DuplicateKey,
          detail
        )
      )
      acc.duplicates(d.index) += d.occurrences
      acc.duplicateRecords += DuplicateRecord(d.index, d.subject, d.occurrences, "row")
    }

    val context = VectorLoadContext(
      m.runId,
      m.snapshot,
      Producer,
      header.runManifest.provenance.sourceDataset,
      header.runManifest.provenance.policyVersion
    )
    val writer = new VectorWriter(
      vstore,
      new VersionedObjectWriter(textObjects, retrier, storage.s3),
      buckets,
      storage,
      retrier,
      ledger
    )
    val pool: Option[ExecutorService] =
      if (queue.concurrency <= 1) None
      else Some(Executors.newFixedThreadPool(queue.concurrency, EmbeddingQueue.daemonThreads))
    val embedder = new QueueEmbedder(port, pool, acc, log, m.runId)
    var stop: Option[String] = None
    val settled = mutable.Set.empty[Int]

    try {
      plan.batches.foreach { b =>
        checkpoints.completed(desc, b.number) match {
          case Right(Some(cp)) if cp.batchId == b.batchId =>
            acc.batchesResumed += 1
            acc.resumed(b.index) += cp.vectors
            settled += b.number
          case Right(Some(cp)) =>
            acc.rejectRecords += RejectRecord(
              s"embedding-plan/${desc.planId}/batch-${b.number}",
              RejectReason.KeyConflict.wire,
              s"the checkpoint names batch ${cp.batchId}, the plan computes ${b.batchId}"
            )
            log(
              LoadEvent.Rejected(
                m.runId,
                Target,
                s"embedding-plan/${desc.planId}/batch-${b.number}",
                RejectReason.KeyConflict,
                s"the checkpoint names batch ${cp.batchId}, the plan computes ${b.batchId}"
              )
            )
            if (stop.isEmpty) stop = Some(StopCheckpointFailure)
          case other =>
            other.left.foreach(e =>
              ledgerErrors += s"checkpoint of batch ${b.number}: ${e.describe}"
            )
            if (stop.isEmpty) {
              if (Ticker.millisSince(ticker, start) >= queue.timeBudgetMillis)
                stop = Some(StopTimeBudget)
              else if (acc.itemsProcessed + b.items.size > queue.maxItemsPerRun)
                stop = Some(StopMaxItemsPerRun)
              else if (
                process(b, desc, context, writer, embedder, checkpoints, acc, log, ledgerErrors)
              )
                settled += b.number
            }
        }
      }
    } finally pool.foreach(_.shutdownNow())

    val clean = plan.scanRejects.isEmpty && plan.duplicates.isEmpty
    val status =
      if (stop.isDefined) Stopped
      else if (settled.size == plan.batches.size && clean) Complete
      else Incomplete
    val summary = summaryOf(
      status,
      stop,
      desc.planId,
      m.runId,
      m.snapshot,
      port.modelVersion,
      Some(plan),
      acc,
      ledger,
      vstore,
      textObjects,
      checkpointObjects,
      start,
      planNanos,
      Some(plan.batches.size - settled.size),
      Vector.empty,
      Vector.empty
    )
    log(
      LoadEvent.Summary(
        m.runId,
        Target,
        s"embedding-plan/${desc.planId}/run",
        Vector(
          "batchesTotal" -> summary.batchesTotal.toLong,
          "batchesResumed" -> summary.batchesResumed.toLong,
          "batchesProcessed" -> summary.batchesProcessed.toLong,
          "batchesCheckpointed" -> summary.batchesCheckpointed.toLong,
          "batchesPending" -> summary.batchesPending.toLong,
          "itemsPlanned" -> summary.itemsPlanned.toLong,
          "itemsProcessed" -> summary.itemsProcessed.toLong,
          "embedded" -> summary.vectorsEmbedded.toLong,
          "skippedUnchanged" -> summary.vectorsUnchanged.toLong,
          "resumed" -> summary.vectorsResumed.toLong,
          "rejected" -> summary.rejectsTotal.toLong,
          "duplicates" -> summary.duplicatesTotal.toLong,
          "retried" -> summary.retriesByOperation.values.sum,
          "inputTokens" -> summary.bedrock.inputTokens,
          "invocations" -> summary.bedrock.invocations,
          "putVectorsRequests" -> summary.vectors.putRequests,
          "putVectorsBytes" -> summary.vectors.putBytes,
          "s3WriteRequests" -> summary.objects.writeRequests,
          "s3ObjectsCreated" -> summary.objects.objectsCreated,
          "s3BytesCreated" -> summary.objects.bytesCreated,
          "wallMillis" -> summary.timings.wallMillis,
          "embedMillis" -> summary.timings.embedMillis,
          "stoppedByTimeBudget" -> (if (stop.contains(StopTimeBudget)) 1L else 0L),
          "stoppedByMaxItemsPerRun" -> (if (stop.contains(StopMaxItemsPerRun)) 1L else 0L)
        )
      )
    )
    log(
      LoadEvent.Finished(
        m.runId,
        Target,
        run.describe,
        stored = summary.vectorsEmbedded,
        unchanged = summary.vectorsUnchanged + summary.vectorsResumed,
        rejected = summary.rejectsTotal + summary.duplicatesTotal,
        complete = status == Complete
      )
    )
    ledger.flush().left.foreach(err => ledgerErrors += err.describe)
    summary.copy(ledgerErrors = ledgerErrors.result())
  }

  /** Renders and writes one batch; true when it was checkpointed. */
  private def process(
      b: PlanBatch,
      desc: EmbeddingPlanDescriptor,
      context: VectorLoadContext,
      writer: VectorWriter,
      embedder: QueueEmbedder,
      checkpoints: EmbeddingCheckpointStore,
      acc: Accumulator,
      log: LoadEvent => Unit,
      ledgerErrors: mutable.Builder[String, Vector[String]]
  ): Boolean = {
    val batchStart = ticker.nanos()
    val tokensBefore = acc.inputTokens
    val callsBefore = acc.invocations
    val embedBefore = acc.embedNanos
    val port = ports.embedding
    var renderRejects = 0
    val drafts = b.items.flatMap { item =>
      val s = item.row.source
      val subject = s"${item.row.sourceRef}/${s.sourceKey}"
      def reject(detail: String): Vector[VectorDraft] = {
        renderRejects += 1
        acc.rejected(b.index) += 1
        acc.rejectRecords += RejectRecord(subject, RejectReason.InvalidRecord.wire, detail)
        log(LoadEvent.Rejected(context.runId, Target, subject, RejectReason.InvalidRecord, detail))
        Vector.empty
      }
      ports.texts.prepare(s) match {
        case Left(why)                       => reject(s"the text provider refused the row: $why")
        case Right(chunks) if chunks.isEmpty => reject("the text provider returned no chunk")
        case Right(chunks) if chunks.size > 1 && chunks.exists(_.chunkId.isEmpty) =>
          reject(s"${chunks.size} chunks, not every one has a chunk ID")
        case Right(chunks) =>
          chunks.map(c =>
            VectorDraft(
              item.index,
              s.documentType,
              s.subjectId,
              item.row.window,
              s.sourceKey,
              s.sourceVersion,
              item.row.sourceRef,
              c.chunkId,
              c.text,
              c.textFormatVersion,
              c.embeddingInput,
              port.modelVersion,
              c.attributes
            )
          )
      }
    }
    val report = writer.writeDrafts(context, drafts, embedder)
    ledgerErrors ++= report.ledgerErrors
    var stored = 0
    var unchanged = 0
    var rejected = renderRejects
    var duplicates = 0
    report.outcomes.foreach {
      case _: VectorOutcome.Stored =>
        stored += 1; acc.embedded(b.index) += 1
      case _: VectorOutcome.Unchanged =>
        unchanged += 1; acc.unchanged(b.index) += 1
      case VectorOutcome.Rejected(subject, RejectReason.DuplicateKey, _) =>
        duplicates += 1
        acc.duplicates(b.index) += 1
        acc.duplicateRecords += DuplicateRecord(b.index, subject, 1, "vector-key")
      case VectorOutcome.Rejected(subject, reason, detail) =>
        rejected += 1
        acc.rejected(b.index) += 1
        acc.rejectRecords += RejectRecord(subject, reason.wire, detail)
    }
    acc.batchesProcessed += 1
    acc.itemsProcessed += b.items.size
    val clean = renderRejects == 0 && report.rejected.isEmpty
    val checkpointed =
      clean && (checkpoints.markCompleted(
        desc,
        BatchCheckpoint(
          BatchCheckpoint.SchemaVersion,
          desc.planId,
          b.number,
          b.batchId,
          b.index,
          b.items.size,
          drafts.size,
          stored,
          unchanged,
          acc.inputTokens - tokensBefore
        )
      ) match {
        case Left(e)   => ledgerErrors += s"checkpoint of batch ${b.number}: $e"; false
        case Right(()) => acc.batchesCheckpointed += 1; true
      })
    log(
      LoadEvent.Summary(
        context.runId,
        Target,
        s"embedding-plan/${desc.planId}/batch-${b.number}",
        Vector(
          "items" -> b.items.size.toLong,
          "vectors" -> drafts.size.toLong,
          "embedded" -> stored.toLong,
          "skippedUnchanged" -> unchanged.toLong,
          "rejected" -> rejected.toLong,
          "duplicates" -> duplicates.toLong,
          "inputTokens" -> (acc.inputTokens - tokensBefore),
          "invocations" -> (acc.invocations - callsBefore),
          "embedMillis" -> (acc.embedNanos - embedBefore) / 1000000L,
          "batchMillis" -> Ticker.millisSince(ticker, batchStart),
          "checkpointed" -> (if (checkpointed) 1L else 0L)
        )
      )
    )
    checkpointed
  }

  /**
   * The [[DraftEmbedder]] of one invocation: calls the port at most `concurrency` at a time, each
   * call under the Bedrock retry budget; records retries in the ledger (on the calling thread) and
   * tallies calls, failures, tokens, and time.
   */
  final private class QueueEmbedder(
      port: EmbeddingPort,
      pool: Option[ExecutorService],
      acc: Accumulator,
      log: LoadEvent => Unit,
      runId: String
  ) extends DraftEmbedder {
    final private case class Call(
        result: Either[StorageError, EmbeddingResult],
        retries: Vector[RetryAttempt]
    )

    private def call(r: EmbeddingRequest): Call = {
      val attempts = mutable.ArrayBuffer.empty[RetryAttempt]
      val result =
        embedRetrier.run(EmbeddingQueue.InvokeModel, a => attempts += a)(port.embed(r.input))
      Call(result, attempts.toVector)
    }

    def embed(
        requests: Vector[EmbeddingRequest]
    ): Vector[Either[(RejectReason, String), Vector[Float]]] = {
      val begin = ticker.nanos()
      val calls = pool match {
        case None => requests.map(call)
        case Some(p) =>
          val futures = requests.map(r =>
            p.submit(new Callable[Call] { def call(): Call = QueueEmbedder.this.call(r) })
          )
          futures.map { f =>
            try f.get()
            catch { case e: ExecutionException if e.getCause != null => throw e.getCause }
          }
      }
      acc.embedNanos += math.max(0L, ticker.nanos() - begin)
      calls.zip(requests).map { case (c, r) =>
        c.retries.foreach { a =>
          acc.retries += 1
          log(
            LoadEvent.Retried(
              runId,
              Target,
              r.subject,
              a.operation,
              a.attempt,
              a.delayMillis,
              a.error.describe
            )
          )
        }
        c.result match {
          case Left(e) =>
            acc.failedInvocations += 1
            Left((RejectReason.EmbeddingFailed, e.describe))
          case Right(res) =>
            acc.invocations += 1
            acc.inputTokens += math.max(0L, res.inputTokens)
            if (res.vector.size != port.dimensions)
              Left(
                (
                  RejectReason.DimensionMismatch,
                  s"the model returned ${res.vector.size} components, the port declares ${port.dimensions}"
                )
              )
            else Right(res.vector)
        }
      }
    }
  }

  private def summaryOf(
      status: String,
      stop: Option[String],
      planId: String,
      runId: String,
      snapshot: String,
      modelVersion: String,
      plan: Option[EmbeddingPlan],
      acc: Accumulator,
      ledger: CountingLedger,
      vstore: MeteredVectorStore,
      textObjects: MeteredObjectStore,
      checkpointObjects: MeteredObjectStore,
      start: Long,
      planNanos: Long,
      pending: Option[Int],
      refusal: Vector[String],
      ledgerErrors: Vector[String]
  ): EmbeddingRunSummary = {
    val indexes = S3VectorsSettings.RequiredIndexes.map { i =>
      IndexCounts(
        i,
        vectors.index(i).map(_.spec.name).getOrElse(""),
        plan.flatMap(_.scannedByIndex.get(i)).getOrElse(0),
        plan.flatMap(_.descriptor.itemsByIndex.get(i)).getOrElse(0),
        acc.embedded(i),
        acc.unchanged(i),
        acc.resumed(i),
        acc.rejected(i),
        acc.duplicates(i)
      )
    }
    val wallMillis = Ticker.millisSince(ticker, start)
    val embedMillis = acc.embedNanos / 1000000L
    val planMillis = planNanos / 1000000L
    val seconds = wallMillis.toDouble / 1000.0
    val embedded = indexes.map(_.embedded).sum
    val listed = acc.rejectRecords.take(queue.summaryMaxRecords).toVector
    val dupListed = acc.duplicateRecords.take(queue.summaryMaxRecords).toVector
    EmbeddingRunSummary(
      status = status,
      stopReason = stop,
      planId = planId,
      runId = runId,
      snapshot = snapshot,
      modelVersion = modelVersion,
      batchesTotal = plan.fold(0)(_.batches.size),
      batchesResumed = acc.batchesResumed,
      batchesProcessed = acc.batchesProcessed,
      batchesCheckpointed = acc.batchesCheckpointed,
      batchesPending = pending.getOrElse(0),
      itemsPlanned = plan.fold(0)(_.items),
      itemsProcessed = acc.itemsProcessed,
      indexes = indexes,
      rejectsByReason = ledger.rejectsByReason,
      retriesByOperation = ledger.retriesByOperation,
      rejects = listed,
      rejectsListed = listed.size,
      rejectsTotal = acc.rejectRecords.size,
      duplicates = dupListed,
      duplicatesTotal = acc.duplicateRecords.size,
      bedrock = BedrockUsage(acc.invocations, acc.failedInvocations, acc.inputTokens, acc.retries),
      vectors = VectorRequestCounts(
        vstore.putRequests.get,
        vstore.putVectors.get,
        vstore.putBytes.get,
        vstore.getRequests.get,
        vstore.getKeys.get
      ),
      objects = ObjectRequestCounts(
        textObjects.writeRequests + checkpointObjects.writeRequests,
        textObjects.headRequests.get + checkpointObjects.headRequests.get,
        textObjects.readRequests.get + checkpointObjects.readRequests.get,
        textObjects.objectsCreated.get + checkpointObjects.objectsCreated.get,
        textObjects.bytesCreated.get + checkpointObjects.bytesCreated.get,
        textObjects.bytesUploaded.get + checkpointObjects.bytesUploaded.get,
        textObjects.bytesRead.get + checkpointObjects.bytesRead.get,
        textObjects.objectsCreated.get,
        checkpointObjects.objectsCreated.get
      ),
      timings = QueueTimings(
        wallMillis,
        planMillis,
        embedMillis,
        math.max(0L, wallMillis - planMillis - embedMillis),
        if (seconds > 0) embedded / seconds else 0.0,
        if (seconds > 0) acc.inputTokens / seconds else 0.0
      ),
      refusal = refusal,
      ledgerErrors = ledgerErrors
    )
  }
}

object EmbeddingQueue {
  val InvokeModel = "InvokeModel"

  private[embedding] val daemonThreads: ThreadFactory = (r: Runnable) => {
    val t = new Thread(r, "scholarchain-embedding")
    t.setDaemon(true)
    t
  }
}
