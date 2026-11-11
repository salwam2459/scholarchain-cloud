package scholarchain.storage.s3vectors

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigGroup, ConfigLoader}
import scholarchain.storage.config.StorageLoaderSettings
import scholarchain.storage.fakes.RequiresAws
import scholarchain.storage.vectors.{BoundedVectorQuery, VectorChecks}

/**
 * Bounded S3 Vectors integration suite (skeleton). Tagged [[RequiresAws]], so `sbt check` never
 * runs it. Execution is deferred to Phase 12 or later by human decision and must use the approved
 * profile named in that phase's work order; the vector bucket and the five indexes must already
 * exist (infra-engineer's Terraform).
 *
 * It runs only when `SCHOLARCHAIN_STORAGE_IT_PROFILE` is set and core's configuration (with
 * `SCHOLARCHAIN_CONFIG_FILE` holding the `scholarchain.storage-loader` section) loads. Bound: one
 * GetIndex per configured index and one query with topK = 1 against the first index. It writes
 * nothing and needs no cleanup.
 */
class S3VectorsIntegrationSpec extends AnyFunSuite {

  test(
    "the provisioned indexes match the configuration and answer one bounded query",
    RequiresAws
  ) {
    assume(sys.env.contains("SCHOLARCHAIN_STORAGE_IT_PROFILE"), "integration profile not set")
    val loaded = ConfigLoader
      .loadFromEnvironment(Set(ConfigGroup.Storage))
      .fold(e => fail(e.toString), identity)
    val file = ConfigLoader
      .parseFile(sys.env(ConfigLoader.ConfigFileEnvVar))
      .fold(e => fail(e.toString), identity)
    val storage = loaded.config.storage.get
    val settings = StorageLoaderSettings
      .fromConfig(file.resolve(), storage.vectorIndexes)
      .fold(e => fail(e.mkString("; ")), identity)
    val client = S3Vectors.client(loaded.config.aws.region)
    val catalog = new S3VectorsLoaderStore(client, storage.vectorBucket)
    assert(VectorChecks.verifyIndexes(catalog, settings.s3vectors).isEmpty)
    val first = settings.s3vectors.indexes.head
    val query = new BoundedVectorQuery(
      new S3VectorsSearch(client, storage.vectorBucket),
      settings.s3vectors,
      storage.curatedBucket
    )
    val probe = Vector.tabulate(first.spec.dimension)(i => if (i == 0) 1f else 0f)
    val r = query.query(first.logicalName, probe, 1, None)
    assert(r.exists(_.size <= 1), r)
  }
}
