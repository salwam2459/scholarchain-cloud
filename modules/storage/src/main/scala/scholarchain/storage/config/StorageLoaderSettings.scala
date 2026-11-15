package scholarchain.storage.config

import scala.util.Try

import com.typesafe.config.{Config, ConfigValueType}
import scholarchain.core.TimeWindow
import scholarchain.core.config.{ConfigKeys, ConfigLoader, StorageSettings, VectorIndexNames}
import scholarchain.storage.ports.{
  DistanceMetric,
  VectorDataType,
  VectorIndexSpec,
  VectorIndexView,
  VectorStoreLimits
}
import scholarchain.storage.retry.RetryPolicy
import scholarchain.storage.vectors.{VectorKeys, VectorMetadataSchema}

/**
 * Ordinary S3 bounds. Every value is a service limit or a cost bound, so every one is configured
 * (none is a constant in code). The service limits they must respect are listed, with their
 * verification status, in the Phase 7 chunk A report.
 *
 * @param rootPrefix
 *   the first key segments of every object, for example the environment name (`/`-separated safe
 *   segments, no leading or trailing `/`)
 * @param singlePutMaxBytes
 *   objects up to this length are written with one conditional PUT; longer ones use multipart
 * @param multipartPartBytes
 *   the length of every multipart part except the last
 * @param minPartBytes
 *   the store's minimum part length (except the last part); `multipartPartBytes` must reach it
 * @param maxParts
 *   the store's maximum number of parts per upload
 * @param maxObjectBytes
 *   the longest object a loader accepts
 * @param maxKeyBytes
 *   the longest object key (UTF-8 bytes)
 * @param maxMetadataBytes
 *   the largest user metadata (sum of UTF-8 key and value bytes)
 * @param maxManifestBytes
 *   the largest manifest or descriptor a loader reads into memory
 */
final case class S3Limits(
    rootPrefix: String,
    singlePutMaxBytes: Long,
    multipartPartBytes: Long,
    minPartBytes: Long,
    maxParts: Int,
    maxObjectBytes: Long,
    maxKeyBytes: Int,
    maxMetadataBytes: Int,
    maxManifestBytes: Long
)

/**
 * The ordinary S3 buckets, from core's storage group: the raw zone lives in the raw bucket, every
 * other zone (curated, graph, semantic-context, reports, logs) in the curated bucket.
 */
final case class S3Buckets(raw: String, curated: String)

object S3Buckets {
  def fromCore(settings: StorageSettings): S3Buckets =
    S3Buckets(settings.rawBucket, settings.curatedBucket)
}

/**
 * The configured (unprefixed) names of the five DynamoDB tables. The deployed name is core's
 * `storage.dynamodb-table-prefix` followed by the configured name ([[DynamoDbTableNames.resolve]]).
 */
final case class DynamoDbTableNames(
    runLedger: String,
    entityLinkCache: String,
    querySession: String,
    evidenceBundle: String,
    artifactRegistry: String
) {
  def all: Vector[String] =
    Vector(runLedger, entityLinkCache, querySession, evidenceBundle, artifactRegistry)
}

object DynamoDbTableNames {

  /** Prefixes every configured name with core's table prefix. */
  def resolve(prefix: String, names: DynamoDbTableNames): DynamoDbTableNames =
    DynamoDbTableNames(
      prefix + names.runLedger,
      prefix + names.entityLinkCache,
      prefix + names.querySession,
      prefix + names.evidenceBundle,
      prefix + names.artifactRegistry
    )
}

/**
 * DynamoDB bounds. Every service limit and cost bound is configured (none is a constant in code);
 * their verification status is listed in the Phase 7 chunk B report.
 *
 * @param tables
 *   unprefixed table names
 * @param querySessionTtlSeconds
 *   lifetime of a QuerySession item (the only table with TTL)
 * @param maxItemBytes
 *   the largest item a writer accepts (estimated as attribute-name plus value UTF-8 bytes)
 * @param maxPartitionKeyBytes
 *   the longest partition key value (UTF-8 bytes)
 * @param maxSortKeyBytes
 *   the longest sort key value (UTF-8 bytes)
 * @param batchWriteMaxItems
 *   the most put requests in one BatchWriteItem call
 * @param batchWriteMaxBytes
 *   the largest total estimated item size in one BatchWriteItem call
 * @param ledgerBufferMaxItems
 *   the most RunLedger events buffered before writes are refused (bounds memory when the table is
 *   unavailable)
 * @param queryPageLimit
 *   the most items one query page returns
 * @param maxManifestBytes
 *   the largest load manifest or run manifest the DynamoDB loader reads into memory
 */
