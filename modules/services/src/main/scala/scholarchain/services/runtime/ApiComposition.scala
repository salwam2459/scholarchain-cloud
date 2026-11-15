package scholarchain.services.runtime

import java.time.Clock

import scala.util.control.NonFatal

import com.typesafe.config.Config

import scholarchain.core.TimeWindow
import scholarchain.core.config.{ConfigGroup, ConfigLoader, ModelSettings, RuntimeBounds}
import scholarchain.core.config.StorageSettings
import scholarchain.rag.{EmbeddingSettings, RagSettings}
import scholarchain.rag.agents.AgentSettings
import scholarchain.rag.answer.{AnswerSynthesisAgent, ClaimVerificationAgent, FakeAnswerModel}
import scholarchain.rag.audit.AuditStage
import scholarchain.rag.context.ObjectStoreTextReader
import scholarchain.rag.embedding.{EmbeddingProvider, LocalHashingEmbedder}
import scholarchain.rag.evidence.EvidenceBuilderAgent
import scholarchain.rag.graph.{CollaborationMetricsAgent, CommunityAnalystAgent, PathFinderAgent}
import scholarchain.rag.pipeline.CollaborationAnswerPipeline
import scholarchain.rag.planner.{FakePlannerModel, QueryPlannerAgent}
import scholarchain.rag.resolver.ResearcherResolverAgent
import scholarchain.rag.retrieval.SemanticRetriever
import scholarchain.rag.semantic.SemanticContextAgent
import scholarchain.services.api.{ApiApplication, ApiKey, ApiPorts, ApiSettings, JobRegistryMode}
import scholarchain.services.api.http.IdGenerator
import scholarchain.services.api.jobs.EvidenceBundleAnswers
import scholarchain.services.api.query.PipelineQueryWorkflow
import scholarchain.storage.bedrock.{TitanEmbeddingAdapter, TitanModelBinding}
import scholarchain.storage.config._
import scholarchain.storage.dynamodb.DynamoDbItemStore
import scholarchain.storage.graph.{AllowlistedGraphReader, ReadTemplates}
import scholarchain.storage.items._
import scholarchain.storage.jobs.DynamoDbJobRegistry
import scholarchain.storage.neptune.{NeptuneData, NeptuneOpenCypherExecutor}
import scholarchain.storage.ports._
import scholarchain.storage.retry.Retrier
import scholarchain.storage.s3.S3ObjectStore
import scholarchain.storage.s3vectors.{S3Vectors, S3VectorsSearch}
import scholarchain.storage.serving.{CollaborationReads, NeptuneGraphExploration}
import scholarchain.storage.vectors.BoundedVectorQuery

/**
 * The only place the API server obtains networked ports. Every method is called only after every
 * offline configuration check has passed. Tests pass in-memory fakes; production passes
 * [[SdkApiBackends]].
 */
trait ApiBackends {

  /** DynamoDB, with the SDK API-call timeout `apiCallTimeoutMillis`. */
  def items(region: String, apiCallTimeoutMillis: Long): ItemStore

  /** Neptune openCypher (IAM-signed), with the SDK API-call timeout `apiCallTimeoutMillis`. */
  def graph(endpoint: String, region: String, apiCallTimeoutMillis: Long): OpenCypherExecutor

  /** S3 (retrieved text objects). */
  def objects(region: String): ObjectStore

  /** S3 Vectors similarity search over `vectorBucket`. */
  def vectorSearch(region: String, vectorBucket: String): VectorSearchExecutor

  /** The Titan query-embedding port. */
  def titan(
      binding: TitanModelBinding,
      limits: BedrockLimits
  ): Either[Vector[String], EmbeddingPort]

  /** The shared durable job registry (`settings.table` already prefixed). */
  def jobRegistry(settings: JobRegistrySettings, region: String): JobRegistry
}

/**
 * storage's AWS SDK adapters. Credentials come from the SDK default provider chain (the ECS task
 * role); this code reads no credential file and logs no credential.
 */
