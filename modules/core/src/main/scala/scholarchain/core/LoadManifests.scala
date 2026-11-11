package scholarchain.core

import upickle.default.{macroRW, readwriter, ReadWriter}

import SortedKeyCodecs._

/**
 * The store a load manifest describes. The token is the manifest file name stem
 * (`_reports/load-manifests/<token>.json`).
 */
sealed abstract class LoadTarget(val wire: String) extends WireToken
object LoadTarget extends WireEnum[LoadTarget]("LoadTarget") {
  case object Neptune extends LoadTarget("neptune")
  case object DynamoDb extends LoadTarget("dynamodb")
  case object S3Vectors extends LoadTarget("s3-vectors")
  case object S3 extends LoadTarget("s3")
  val values: Vector[LoadTarget] = Vector(Neptune, DynamoDb, S3Vectors, S3)
}

/** One data file of an exported table: path relative to the run directory, length, content hash. */
final case class ExportFile(path: String, bytes: Long, sha256: String)

object ExportFile {
  implicit val rw: ReadWriter[ExportFile] = macroRW

  implicit val validator: Validator[ExportFile] = Validator.instance[ExportFile] { (f, path) =>
    import Checks._
    LoadManifestChecks.relativePath(s"$path.path", f.path) ++
      atLeast(s"$path.bytes", f.bytes, 0L) ++
      (if (f.sha256 eq null) present(s"$path.sha256", f.sha256)
       else contentHash(s"$path.sha256", Some(f.sha256)))
  }
}

/** One column of an exported table: name and Spark SQL type (`DataType.simpleString`). */
final case class ExportColumn(name: String, @upickle.implicits.key("type") columnType: String)

object ExportColumn {
  implicit val rw: ReadWriter[ExportColumn] = macroRW

  implicit val validator: Validator[ExportColumn] = Validator.instance[ExportColumn] { (c, path) =>
    import Checks._
    nonEmpty(s"$path.name", c.name) ++ nonEmpty(s"$path.type", c.columnType)
  }
}

/**
 * The JSON Lines copy of an exported Parquet table (load manifest v2, field `jsonLines` of the
 * table). It holds the same rows as its Parquet sibling, so it has no schema, key, or mapping
 * fields of its own: the sibling's `columns`, `keyColumns`, `partitionColumn`, and mapping fields
 * apply.
 *
 * File format (`format` = `jsonl`): UTF-8 without a byte order mark, one JSON object per row, each
 * line ended by `\n`, no compression. Each object has one member per column of the sibling's
 * `columns` (the partition column included), keyed by column name; a null value is written as an
 * explicit JSON `null`; a struct is a nested object keyed by field name; an array is a JSON array;
 * numbers and booleans are JSON numbers and booleans. These are documented writer obligations; core
 * does not read data files.
 *
 * Wire fields, in order: `format`, `path`, `rows`, `rowsByWindow`, `fileCount`, `bytes`,
 * `checksum`, `files` (same meanings as in [[ExportTable]]).
 *
 * Rules checked by [[ExportTable]]'s validator, against the sibling:
 *
 *   - `format` is one of [[JsonLinesCopy.SupportedFormats]].
 *   - `path` is a relative path that is neither the sibling's path nor inside it, nor contains it.
 *   - `rows` and `rowsByWindow` equal the sibling's (same rows, same windows).
 *   - the files are the copy's own: `fileCount`, `bytes`, `checksum` ([[ExportTable.checksumOf]]),
 *     strictly ascending paths, valid sizes and hashes, at least one file when there are rows.
 *   - partitioned by window like the sibling: every file is
 *     `<path>/<partitionColumn>=<window>/<name>` (`<name>` has no `/`) with `<window>` a key of
 *     `rowsByWindow`, and every window with rows has at least one file.
 */
final case class JsonLinesCopy(
    format: String,
    path: String,
    rows: Long,
    rowsByWindow: Map[String, Long],
    fileCount: Long,
    bytes: Long,
    checksum: String,
    files: Vector[ExportFile]
)

object JsonLinesCopy {
  implicit val rw: ReadWriter[JsonLinesCopy] = macroRW

  val Format: String = "jsonl"
  val SupportedFormats: Set[String] = Set(Format)

  /** Builds a copy description whose counts and checksum are derived from `files`. */
  def of(
      path: String,
      rows: Long,
      rowsByWindow: Map[String, Long],
      files: Vector[ExportFile]
  ): JsonLinesCopy =
    JsonLinesCopy(
      Format,
      path,
      rows,
      rowsByWindow,
      files.size.toLong,
      files.map(_.bytes).sum,
      ExportTable.checksumOf(files),
      files
    )
}

/**
 * The description of one exported Parquet table, as Spark job 11 writes it (one JSON object; the
 * mapping types below add their target-specific fields to the same object).
 *
 * `jsonLines` (load manifest v2 only) describes the table's [[JsonLinesCopy]]; it is the last table
 * field, written after `files` and before the mapping's own fields. A v1 manifest has no copies; in
 * a v2 manifest every table has one (checked by the manifest, see [[LoadManifest]]).
 *
 * Rules checked by the validator (a manifest additionally checks every `rowsByWindow` key against
 * its `windows`):
 *
 *   - `table`, `partitionColumn` are non-empty; `path` is a relative path (no leading `/`, no `.`
 *     or `..` segment, no empty segment, no backslash); `format` is one of
 *     [[ExportTable.SupportedFormats]].
 *   - `keyColumns` is a non-empty list of distinct, non-empty names; `columns` is a non-empty list
 *     of distinct names, and it contains every key column and the partition column.
 *   - `rows`, `duplicateKeys`, `fileCount`, `bytes`, and every `rowsByWindow` value are at least 0;
 *     `rows` is the sum of `rowsByWindow`.
 *   - a table that declares `uniqueKey = true` has `duplicateKeys = 0`.
 *   - `fileCount` is the number of files and `bytes` their total length; file paths are strictly
 *     ascending and lie under `path/`; a table with rows has at least one file.
 *   - `checksum` is [[ExportTable.checksumOf]](files).
 *   - `jsonLines`, when present, satisfies the [[JsonLinesCopy]] rules against this table.
 */
final case class ExportTable(
    table: String,
    path: String,
    format: String,
    partitionColumn: String,
    keyColumns: Vector[String],
    uniqueKey: Boolean,
    rows: Long,
    rowsByWindow: Map[String, Long],
    duplicateKeys: Long,
    columns: Vector[ExportColumn],
    fileCount: Long,
    bytes: Long,
    checksum: String,
    files: Vector[ExportFile],
    jsonLines: Option[JsonLinesCopy] = None
) {
  def columnNames: Vector[String] =
    if (columns eq null) Vector.empty else columns.filter(_ ne null).map(_.name)
}

