package scholarchain.storage.embedding

import java.nio.charset.StandardCharsets

import scala.util.Try

import scholarchain.core.SourceType
import scholarchain.storage.config.{S3Buckets, S3Limits}
import scholarchain.storage.objects._
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Retrier, RetryAttempt}

/**
 * The [[EmbeddingCheckpointStore]] over ordinary S3 (the reports zone of the curated bucket). Every
 * record is a create-only, versioned object written through [[VersionedObjectWriter]]:
 *
 * {{{
 * <root>/reports/storage.embedding-queue/snapshot=<s>/schema=embedding-checkpoint-v1/run=<r>/plan-<planId>/plan.json
 * <root>/reports/storage.embedding-queue/snapshot=<s>/schema=embedding-checkpoint-v1/run=<r>/plan-<planId>/batch-<nnnnnn>.json
 * }}}
 *
 * `<r>` is the Spark run whose manifest is planned. Records are compact JSON (upickle) with fixed
 * field order, so writing the same record again is Unchanged; a different record under an existing
 * key is a KeyConflict and returned as Left (nothing is overwritten). Nothing here deletes: the
 * records are run evidence, removed only by the human cleanup path.
 */
final class ObjectStoreCheckpointStore(
    store: ObjectStore,
    writer: VersionedObjectWriter,
    buckets: S3Buckets,
    limits: S3Limits,
    retrier: Retrier,
    onRetry: RetryAttempt => Unit
) extends EmbeddingCheckpointStore {
  import ObjectStoreCheckpointStore._

  def recordPlan(plan: EmbeddingPlanDescriptor): Either[String, Unit] =
    location(plan, PlanName).flatMap(loc => write(plan, loc, upickle.default.write(plan)))

  def completed(
      plan: EmbeddingPlanDescriptor,
      batch: Int
  ): Either[StorageError, Option[BatchCheckpoint]] =
    location(plan, batchName(batch)) match {
      case Left(e) => Left(StorageError.Permanent(Operation, e))
      case Right(loc) =>
        retrier.run("GetObject", onRetry)(store.read(loc, limits.maxManifestBytes)).flatMap {
          case None => Right(None)
          case Some(bytes) =>
            Try(
              upickle.default.read[BatchCheckpoint](new String(bytes, StandardCharsets.UTF_8))
            ).toEither.left
              .map(e => StorageError.Malformed(Operation, s"$loc: ${e.getClass.getSimpleName}"))
              .flatMap { c =>
                if (
                  c.schemaVersion == BatchCheckpoint.SchemaVersion && c.planId == plan.planId &&
                  c.batch == batch
                ) Right(Some(c))
                else
                  Left(
                    StorageError.Malformed(
                      Operation,
                      s"$loc holds a checkpoint of plan ${c.planId} batch ${c.batch} (${c.schemaVersion})"
                    )
                  )
              }
        }
    }

  def markCompleted(plan: EmbeddingPlanDescriptor, c: BatchCheckpoint): Either[String, Unit] =
    location(plan, batchName(c.batch)).flatMap(loc => write(plan, loc, upickle.default.write(c)))

  private def write(
      plan: EmbeddingPlanDescriptor,
      loc: ObjectLocation,
      json: String
  ): Either[String, Unit] = {
    val body = (json + "\n").getBytes(StandardCharsets.UTF_8)
    writer.write(
      loc,
      ObjectSource.bytes(body),
      None,
      Some(body.length.toLong),
      ObjectProvenance(
        SourceType.ScholarChain,
        plan.planId,
        "embedding-queue",
        plan.snapshot,
        plan.runId,
        Producer,
        SchemaVersion,
        None
      ),
      onRetry
    ) match {
      case WriteOutcome.Rejected(l, reason, detail) => Left(s"$l: ${reason.wire}: $detail")
      case _                                        => Right(())
    }
  }

  private def location(
      plan: EmbeddingPlanDescriptor,
      name: String
  ): Either[String, ObjectLocation] =
    ObjectLayout.location(
      limits.rootPrefix,
      buckets,
      VersionedKey(
        S3Zone.Reports,
        Producer,
        plan.snapshot,
        SchemaVersion,
        plan.runId,
        s"plan-${plan.planId}/$name"
      ),
      limits.maxKeyBytes
    )
}

object ObjectStoreCheckpointStore {
  val Producer = "storage.embedding-queue"
  val SchemaVersion: String = BatchCheckpoint.SchemaVersion
  val PlanName = "plan.json"
  val Operation = "ReadCheckpoint"

  def batchName(batch: Int): String = f"batch-$batch%06d.json"
}
