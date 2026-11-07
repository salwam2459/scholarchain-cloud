package scholarchain.core.config

import scholarchain.core.TimeWindow

/** AWS location settings. No account ID is configured or needed by core. */
final case class AwsSettings(region: String)

/** Storage locations. Values are resolved per environment; none is hardcoded. */
final case class StorageSettings(
    rawBucket: String,
    sampleBucket: String,
    curatedBucket: String,
    neptuneEndpoint: String,
    dynamoDbTablePrefix: String,
    vectorBucket: String,
    vectorIndex: String
)

/** Bridge-measure parameters for the Spark stage. */
final case class BridgeSettings(measure: String, sampleSize: Int, seed: Long)

/** Graph-build settings: the analysis windows, the coauthor policy version, bridge parameters. */
final case class GraphSettings(
    windows: Vector[TimeWindow],
    coauthorPolicyVersion: String,
    bridge: BridgeSettings
)

/**
 * Entity-resolution policy slots. The values (and their meaning, including whether each bound is
 * inclusive) belong to the entity-resolution policy; core only carries and range-checks them:
 *
 *   - the four scores are in [0, 1] and ordered `rejectThreshold <= llmBandMin <= llmBandMax <=
 *     acceptThreshold` (the LLM adjudication band lies inside the unresolved range);
 *   - `maxAdjudicationsPerRun`, the most unresolved candidates one run may send to LLM
 *     adjudication, is at least 1.
 */
final case class EntityResolutionSettings(
    policyVersion: String,
    acceptThreshold: Double,
    rejectThreshold: Double,
    llmBandMin: Double,
    llmBandMax: Double,
    maxAdjudicationsPerRun: Int
)

/** Model identifiers. */
final case class ModelSettings(llmModelId: String, embeddingModelId: String)

/** Runtime bounds (every one at least 1). */
final case class RuntimeBounds(
    maxPathDepth: Int,
    graphResultLimit: Int,
    vectorResultLimit: Int,
    maxEvidenceItems: Int,
    maxRetries: Int,
    tokenBudget: Int
)

/**
 * The typed configuration produced by [[ConfigLoader]]. The core group (`environment`, `aws`) is
 * always loaded. Every other section is `Some` exactly when its [[ConfigGroup]] was required by the
 * caller (see `groups`), and `None` otherwise; keys of a group that was not required are not read.
 */
final case class ScholarChainConfig(
    configVersion: Int,
    groups: Set[ConfigGroup],
    environment: String,
    aws: AwsSettings,
    storage: Option[StorageSettings],
    graph: Option[GraphSettings],
    entityResolution: Option[EntityResolutionSettings],
    models: Option[ModelSettings],
    bounds: Option[RuntimeBounds]
)

/**
 * A group of configuration keys with one purpose. A job loads only the groups it needs, so for
 * example a Hadoop job (core + storage) never needs an LLM model ID. `Core` is always required.
 */
sealed abstract class ConfigGroup(val name: String)
object ConfigGroup {
  case object Core extends ConfigGroup("core")
  case object Storage extends ConfigGroup("storage")
  case object Graph extends ConfigGroup("graph")
  case object EntityResolution extends ConfigGroup("entity-resolution")
  case object Models extends ConfigGroup("models")
  case object Bounds extends ConfigGroup("bounds")

  val all: Vector[ConfigGroup] = Vector(Core, Storage, Graph, EntityResolution, Models, Bounds)
}

/** Which precedence layer supplied a key. */
sealed abstract class ConfigLayer(val name: String)
object ConfigLayer {
  case object Environment extends ConfigLayer("environment")
  case object File extends ConfigLayer("file")
  case object Default extends ConfigLayer("default")
}

/** One setting: its HOCON path, the environment variable that overrides it, and its group. */
final case class ConfigKey(path: String, envVar: String, group: ConfigGroup)

/**
 * Every configurable setting. Defaults for all of them are placeholders. Each key belongs to
 * exactly one [[ConfigGroup]]: `core` (environment, aws.region), `storage` (storage.*), `graph`
 * (graph.*), `entity-resolution` (entity-resolution.*), `models` (models.*), and `bounds`
 * (bounds.*).
 */
object ConfigKeys {
  import ConfigGroup._

  private def k(group: ConfigGroup, path: String, envVar: String): ConfigKey =
    ConfigKey("scholarchain." + path, envVar, group)