object ExportTable {
  implicit val rw: ReadWriter[ExportTable] = macroRW

  val SupportedFormats: Set[String] = Set("parquet")

  /**
   * The table checksum: [[Sha256.contentHash]] of one `path bytes sha256` line per file, in the
   * given (ascending path) order, joined by `\n`. A table without files has the hash of "".
   */
  def checksumOf(files: Vector[ExportFile]): String =
    Sha256.contentHash(files.map(f => s"${f.path} ${f.bytes} ${f.sha256}").mkString("\n"))

  implicit val validator: Validator[ExportTable] = Validator.instance[ExportTable] { (t, path) =>
    import Checks._
    val columnNames = t.columnNames
    val keyChecks =
      if (t.keyColumns eq null) present(s"$path.keyColumns", t.keyColumns)
      else
        when(t.keyColumns.isEmpty)(
          error(s"$path.keyColumns", ValidationCode.InvalidValue, "a table needs key columns")
        ) ++
          each(s"$path.keyColumns", t.keyColumns)((k, p) => nonEmpty(p, k)) ++
          distinct(s"$path.keyColumns", t.keyColumns) ++
          LoadManifestChecks.columnsIn(s"$path.keyColumns", t.keyColumns, columnNames)
    val columnChecks =
      if (t.columns eq null) present(s"$path.columns", t.columns)
      else
        when(t.columns.isEmpty)(
          error(s"$path.columns", ValidationCode.InvalidValue, "a table needs a column schema")
        ) ++
          each(s"$path.columns", t.columns)((c, p) => nested(p, c)) ++
          distinct(s"$path.columns", columnNames)
    val windowCountChecks =
      if (t.rowsByWindow eq null) present(s"$path.rowsByWindow", t.rowsByWindow)
      else
        t.rowsByWindow.toVector.sortBy(_._1).flatMap { case (w, n) =>
          nonEmpty(s"$path.rowsByWindow.<key>", w) ++ atLeast(s"$path.rowsByWindow.$w", n, 0L)
        } ++
          when(t.rowsByWindow.values.sum != t.rows)(
            error(
              s"$path.rows",
              ValidationCode.InvalidValue,
              s"rows ${t.rows} != sum of rowsByWindow ${t.rowsByWindow.values.sum}"
            )
          )
    val fileChecks =
      LoadManifestChecks.fileList(path, t.path, t.rows, t.files, t.fileCount, t.bytes, t.checksum)
    val copyChecks =
      if (t.jsonLines eq null) present(s"$path.jsonLines", t.jsonLines)
      else t.jsonLines.fold(none)(c => LoadManifestChecks.jsonLinesCopy(s"$path.jsonLines", c, t))
    nonEmpty(s"$path.table", t.table) ++
      LoadManifestChecks.relativePath(s"$path.path", t.path) ++
      (if (t.format eq null) present(s"$path.format", t.format)
       else
         when(!SupportedFormats.contains(t.format))(
           error(s"$path.format", ValidationCode.InvalidValue, s"unsupported format '${t.format}'")
         )) ++
      nonEmpty(s"$path.partitionColumn", t.partitionColumn) ++
      when(t.partitionColumn ne null)(
        LoadManifestChecks.columnsIn(
          s"$path.partitionColumn",
          Vector(t.partitionColumn),
          columnNames
        )
      ) ++
      keyChecks ++
      atLeast(s"$path.rows", t.rows, 0L) ++
      windowCountChecks ++
      atLeast(s"$path.duplicateKeys", t.duplicateKeys, 0L) ++
      when(t.uniqueKey && t.duplicateKeys > 0)(
        error(
          s"$path.duplicateKeys",
          ValidationCode.InvalidValue,
          s"${t.duplicateKeys} duplicate keys in a table that declares a unique key"
        )
      ) ++
      columnChecks ++
      atLeast(s"$path.fileCount", t.fileCount, 0L) ++
      atLeast(s"$path.bytes", t.bytes, 0L) ++
      fileChecks ++
      copyChecks
  }
}

/** A Neptune node mapping: one node of `nodeType` per row, ID and label from the named columns. */
final case class NeptuneNodeMapping(
    table: ExportTable,
    nodeType: NodeType,
    idColumn: String,
    labelColumn: String
)

object NeptuneNodeMapping {
  final private case class Fields(nodeType: NodeType, idColumn: String, labelColumn: String)
  private object Fields { implicit val rw: ReadWriter[Fields] = macroRW }

  implicit val rw: ReadWriter[NeptuneNodeMapping] =
    LoadManifestChecks.mergedWithTable[NeptuneNodeMapping, Fields](
      Set("nodeType", "idColumn", "labelColumn"),
      m => (m.table, Fields(m.nodeType, m.idColumn, m.labelColumn)),
      (t, f) => NeptuneNodeMapping(t, f.nodeType, f.idColumn, f.labelColumn)
    )

  implicit val validator: Validator[NeptuneNodeMapping] = Validator.instance[NeptuneNodeMapping] {
    (m, path) =>
      import Checks._
      LoadManifestChecks.mappedTable(path, m.table) ++
        present(s"$path.nodeType", m.nodeType) ++
        LoadManifestChecks.column(s"$path.idColumn", m.idColumn, m.table) ++
        LoadManifestChecks.column(s"$path.labelColumn", m.labelColumn, m.table)
  }
}

/**
 * A Neptune edge mapping: one edge of `edgeType` per row (restricted by `rowFilter`, a Spark SQL
 * predicate, when present) from `fromColumn` to `toColumn`. GraphEdge IDs are derived by the loader
 * with [[GraphEdgeId.of]] from the edge type, the endpoints, the policy version (column
 * `policyVersionColumn`, a top-level column or a dotted path into a struct column), and the source
 * evidence (column `sourceEvidenceColumn`). `propertyColumns` are copied as edge properties.
 */
final case class NeptuneEdgeMapping(
    table: ExportTable,
    edgeType: EdgeType,
    fromColumn: String,
    toColumn: String,
    rowFilter: Option[String] = None,
    sourceEvidenceColumn: String,
    policyVersionColumn: Option[String] = None,
    propertyColumns: Option[Vector[String]] = None
)

object NeptuneEdgeMapping {
  final private case class Fields(
      edgeType: EdgeType,
      fromColumn: String,
      toColumn: String,
      rowFilter: Option[String] = None,
      sourceEvidenceColumn: String,
      policyVersionColumn: Option[String] = None,
      propertyColumns: Option[Vector[String]] = None
  )
  private object Fields { implicit val rw: ReadWriter[Fields] = macroRW }

