package scholarchain.storage.ports

import scholarchain.core.ExportTable

/**
 * One typed cell of an exported table row. The row source maps the export's physical format to
 * these values; the column's Spark SQL type in the manifest decides how a cell is interpreted.
 */
sealed trait CellValue

object CellValue {
  case object Null extends CellValue
  final case class Text(value: String) extends CellValue
  final case class Integral(value: Long) extends CellValue
  final case class Decimal(value: Double) extends CellValue
  final case class Bool(value: Boolean) extends CellValue
  final case class Struct(fields: Map[String, CellValue]) extends CellValue

  /** An array column (for example the `facts` array of a semantic summary). */
  final case class Items(values: Vector[CellValue]) extends CellValue
}

/** One row of an exported table: column name to cell. A missing column reads as Null. */
final case class ExportRow(cells: Map[String, CellValue]) {

  /**
   * The cell at a top-level column or a dotted path into a struct column (`provenance.x`). A
   * missing column or struct field reads as Null; use [[lookup]] to tell the two apart.
   */
  def at(path: String): CellValue = lookup(path).getOrElse(CellValue.Null)

  /**
   * The cell at a top-level column or a dotted path into a struct column, or None when the column
   * or a struct field on the path is absent (or a value on the path is not a struct). A null struct
   * on the path yields `Some(Null)`: the path exists and its value is null.
   */
  def lookup(path: String): Option[CellValue] = {
    val parts = path.split('.').toVector
    parts.tail.foldLeft(cells.get(parts.head)) {
      case (Some(CellValue.Struct(fields)), p) => fields.get(p)
      case (Some(CellValue.Null), _)           => Some(CellValue.Null)
      case _                                   => None
    }
  }
}

/**
 * Reads the rows of one partition (`window`) of an exported table. The production implementation is
 * `scholarchain.storage.rows.JsonLinesRowSource`: it reads the table's JSON Lines copy
 * (`spark-load-manifest-v2`, field `jsonLines`) and verifies every file it reads (length, SHA-256)
 * and the partition's line count against the manifest before it returns any row. Storage has no
 * Parquet reader, so that implementation refuses a v1 table (which has no copy). Tests use
 * in-memory sources.
 *
 * Implementations must return [[StorageError.Permanent]] instead of more than `maxRows` rows.
 */
trait ExportRowSource {
  def rows(
      run: RunDirectory,
      table: ExportTable,
      window: String,
      maxRows: Int
  ): Either[StorageError, Vector[ExportRow]]
}

/**
 * A bulk-load request (Neptune loader semantics, no SDK types). Every option comes from
 * configuration (`scholarchain.storage-loader.neptune`); `source` is an `s3://bucket/prefix/` URI.
 */
final case class BulkLoadRequest(
    source: String,
    format: String,
    s3BucketRegion: String,
    iamRoleArn: String,
    mode: String,
    failOnError: Boolean,
    parallelism: String,
    updateSingleCardinalityProperties: Boolean,
    queueRequest: Boolean,
    userProvidedEdgeIds: Boolean
)

/** One entry of a load job's error log. */
final case class LoadErrorEntry(
    errorCode: String,
    errorMessage: String,
    fileName: String,
    recordNum: Long
)

/** A load job's overall status and (when requested) the first page of its error log. */
final case class LoadJobStatus(
    loadId: String,
    status: String,
    totalRecords: Long,
    parsingErrors: Long,
    datatypeMismatchErrors: Long,
    insertErrors: Long,
    errors: Vector[LoadErrorEntry]
)

/**
 * The graph bulk-load port, used only by the loader (never by runtime services). The Neptune
 * adapter calls `StartLoaderJob` and `GetLoaderJobStatus` through the neptunedata client.
 */
trait GraphBulkLoader {

  /** Starts a load job and returns its load ID. */
  def start(request: BulkLoadRequest): Either[StorageError, String]

  /** The job's status; with `includeErrors`, the first `errorsPerPage` error-log entries too. */
  def status(
      loadId: String,
      includeErrors: Boolean,
      errorsPerPage: Int
  ): Either[StorageError, LoadJobStatus]
}

/**
 * Executes one openCypher statement with parameters (a JSON object). This is the adapter seam
 * behind the read port; runtime code never receives it directly. It does no checking of its own:
 * `scholarchain.storage.graph.AllowlistedGraphReader` is the only caller and guarantees that only
 * allowlisted read templates reach it.
 */
trait OpenCypherExecutor {
  def execute(query: String, parameters: ujson.Obj): Either[StorageError, ujson.Value]
}

/** A typed value for a template parameter. Values travel only as query parameters. */
sealed trait QueryParam

object QueryParam {
  final case class Text(value: String) extends QueryParam
  final case class Integer(value: Long) extends QueryParam
}

/** Why a read was refused or failed. */
sealed trait GraphReadError {
  def message: String
}

object GraphReadError {

  /** The template is not on the allowlist (or its text differs from the allowlisted text). */
  final case class UnknownTemplate(message: String) extends GraphReadError

  /** A parameter is missing, unexpected, of the wrong type, or outside its configured bound. */
  final case class InvalidParameters(message: String) extends GraphReadError

  /** The store failed, or returned a result that breaks the template's bound. */
  final case class Store(error: StorageError) extends GraphReadError {
    def message: String = error.describe
  }
}

/**
 * The read-only graph port for runtime services. It runs only allowlisted, parameterized read
 * templates (see `scholarchain.storage.graph.ReadTemplates`); there is no way to submit query text.
 * Result rows are JSON objects keyed by the template's RETURN aliases.
 *
 * Typed reads, whose results storage decodes from the store format, are inherited:
 * [[ResearcherCandidateReadPort.researcherCandidatesByName]] (template
 * `researcher-candidates-by-name`).
 */
trait GraphReadPort extends ResearcherCandidateReadPort {
  def read(
      templateId: String,
      parameters: Map[String, QueryParam]
  ): Either[GraphReadError, Vector[ujson.Obj]]
}
