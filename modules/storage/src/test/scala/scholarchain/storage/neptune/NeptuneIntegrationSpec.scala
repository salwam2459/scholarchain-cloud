package scholarchain.storage.neptune

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigGroup, ConfigLoader}
import scholarchain.storage.config.StorageLoaderSettings
import scholarchain.storage.fakes.GraphFixtures.A
import scholarchain.storage.fakes.RequiresAws
import scholarchain.storage.graph.{AllowlistedGraphReader, ReadTemplates}
import scholarchain.storage.ports.QueryParam

/**
 * Bounded Neptune integration suite (skeleton). Tagged [[RequiresAws]], so `sbt check` never runs
 * it. Execution is deferred to Phase 12 or later by human decision and must use the approved
 * profile named in that phase's work order; the cluster must already exist (infra-engineer's
 * Terraform) with IAM database authentication enabled.
 *
 * It runs only when `SCHOLARCHAIN_STORAGE_IT_PROFILE` is set and core's configuration (with
 * `SCHOLARCHAIN_CONFIG_FILE` holding the `scholarchain.storage-loader` section) loads. Bound: one
 * allowlisted read (`researcher`, at most one row) through the read-only port. It writes nothing,
 * starts no load job, and needs no cleanup.
 */
class NeptuneIntegrationSpec extends AnyFunSuite {

  test("the read-only port runs one bounded allowlisted read", RequiresAws) {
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
    val client =
      NeptuneData.client(loaded.config.storage.get.neptuneEndpoint, loaded.config.aws.region)
    val templates =
      ReadTemplates.fromSettings(settings.neptune).fold(e => fail(e.mkString), identity)
    val reader = new AllowlistedGraphReader(new NeptuneOpenCypherExecutor(client), templates)
    val r = reader.read("researcher", Map("researcherId" -> QueryParam.Text(A)))
    assert(r.exists(_.size <= 1), r)
  }
}
