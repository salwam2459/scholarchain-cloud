package scholarchain.storage.graph

import java.nio.charset.StandardCharsets

import scala.collection.mutable

import scholarchain.core.{EdgeType, GraphEdgeId, NodeType}

/** A Neptune openCypher CSV property type (the `:<Type>` suffix of a header column). */
sealed abstract class PropertyType(val token: String)

object PropertyType {
  case object Text extends PropertyType("String")
  case object Int32 extends PropertyType("Int")
  case object Int64 extends PropertyType("Long")
  case object Float64 extends PropertyType("Double")
  case object Bool extends PropertyType("Bool")
  val values: Vector[PropertyType] = Vector(Text, Int32, Int64, Float64, Bool)

  /**
   * The property type for a Spark SQL column type (`DataType.simpleString`). Structs, arrays, maps,
   * dates, and decimals have no mapping, so a mapping that would copy them is refused.
   */
  def ofSparkType(t: String): Option[PropertyType] = t match {
    case "string"                       => Some(Text)
    case "tinyint" | "smallint" | "int" => Some(Int32)
    case "bigint"                       => Some(Int64)
    case "float" | "double"             => Some(Float64)
    case "boolean"                      => Some(Bool)
    case _                              => None
  }
}

/** A typed property value. */
sealed trait PropertyValue {
  def propertyType: PropertyType
  def text: String
}

object PropertyValue {
  final case class Text(value: String) extends PropertyValue {
    def propertyType: PropertyType = PropertyType.Text
    def text: String = value
  }
  final case class Int32(value: Int) extends PropertyValue {
    def propertyType: PropertyType = PropertyType.Int32
    def text: String = value.toString
  }
  final case class Int64(value: Long) extends PropertyValue {
    def propertyType: PropertyType = PropertyType.Int64
    def text: String = value.toString
  }
  final case class Float64(value: Double) extends PropertyValue {
    def propertyType: PropertyType = PropertyType.Float64
    def text: String = java.lang.Double.toString(value)
  }
  final case class Bool(value: Boolean) extends PropertyValue {
    def propertyType: PropertyType = PropertyType.Bool
    def text: String = value.toString
  }
}

/**
 * One graph node as staged for Neptune. `id` is the core stable ID (the Spark output ID, never a
 * new one); `nodeType.wire` is its openCypher label.
 */
final case class NodeRecord(
    id: String,
    nodeType: NodeType,
    properties: Map[String, PropertyValue]
)

/**
 * One graph edge as staged for Neptune. `id` is core `GraphEdgeId.of(edgeType, fromId, toId,
 * policyVersion, sourceEvidence)`, where both inputs are carried as the properties
 * [[GraphRecords.PolicyVersion]] and [[GraphRecords.SourceEvidence]], so any reader can recompute
 * it. Undirected types are stored once, from the canonical first endpoint to the second.
 */
final case class EdgeRecord(
    id: String,
    edgeType: EdgeType,
    fromId: String,
    toId: String,
    properties: Map[String, PropertyValue]
)

object GraphRecords {
  val Name = "name"
  val RunId = "runId"
  val Snapshot = "snapshot"
  val PolicyVersion = "policyVersion"
  val SourceEvidence = "sourceEvidence"
  val EvidenceTable = "evidenceTable"
  val MetricsWindow = "metricsWindow"

  private def text(p: Map[String, PropertyValue], k: String): Option[String] =
    p.get(k).collect { case PropertyValue.Text(v) => v }

  /** None when the edge ID equals the ID recomputed from its type, endpoints, and properties. */
  def edgeIdProblem(e: EdgeRecord): Option[String] =
    GraphEdgeId.of(
      e.edgeType,
      e.fromId,
      e.toId,
      text(e.properties, PolicyVersion).orNull,
      text(e.properties, SourceEvidence).orNull
    ) match {
      case Left(why)               => Some(s"edge ID cannot be recomputed: $why")
      case Right(id) if id != e.id => Some(s"edge ID ${e.id} differs from recomputed $id")
      case Right(_)                => None
    }
}

/** A typed header column: a property name and type. */
final case class PropertyColumn(name: String, propertyType: PropertyType) {
  def header: String = s"$name:${propertyType.token}"
}