object SdkApiBackends extends ApiBackends {
  def items(region: String, apiCallTimeoutMillis: Long): ItemStore =
    new DynamoDbItemStore(DynamoDbItemStore.client(region, apiCallTimeoutMillis))
  def graph(endpoint: String, region: String, apiCallTimeoutMillis: Long): OpenCypherExecutor =
    new NeptuneOpenCypherExecutor(NeptuneData.client(endpoint, region, apiCallTimeoutMillis))
  def objects(region: String): ObjectStore = new S3ObjectStore(S3ObjectStore.client(region))
  def vectorSearch(region: String, vectorBucket: String): VectorSearchExecutor =
    new S3VectorsSearch(S3Vectors.client(region), vectorBucket)
  def titan(
      binding: TitanModelBinding,
      limits: BedrockLimits
  ): Either[Vector[String], EmbeddingPort] = TitanEmbeddingAdapter.create(binding, limits)
  def jobRegistry(settings: JobRegistrySettings, region: String): JobRegistry =
    DynamoDbJobRegistry(settings, region)
}

/** Every setting the API server needs, loaded and cross-checked offline. */
final case class ApiServerSettings(
    region: String,
    core: StorageSettings,
    models: ModelSettings,
    bounds: RuntimeBounds,
    storage: StorageLoaderSettings,
    tables: DynamoDbTableNames,
    servingTables: ServingTableNames,
    servingRead: ServingReadSettings,
    exploration: GraphExplorationSettings,
    evidenceLookup: EvidenceLookupSettings,
    queryAudit: QueryAuditSettings,
    bedrock: Option[BedrockLimits],
    rag: RagSettings,
    agents: AgentSettings,
    api: ApiSettings,
    apiKey: ApiKey,
    runtime: RuntimeSettings
)

/** A composed application plus the adapters it does not close itself. */
final case class ComposedApi(
    app: ApiApplication,
    settings: ApiServerSettings,
    resources: Vector[AutoCloseable]
) extends AutoCloseable {
  def close(): Unit = {
    app.close()
    resources.foreach(r =>
      try r.close()
      catch { case NonFatal(_) => () }
    )
  }
}

/**
 * The runtime composition of the HTTP API from configuration: core's ConfigLoader (groups storage,
 * models, bounds), then from the deployment file `scholarchain.api` (with `runtime`),
 * `scholarchain.storage-loader` (base, `serving.tables`, `serving.read`, `graph-exploration`,
 * `evidence-lookup`, `query-audit`, `job-registry`, and `bedrock` when the embedding provider is
 * Bedrock), and `scholarchain.rag` (with `agents`). The analysis windows of the agents are the
 * loaded graph windows (`storage-loader.neptune.windows`). Every problem found is listed; nothing
 * networked is built until all of them pass.
 *
 * Ports (storage and rag only; no algorithm here):
 * {{{
 *   ItemStore (DynamoDB) -> QuerySessionTable, EvidenceBundleTable, QueryAuditTable,
 *                           EvidenceLookup, CollaborationReads (DynamoDB half)
 *   OpenCypherExecutor (Neptune) -> AllowlistedGraphReader -> CollaborationReads (Neptune half),
 *                                   NeptuneGraphExploration, ResearcherResolverAgent
 *   EmbeddingPort (Titan, or local-hashing) + BoundedVectorQuery (S3 Vectors) + ObjectStoreTextReader
 *                           -> SemanticContextAgent
 *   LlmPort (deterministic rules)       -> QueryPlannerAgent, AnswerSynthesisAgent
 *   CollaborationAnswerPipeline -> PipelineQueryWorkflow -> ApiApplication
 *   JobRegistry (DynamoDB, when jobs.registry-mode = durable) -> ApiApplication
 * }}}
 */
object ApiComposition {

  def loadSettings(
      env: Map[String, String],
      configFile: Option[String]
  ): Either[Vector[String], ApiServerSettings] =
    DeploymentConfig.path(env, configFile).flatMap { path =>
      val effective = env.updated(ConfigLoader.ConfigFileEnvVar, path)
      ConfigLoader.load(
        effective,
        Set(ConfigGroup.Storage, ConfigGroup.Models, ConfigGroup.Bounds)
      ) match {
        case Left(errors) => Left(errors.map(e => s"${e.key}: ${e.message}"))
        case Right(loaded) =>
          val c = loaded.config
          (c.storage, c.models, c.bounds) match {
            case (Some(s), Some(m), Some(b)) =>
              DeploymentConfig
                .load(path, effective)
                .flatMap(file => fromFile(c.aws.region, s, m, b, file, effective))
            case _ => Left(Vector("core configuration: storage, models, or bounds group missing"))
          }
      }
    }