final case class DynamoDbLimits(
    tables: DynamoDbTableNames,
    querySessionTtlSeconds: Long,
    maxItemBytes: Int,
    maxPartitionKeyBytes: Int,
    maxSortKeyBytes: Int,
    batchWriteMaxItems: Int,
    batchWriteMaxBytes: Long,
    ledgerBufferMaxItems: Int,
    queryPageLimit: Int,
    maxManifestBytes: Long
)

/**
 * Neptune bulk-loader options. Each is sent as is in `StartLoaderJob`; their justification and the
 * verification status of the service limits behind them are in the Phase 7 chunk C report.
 *
 * @param loadRoleArn
 *   the IAM role attached to the Neptune cluster that the loader assumes to read the staging prefix
 *   (`iamRoleArn`)
 * @param format
 *   the load format; only `opencypher` is accepted, because the CSV writer emits that format
 * @param mode
 *   `NEW`, `RESUME`, or `AUTO`
 * @param failOnError
 *   stop the job at the first error
 * @param parallelism
 *   `LOW`, `MEDIUM`, `HIGH`, or `OVERSUBSCRIBE`
 * @param updateSingleCardinalityProperties
 *   whether a new value replaces an existing single-cardinality property value
 * @param queueRequest
 *   queue the job when another load is running instead of failing
 */
final case class NeptuneLoaderOptions(
    loadRoleArn: String,
    format: String,
    mode: String,
    failOnError: Boolean,
    parallelism: String,
    updateSingleCardinalityProperties: Boolean,
    queueRequest: Boolean
)

/**
 * Neptune bounds and selections. The cluster endpoint and the Region are core settings
 * (`storage.neptune-endpoint`, `aws.region`), not repeated here.
 *
 * @param windows
 *   the graph windows to load (canonical `YYYY-YYYY`, each one of the manifest's windows); nodes
 *   are deduplicated across them, COAUTHORED_WITH edges are per window
 * @param metricsWindow
 *   the one window whose researcher metrics become node properties (one of `windows`)
 * @param coauthorSupportTable
 *   the S3-manifest table that lists every supporting work of each coauthor edge
 * @param pollIntervalMillis
 *   the wait between two status polls of a load job
 * @param maxPolls
 *   the most status polls per load job; the loader stops polling after them
 * @param errorsPerPage
 *   the most error-log entries captured from a failed job
 * @param maxRowsPerTable
 *   the most rows read from one table partition (bounds loader memory)
 * @param maxRowsPerFile
 *   the most data rows in one staged CSV file
 * @param maxPropertyValueBytes
 *   the longest string property value (UTF-8 bytes) a staged row may carry
 * @param maxPathDepth
 *   the longest collaboration path (hops) a read template may traverse
 * @param maxResultLimit
 *   the largest `limit` a read template accepts
 */
final case class NeptuneSettings(
    loader: NeptuneLoaderOptions,
    windows: Vector[String],
    metricsWindow: String,
    coauthorSupportTable: String,
    pollIntervalMillis: Long,
    maxPolls: Int,
    errorsPerPage: Int,
    maxRowsPerTable: Int,
    maxRowsPerFile: Int,
    maxPropertyValueBytes: Int,
    maxPathDepth: Int,
    maxResultLimit: Int
)

object NeptuneSettings {
  val Formats: Set[String] = Set("opencypher")
  val Modes: Set[String] = Set("NEW", "RESUME", "AUTO")
  val Parallelisms: Set[String] = Set("LOW", "MEDIUM", "HIGH", "OVERSUBSCRIBE")
  val RoleArn = "arn:aws[a-z-]*:iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/-]{1,512}".r
}

/**
 * One configured vector index: the physical definition infra provisions plus the document types the
 * loader routes into it. `logicalName` is one of [[S3VectorsSettings.RequiredIndexes]]. The
 * physical name `spec.name` comes from core (`storage.vector-indexes.<logical name>`); the rest of
 * `spec` and `documentTypes` come from
 * `scholarchain.storage-loader.s3vectors.indexes.<logical name>`.
 */
final case class VectorIndexSettings(
    logicalName: String,
    spec: VectorIndexSpec,
    documentTypes: Vector[String]
) extends VectorIndexView {

  /** The port view of `spec.dimension`. */
  def dimension: Int = spec.dimension
}

/**
 * The export columns that carry a vector's routing and identity fields (all among a mapping's
 * metadata columns or its key column). The window is the table's partition column.
 */
final case class VectorColumns(documentType: String, subjectId: String, sourceVersion: String)