/** One staged CSV file: its header (system columns then property columns) and its body. */
final case class CsvFile(header: Vector[String], body: Array[Byte])

/**
 * The Neptune openCypher CSV format (`neptune-opencypher-csv-v1`), as written and parsed here.
 *
 *   - Node files: `:ID,:LABEL,<name>:<Type>...`; edge files: `:ID,:START_ID,:END_ID,:TYPE,
 *     <name>:<Type>...`. Property columns are sorted by name; every row of a file has a value in
 *     every column (rows with different property sets go to different files), so no empty cell ever
 *     needs an interpretation.
 *   - Strings (IDs, labels, types, and String properties) are always double-quoted, with `"`
 *     doubled; numbers and booleans are bare. Lines end with `\n`. Strings with control characters
 *     (including CR and LF) are refused before writing.
 *   - Rows are sorted by ID, so the same records always give the same bytes and content hash.
 */
object NeptuneCsv {
  val FormatVersion = "neptune-opencypher-csv-v1"
  val NodeSystemColumns: Vector[String] = Vector(":ID", ":LABEL")
  val EdgeSystemColumns: Vector[String] = Vector(":ID", ":START_ID", ":END_ID", ":TYPE")

  private val PropertyName = "[A-Za-z][A-Za-z0-9_]*".r

  def propertyColumns(properties: Map[String, PropertyValue]): Vector[PropertyColumn] =
    properties.toVector.sortBy(_._1).map { case (k, v) => PropertyColumn(k, v.propertyType) }

  def nodeHeader(columns: Vector[PropertyColumn]): Vector[String] =
    NodeSystemColumns ++ columns.map(_.header)

  def edgeHeader(columns: Vector[PropertyColumn]): Vector[String] =
    EdgeSystemColumns ++ columns.map(_.header)

  /** None when the value can be written: a safe name, no control characters, a bounded size. */
  def valueProblem(name: String, v: PropertyValue, maxValueBytes: Int): Option[String] =
    if (!PropertyName.matches(name)) Some(s"property name '$name' is not [A-Za-z][A-Za-z0-9_]*")
    else
      v match {
        case PropertyValue.Text(s) => textProblem(name, s, maxValueBytes)
        case PropertyValue.Float64(d) if d.isNaN || d.isInfinite =>
          Some(s"property $name is not a finite number")
        case _ => None
      }

  def textProblem(name: String, s: String, maxValueBytes: Int): Option[String] =
    if (s == null) Some(s"$name is null")
    else if (s.exists(Character.isISOControl)) Some(s"$name contains a control character")
    else if (s.getBytes(StandardCharsets.UTF_8).length > maxValueBytes)
      Some(s"$name is longer than $maxValueBytes bytes")
    else None

  /** Node CSV files: rows grouped by (node type, property columns), split at `maxRowsPerFile`. */
  def nodeFiles(nodes: Vector[NodeRecord], maxRowsPerFile: Int): Vector[(String, CsvFile)] =
    nodes
      .groupBy(n => (n.nodeType.wire, propertyColumns(n.properties)))
      .toVector
      .sortBy { case ((t, cols), _) => (t, cols.map(_.header).mkString(",")) }
      .flatMap { case ((t, cols), rows) =>
        val header = nodeHeader(cols)
        rows.sortBy(_.id).grouped(maxRowsPerFile).zipWithIndex.map { case (part, i) =>
          fileName(t, header, i) -> render(
            header,
            part.map(n =>
              Vector(quote(n.id), quote(n.nodeType.wire)) ++ cols
                .map(c => cell(n.properties(c.name)))
            )
          )
        }
      }

  /** Edge CSV files: rows grouped by (edge type, property columns), split at `maxRowsPerFile`. */
  def edgeFiles(edges: Vector[EdgeRecord], maxRowsPerFile: Int): Vector[(String, CsvFile)] =
    edges
      .groupBy(e => (e.edgeType.wire, propertyColumns(e.properties)))
      .toVector
      .sortBy { case ((t, cols), _) => (t, cols.map(_.header).mkString(",")) }
      .flatMap { case ((t, cols), rows) =>
        val header = edgeHeader(cols)
        rows.sortBy(_.id).grouped(maxRowsPerFile).zipWithIndex.map { case (part, i) =>
          fileName(t, header, i) -> render(
            header,
            part.map(e =>
              Vector(quote(e.id), quote(e.fromId), quote(e.toId), quote(e.edgeType.wire)) ++
                cols.map(c => cell(e.properties(c.name)))
            )
          )
        }
      }

