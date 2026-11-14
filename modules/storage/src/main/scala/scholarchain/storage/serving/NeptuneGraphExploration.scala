package scholarchain.storage.serving

import scholarchain.core.{EdgeType, NodeType, TimeWindow}
import scholarchain.storage.config.{GraphExplorationSettings, NeptuneSettings}
import scholarchain.storage.graph.{CollaborationTemplates, ResearcherIdentityRows}
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.CollaborationRules._

/**
 * The Neptune [[GraphExplorationPort]]: typed node reads (`researcher-node`, `work-node`) and
 * neighborhoods over COAUTHORED_WITH (`coauthors-of`, `coauthors-after`), all allowlisted templates
 * run through the read-only [[GraphReadPort]]. Rules ([[GraphExplorationRules]]):
 *
 *   - A window is loaded when it is one of the configured graph windows (`neptune.windows`).
 *   - Every edge is checked exactly as in [[NeptuneCollaborationReads]] (core IDs, window, counts,
 *     years, serving run); a node must be from the serving run too.
 *   - A RESEARCHER node's identity properties are decoded with the `researcher-identity` decoder
 *     when any of them is present; a partial or malformed identity refuses the read.
 *   - Each call runs under its own deadline on this adapter's own bounded pool (configured in
 *     `graph-exploration`), so exploration never holds the threads of the other serving reads. A
 *     timeout names the template in flight. [[close]] stops the pool.
 */
final class NeptuneGraphExploration private (
    graph: GraphReadPort,
    windows: Vector[String],
    servingRunId: String,
    val limits: GraphExplorationLimits,
    deadline: ReadDeadline
) extends GraphExplorationPort
    with AutoCloseable {

  private val decoder = new NeptuneRowDecoder(servingRunId)
  import decoder._

  def supportedEdgeTypes: Vector[EdgeType] = GraphExplorationRules.SupportedEdgeTypes
  def supportedNodeTypes: Vector[NodeType] = GraphExplorationRules.SupportedNodeTypes

  private def windowLoaded(w: String): R[TimeWindow] =
    CollaborationRules
      .window(w)
      .flatMap(tw =>
        if (windows.contains(w)) Right(tw) else Left(WindowNotLoaded(w, windows.sorted, "neptune"))
      )

  private val identityColumns: Vector[String] =
    ResearcherIdentityRows.Columns.filterNot(c =>
      c == "researcherId" || c == ResearcherIdentityRows.PropertiesWindow
    )

  /** The node, read with its template (no deadline of its own: callers run it under theirs). */
  private def nodeTemplate(t: NodeType): String =
    if (t == NodeType.Researcher) CollaborationTemplates.ResearcherNode
    else CollaborationTemplates.WorkNode

  private def readNode(id: String, t: NodeType, step: String => Unit): R[Option[GraphNodeView]] = {
    val template = nodeTemplate(t)
    val param = if (t == NodeType.Researcher) "researcherId" else "workId"
    step(template)
    NeptuneRowDecoder.read(graph, template, Map(param -> QueryParam.Text(id))).flatMap {
      case Vector() => Right(None)
      case Vector(row) =>
        val m = row.value.toMap
        val decoded: Either[String, GraphNodeView] =
          if (t == NodeType.Researcher)
            for {
              rid <- str(m, "researcherId")
              _ <- ServingCodec.check(rid == id, s"row is node $rid, not $id")
              name <- str(m, "name")
              source <- nodeSource(m, id)
              identity <-
                if (identityColumns.forall(c => m.get(c).forall(_ == ujson.Null))) Right(None)
                else
                  ResearcherIdentityRows
                    .decode(row)
                    .left
                    .map(e => s"identity: $e")
                    .flatMap(i =>
                      if (i.researcherId == id) Right(Some(i))
                      else Left(s"identity is of ${i.researcherId}, not $id")
                    )
            } yield ResearcherNodeView(id, name, identity, source)
          else
            for {
              wid <- str(m, "workId")
              _ <- ServingCodec.check(wid == id, s"row is node $wid, not $id")
              title <- str(m, "title")
              source <- nodeSource(m, id)
            } yield WorkNodeView(id, title, source)
        decoded.map(Some(_)).left.map(Malformed(template, _))
      case rows => Left(Malformed(template, s"${rows.size} rows for one node ID"))
    }
  }

  def node(nodeId: String, timeoutMillis: Option[Long]): R[Option[GraphNodeView]] =
    for {
      t <- GraphExplorationRules.nodeTypeOf(nodeId)
      ms <- GraphExplorationRules.timeout(timeoutMillis, limits)
      out <- deadline.runWithin("node", ms, nodeTemplate(t))(step => readNode(nodeId, t, step))
    } yield out

  def neighbors(request: NeighborRequest): R[Option[NeighborPage]] =
    for {
      c <- GraphExplorationRules.check(request, limits, servingRunId)
      w <- windowLoaded(c.window)
      out <- deadline.runWithin("neighbors", c.timeoutMillis, nodeTemplate(NodeType.Researcher)) {
        step =>
          readNode(c.start, NodeType.Researcher, step).flatMap {
            case None => Right(None)
            case Some(_) =>
              GraphExplorationRules
                .page(
                  c,
                  limits,
                  (r, after, fetch) =>
                    NeptuneRowDecoder
                      .coauthorPage(graph, decoder, r, c.window, w, fetch, after, step)
                )
                .flatMap { case (items, more) =>
                  GraphExplorationRules
                    .pageOf(c, servingRunId, limits.maxCursorBytes, items, more)
                    .map(Some(_))
                }
          }
      }
    } yield out

  def close(): Unit = deadline.close()
}

object NeptuneGraphExploration {

  /**
   * The adapter, or why the bounds do not fit the graph's allowlist: the page size and the fanout
   * must be at most `neptune.max-result-limit` (every coauthor read takes one more row than it
   * keeps, and the templates accept at most `max-result-limit + 1`); and `max-cursor-bytes` must be
   * at least [[NeighborCursor.floor]] of `max-depth` and `neptune.windows`, so every cursor the
   * adapter emits is one it accepts back.
   */
  def apply(
      graph: GraphReadPort,
      neptune: NeptuneSettings,
      servingRunId: String,
      settings: GraphExplorationSettings
  ): Either[String, NeptuneGraphExploration] = {
    val l = settings.limits
    if (l.maxResultLimit > neptune.maxResultLimit)
      Left(
        s"graph-exploration.max-result-limit ${l.maxResultLimit} exceeds neptune.max-result-limit ${neptune.maxResultLimit}"
      )
    else if (l.maxFanout > neptune.maxResultLimit)
      Left(
        s"graph-exploration.max-fanout ${l.maxFanout} exceeds neptune.max-result-limit ${neptune.maxResultLimit}"
      )
    else if (l.maxCursorBytes < NeighborCursor.floor(l.maxDepth, neptune.windows))
      Left(
        s"graph-exploration.max-cursor-bytes ${l.maxCursorBytes} is below the floor " +
          s"${NeighborCursor.floor(l.maxDepth, neptune.windows)}: the longest cursor this graph " +
          s"can emit (max-depth ${l.maxDepth}, longest loaded window, longest run and researcher IDs)"
      )
    else
      Right(
        new NeptuneGraphExploration(
          graph,
          neptune.windows,
          servingRunId,
          l,
          new ReadDeadline(l.timeoutMillis, settings.maxConcurrentReads, settings.maxQueuedReads)
        )
      )
  }
}