  def fromFile(
      region: String,
      core: StorageSettings,
      models: ModelSettings,
      bounds: RuntimeBounds,
      file: Config,
      env: Map[String, String]
  ): Either[Vector[String], ApiServerSettings] = {
    val storage = StorageLoaderSettings.fromConfig(file, core.vectorIndexes)
    val servingTables = ServingSettings.tables(file)
    val read = ServingSettings.read(file)
    val exploration = ExplorationSettings.graph(file)
    val evidence = ExplorationSettings.evidence(file)
    val rag = RagSettings.fromConfig(file, models)
    val runtime = RuntimeSettings.fromConfig(file)
    val first = Vector(storage, servingTables, read, exploration, evidence, rag, runtime)
      .flatMap(_.left.toOption)
      .flatten
    if (first.nonEmpty) Left(first.distinct)
    else {
      val s = storage.toOption.get
      val st = servingTables.toOption.get
      val r = rag.toOption.get
      val others = s.dynamodb.tables.all ++ st.all
      val audit = QueryAuditSettings.fromConfig(file, others)
      val api = ApiSettings.fromConfig(file, env, others ++ audit.toOption.map(_.table).toVector)
      val bedrock =
        if (r.embedding.provider == EmbeddingProvider.Bedrock)
          EmbeddingQueueSettings.fromConfig(file, s).map(i => Some(i.bedrock))
        else Right(None)
      val windows = s.neptune.windows.map(TimeWindow.parse)
      val windowProblems = windows.collect { case Left(e) =>
        s"${StorageLoaderSettings.Root}.neptune.windows: $e"
      }
      val agents =
        if (windowProblems.nonEmpty) Left(windowProblems)
        else AgentSettings.fromConfig(file, bounds, windows.collect { case Right(w) => w })
      val second = Vector(audit, api, bedrock, agents).flatMap(_.left.toOption).flatten
      if (second.nonEmpty) Left(second.distinct)
      else {
        val b = bedrock.toOption.get
        val cross = RagSettings.crossCheck(r, s.s3vectors) ++
          b.toVector.flatMap(l => RagSettings.crossCheckEmbedding(r, l))
        if (cross.nonEmpty) Left(cross)
        else {
          val (apiSettings, key) = api.toOption.get
          Right(
            ApiServerSettings(
              region,
              core,
              models,
              bounds,
              s,
              DynamoDbTableNames.resolve(core.dynamoDbTablePrefix, s.dynamodb.tables),
              ServingTableNames.resolve(core.dynamoDbTablePrefix, st),
              read.toOption.get,
              exploration.toOption.get,
              evidence.toOption.get,
              audit.toOption.get.resolve(core.dynamoDbTablePrefix),
              b,
              r,
              agents.toOption.get,
              apiSettings,
              key,
              runtime.toOption.get
            )
          )
        }
      }
    }
  }

  /** The embedding port of rag's settings: Titan through the backends, or local hashing. */
  private def embedder(
      s: ApiServerSettings,
      backends: ApiBackends
  ): Either[Vector[String], EmbeddingPort] = {
    val e: EmbeddingSettings = s.rag.embedding
    e.provider match {
      case EmbeddingProvider.LocalHashing =>
        LocalHashingEmbedder.fromSettings(e).left.map(Vector(_))
      case _ =>
        val binding = TitanModelBinding(
          e.modelId,
          e.dimensions,
          e.normalize,
          e.region,
          e.credentialsProfile,
          e.modelVersion
        )
        s.bedrock match {
          case None    => Left(Vector("scholarchain.storage-loader.bedrock: required for bedrock"))
          case Some(l) => backends.titan(binding, l)
        }
    }
  }

