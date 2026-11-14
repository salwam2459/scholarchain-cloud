package scholarchain.services.api

import java.time.Clock

import org.slf4j.LoggerFactory

import scholarchain.services.api.evidence.EvidenceService
import scholarchain.services.api.explain.ExplainService
import scholarchain.services.api.graph.GraphService
import scholarchain.services.api.http.*
import scholarchain.services.api.jobs.*
import scholarchain.services.api.ops.{ApiMetrics, MeteredGuard, ReadinessChecks, ReadinessService}
import scholarchain.services.api.query.{QueryService, QueryWorkflow}
import scholarchain.services.api.resilience.{ResilienceSettings, ResilientGuard}
import scholarchain.services.api.routes.{
  EvidenceRoutes,
  ExplainRoutes,
  GraphRoutes,
  JobRoutes,
  OpsRoutes,
  QueryRoutes
}
import scholarchain.storage.jobs.{DynamoDbJobRegistry, InMemoryJobRegistry}
import scholarchain.storage.ports.{
  EvidenceLookupPort,
  GraphExplorationPort,
  JobRegistry,
  QueryAuditLookupPort
}

/**
 * The ports the API runs on: the rag workflow, storage's read ports, and storage's job registry.
 *
 * `registry` is where Idempotency-Key bindings and job records live. A deployment with more than
 * one task must pass the shared durable registry ([[ApiApplication.durableRegistry]], DynamoDB), so
 * that a retried request replays on any task and every task answers `GET /v1/jobs/{id}`. The
 * required setting `scholarchain.api.jobs.registry-mode` must agree (fail closed, no default):
 * `durable` requires Some registry; `in-process-local` requires None and runs the API on storage's
 * in-process registry over the same settings (`InMemoryJobRegistry`): one process only, for local
 * runs and tests. Any other combination refuses the start. The application closes the registry when
 * it is closed.
 */
final case class ApiPorts(
    workflow: QueryWorkflow,
    answers: StoredAnswers,
    bundles: StoredBundles,
    evidence: EvidenceLookupPort,
    graph: GraphExplorationPort,
    audits: QueryAuditLookupPort,
    registry: Option[JobRegistry] = None
)

/**
 * The runtime composition of the HTTP API: settings, ports, services, and the route table. Ports
 * are injected, so the same composition runs against AWS adapters in a deployment and against fakes
 * in tests. Build it with [[ApiApplication.build]], which refuses graph settings that do not fit
 * the graph port.
 *
 * Dependency graph (services depends on core, rag, and storage only):
 * {{{
 *   routes (HTTP only) -> QueryService, JobService, EvidenceService, GraphService, ExplainService
 *   QueryService -> QueryRequestParser, RegistryJobs, JobRunner
 *   RegistryJobs -> storage JobRegistry (DynamoDB, shared by tasks)  guard: job-registry
 *   JobRunner -> RegistryJobs (state transitions, compare-and-set)
 *   JobRunner -> QueryWorkflow (rag CollaborationAnswerPipeline)      guard: graph-rag-workflow
 *   JobService -> RegistryJobs; StoredAnswers (EvidenceBundleTable)  guard: evidence-bundle-store
 *   EvidenceService -> storage EvidenceLookupPort                     guard: evidence-lookup
 *   GraphService -> storage GraphExplorationPort                      guard: graph-exploration
 *   ExplainService -> storage QueryAuditLookupPort                    guard: query-audit-lookup
 *                  -> StoredBundles (storage EvidenceBundleTable)     guard: evidence-bundle-store
 *   ReadinessService -> the probes of every port above (direct), DownstreamGuard.openCircuits,
 *                       JobRunner saturation
 * }}}
 *
 * Route table:
 * {{{
 *   POST /v1/query                            auth  QueryRoutes     -> QueryService.submit
 *   GET  /v1/jobs/{jobId}                     auth  JobRoutes       -> JobService.status
 *   GET  /v1/jobs/{jobId}/result              auth  JobRoutes       -> JobService.result
 *   GET  /v1/evidence/{evidenceId}            auth  EvidenceRoutes  -> EvidenceService.evidence
 *   GET  /v1/graph/nodes/{nodeId}             auth  GraphRoutes     -> GraphService.node
 *   GET  /v1/graph/nodes/{nodeId}/neighbors   auth  GraphRoutes     -> GraphService.neighbors
 *   GET  /v1/explain/{queryId}               auth  ExplainRoutes   -> ExplainService.explain
 *   GET  /healthz                             none  OpsRoutes       -> liveness (no downstream call)
 *   GET  /readyz                              none  OpsRoutes       -> ReadinessService (probes, circuits, executor)
 *   GET  /metrics                    config-dependent OpsRoutes       -> ApiMetrics (only when metrics.enabled)
 * }}}
 */
