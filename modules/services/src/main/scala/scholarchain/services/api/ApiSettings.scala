package scholarchain.services.api

import java.security.MessageDigest

import scala.jdk.CollectionConverters.*
import scala.util.Try

import com.typesafe.config.Config

import scholarchain.core.{EdgeType, TimeWindow}
import scholarchain.core.config.ConfigLoader
import scholarchain.storage.config.JobRegistrySettings
import scholarchain.storage.ports.GraphExplorationLimits

/**
 * Listener settings of the HTTP transport.
 *
 * @param requestReadTimeoutMillis
 *   the most time a client may take to send one request (request line, headers, and body), counted
 *   from the first byte the server reads; past it the connection is closed
 * @param responseWriteTimeoutMillis
 *   the most time the server spends writing one response to a client that does not read it
 * @param oversizeLingerMillis
 *   after a 413, the most time the server keeps reading and dropping the rest of the body before it
 *   closes the connection, so that a client still sending is not reset before it reads the 413; 0
 *   closes at once; at most the read timeout
 * @param timeoutCheckMillis
 *   how often the transport checks these deadlines (their precision); at most the shorter timeout
 */
final case class ServerSettings(
    host: String,
    port: Int,
    backlog: Int,
    handlerThreads: Int,
    handlerQueueCapacity: Int,
    maxRequestBytes: Int,
    requestReadTimeoutMillis: Long,
    responseWriteTimeoutMillis: Long,
    oversizeLingerMillis: Long,
    timeoutCheckMillis: Long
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
 * The bounded job executor of one service task.
 *
 * @param workerThreads
 *   Graph-RAG workflow runs executing at once
 * @param queueCapacity
 *   accepted runs waiting for a worker; when every worker is busy and the queue is full, new
 *   queries are refused (429) before anything is written
 * @param pollIntervalMillis
 *   how often a synchronous request waiting for a job run by another task (an Idempotency-Key
 *   replay that landed elsewhere) reads the job registry, 1 to 10000
 * @param registryMode
 *   which job registry the deployment runs on (`jobs.registry-mode`, required, no default):
 *   [[JobRegistryMode.Durable]] requires the shared durable registry to be passed to
 *   [[ApiApplication.build]]; [[JobRegistryMode.InProcessLocal]] is the explicit opt-in to the
 *   single-process in-memory registry (local runs and tests only)
 */
final case class JobSettings(
    workerThreads: Int,
    queueCapacity: Int,
    pollIntervalMillis: Long,
    registryMode: JobRegistryMode
)

/**
 * Where Idempotency-Key bindings and job records live (`scholarchain.api.jobs.registry-mode`).
 * There is no default: a deployment that names neither mode does not start.
 */
sealed trait JobRegistryMode {
  def wire: String
}

object JobRegistryMode {

  /** The shared durable registry (DynamoDB), passed as `ApiPorts.registry`; any task count. */
  case object Durable extends JobRegistryMode { val wire = "durable" }

  /** Storage's in-process registry: one process only, never shared between service tasks. */
  case object InProcessLocal extends JobRegistryMode { val wire = "in-process-local" }

  val values: Vector[JobRegistryMode] = Vector(Durable, InProcessLocal)

  def fromWire(s: String): Option[JobRegistryMode] = values.find(_.wire == s)

  /** The configuration key of the mode. */
  val Key = "scholarchain.api.jobs.registry-mode"
}

/**
 * The expected API key, held only as its SHA-256 digest. `toString` never shows it, and nothing in
 * the services module logs or returns it.
 */
final class ApiKey private (private[api] val digest: Array[Byte]) {
  override def toString: String = "ApiKey(<redacted>)"
}

object ApiKey {
  def sha256(s: String): Array[Byte] =
    MessageDigest.getInstance("SHA-256").digest(Utf16.losslessBytes(s))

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

/**
 * Every setting of the HTTP API (`scholarchain.api`), plus the job registry the API keeps its
 * Idempotency-Key bindings and job records in (storage's `scholarchain.storage-loader.job-registry`
 * section of the same file; see [[ApiSettings.fromConfig]]).
 */
final case class ApiSettings(
    server: ServerSettings,
    auth: AuthSettings,
    ids: IdSettings,
    query: QuerySettings,
    jobs: JobSettings,
    graph: GraphApiSettings,
    evidence: EvidenceApiSettings,
    ops: OpsSettings,
    metrics: MetricsSettings,
    resilience: Map[String, scholarchain.services.api.resilience.DependencyPolicy],
    registry: JobRegistrySettings
)

/**
 * Reads the services-owned section `scholarchain.api` of the versioned HOCON file, the job-registry
 * section `scholarchain.storage-loader.job-registry` of the same file (storage's
 * `JobRegistrySettings`, which owns its keys and checks), and the API key from the environment
 * variable it names. Every key is required, `__UNSET__` is refused, and loading fails closed with
 * every problem listed. No problem message contains a configured value: a refusal names the key and
 * the rule it breaks, so a secret pasted into the wrong key never reaches the startup log. A key
 * below `scholarchain.api` that no setting reads (a misspelling) is refused too ([[Keys]]; the
 * `runtime` child is the runnable server's, checked by its own reader).
 *
 * {{{
 * scholarchain.api {
 *   settings-version = 1
 *   server { host, port, backlog, handler-threads, handler-queue-capacity, max-request-bytes,
 *            request-read-timeout-millis, response-write-timeout-millis, oversize-linger-millis,
 *            timeout-check-millis }
 *   auth { header, key-env-var, min-key-chars }
 *   ids { max-request-id-chars, max-idempotency-key-chars, max-session-id-chars, max-job-id-chars }
 *   query { max-question-chars, default-mode, sync-timeout-millis, async-timeout-millis,
 *           capacity-retry-after-seconds }
 *   jobs { worker-threads, queue-capacity, poll-interval-millis,
 *          registry-mode }                # durable or in-process-local; no default
 *   graph { edge-types = [...], default-window, default-depth, max-depth, default-limit, max-limit,
 *           max-timeout-millis, max-cursor-chars }
 *   evidence { max-content-chars }
 *   ops { readiness-timeout-millis }
 *   metrics { enabled, require-api-key }
 *   resilience { <dependency> { ... } }   # see ResilienceSettings
 * }
 * scholarchain.storage-loader.job-registry { ... }   # see storage JobRegistrySettings
 * }}}
 *
 * Checks the API adds to the registry section: both retentions are at most [[MaxRetentionSeconds]]
 * (a retention long enough to overflow a timestamp, or to outlive any client retry, is refused at
 * startup), and the longest Idempotency-Key and job ID the API accepts fit the registry's
 * `max-id-bytes` (the API's identifiers are ASCII, one byte per character).
 */
object ApiSettings {
  val Root = "scholarchain.api"
  val SupportedVersions: Set[Int] = Set(1)

  /** The shortest key length any deployment may configure as `min-key-chars`. */
  val MinimumKeyChars = 16

  /**
   * The longest job and Idempotency-Key retention the API runs with: 30 days. A key is a retry
   * token, and a job record is runtime state (the durable record of a query is its audit), so a
   * longer retention has no use; the bound also keeps every expiry timestamp far inside `Instant`.
   */
  val MaxRetentionSeconds: Long = 30L * 24L * 3600L

  /** The longest `jobs.poll-interval-millis`. */
  val MaxPollIntervalMillis: Long = 10000L

  /** The longest transport deadline (`server.*-timeout-millis`, `oversize-linger-millis`). */
  val MaxTransportTimeoutMillis: Long = 300000L

  /** The longest `server.timeout-check-millis`. */
  val MaxTimeoutCheckMillis: Long = 10000L

  /** The child section of `scholarchain.api` read by the runtime server's own settings. */
  val RuntimeSection = "runtime"

  /** Every key [[fromConfig]] reads, relative to [[Root]] (the `runtime` child is delegated). */
  val Keys: Set[String] = {
    def in(section: String)(ks: String*) = ks.map(k => s"$section.$k")
    Set("settings-version") ++
      in("server")(
        "host",
        "port",
        "backlog",
        "handler-threads",
        "handler-queue-capacity",
        "max-request-bytes",
        "request-read-timeout-millis",
        "response-write-timeout-millis",
        "oversize-linger-millis",
        "timeout-check-millis"
      ) ++
      in("auth")("header", "key-env-var", "min-key-chars") ++
      in("ids")(
        "max-request-id-chars",
        "max-idempotency-key-chars",
        "max-session-id-chars",
        "max-job-id-chars"
      ) ++
      in("query")(
        "max-question-chars",
        "default-mode",
        "sync-timeout-millis",
        "async-timeout-millis",
        "capacity-retry-after-seconds"
      ) ++
      in("jobs")("worker-threads", "queue-capacity", "poll-interval-millis", "registry-mode") ++
      in("graph")(
        "edge-types",
        "default-window",
        "default-depth",
        "max-depth",
        "default-limit",
        "max-limit",
        "max-timeout-millis",
        "max-cursor-chars"
      ) ++
      in("evidence")("max-content-chars") ++
      in("ops")("readiness-timeout-millis") ++
      in("metrics")("enabled", "require-api-key") ++
      scholarchain.services.api.resilience.ResilienceSettings.Keys.map(k => s"resilience.$k")
  }

  /** The keys below [[Root]] that no API setting reads (`runtime` is checked by its own reader). */
  def unknownKeys(c: Config): Vector[String] =
    UnknownKeys.problems(c, Root, Keys, delegated = Set(RuntimeSection))

  private val HeaderName = "[A-Za-z][A-Za-z0-9-]{0,63}".r
  private val EnvVarName = "[A-Z][A-Z0-9_]{0,127}".r

  /**
   * @param otherTables
   *   the other configured DynamoDB table names (unprefixed), which the job-registry table must
   *   differ from (storage's check); the production composition passes core's table names
   */
  def fromConfig(
      c: Config,
      env: Map[String, String],
      otherTables: Vector[String] = Vector.empty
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
            case None => errors += s"${at(k)}: not an integer"; None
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
    errors ++= unknownKeys(c)

    val server = ServerSettings(
      host = raw("server.host").getOrElse(""),
      port = int("server.port", 0, 65535),
      backlog = int("server.backlog", 1),
      handlerThreads = int("server.handler-threads", 1),
      handlerQueueCapacity = int("server.handler-queue-capacity", 1),
      maxRequestBytes = int("server.max-request-bytes", 256),
      requestReadTimeoutMillis =
        long("server.request-read-timeout-millis", 1L, MaxTransportTimeoutMillis),
      responseWriteTimeoutMillis =
        long("server.response-write-timeout-millis", 1L, MaxTransportTimeoutMillis),
      oversizeLingerMillis = long("server.oversize-linger-millis", 0L, MaxTransportTimeoutMillis),
      timeoutCheckMillis = long("server.timeout-check-millis", 1L, MaxTimeoutCheckMillis)
    )
    if (server.oversizeLingerMillis > server.requestReadTimeoutMillis)
      errors += s"${at("server.oversize-linger-millis")}: ${server.oversizeLingerMillis} is above request-read-timeout-millis ${server.requestReadTimeoutMillis}"
    if (
      server.timeoutCheckMillis >
        math.min(server.requestReadTimeoutMillis, server.responseWriteTimeoutMillis)
    )
      errors += s"${at("server.timeout-check-millis")}: ${server.timeoutCheckMillis} is above the shorter of request-read-timeout-millis and response-write-timeout-millis"

    val header = raw("auth.header").getOrElse("")
    if (header.nonEmpty && !HeaderName.matches(header))
      errors += s"${at("auth.header")}: not an HTTP header name ([A-Za-z][A-Za-z0-9-], at most 64 characters)"
    val keyEnvVar = raw("auth.key-env-var").getOrElse("")
    if (keyEnvVar.nonEmpty && !EnvVarName.matches(keyEnvVar))
      errors += s"${at("auth.key-env-var")}: not an environment variable name ([A-Z][A-Z0-9_], at most 128 characters); the value is not shown"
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
          case Some(v) if !Utf16.isWellFormed(v) =>
            errors += s"$keyEnvVar: the API key is not well-formed Unicode (an unpaired UTF-16 surrogate); the value is not shown"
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
        errors += s"${at("query.default-mode")}: not one of ${QueryMode.values.map(_.wire).mkString(", ")}"
      found
    }
    val query = QuerySettings(
      maxQuestionChars = int("query.max-question-chars", 1),
      defaultMode = mode.getOrElse(QueryMode.Sync),
      syncTimeoutMillis = long("query.sync-timeout-millis", 1L, Long.MaxValue),
      asyncTimeoutMillis = long("query.async-timeout-millis", 1L, Long.MaxValue),
      capacityRetryAfterSeconds = long("query.capacity-retry-after-seconds", 1L, 3600L)
    )

    val registryMode = raw("jobs.registry-mode").flatMap { m =>
      val found = JobRegistryMode.fromWire(m)
      if (found.isEmpty)
        errors += s"${at("jobs.registry-mode")}: not one of ${JobRegistryMode.values.map(_.wire).mkString(", ")}"
      found
    }
    val jobs = JobSettings(
      workerThreads = int("jobs.worker-threads", 1),
      queueCapacity = int("jobs.queue-capacity", 1),
      pollIntervalMillis = long("jobs.poll-interval-millis", 1L, MaxPollIntervalMillis),
      registryMode = registryMode.getOrElse(JobRegistryMode.Durable)
    )
    if (jobs.workerThreads.toLong + jobs.queueCapacity > Int.MaxValue)
      errors += s"${at("jobs.queue-capacity")}: worker-threads + queue-capacity must be <= ${Int.MaxValue}"

    val registry = JobRegistrySettings.fromConfig(c, otherTables) match {
      case Left(es) => errors ++= es; None
      case Right(r) =>
        val rr = JobRegistrySettings.Root
        Vector(
          "idempotency-retention-seconds" -> r.idempotencyRetentionSeconds,
          "job-retention-seconds" -> r.jobRetentionSeconds
        ).foreach { case (k, v) =>
          if (v > MaxRetentionSeconds)
            errors += s"$rr.$k: must be <= $MaxRetentionSeconds (30 days) for the query API"
        }
        Vector(
          "ids.max-idempotency-key-chars" -> ids.maxIdempotencyKeyChars,
          "ids.max-job-id-chars" -> ids.maxJobIdChars
        ).foreach { case (k, v) =>
          if (v > r.maxIdBytes)
            errors += s"${at(k)}: $v is above $rr.max-id-bytes ${r.maxIdBytes}"
        }
        Some(r)
    }

    val edgeTypes: Vector[EdgeType] =
      Try(c.getStringList(at("graph.edge-types")).asScala.toVector.map(_.trim)).toEither match {
        case Left(e) => errors += s"${at("graph.edge-types")}: ${e.getMessage}"; Vector.empty
        case Right(vs) =>
          if (vs.isEmpty) errors += s"${at("graph.edge-types")}: empty"
          if (vs.distinct.size != vs.size) errors += s"${at("graph.edge-types")}: repeated entries"
          vs.flatMap { v =>
            val t = EdgeType.fromWire(v)
            if (t.isEmpty)
              errors += s"${at("graph.edge-types")}: an entry is not an edge type (${EdgeType.values.map(_.wire).mkString(", ")})"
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
    ) errors += s"${at("graph.default-window")}: not a canonical YYYY-YYYY window"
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
        case Some(_)       => errors += s"${at(k)}: not a boolean (true or false)"; false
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
            graph,
            evidence,
            ops,
            metrics,
            resilience.getOrElse(Map.empty),
            registry.get
          ),
          key.get
        )
      )
  }
}