  implicit val rw: ReadWriter[NeptuneEdgeMapping] =
    LoadManifestChecks.mergedWithTable[NeptuneEdgeMapping, Fields](
      Set(
        "edgeType",
        "fromColumn",
        "toColumn",
        "rowFilter",
        "sourceEvidenceColumn",
        "policyVersionColumn",
        "propertyColumns"
      ),
      m =>
        (
          m.table,
          Fields(
            m.edgeType,
            m.fromColumn,
            m.toColumn,
            m.rowFilter,
            m.sourceEvidenceColumn,
            m.policyVersionColumn,
            m.propertyColumns
          )
        ),
      (t, f) =>
        NeptuneEdgeMapping(
          t,
          f.edgeType,
          f.fromColumn,
          f.toColumn,
          f.rowFilter,
          f.sourceEvidenceColumn,
          f.policyVersionColumn,
          f.propertyColumns
        )
    )

  implicit val validator: Validator[NeptuneEdgeMapping] = Validator.instance[NeptuneEdgeMapping] {
    (m, path) =>
      import Checks._
      val policyChecks =
        if (m.policyVersionColumn eq null)
          present(s"$path.policyVersionColumn", m.policyVersionColumn)
        else
          m.policyVersionColumn.fold(none)(c =>
            nonEmpty(s"$path.policyVersionColumn", c) match {
              case e if e.nonEmpty => e
              case _ =>
                LoadManifestChecks.column(
                  s"$path.policyVersionColumn",
                  c.takeWhile(_ != '.'),
                  m.table
                )
            }
          )
      val propertyChecks =
        if (m.propertyColumns eq null) present(s"$path.propertyColumns", m.propertyColumns)
        else
          m.propertyColumns.fold(none)(cs =>
            if (cs eq null) present(s"$path.propertyColumns", cs)
            else
              when(cs.isEmpty)(
                error(s"$path.propertyColumns", ValidationCode.InvalidValue, "empty when present")
              ) ++
                each(s"$path.propertyColumns", cs)((c, p) =>
                  LoadManifestChecks.column(p, c, m.table)
                ) ++
                distinct(s"$path.propertyColumns", cs)
          )
      LoadManifestChecks.mappedTable(path, m.table) ++
        present(s"$path.edgeType", m.edgeType) ++
        LoadManifestChecks.column(s"$path.fromColumn", m.fromColumn, m.table) ++
        LoadManifestChecks.column(s"$path.toColumn", m.toColumn, m.table) ++
        optionalNonEmpty(s"$path.rowFilter", m.rowFilter) ++
        LoadManifestChecks.column(s"$path.sourceEvidenceColumn", m.sourceEvidenceColumn, m.table) ++
        policyChecks ++
        propertyChecks
  }
}

/** Researcher (or other node) properties: columns of `table` attached to the node in `idColumn`. */
final case class NeptuneNodePropertyMapping(
    table: ExportTable,
    nodeType: NodeType,
    idColumn: String
)

object NeptuneNodePropertyMapping {
  final private case class Fields(nodeType: NodeType, idColumn: String)
  private object Fields { implicit val rw: ReadWriter[Fields] = macroRW }

  implicit val rw: ReadWriter[NeptuneNodePropertyMapping] =
    LoadManifestChecks.mergedWithTable[NeptuneNodePropertyMapping, Fields](
      Set("nodeType", "idColumn"),
      m => (m.table, Fields(m.nodeType, m.idColumn)),
      (t, f) => NeptuneNodePropertyMapping(t, f.nodeType, f.idColumn)
    )

  implicit val validator: Validator[NeptuneNodePropertyMapping] =
    Validator.instance[NeptuneNodePropertyMapping] { (m, path) =>
      import Checks._
      LoadManifestChecks.mappedTable(path, m.table) ++
        present(s"$path.nodeType", m.nodeType) ++
        LoadManifestChecks.column(s"$path.idColumn", m.idColumn, m.table)
    }
}

/**
 * A suggested DynamoDB item key for a table: partition key and sort key columns.
 *
 * `duplicateItemKeys` (load manifest v2 only, required there) is the writer's count over the whole
 * table (all windows) of rows minus distinct (`partitionKeyColumn`, `sortKeyColumn`) value pairs.
 * It must be 0: two rows with one item key would overwrite each other in the store. (The table's
 * `duplicateKeys` counts its `keyColumns` within each window, which does not prove item-key
 * uniqueness.)
 */
final case class DynamoDbItemMapping(
    table: ExportTable,
    partitionKeyColumn: String,
    sortKeyColumn: String,
    duplicateItemKeys: Option[Long] = None
)

object DynamoDbItemMapping {
  final private case class Fields(
      partitionKeyColumn: String,
      sortKeyColumn: String,
      duplicateItemKeys: Option[Long] = None
  )
  private object Fields { implicit val rw: ReadWriter[Fields] = macroRW }

  implicit val rw: ReadWriter[DynamoDbItemMapping] =
    LoadManifestChecks.mergedWithTable[DynamoDbItemMapping, Fields](
      Set("partitionKeyColumn", "sortKeyColumn", "duplicateItemKeys"),
      m => (m.table, Fields(m.partitionKeyColumn, m.sortKeyColumn, m.duplicateItemKeys)),
      (t, f) => DynamoDbItemMapping(t, f.partitionKeyColumn, f.sortKeyColumn, f.duplicateItemKeys)
    )

  implicit val validator: Validator[DynamoDbItemMapping] = Validator.instance[DynamoDbItemMapping] {
    (m, path) =>
      import Checks._
      val duplicateChecks =
        if (m.duplicateItemKeys eq null) present(s"$path.duplicateItemKeys", m.duplicateItemKeys)
        else
          m.duplicateItemKeys.fold(none)(n =>
            atLeast(s"$path.duplicateItemKeys", n, 0L) ++
              when(n > 0)(
                error(
                  s"$path.duplicateItemKeys",
                  ValidationCode.InvalidValue,
                  s"$n rows share an item key (${m.partitionKeyColumn}, ${m.sortKeyColumn})"
                )
              )
          )
      duplicateChecks ++
        LoadManifestChecks.mappedTable(path, m.table) ++
        LoadManifestChecks.column(s"$path.partitionKeyColumn", m.partitionKeyColumn, m.table) ++
        LoadManifestChecks.column(s"$path.sortKeyColumn", m.sortKeyColumn, m.table) ++
        when(
          (m.partitionKeyColumn ne null) && m.partitionKeyColumn == m.sortKeyColumn
        )(
          error(
            s"$path.sortKeyColumn",
            ValidationCode.InvalidValue,
            "sort key column equals the partition key column"
          )
        )
  }
}