final class ApiApplication private (
    val settings: ApiSettings,
    apiKey: ApiKey,
    ports: ApiPorts,
    val baseGuard: DownstreamGuard,
    ids: IdGenerator,
    clock: Clock,
    nanoTime: () => Long,
    registry: JobRegistry
) extends AutoCloseable {
  private val businessTemplates = Vector(
    Paths.Query,
    Paths.Job,
    Paths.JobResult,
    Paths.Evidence,
    Paths.GraphNode,
    Paths.Neighbors,
    Paths.Explain,
    "/healthz",
    "/readyz",
    "/metrics"
  )

  /** Counters for `/metrics`; kept (and fed) only when metrics are enabled. */
  val metrics: Option[ApiMetrics] =
    if (settings.metrics.enabled) Some(new ApiMetrics(businessTemplates)) else None

  /** Every service calls downstream through this guard (metered when metrics are enabled). */
  val guard: DownstreamGuard = metrics.fold(baseGuard)(m => new MeteredGuard(baseGuard, m))

  /** Idempotency-Key bindings and job records, shared by every task through the registry. */
  val jobs = new RegistryJobs(registry, guard, clock, settings.query.capacityRetryAfterSeconds)
  val runner = new JobRunner(settings.jobs, jobs, ports.workflow, guard, clock)
  val queryService = new QueryService(settings, jobs, runner, ids, clock, guard)
  val jobService = new JobService(jobs, ports.answers, guard, settings.ids.maxJobIdChars)
  val evidenceService = new EvidenceService(ports.evidence, guard, settings.evidence)
  val graphService = new GraphService(ports.graph, guard, settings.graph)
  val explainService =
    new ExplainService(ports.audits, ports.bundles, guard, settings.ids.maxJobIdChars)

  val readinessService = new ReadinessService(
    ReadinessChecks.standard(
      ports.workflow,
      ports.answers,
      ports.evidence,
      ports.graph,
      ports.audits,
      registry,
      clock
    ),
    guard,
    runner,
    settings.ops.readinessTimeoutMillis,
    settings.jobs.registryMode.wire
  )

  val routes: Vector[Route] =
    new QueryRoutes(queryService).routes ++ new JobRoutes(jobService).routes ++
      new EvidenceRoutes(evidenceService).routes ++ new GraphRoutes(graphService).routes ++
      new ExplainRoutes(explainService).routes ++
      new OpsRoutes(
        readinessService,
        metrics.map(_ -> settings.metrics.requireApiKey),
        runner
      ).routes

  val router = new Router(
    routes,
    new ApiKeyAuth(settings.auth.header, apiKey),
    settings.ids.maxRequestIdChars,
    settings.server.maxRequestBytes,
    ids,
    nanoTime,
    (method, template, status, millis) =>
      metrics.foreach(_.request(method, template, status, millis))
  )

  def handle(req: ApiRequest): ApiResponse = router.handle(req)

  /** Serves the routes on the JDK HTTP server at the configured host and port. */
  def serve(): JdkHttpTransport = JdkHttpTransport.start(settings.server, handle)

  /** Stops the executor, the probes, the guard's pools, and the job registry's call pool. */
  def close(): Unit = {
    runner.close()
    readinessService.close()
    baseGuard match {
      case c: AutoCloseable => c.close()
      case _                => ()
    }
    registry match {
      case c: AutoCloseable => c.close()
      case _                => ()
    }
  }
}

