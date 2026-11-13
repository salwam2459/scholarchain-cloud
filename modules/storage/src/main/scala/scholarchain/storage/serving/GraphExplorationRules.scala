package scholarchain.storage.serving

import java.nio.charset.StandardCharsets
import java.util.Base64

import scala.collection.mutable
import scala.util.Try

import scholarchain.core.{
  EdgeType,
  IdNamespace,
  NodeType,
  Orcid,
  ResearcherId,
  StableId,
  TimeWindow
}
import scholarchain.storage.graph.ReadTemplates
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.CollaborationRules.R

/**
 * A position in the neighborhood order: (depth ascending, joint publication count of the item's
 * edge descending, neighbor ID ascending). A page "after" a position holds only items whose key is
 * strictly greater.
 */
final case class NeighborPosition(depth: Int, count: Long, neighborId: String)

/** A [[NeighborRequest]] whose every parameter passed [[GraphExplorationRules.check]]. */
final case class CheckedNeighborRequest(
    start: String,
    window: String,
    timeWindow: TimeWindow,
    edgeTypes: Vector[EdgeType],
    maxDepth: Int,
    limit: Int,
    after: Option[NeighborPosition],
    timeoutMillis: Long
)

/**
 * The parameter checks, cursor format, order, and bounded expansion that every
 * [[GraphExplorationPort]] implementation applies ([[NeptuneGraphExploration]] and
 * [[InMemoryGraphExploration]]), so they return the same pages for the same graph.
 */
object GraphExplorationRules {

  /**
   * The edge types the neighborhood reads serve: COAUTHORED_WITH, the windowed collaboration edge.
   */
  val SupportedEdgeTypes: Vector[EdgeType] = Vector(EdgeType.CoauthoredWith)

  /** The node types with a typed view. */
  val SupportedNodeTypes: Vector[NodeType] = Vector(NodeType.Researcher, NodeType.Work)

  private def invalid(m: String) = Left(InvalidParameters(m))

  /** The per-call deadline: the configured one, or the caller's, 1 to the configured one. */
  def timeout(t: Option[Long], l: GraphExplorationLimits): R[Long] =
    t match {
      case None                                         => Right(l.timeoutMillis)
      case Some(ms) if ms >= 1 && ms <= l.timeoutMillis => Right(ms)
      case Some(ms) => invalid(s"timeoutMillis $ms is outside 1 to timeout-ms ${l.timeoutMillis}")
    }

  /** The supported node type of a node ID, or why the ID is refused. */
  def nodeTypeOf(id: String): R[NodeType] =
    if (id == null || !StableId.isWellFormed(id)) invalid("nodeId is not a core stable ID")
    else
      SupportedNodeTypes.find(t => StableId.isWellFormed(id, t.idNamespaces)) match {
        case Some(t) => Right(t)
        case None =>
          invalid(
            s"nodeId is not a node of a supported type (${SupportedNodeTypes.map(_.wire).mkString(", ")})"
          )
      }

  /** Every check of a request before any store call (the window's load state is the adapter's). */
  def check(
      req: NeighborRequest,
      l: GraphExplorationLimits,
      servingRunId: String
  ): R[CheckedNeighborRequest] =
    if (req == null) invalid("request is null")
    else
      for {
        tw <- CollaborationRules.window(req.window)
        types <- edgeTypes(req.edgeTypes)
        start <- startNode(req.nodeId, types)
        d <-
          if (req.maxDepth >= 1 && req.maxDepth <= l.maxDepth) Right(req.maxDepth)
          else invalid(s"maxDepth ${req.maxDepth} is outside 1 to max-depth ${l.maxDepth}")
        n <-
          if (req.limit >= 1 && req.limit <= l.maxResultLimit) Right(req.limit)
          else invalid(s"limit ${req.limit} is outside 1 to max-result-limit ${l.maxResultLimit}")
        ms <- timeout(req.timeoutMillis, l)
        partial = CheckedNeighborRequest(start, req.window, tw, types, d, n, None, ms)
        after <- req.startAfter match {
          case null => invalid("startAfter is null")
          case None => Right(None)
          case Some(c) =>
            NeighborCursor.decode(c, l.maxCursorBytes, servingRunId, partial).map(Some(_))
        }
      } yield partial.copy(after = after)

