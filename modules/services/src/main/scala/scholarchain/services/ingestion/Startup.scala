package scholarchain.services.ingestion

import com.typesafe.config.{Config, ConfigException, ConfigResolveOptions}

import scholarchain.core.config.{ConfigGroup, ConfigLoader, ModelSettings, StorageSettings}
import scholarchain.rag.RagSettings
import scholarchain.storage.bedrock.TitanModelBinding
import scholarchain.storage.config._

/** Every setting the entry point needs, loaded and cross-checked. */
final case class LoadedSettings(
    region: String,
    core: StorageSettings,
    models: ModelSettings,
    storage: StorageLoaderSettings,
    jsonl: JsonLinesSettings,
    ingestion: EmbeddingIngestionSettings,
    rag: RagSettings,
    binding: TitanModelBinding,
    services: IngestionSettings
) {
  def buckets: S3Buckets = S3Buckets.fromCore(core)
  def runLedgerTable: String =
    DynamoDbTableNames.resolve(core.dynamoDbTablePrefix, storage.dynamodb.tables).runLedger
}

/**
 * Loads and cross-checks the configuration, offline (no client, no network):
 *
 *   1. core's [[ConfigLoader]] (environment over `SCHOLARCHAIN_CONFIG_FILE` over defaults), groups
 *      storage and models: buckets, vector bucket, index names, table prefix, Region, model ID;
 *   2. from the same file: `scholarchain.storage-loader` (with `jsonl`, `embedding-queue`,
 *      `bedrock`), `scholarchain.rag`, and `scholarchain.ingestion`;
 *   3. `RagSettings.crossCheck`, `RagSettings.crossCheckEmbedding`, and
 *      `TitanModelBinding.problems`.
 *
 * Any problem refuses the start; every problem found is listed.
 */
object Startup {

  def load(env: Map[String, String]): Either[Vector[String], LoadedSettings] =
    ConfigLoader.load(env, Set(ConfigGroup.Storage, ConfigGroup.Models)) match {
      case Left(errors) => Left(errors.map(e => s"${e.key}: ${e.message}"))
      case Right(loaded) =>
        val cfg = loaded.config
        (cfg.storage, cfg.models, env.get(ConfigLoader.ConfigFileEnvVar)) match {
          case (_, _, None) =>
            Left(Vector(s"${ConfigLoader.ConfigFileEnvVar}: required (the versioned HOCON file)"))
          case (Some(core), Some(models), Some(path)) =>
            parse(path).flatMap(file => fromFile(cfg.aws.region, core, models, file, env))
          case _ => Left(Vector("core configuration: storage or models group missing"))
        }
    }

  private def parse(path: String): Either[Vector[String], Config] =
    ConfigLoader.parseFile(path) match {
      case Left(errors) => Left(errors.map(e => s"${e.key}: ${e.message}"))
      case Right(c) =>
        try Right(c.resolve(ConfigResolveOptions.noSystem()))
        catch {
          case e: ConfigException =>
            Left(Vector(s"${ConfigLoader.ConfigFileEnvVar}: ${e.getMessage}"))
        }
    }

  def fromFile(
      region: String,
      core: StorageSettings,
      models: ModelSettings,
      file: Config,
      env: Map[String, String]
  ): Either[Vector[String], LoadedSettings] = {
    val storage = StorageLoaderSettings.fromConfig(file, core.vectorIndexes)
    val jsonl = RowSourceSettings.jsonLines(file)
    val ingestion = storage.flatMap(s => EmbeddingQueueSettings.fromConfig(file, s))
    val rag = RagSettings.fromConfig(file, models)
    val services = IngestionSettings.fromConfig(file, env)
    val first =
      Vector(storage, jsonl, ingestion, rag, services).flatMap(_.left.toOption).flatten.distinct
    if (first.nonEmpty) Left(first)
    else {
      val s = storage.toOption.get
      val q = ingestion.toOption.get
      val r = rag.toOption.get
      val e = r.embedding
      val binding = TitanModelBinding(
        e.modelId,
        e.dimensions,
        e.normalize,
        e.region,
        e.credentialsProfile,
        e.modelVersion
      )
      val problems =
        RagSettings.crossCheck(r, s.s3vectors) ++
          RagSettings.crossCheckEmbedding(r, q.bedrock) ++
          TitanModelBinding.problems(binding, q.bedrock).map(p => s"embedding binding: $p")
      if (problems.nonEmpty) Left(problems)
      else
        Right(
          LoadedSettings(
            region,
            core,
            models,
            s,
            jsonl.toOption.get,
            q,
            r,
            binding,
            services.toOption.get
          )
        )
    }
  }
}
