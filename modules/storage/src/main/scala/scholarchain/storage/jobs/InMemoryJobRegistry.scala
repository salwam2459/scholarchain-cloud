package scholarchain.storage.jobs

import java.util.concurrent.ConcurrentLinkedQueue

import scala.collection.mutable

import scholarchain.storage.config.JobRegistrySettings
import scholarchain.storage.ports._
import scholarchain.storage.retry.{Jitter, Retrier, Sleeper}

/**
 * The in-process [[JobRegistry]] for tests and local runs (one JVM only: it is not durable and is
 * not shared between service tasks). It is [[ItemStoreJobRegistry]] over
 * [[InMemoryJobRegistry.Store]], a store with DynamoDB single-item semantics (each conditional
 * write is atomic), so its claims, conflicts, transitions, expiry, retries, and timeouts behave
 * exactly as the DynamoDB adapter's.
 */
object InMemoryJobRegistry {

  /**
   * Builds the fake. `store` can be shared to inspect items or inject failures; `sleeper` defaults
   * to no waiting so retry tests run fast.
   */
  def apply(
      settings: JobRegistrySettings,
      store: Store = new Store,
      sleeper: Sleeper = (_: Long) => ()
  ): ItemStoreJobRegistry =
    new ItemStoreJobRegistry(
      store,
      settings,
      new Retrier(settings.retry, sleeper, Jitter.uniform),
      new RegistryDeadline(
        settings.timeoutMillis,
        settings.maxConcurrentCalls,
        settings.maxQueuedCalls
      )
    )

  /**
   * A thread-safe in-process item store for one registry table (DynamoDB semantics for GetItem,
   * conditional PutItem, and conditional UpdateItem; the registry uses no other call). `failures`
   * are returned, in order, by the next store calls instead of running them; `delayMillis` makes
   * every call slow (for timeout tests).
   */
  final class Store extends ItemStore {
    private val items = mutable.Map.empty[(String, String, String), Item]
    val failures = new ConcurrentLinkedQueue[StorageError]()
    @volatile var delayMillis: Long = 0L
    @volatile var calls: Int = 0

    def snapshot: Map[(String, String, String), Item] = synchronized(items.toMap)

    private def k(t: String, key: ItemKey) = (t, key.partitionValue, key.sortValue)

    private def step[A](body: => Either[StorageError, A]): Either[StorageError, A] = {
      if (delayMillis > 0) Thread.sleep(delayMillis)
      synchronized {
        calls += 1
        Option(failures.poll()) match {
          case Some(e) => Left(e)
          case None    => body
        }
      }
    }

    def get(table: String, key: ItemKey): Either[StorageError, Option[Item]] =
      step(Right(items.get(k(table, key))))

    def putIf(table: String, item: Item, condition: Condition): Either[StorageError, Unit] =
      step {
        ItemKey.of(ItemStoreJobRegistry.Keys, item) match {
          case None => Left(StorageError.Permanent("PutItem", "ValidationException: key missing"))
          case Some(key) =>
            if (!Condition.holds(condition, items.get(k(table, key))))
              Left(StorageError.PreconditionFailed("PutItem", "ConditionalCheckFailedException"))
            else { items(k(table, key)) = item; Right(()) }
        }
      }

    def updateIf(
        table: String,
        key: ItemKey,
        set: Map[String, AttributeValue],
        condition: Condition
    ): Either[StorageError, Unit] =
      step {
        val existing = items.get(k(table, key))
        if (!Condition.holds(condition, existing))
          Left(StorageError.PreconditionFailed("UpdateItem", "ConditionalCheckFailedException"))
        else { items(k(table, key)) = existing.getOrElse(Item(key.attributes)) ++ set; Right(()) }
      }

    def batchPut(table: String, items: Vector[Item]): Either[StorageError, Vector[Item]] =
      Left(StorageError.Permanent("BatchWriteItem", "the job registry never batch-writes"))

    def query(
        table: String,
        schema: KeySchema,
        partitionValue: String,
        sortPrefix: Option[String],
        limit: Int,
        startAfter: Option[ItemKey]
    ): Either[StorageError, ItemPage] =
      Left(StorageError.Permanent("Query", "the job registry never queries"))
  }
}

/** The DynamoDB adapter of the [[JobRegistry]]. */
object DynamoDbJobRegistry {

  /**
   * The registry over a DynamoDB client for `region` whose API-call timeout is
   * `api-call-timeout-ms`, writing the table `settings.table` (already resolved with the table
   * prefix). Credentials come from the SDK default provider chain (the ECS task role).
   */
  def apply(settings: JobRegistrySettings, region: String): ItemStoreJobRegistry =
    new ItemStoreJobRegistry(
      new scholarchain.storage.dynamodb.DynamoDbItemStore(
        scholarchain.storage.dynamodb.DynamoDbItemStore
          .client(region, settings.apiCallTimeoutMillis)
      ),
      settings,
      Retrier(settings.retry),
      new RegistryDeadline(
        settings.timeoutMillis,
        settings.maxConcurrentCalls,
        settings.maxQueuedCalls
      )
    )
}
