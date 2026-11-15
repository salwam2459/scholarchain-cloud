package scholarchain.services.runtime

import com.typesafe.config.{
  Config,
  ConfigException,
  ConfigFactory,
  ConfigResolveOptions,
  ConfigUtil,
  ConfigValueFactory
}

import scholarchain.core.config.{ConfigKeys, ConfigLoader}
import scholarchain.rag.RagSettings
import scholarchain.services.api.{ApiSettings, UnknownKeys}
import scholarchain.services.ingestion.IngestionSettings
import scholarchain.storage.config.StorageLoaderSettings

/**
 * Reads the versioned deployment HOCON file of the services entry points (the file named by
 * `SCHOLARCHAIN_CONFIG_FILE`, packaged into the image at [[DeploymentConfig.ImagePath]]).
 *
 * The file may hold optional environment substitutions (`key = ${?SCHOLARCHAIN_...}`) for the
 * deployment-specific values of the services, storage, and rag sections. They resolve against an
 * explicit environment layer, never against the JVM's system environment or system properties
 * (`ConfigResolveOptions.noSystem`), and that layer holds only [[visible]] variables: names that
 * start with `SCHOLARCHAIN_` and do not name a secret (see [[SensitiveWords]]). So a substitution
 * can never copy a credential or the API key into a configuration value (from where it could reach
 * a refusal message). Core keys (`scholarchain.environment`, `aws`, `storage`, `models`, `bounds`)
 * are still read by core's ConfigLoader, whose own environment layer wins over this file.
 *
 * An unset optional substitution leaves the value before it (by convention `"__UNSET__"`, refused
 * by every loader), so a missing variable fails closed with the key's name.
 */
object DeploymentConfig {

  /** Where the packaged template lands in the image (sbt-native-packager Universal `conf/`). */
  val ImagePath = "/opt/docker/conf/scholarchain.conf"

  /** The only variables a substitution in the file can see start with this prefix. */
  val EnvPrefix = "SCHOLARCHAIN_"

  /** A variable whose name contains one of these words is never visible to substitutions. */
  val SensitiveWords: Vector[String] =
    Vector("KEY", "SECRET", "TOKEN", "PASSWORD", "CREDENTIAL", "SESSION")

  /** Whether a substitution in the file may read the variable `name`. */
  def visible(name: String): Boolean =
    name.startsWith(EnvPrefix) && !SensitiveWords.exists(w => name.toUpperCase.contains(w))

  /** The environment layer substitutions resolve against (visible variables only). */
  def envLayer(env: Map[String, String]): Config =
    env.toVector
      .filter { case (k, _) => visible(k) }
      .sortBy(_._1)
      .foldLeft(ConfigFactory.empty("environment variables (SCHOLARCHAIN_ prefix)")) {
        case (c, (k, v)) =>
          c.withValue(ConfigUtil.joinPath(k), ConfigValueFactory.fromAnyRef(v))
      }

  /** The file named by `--config` (when given) or by `SCHOLARCHAIN_CONFIG_FILE`. */
  def path(env: Map[String, String], override0: Option[String]): Either[Vector[String], String] =
    override0.orElse(env.get(ConfigLoader.ConfigFileEnvVar)).filter(_.trim.nonEmpty) match {
      case Some(p) => Right(p)
      case None =>
        Left(
          Vector(
            s"${ConfigLoader.ConfigFileEnvVar}: required (the versioned HOCON file, in the image $ImagePath)"
          )
        )
    }

  /** The root object of every ScholarChain setting. */
  val Namespace = "scholarchain"

  /** The top-level sections of `scholarchain` in the deployment file, each checked by its owner. */
  val Sections: Set[String] = {
    val core = (ConfigKeys.all.map(_.path) :+ ConfigLoader.VersionPath)
      .map(_.stripPrefix(Namespace + "."))
      .map(p => ConfigUtil.splitPath(p).get(0))
    val others = Vector(
      ApiSettings.Root,
      IngestionSettings.Root,
      StorageLoaderSettings.Root,
      RagSettings.Root
    ).map(_.stripPrefix(Namespace + "."))
    (core ++ others).toSet
  }

  /**
   * Keys of the file that no reader reads: an unknown top-level section of `scholarchain` (not one
   * of [[Sections]]), unknown keys in `scholarchain.api` (with `api.runtime`) and
   * `scholarchain.ingestion`, and unknown keys in storage's `scholarchain.storage-loader` (reported
   * by its owner, `StorageLoaderSettings.unknownKeys`). Every services entry point refuses all of
   * them in one refusal, before any reader runs and whichever sections it reads itself, because one
   * file configures every workload. Only key paths are reported, never values. The contents of the
   * core sections (`environment`, `aws`, `storage`, `graph`, `entity-resolution`, `models`,
   * `bounds`) and of rag's `rag` are left to their owners' readers. Keys outside `scholarchain`
   * (substitution helpers such as `vector-index-spec`) are not checked.
   */
  def unknownKeys(file: Config): Vector[String] =
    UnknownKeys.problems(file, Namespace, Set.empty, delegated = Sections) ++
      ApiSettings.unknownKeys(file) ++
      RuntimeSettings.unknownKeys(file) ++
      IngestionSettings.unknownKeys(file) ++
      StorageLoaderSettings.unknownKeys(file)

  /**
   * Parses `path`, resolves it against the visible environment, and refuses [[unknownKeys]],
   * failing closed.
   */
  def load(path: String, env: Map[String, String]): Either[Vector[String], Config] =
    ConfigLoader.parseFile(path) match {
      case Left(errors) => Left(errors.map(e => s"${e.key}: ${e.message}"))
      case Right(file) =>
        resolve(file, env).flatMap { c =>
          val unknown = unknownKeys(c)
          if (unknown.nonEmpty) Left(unknown) else Right(c)
        }
    }

  def resolve(file: Config, env: Map[String, String]): Either[Vector[String], Config] =
    try Right(file.withFallback(envLayer(env)).resolve(ConfigResolveOptions.noSystem()))
    catch {
      case e: ConfigException =>
        Left(Vector(s"${ConfigLoader.ConfigFileEnvVar}: ${e.getMessage}"))
    }
}
