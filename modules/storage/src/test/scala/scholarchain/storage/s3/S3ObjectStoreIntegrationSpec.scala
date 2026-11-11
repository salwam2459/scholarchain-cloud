package scholarchain.storage.s3

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.Sha256
import scholarchain.core.config.{ConfigGroup, ConfigLoader}
import scholarchain.storage.config.{S3Buckets, StorageLoaderSettings}
import scholarchain.storage.fakes.{RequiresAws, TestSupport}
import scholarchain.storage.objects._
import scholarchain.storage.ports.ObjectSource
import scholarchain.storage.retry.Retrier

/**
 * Bounded S3 integration suite (skeleton). Tagged [[RequiresAws]], so `sbt check` never runs it.
 * Execution is deferred to Phase 12 or later by human decision and must use the approved profile
 * named in that phase's work order.
 *
 * It runs only when `SCHOLARCHAIN_STORAGE_IT_PROFILE` is set and core's configuration (with
 * `SCHOLARCHAIN_CONFIG_FILE` holding the `scholarchain.storage-loader` section) loads. Bound: one
 * object of a few bytes, written twice (the second write must be a no-op), under
 * `<root>/logs/storage.it/...`. The suite never deletes; the object is removed by the human cleanup
 * procedure.
 */
class S3ObjectStoreIntegrationSpec extends AnyFunSuite {

  test("a conditional create followed by a reload is Stored then Unchanged", RequiresAws) {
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
    val buckets = S3Buckets.fromCore(loaded.config.storage.get)
    val store = new S3ObjectStore(S3ObjectStore.client(loaded.config.aws.region))
    val writer = new VersionedObjectWriter(store, Retrier(settings.retry), settings.s3)
    val body = TestSupport.utf8("scholarchain storage integration probe v1")
    val sha = "sha256:" + Sha256.hex(body)
    val name = ObjectLayout.contentAddressedName(sha, "txt").fold(fail(_), identity)
    val key = VersionedKey(
      S3Zone.Logs,
      "storage.it",
      "integration",
      "s3-it-v1",
      TestSupport.RunIdValue,
      name
    )
    val location = ObjectLayout
      .location(settings.s3.rootPrefix, buckets, key, settings.s3.maxKeyBytes)
      .fold(fail(_), identity)
    val prov = TestSupport.provenance.copy(
      sourceRef = name,
      producer = "storage.it",
      schemaVersion = "s3-it-v1"
    )
    val first = writer.write(location, ObjectSource.bytes(body), Some(sha), None, prov, _ => ())
    assert(
      first.isInstanceOf[WriteOutcome.Stored] || first.isInstanceOf[WriteOutcome.Unchanged],
      first
    )
    assert(
      writer.write(location, ObjectSource.bytes(body), Some(sha), None, prov, _ => ()) ==
        WriteOutcome.Unchanged(location, sha, body.length.toLong)
    )
  }
}
