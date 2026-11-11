package scholarchain.core.config

import java.io.File

import com.typesafe.config.{
  Config,
  ConfigException,
  ConfigFactory,
  ConfigParseOptions,
  ConfigResolveOptions,
  ConfigValueType
}
import scholarchain.core.TimeWindow

/** One configuration problem, naming the key and the environment variable that can fix it. */
final case class ConfigError(key: String, message: String)

/** A loaded configuration plus the layer that supplied each key (for audit and tests). */
final case class LoadedConfig(config: ScholarChainConfig, origins: Map[String, ConfigLayer])

/**
 * Loads [[ScholarChainConfig]] with explicit precedence, highest first:
 *
 *   1. environment variables (one per key, see [[ConfigKeys]]),
 *   1. the versioned HOCON file named by `SCHOLARCHAIN_CONFIG_FILE` (optional),
 *   1. the defaults resource `scholarchain-defaults.conf` in this module.
 *
 * Only these three layers are read. JVM system properties are not a layer, and HOCON substitutions
 * are resolved without the system environment (`ConfigResolveOptions.noSystem`), so an environment
 * variable takes effect only through its mapped key. Every default is the placeholder `__UNSET__`;
 * a key still holding it after merging is an error, so loading fails closed until the environment
 * or the file supplies a real value. Files must declare `scholarchain.config-version`, which must
 * be in [[ConfigLoader.SupportedConfigVersions]].
 *
 * Groups: the caller names the [[ConfigGroup]]s its job needs; `Core` is always added. Only keys in
 * those groups are read and checked, so an unset key in a group the job did not ask for is not an
 * error, and an unset key in a required group still fails. The version check and the per-key origin
 * audit (for every key) apply to every load.
 *
 * Vector indexes (storage group): `storage.vector-indexes` is an object with exactly the five
 * logical names of [[VectorIndexNames.LogicalNames]] as keys, each a scalar key with its own
 * environment variable; the five physical names must be distinct; the removed single key
 * `storage.vector-index` and its variable `SCHOLARCHAIN_VECTOR_INDEX` are errors when set.
 */
object ConfigLoader {
  val ConfigFileEnvVar = "SCHOLARCHAIN_CONFIG_FILE"
  val Placeholder = "__UNSET__"
  val DefaultsResource = "scholarchain-defaults.conf"
  val VersionPath = "scholarchain.config-version"
  val SupportedConfigVersions: Set[Int] = Set(1)

  type Result[A] = Either[Vector[ConfigError], A]

  private val strictParse = ConfigParseOptions.defaults().setAllowMissing(false)

  /** Loads every group from the process environment. */
  def loadFromEnvironment(): Result[LoadedConfig] = load(sys.env)

  /** Loads the given groups (plus `Core`) from the process environment. */
  def loadFromEnvironment(groups: Set[ConfigGroup]): Result[LoadedConfig] =
    load(sys.env, groups)

  /** Loads every group, using `env` as the environment. */
  def load(env: Map[String, String]): Result[LoadedConfig] = load(env, ConfigGroup.all.toSet)

  /**
   * Loads the given groups (plus `Core`) using `env` as the environment (and as the source of
   * `SCHOLARCHAIN_CONFIG_FILE`).
   */
  def load(env: Map[String, String], groups: Set[ConfigGroup]): Result[LoadedConfig] =
    for {
      d <- defaults
      f <- env.get(ConfigFileEnvVar) match {
        case None       => Right(None)
        case Some(path) => parseFile(path).map(Some(_))
      }
      loaded <- resolve(env, f, d, groups)
    } yield loaded

  /** The defaults layer (placeholders only). */
  def defaults: Result[Config] =
    guard(DefaultsResource)(
      ConfigFactory.parseResources(getClass.getClassLoader, DefaultsResource, strictParse)
    )

  def parseFile(path: String): Result[Config] =
    guard(ConfigFileEnvVar)(ConfigFactory.parseFile(new File(path), strictParse))

  def parseText(hocon: String): Result[Config] =
    guard(ConfigFileEnvVar)(ConfigFactory.parseString(hocon))