  private def edgeTypes(ts: Vector[EdgeType]): R[Vector[EdgeType]] =
    if (ts == null || ts.isEmpty) invalid("edgeTypes is empty")
    else if (ts.contains(null)) invalid("edgeTypes holds null")
    else if (ts.distinct.size != ts.size) invalid("edgeTypes repeat")
    else
      ts.find(t => !SupportedEdgeTypes.contains(t)) match {
        case Some(t) =>
          invalid(
            s"edge type ${t.wire} is not supported (${SupportedEdgeTypes.map(_.wire).mkString(", ")})"
          )
        case None => Right(ts.sortBy(_.wire))
      }

  /** The start node must be of a node type every requested edge type joins. */
  private def startNode(id: String, types: Vector[EdgeType]): R[String] =
    if (id == null || !StableId.isWellFormed(id)) invalid("nodeId is not a core stable ID")
    else
      types.find(t =>
        !StableId.isWellFormed(id, (t.fromTypes ++ t.toTypes).flatMap(_.idNamespaces))
      ) match {
        case Some(t) => invalid(s"nodeId is not a node that ${t.wire} edges join")
        case None    => Right(id)
      }

  /** The neighborhood order. */
  val itemOrder: Ordering[NeighborItem] =
    Ordering.by((i: NeighborItem) => (i.depth, -i.edge.jointPublicationCount, i.neighborId))

  def positionOf(i: NeighborItem): NeighborPosition =
    NeighborPosition(i.depth, i.edge.jointPublicationCount, i.neighborId)

  /** True when `i` comes strictly after `p` in the neighborhood order. */
  def isAfter(i: NeighborItem, p: NeighborPosition): Boolean = {
    val c = i.edge.jointPublicationCount
    i.depth > p.depth || (i.depth == p.depth && (c < p.count || (c == p.count && i.neighborId > p.neighborId)))
  }

  private def depthOne(start: String, c: Coauthor): NeighborItem =
    NeighborItem(
      c.coauthorId,
      NodeType.Researcher,
      c.coauthorName,
      1,
      EdgeType.CoauthoredWith,
      CollaborationPath(Vector(start, c.coauthorId), Vector(PathHop(start, c.coauthorId, c.edge)))
    )

  /**
   * One page of the neighborhood (items and whether more follow), given the store's coauthor page
   * read `coauthors(researcherId, after, fetch)`: at most `fetch` coauthors of the researcher in
   * the window, in coauthor order (joint publication count descending, then ID), strictly after
   * `after` when given.
   *
   * Depth 1 reads one page of `limit + 1` from the store. A deeper request expands breadth first:
   * every node at depth 0 to `maxDepth - 1` is read with `fetch = maxFanout + 1` (more than
   * `maxFanout` coauthors, or more than `maxExpandedNodes` nodes to read, is ScanBoundExceeded).
   */
  def page(
      c: CheckedNeighborRequest,
      l: GraphExplorationLimits,
      coauthors: (String, Option[(Long, String)], Int) => R[Vector[Coauthor]]
  ): R[(Vector[NeighborItem], Boolean)] =
    if (c.maxDepth == 1)
      coauthors(c.start, c.after.map(p => (p.count, p.neighborId)), c.limit + 1).map { cs =>
        val items = cs.map(depthOne(c.start, _))
        (items.take(c.limit), items.size > c.limit)
      }
    else
      expand(c, l, coauthors).map { all =>
        val rest = c.after.fold(all)(p => all.filter(isAfter(_, p)))
        (rest.take(c.limit), rest.size > c.limit)
      }

