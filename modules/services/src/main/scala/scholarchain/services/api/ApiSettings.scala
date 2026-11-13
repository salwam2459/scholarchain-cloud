package scholarchain.services.api

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config

import scholarchain.core.{EdgeType, TimeWindow}
import scholarchain.core.config.ConfigLoader
import scholarchain.storage.ports.GraphExplorationLimits

/** Listener settings of the HTTP transport. */
final case class ServerSettings(
    host: String,
    port: Int,
    backlog: Int,
    handlerThreads: Int,
    handlerQueueCapacity: Int,
    maxRequestBytes: Int
)

/**
 * API-key authentication settings. `header` is the request header that carries the key. The key
 * itself is never in the configuration file: `keyEnvVar` names the environment variable that the
 * deployment fills from AWS Secrets Manager (the ECS task definition references the secret by ARN
 * and injects its value), so the file holds only a variable name.
 */
final case class AuthSettings(header: String, keyEnvVar: String, minKeyChars: Int)

/** Bounds of caller-supplied identifiers. */
final case class IdSettings(
    maxRequestIdChars: Int,
    maxIdempotencyKeyChars: Int,
    maxSessionIdChars: Int,
    maxJobIdChars: Int
)

/**
 * Query admission settings.
 *
 * @param defaultMode
 *   the mode of a request that names none
 * @param syncTimeoutMillis
 *   the deadline of a synchronous query (the HTTP call waits at most this long)
 * @param asyncTimeoutMillis
 *   the deadline of an asynchronous query job
 * @param capacityRetryAfterSeconds
 *   the Retry-After of a 429 CAPACITY_EXCEEDED (executor or registry full), 1 to 3600
 */
final case class QuerySettings(
    maxQuestionChars: Int,
    defaultMode: QueryMode,
    syncTimeoutMillis: Long,
    asyncTimeoutMillis: Long,
    capacityRetryAfterSeconds: Long
) {
  def timeoutFor(mode: QueryMode): Long = mode match {
    case QueryMode.Sync  => syncTimeoutMillis
    case QueryMode.Async => asyncTimeoutMillis
  }
}

/**
 * The bounded job executor and the job registry.
 *
 * @param workerThreads
 *   Graph-RAG workflow runs executing at once
 * @param queueCapacity
 *   accepted runs waiting for a worker; a full queue refuses new queries (429)
 * @param maxRetained
 *   the most job records held; at least `workerThreads + queueCapacity`, so active jobs always fit
 * @param retentionSeconds
 *   how long a finished job stays readable
 */
final case class JobSettings(
    workerThreads: Int,
    queueCapacity: Int,
    maxRetained: Int,
    retentionSeconds: Long
)

/** The Idempotency-Key registry: at most `maxRecords`, each kept `retentionSeconds`. */
final case class IdempotencySettings(maxRecords: Int, retentionSeconds: Long)

/**
 * The expected API key, held only as its SHA-256 digest. `toString` never shows it, and nothing in
 * the services module logs or returns it.
 */
final class ApiKey private (private[api] val digest: Array[Byte]) {
  override def toString: String = "ApiKey(<redacted>)"
}

object ApiKey {
  def sha256(s: String): Array[Byte] =
    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))

  def of(value: String): ApiKey = new ApiKey(sha256(value))
}

/**
 * Graph exploration bounds of the API (`scholarchain.api.graph`). Each maximum is enforced by the
 * API itself (a request above it is 422, never clamped) and must not exceed the graph port's own
 * bound ([[GraphApiSettings.problems]], checked when the application is built).
 *
 * @param edgeTypes
 *   the edge-type allowlist (core EdgeType tokens); a request that names none uses all of them
 * @param defaultWindow
 *   the window of a request that names none (canonical `YYYY-YYYY`)
 * @param maxTimeoutMillis
 *   the largest per-request deadline, also the deadline of a request that names none
 * @param maxCursorChars
 *   the longest cursor accepted (longer is 400 INVALID_CURSOR before any decoding)
 */
final case class GraphApiSettings(
    edgeTypes: Vector[EdgeType],
    defaultWindow: String,
    defaultDepth: Int,
    maxDepth: Int,
    defaultLimit: Int,
    maxLimit: Int,
    maxTimeoutMillis: Long,
    maxCursorChars: Int
)

