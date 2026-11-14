package scholarchain.services.api.routes

import upickle.default.{write, Writer}

import scholarchain.services.api.*
import scholarchain.services.api.http.{ApiRequest, ApiResponse, Route}
import scholarchain.services.api.evidence.EvidenceService
import scholarchain.services.api.graph.GraphService
import scholarchain.services.api.jobs.JobService
import scholarchain.services.api.query.{QueryService, Submission}

/** Rendering helpers shared by the thin routes. */
object Render {
  def ok[A: Writer](status: Int, a: A, headers: (String, String)*): ApiResponse =
    ApiResponse.json(status, write(a), headers*)

  /** `application/json`, with or without parameters, case-insensitive. */
  def isJson(req: ApiRequest): Boolean =
    req.header("content-type") match {
      case Vector(v) => v.split(";", 2)(0).trim.equalsIgnoreCase("application/json")
      case _         => false
    }

  val ReplayedHeader = "Idempotent-Replayed"
}

/**
 * `POST /v1/query`. HTTP only: the media type, the Idempotency-Key header, and rendering. SYNC
 * answers are 200 with `query-response-v1`; ASYNC submissions are 202 with `job-reference-v1` and a
 * `Location` header naming the job. A replayed Idempotency-Key response has `Idempotent-Replayed:
 * true` and the original's status and body shape.
 */
final class QueryRoutes(service: QueryService) {
  val routes: Vector[Route] = Vector(
    Route(
      "POST",
      Paths.Query,
      authenticated = true,
      (req, _, _) =>
        if (!Render.isJson(req))
          Left(ApiError(ErrorCode.UnsupportedMediaType, "the request must be application/json"))
        else
          service
            .idempotencyKey(req.header("Idempotency-Key"))
            .flatMap(key => service.submit(req.body, key))
            .map {
              case Submission.Answered(r, replayed) =>
                val resp = Render.ok(200, r)
                if (replayed) resp.withHeader(Render.ReplayedHeader, "true") else resp
              case Submission.Accepted(ref, replayed) =>
                val resp = Render.ok(202, ref, "Location" -> ref.links.self)
                if (replayed) resp.withHeader(Render.ReplayedHeader, "true") else resp
            }
    )
  )
}

/** `GET /v1/evidence/{evidenceId}`. HTTP only. */
final class EvidenceRoutes(service: EvidenceService) {
  val routes: Vector[Route] = Vector(
    Route(
      "GET",
      Paths.Evidence,
      authenticated = true,
      (req, _, p) =>
        if (req.query.nonEmpty)
          Left(
            ApiError(
              ErrorCode.InvalidRequest,
              "this route takes no query parameters",
              Vector(FieldIssue("query", "not allowed"))
            )
          )
        else service.evidence(p("evidenceId")).map(Render.ok(200, _))
    )
  )
}

/** `GET /v1/graph/nodes/{nodeId}` and `GET /v1/graph/nodes/{nodeId}/neighbors`. HTTP only. */
final class GraphRoutes(service: GraphService) {
  val routes: Vector[Route] = Vector(
    Route(
      "GET",
      Paths.GraphNode,
      authenticated = true,
      (req, _, p) => service.node(p("nodeId"), req.query).map(Render.ok(200, _))
    ),
    Route(
      "GET",
      Paths.Neighbors,
      authenticated = true,
      (req, _, p) => service.neighbors(p("nodeId"), req.query).map(Render.ok(200, _))
    )
  )
}

/** `GET /v1/jobs/{jobId}` and `GET /v1/jobs/{jobId}/result`. HTTP only. */
final class JobRoutes(service: JobService) {
  val routes: Vector[Route] = Vector(
    Route(
      "GET",
      Paths.Job,
      authenticated = true,
      (_, _, p) => service.status(p("jobId")).map(Render.ok(200, _))
    ),
    Route(
      "GET",
      Paths.JobResult,
      authenticated = true,
      (_, _, p) => service.result(p("jobId")).map(Render.ok(200, _))
    )
  )
}

/**
 * Operations routes, outside the `/v1` business versioning:
 *
 *   - `GET /healthz`: liveness, no auth, no downstream call; always 200 `health-v1` while the
 *     process can answer.
 *   - `GET /readyz`: readiness, no auth; 200 READY or 503 NOT_READY with `readiness-v2` (probe
 *     names, closed reason codes, executor counts, registry mode; v1 is retired and never emitted).
 *   - `GET /metrics`: only when `metrics.enabled` (otherwise not routed, so 404 exactly like an
 *     unknown path); API key per `metrics.require-api-key`; Prometheus text.
 *
 * None of the bodies holds configuration values, keys, versions of secrets, or credentials.
 */
final class OpsRoutes(
    readiness: scholarchain.services.api.ops.ReadinessService,
    metrics: Option[(scholarchain.services.api.ops.ApiMetrics, Boolean)],
    runner: scholarchain.services.api.jobs.JobRunner
) {
  import scholarchain.services.api.ops.*

  val routes: Vector[Route] = Vector(
    Route(
      "GET",
      "/healthz",
      authenticated = false,
      (_, _, _) => Right(Render.ok(200, HealthView(ReadinessService.HealthSchema, "UP")))
    ),
    Route(
      "GET",
      "/readyz",
      authenticated = false,
      (_, _, _) => {
        val v = readiness.readiness()
        Right(Render.ok(if (v.status == "READY") 200 else 503, v))
      }
    )
  ) ++ metrics.toVector.map { case (m, requireKey) =>
    Route(
      "GET",
      "/metrics",
      authenticated = requireKey,
      (_, _, _) =>
        Right(ApiResponse(200, Vector("Content-Type" -> ApiMetrics.ContentType), m.render(runner)))
    )
  }
}

/** `GET /v1/explain/{queryId}`. HTTP only. */
final class ExplainRoutes(service: scholarchain.services.api.explain.ExplainService) {
  val routes: Vector[Route] = Vector(
    Route(
      "GET",
      Paths.Explain,
      authenticated = true,
      (req, _, p) =>
        if (req.query.nonEmpty)
          Left(
            ApiError(
              ErrorCode.InvalidRequest,
              "this route takes no query parameters",
              Vector(FieldIssue("query", "not allowed"))
            )
          )
        else service.explain(p("queryId")).map(Render.ok(200, _))
    )
  )
}