/**
 * An S3 Vectors mapping: one vector per row, keyed by `vectorKeyColumn`, embedded from
 * `contentColumn` (structured facts; rendering belongs to the RAG stage), with `metadataColumns`.
 */
final case class VectorMapping(
    table: ExportTable,
    vectorKeyColumn: String,
    contentColumn: String,
    metadataColumns: Vector[String]
)

object VectorMapping {
  final private case class Fields(
      vectorKeyColumn: String,
      contentColumn: String,
      metadataColumns: Vector[String]
  )
  private object Fields { implicit val rw: ReadWriter[Fields] = macroRW }

  implicit val rw: ReadWriter[VectorMapping] =
    LoadManifestChecks.mergedWithTable[VectorMapping, Fields](
      Set("vectorKeyColumn", "contentColumn", "metadataColumns"),
      m => (m.table, Fields(m.vectorKeyColumn, m.contentColumn, m.metadataColumns)),
      (t, f) => VectorMapping(t, f.vectorKeyColumn, f.contentColumn, f.metadataColumns)
    )

  implicit val validator: Validator[VectorMapping] = Validator.instance[VectorMapping] {
    (m, path) =>
      import Checks._
      LoadManifestChecks.mappedTable(path, m.table) ++
        LoadManifestChecks.column(s"$path.vectorKeyColumn", m.vectorKeyColumn, m.table) ++
        LoadManifestChecks.column(s"$path.contentColumn", m.contentColumn, m.table) ++
        each(s"$path.metadataColumns", m.metadataColumns)((c, p) =>
          LoadManifestChecks.column(p, c, m.table)
        ) ++
        distinct(s"$path.metadataColumns", m.metadataColumns)
  }
}

/** An ordinary S3 object mapping: the table is copied as is. It has no target-specific fields. */
final case class S3ObjectMapping(table: ExportTable)

object S3ObjectMapping {
  final private case class Fields()
  private object Fields { implicit val rw: ReadWriter[Fields] = macroRW }

  implicit val rw: ReadWriter[S3ObjectMapping] =
    LoadManifestChecks.mergedWithTable[S3ObjectMapping, Fields](
      Set.empty,
      m => (m.table, Fields()),
      (t, _) => S3ObjectMapping(t)
    )

  implicit val validator: Validator[S3ObjectMapping] = Validator.instance[S3ObjectMapping] {
    (m, path) => LoadManifestChecks.mappedTable(path, m.table)
  }
}

/**
 * A load manifest, written by Spark job 11 to `_reports/load-manifests/<target>.json`, one per
 * [[LoadTarget]]. It describes exported tables for a loader; it does not name stores, capacities,
 * or credentials.
 *
 * Versions (both accepted, see [[SchemaVersions.LoadManifest]]):
 *
 *   - `spark-load-manifest-v1` (Phase 6): Parquet tables only. It must not carry the v2 fields
 *     (`jsonLines` on a table, `duplicateItemKeys` on a DynamoDB item mapping).
 *   - `spark-load-manifest-v2` (Phase 7, repair 02): every table of every group carries a
 *     [[JsonLinesCopy]] in `jsonLines`; every DynamoDB item mapping carries `duplicateItemKeys`
 *     (which must be 0); every Neptune edge mapping carries `policyVersionColumn`.
 *
 * Wire shape: identical to what Spark writes (field names, order, and JSON types): `schemaVersion`,
 * `target`, the run header (`runId`, `snapshot`, `stage`, `codeVersion`, `windows`, `runDirectory`,
 * `runManifest`, `reproductionManifest`), `note`, then the target's mapping groups. Each mapping is
 * one JSON object: the [[ExportTable]] fields followed by the mapping's target-specific fields.
 *
 * The concrete case class fixes the target: the `target` field is written from the class and, on
 * read, must name that class. A manifest that carries a mapping group of another target, or a
 * mapping entry that carries a target-specific field of another mapping kind, fails decoding.
 *
 * Provenance: the manifest does not embed a [[Provenance]] record (see [[ProvenancePolicy]]); it
 * names its run (`runId`, a `run:v1:` ID) and points at `runManifest`, the run's [[RunManifest]],
 * which carries the run's Provenance.
 *
 * Rules checked by the validator: supported schema version; `runId` is a run ID; `snapshot`,
 * `stage`, `codeVersion`, `runDirectory`, `runManifest`, `reproductionManifest`, and `note` are
 * non-empty; `windows` is a non-empty list of distinct canonical `YYYY-YYYY` labels whose start
 * year does not exceed the end year; every mapping group is non-empty, names distinct tables, and
 * every table is valid ([[ExportTable]]) with `rowsByWindow` keys among `windows`; every column a
 * mapping names exists in its table's columns; entries that name the same table describe it
 * identically; a JSON Lines copy path overlaps no other table's Parquet or copy path; and the
 * version rules above.
 */
@upickle.implicits.key("target")
sealed trait LoadManifest {
  def schemaVersion: String
  def target: LoadTarget
  def runId: String
  def snapshot: String
  def stage: String
  def codeVersion: String
  def windows: Vector[String]
  def runDirectory: String
  def runManifest: String
  def reproductionManifest: String
  def note: String

  /** Every table described by the manifest, in group order (a table may appear in two groups). */
  def tables: Vector[ExportTable]
}

@upickle.implicits.key("neptune")
final case class NeptuneLoadManifest(
    schemaVersion: String,
    runId: String,
    snapshot: String,
    stage: String,
    codeVersion: String,
    windows: Vector[String],
    runDirectory: String,
    runManifest: String,
    reproductionManifest: String,
    note: String,
    nodes: Vector[NeptuneNodeMapping],
    edges: Vector[NeptuneEdgeMapping],
    nodeProperties: Vector[NeptuneNodePropertyMapping]
) extends LoadManifest {
  def target: LoadTarget = LoadTarget.Neptune
  def tables: Vector[ExportTable] =
    LoadManifestChecks.tablesOf(nodes)(_.table) ++ LoadManifestChecks.tablesOf(edges)(_.table) ++
      LoadManifestChecks.tablesOf(nodeProperties)(_.table)
}

object NeptuneLoadManifest {
  private val fields: ReadWriter[NeptuneLoadManifest] = macroRW

  implicit val rw: ReadWriter[NeptuneLoadManifest] =
    LoadManifestChecks.tagged(LoadTarget.Neptune, Set("nodes", "edges", "nodeProperties"), fields)

