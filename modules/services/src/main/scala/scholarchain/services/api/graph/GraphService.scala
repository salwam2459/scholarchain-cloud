package scholarchain.services.api.graph

import java.nio.charset.StandardCharsets
import java.util.Base64

import scala.util.Try

import scholarchain.core.{EdgeType, Sha256, StableId, TimeWindow}
import scholarchain.services.api.*
import scholarchain.services.api.http.QueryParams
import scholarchain.storage.ports.*

/** A neighborhood request whose every parameter passed the API's bounds. */
final case class NeighborQuery(
    nodeId: String,
    window: String,
    edgeTypes: Vector[EdgeType],
    depth: Int,
    limit: Int,
    timeoutMillis: Option[Long],
    cursor: Option[String]
) {

  /** The parameters a cursor is bound to (everything but the deadline and the cursor itself). */
  def binding: String =
    Sha256.contentHash(
      Vector(
        NeighborCursor.Version,
        nodeId,
        window,
        edgeTypes.map(_.wire).sorted.mkString(","),
        depth.toString,
        limit.toString
      ).mkString("\n")
    )

  /** The query string that repeats this request (with `cursor` replaced by `at`). */
  def queryString(at: Option[String]): String =
    (Vector(
      "window" -> window,
      "edgeTypes" -> edgeTypes.map(_.wire).mkString(","),
      "depth" -> depth.toString,
      "limit" -> limit.toString
    ) ++ timeoutMillis.map(t => "timeoutMillis" -> t.toString).toVector ++
      at.map("cursor" -> _).toVector)
      .map { case (k, v) => s"$k=${QueryParams.encode(v)}" }
      .mkString("&")
}

/**
 * The services cursor (`graph-cursor-v1`, the human-chosen unkeyed option): base64url (no padding)
 * of `{"v":1,"b":<binding>,"s":<storage cursor>}`, where `binding` is the SHA-256 content hash of
 * the request's node, window, sorted edge types, depth, and limit. A cursor whose binding differs
 * from the request's is refused, as is one that does not decode or is longer than
 * `graph.max-cursor-chars`; storage additionally binds its own cursor to the serving run, node,
 * window, edge types, and depth, and refuses it otherwise.
 *
 * The binding is a hash, not a signature: a client can build a cursor for other parameters or a
 * hand-made storage position. That gains nothing: every bound (depth, edge types, limit, deadline)
 * is checked on every page before the cursor is read, and a storage position only says where in the
 * same bounded, ordered neighborhood the page starts.
 */
object NeighborCursor {
  val Version = "graph-cursor-v1"

  private val enc = Base64.getUrlEncoder.withoutPadding()
  private val dec = Base64.getUrlDecoder

  def encode(binding: String, storage: String): String =
    enc.encodeToString(
      ujson
        .write(ujson.Obj("v" -> 1, "b" -> binding, "s" -> storage))
        .getBytes(StandardCharsets.UTF_8)
    )

  /** The storage cursor inside `cursor`, or why the cursor is refused. */
  def decode(cursor: String, binding: String, maxChars: Int): Either[String, String] =
    if (cursor.isEmpty || cursor.length > maxChars) Left("the cursor is empty or too long")
    else
      Try(ujson.read(Utf16.strictDecode(dec.decode(cursor)).toOption.get)).toOption match {
        case Some(ujson.Obj(f))
            if f.get("v").contains(ujson.Num(1)) && f.size == 3 &&
              f.get("b").exists(_.strOpt.isDefined) &&
              f.get("s").exists(_.strOpt.exists(Utf16.isWellFormed)) =>
          if (f("b").str != binding) Left("the cursor belongs to other query parameters")
          else Right(f("s").str)
        case _ => Left("the cursor does not decode")
      }
}

/**
 * The Graph exploration API's application logic over storage's [[GraphExplorationPort]] (dependency
 * `graph-exploration` in the guard). It checks parameters and renders results; every read and every
 * traversal is the port's.
 *
 * Bounds: depth, limit, and deadline are 1 to the configured `graph.max-*`; edge types must be in
 * `graph.edge-types`. Out-of-range or non-allowlisted values are 422 UNSUPPORTED_CONSTRAINT, never
 * clamped; non-integers and malformed windows are 400 INVALID_REQUEST. Every bound is re-checked on
 * every page.
 */