object ApiApplication {

  /**
   * The application, or every reason it cannot start: the graph allowlist and maxima must fit the
   * graph port's supported edge types and limits ([[GraphApiSettings.problems]]), and every
   * dependency must have a resilience policy. The guard is the production [[ResilientGuard]] over
   * `settings.resilience` unless one is given (tests of components that do not exercise
   * resilience). The job registry follows `settings.jobs.registryMode` (see [[registryProblems]]):
   * `durable` runs on `ports.registry`, which must be given; `in-process-local` runs on storage's
   * in-process registry over `settings.registry` (one process only; see [[ApiPorts]]) and refuses a
   * given registry.
   */
  def build(
      settings: ApiSettings,
      apiKey: ApiKey,
      ports: ApiPorts,
      ids: IdGenerator,
      clock: Clock,
      nanoTime: () => Long,
      guard: Option[DownstreamGuard] = None
  ): Either[Vector[String], ApiApplication] = {
    val missing = ResilienceSettings.Dependencies.map(_._1).filterNot(settings.resilience.contains)
    val problems =
      GraphApiSettings.problems(
        settings.graph,
        ports.graph.supportedEdgeTypes,
        ports.graph.limits
      ) ++
        missing.map(d => s"${ResilienceSettings.Root}.$d: no resilience policy") ++
        registryProblems(settings.jobs.registryMode, ports.registry.isDefined)
    if (problems.nonEmpty) Left(problems)
    else {
      val g = guard.getOrElse(new ResilientGuard(settings.resilience, nanoTime))
      val registry = ports.registry.getOrElse {
        LoggerFactory
          .getLogger(classOf[ApiApplication])
          .warn(
            s"job registry: in-process (${JobRegistryMode.Key} = ${JobRegistryMode.InProcessLocal.wire}; one task only, not shared between service tasks)"
          )
        InMemoryJobRegistry(settings.registry)
      }
      Right(new ApiApplication(settings, apiKey, ports, g, ids, clock, nanoTime, registry))
    }
  }

  /**
   * Why the configured registry mode cannot run with (or without) a given registry, failing closed:
   * `durable` without a registry would silently lose Idempotency-Key replay and job reads across
   * tasks, and `in-process-local` with a registry would report a mode it does not run.
   */
  def registryProblems(mode: JobRegistryMode, registryGiven: Boolean): Vector[String] =
    (mode, registryGiven) match {
      case (JobRegistryMode.Durable, false) =>
        Vector(
          s"${JobRegistryMode.Key}: ${JobRegistryMode.Durable.wire} requires the shared durable job registry (ApiPorts.registry, see ApiApplication.durableRegistry); set ${JobRegistryMode.InProcessLocal.wire} only for a single local process"
        )
      case (JobRegistryMode.InProcessLocal, true) =>
        Vector(
          s"${JobRegistryMode.Key}: ${JobRegistryMode.InProcessLocal.wire} runs storage's in-process registry, but a job registry was passed (ApiPorts.registry); set ${JobRegistryMode.Durable.wire}"
        )
      case _ => Vector.empty
    }

  /**
   * The shared durable job registry of a deployment: storage's DynamoDB adapter over
   * `settings.registry`, writing the table `tablePrefix` + `job-registry.table` (`tablePrefix` is
   * core's `storage.dynamodb-table-prefix`) in `region`, with credentials from the SDK default
   * chain (the ECS task role). Pass it as `ApiPorts.registry`; the application closes it.
   */
  def durableRegistry(settings: ApiSettings, tablePrefix: String, region: String): JobRegistry =
    DynamoDbJobRegistry(settings.registry.resolve(tablePrefix), region)
}