object GraphApiSettings {

  /** Bytes the services cursor adds around storage's cursor before base64url (JSON keys, hash). */
  val CursorOverheadBytes = 128

  /**
   * Why these settings cannot run on a port with `supported` edge types and `limits` (empty when
   * they fit): every allowlisted edge type is supported, and depth, page size, deadline, and cursor
   * length fit the port's bounds.
   */
  def problems(
      g: GraphApiSettings,
      supported: Vector[EdgeType],
      limits: GraphExplorationLimits
  ): Vector[String] = {
    val r = ApiSettings.Root + ".graph"
    val wrapped = 4L * ((limits.maxCursorBytes.toLong + CursorOverheadBytes + 2) / 3)
    g.edgeTypes
      .filterNot(supported.contains)
      .map(t =>
        s"$r.edge-types: ${t.wire} is not supported by the graph port (${supported.map(_.wire).mkString(", ")})"
      ) ++ Vector(
      (g.maxDepth > limits.maxDepth) -> s"$r.max-depth ${g.maxDepth} is above the graph port's max-depth ${limits.maxDepth}",
      (g.maxLimit > limits.maxResultLimit) -> s"$r.max-limit ${g.maxLimit} is above the graph port's max-result-limit ${limits.maxResultLimit}",
      (g.maxTimeoutMillis > limits.timeoutMillis) -> s"$r.max-timeout-millis ${g.maxTimeoutMillis} is above the graph port's timeout-ms ${limits.timeoutMillis}",
      (g.maxCursorChars < wrapped) -> s"$r.max-cursor-chars ${g.maxCursorChars} cannot hold the graph port's longest cursor ($wrapped characters)"
    ).collect { case (true, m) => m }
  }
}

/**
 * Evidence API settings (`scholarchain.api.evidence`).
 *
 * @param maxContentChars
 *   the most characters of an item's text returned as compact supporting content (longer text is
 *   cut and `contentTruncated` is set; the full text stays bound by `textHash`)
 */
final case class EvidenceApiSettings(maxContentChars: Int)

/**
 * Operations endpoints (`scholarchain.api.ops`): `readinessTimeoutMillis` bounds every readiness
 * probe of `/readyz` (a probe that has not answered by then counts as down).
 */
final case class OpsSettings(readinessTimeoutMillis: Long)

/**
 * `/metrics` (`scholarchain.api.metrics`): served only when `enabled` (otherwise the path is an
 * unknown route, 404); `requireApiKey` decides whether it needs the API key.
 */
final case class MetricsSettings(enabled: Boolean, requireApiKey: Boolean)

/** Every setting of the HTTP API (`scholarchain.api`). */
final case class ApiSettings(
    server: ServerSettings,
    auth: AuthSettings,
    ids: IdSettings,
    query: QuerySettings,
    jobs: JobSettings,
    idempotency: IdempotencySettings,
    graph: GraphApiSettings,
    evidence: EvidenceApiSettings,
    ops: OpsSettings,
    metrics: MetricsSettings,
    resilience: Map[String, scholarchain.services.api.resilience.DependencyPolicy]
)

/**
 * Reads the services-owned section `scholarchain.api` of the versioned HOCON file, and the API key
 * from the environment variable it names. Every key is required, `__UNSET__` is refused, and
 * loading fails closed with every problem listed. No problem message contains the key value.
 *
 * {{{
 * scholarchain.api {
 *   settings-version = 1
 *   server { host, port, backlog, handler-threads, handler-queue-capacity, max-request-bytes }
 *   auth { header, key-env-var, min-key-chars }
 *   ids { max-request-id-chars, max-idempotency-key-chars, max-session-id-chars, max-job-id-chars }
 *   query { max-question-chars, default-mode, sync-timeout-millis, async-timeout-millis,
 *           capacity-retry-after-seconds }
 *   jobs { worker-threads, queue-capacity, max-retained, retention-seconds }
 *   idempotency { max-records, retention-seconds }
 *   graph { edge-types = [...], default-window, default-depth, max-depth, default-limit, max-limit,
 *           max-timeout-millis, max-cursor-chars }
 *   evidence { max-content-chars }
 *   ops { readiness-timeout-millis }
 *   metrics { enabled, require-api-key }
 *   resilience { <dependency> { ... } }   # see ResilienceSettings
 * }
 * }}}
 */
