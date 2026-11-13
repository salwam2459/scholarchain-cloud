package scholarchain.services.api

import java.time.Clock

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
import scholarchain.storage.ports.{EvidenceLookupPort, GraphExplorationPort, QueryAuditLookupPort}

/** The ports the API runs on: the rag workflow and storage's read ports. */
final case class ApiPorts(
    workflow: QueryWorkflow,
    answers: StoredAnswers,
    bundles: StoredBundles,
    evidence: EvidenceLookupPort,
    graph: GraphExplorationPort,
    audits: QueryAuditLookupPort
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
 *   QueryService -> QueryRequestParser, JobStore, IdempotencyStore, JobRunner
 *   JobRunner -> QueryWorkflow (rag CollaborationAnswerPipeline)      guard: graph-rag-workflow
 *   JobService -> StoredAnswers (storage EvidenceBundleTable)         guard: evidence-bundle-store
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
    nanoTime: () => Long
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

  val jobs = new InMemoryJobStore(settings.jobs.maxRetained, settings.jobs.retentionSeconds)
  val idempotency =
    new InMemoryIdempotencyStore(
      settings.idempotency.maxRecords,
      settings.idempotency.retentionSeconds
    )
  val runner = new JobRunner(settings.jobs, jobs, ports.workflow, guard, clock)
  val queryService = new QueryService(settings, jobs, idempotency, runner, ids, clock, guard)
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
      ports.audits
    ),
    guard,
    runner,
    settings.ops.readinessTimeoutMillis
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

  def close(): Unit = {
    runner.close()
    readinessService.close()
    baseGuard match {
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
   * resilience).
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
        missing.map(d => s"${ResilienceSettings.Root}.$d: no resilience policy")
    if (problems.nonEmpty) Left(problems)
    else {
      val g = guard.getOrElse(new ResilientGuard(settings.resilience, nanoTime))
      Right(new ApiApplication(settings, apiKey, ports, g, ids, clock, nanoTime))
    }
  }
}