  /** [[resolve]] for every group. */
  def resolve(
      env: Map[String, String],
      file: Option[Config],
      defaultsLayer: Config
  ): Result[LoadedConfig] = resolve(env, file, defaultsLayer, ConfigGroup.all.toSet)

  /**
   * Merges the three layers (environment over file over defaults) and builds the typed config for
   * the given groups (plus `Core`).
   */
  def resolve(
      env: Map[String, String],
      file: Option[Config],
      defaultsLayer: Config,
      groups: Set[ConfigGroup]
  ): Result[LoadedConfig] = {
    val required: Set[ConfigGroup] = groups + ConfigGroup.Core
    val envPairs = ConfigKeys.all.flatMap(k => env.get(k.envVar).map(v => k.path -> v))
    val envMap = new java.util.HashMap[String, AnyRef]()
    envPairs.foreach { case (p, v) => envMap.put(p, v) }
    val envLayer = ConfigFactory.parseMap(envMap, "environment variables")
    // Substitutions resolve once, against the merged layers, so a file reference such as
    // ${scholarchain.storage.raw-bucket} sees the environment override. The file is also resolved
    // on its own (never against the system environment) only to decide which keys it supplies: an
    // optional substitution with no target supplies nothing.
    val fileForOrigins: Result[Option[Config]] = file match {
      case None => Right(None)
      case Some(f) =>
        guard(ConfigFileEnvVar)(
          Some(f.resolve(ConfigResolveOptions.noSystem().setAllowUnresolved(true)))
        )
    }
    val merged = fileForOrigins.flatMap { fl =>
      guard("merge")(
        envLayer
          .withFallback(file.getOrElse(ConfigFactory.empty()))
          .withFallback(defaultsLayer)
          .resolve(ConfigResolveOptions.noSystem())
      ).map(m => (fl, m))
    }
    merged.flatMap { case (fl, m) =>
      val fileVersionErrors = fl.toVector.flatMap(f =>
        if (definesPath(f, VersionPath)) Vector.empty
        else Vector(ConfigError(VersionPath, "the configuration file must declare its version"))
      )
      val origins = ConfigKeys.all.map { k =>
        val layer =
          if (env.contains(k.envVar)) ConfigLayer.Environment
          else if (fl.exists(f => definesPath(f, k.path))) ConfigLayer.File
          else ConfigLayer.Default
        k.path -> layer
      }.toMap
      val r = new Reader(m)
      val built = build(r, required, env)
      val errors = fileVersionErrors ++ r.errors
      if (errors.nonEmpty) Left(errors) else Right(LoadedConfig(built, origins))
    }
  }

