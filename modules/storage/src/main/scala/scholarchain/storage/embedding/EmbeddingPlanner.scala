package scholarchain.storage.embedding

import scala.collection.mutable

import scholarchain.core.Sha256
import scholarchain.storage.config.{
  EmbeddingQueueSettings,
  S3VectorsSettings,
  StorageLoaderSettings
}
import scholarchain.storage.loaders.{IdentifiedRow, VectorManifestHeader, VectorRows}
import scholarchain.storage.ports._
import scholarchain.storage.vectors.VectorOutcome

/**
 * One selected export row: its routing, its rank under the selection seed, and its position in the
 * plan. `identity` names the row uniquely within a plan.
 */
final case class WorkItem(row: IdentifiedRow, rank: String) {
  def index: String = row.index.logicalName
  def identity: String = WorkItem.identityOf(row)
}

object WorkItem {
  private val US = "\u001f"

  def identityOf(r: IdentifiedRow): String =
    Vector(
      r.index.logicalName,
      r.source.documentType,
      r.source.subjectId,
      r.source.window,
      r.source.sourceKey
    )
      .mkString(US)

  /**
   * The rank of a row under `seed` (rule `embedding-selection-v1`): lower ranks are chosen first.
   */
  def rankOf(seed: String, r: IdentifiedRow): String =
    Sha256.hexOfUtf8(Vector(EmbeddingPlanner.SelectionVersion, seed, identityOf(r)).mkString(US))
}

/** One plan batch: consecutive items of one index, the unit of checkpointing. */
final case class PlanBatch(number: Int, batchId: String, index: String, items: Vector[WorkItem])

/** Two or more rows of the scanned windows that share one identity; every occurrence is refused. */
final case class DuplicateRow(index: String, subject: String, occurrences: Int)

/**
 * A deterministic plan: the descriptor (with the plan ID), the batches, and what the scan found.
 *
 * @param scannedByIndex
 *   rows read per logical index (all scanned windows)
 * @param scanRejects
 *   rows or mappings refused while scanning (identity, routing, unsupported mapping)
 */
final case class EmbeddingPlan(
    descriptor: EmbeddingPlanDescriptor,
    batches: Vector[PlanBatch],
    scannedByIndex: Map[String, Int],
    scanRejects: Vector[VectorOutcome.Rejected],
    duplicates: Vector[DuplicateRow]
) {
  def items: Int = batches.map(_.items.size).sum
}

/**
 * Builds the deterministic plan of a bounded embedding run (selection rule
 * `embedding-selection-v1`, plan schema `embedding-plan-v1`).
 *
 *   1. Every mapping of the manifest is scanned in the configured `selection.windows`, one verified
 *      file at a time ([[ExportRowScanner]]); each row is identified and routed like the S3 Vectors
 *      loader does ([[VectorRows]]). Refused rows and mappings are scan rejects.
 *   2. Each row is ranked by `SHA-256("embedding-selection-v1" US seed US identity)`, where the
 *      identity is (logical index, document type, subject, window, source key). The rank depends on
 *      neither file order nor time, so the same inputs always select the same rows.
 *   3. Per index, the `per-index-max-items` lowest-ranked rows are kept (a bounded heap, so memory
 *      holds at most the caps, not the export). Rows that share an identity are duplicates: every
 *      occurrence is refused and reported, never merged. A duplicate removed after ranking is not
 *      replaced, so an index with duplicates may hold fewer rows than its cap.
 *   4. Across indexes, the `max-items` lowest-ranked kept rows form the plan.
 *   5. Per index (in the core order of logical indexes), rows in rank order are cut into batches of
 *      `embed-batch-size`. A batch ID is the SHA-256 of the plan ID, the index, and the batch's
 *      identities.
 *
 * The plan ID is the SHA-256 hex of the plan version, the run ID, the load manifest's SHA-256, the
 * model version, and the selection settings (windows, seed, caps, max-items, embed-batch-size).
 * Per-invocation bounds (max-items-per-run, concurrency, time budget) are not part of it, so
 * invocations with different bounds resume the same plan.
 */
object EmbeddingPlanner {
  val SelectionVersion = "embedding-selection-v1"
  val PlanVersion: String = EmbeddingPlanDescriptor.SchemaVersion

  private val US = "\u001f"