object ApiSettings {
  val Root = "scholarchain.api"
  val SupportedVersions: Set[Int] = Set(1)

  /** The shortest key length any deployment may configure as `min-key-chars`. */
  val MinimumKeyChars = 16

  private val HeaderName = "[A-Za-z][A-Za-z0-9-]{0,63}".r
  private val EnvVarName = "[A-Z][A-Z0-9_]{0,127}".r

  def fromConfig(
      c: Config,
      env: Map[String, String]
  ): Either[Vector[String], (ApiSettings, ApiKey)] = {
    val errors = Vector.newBuilder[String]
    def at(k: String) = s"$Root.$k"
    def raw(k: String): Option[String] =
      Try(c.getString(at(k)).trim).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; None
        case Right(v) if v == ConfigLoader.Placeholder =>
          errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"; None
        case Right(v) if v.isEmpty => errors += s"${at(k)}: empty"; None
        case Right(v)              => Some(v)
      }
    def long(k: String, lo: Long, hi: Long): Long =
      raw(k)
        .flatMap(v =>
          v.toLongOption match {
            case None => errors += s"${at(k)}: not an integer: $v"; None
            case Some(n) if n < lo || n > hi =>
              errors += s"${at(k)}: must be in [$lo, $hi], got $n"; None
            case Some(n) => Some(n)
          }
        )
        .getOrElse(lo)
    def int(k: String, lo: Int, hi: Int = Int.MaxValue): Int = long(k, lo.toLong, hi.toLong).toInt

    val version = int("settings-version", 1)
    if (!SupportedVersions.contains(version))
      errors += s"${at("settings-version")}: unsupported version $version"

    val server = ServerSettings(
      host = raw("server.host").getOrElse(""),
      port = int("server.port", 0, 65535),
      backlog = int("server.backlog", 1),
      handlerThreads = int("server.handler-threads", 1),
      handlerQueueCapacity = int("server.handler-queue-capacity", 1),
      maxRequestBytes = int("server.max-request-bytes", 256)
    )

    val header = raw("auth.header").getOrElse("")
    if (header.nonEmpty && !HeaderName.matches(header))
      errors += s"${at("auth.header")}: '$header' is not an HTTP header name"
    val keyEnvVar = raw("auth.key-env-var").getOrElse("")
    if (keyEnvVar.nonEmpty && !EnvVarName.matches(keyEnvVar))
      errors += s"${at("auth.key-env-var")}: '$keyEnvVar' is not an environment variable name"
    val minKeyChars = int("auth.min-key-chars", MinimumKeyChars)
    val key: Option[ApiKey] =
      if (keyEnvVar.isEmpty || !EnvVarName.matches(keyEnvVar)) None
      else
        env.get(keyEnvVar).map(_.trim).filter(_.nonEmpty) match {
          case None =>
            errors += s"$keyEnvVar: required (the API key, injected from AWS Secrets Manager)"
            None
          case Some(v) if v.codePointCount(0, v.length) < minKeyChars =>
            errors += s"$keyEnvVar: the API key is shorter than ${at("auth.min-key-chars")}"
            None
          case Some(v) => Some(ApiKey.of(v))
        }

    val ids = IdSettings(
      maxRequestIdChars = int("ids.max-request-id-chars", 8, 1024),
      maxIdempotencyKeyChars = int("ids.max-idempotency-key-chars", 8, 1024),
      maxSessionIdChars = int("ids.max-session-id-chars", 8, 1024),
      maxJobIdChars = int("ids.max-job-id-chars", 8, 1024)
    )

    val mode = raw("query.default-mode").flatMap { m =>
      val found = QueryMode.fromWire(m)
      if (found.isEmpty)
        errors += s"${at("query.default-mode")}: '$m' is not one of ${QueryMode.values.map(_.wire).mkString(", ")}"
      found
    }
    val query = QuerySettings(
      maxQuestionChars = int("query.max-question-chars", 1),
      defaultMode = mode.getOrElse(QueryMode.Sync),
      syncTimeoutMillis = long("query.sync-timeout-millis", 1L, Long.MaxValue),
      asyncTimeoutMillis = long("query.async-timeout-millis", 1L, Long.MaxValue),
      capacityRetryAfterSeconds = long("query.capacity-retry-after-seconds", 1L, 3600L)
    )