  private def build(
      r: Reader,
      required: Set[ConfigGroup],
      env: Map[String, String]
  ): ScholarChainConfig = {
    import ConfigKeys._
    def section[A](group: ConfigGroup)(body: => A): Option[A] =
      if (required.contains(group)) Some(body) else None
    ScholarChainConfig(
      configVersion = r.version(),
      groups = required,
      environment = r.string(Environment),
      aws = AwsSettings(r.string(AwsRegion)),
      storage = section(ConfigGroup.Storage)(
        StorageSettings(
          rawBucket = r.string(RawBucket),
          sampleBucket = r.string(SampleBucket),
          curatedBucket = r.string(CuratedBucket),
          neptuneEndpoint = r.string(NeptuneEndpoint),
          dynamoDbTablePrefix = r.string(DynamoDbTablePrefix),
          vectorBucket = r.string(VectorBucket),
          vectorIndexes = r.vectorIndexes(env)
        )
      ),
      graph = section(ConfigGroup.Graph)(
        GraphSettings(
          windows = r.windows(GraphWindows),
          coauthorPolicyVersion = r.string(CoauthorPolicyVersion),
          bridge = BridgeSettings(
            measure = r.string(BridgeMeasure),
            sampleSize = r.positiveInt(BridgeSampleSize),
            seed = r.long(BridgeSeed)
          )
        )
      ),
      entityResolution = section(ConfigGroup.EntityResolution) {
        val accept = r.unitInterval(ErAcceptThreshold)
        val reject = r.unitInterval(ErRejectThreshold)
        val bandMin = r.unitInterval(ErLlmBandMin)
        val bandMax = r.unitInterval(ErLlmBandMax)
        // Order: reject <= bandMin <= bandMax <= accept. Each violation is reported once, at the
        // key named in the message; a check runs only when both of its values are usable.
        def ordered(
            lower: Option[Double],
            upper: Option[Double],
            at: ConfigKey,
            message: String
        ): Unit =
          if (lower.isDefined && upper.isDefined && lower.get > upper.get) r.fail(at, message)
        ordered(
          reject,
          accept,
          ErRejectThreshold,
          "reject-threshold must not exceed accept-threshold"
        )
        ordered(reject, bandMin, ErLlmBandMin, "llm-band-min must not be below reject-threshold")
        ordered(bandMin, bandMax, ErLlmBandMax, "llm-band-max must not be below llm-band-min")
        ordered(bandMax, accept, ErLlmBandMax, "llm-band-max must not exceed accept-threshold")
        EntityResolutionSettings(
          policyVersion = r.string(ErPolicyVersion),
          acceptThreshold = accept.getOrElse(Double.NaN),
          rejectThreshold = reject.getOrElse(Double.NaN),
          llmBandMin = bandMin.getOrElse(Double.NaN),
          llmBandMax = bandMax.getOrElse(Double.NaN),
          maxAdjudicationsPerRun = r.positiveInt(ErMaxAdjudicationsPerRun)
        )
      },
      models = section(ConfigGroup.Models)(
        ModelSettings(r.string(LlmModelId), r.string(EmbeddingModelId))
      ),
      bounds = section(ConfigGroup.Bounds)(
        RuntimeBounds(
          maxPathDepth = r.positiveInt(MaxPathDepth),
          graphResultLimit = r.positiveInt(GraphResultLimit),
          vectorResultLimit = r.positiveInt(VectorResultLimit),
          maxEvidenceItems = r.positiveInt(MaxEvidenceItems),
          maxRetries = r.positiveInt(MaxRetries),
          tokenBudget = r.positiveInt(TokenBudget)
        )
      )
    )
  }

  /** True when `c` sets `path`, including to a substitution that only the merge can resolve. */
  private def definesPath(c: Config, path: String): Boolean =
    try c.hasPath(path)
    catch { case _: ConfigException.NotResolved => true }

  private def guard[A](key: String)(body: => A): Result[A] =
    try Right(body)
    catch { case e: ConfigException => Left(Vector(ConfigError(key, e.getMessage))) }

  /** Reads typed values and collects every error (the result is used only when none occurred). */
  final private class Reader(config: Config) {
    private val collected = Vector.newBuilder[ConfigError]

    def errors: Vector[ConfigError] = collected.result()

    def fail(key: ConfigKey, message: String): Unit = {
      collected += ConfigError(key.path, s"$message (environment variable ${key.envVar})")
    }

    def version(): Int =
      try {
        val v = config.getInt(VersionPath)
        if (!SupportedConfigVersions.contains(v)) {
          collected += ConfigError(VersionPath, s"unsupported configuration version $v")
        }
        v
      } catch {
        case e: ConfigException =>
          collected += ConfigError(VersionPath, e.getMessage)
          0
      }

    /** The raw text of a scalar key, or None after recording why it is unusable. */
    def raw(key: ConfigKey): Option[String] =
      try {
        if (!config.hasPath(key.path)) { fail(key, "missing"); None }
        else {
          val v = config.getString(key.path).trim
          if (v == Placeholder) { fail(key, s"still the placeholder $Placeholder"); None }
          else if (v.isEmpty) { fail(key, "empty"); None }
          else Some(v)
        }
      } catch {
        case e: ConfigException => fail(key, e.getMessage); None
      }

    def string(key: ConfigKey): String = raw(key).getOrElse("")

    private def problem(path: String, message: String): Unit = {
      collected += ConfigError(path, message)
    }