  implicit val validator: Validator[NeptuneLoadManifest] =
    Validator.instance[NeptuneLoadManifest] { (m, path) =>
      LoadManifestChecks.header(m, path) ++
        LoadManifestChecks.tableRules(
          m,
          path,
          Vector(
            "nodes" -> LoadManifestChecks.entryTables(m.nodes)(_.table),
            "edges" -> LoadManifestChecks.entryTables(m.edges)(_.table),
            "nodeProperties" -> LoadManifestChecks.entryTables(m.nodeProperties)(_.table)
          )
        ) ++
        LoadManifestChecks.v2Required(m, s"$path.edges", m.edges, "policyVersionColumn")(e =>
          (e.policyVersionColumn ne null) && e.policyVersionColumn.isDefined
        ) ++
        LoadManifestChecks.group(s"$path.nodes", m.nodes, m.windows)(_.table) ++
        LoadManifestChecks.group(s"$path.edges", m.edges, m.windows)(_.table) ++
        LoadManifestChecks.group(s"$path.nodeProperties", m.nodeProperties, m.windows)(_.table)
    }
}

@upickle.implicits.key("dynamodb")
final case class DynamoDbLoadManifest(
    schemaVersion: String,
    runId: String,
    snapshot: String,
    stage: String,
    codeVersion: String,
    windows: Vector[String],
    runDirectory: String,
    runManifest: String,
    reproductionManifest: String,
    note: String,
    items: Vector[DynamoDbItemMapping]
) extends LoadManifest {
  def target: LoadTarget = LoadTarget.DynamoDb
  def tables: Vector[ExportTable] = LoadManifestChecks.tablesOf(items)(_.table)
}

object DynamoDbLoadManifest {
  private val fields: ReadWriter[DynamoDbLoadManifest] = macroRW

  implicit val rw: ReadWriter[DynamoDbLoadManifest] =
    LoadManifestChecks.tagged(LoadTarget.DynamoDb, Set("items"), fields)

  implicit val validator: Validator[DynamoDbLoadManifest] =
    Validator.instance[DynamoDbLoadManifest] { (m, path) =>
      LoadManifestChecks.header(m, path) ++
        LoadManifestChecks.tableRules(
          m,
          path,
          Vector("items" -> LoadManifestChecks.entryTables(m.items)(_.table))
        ) ++
        LoadManifestChecks.v2Field(m, s"$path.items", m.items, "duplicateItemKeys")(i =>
          (i.duplicateItemKeys ne null) && i.duplicateItemKeys.isDefined
        ) ++
        LoadManifestChecks.group(s"$path.items", m.items, m.windows)(_.table)
    }
}

@upickle.implicits.key("s3-vectors")
final case class S3VectorsLoadManifest(
    schemaVersion: String,
    runId: String,
    snapshot: String,
    stage: String,
    codeVersion: String,
    windows: Vector[String],
    runDirectory: String,
    runManifest: String,
    reproductionManifest: String,
    note: String,
    vectors: Vector[VectorMapping]
) extends LoadManifest {
  def target: LoadTarget = LoadTarget.S3Vectors
  def tables: Vector[ExportTable] = LoadManifestChecks.tablesOf(vectors)(_.table)
}

object S3VectorsLoadManifest {
  private val fields: ReadWriter[S3VectorsLoadManifest] = macroRW

  implicit val rw: ReadWriter[S3VectorsLoadManifest] =
    LoadManifestChecks.tagged(LoadTarget.S3Vectors, Set("vectors"), fields)

  implicit val validator: Validator[S3VectorsLoadManifest] =
    Validator.instance[S3VectorsLoadManifest] { (m, path) =>
      LoadManifestChecks.header(m, path) ++
        LoadManifestChecks.tableRules(
          m,
          path,
          Vector("vectors" -> LoadManifestChecks.entryTables(m.vectors)(_.table))
        ) ++
        LoadManifestChecks.group(s"$path.vectors", m.vectors, m.windows)(_.table)
    }
}

@upickle.implicits.key("s3")
final case class S3LoadManifest(
    schemaVersion: String,
    runId: String,
    snapshot: String,
    stage: String,
    codeVersion: String,
    windows: Vector[String],
    runDirectory: String,
    runManifest: String,
    reproductionManifest: String,
    note: String,
    objects: Vector[S3ObjectMapping]
) extends LoadManifest {
  def target: LoadTarget = LoadTarget.S3
  def tables: Vector[ExportTable] = LoadManifestChecks.tablesOf(objects)(_.table)
}

object S3LoadManifest {
  private val fields: ReadWriter[S3LoadManifest] = macroRW

  implicit val rw: ReadWriter[S3LoadManifest] =
    LoadManifestChecks.tagged(LoadTarget.S3, Set("objects"), fields)

  implicit val validator: Validator[S3LoadManifest] =
    Validator.instance[S3LoadManifest] { (m, path) =>
      LoadManifestChecks.header(m, path) ++
        LoadManifestChecks.tableRules(
          m,
          path,
          Vector("objects" -> LoadManifestChecks.entryTables(m.objects)(_.table))
        ) ++
        LoadManifestChecks.group(s"$path.objects", m.objects, m.windows)(_.table)
    }
}

object LoadManifest {

  /** Reads any of the four manifests, dispatching on the `target` field. */
  implicit val rw: ReadWriter[LoadManifest] =
    readwriter[ujson.Value].bimap[LoadManifest](
      {
        case null                     => ujson.Null
        case m: NeptuneLoadManifest   => upickle.default.writeJs(m)(NeptuneLoadManifest.rw)
        case m: DynamoDbLoadManifest  => upickle.default.writeJs(m)(DynamoDbLoadManifest.rw)
        case m: S3VectorsLoadManifest => upickle.default.writeJs(m)(S3VectorsLoadManifest.rw)
        case m: S3LoadManifest        => upickle.default.writeJs(m)(S3LoadManifest.rw)
      },
      {
        case ujson.Null => null
        case js =>
          val target = js.obj.get("target") match {
            case Some(ujson.Str(t)) =>
              LoadTarget
                .fromWire(t)
                .getOrElse(throw new IllegalArgumentException(s"unknown load target: $t"))
            case _ => throw new IllegalArgumentException("load manifest target is missing")
          }
          target match {
            case LoadTarget.Neptune   => upickle.default.read[NeptuneLoadManifest](js)
            case LoadTarget.DynamoDb  => upickle.default.read[DynamoDbLoadManifest](js)
            case LoadTarget.S3Vectors => upickle.default.read[S3VectorsLoadManifest](js)
            case LoadTarget.S3        => upickle.default.read[S3LoadManifest](js)
          }
      }
    )

