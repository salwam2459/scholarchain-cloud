package scholarchain.storage.dynamodb

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigGroup, ConfigLoader}
import scholarchain.storage.config.{DynamoDbTableNames, StorageLoaderSettings}
import scholarchain.storage.fakes.{RecordFixtures, RequiresAws}
import scholarchain.storage.items.{ConditionalItemWriter, EntityLinkCacheTable, ItemWriteOutcome}
import scholarchain.storage.retry.Retrier

/**
 * Bounded DynamoDB integration suite (skeleton). Tagged [[RequiresAws]], so `sbt check` never runs
 * it. Execution is deferred to Phase 12 or later by human decision and must use the approved
 * profile named in that phase's work order; the tables must already exist (created by
 * infra-engineer's Terraform).
 *
 * It runs only when `SCHOLARCHAIN_STORAGE_IT_PROFILE` is set and core's configuration (with
 * `SCHOLARCHAIN_CONFIG_FILE` holding the `scholarchain.storage-loader` section) loads. Bound: one
 * EntityLinkCache item of under 2 KB, written twice (the second write must be Unchanged), so at
 * most two conditional puts and one consistent read. The suite never deletes; the item is removed
 * by the human cleanup procedure.
 */
class DynamoDbItemStoreIntegrationSpec extends AnyFunSuite {

  test("a conditional create followed by a reload is Created then Unchanged", RequiresAws) {
    assume(sys.env.contains("SCHOLARCHAIN_STORAGE_IT_PROFILE"), "integration profile not set")
    val loaded = ConfigLoader
      .loadFromEnvironment(Set(ConfigGroup.Storage))
      .fold(e => fail(e.toString), identity)
    val file = ConfigLoader
      .parseFile(sys.env(ConfigLoader.ConfigFileEnvVar))
      .fold(e => fail(e.toString), identity)
    val settings = StorageLoaderSettings
      .fromConfig(file.resolve(), loaded.config.storage.get.vectorIndexes)
      .fold(e => fail(e.mkString("; ")), identity)
    val names = DynamoDbTableNames.resolve(
      loaded.config.storage.get.dynamoDbTablePrefix,
      settings.dynamodb.tables
    )
    val store = new DynamoDbItemStore(DynamoDbItemStore.client(loaded.config.aws.region))
    val writer = new ConditionalItemWriter(store, Retrier(settings.retry), settings.dynamodb)
    val table = new EntityLinkCacheTable(store, names.entityLinkCache, writer, settings.dynamodb)
    val d = RecordFixtures.decision()
    val first = table.put(d, _ => ())
    assert(
      first.isInstanceOf[ItemWriteOutcome.Created] || first
        .isInstanceOf[ItemWriteOutcome.Unchanged],
      first
    )
    assert(table.put(d, _ => ()).isInstanceOf[ItemWriteOutcome.Unchanged])
  }
}