  def plan(
      run: RunDirectory,
      header: VectorManifestHeader,
      scanner: ExportRowScanner,
      storage: StorageLoaderSettings,
      queue: EmbeddingQueueSettings,
      modelVersion: String
  ): Either[Vector[String], EmbeddingPlan] = {
    val m = header.manifest
    val selection = queue.selection
    val rejects = Vector.newBuilder[VectorOutcome.Rejected]
    val scanned = mutable.Map.empty[String, Int].withDefaultValue(0)
    val seen = mutable.HashMap.empty[String, Int]
    // Per index: a max-heap on rank holding the lowest-ranked rows seen so far.
    val heaps = S3VectorsSettings.RequiredIndexes.map { i =>
      i -> mutable.PriorityQueue.empty[WorkItem](Ordering.by[WorkItem, String](_.rank))
    }.toMap
    val failures = Vector.newBuilder[String]

    m.vectors.foreach { mapping =>
      val missing = VectorRows.missingColumns(mapping, storage)
      if (missing.nonEmpty)
        rejects += VectorOutcome.Rejected(
          mapping.table.table,
          RejectReason.UnsupportedMapping,
          s"configured s3vectors.columns ${missing.mkString(", ")} are not metadata columns of ${mapping.table.table}"
        )
      else
        selection.windows.foreach { w =>
          var ordinal = 0
          scanner.scan(run, mapping.table, w, storage.s3vectors.maxRowsPerTable) { rows =>
            rows.foreach { row =>
              VectorRows.identify(mapping, w, row, ordinal, storage) match {
                case Left(r) => rejects += r
                case Right(id) =>
                  val item = WorkItem(id, WorkItem.rankOf(selection.seed, id))
                  scanned(item.index) += 1
                  val n = seen.getOrElse(item.identity, 0) + 1
                  seen(item.identity) = n
                  val cap = selection.perIndexMaxItems.getOrElse(item.index, 0)
                  val heap = heaps(item.index)
                  if (n == 1 && cap > 0) {
                    if (heap.size < cap) heap.enqueue(item)
                    else if (item.rank < heap.head.rank) { heap.dequeue(); heap.enqueue(item) }
                  }
              }
              ordinal += 1
            }
          } match {
            case Left(e) =>
              failures += s"${mapping.table.table}/window=$w: ${e.describe}"
            case Right(_) => ()
          }
        }
    }

    val scanFailures = failures.result()
    if (scanFailures.nonEmpty) Left(scanFailures)
    else {
      val duplicateIds = seen.collect { case (id, n) if n > 1 => id -> n }
      val duplicates = duplicateIds.toVector.sortBy(_._1).map { case (id, n) =>
        val parts = id.split(US, -1)
        DuplicateRow(parts(0), parts.drop(1).mkString("/"), n)
      }
      val kept = heaps.values.flatMap(_.toVector).filterNot(i => duplicateIds.contains(i.identity))
      val chosen = kept.toVector.sortBy(_.rank).take(selection.maxItems)
      val byIndex = chosen.groupBy(_.index)
      val planId = Sha256.hexOfUtf8(
        Vector(
          PlanVersion,
          m.runId,
          header.manifestSha256,
          modelVersion,
          selection.windows.mkString(","),
          selection.seed,
          S3VectorsSettings.RequiredIndexes
            .map(i => s"$i=${selection.perIndexMaxItems.getOrElse(i, 0)}")
            .mkString(","),
          selection.maxItems.toString,
          queue.embedBatchSize.toString
        ).mkString(US)
      )
      var number = 0
      val batches = S3VectorsSettings.RequiredIndexes.flatMap { i =>
        byIndex.getOrElse(i, Vector.empty).sortBy(_.rank).grouped(queue.embedBatchSize).map {
          items =>
            val id = Sha256.hexOfUtf8(
              (Vector("embedding-batch-v1", planId, i) ++ items.map(_.identity)).mkString(US)
            )
            val b = PlanBatch(number, id, i, items)
            number += 1
            b
        }
      }
      val descriptor = EmbeddingPlanDescriptor(
        EmbeddingPlanDescriptor.SchemaVersion,
        planId,
        m.runId,
        m.snapshot,
        modelVersion,
        selection.windows,
        selection.seed,
        S3VectorsSettings.RequiredIndexes
          .map(i => i -> selection.perIndexMaxItems.getOrElse(i, 0))
          .toMap,
        selection.maxItems,
        queue.embedBatchSize,
        S3VectorsSettings.RequiredIndexes.map(i => i -> byIndex.get(i).fold(0)(_.size)).toMap,
        batches.map(_.batchId)
      )
      Right(
        EmbeddingPlan(
          descriptor,
          batches,
          S3VectorsSettings.RequiredIndexes.map(i => i -> scanned(i)).toMap,
          rejects.result(),
          duplicates
        )
      )
    }
  }
}
