package scholarchain.storage.graph

import scala.collection.mutable

import scholarchain.core._
import scholarchain.storage.config.NeptuneSettings
import scholarchain.storage.ports.{CellValue, ExportRow, RejectReason}
import scholarchain.storage.rows.SparkType

/** One refused input: a row (or a whole mapping), why, and a bounded explanation. */
final case class RowReject(subject: String, reason: RejectReason, detail: String)

/** The validated graph: only these records are staged and loaded. */
final case class GraphBatch(
    nodes: Vector[NodeRecord],
    edges: Vector[EdgeRecord],
    rejects: Vector[RowReject]
)

/**
 * Turns the rows of a Neptune load manifest's tables into [[NodeRecord]]s and [[EdgeRecord]]s and
 * refuses every row that would break the graph contract. Nothing is repaired or invented: a row is
 * either accepted unchanged or rejected with a reason.
 *
 * Nodes (every `nodes` mapping, every configured window):
 *   - the ID column holds a core stable ID of the mapping's node type and the label is non-empty
 *     (core `GraphNode` validation); IDs are used exactly as exported;
 *   - rows are per window, so one ID appears once per window; it becomes one node when every row
 *     agrees on type and label, and every row of the ID is a `KEY_CONFLICT` otherwise.
 *
 * Node properties (every `nodeProperties` mapping, the configured metrics window only): each column
 * other than the ID and partition columns becomes a typed property of an accepted node of the
 * mapping's type; a row for an unknown node is `DANGLING_EDGE`, and a null cell is simply no
 * property. The node also gets `metricsWindow`.
 *
 * Edges (every `edges` mapping, every configured window; non-COAUTHORED_WITH first):
 *   - the mapping must name a policy-version column (core `GraphEdgeId.of` needs one) that
 *     resolves, in the table's declared column types, to a string: a top-level column or a dotted
 *     path whose every step is a field the struct type declares (core checks only the top-level
 *     column, so `provenance.nope` is caught here); and a row filter, if any, of the form `<column>
 *     is not null` over a declared column. Otherwise the whole mapping is `UNSUPPORTED_MAPPING`,
 *     because the loader will not choose a policy version or interpret Spark SQL itself;
 *   - rows the filter excludes are skipped (they are not edges), every other row is checked;
 *   - every edge row carries a non-blank policy version: a row whose policy path is absent (a
 *     missing column or struct field) or null or blank is `INVALID_RECORD`;
 *   - both endpoints are accepted nodes of the edge type's endpoint types (`DANGLING_EDGE`);
 *   - the ID is core `GraphEdgeId.of(type, from, to, policyVersion, sourceEvidence)`, and the whole
 *     edge passes core `GraphEdge` validation (canonical order, namespaces, and for COAUTHORED_WITH
 *     a positive `jointPublicationCount`, first year not after last year, both inside the window);
 *   - a `window` property equals the row's partition window;
 *   - a COAUTHORED_WITH edge's evidence pointer (its `sourceEvidence`, Spark's coauthor `edgeId`)
 *     equals core `CoauthorEdgeId.of(A, B, window, policyVersion)`, has rows in the coauthor
 *     support table for that window, the number of distinct supporting works equals
 *     `jointPublicationCount`, every supporting work is an accepted WORK node that both endpoints
 *     AUTHORED (accepted AUTHORED rows of the same window), and, when the WORK table has an integer
 *     `year` column, the earliest and latest supporting years equal the first and last
 *     collaboration years. Anything else is `EVIDENCE_UNRESOLVED`;
 *   - one edge ID from several rows (AUTHORED rows repeat per window) is one edge when every row
 *     agrees, and a `KEY_CONFLICT` otherwise.
 */
final class GraphValidator(settings: NeptuneSettings, runProvenance: Provenance) {
  import GraphValidator._

  private val maxValueBytes = settings.maxPropertyValueBytes