final class GraphService(
    port: GraphExplorationPort,
    guard: DownstreamGuard,
    settings: GraphApiSettings
) {
  import GraphService.*

  private val nodeNotFound = ApiError(ErrorCode.NodeNotFound, "the graph has no node with this ID")
  private val supportedNamespaces = port.supportedNodeTypes.flatMap(_.idNamespaces)

  private def checkNodeId(nodeId: String): Either[ApiError, String] =
    if (!Utf16.isWellFormed(nodeId) || !StableId.isWellFormed(nodeId)) Left(nodeNotFound)
    else if (!StableId.isWellFormed(nodeId, supportedNamespaces))
      Left(
        ApiError(
          ErrorCode.UnsupportedNodeType,
          s"node exploration supports ${port.supportedNodeTypes.map(_.wire).mkString(", ")} nodes"
        )
      )
    else Right(nodeId)

  private def unsupported(field: String, issue: String) =
    ApiError(
      ErrorCode.UnsupportedConstraint,
      "the request is outside the graph exploration bounds",
      Vector(FieldIssue(field, issue))
    )

  private def invalid(issues: Vector[FieldIssue]) =
    ApiError(ErrorCode.InvalidRequest, "the query parameters are not valid", issues)

  /** A bounded integer parameter: absent gives `default`; 1 to `max`, else 422. */
  private def bounded(
      p: Map[String, String],
      name: String,
      default: Long,
      max: Long
  ): Either[ApiError, Long] =
    p.get(name) match {
      case None => Right(default)
      case Some(v) =>
        v.toLongOption match {
          case None => Left(invalid(Vector(FieldIssue(s"query.$name", "must be an integer"))))
          case Some(n) if n < 1 || n > max =>
            Left(unsupported(s"query.$name", s"must be in 1..$max"))
          case Some(n) => Right(n)
        }
    }

  /**
   * One guarded graph read under the request deadline `timeoutMillis`: the guard never starts an
   * attempt or retry past it, and each attempt passes the port the time still left (at least 1 ms).
   */
  private def call[A](timeoutMillis: Long)(f: Long => Either[CollaborationReadError, A]) = {
    val end = System.nanoTime() + timeoutMillis * 1000000L
    guard
      .call(Dependency, Some(timeoutMillis))(
        DownstreamFailure.ofRead(Dependency, f(math.max(1L, (end - System.nanoTime()) / 1000000L)))
      )
      .left
      .map(_.toApiError)
  }

  def node(nodeId: String, rawQuery: String): Either[ApiError, GraphNodeResponse] =
    for {
      p <- QueryParams.parse(rawQuery, Set("timeoutMillis")).left.map(invalid)
      id <- checkNodeId(nodeId)
      t <- bounded(p, "timeoutMillis", settings.maxTimeoutMillis, settings.maxTimeoutMillis)
      read <- call(t)(left => port.node(id, Some(left)))
      view <- read match {
        case Right(Some(v)) => Right(v)
        case Right(None)    => Left(nodeNotFound)
        case Left(e)        => Left(refused(e, cursor = false))
      }
    } yield render(view)

  def neighbors(nodeId: String, rawQuery: String): Either[ApiError, NeighborsResponse] =
    for {
      p <- QueryParams.parse(rawQuery, NeighborParams).left.map(invalid)
      id <- checkNodeId(nodeId)
      q <- neighborQuery(id, p)
      storageCursor <- q.cursor match {
        case None => Right(None)
        case Some(c) =>
          NeighborCursor
            .decode(c, q.binding, settings.maxCursorChars)
            .map(Some(_))
            .left
            .map(why => ApiError(ErrorCode.InvalidCursor, why))
      }
      read <- call(q.timeoutMillis.getOrElse(settings.maxTimeoutMillis))(left =>
        port.neighbors(
          NeighborRequest(
            id,
            q.window,
            q.edgeTypes,
            q.depth,
            q.limit,
            storageCursor,
            Some(left)
          )
        )
      )
      page <- read match {
        case Right(Some(pg)) => Right(pg)
        case Right(None)     => Left(nodeNotFound)
        case Left(e)         => Left(refused(e, cursor = storageCursor.isDefined))
      }
    } yield render(q, page)

  private def neighborQuery(id: String, p: Map[String, String]): Either[ApiError, NeighborQuery] =
    for {
      window <- p.get("window") match {
        case None => Right(settings.defaultWindow)
        case Some(w) =>
          TimeWindow
            .parse(w)
            .toOption
            .filter(t => t.isValid && s"${t.startYear}-${t.endYear}" == w) match {
            case Some(_) => Right(w)
            case None =>
              Left(
                invalid(Vector(FieldIssue("query.window", "must be a canonical YYYY-YYYY window")))
              )
          }
      }
      types <- edgeTypes(p.get("edgeTypes"))
      _ <- types.find(t =>
        !StableId.isWellFormed(id, (t.fromTypes ++ t.toTypes).flatMap(_.idNamespaces))
      ) match {
        case Some(t) =>
          Left(
            ApiError(
              ErrorCode.UnsupportedNodeType,
              s"${t.wire} edges do not join nodes of this type"
            )
          )
        case None => Right(())
      }
      depth <- bounded(p, "depth", settings.defaultDepth.toLong, settings.maxDepth.toLong)
      limit <- bounded(p, "limit", settings.defaultLimit.toLong, settings.maxLimit.toLong)
      timeout <- p.get("timeoutMillis") match {
        case None => Right(None)
        case Some(_) =>
          bounded(p, "timeoutMillis", settings.maxTimeoutMillis, settings.maxTimeoutMillis).map(
            Some(_)
          )
      }
    } yield NeighborQuery(
      id,
      window,
      types,
      depth.toInt,
      limit.toInt,
      timeout.orElse(Some(settings.maxTimeoutMillis)),
      p.get("cursor")
    )

  private def edgeTypes(raw: Option[String]): Either[ApiError, Vector[EdgeType]] =
    raw match {
      case None => Right(settings.edgeTypes)
      case Some(s) =>
        val tokens = s.split(",", -1).toVector.map(_.trim)
        if (tokens.exists(_.isEmpty))
          Left(
            invalid(
              Vector(FieldIssue("query.edgeTypes", "must be a comma-separated list of edge types"))
            )
          )
        else if (tokens.distinct.size != tokens.size)
          Left(invalid(Vector(FieldIssue("query.edgeTypes", "repeats an edge type"))))
        else
          tokens.find(t => !EdgeType.fromWire(t).exists(settings.edgeTypes.contains)) match {
            case Some(t) =>
              Left(
                unsupported(
                  "query.edgeTypes",
                  s"$t is not an allowed edge type (allowed: ${settings.edgeTypes.map(_.wire).mkString(", ")})"
                )
              )
            case None => Right(tokens.flatMap(EdgeType.fromWire))
          }
    }

  /** A refusal by the port that is not a dependency failure. */
  private def refused(e: CollaborationReadError, cursor: Boolean): ApiError = e match {
    case CollaborationReadError.WindowNotLoaded(w, loaded, _) =>
      unsupported("query.window", s"window $w is not loaded (loaded: ${loaded.mkString(", ")})")
    case CollaborationReadError.ScanBoundExceeded(_, _, _) =>
      ApiError(
        ErrorCode.NeighborhoodTooLarge,
        "the neighborhood is too large to expand within the store's bounds; ask for a lower depth"
      )
    case _ if cursor =>
      ApiError(ErrorCode.InvalidCursor, "the graph store refused the cursor (stale or not its own)")
    case _ => unsupported("query", "the graph store refused the parameters")
  }

  private def render(v: GraphNodeView): GraphNodeResponse = {
    val joins = settings.edgeTypes.exists(t =>
      StableId.isWellFormed(v.nodeId, (t.fromTypes ++ t.toTypes).flatMap(_.idNamespaces))
    )
    val links =
      NodeLinks(Paths.node(v.nodeId), if (joins) Some(Paths.neighbors(v.nodeId)) else None)
    val src = GraphSourceView(v.source.runId, v.source.snapshot)
    v match {
      case r: ResearcherNodeView =>
        GraphNodeResponse(
          GraphSchemas.GraphNode,
          r.nodeId,
          r.nodeType.wire,
          r.name,
          r.identity.map(i =>
            IdentityView(
              i.researcherId,
              i.displayName,
              i.identityConfidence,
              i.resolutionStatus.wire,
              i.reasonCodes.values,
              i.mentionCount,
              i.identityPolicyVersion,
              i.identitySchemaVersion,
              i.propertiesWindow,
              i.provenance
            )
          ),
          src,
          links
        )
      case w: WorkNodeView =>
        GraphNodeResponse(
          GraphSchemas.GraphNode,
          w.nodeId,
          w.nodeType.wire,
          w.title,
          None,
          src,
          links
        )
    }
  }

  private def render(q: NeighborQuery, page: NeighborPage): NeighborsResponse = {
    val next = page.next.filter(_ => page.truncated).map(NeighborCursor.encode(q.binding, _))
    val base = Paths.neighbors(q.nodeId)
    NeighborsResponse(
      GraphSchemas.Neighbors,
      page.nodeId,
      page.window,
      q.edgeTypes.map(_.wire),
      q.depth,
      q.limit,
      page.items.map { i =>
        NeighborView(
          i.neighborId,
          i.nodeType.wire,
          i.name,
          i.depth,
          i.edgeType.wire,
          i.path.researcherIds,
          i.path.hops.map { h =>
            val e = h.edge
            EdgeView(
              e.graphEdgeId,
              i.edgeType.wire,
              h.fromResearcherId,
              h.toResearcherId,
              e.window,
              e.jointPublicationCount,
              e.firstCollaborationYear,
              e.lastCollaborationYear,
              EdgeProvenanceView(
                e.provenance.runId,
                e.provenance.snapshot,
                e.provenance.policyVersion,
                e.provenance.coauthorEdgeId,
                e.provenance.evidenceTable
              )
            )
          }
        )
      },
      page.truncated,
      next,
      PageLinks(
        s"$base?${q.queryString(q.cursor)}",
        next.map(c => s"$base?${q.queryString(Some(c))}")
      )
    )
  }
}

object GraphService {
  val Dependency = "graph-exploration"
  val NeighborParams: Set[String] =
    Set("window", "edgeTypes", "depth", "limit", "timeoutMillis", "cursor")
}