/**
 * S3 Vectors bounds and index definitions. Service limits and cost bounds are all configured (none
 * is a constant in code); their verification status is listed in the Phase 7 chunk D report. The
 * vector bucket is core's `storage.vector-bucket`.
 *
 * @param windows
 *   the summary windows to load (canonical `YYYY-YYYY`, each one of the manifest's windows)
 * @param batchSize
 *   vectors per PutVectors call (at most `maxVectorsPerPut`)
 * @param maxVectorsPerPut
 *   the service's maximum vectors per PutVectors call
 * @param maxRequestBytes
 *   the largest estimated PutVectors payload (keys, 4 bytes per component, metadata)
 * @param maxGetKeys
 *   the most keys per GetVectors call
 * @param maxKeyBytes
 *   the longest vector key (UTF-8 bytes)
 * @param minDimension
 *   the smallest dimension an index may have
 * @param maxDimension
 *   the largest dimension an index may have
 * @param maxMetadataBytes
 *   the metadata budget per vector (estimated as key plus value UTF-8 bytes, 8 per number)
 * @param maxFilterableMetadataBytes
 *   the filterable-metadata budget per vector (same estimate, filterable keys only)
 * @param maxMetadataKeys
 *   the most metadata keys per vector
 * @param maxNonFilterableKeys
 *   the most non-filterable metadata keys per index
 * @param maxListValues
 *   the most elements of one list metadata value, and of one filter value list
 * @param maxValueBytes
 *   the longest string metadata value or list element (UTF-8 bytes)
 * @param maxTextBytes
 *   the longest text object written to the semantic-context zone
 * @param maxTopK
 *   the largest topK a query may request
 * @param maxRowsPerTable
 *   the most rows read from one table partition (bounds loader memory)
 * @param indexes
 *   the five required indexes, in [[S3VectorsSettings.RequiredIndexes]] order
 */
final case class S3VectorsSettings(
    windows: Vector[String],
    columns: VectorColumns,
    batchSize: Int,
    maxVectorsPerPut: Int,
    maxRequestBytes: Long,
    maxGetKeys: Int,
    maxKeyBytes: Int,
    minDimension: Int,
    maxDimension: Int,
    maxMetadataBytes: Int,
    maxFilterableMetadataBytes: Int,
    maxMetadataKeys: Int,
    maxNonFilterableKeys: Int,
    maxListValues: Int,
    maxValueBytes: Int,
    maxTextBytes: Int,
    maxTopK: Int,
    maxRowsPerTable: Int,
    indexes: Vector[VectorIndexSettings]
) extends VectorStoreLimits {
  def index(logicalName: String): Option[VectorIndexSettings] =
    indexes.find(_.logicalName == logicalName)

  /** The logical index whose configured document types include `documentType`. */
  def indexForDocumentType(documentType: String): Option[VectorIndexSettings] =
    indexes.find(_.documentTypes.contains(documentType))
}

object S3VectorsSettings {

  /**
   * The five indexes the specification requires (docs/course/spec.md, Phase 7). Core is the single
   * source of the logical names; this is the same vector, in the same order.
   */
  val RequiredIndexes: Vector[String] = VectorIndexNames.LogicalNames

  /** The keys an index spec may hold. The physical name is not one of them (it is core's). */
  val IndexSpecKeys: Set[String] =
    Set("dimension", "distance-metric", "data-type", "non-filterable-keys", "document-types")

  /** Index names: 3 to 63 lowercase letters, digits, hyphens, or dots (UNVERIFIED, report). */
  val IndexName = "[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]".r

  /** Document-type tokens such as `RESEARCHER_PROFILE`. */
  val DocumentType = "[A-Z][A-Z0-9_]{0,63}".r
}