  implicit val validator: Validator[LoadManifest] = Validator.instance[LoadManifest] { (m, path) =>
    m match {
      case x: NeptuneLoadManifest   => NeptuneLoadManifest.validator.errorsAt(x, path)
      case x: DynamoDbLoadManifest  => DynamoDbLoadManifest.validator.errorsAt(x, path)
      case x: S3VectorsLoadManifest => S3VectorsLoadManifest.validator.errorsAt(x, path)
      case x: S3LoadManifest        => S3LoadManifest.validator.errorsAt(x, path)
    }
  }

  /** The manifest file of a target, relative to the run directory. */
  def relativePath(target: LoadTarget): String = s"_reports/load-manifests/${target.wire}.json"
}

/** Shared codecs and checks of the load manifest and reproduction manifest contracts. */
object LoadManifestChecks {
  import Checks._

  /** Every target-specific mapping field, of any mapping kind. */
  val MappingFieldNames: Set[String] = Set(
    "nodeType",
    "idColumn",
    "labelColumn",
    "edgeType",
    "fromColumn",
    "toColumn",
    "rowFilter",
    "sourceEvidenceColumn",
    "policyVersionColumn",
    "propertyColumns",
    "partitionKeyColumn",
    "sortKeyColumn",
    "duplicateItemKeys",
    "vectorKeyColumn",
    "contentColumn",
    "metadataColumns"
  )

  /** Every mapping group field, of any target. */
  val GroupFieldNames: Set[String] =
    Set("nodes", "edges", "nodeProperties", "items", "vectors", "objects")

  /**
   * A codec that writes the [[ExportTable]] fields and then the mapping's own fields into one JSON
   * object, and reads both from that object. A mapping field of another mapping kind fails
   * decoding.
   */
  def mergedWithTable[A, F](
      own: Set[String],
      split: A => (ExportTable, F),
      join: (ExportTable, F) => A
  )(implicit fieldsRw: ReadWriter[F]): ReadWriter[A] = {
    val foreign = MappingFieldNames -- own
    readwriter[ujson.Value].bimap[A](
      a =>
        if (a.asInstanceOf[AnyRef] eq null) ujson.Null
        else {
          val (table, fields) = split(a)
          val out = ujson.Obj()
          if (table ne null)
            upickle.default.writeJs(table).obj.foreach { case (k, v) => out(k) = v }
          upickle.default.writeJs(fields).obj.foreach { case (k, v) => out(k) = v }
          out
        },
      {
        case ujson.Null => null.asInstanceOf[A]
        case js =>
          val wrong = js.obj.keys.filter(foreign.contains).toVector.sorted
          if (wrong.nonEmpty)
            throw new IllegalArgumentException(
              s"mapping carries fields of another mapping kind: ${wrong.mkString(", ")}"
            )
          join(upickle.default.read[ExportTable](js), upickle.default.read[F](js))
      }
    )
  }

  /**
   * A manifest codec that writes `schemaVersion`, then `target`, then the remaining fields, and on
   * read requires `target` to be `target` and rejects mapping groups of other targets.
   *
   * `fields` is the case class's macro codec. uPickle tags members of a sealed hierarchy; the
   * `@key("target")` annotation on [[LoadManifest]] and the `@key(<token>)` annotation on each case
   * class make that tag exactly Spark's `"target": "<token>"` field, on both Scala builds.
   */
  def tagged[A](target: LoadTarget, groups: Set[String], fields: ReadWriter[A]): ReadWriter[A] = {
    val foreign = GroupFieldNames -- groups
    readwriter[ujson.Value].bimap[A](
      a =>
        if (a.asInstanceOf[AnyRef] eq null) ujson.Null
        else {
          val body = upickle.default.writeJs(a)(fields).obj
          val out = ujson.Obj()
          body.get("schemaVersion").foreach(v => out("schemaVersion") = v)
          out("target") = ujson.Str(target.wire)
          body.foreach { case (k, v) =>
            if (k != "schemaVersion" && k != "target") out(k) = v
          }
          out
        },
      {
        case ujson.Null => null.asInstanceOf[A]
        case js =>
          js.obj.get("target") match {
            case Some(ujson.Str(t)) if t == target.wire => ()
            case Some(other) =>
              throw new IllegalArgumentException(
                s"target ${ujson.write(other)} does not match the ${target.wire} manifest"
              )
            case None => throw new IllegalArgumentException("load manifest target is missing")
          }
          val wrong = js.obj.keys.filter(foreign.contains).toVector.sorted
          if (wrong.nonEmpty)
            throw new IllegalArgumentException(
              s"${target.wire} manifest carries mapping groups of another target: " +
                wrong.mkString(", ")
            )
          upickle.default.read[A](js)(fields)
      }
    )
  }

  def tablesOf[M](group: Vector[M])(table: M => ExportTable): Vector[ExportTable] =
    if (group eq null) Vector.empty else group.filter(_ != null).map(table).filter(_ ne null)

  /** The table of every entry of a group, by entry index (null for a null entry or table). */
  def entryTables[M](group: Vector[M])(table: M => ExportTable): Vector[ExportTable] =
    if (group eq null) Vector.empty else group.map(e => if (e == null) null else table(e))

  /** True when the manifest declares the load manifest version that carries JSON Lines copies. */
  def isV2(m: LoadManifest): Boolean = m.schemaVersion == SchemaVersions.LoadManifestV2

  /** True when the manifest declares the Phase 6 version, which has no v2 fields. */
  def isV1(m: LoadManifest): Boolean = m.schemaVersion == SchemaVersions.LoadManifestV1

  /** True when one relative path equals the other or one lies under the other. */
  def pathsOverlap(a: String, b: String): Boolean =
    a == b || a.startsWith(b + "/") || b.startsWith(a + "/")