    /**
     * The five vector index names. Each key follows the scalar rules (environment override,
     * placeholder, empty). In addition: `storage.vector-indexes` is an object whose keys are
     * exactly the five logical names, the five physical names are distinct, and the removed
     * single-index key (file) or environment variable is not set.
     */
    def vectorIndexes(env: Map[String, String]): VectorIndexNames = {
      import ConfigKeys._
      if (env.contains(RemovedVectorIndexEnvVar))
        problem(
          RemovedVectorIndexPath,
          s"environment variable $RemovedVectorIndexEnvVar was removed; set the five " +
            VectorIndexKeys.map(_.envVar).mkString(", ") + " instead"
        )
      val removedInFile =
        try config.hasPath(RemovedVectorIndexPath)
        catch { case _: ConfigException => true }
      if (removedInFile)
        problem(
          RemovedVectorIndexPath,
          s"$RemovedVectorIndexPath was removed; set $VectorIndexesPath.<logical name> for " +
            VectorIndexNames.LogicalNames.mkString(", ")
        )
      try {
        if (
          config.hasPath(VectorIndexesPath) &&
          config.getValue(VectorIndexesPath).valueType() == ConfigValueType.OBJECT
        ) {
          val keys = config.getObject(VectorIndexesPath).keySet()
          val names = (keys.toArray(new Array[String](keys.size())): Array[String]).toVector.sorted
          names.filterNot(VectorIndexNames.LogicalNames.contains).foreach { n =>
            problem(
              s"$VectorIndexesPath.$n",
              s"unknown vector index '$n'; the indexes are exactly " +
                VectorIndexNames.LogicalNames.mkString(", ")
            )
          }
        } else if (config.hasPath(VectorIndexesPath))
          problem(VectorIndexesPath, "must be an object keyed by logical index name")
      } catch {
        case e: ConfigException => problem(VectorIndexesPath, e.getMessage)
      }
      val values = VectorIndexKeys.map(k => k -> raw(k))
      if (values.forall(_._2.isDefined)) {
        values.groupBy(_._2.get).toVector.sortBy(_._1).foreach { case (physical, ks) =>
          if (ks.size > 1)
            ks.drop(1).foreach { case (k, _) =>
              fail(
                k,
                s"physical index name '$physical' is already used by " +
                  ks.head._1.path.stripPrefix(VectorIndexesPath + ".")
              )
            }
        }
      }
      val v = values.map(_._2.getOrElse(""))
      VectorIndexNames(v(0), v(1), v(2), v(3), v(4))
    }

    def positiveInt(key: ConfigKey): Int =
      raw(key)
        .flatMap { v =>
          try {
            val n = v.toInt
            if (n >= 1) Some(n) else { fail(key, s"must be >= 1, got $n"); None }
          } catch {
            case _: NumberFormatException => fail(key, s"not an integer: $v"); None
          }
        }
        .getOrElse(0)

    def long(key: ConfigKey): Long =
      raw(key)
        .flatMap { v =>
          try Some(v.toLong)
          catch { case _: NumberFormatException => fail(key, s"not an integer: $v"); None }
        }
        .getOrElse(0L)

    def unitInterval(key: ConfigKey): Option[Double] =
      raw(key).flatMap { v =>
        try {
          val d = v.toDouble
          if (d.isNaN || d < 0.0 || d > 1.0) { fail(key, s"must be in [0, 1], got $v"); None }
          else Some(d)
        } catch {
          case _: NumberFormatException => fail(key, s"not a number: $v"); None
        }
      }

    /** A HOCON list of `YYYY-YYYY` strings, or one comma-separated string (environment form). */
    def windows(key: ConfigKey): Vector[TimeWindow] = {
      val texts: Option[Vector[String]] =
        try {
          if (!config.hasPath(key.path)) { fail(key, "missing"); None }
          else if (config.getValue(key.path).valueType() == ConfigValueType.LIST) {
            val list = config.getStringList(key.path)
            Some((0 until list.size()).map(i => list.get(i)).toVector)
          } else raw(key).map(_.split(",").toVector)
        } catch {
          case e: ConfigException => fail(key, e.getMessage); None
        }
      texts match {
        case None => Vector.empty
        case Some(ts) if ts.isEmpty || ts.forall(_.trim.isEmpty) =>
          fail(key, "at least one window is required"); Vector.empty
        case Some(ts) =>
          val parsed = ts.map(t => TimeWindow.parse(t))
          parsed.collect { case Left(reason) => reason }.foreach(reason => fail(key, reason))
          parsed.collect { case Right(w) => w }
      }
    }
  }
}