    val jobs = JobSettings(
      workerThreads = int("jobs.worker-threads", 1),
      queueCapacity = int("jobs.queue-capacity", 1),
      maxRetained = int("jobs.max-retained", 1),
      retentionSeconds = long("jobs.retention-seconds", 1L, Long.MaxValue)
    )
    if (jobs.maxRetained.toLong < jobs.workerThreads.toLong + jobs.queueCapacity)
      errors += s"${at("jobs.max-retained")}: ${jobs.maxRetained} is below worker-threads + queue-capacity (${jobs.workerThreads + jobs.queueCapacity})"

    val idempotency = IdempotencySettings(
      maxRecords = int("idempotency.max-records", 1),
      retentionSeconds = long("idempotency.retention-seconds", 1L, Long.MaxValue)
    )
    if (idempotency.retentionSeconds > jobs.retentionSeconds)
      errors += s"${at("idempotency.retention-seconds")}: ${idempotency.retentionSeconds} is above jobs.retention-seconds ${jobs.retentionSeconds} (a replay must find its job)"

    val edgeTypes: Vector[EdgeType] =
      Try(c.getStringList(at("graph.edge-types")).asScala.toVector.map(_.trim)).toEither match {
        case Left(e) => errors += s"${at("graph.edge-types")}: ${e.getMessage}"; Vector.empty
        case Right(vs) =>
          if (vs.isEmpty) errors += s"${at("graph.edge-types")}: empty"
          if (vs.distinct.size != vs.size) errors += s"${at("graph.edge-types")}: repeated entries"
          vs.flatMap { v =>
            val t = EdgeType.fromWire(v)
            if (t.isEmpty) errors += s"${at("graph.edge-types")}: '$v' is not an edge type"
            t
          }.distinct
      }
    val window = raw("graph.default-window").getOrElse("")
    if (
      window.nonEmpty &&
      !TimeWindow
        .parse(window)
        .toOption
        .exists(w => w.isValid && s"${w.startYear}-${w.endYear}" == window)
    ) errors += s"${at("graph.default-window")}: '$window' is not a canonical YYYY-YYYY window"
    val graph = GraphApiSettings(
      edgeTypes = edgeTypes,
      defaultWindow = window,
      defaultDepth = int("graph.default-depth", 1),
      maxDepth = int("graph.max-depth", 1),
      defaultLimit = int("graph.default-limit", 1),
      maxLimit = int("graph.max-limit", 1),
      maxTimeoutMillis = long("graph.max-timeout-millis", 1L, Long.MaxValue),
      maxCursorChars = int("graph.max-cursor-chars", 16)
    )
    if (graph.defaultDepth > graph.maxDepth)
      errors += s"${at("graph.default-depth")}: ${graph.defaultDepth} is above max-depth ${graph.maxDepth}"
    if (graph.defaultLimit > graph.maxLimit)
      errors += s"${at("graph.default-limit")}: ${graph.defaultLimit} is above max-limit ${graph.maxLimit}"

    val evidence = EvidenceApiSettings(int("evidence.max-content-chars", 1))
    def bool(k: String): Boolean =
      raw(k) match {
        case Some("true")  => true
        case Some("false") => false
        case Some(v)       => errors += s"${at(k)}: not a boolean: $v"; false
        case None          => false
      }
    val ops = OpsSettings(long("ops.readiness-timeout-millis", 1L, Long.MaxValue))
    val metrics = MetricsSettings(bool("metrics.enabled"), bool("metrics.require-api-key"))
    val resilience = scholarchain.services.api.resilience.ResilienceSettings.fromConfig(c)
    resilience.left.foreach(errors ++= _)

    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else
      Right(
        (
          ApiSettings(
            server,
            AuthSettings(header, keyEnvVar, minKeyChars),
            ids,
            query,
            jobs,
            idempotency,
            graph,
            evidence,
            ops,
            metrics,
            resilience.getOrElse(Map.empty)
          ),
          key.get
        )
      )
  }
}