  /** Builds every adapter and the application, or every reason it cannot start. */
  def compose(
      s: ApiServerSettings,
      backends: ApiBackends,
      ids: IdGenerator,
      clock: Clock,
      nanoTime: () => Long
  ): Either[Vector[String], ComposedApi] = {
    val opened = Vector.newBuilder[AutoCloseable]
    def closeOpened(): Unit = opened
      .result()
      .foreach(c =>
        try c.close()
        catch { case NonFatal(_) => () }
      )
    var registryOpened: Option[JobRegistry] = None
    val retrier = Retrier(s.storage.retry)
    val dynamo = s.storage.dynamodb
    val built: Either[Vector[String], ComposedApi] = for {
      templates <- ReadTemplates.fromSettings(s.storage.neptune)
      embedding <- embedder(s, backends)
      planner <- QueryPlannerAgent.load(s.agents.planner, plannerModel(s.runtime))
      synthesis <- AnswerSynthesisAgent.load(s.agents.synthesis, answerModel(s.runtime))
      items = backends.items(s.region, s.servingRead.timeoutMillis)
      reader = new AllowlistedGraphReader(
        backends.graph(s.core.neptuneEndpoint, s.region, s.servingRead.timeoutMillis),
        templates
      )
      collab <- CollaborationReads
        .fromSettings(
          items,
          s.servingTables,
          s.servingRead,
          dynamo.queryPageLimit,
          s.storage.neptune,
          reader,
          retrier
        )
        .left
        .map(Vector(_))
      _ = opened += collab
      exploration <- NeptuneGraphExploration(
        reader,
        s.storage.neptune,
        s.servingRead.runId,
        s.exploration
      ).left.map(Vector(_))
      _ = opened += exploration
      evidence = EvidenceLookup.fromSettings(
        items,
        s.tables.evidenceBundle,
        s.evidenceLookup,
        dynamo.queryPageLimit,
        retrier
      )
      _ = opened += evidence
      writer = new ConditionalItemWriter(items, retrier, dynamo)
      sessions = new QuerySessionTable(items, s.tables.querySession, writer, dynamo, clock)
      bundles = new EvidenceBundleTable(items, s.tables.evidenceBundle, writer, dynamo)
      audits = new QueryAuditTable(
        items,
        s.queryAudit.table,
        retrier,
        QueryAuditTable.limitsOf(dynamo),
        s.bounds,
        clock,
        _ => ()
      )
      semantic = new SemanticContextAgent(
        new SemanticRetriever(
          embedding,
          s.rag.embedding,
          new BoundedVectorQuery(
            backends.vectorSearch(s.region, s.core.vectorBucket),
            s.storage.s3vectors,
            s.core.curatedBucket
          )
        ),
        new ObjectStoreTextReader(backends.objects(s.region)),
        s.rag.context,
        s.agents.semantic
      )
      pipeline = new CollaborationAnswerPipeline(
        planner,
        new ResearcherResolverAgent(reader, s.agents.resolver),
        new CollaborationMetricsAgent(collab, s.agents.graph),
        new PathFinderAgent(collab, s.agents.graph),
        new CommunityAnalystAgent(collab, s.agents.graph),
        semantic,
        new EvidenceBuilderAgent(s.agents.evidence, s.bounds),
        synthesis,
        new ClaimVerificationAgent(s.agents.verification),
        new AuditStage(sessions, bundles, audits, s.agents.audit, s.bounds),
        nanoTime
      )
      answers = new EvidenceBundleAnswers(bundles)
      registry = s.api.jobs.registryMode match {
        case JobRegistryMode.Durable =>
          Some(backends.jobRegistry(s.api.registry.resolve(s.core.dynamoDbTablePrefix), s.region))
        case JobRegistryMode.InProcessLocal => None
      }
      _ = { registryOpened = registry }
      app <- ApiApplication.build(
        s.api,
        s.apiKey,
        ApiPorts(
          new PipelineQueryWorkflow(pipeline),
          answers,
          answers,
          evidence,
          exploration,
          audits,
          registry
        ),
        ids,
        clock,
        nanoTime
      )
    } yield ComposedApi(app, s, opened.result())
    built.left.foreach { _ =>
      closeOpened()
      registryOpened.foreach {
        case c: AutoCloseable =>
          try c.close()
          catch { case NonFatal(_) => () }
        case _ => ()
      }
    }
    built
  }

  private def plannerModel(r: RuntimeSettings) = r.llmProvider match {
    case LlmProvider.DeterministicRules => new FakePlannerModel()
  }

  private def answerModel(r: RuntimeSettings) = r.llmProvider match {
    case LlmProvider.DeterministicRules => new FakeAnswerModel()
  }
}
