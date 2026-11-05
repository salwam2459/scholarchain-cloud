package scholarchain.core

import upickle.default.{macroRW, ReadWriter}

import SortedKeyCodecs._

/**
 * A node of the research graph. `nodeId` is the stable ID of the entity the node represents and
 * must use one of `nodeType.idNamespaces` (for example a WORK node uses a `work:v1:` ID).
 * `properties` keys are written in ascending order on the wire.
 */
final case class GraphNode(
    schemaVersion: String,
    nodeId: String,
    nodeType: NodeType,
    label: String,
    properties: Map[String, String],
    provenance: Provenance
)

object GraphNode {
  implicit val rw: ReadWriter[GraphNode] = macroRW

  implicit val validator: Validator[GraphNode] = Validator.instance[GraphNode] { (n, path) =>
    import Checks._
    schemaVersion(s"$path.schemaVersion", n.schemaVersion, SchemaVersions.GraphNode) ++
      present(s"$path.nodeType", n.nodeType) ++
      (if (n.nodeType eq null) anyStableId(s"$path.nodeId", n.nodeId)
       else stableId(s"$path.nodeId", n.nodeId, n.nodeType.idNamespaces)) ++
      nonEmpty(s"$path.label", n.label) ++
      stringMap(s"$path.properties", n.properties) ++
      provenance(s"$path.provenance", n.provenance)
  }
}

/**
 * An edge of the research graph.
 *
 * `edgeId` must equal [[GraphEdgeId.of]](edgeType, fromId, toId, policyVersion, sourceEvidence).
 * Undirected edge types (COAUTHORED_WITH) store their endpoints in canonical order (`fromId` sorts
 * strictly before `toId`). Endpoint IDs must use the namespaces of the edge type's endpoint node
 * classes. A COAUTHORED_WITH edge carries the typed properties listed in
 * [[EdgeType.CoauthoredWithRequiredProperties]]. `sourceEvidence` is the ID of the record that
 * supports the edge (for example the coauthor-edge ID or the authorship work ID). `properties` keys
 * are written in ascending order on the wire.
 */
final case class GraphEdge(
    schemaVersion: String,
    edgeId: String,
    edgeType: EdgeType,
    fromId: String,
    toId: String,
    policyVersion: String,
    sourceEvidence: String,
    properties: Map[String, String],
    provenance: Provenance
)

object GraphEdge {
  implicit val rw: ReadWriter[GraphEdge] = macroRW

  private val PositiveInteger = "[1-9][0-9]{0,17}".r.pattern
  private val Year = "0|[1-9][0-9]{0,8}".r.pattern
  private val WindowText = "(0|[1-9][0-9]{0,8})-(0|[1-9][0-9]{0,8})".r.pattern

  private def namespacesFor(types: Vector[NodeType]): Vector[String] =
    if (types.isEmpty) IdNamespace.all else types.flatMap(_.idNamespaces).distinct

  /** Typed checks of the COAUTHORED_WITH properties (each key is required). */
  private def coauthoredWithProperties(path: String, p: Map[String, String]): Checks.Errors = {
    import Checks._
    val at = s"$path.properties"
    def value(k: String): Option[String] = p.get(k).filter(_ ne null)
    def invalid(k: String, why: String): Errors =
      error(s"$at.$k", ValidationCode.InvalidValue, s"$k $why")
    val missing = EdgeType.CoauthoredWithRequiredProperties
      .filterNot(p.contains)
      .flatMap(k => error(s"$at.$k", ValidationCode.MissingField, s"$k is required"))
    val count = value("jointPublicationCount").map(v =>
      if (PositiveInteger.matcher(v).matches()) none
      else invalid("jointPublicationCount", s"must be a positive integer, got '$v'")
    )
    def year(k: String): Either[Errors, Option[Int]] =
      value(k) match {
        case None                                 => Right(None)
        case Some(v) if Year.matcher(v).matches() => Right(Some(v.toInt))
        case Some(v) => Left(invalid(k, s"must be a non-negative integer year, got '$v'"))
      }
    val first = year("firstCollaborationYear")
    val last = year("lastCollaborationYear")
    val window: Either[Errors, Option[TimeWindow]] =
      value("window") match {
        case None => Right(None)
        case Some(v) =>
          val m = WindowText.matcher(v)
          if (!m.matches())
            Left(
              error(s"$at.window", ValidationCode.InvalidWindow, s"window must be YYYY-YYYY: '$v'")
            )
          else {
            val w = TimeWindow(m.group(1).toInt, m.group(2).toInt)
            if (w.isValid) Right(Some(w))
            else
              Left(
                error(s"$at.window", ValidationCode.InvalidWindow, s"start year after end: '$v'")
              )
          }
      }
    val ordering = (first, last, window) match {
      case (Right(Some(f)), Right(Some(l)), w) =>
        when(f > l)(
          error(
            s"$at.firstCollaborationYear",
            ValidationCode.InvalidWindow,
            "firstCollaborationYear is after lastCollaborationYear"
          )
        ) ++
          (w match {
            case Right(Some(win)) =>
              when(!win.contains(f) || !win.contains(l))(
                error(
                  s"$at.window",
                  ValidationCode.InvalidWindow,
                  "collaboration years fall outside the window"
                )
              )
            case _ => none
          })
      case _ => none
    }
    def failures(r: Either[Errors, _]): Errors = r.fold(e => e, _ => none)
    missing ++ count.getOrElse(none) ++ failures(first) ++ failures(last) ++ failures(window) ++
      ordering
  }

  implicit val validator: Validator[GraphEdge] = Validator.instance[GraphEdge] { (e, path) =>
    import Checks._
    val endpointChecks =
      if (e.edgeType eq null)
        anyStableId(s"$path.fromId", e.fromId) ++ anyStableId(s"$path.toId", e.toId)
      else
        stableId(s"$path.fromId", e.fromId, namespacesFor(e.edgeType.fromTypes)) ++
          stableId(s"$path.toId", e.toId, namespacesFor(e.edgeType.toTypes)) ++
          when(e.edgeType.undirected)(canonicalPair(s"$path.toId", e.fromId, e.toId)) ++
          when((e.edgeType == EdgeType.CoauthoredWith) && (e.properties ne null))(
            coauthoredWithProperties(path, e.properties)
          )
    schemaVersion(s"$path.schemaVersion", e.schemaVersion, SchemaVersions.GraphEdge) ++
      stableId(s"$path.edgeId", e.edgeId, Vector(IdNamespace.GraphEdge)) ++
      present(s"$path.edgeType", e.edgeType) ++
      endpointChecks ++
      nonEmpty(s"$path.policyVersion", e.policyVersion) ++
      nonEmpty(s"$path.sourceEvidence", e.sourceEvidence) ++
      when(
        StableId.isWellFormed(e.edgeId) && (e.edgeType ne null) &&
          StableId.isWellFormed(e.fromId) && StableId.isWellFormed(e.toId) &&
          (!e.edgeType.undirected || CoauthorPair.isCanonical(e.fromId, e.toId))
      )(
        recomputedId(
          s"$path.edgeId",
          e.edgeId,
          GraphEdgeId.of(e.edgeType, e.fromId, e.toId, e.policyVersion, e.sourceEvidence)
        )
      ) ++
      stringMap(s"$path.properties", e.properties) ++
      provenance(s"$path.provenance", e.provenance)
  }
}