  /**
   * @param rows
   *   the rows of a table partition, or None when it could not be read (the loader has already
   *   recorded why)
   * @param supportTable
   *   the coauthor support table from the run's S3 load manifest, when present
   */
  def validate(
      manifest: NeptuneLoadManifest,
      rows: (ExportTable, String) => Option[Vector[ExportRow]],
      supportTable: Option[ExportTable]
  ): GraphBatch = {
    val rejects = Vector.newBuilder[RowReject]
    def reject(subject: String, reason: RejectReason, detail: String): Unit =
      rejects += RowReject(subject, reason, detail)

    def provenanceOf(sourceRecordId: String, policy: Option[String]) =
      runProvenance.copy(
        sourceRecordId = sourceRecordId,
        snapshot = manifest.snapshot,
        runId = manifest.runId,
        producer = manifest.stage,
        policyVersion = policy.orElse(runProvenance.policyVersion)
      )
    val common = Map[String, PropertyValue](
      GraphRecords.RunId -> PropertyValue.Text(manifest.runId),
      GraphRecords.Snapshot -> PropertyValue.Text(manifest.snapshot)
    )

    // ---- Nodes
    final case class NodeCandidate(nodeType: NodeType, label: String, subject: String)
    val candidates = mutable.LinkedHashMap.empty[String, mutable.Buffer[NodeCandidate]]
    val workYears = mutable.Map.empty[String, Int]
    manifest.nodes.foreach { m =>
      val hasYear =
        m.nodeType == NodeType.Work && m.table.columns.exists(c =>
          c.name == WorkYearColumn && c.columnType == "int"
        )
      settings.windows.foreach { w =>
        rows(m.table, w).getOrElse(Vector.empty).zipWithIndex.foreach { case (row, i) =>
          val id = textOf(row.at(m.idColumn))
          val subject = s"${m.table.table}/window=$w/${id.getOrElse(s"row-$i")}"
          val label = textOf(row.at(m.labelColumn)).orNull
          val node = GraphNode(
            SchemaVersions.GraphNode.current,
            id.orNull,
            m.nodeType,
            label,
            Map.empty,
            provenanceOf(id.getOrElse(subject), None)
          )
          val problems =
            GraphNode.validator.errors(node).map(e => s"${e.path}: ${e.message}") ++
              Option(label)
                .flatMap(l => NeptuneCsv.textProblem(GraphRecords.Name, l, maxValueBytes))
          if (problems.nonEmpty)
            reject(subject, RejectReason.InvalidRecord, problems.mkString("; "))
          else {
            candidates.getOrElseUpdate(id.get, mutable.Buffer.empty) +=
              NodeCandidate(m.nodeType, label, subject)
            if (hasYear) row.at(WorkYearColumn) match {
              case CellValue.Integral(y) if y.isValidInt => workYears(id.get) = y.toInt
              case _                                     => ()
            }
          }
        }
      }
    }
    val nodeProps = mutable.LinkedHashMap.empty[String, Map[String, PropertyValue]]
    val nodeTypes = mutable.LinkedHashMap.empty[String, NodeType]
    candidates.foreach { case (id, cs) =>
      val variants = cs.map(c => (c.nodeType, c.label)).distinct
      if (variants.size > 1)
        cs.foreach(c =>
          reject(
            c.subject,
            RejectReason.KeyConflict,
            s"node $id has conflicting type or label across rows: " +
              variants.map { case (t, l) => s"${t.wire}/'$l'" }.mkString(", ")
          )
        )
      else {
        nodeTypes(id) = cs.head.nodeType
        nodeProps(id) = common + (GraphRecords.Name -> PropertyValue.Text(cs.head.label))
      }
    }

    // ---- Node properties (metrics window)
    val reserved =
      Set(GraphRecords.Name, GraphRecords.RunId, GraphRecords.Snapshot, GraphRecords.MetricsWindow)
    val claimed = mutable.Map.empty[String, String]
    manifest.nodeProperties.foreach { m =>
      val subjectOf = s"${m.table.table}#${m.nodeType.wire}"
      val columns =
        m.table.columns.filterNot(c => c.name == m.idColumn || c.name == m.table.partitionColumn)
      val untyped = columns.filter(c => PropertyType.ofSparkType(c.columnType).isEmpty)
      val clashing = columns.filter(c =>
        reserved.contains(c.name) || claimed.get(c.name).exists(_ != m.table.table)
      )
      if (untyped.nonEmpty)
        reject(
          subjectOf,
          RejectReason.UnsupportedMapping,
          "columns without a Neptune property type: " +
            untyped.map(c => s"${c.name} (${c.columnType})").mkString(", ")
        )
      else if (clashing.nonEmpty)
        reject(
          subjectOf,
          RejectReason.UnsupportedMapping,
          s"property names already used by another mapping: ${clashing.map(_.name).mkString(", ")}"
        )
      else {
        columns.foreach(c => claimed(c.name) = m.table.table)
        val w = settings.metricsWindow
        val all = rows(m.table, w).getOrElse(Vector.empty)
        val ids = all.flatMap(r => textOf(r.at(m.idColumn)))
        val duplicated = ids.groupBy(identity).collect { case (k, v) if v.size > 1 => k }.toSet
        all.zipWithIndex.foreach { case (row, i) =>
          val id = textOf(row.at(m.idColumn))
          val subject = s"${m.table.table}/window=$w/${id.getOrElse(s"row-$i")}"
          id match {
            case None => reject(subject, RejectReason.InvalidRecord, s"${m.idColumn} is null")
            case Some(n) if duplicated.contains(n) =>
              reject(subject, RejectReason.KeyConflict, s"node $n has several rows in the table")
            case Some(n) if !nodeTypes.get(n).contains(m.nodeType) =>
              reject(
                subject,
                RejectReason.DanglingEdge,
                s"property row for $n, which is not an accepted ${m.nodeType.wire} node"
              )
            case Some(n) =>
              val typed = columns.map(c => c.name -> typedCell(c, row.at(c.name)))
              val props = typed.collect { case (k, Right(Some(v))) => k -> v }.toMap
              val problems = typed.collect { case (_, Left(e)) => e } ++
                props.toVector.sortBy(_._1).flatMap { case (k, v) =>
                  NeptuneCsv.valueProblem(k, v, maxValueBytes)
                }
              problems.headOption match {
                case Some(_) => reject(subject, RejectReason.InvalidRecord, problems.mkString("; "))
                case None =>
                  if (props.nonEmpty)
                    nodeProps(n) = nodeProps(n) ++ props +
                      (GraphRecords.MetricsWindow -> PropertyValue.Text(w))
              }
          }
        }
      }
    }

    // ---- Edges
    final case class EdgeCandidate(record: EdgeRecord, window: String, subject: String)
    val authoredIn = mutable.Set.empty[(String, String, String)]
    val acceptedEdges = mutable.LinkedHashMap.empty[String, EdgeRecord]

    def collect(
        m: NeptuneEdgeMapping,
        extra: (EdgeRecord, String) => Option[String]
    ): Vector[EdgeCandidate] = {
      val subjectOf = s"${m.table.table}#${m.edgeType.wire}"
      val filter = m.rowFilter.map(f => NotNullFilter.findFirstMatchIn(f).map(_.group(1)))
      val props = m.propertyColumns.getOrElse(Vector.empty)
      val colTypes = m.table.columns.map(c => c.name -> c).toMap
      val untyped =
        props.filter(p =>
          colTypes.get(p).flatMap(c => PropertyType.ofSparkType(c.columnType)).isEmpty
        )
      val policyProblem = m.policyVersionColumn.flatMap(p =>
        SparkType.resolve(m.table.columns, p) match {
          case Left(why) => Some(s"policyVersionColumn '$p' does not resolve: $why")
          case Right(SparkType.StringType) => None
          case Right(t) => Some(s"policyVersionColumn '$p' is a ${t.simpleString}, not a string")
        }
      )
      val filterColumn = filter.flatten
      if (m.policyVersionColumn.isEmpty) {
        reject(
          subjectOf,
          RejectReason.UnsupportedMapping,
          "the mapping names no policyVersionColumn, so core GraphEdgeId.of cannot be computed " +
            "from the export; the loader does not choose a policy version"
        )
        Vector.empty
      } else if (policyProblem.nonEmpty) {
        reject(subjectOf, RejectReason.UnsupportedMapping, policyProblem.get)
        Vector.empty
      } else if (filter.exists(_.isEmpty)) {
        reject(
          subjectOf,
          RejectReason.UnsupportedMapping,
          s"row filter '${m.rowFilter.get}' is not of the supported form '<column> is not null'"
        )
        Vector.empty
      } else if (filterColumn.exists(c => !m.table.columnNames.contains(c))) {
        reject(
          subjectOf,
          RejectReason.UnsupportedMapping,
          s"row filter '${m.rowFilter.get}' names a column that is not in the table's columns"
        )
        Vector.empty
      } else if (untyped.nonEmpty) {
        reject(
          subjectOf,
          RejectReason.UnsupportedMapping,
          s"property columns without a Neptune property type: ${untyped.mkString(", ")}"
        )
        Vector.empty
      } else {
        val reservedEdge = Set(
          GraphRecords.PolicyVersion,
          GraphRecords.SourceEvidence,
          GraphRecords.RunId,
          GraphRecords.Snapshot,
          GraphRecords.EvidenceTable
        )
        settings.windows.flatMap { w =>
          rows(m.table, w).getOrElse(Vector.empty).zipWithIndex.flatMap { case (row, i) =>
            val kept = filterColumn.forall(c => row.at(c) != CellValue.Null)
            if (!kept) None
            else {
              val from = textOf(row.at(m.fromColumn))
              val to = textOf(row.at(m.toColumn))
              val policyCell = row.lookup(m.policyVersionColumn.get)
              val policy = policyCell.flatMap(textOf).filter(_.trim.nonEmpty)
              val evidence = textOf(row.at(m.sourceEvidenceColumn))
              val subject =
                s"${m.table.table}/window=$w/${from.getOrElse("?")}->${to.getOrElse("?")}#row-$i"
              def bad(reason: RejectReason, detail: String) = {
                reject(subject, reason, detail); None
              }
              val typed = props.map(p => p -> typedCell(colTypes(p), row.at(p)))
              val missing = Vector(
                m.fromColumn -> from,
                m.toColumn -> to,
                m.policyVersionColumn.get -> policy,
                m.sourceEvidenceColumn -> evidence
              ).collect { case (c, None) => c }
              val endpointProblem = (from, to) match {
                case (Some(f), Some(t)) =>
                  endpoint("from", f, m.edgeType.fromTypes, nodeTypes).orElse(
                    endpoint("to", t, m.edgeType.toTypes, nodeTypes)
                  )
                case _ => None
              }
              if (m.edgeType == EdgeType.CoauthoredWith && evidence.forall(_.trim.isEmpty))
                bad(
                  RejectReason.EvidenceUnresolved,
                  s"the evidence pointer (${m.sourceEvidenceColumn}) is missing or empty"
                )
              else if (policyCell.isEmpty)
                bad(
                  RejectReason.InvalidRecord,
                  s"the row has no ${m.policyVersionColumn.get} (a column or struct field is " +
                    "missing), so the edge has no policy version"
                )
              else if (policyCell.exists(textOf(_).exists(_.trim.isEmpty)))
                bad(RejectReason.InvalidRecord, s"blank ${m.policyVersionColumn.get}")
              else if (missing.nonEmpty)
                bad(RejectReason.InvalidRecord, s"null ${missing.mkString(", ")}")
              else if (props.exists(reservedEdge.contains))
                bad(RejectReason.InvalidRecord, "a property column uses a reserved name")
              else if (typed.exists(_._2.isLeft))
                bad(
                  RejectReason.InvalidRecord,
                  typed.collect { case (_, Left(e)) => e }.mkString("; ")
                )
              else if (typed.exists(_._2 == Right(None)))
                bad(
                  RejectReason.InvalidRecord,
                  s"null property ${typed.collect { case (k, Right(None)) => k }.mkString(", ")}"
                )
              else if (endpointProblem.nonEmpty) bad(RejectReason.DanglingEdge, endpointProblem.get)
              else {
                val values = typed.collect { case (k, Right(Some(v))) => k -> v }.toMap
                val windowProblem = values.get("window").collect {
                  case v if v != PropertyValue.Text(w) =>
                    s"window property '${v.text}' differs from the row's partition window $w"
                }
                GraphEdgeId.of(m.edgeType, from.get, to.get, policy.get, evidence.get) match {
                  case Left(why) => bad(RejectReason.InvalidRecord, s"edge ID: $why")
                  case Right(_) if windowProblem.nonEmpty =>
                    bad(RejectReason.InvalidRecord, windowProblem.get)
                  case Right(id) =>
                    val core = GraphEdge(
                      SchemaVersions.GraphEdge.current,
                      id,
                      m.edgeType,
                      from.get,
                      to.get,
                      policy.get,
                      evidence.get,
                      values.map { case (k, v) => k -> v.text },
                      provenanceOf(evidence.get, policy)
                    )
                    val coreErrors = GraphEdge.validator.errors(core)
                    val record = EdgeRecord(
                      id,
                      m.edgeType,
                      from.get,
                      to.get,
                      common ++ values ++ Map(
                        GraphRecords.PolicyVersion -> PropertyValue.Text(policy.get),
                        GraphRecords.SourceEvidence -> PropertyValue.Text(evidence.get)
                      )
                    )
                    val textProblems = record.properties.toVector.sortBy(_._1).flatMap {
                      case (k, v) => NeptuneCsv.valueProblem(k, v, maxValueBytes)
                    }
                    if (coreErrors.nonEmpty)
                      bad(
                        RejectReason.InvalidRecord,
                        coreErrors.map(e => s"${e.path}: ${e.message}").mkString("; ")
                      )
                    else if (textProblems.nonEmpty)
                      bad(RejectReason.InvalidRecord, textProblems.mkString("; "))
                    else
                      extra(record, w) match {
                        case Some(problem) => bad(RejectReason.EvidenceUnresolved, problem)
                        case None =>
                          val withEvidence =
                            if (m.edgeType != EdgeType.CoauthoredWith) record
                            else
                              record.copy(properties =
                                record.properties + (GraphRecords.EvidenceTable ->
                                  PropertyValue.Text(settings.coauthorSupportTable))
                              )
                          Some(EdgeCandidate(withEvidence, w, subject))
                      }
                }
              }
            }
          }
        }
      }
    }

    def settle(cs: Vector[EdgeCandidate]): Vector[EdgeCandidate] =
      cs.groupBy(_.record.id).toVector.sortBy(_._1).flatMap { case (id, group) =>
        if (group.map(_.record).distinct.size > 1 || acceptedEdges.contains(id)) {
          group.foreach(c =>
            reject(c.subject, RejectReason.KeyConflict, s"edge $id has conflicting rows")
          )
          Vector.empty
        } else {
          acceptedEdges(id) = group.head.record
          group
        }
      }

    val (coauthorMappings, otherMappings) =
      manifest.edges.partition(_.edgeType == EdgeType.CoauthoredWith)
    val others = settle(otherMappings.flatMap(m => collect(m, (_, _) => None)))
    others.foreach { c =>
      if (c.record.edgeType == EdgeType.Authored)
        authoredIn += ((c.record.fromId, c.record.toId, c.window))
    }

    // Coauthor support: (coauthor edge ID, window) -> distinct supporting work IDs.
    val support = mutable.Map.empty[(String, String), mutable.LinkedHashSet[String]]
    supportTable.foreach { t =>
      settings.windows.foreach { w =>
        rows(t, w).getOrElse(Vector.empty).foreach { r =>
          (textOf(r.at(SupportEdgeColumn)), textOf(r.at(SupportWorkColumn))) match {
            case (Some(e), Some(work)) =>
              support.getOrElseUpdate((e, w), mutable.LinkedHashSet.empty) += work
            case _ => ()
          }
        }
      }
    }
    def evidenceProblem(e: EdgeRecord, w: String): Option[String] = {
      val pointer = e.properties.get(GraphRecords.SourceEvidence).map(_.text).getOrElse("")
      val policy = e.properties.get(GraphRecords.PolicyVersion).map(_.text).getOrElse("")
      val expected =
        TimeWindow.parse(w).flatMap(tw => CoauthorEdgeId.of(e.fromId, e.toId, tw, policy))
      val count = e.properties.get("jointPublicationCount").collect {
        case PropertyValue.Int64(n) => n
        case PropertyValue.Int32(n) => n.toLong
      }
      def year(k: String): Option[Int] = e.properties.get(k).collect {
        case PropertyValue.Int32(n) => n
      }
      if (pointer.trim.isEmpty) Some("the evidence pointer is empty")
      else if (supportTable.isEmpty)
        Some(
          s"the coauthor support table '${settings.coauthorSupportTable}' is not in the run's S3 " +
            "load manifest, so the evidence pointer cannot be resolved"
        )
      else if (expected != Right(pointer))
        Some(
          s"evidence pointer $pointer is not the coauthor edge ID of this pair, window, and policy " +
            s"(${expected.fold(identity, x => s"expected $x")})"
        )
      else
        support.get((pointer, w)).map(_.toVector) match {
          case None | Some(Vector()) =>
            Some(s"no supporting works for $pointer in ${settings.coauthorSupportTable} ($w)")
          case Some(works) =>
            val notWorks = works.filterNot(x => nodeTypes.get(x).contains(NodeType.Work))
            val unauthored = works.filterNot(x =>
              authoredIn.contains((e.fromId, x, w)) && authoredIn.contains((e.toId, x, w))
            )
            val years = works.flatMap(workYears.get)
            if (!count.contains(works.size.toLong))
              Some(
                s"jointPublicationCount ${count.getOrElse("?")} differs from the ${works.size} " +
                  s"supporting works of $pointer"
              )
            else if (notWorks.nonEmpty)
              Some(s"supporting works are not accepted WORK nodes: ${notWorks.mkString(", ")}")
            else if (unauthored.nonEmpty)
              Some(
                s"supporting works without an accepted AUTHORED edge from both endpoints in $w: " +
                  unauthored.mkString(", ")
              )
            else if (
              years.size == works.size &&
              (year("firstCollaborationYear") != Some(years.min) ||
                year("lastCollaborationYear") != Some(years.max))
            )
              Some(
                s"collaboration years ${year("firstCollaborationYear").getOrElse("?")}-" +
                  s"${year("lastCollaborationYear").getOrElse("?")} differ from the supporting " +
                  s"works' years ${years.min}-${years.max}"
              )
            else None
        }
    }
    settle(coauthorMappings.flatMap(m => collect(m, evidenceProblem)))

    val nodes = nodeProps.toVector.map { case (id, p) => NodeRecord(id, nodeTypes(id), p) }
    GraphBatch(nodes, acceptedEdges.values.toVector, rejects.result())
  }
}