  /**
   * The file list of a table or of a JSON Lines copy at `path`: valid files in strictly ascending
   * order under `root/`, `fileCount` and `bytes` agree with them, at least one file when there are
   * rows, and `checksum` is [[ExportTable.checksumOf]] of them.
   */
  def fileList(
      path: String,
      root: String,
      rows: Long,
      files: Vector[ExportFile],
      fileCount: Long,
      bytes: Long,
      checksum: String
  ): Errors =
    if (files eq null) present(s"$path.files", files)
    else {
      val valid = files.forall(f => (f ne null) && (f.path ne null))
      each(s"$path.files", files)((f, p) => nested(p, f)) ++
        when(valid)(strictlyAscending(s"$path.files", files.map(_.path))) ++
        when(valid && (root ne null))(
          files.zipWithIndex.flatMap { case (f, i) =>
            when(!f.path.startsWith(root + "/"))(
              error(
                s"$path.files[$i].path",
                ValidationCode.InvalidValue,
                s"file '${f.path}' is not under the table path '$root/'"
              )
            )
          }
        ) ++
        when(fileCount != files.size.toLong)(
          error(
            s"$path.fileCount",
            ValidationCode.InvalidValue,
            s"fileCount $fileCount != number of files ${files.size}"
          )
        ) ++
        when(valid && bytes != files.map(_.bytes).sum)(
          error(
            s"$path.bytes",
            ValidationCode.InvalidValue,
            s"bytes $bytes != total file length ${files.map(_.bytes).sum}"
          )
        ) ++
        when(rows > 0 && files.isEmpty)(
          error(s"$path.files", ValidationCode.InvalidValue, s"$rows rows but no data file")
        ) ++
        (if (checksum eq null) present(s"$path.checksum", checksum)
         else
           contentHash(s"$path.checksum", Some(checksum)) match {
             case e if e.nonEmpty => e
             case _ =>
               when(files.forall(_ ne null) && ExportTable.checksumOf(files) != checksum)(
                 error(
                   s"$path.checksum",
                   ValidationCode.InvalidValue,
                   s"checksum '$checksum' != recomputed '${ExportTable.checksumOf(files)}'"
                 )
               )
           })
    }

  /** The [[JsonLinesCopy]] rules, checked against its Parquet sibling `t`. */
  def jsonLinesCopy(path: String, c: JsonLinesCopy, t: ExportTable): Errors =
    if (c eq null) present(path, c)
    else {
      val formatChecks =
        if (c.format eq null) present(s"$path.format", c.format)
        else
          when(!JsonLinesCopy.SupportedFormats.contains(c.format))(
            error(
              s"$path.format",
              ValidationCode.InvalidValue,
              s"unsupported JSON Lines format '${c.format}'"
            )
          )
      val pathChecks = relativePath(s"$path.path", c.path) match {
        case e if e.nonEmpty => e
        case _ =>
          when((t.path ne null) && pathsOverlap(c.path, t.path))(
            error(
              s"$path.path",
              ValidationCode.InvalidValue,
              s"the copy path '${c.path}' overlaps the Parquet table path '${t.path}'"
            )
          )
      }
      val rowChecks =
        atLeast(s"$path.rows", c.rows, 0L) ++
          when(c.rows != t.rows)(
            error(
              s"$path.rows",
              ValidationCode.InvalidValue,
              s"rows ${c.rows} != Parquet rows ${t.rows}"
            )
          ) ++
          (if (c.rowsByWindow eq null) present(s"$path.rowsByWindow", c.rowsByWindow)
           else
             when((t.rowsByWindow ne null) && c.rowsByWindow != t.rowsByWindow)(
               error(
                 s"$path.rowsByWindow",
                 ValidationCode.InvalidValue,
                 "rowsByWindow differs from the Parquet table's rowsByWindow"
               )
             ))
      val layoutChecks =
        if (
          (c.files eq null) || (c.path eq null) || (t.partitionColumn eq null) ||
          (c.rowsByWindow eq null) || c.files.exists(f => (f eq null) || (f.path eq null))
        ) none
        else {
          val prefix = s"${c.path}/${t.partitionColumn}="
          val windowOf: Vector[Option[String]] = c.files.map { f =>
            if (!f.path.startsWith(prefix)) None
            else {
              val rest = f.path.substring(prefix.length)
              val slash = rest.indexOf('/')
              if (slash <= 0 || slash == rest.length - 1 || rest.indexOf('/', slash + 1) >= 0) None
              else Some(rest.substring(0, slash))
            }
          }
          val fileErrors = windowOf.zipWithIndex.flatMap {
            case (None, i) =>
              error(
                s"$path.files[$i].path",
                ValidationCode.InvalidValue,
                s"file '${c.files(i).path}' is not <path>/${t.partitionColumn}=<window>/<name>"
              )
            case (Some(w), i) if !c.rowsByWindow.contains(w) =>
              error(
                s"$path.files[$i].path",
                ValidationCode.InvalidWindow,
                s"file '${c.files(i).path}' is in window '$w', which has no rowsByWindow entry"
              )
            case _ => none
          }
          val present = windowOf.flatten.toSet
          val missing = c.rowsByWindow.toVector.sortBy(_._1).collect {
            case (w, n) if n > 0 && !present.contains(w) => w
          }
          fileErrors ++ missing.flatMap { w =>
            error(
              s"$path.files",
              ValidationCode.InvalidValue,
              s"window '$w' has ${c.rowsByWindow(w)} rows but no JSON Lines file"
            )
          }
        }
      formatChecks ++ pathChecks ++ rowChecks ++
        atLeast(s"$path.fileCount", c.fileCount, 0L) ++
        atLeast(s"$path.bytes", c.bytes, 0L) ++
        fileList(path, c.path, c.rows, c.files, c.fileCount, c.bytes, c.checksum) ++
        layoutChecks
    }

  /**
   * Manifest-wide table rules:
   *
   *   - a table named by several entries (in one group or several) is described identically by
   *     each;
   *   - a v1 manifest has no JSON Lines copy; in a v2 manifest every table has one;
   *   - a JSON Lines copy path does not overlap the Parquet path or copy path of another table.
   *
   * `groups` lists each mapping group's field name and the table of each entry, by index.
   */
  def tableRules(
      m: LoadManifest,
      path: String,
      groups: Vector[(String, Vector[ExportTable])]
  ): Errors = {
    val entries: Vector[(String, ExportTable)] = groups.flatMap { case (g, ts) =>
      ts.zipWithIndex.collect { case (t, i) if t ne null => (s"$path.$g[$i]", t) }
    }
    val firstByName = entries
      .filter(_._2.table ne null)
      .groupBy(_._2.table)
      .map { case (n, es) => n -> es.head }
    val consistency = entries.flatMap { case (p, t) =>
      firstByName.get(t.table) match {
        case Some((firstPath, first)) if firstPath != p && first != t =>
          error(
            p,
            ValidationCode.InvalidValue,
            s"table '${t.table}' is described differently than at $firstPath"
          )
        case _ => none
      }
    }
    val presence = entries.flatMap { case (p, t) =>
      if (t.jsonLines eq null) none
      else if (isV1(m) && t.jsonLines.isDefined)
        error(
          s"$p.jsonLines",
          ValidationCode.InvalidValue,
          s"a ${SchemaVersions.LoadManifestV1} manifest has no JSON Lines copies"
        )
      else if (isV2(m) && t.jsonLines.isEmpty)
        error(
          s"$p.jsonLines",
          ValidationCode.MissingField,
          s"a ${SchemaVersions.LoadManifestV2} manifest has a JSON Lines copy of every table"
        )
      else none
    }
    val distinctTables = firstByName.values.toVector.sortBy(_._1)
    val overlaps = distinctTables.flatMap { case (p, t) =>
      t.jsonLines match {
        case Some(c) if (c ne null) && (c.path ne null) =>
          distinctTables.flatMap { case (_, other) =>
            if (other.table == t.table) none
            else {
              val otherPaths = Vector(Option(other.path)) ++
                Vector(Option(other.jsonLines).flatten.flatMap(o => Option(o).map(_.path)))
              otherPaths.flatten.filter(pathsOverlap(c.path, _)).flatMap { op =>
                error(
                  s"$p.jsonLines.path",
                  ValidationCode.InvalidValue,
                  s"the copy path '${c.path}' overlaps path '$op' of table '${other.table}'"
                )
              }
            }
          }
        case _ => none
      }
    }
    consistency ++ presence ++ overlaps
  }