  /** `<TYPE>.h<16 hex of the header hash>.part-<5 digits>.csv`. */
  private def fileName(t: String, header: Vector[String], part: Int): String = {
    val h = scholarchain.core.Sha256.hexOfUtf8(header.mkString(",")).take(16)
    f"$t.h$h.part-$part%05d.csv"
  }

  private def render(header: Vector[String], rows: Vector[Vector[String]]): CsvFile = {
    val sb = new StringBuilder
    sb.append(header.mkString(",")).append('\n')
    rows.foreach(r => sb.append(r.mkString(",")).append('\n'))
    CsvFile(header, sb.toString.getBytes(StandardCharsets.UTF_8))
  }

  private def cell(v: PropertyValue): String = v match {
    case PropertyValue.Text(s) => quote(s)
    case other                 => other.text
  }

  private def quote(s: String): String = "\"" + s.replace("\"", "\"\"") + "\""

  // ---- Parsing (the inverse of the writer; used by the fake loader and the round-trip tests)

  /** Parses one CSV file into header and rows of raw cells. Quoted cells keep a quoted marker. */
  def parse(body: Array[Byte]): Either[String, (Vector[String], Vector[Vector[Cell]])] = {
    val text = new String(body, StandardCharsets.UTF_8)
    val lines = text.split("\n", -1).toVector
    if (lines.isEmpty || lines.head.isEmpty) Left("empty file")
    else if (lines.last.nonEmpty) Left("the last line does not end with a newline")
    else {
      val content = lines.dropRight(1)
      val parsed = content.zipWithIndex.map { case (l, i) =>
        cells(l).left.map(e => s"line ${i + 1}: $e")
      }
      parsed.collectFirst { case Left(e) => e } match {
        case Some(e) => Left(e)
        case None =>
          val all = parsed.collect { case Right(r) => r }
          val header = all.head
          if (header.exists(_.quoted)) Left("header cells must not be quoted")
          else {
            val names = header.map(_.value)
            all.tail.zipWithIndex.collectFirst {
              case (r, i) if r.size != names.size =>
                s"line ${i + 2}: ${r.size} cells, header has ${names.size}"
            } match {
              case Some(e) => Left(e)
              case None    => Right((names, all.tail))
            }
          }
      }
    }
  }

  /** One raw CSV cell. */
  final case class Cell(value: String, quoted: Boolean)

  private def cells(line: String): Either[String, Vector[Cell]] = {
    val out = Vector.newBuilder[Cell]
    var i = 0
    val n = line.length
    var done = false
    var error: Option[String] = None
    while (!done && error.isEmpty) {
      if (i < n && line.charAt(i) == '"') {
        val sb = new StringBuilder
        i += 1
        var closed = false
        while (!closed && error.isEmpty) {
          if (i >= n) error = Some("unterminated quoted cell")
          else if (line.charAt(i) == '"') {
            if (i + 1 < n && line.charAt(i + 1) == '"') { sb.append('"'); i += 2 }
            else { closed = true; i += 1 }
          } else { sb.append(line.charAt(i)); i += 1 }
        }
        if (error.isEmpty) {
          out += Cell(sb.toString, quoted = true)
          if (i == n) done = true
          else if (line.charAt(i) == ',') i += 1
          else error = Some(s"unexpected character after a quoted cell at $i")
        }
      } else {
        val end = line.indexOf(',', i) match { case -1 => n; case j => j }
        val raw = line.substring(i, end)
        if (raw.contains('"')) error = Some(s"quote inside an unquoted cell at $i")
        else {
          out += Cell(raw, quoted = false)
          if (end == n) done = true else i = end + 1
        }
      }
    }
    error.toLeft(out.result())
  }

