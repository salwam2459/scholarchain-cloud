package scholarchain.services.api.http

import scala.util.control.NonFatal

import org.slf4j.LoggerFactory

import scholarchain.services.api.{ApiError, ErrorCode}

/**
 * One route: a method, a path template whose `{name}` segments bind path parameters, whether the
 * API key is required, and a thin handler (HTTP parsing and rendering only; it delegates to a
 * service).
 */
final case class Route(
    method: String,
    template: String,
    authenticated: Boolean,
    handler: (ApiRequest, RequestContext, Map[String, String]) => Either[ApiError, ApiResponse]
) {
  private val parts = Route.segments(template)

  def bind(path: String): Option[Map[String, String]] = {
    val segs = Route.segments(path)
    if (segs.size != parts.size) None
    else {
      val pairs = parts.zip(segs)
      if (pairs.forall { case (p, s) => Route.isParam(p) || p == s })
        Some(pairs.collect { case (p, s) if Route.isParam(p) => p.drop(1).dropRight(1) -> s }.toMap)
      else None
    }
  }
}

object Route {
  def segments(path: String): Vector[String] =
    if (!path.startsWith("/")) Vector("\u0000") else path.drop(1).split("/", -1).toVector
  def isParam(seg: String): Boolean = seg.length > 2 && seg.startsWith("{") && seg.endsWith("}")
}

/**
 * The dispatcher every request passes through, in this order:
 *
 *   1. request and trace IDs ([[RequestIds]]);
 *   1. route lookup by path; a path with no route is 404 NOT_FOUND, a path whose routes have other
 *      methods is 405 METHOD_NOT_ALLOWED (authentication is checked first for any `/v1` path, so
 *      route existence does not leak to unauthenticated callers);
 *   1. API-key authentication for authenticated routes ([[ApiKeyAuth]]);
 *   1. the body bound (`server.max-request-bytes`): a longer body is 413 PAYLOAD_TOO_LARGE;
 *   1. the route handler. A handler exception is 500 INTERNAL; its class name is logged with the
 *      trace ID, never its message.
 *
 * Every response gets `X-Request-Id`, `X-Trace-Id`, `Cache-Control: no-store`, and
 * `X-Content-Type-Options: nosniff`. One access-log line per request names method, route template,
 * status, latency, and the two IDs; headers, bodies, and keys are never logged.
 */
final class Router(
    routes: Vector[Route],
    auth: ApiKeyAuth,
    maxRequestIdChars: Int,
    maxRequestBytes: Int,
    ids: IdGenerator,
    nanoTime: () => Long,
    observe: (String, String, Int, Long) => Unit = (_, _, _, _) => ()
) {
  private val log = LoggerFactory.getLogger(classOf[Router])
  private val versionPrefix = scholarchain.services.api.Paths.Version + "/"

  def handle(req: ApiRequest): ApiResponse = {
    val t0 = nanoTime()
    val ctx = RequestIds.context(req, maxRequestIdChars, ids)
    val candidates = routes.flatMap(r => r.bind(req.path).map(r -> _))
    val matched = candidates.find(_._1.method == req.method)
    val needsAuth =
      matched.fold(req.path.startsWith(versionPrefix) || req.path == versionPrefix.dropRight(1))(
        _._1.authenticated
      )
    val response =
      try {
        val authorized = if (needsAuth) auth.check(req) else Right(())
        authorized.flatMap { _ =>
          if (req.bodyOverLimit || req.body.length > maxRequestBytes)
            Left(
              ApiError(
                ErrorCode.PayloadTooLarge,
                s"the request body is larger than $maxRequestBytes bytes"
              )
            )
          else
            (matched, candidates) match {
              case (Some((route, params)), _) => route.handler(req, ctx, params)
              case (None, Vector()) =>
                Left(ApiError(ErrorCode.NotFound, "no route has this path"))
              case (None, cs) =>
                val allow = cs.map(_._1.method).distinct
                Left(
                  ApiError(
                    ErrorCode.MethodNotAllowed,
                    s"this path allows ${allow.mkString(", ")}",
                    allow = allow
                  )
                )
            }
        } match {
          case Right(r) => r
          case Left(e) =>
            val r = ApiResponse.error(e, ctx)
            if (e.code == ErrorCode.Unauthorized) r.withHeader("WWW-Authenticate", auth.challenge)
            else r
        }
      } catch {
        case NonFatal(e) =>
          log.error(
            s"handler failure ${e.getClass.getName} traceId=${ctx.traceId} requestId=${ctx.requestId}"
          )
          ApiResponse.error(ApiError(ErrorCode.Internal, "an internal error occurred"), ctx)
      }
    val out = response
      .withHeader(RequestIds.RequestIdHeader, ctx.requestId)
      .withHeader(RequestIds.TraceIdHeader, ctx.traceId)
      .withHeader("Cache-Control", "no-store")
      .withHeader("X-Content-Type-Options", "nosniff")
    val millis = (nanoTime() - t0) / 1000000L
    val template = matched.map(_._1.template).getOrElse("<unmatched>")
    val line =
      s"${req.method} $template status=${out.status} millis=$millis requestId=${ctx.requestId} traceId=${ctx.traceId}"
    if (out.status >= 500) log.warn(line) else log.info(line)
    observe(req.method, template, out.status, millis)
    out
  }
}