/**
 * Storage-module settings, read from the `scholarchain.storage-loader` section of the same
 * versioned HOCON file that core's [[ConfigLoader]] reads. Every key is required; there is no
 * default in code and the placeholder `__UNSET__` is refused, so loading fails closed. A key of the
 * whole `scholarchain.storage-loader` section that no storage reader reads (a typo) is refused too
 * ([[StorageLoaderSettings.unknownKeys]]).
 *
 * {{{
 * scholarchain.storage-loader {
 *   settings-version = 1
 *   retry { max-attempts, base-delay-ms, max-delay-ms }
 *   s3 {
 *     root-prefix, single-put-max-bytes, multipart-part-bytes, min-part-bytes, max-parts,
 *     max-object-bytes, max-key-bytes, max-metadata-bytes, max-manifest-bytes
 *   }
 *   dynamodb {
 *     tables { run-ledger, entity-link-cache, query-session, evidence-bundle, artifact-registry }
 *     query-session-ttl-seconds, max-item-bytes, max-partition-key-bytes, max-sort-key-bytes,
 *     batch-write-max-items, batch-write-max-bytes, ledger-buffer-max-items, query-page-limit,
 *     max-manifest-bytes
 *   }
 *   neptune {
 *     load-role-arn, format, mode, fail-on-error, parallelism,
 *     update-single-cardinality-properties, queue-request,
 *     windows = [ ... ], metrics-window, coauthor-support-table,
 *     poll-interval-ms, max-polls, errors-per-page, max-rows-per-table, max-rows-per-file,
 *     max-property-value-bytes, max-path-depth, max-result-limit
 *   }
 *   s3vectors {
 *     windows = [ ... ]
 *     columns { document-type, subject-id, source-version }
 *     batch-size, max-vectors-per-put, max-request-bytes, max-get-keys, max-key-bytes,
 *     min-dimension, max-dimension, max-metadata-bytes, max-filterable-metadata-bytes,
 *     max-metadata-keys, max-non-filterable-keys, max-list-values, max-value-bytes,
 *     max-text-bytes, max-top-k, max-rows-per-table
 *     indexes {
 *       <exactly each of S3VectorsSettings.RequiredIndexes> {
 *         dimension, distance-metric, data-type,
 *         non-filterable-keys = [ ... ], document-types = [ ... ]
 *       }
 *     }
 *   }
 * }
 * }}}
 *
 * The retry section is shared by every storage adapter (S3, DynamoDB, Neptune, S3 Vectors).
 *
 * Vector indexes: core is the single source of the physical index names and of the vector bucket
 * (`storage.vector-indexes.<logical name>` and `storage.vector-bucket`, typed by core's
 * [[ConfigLoader]]). This section holds only each index's spec. Loading fails closed when the spec
 * keys under `s3vectors.indexes` are not exactly the five core logical names, when a spec holds a
 * key outside [[S3VectorsSettings.IndexSpecKeys]] (in particular the removed `index-name`), or when
 * a physical name from core is empty, malformed, or not distinct.
 */
final case class StorageLoaderSettings(
    retry: RetryPolicy,
    s3: S3Limits,
    dynamodb: DynamoDbLimits,
    neptune: NeptuneSettings,
    s3vectors: S3VectorsSettings
)

object StorageLoaderSettings {
  val Root = "scholarchain.storage-loader"
  val SupportedVersions: Set[Int] = Set(1)

  private val SafeSegment = "[A-Za-z0-9._-]+".r
  private val SafeTableName = "[A-Za-z0-9_.-]+".r

  /** The JVM array bound (not a service limit): bodies and parts are read into one array. */
  val MaxInMemoryBytes: Long = Int.MaxValue.toLong - 16

  /**
   * The keys of the whole `scholarchain.storage-loader` section that no storage reader reads, one
   * problem per key, naming the key path only (never a value). It covers this reader and every
   * sibling section reader (embedding-queue, bedrock, jsonl, item-key-scan, serving, query-audit,
   * graph-exploration, evidence-lookup, job-registry); the known keys are recorded from those
   * readers ([[StorageLoaderKeys]]), so they cannot drift. A null value, an empty object, and a
   * section given as a single value are refused too. Empty when the section is absent.
   *
   * @param c
   *   a resolved configuration (the deployment file)
   */
  def unknownKeys(c: Config): Vector[String] = StorageLoaderKeys.problems(c)

  /**
   * Loads the section, failing closed. Besides every problem of the values, it refuses every key of
   * the whole `scholarchain.storage-loader` section that no storage reader reads ([[unknownKeys]]),
   * so a misspelt key never leaves a bound silently unset or defaulted, whichever entry point loads
   * the section.
   *
   * @param c
   *   the configuration holding the `scholarchain.storage-loader` section
   * @param indexNames
   *   core's physical vector index names (`StorageSettings.vectorIndexes`)
   */
  def fromConfig(
      c: Config,
      indexNames: VectorIndexNames
  ): Either[Vector[String], StorageLoaderSettings] = {
    val parsed = parse(c, indexNames)
    val errors = parsed.left.getOrElse(Vector.empty)
    // A key the value checks already name (an unknown index spec key) is reported once, by them.
    val unknown = StorageLoaderKeys.unknown(c).collect {
      case (path, message) if !errors.exists(_.startsWith(s"$path:")) => message
    }
    if (unknown.isEmpty) parsed else Left(unknown ++ errors)
  }