  private def header(
      names: Vector[String],
      system: Vector[String]
  ): Either[String, Vector[PropertyColumn]] =
    if (names.take(system.size) != system)
      Left(s"header must start with ${system.mkString(",")}")
    else {
      val props = names.drop(system.size).map { h =>
        h.split(":", -1) match {
          case Array(name, t) if PropertyName.matches(name) =>
            PropertyType.values
              .find(_.token == t)
              .map(PropertyColumn(name, _))
              .toRight(
                s"unknown property type in '$h'"
              )
          case _ => Left(s"malformed property header '$h'")
        }
      }
      props.collectFirst { case Left(e) => e }.toLeft(props.collect { case Right(c) => c })
    }

  private def typed(c: PropertyColumn, cell: Cell): Either[String, PropertyValue] =
    c.propertyType match {
      case PropertyType.Text =>
        if (cell.quoted) Right(PropertyValue.Text(cell.value))
        else Left(s"${c.name}: a String cell must be quoted")
      case _ if cell.quoted => Left(s"${c.name}: a ${c.propertyType.token} cell must not be quoted")
      case PropertyType.Int32 =>
        cell.value.toIntOption.map(PropertyValue.Int32(_)).toRight(s"${c.name}: not an Int")
      case PropertyType.Int64 =>
        cell.value.toLongOption.map(PropertyValue.Int64(_)).toRight(s"${c.name}: not a Long")
      case PropertyType.Float64 =>
        cell.value.toDoubleOption
          .filter(d => !d.isNaN && !d.isInfinite)
          .map(PropertyValue.Float64(_))
          .toRight(s"${c.name}: not a finite Double")
      case PropertyType.Bool =>
        cell.value match {
          case "true"  => Right(PropertyValue.Bool(true))
          case "false" => Right(PropertyValue.Bool(false))
          case _       => Left(s"${c.name}: not a Bool")
        }
    }

  private def quotedText(label: String, cell: Cell): Either[String, String] =
    if (cell.quoted) Right(cell.value) else Left(s"$label must be quoted")

  private def properties(
      cols: Vector[PropertyColumn],
      cells: Vector[Cell]
  ): Either[String, Map[String, PropertyValue]] = {
    val m = mutable.LinkedHashMap.empty[String, PropertyValue]
    cols
      .zip(cells)
      .foldLeft[Either[String, Unit]](Right(())) { case (acc, (c, cell)) =>
        acc.flatMap(_ => typed(c, cell).map(v => m(c.name) = v))
      }
      .map(_ => m.toMap)
  }

  def parseNodes(body: Array[Byte]): Either[String, Vector[NodeRecord]] =
    parse(body).flatMap { case (names, rows) =>
      header(names, NodeSystemColumns).flatMap { cols =>
        val sys = NodeSystemColumns.size
        val out = rows.zipWithIndex.map { case (r, i) =>
          (for {
            id <- quotedText(":ID", r(0))
            label <- quotedText(":LABEL", r(1))
            t <- NodeType.values.find(_.wire == label).toRight(s"unknown label '$label'")
            p <- properties(cols, r.drop(sys))
          } yield NodeRecord(id, t, p)).left.map(e => s"row ${i + 1}: $e")
        }
        out.collectFirst { case Left(e) => e }.toLeft(out.collect { case Right(n) => n })
      }
    }

  def parseEdges(body: Array[Byte]): Either[String, Vector[EdgeRecord]] =
    parse(body).flatMap { case (names, rows) =>
      header(names, EdgeSystemColumns).flatMap { cols =>
        val sys = EdgeSystemColumns.size
        val out = rows.zipWithIndex.map { case (r, i) =>
          (for {
            id <- quotedText(":ID", r(0))
            from <- quotedText(":START_ID", r(1))
            to <- quotedText(":END_ID", r(2))
            typ <- quotedText(":TYPE", r(3))
            t <- EdgeType.values.find(_.wire == typ).toRight(s"unknown type '$typ'")
            p <- properties(cols, r.drop(sys))
          } yield EdgeRecord(id, t, from, to, p)).left.map(e => s"row ${i + 1}: $e")
        }
        out.collectFirst { case Left(e) => e }.toLeft(out.collect { case Right(e) => e })
      }
    }
}