  /** The full neighborhood up to `maxDepth`, in the neighborhood order. */
  private def expand(
      c: CheckedNeighborRequest,
      l: GraphExplorationLimits,
      coauthors: (String, Option[(Long, String)], Int) => R[Vector[Coauthor]]
  ): R[Vector[NeighborItem]] = {
    val paths = mutable.Map(c.start -> CollaborationPath(Vector(c.start), Vector.empty))
    val items = Vector.newBuilder[NeighborItem]
    var frontier = Vector(c.start)
    var expanded = 0
    var depth = 1
    var failure: Option[CollaborationReadError] = None
    while (failure.isEmpty && depth <= c.maxDepth && frontier.nonEmpty) {
      if (expanded.toLong + frontier.size > l.maxExpandedNodes)
        failure = Some(
          ScanBoundExceeded("neighbors", expanded.toLong + frontier.size, l.maxExpandedNodes)
        )
      else {
        // neighbor -> (its best coauthor row from the previous level); frontier is in ID order,
        // so on equal counts the smallest parent ID is kept.
        val best = mutable.Map.empty[String, Coauthor]
        val it = frontier.iterator
        while (failure.isEmpty && it.hasNext) {
          val u = it.next()
          if (Thread.currentThread().isInterrupted)
            failure = Some(Store(StorageError.Transient("neighbors", "interrupted")))
          else
            coauthors(u, None, l.maxFanout + 1) match {
              case Left(e) => failure = Some(e)
              case Right(cs) if cs.size > l.maxFanout =>
                failure = Some(ScanBoundExceeded("neighbors", l.maxFanout.toLong + 1, l.maxFanout))
              case Right(cs) =>
                expanded += 1
                cs.filterNot(x => paths.contains(x.coauthorId)).foreach { x =>
                  best.get(x.coauthorId) match {
                    case Some(b) if b.edge.jointPublicationCount >= x.edge.jointPublicationCount =>
                      ()
                    case _ => best(x.coauthorId) = x
                  }
                }
            }
        }
        if (failure.isEmpty) {
          val found = best.toVector.sortBy(_._1)
          found.foreach { case (v, x) =>
            val parent = paths(x.researcherId)
            val path = CollaborationPath(
              parent.researcherIds :+ v,
              parent.hops :+ PathHop(x.researcherId, v, x.edge)
            )
            paths(v) = path
            items += NeighborItem(
              v,
              NodeType.Researcher,
              x.coauthorName,
              depth,
              EdgeType.CoauthoredWith,
              path
            )
          }
          frontier = found.map(_._1)
          depth += 1
        }
      }
    }
    failure.toLeft(items.result().sorted(itemOrder))
  }

  /**
   * The page record, with the cursor of the next page when more items follow. Defensive encode-time
   * check: a cursor longer than `maxCursorBytes` is never emitted (decode would refuse it, so
   * paging would silently break); the read fails instead with a typed store error naming the
   * lengths. The startup floor ([[NeighborCursor.floor]]) makes this unreachable for a correctly
   * built adapter.
   */
  def pageOf(
      c: CheckedNeighborRequest,
      servingRunId: String,
      maxCursorBytes: Int,
      items: Vector[NeighborItem],
      more: Boolean
  ): R[NeighborPage] = {
    val next =
      if (more && items.nonEmpty)
        Some(NeighborCursor.encode(servingRunId, c, positionOf(items.last)))
      else None
    next match {
      case Some(cursor) if cursor.length > maxCursorBytes =>
        Left(
          Store(
            StorageError.Permanent(
              "neighbors/cursor",
              s"the next-page cursor is ${cursor.length} bytes, above max-cursor-bytes " +
                s"$maxCursorBytes; raise max-cursor-bytes to at least the floor"
            )
          )
        )
      case _ => Right(NeighborPage(c.start, c.window, c.maxDepth, items, next, next.isDefined))
    }
  }
}

/**
 * The opaque neighborhood cursor: unpadded base64url of a compact JSON object holding the format
 * version, the serving run, the request it belongs to (start node, window, edge types, maxDepth),
 * and the position of the last item returned. A cursor is untrusted input: it is length-bounded
 * before decoding, every field is checked, and a cursor of another request or serving run is
 * refused (so a page can never silently continue a different neighborhood).
 */
object NeighborCursor {
  val Version = 1

  /**
   * The longest stable ID of each researcher namespace, from the core ID rules: a hashed ID is
   * `<namespace>:v1:<64 hex>` (fixed length, built with core `StableId.derive`); an ORCID ID is
   * `researcher:v1:orcid:` plus the fixed 19-character ORCID form (built with core
   * `ResearcherId.orcid` from the all-zero base and its check character).
   */
  lazy val LongestResearcherId: String = {
    val orcid =
      ResearcherId.orcid {
        val base = "0" * 15
        (base + Orcid.checkCharacter(base)).grouped(4).mkString("-")
      }
    val hashed = IdNamespace.researcherNamespaces
      .filter(IdNamespace.hashed.contains)
      .map(ns => StableId.derive(ns, Vector("")))
    (orcid +: hashed)
      .map(_.fold(e => throw new IllegalStateException(s"core ID rule changed: $e"), identity))
      .maxBy(_.length)
  }