  /** In a v2 manifest, every entry of the group must define `field` (an optional v1 field). */
  def v2Required[M](m: LoadManifest, path: String, entries: Vector[M], field: String)(
      defined: M => Boolean
  ): Errors =
    if (!isV2(m) || (entries eq null)) none
    else
      entries.zipWithIndex.flatMap { case (e, i) =>
        when((e != null) && !defined(e))(
          error(
            s"$path[$i].$field",
            ValidationCode.MissingField,
            s"required in a ${SchemaVersions.LoadManifestV2} manifest"
          )
        )
      }

  /** A field introduced by v2: required in a v2 manifest and absent from a v1 manifest. */
  def v2Field[M](m: LoadManifest, path: String, entries: Vector[M], field: String)(
      defined: M => Boolean
  ): Errors =
    if (entries eq null) none
    else
      v2Required(m, path, entries, field)(defined) ++
        (if (!isV1(m)) none
         else
           entries.zipWithIndex.flatMap { case (e, i) =>
             when((e != null) && defined(e))(
               error(
                 s"$path[$i].$field",
                 ValidationCode.InvalidValue,
                 s"not a ${SchemaVersions.LoadManifestV1} field"
               )
             )
           })

  /**
   * A path relative to the run directory: no leading `/`, no backslash, no empty or dot segment.
   */
  def relativePath(path: String, value: String): Errors =
    nonEmpty(path, value) match {
      case e if e.nonEmpty => e
      case _ =>
        val segments = value.split("/", -1).toVector
        when(
          value.startsWith("/") || value.contains("\\") ||
            segments.exists(s => s.isEmpty || s == "." || s == "..")
        )(error(path, ValidationCode.InvalidValue, s"not a relative path: '$value'"))
    }

  /** Each name must be one of `columns`. */
  def columnsIn(path: String, names: Vector[String], columns: Vector[String]): Errors =
    names.filter(n => (n ne null) && !columns.contains(n)).flatMap { n =>
      error(path, ValidationCode.InvalidValue, s"column '$n' is not in the table's columns")
    }

  /** A non-empty column name that exists in `table` (when the table is present). */
  def column(path: String, name: String, table: ExportTable): Errors =
    nonEmpty(path, name) match {
      case e if e.nonEmpty => e
      case _               => when(table ne null)(columnsIn(path, Vector(name), table.columnNames))
    }

  def mappedTable(path: String, table: ExportTable): Errors =
    if (table eq null) present(path, table) else ExportTable.validator.errorsAt(table, path)

  /** A canonical window label `YYYY-YYYY` whose start year does not exceed the end year. */
  def windowLabel(path: String, label: String): Errors =
    nonEmpty(path, label) match {
      case e if e.nonEmpty => e
      case _ =>
        TimeWindow.parse(label) match {
          case Left(reason) => error(path, ValidationCode.InvalidWindow, reason)
          case Right(w) =>
            when(s"${w.startYear}-${w.endYear}" != label)(
              error(
                path,
                ValidationCode.InvalidWindow,
                s"not a canonical YYYY-YYYY label: '$label'"
              )
            )
        }
    }

  def windowLabels(path: String, windows: Vector[String]): Errors =
    if (windows eq null) present(path, windows)
    else
      when(windows.isEmpty)(error(path, ValidationCode.InvalidValue, "no windows")) ++
        each(path, windows)((w, p) => windowLabel(p, w)) ++
        distinct(path, windows)

  def header(m: LoadManifest, path: String): Errors =
    schemaVersion(s"$path.schemaVersion", m.schemaVersion, SchemaVersions.LoadManifest) ++
      stableId(s"$path.runId", m.runId, Vector(IdNamespace.Run)) ++
      nonEmpty(s"$path.snapshot", m.snapshot) ++
      nonEmpty(s"$path.stage", m.stage) ++
      nonEmpty(s"$path.codeVersion", m.codeVersion) ++
      windowLabels(s"$path.windows", m.windows) ++
      nonEmpty(s"$path.runDirectory", m.runDirectory) ++
      relativePath(s"$path.runManifest", m.runManifest) ++
      relativePath(s"$path.reproductionManifest", m.reproductionManifest) ++
      nonEmpty(s"$path.note", m.note)

  /**
   * A mapping group: non-empty, distinct table names, valid entries, and `rowsByWindow` keys among
   * the manifest's windows.
   */
  def group[M](path: String, entries: Vector[M], windows: Vector[String])(
      table: M => ExportTable
  )(implicit v: Validator[M]): Errors =
    if (entries eq null) present(path, entries)
    else {
      val tables = entries.map(e => if (e == null) null else table(e))
      val names = tables.filter(_ ne null).map(_.table)
      val known = if (windows eq null) Set.empty[String] else windows.toSet
      when(entries.isEmpty)(
        error(path, ValidationCode.InvalidValue, "a mapping group must list at least one table")
      ) ++
        each(path, entries)((e, p) => v.errorsAt(e, p)) ++
        distinct(s"$path[].table", names) ++
        tables.zipWithIndex.flatMap {
          case (t, i) if (t ne null) && (t.rowsByWindow ne null) && (windows ne null) =>
            t.rowsByWindow.keys.toVector.sorted.filterNot(known.contains).flatMap { w =>
              error(
                s"$path[$i].rowsByWindow.$w",
                ValidationCode.InvalidWindow,
                s"window '$w' is not one of the manifest's windows"
              )
            }
          case _ => none
        }
    }
}