  val Environment: ConfigKey = k(Core, "environment", "SCHOLARCHAIN_ENVIRONMENT")
  val AwsRegion: ConfigKey = k(Core, "aws.region", "SCHOLARCHAIN_AWS_REGION")
  val RawBucket: ConfigKey = k(Storage, "storage.raw-bucket", "SCHOLARCHAIN_RAW_BUCKET")
  val SampleBucket: ConfigKey = k(Storage, "storage.sample-bucket", "SCHOLARCHAIN_SAMPLE_BUCKET")
  val CuratedBucket: ConfigKey = k(Storage, "storage.curated-bucket", "SCHOLARCHAIN_CURATED_BUCKET")
  val NeptuneEndpoint: ConfigKey =
    k(Storage, "storage.neptune-endpoint", "SCHOLARCHAIN_NEPTUNE_ENDPOINT")
  val DynamoDbTablePrefix: ConfigKey =
    k(Storage, "storage.dynamodb-table-prefix", "SCHOLARCHAIN_DYNAMODB_TABLE_PREFIX")
  val VectorBucket: ConfigKey = k(Storage, "storage.vector-bucket", "SCHOLARCHAIN_VECTOR_BUCKET")
  val VectorIndex: ConfigKey = k(Storage, "storage.vector-index", "SCHOLARCHAIN_VECTOR_INDEX")
  val GraphWindows: ConfigKey = k(Graph, "graph.windows", "SCHOLARCHAIN_GRAPH_WINDOWS")
  val CoauthorPolicyVersion: ConfigKey =
    k(Graph, "graph.coauthor-policy-version", "SCHOLARCHAIN_COAUTHOR_POLICY_VERSION")
  val BridgeMeasure: ConfigKey = k(Graph, "graph.bridge.measure", "SCHOLARCHAIN_BRIDGE_MEASURE")
  val BridgeSampleSize: ConfigKey =
    k(Graph, "graph.bridge.sample-size", "SCHOLARCHAIN_BRIDGE_SAMPLE_SIZE")
  val BridgeSeed: ConfigKey = k(Graph, "graph.bridge.seed", "SCHOLARCHAIN_BRIDGE_SEED")
  val ErPolicyVersion: ConfigKey =
    k(EntityResolution, "entity-resolution.policy-version", "SCHOLARCHAIN_ER_POLICY_VERSION")
  val ErAcceptThreshold: ConfigKey =
    k(EntityResolution, "entity-resolution.accept-threshold", "SCHOLARCHAIN_ER_ACCEPT_THRESHOLD")
  val ErRejectThreshold: ConfigKey =
    k(EntityResolution, "entity-resolution.reject-threshold", "SCHOLARCHAIN_ER_REJECT_THRESHOLD")
  val ErLlmBandMin: ConfigKey =
    k(EntityResolution, "entity-resolution.llm-band-min", "SCHOLARCHAIN_ER_LLM_BAND_MIN")
  val ErLlmBandMax: ConfigKey =
    k(EntityResolution, "entity-resolution.llm-band-max", "SCHOLARCHAIN_ER_LLM_BAND_MAX")
  val ErMaxAdjudicationsPerRun: ConfigKey =
    k(
      EntityResolution,
      "entity-resolution.max-adjudications-per-run",
      "SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN"
    )
  val LlmModelId: ConfigKey = k(Models, "models.llm-model-id", "SCHOLARCHAIN_LLM_MODEL_ID")
  val EmbeddingModelId: ConfigKey =
    k(Models, "models.embedding-model-id", "SCHOLARCHAIN_EMBEDDING_MODEL_ID")
  val MaxPathDepth: ConfigKey = k(Bounds, "bounds.max-path-depth", "SCHOLARCHAIN_MAX_PATH_DEPTH")
  val GraphResultLimit: ConfigKey =
    k(Bounds, "bounds.graph-result-limit", "SCHOLARCHAIN_GRAPH_RESULT_LIMIT")
  val VectorResultLimit: ConfigKey =
    k(Bounds, "bounds.vector-result-limit", "SCHOLARCHAIN_VECTOR_RESULT_LIMIT")
  val MaxEvidenceItems: ConfigKey =
    k(Bounds, "bounds.max-evidence-items", "SCHOLARCHAIN_MAX_EVIDENCE_ITEMS")
  val MaxRetries: ConfigKey = k(Bounds, "bounds.max-retries", "SCHOLARCHAIN_MAX_RETRIES")
  val TokenBudget: ConfigKey = k(Bounds, "bounds.token-budget", "SCHOLARCHAIN_TOKEN_BUDGET")

  val all: Vector[ConfigKey] = Vector(
    Environment,
    AwsRegion,
    RawBucket,
    SampleBucket,
    CuratedBucket,
    NeptuneEndpoint,
    DynamoDbTablePrefix,
    VectorBucket,
    VectorIndex,
    GraphWindows,
    CoauthorPolicyVersion,
    BridgeMeasure,
    BridgeSampleSize,
    BridgeSeed,
    ErPolicyVersion,
    ErAcceptThreshold,
    ErRejectThreshold,
    ErLlmBandMin,
    ErLlmBandMax,
    ErMaxAdjudicationsPerRun,
    LlmModelId,
    EmbeddingModelId,
    MaxPathDepth,
    GraphResultLimit,
    VectorResultLimit,
    MaxEvidenceItems,
    MaxRetries,
    TokenBudget
  )

  def inGroup(group: ConfigGroup): Vector[ConfigKey] = all.filter(_.group == group)
}