  /** The value checks of [[fromConfig]], without the unknown-key refusal. */
  private[config] def parse(
      c: Config,
      indexNames: VectorIndexNames
  ): Either[Vector[String], StorageLoaderSettings] = {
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
    def long(k: String, lo: Long): Long =
      raw(k)
        .flatMap(v =>
          v.toLongOption match {
            case None              => errors += s"${at(k)}: not an integer: $v"; None
            case Some(n) if n < lo => errors += s"${at(k)}: must be >= $lo, got $n"; None
            case Some(n)           => Some(n)
          }
        )
        .getOrElse(0L)
    def int(k: String, lo: Int): Int = {
      val n = long(k, lo.toLong)
      if (n > Int.MaxValue) { errors += s"${at(k)}: must be <= ${Int.MaxValue}"; 0 }
      else n.toInt
    }

    val version = int("settings-version", 1)
    if (version != 0 && !SupportedVersions.contains(version))
      errors += s"${at("settings-version")}: unsupported version $version"

    val retry = RetryPolicy.validated(
      int("retry.max-attempts", 1),
      long("retry.base-delay-ms", 0L),
      long("retry.max-delay-ms", 0L)
    )
    retry.left.foreach(_.foreach(e => errors += s"${at("retry")}: $e"))

    val root = raw("s3.root-prefix").getOrElse("")
    if (
      root.nonEmpty && !root
        .split("/", -1)
        .forall(s => SafeSegment.matches(s) && s != "." && s != "..")
    )
      errors += s"${at("s3.root-prefix")}: must be '/'-separated segments of [A-Za-z0-9._-]: '$root'"

    val limits = S3Limits(
      rootPrefix = root,
      singlePutMaxBytes = long("s3.single-put-max-bytes", 1L),
      multipartPartBytes = long("s3.multipart-part-bytes", 1L),
      minPartBytes = long("s3.min-part-bytes", 1L),
      maxParts = int("s3.max-parts", 1),
      maxObjectBytes = long("s3.max-object-bytes", 1L),
      maxKeyBytes = int("s3.max-key-bytes", 1),
      maxMetadataBytes = int("s3.max-metadata-bytes", 1),
      maxManifestBytes = long("s3.max-manifest-bytes", 1L)
    )
    val sizesKnown =
      limits.multipartPartBytes > 0 && limits.minPartBytes > 0 && limits.maxParts > 0 &&
        limits.maxObjectBytes > 0 && limits.singlePutMaxBytes > 0
    if (sizesKnown) {
      if (limits.multipartPartBytes < limits.minPartBytes)
        errors += s"${at("s3.multipart-part-bytes")}: ${limits.multipartPartBytes} is below min-part-bytes ${limits.minPartBytes}"
      if (
        BigInt(limits.multipartPartBytes) * BigInt(limits.maxParts) < BigInt(limits.maxObjectBytes)
      )
        errors += s"${at("s3.max-object-bytes")}: ${limits.maxObjectBytes} cannot be written in max-parts ${limits.maxParts} parts of ${limits.multipartPartBytes} bytes"
      if (limits.singlePutMaxBytes > limits.maxObjectBytes)
        errors += s"${at("s3.single-put-max-bytes")}: exceeds max-object-bytes"
      // A single-PUT body and a part are held in one JVM array.
      if (limits.singlePutMaxBytes > MaxInMemoryBytes)
        errors += s"${at("s3.single-put-max-bytes")}: must be <= $MaxInMemoryBytes"
      if (limits.multipartPartBytes > MaxInMemoryBytes)
        errors += s"${at("s3.multipart-part-bytes")}: must be <= $MaxInMemoryBytes"
    }
    if (limits.maxManifestBytes > MaxInMemoryBytes) {
      errors += s"${at("s3.max-manifest-bytes")}: must be <= $MaxInMemoryBytes"
    }

    def tableName(k: String): String = {
      val v = raw(s"dynamodb.tables.$k").getOrElse("")
      if (v.nonEmpty && !SafeTableName.matches(v))
        errors += s"${at(s"dynamodb.tables.$k")}: must match [A-Za-z0-9_.-]+: '$v'"
      v
    }
    val tables = DynamoDbTableNames(
      runLedger = tableName("run-ledger"),
      entityLinkCache = tableName("entity-link-cache"),
      querySession = tableName("query-session"),
      evidenceBundle = tableName("evidence-bundle"),
      artifactRegistry = tableName("artifact-registry")
    )
    if (tables.all.forall(_.nonEmpty) && tables.all.distinct.size != tables.all.size)
      errors += s"${at("dynamodb.tables")}: table names must be distinct"
    val dynamo = DynamoDbLimits(
      tables = tables,
      querySessionTtlSeconds = long("dynamodb.query-session-ttl-seconds", 1L),
      maxItemBytes = int("dynamodb.max-item-bytes", 1),
      maxPartitionKeyBytes = int("dynamodb.max-partition-key-bytes", 1),
      maxSortKeyBytes = int("dynamodb.max-sort-key-bytes", 1),
      batchWriteMaxItems = int("dynamodb.batch-write-max-items", 1),
      batchWriteMaxBytes = long("dynamodb.batch-write-max-bytes", 1L),
      ledgerBufferMaxItems = int("dynamodb.ledger-buffer-max-items", 1),
      queryPageLimit = int("dynamodb.query-page-limit", 1),
      maxManifestBytes = long("dynamodb.max-manifest-bytes", 1L)
    )
    if (dynamo.maxItemBytes > 0 && dynamo.batchWriteMaxBytes > 0) {
      if (dynamo.batchWriteMaxBytes < dynamo.maxItemBytes.toLong)
        errors += s"${at("dynamodb.batch-write-max-bytes")}: ${dynamo.batchWriteMaxBytes} is below max-item-bytes ${dynamo.maxItemBytes}"
    }
    if (dynamo.batchWriteMaxItems > 0 && dynamo.ledgerBufferMaxItems > 0) {
      if (dynamo.ledgerBufferMaxItems < dynamo.batchWriteMaxItems)
        errors += s"${at("dynamodb.ledger-buffer-max-items")}: ${dynamo.ledgerBufferMaxItems} is below batch-write-max-items ${dynamo.batchWriteMaxItems}"
    }
    if (dynamo.maxManifestBytes > MaxInMemoryBytes)
      errors += s"${at("dynamodb.max-manifest-bytes")}: must be <= $MaxInMemoryBytes"

    def oneOf(k: String, allowed: Set[String]): String = {
      val v = raw(k).getOrElse("")
      if (v.nonEmpty && !allowed.contains(v))
        errors += s"${at(k)}: must be one of ${allowed.toVector.sorted.mkString(", ")}, got '$v'"
      v
    }
    def bool(k: String): Boolean =
      raw(k) match {
        case Some("true")  => true
        case Some("false") => false
        case Some(v)       => errors += s"${at(k)}: must be true or false, got '$v'"; false
        case None          => false
      }
    val role = raw("neptune.load-role-arn").getOrElse("")
    if (role.nonEmpty && !NeptuneSettings.RoleArn.matches(role))
      errors += s"${at("neptune.load-role-arn")}: not an IAM role ARN"
    val loader = NeptuneLoaderOptions(
      loadRoleArn = role,
      format = oneOf("neptune.format", NeptuneSettings.Formats),
      mode = oneOf("neptune.mode", NeptuneSettings.Modes),
      failOnError = bool("neptune.fail-on-error"),
      parallelism = oneOf("neptune.parallelism", NeptuneSettings.Parallelisms),
      updateSingleCardinalityProperties = bool("neptune.update-single-cardinality-properties"),
      queueRequest = bool("neptune.queue-request")
    )
    val windows: Vector[String] =
      Try(c.getStringList(at("neptune.windows"))).toEither match {
        case Left(e) => errors += s"${at("neptune.windows")}: ${e.getMessage}"; Vector.empty
        case Right(list) =>
          val ws = Vector.from(list.toArray(new Array[String](0)))
          if (ws.isEmpty) errors += s"${at("neptune.windows")}: empty"
          if (ws.distinct.size != ws.size) errors += s"${at("neptune.windows")}: not distinct"
          ws.foreach { w =>
            TimeWindow.parse(w) match {
              case Left(e) => errors += s"${at("neptune.windows")}: $e"
              case Right(tw) if s"${tw.startYear}-${tw.endYear}" != w =>
                errors += s"${at("neptune.windows")}: '$w' is not canonical YYYY-YYYY text"
              case Right(_) => ()
            }
          }
          ws
      }
    val metricsWindow = raw("neptune.metrics-window").getOrElse("")
    if (metricsWindow.nonEmpty && windows.nonEmpty && !windows.contains(metricsWindow))
      errors += s"${at("neptune.metrics-window")}: '$metricsWindow' is not one of neptune.windows"
    val neptune = NeptuneSettings(
      loader = loader,
      windows = windows,
      metricsWindow = metricsWindow,
      coauthorSupportTable = raw("neptune.coauthor-support-table").getOrElse(""),
      pollIntervalMillis = long("neptune.poll-interval-ms", 0L),
      maxPolls = int("neptune.max-polls", 1),
      errorsPerPage = int("neptune.errors-per-page", 1),
      maxRowsPerTable = int("neptune.max-rows-per-table", 1),
      maxRowsPerFile = int("neptune.max-rows-per-file", 1),
      maxPropertyValueBytes = int("neptune.max-property-value-bytes", 1),
      maxPathDepth = int("neptune.max-path-depth", 1),
      maxResultLimit = int("neptune.max-result-limit", 1)
    )

    def strings(k: String): Vector[String] =
      Try(c.getStringList(at(k))).toEither match {
        case Left(e) => errors += s"${at(k)}: ${e.getMessage}"; Vector.empty
        case Right(list) =>
          val vs = Vector.from(list.toArray(new Array[String](0))).map(_.trim)
          if (vs.contains(ConfigLoader.Placeholder))
            errors += s"${at(k)}: still ${ConfigLoader.Placeholder}"
          if (vs.distinct.size != vs.size) errors += s"${at(k)}: not distinct"
          vs
      }

    val vectorWindows = strings("s3vectors.windows")
    if (vectorWindows.isEmpty && Try(c.getStringList(at("s3vectors.windows"))).isSuccess)
      errors += s"${at("s3vectors.windows")}: empty"
    vectorWindows.foreach { w =>
      TimeWindow.parse(w) match {
        case Left(e) => errors += s"${at("s3vectors.windows")}: $e"
        case Right(tw) if s"${tw.startYear}-${tw.endYear}" != w =>
          errors += s"${at("s3vectors.windows")}: '$w' is not canonical YYYY-YYYY text"
        case Right(_) => ()
      }
    }
    val columns = VectorColumns(
      documentType = raw("s3vectors.columns.document-type").getOrElse(""),
      subjectId = raw("s3vectors.columns.subject-id").getOrElse(""),
      sourceVersion = raw("s3vectors.columns.source-version").getOrElse("")
    )
    val v = "s3vectors"
    val batchSize = int(s"$v.batch-size", 1)
    val maxPut = int(s"$v.max-vectors-per-put", 1)
    val minDim = int(s"$v.min-dimension", 1)
    val maxDim = int(s"$v.max-dimension", 1)
    val maxMeta = int(s"$v.max-metadata-bytes", 1)
    val maxFilterable = int(s"$v.max-filterable-metadata-bytes", 1)
    val maxKeys = int(s"$v.max-metadata-keys", 1)
    val maxNonFilterable = int(s"$v.max-non-filterable-keys", 1)
    val maxKeyBytes = int(s"$v.max-key-bytes", 1)
    if (batchSize > 0 && maxPut > 0 && batchSize > maxPut)
      errors += s"${at(s"$v.batch-size")}: $batchSize exceeds max-vectors-per-put $maxPut"
    if (minDim > 0 && maxDim > 0 && minDim > maxDim)
      errors += s"${at(s"$v.min-dimension")}: $minDim exceeds max-dimension $maxDim"
    if (maxMeta > 0 && maxFilterable > 0 && maxFilterable > maxMeta)
      errors += s"${at(s"$v.max-filterable-metadata-bytes")}: exceeds max-metadata-bytes"
    if (maxKeys > 0 && maxKeys < VectorMetadataSchema.AllKeys.size)
      errors += s"${at(s"$v.max-metadata-keys")}: $maxKeys is below the ${VectorMetadataSchema.AllKeys.size} keys of ${VectorMetadataSchema.Version}"
    if (maxKeyBytes > 0 && maxKeyBytes < VectorKeys.KeyLength)
      errors += s"${at(s"$v.max-key-bytes")}: $maxKeyBytes is below the vector key length ${VectorKeys.KeyLength}"

    // The spec set must be exactly core's five logical names; each spec holds only spec keys.
    def objectKeys(k: String): Option[Vector[String]] =
      Try {
        if (c.hasPath(at(k)) && c.getValue(at(k)).valueType() == ConfigValueType.OBJECT) {
          val ks = c.getObject(at(k)).keySet()
          Some((ks.toArray(new Array[String](ks.size())): Array[String]).toVector.sorted)
        } else None
      }.toOption.flatten
    val coreLogical = VectorIndexNames.LogicalNames
    objectKeys(s"$v.indexes") match {
      case Some(specs) =>
        specs.filterNot(coreLogical.contains).foreach { n =>
          errors += s"${at(s"$v.indexes.$n")}: unknown vector index '$n'; the specs must be exactly core's logical indexes ${coreLogical.mkString(", ")}"
        }
      case None =>
        errors += s"${at(s"$v.indexes")}: must be an object keyed by exactly core's logical indexes ${coreLogical.mkString(", ")}"
    }
    val indexes = S3VectorsSettings.RequiredIndexes.map { logical =>
      val p = s"$v.indexes.$logical"
      objectKeys(p).foreach { keys =>
        keys.filterNot(S3VectorsSettings.IndexSpecKeys.contains).foreach { k =>
          if (k == "index-name")
            errors += s"${at(s"$p.index-name")}: removed; the physical index name is core's ${ConfigKeys.VectorIndexesPath}.$logical"
          else
            errors += s"${at(s"$p.$k")}: unknown index spec key; allowed: ${S3VectorsSettings.IndexSpecKeys.toVector.sorted.mkString(", ")}"
        }
      }
      val coreKey = s"${ConfigKeys.VectorIndexesPath}.$logical"
      val name = indexNames.physicalName(logical).map(_.trim).getOrElse("")
      if (name.isEmpty || name == ConfigLoader.Placeholder)
        errors += s"$coreKey: no physical index name from core for logical index '$logical'"
      else if (!S3VectorsSettings.IndexName.matches(name))
        errors += s"$coreKey: must be 3-63 of [a-z0-9.-], starting and ending with a letter or digit: '$name'"
      val dimension = int(s"$p.dimension", 1)
      if (dimension > 0 && minDim > 0 && maxDim > 0 && (dimension < minDim || dimension > maxDim))
        errors += s"${at(s"$p.dimension")}: $dimension is outside [$minDim, $maxDim]"
      val metric = oneOf(s"$p.distance-metric", DistanceMetric.values.map(_.wire).toSet)
      val dataType = oneOf(s"$p.data-type", VectorDataType.values.map(_.wire).toSet)
      val nonFilterable = strings(s"$p.non-filterable-keys")
      if (nonFilterable.nonEmpty && nonFilterable.toSet != VectorMetadataSchema.NonFilterableKeys)
        errors += s"${at(s"$p.non-filterable-keys")}: must be exactly ${VectorMetadataSchema.NonFilterableKeys.toVector.sorted.mkString(", ")} (${VectorMetadataSchema.Version})"
      if (maxNonFilterable > 0 && nonFilterable.size > maxNonFilterable)
        errors += s"${at(s"$p.non-filterable-keys")}: ${nonFilterable.size} keys exceed max-non-filterable-keys $maxNonFilterable"
      val documentTypes = strings(s"$p.document-types")
      if (documentTypes.isEmpty && Try(c.getStringList(at(s"$p.document-types"))).isSuccess)
        errors += s"${at(s"$p.document-types")}: empty"
      documentTypes.filterNot(S3VectorsSettings.DocumentType.matches).foreach { t =>
        errors += s"${at(s"$p.document-types")}: '$t' must match [A-Z][A-Z0-9_]*"
      }
      VectorIndexSettings(
        logical,
        VectorIndexSpec(
          name,
          dimension,
          DistanceMetric.fromWire(metric).getOrElse(DistanceMetric.Cosine),
          VectorDataType.fromWire(dataType).getOrElse(VectorDataType.Float32),
          nonFilterable.toSet
        ),
        documentTypes
      )
    }
    val names = indexes.map(_.spec.name).filter(_.nonEmpty)
    if (names.distinct.size != names.size)
      errors += s"${ConfigKeys.VectorIndexesPath}: physical index names must be distinct"
    val types = indexes.flatMap(_.documentTypes)
    if (types.distinct.size != types.size)
      errors += s"${at(s"$v.indexes")}: a document type is routed to more than one index"
    val vectors = S3VectorsSettings(
      windows = vectorWindows,
      columns = columns,
      batchSize = batchSize,
      maxVectorsPerPut = maxPut,
      maxRequestBytes = long(s"$v.max-request-bytes", 1L),
      maxGetKeys = int(s"$v.max-get-keys", 1),
      maxKeyBytes = maxKeyBytes,
      minDimension = minDim,
      maxDimension = maxDim,
      maxMetadataBytes = maxMeta,
      maxFilterableMetadataBytes = maxFilterable,
      maxMetadataKeys = maxKeys,
      maxNonFilterableKeys = maxNonFilterable,
      maxListValues = int(s"$v.max-list-values", 1),
      maxValueBytes = int(s"$v.max-value-bytes", 1),
      maxTextBytes = int(s"$v.max-text-bytes", 1),
      maxTopK = int(s"$v.max-top-k", 1),
      maxRowsPerTable = int(s"$v.max-rows-per-table", 1),
      indexes = indexes
    )

    val all = errors.result()
    if (all.nonEmpty) Left(all)
    else retry.map(r => StorageLoaderSettings(r, limits, dynamo, neptune, vectors))
  }
}