object GraphValidator {

  /** The coauthor support table's columns (Spark `coauthor-edge-support`). */
  val SupportEdgeColumn = "edgeId"
  val SupportWorkColumn = "workId"

  /** The WORK table's publication year column, used for the collaboration-year check. */
  val WorkYearColumn = "year"

  /** The only row-filter form the loader applies: `<column> is not null`. */
  val NotNullFilter = "^\\s*([A-Za-z_][A-Za-z0-9_]*)\\s+(?i:is\\s+not\\s+null)\\s*$".r

  def textOf(c: CellValue): Option[String] = c match {
    case CellValue.Text(s) if s != null => Some(s)
    case _                              => None
  }

  private def endpoint(
      side: String,
      id: String,
      allowed: Vector[NodeType],
      nodes: collection.Map[String, NodeType]
  ): Option[String] =
    nodes.get(id) match {
      case None => Some(s"$side endpoint $id is not an accepted node")
      case Some(t) if allowed.nonEmpty && !allowed.contains(t) =>
        Some(
          s"$side endpoint $id is a ${t.wire} node; the edge type needs " +
            allowed.map(_.wire).mkString(" or ")
        )
      case Some(_) => None
    }

  /** A cell as a property of the column's type: Right(None) for null, Left for a type mismatch. */
  def typedCell(c: ExportColumn, cell: CellValue): Either[String, Option[PropertyValue]] =
    (PropertyType.ofSparkType(c.columnType), cell) match {
      case (_, CellValue.Null)                          => Right(None)
      case (Some(PropertyType.Text), CellValue.Text(s)) => Right(Some(PropertyValue.Text(s)))
      case (Some(PropertyType.Int32), CellValue.Integral(n)) if n.isValidInt =>
        Right(Some(PropertyValue.Int32(n.toInt)))
      case (Some(PropertyType.Int64), CellValue.Integral(n)) => Right(Some(PropertyValue.Int64(n)))
      case (Some(PropertyType.Float64), CellValue.Decimal(d)) =>
        Right(Some(PropertyValue.Float64(d)))
      case (Some(PropertyType.Float64), CellValue.Integral(n)) =>
        Right(Some(PropertyValue.Float64(n.toDouble)))
      case (Some(PropertyType.Bool), CellValue.Bool(b)) => Right(Some(PropertyValue.Bool(b)))
      case (t, other) =>
        Left(
          s"${c.name}: a ${c.columnType} column (${t.map(_.token).getOrElse("no property type")}) " +
            s"holds ${other.getClass.getSimpleName}"
        )
    }
}
