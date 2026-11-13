package scholarchain.storage.serving

import scholarchain.core.{EdgeType, NodeType}
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.CollaborationRules._

/**
 * A pure in-memory [[GraphExplorationPort]] over loaded graph facts, for consumers' tests (it needs
 * no storage test fakes). It applies the same checks, bounds, order, cursor, and expansion as
 * [[NeptuneGraphExploration]] ([[GraphExplorationRules]]), so on the same facts both return the
 * same pages and the same errors. Differences, by design: it never times out (a `timeoutMillis` is
 * still checked against the bound) and it does not re-check the facts' consistency.
 *
 * @param nodes
 *   the graph nodes (researcher and work views); a neighborhood of a researcher not listed here is
 *   None, as in the graph
 * @param snapshot
 *   the coauthor edges (`coauthorEdges`), coauthor names (`researcherNames`), and loaded windows
 *   (`loadedWindows`, the graph windows)
 * @param servingRunId
 *   the run the cursors are bound to
 */
final class InMemoryGraphExploration(
    nodes: Vector[GraphNodeView],
    snapshot: CollaborationSnapshot,
    servingRunId: String,
    val limits: GraphExplorationLimits
) extends GraphExplorationPort {

  def supportedEdgeTypes: Vector[EdgeType] = GraphExplorationRules.SupportedEdgeTypes
  def supportedNodeTypes: Vector[NodeType] = GraphExplorationRules.SupportedNodeTypes

  def node(nodeId: String, timeoutMillis: Option[Long]): R[Option[GraphNodeView]] =
    for {
      t <- GraphExplorationRules.nodeTypeOf(nodeId)
      _ <- GraphExplorationRules.timeout(timeoutMillis, limits)
    } yield nodes.find(n => n.nodeId == nodeId && n.nodeType == t)

  private def coauthors(window: String)(
      r: String,
      after: Option[(Long, String)],
      fetch: Int
  ): R[Vector[Coauthor]] = {
    val all = snapshot.coauthorEdges
      .filter(e => e.window == window && (e.researcherA == r || e.researcherB == r))
      .map { e =>
        val other = if (e.researcherA == r) e.researcherB else e.researcherA
        Coauthor(r, other, snapshot.researcherNames.get(other), e)
      }
      .sorted(coauthorOrder)
    val rest = after.fold(all) { case (count, id) =>
      all.filter(c =>
        c.edge.jointPublicationCount < count ||
          (c.edge.jointPublicationCount == count && c.coauthorId > id)
      )
    }
    Right(rest.take(fetch))
  }

  def neighbors(request: NeighborRequest): R[Option[NeighborPage]] =
    for {
      c <- GraphExplorationRules.check(request, limits, servingRunId)
      _ <-
        if (snapshot.loadedWindows.contains(c.window)) Right(())
        else Left(WindowNotLoaded(c.window, snapshot.loadedWindows.sorted, "neptune"))
      out <-
        if (!nodes.exists(n => n.nodeId == c.start && n.nodeType == NodeType.Researcher))
          Right(None)
        else
          GraphExplorationRules.page(c, limits, coauthors(c.window)).flatMap { case (items, more) =>
            GraphExplorationRules
              .pageOf(c, servingRunId, limits.maxCursorBytes, items, more)
              .map(Some(_))
          }
    } yield out
}