  /** A run ID (core `run:v1:<64 hex>`, fixed length). */
  lazy val LongestRunId: String =
    StableId
      .derive(IdNamespace.Run, Vector(""))
      .fold(e => throw new IllegalStateException(s"core ID rule changed: $e"), identity)

  /**
   * The floor of `max-cursor-bytes`: the length of the longest cursor a neighborhood of depth up to
   * `maxDepth` over the loaded `windows` can emit. It is computed by encoding the worst case with
   * the real encoder: the longest run ID, the longest researcher ID as both start node and
   * neighbor, the longest loaded window, every supported edge type, `maxDepth` as maxDepth and
   * depth, and the largest exact count (2^53 - 1), plus the JSON and base64url overhead. Every
   * other cursor is at most this long (IDs are ASCII, so no JSON escaping grows them).
   */
  def floor(maxDepth: Int, windows: Vector[String]): Int = {
    val id = LongestResearcherId
    val window = if (windows.isEmpty) "" else windows.maxBy(_.length)
    val c = CheckedNeighborRequest(
      id,
      window,
      TimeWindow(0, 0),
      GraphExplorationRules.SupportedEdgeTypes.sortBy(_.wire),
      maxDepth,
      1,
      None,
      1L
    )
    encode(LongestRunId, c, NeighborPosition(maxDepth, ReadTemplates.MaxExactCount, id)).length
  }

  def encode(servingRunId: String, c: CheckedNeighborRequest, p: NeighborPosition): String = {
    val json = ujson.Obj(
      "v" -> Version,
      "run" -> servingRunId,
      "node" -> c.start,
      "window" -> c.window,
      "types" -> ujson.Arr.from(c.edgeTypes.map(t => ujson.Str(t.wire))),
      "maxDepth" -> c.maxDepth,
      "depth" -> p.depth,
      "count" -> p.count.toDouble,
      "id" -> p.neighborId
    )
    Base64.getUrlEncoder.withoutPadding
      .encodeToString(ujson.write(json).getBytes(StandardCharsets.UTF_8))
  }

  private val Keys = Set("v", "run", "node", "window", "types", "maxDepth", "depth", "count", "id")
  private val Token = "[A-Za-z0-9_-]+".r

  def decode(
      token: String,
      maxBytes: Int,
      servingRunId: String,
      c: CheckedNeighborRequest
  ): R[NeighborPosition] = {
    def bad(why: String) = Left(InvalidParameters(s"startAfter cursor: $why"))
    if (token == null || token.isEmpty) bad("empty")
    else if (token.length > maxBytes) bad(s"longer than max-cursor-bytes $maxBytes")
    else if (!Token.matches(token)) bad("not base64url")
    else
      Try(new String(Base64.getUrlDecoder.decode(token), StandardCharsets.UTF_8)).toOption
        .flatMap(s => Try(ujson.read(s)).toOption) match {
        case Some(ujson.Obj(m)) if m.keySet == Keys =>
          def str(k: String) = m(k) match { case ujson.Str(s) => Some(s); case _ => None }
          def num(k: String) = m(k) match {
            case ujson.Num(n) if n.isWhole && n >= 1 && n <= 9.007199254740991e15 => Some(n.toLong)
            case _                                                                => None
          }
          val types = m("types") match {
            case ujson.Arr(xs) => Some(xs.toVector.collect { case ujson.Str(s) => s })
            case _             => None
          }
          (num("v"), str("run"), str("node"), str("window"), types) match {
            case (Some(v), _, _, _, _) if v != Version => bad(s"unknown version $v")
            case (_, Some(run), _, _, _) if run != servingRunId =>
              bad("from another serving run; restart from the first page")
            case (_, Some(_), Some(node), Some(window), Some(ts))
                if node == c.start && window == c.window && ts == c.edgeTypes.map(_.wire) &&
                  num("maxDepth").contains(c.maxDepth.toLong) =>
              (num("depth"), num("count"), str("id")) match {
                case (Some(d), Some(n), Some(id))
                    if d <= c.maxDepth && id != c.start &&
                      StableId.isWellFormed(id, IdNamespace.researcherNamespaces) =>
                  Right(NeighborPosition(d.toInt, n, id))
                case _ => bad("position is malformed")
              }
            case (Some(_), Some(_), Some(_), Some(_), Some(_)) =>
              bad("belongs to a different request (node, window, edge types, or maxDepth)")
            case _ => bad("malformed")
          }
        case _ => bad("malformed")
      }
  }
}
