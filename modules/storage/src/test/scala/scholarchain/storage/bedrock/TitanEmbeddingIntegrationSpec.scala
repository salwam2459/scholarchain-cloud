package scholarchain.storage.bedrock

import org.scalatest.funsuite.AnyFunSuite

import scholarchain.core.config.{ConfigGroup, ConfigLoader}
import scholarchain.storage.config.{EmbeddingQueueSettings, StorageLoaderSettings}
import scholarchain.storage.fakes.RequiresAws

/**
 * Bounded Amazon Bedrock integration suite (skeleton). Tagged [[RequiresAws]], so `sbt check` never
 * runs it. It runs only when `SCHOLARCHAIN_STORAGE_IT_PROFILE` is set (the approved profile named
 * in the phase work order) and core's configuration loads with `SCHOLARCHAIN_CONFIG_FILE` holding
 * the `scholarchain.storage-loader` (with `embedding-queue` and `bedrock`) and
 * `scholarchain.rag.embedding` sections.
 *
 * Bound: exactly one InvokeModel call with a fixed, non-sensitive input of a few tokens. It writes
 * nothing and needs no cleanup. The model binding is read from the same keys rag reads (model ID
 * from core, dimensions, normalization, Region, and profile from `scholarchain.rag.embedding`); the
 * model version string is given by `SCHOLARCHAIN_EMBEDDING_IT_MODEL_VERSION` because its formula is
 * rag's.
 */
class TitanEmbeddingIntegrationSpec extends AnyFunSuite {

  test(
    "one bounded Titan V2 call returns the configured dimension and a token count",
    RequiresAws
  ) {
    assume(sys.env.contains("SCHOLARCHAIN_STORAGE_IT_PROFILE"), "integration profile not set")
    assume(sys.env.contains("SCHOLARCHAIN_EMBEDDING_IT_MODEL_VERSION"), "model version not set")
    val loaded = ConfigLoader
      .loadFromEnvironment(Set(ConfigGroup.Storage, ConfigGroup.Models))
      .fold(e => fail(e.toString), identity)
    val file = ConfigLoader
      .parseFile(sys.env(ConfigLoader.ConfigFileEnvVar))
      .fold(e => fail(e.toString), identity)
      .resolve()
    val storage = StorageLoaderSettings
      .fromConfig(file, loaded.config.storage.get.vectorIndexes)
      .fold(e => fail(e.mkString("; ")), identity)
    val limits = EmbeddingQueueSettings
      .fromConfig(file, storage)
      .fold(e => fail(e.mkString("; ")), identity)
      .bedrock
    val rag = "scholarchain.rag.embedding"
    val profile = file.getString(s"$rag.credentials-profile")
    val binding = TitanModelBinding(
      loaded.config.models.get.embeddingModelId,
      file.getInt(s"$rag.dimensions"),
      file.getBoolean(s"$rag.normalize"),
      file.getString(s"$rag.region"),
      if (profile == "default-chain") None else Some(profile),
      sys.env("SCHOLARCHAIN_EMBEDDING_IT_MODEL_VERSION")
    )
    val adapter =
      TitanEmbeddingAdapter.create(binding, limits).fold(e => fail(e.mkString("; ")), identity)
    val r = adapter.embed("ScholarChain bounded integration probe")
    assert(r.exists(_.vector.size == binding.dimensions), r)
    assert(r.exists(_.inputTokens > 0), r)
  }
}
