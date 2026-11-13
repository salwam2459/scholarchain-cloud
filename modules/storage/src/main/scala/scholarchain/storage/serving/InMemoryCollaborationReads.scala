package scholarchain.storage.serving

import scala.collection.mutable

import scholarchain.core.CollaborationMetric
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.CollaborationRules._

/**
 * Typed collaboration facts held in memory, as the serving tables and the graph hold them for one
 * run. Community members are the `community` parts of `metrics`.
 *
 * @param loadedWindows
 *   the windows that count as loaded (for every table); any other window is WindowNotLoaded
 */
final case class CollaborationSnapshot(
    loadedWindows: Vector[String],
    metrics: Vector[ResearcherMetrics],
    rankings: Vector[RankedValue],
    communities: Vector[CommunityRecord],
    components: Vector[ComponentRecord],
    crossEdges: Vector[CrossCommunityEdge],
    coauthorEdges: Vector[CoauthorEdge],
    researcherNames: Map[String, String],
    support: Vector[SupportingWork]
)

/**
 * A pure in-memory [[CollaborationReadPort]] over a [[CollaborationSnapshot]], for consumers' tests
 * (it needs no storage test fakes). It applies the same parameter checks, bounds, orders,
 * truncation rule, and window rule as the DynamoDB and Neptune adapters ([[CollaborationRules]]),
 * so on the same facts both return the same records. Differences, by design: it never times out, it
 * does not re-check the snapshot's internal consistency (the adapters refuse inconsistent stored
 * rows as Malformed), and when more shortest paths exist than `limit` it keeps the first ones in
 * path order, while Neptune chooses which `limit + 1` paths it returns.
 */
final class InMemoryCollaborationReads(
    snapshot: CollaborationSnapshot,
    limits: CollaborationReadLimits
) extends CollaborationReadPort {

  private def loaded(w: String, table: String): R[Unit] =
    CollaborationRules.window(w).flatMap { _ =>
      if (snapshot.loadedWindows.contains(w)) Right(())
      else Left(WindowNotLoaded(w, snapshot.loadedWindows.sorted, table))
    }

  def researcherMetrics(
      researcherIds: Vector[String],
      window: String
  ): R[Vector[(String, Option[ResearcherMetrics])]] =
    for {
      ids <- CollaborationRules.researcherIds(researcherIds, limits)
      _ <- loaded(window, "researcher-metrics")
    } yield ids.map(id =>
      id -> snapshot.metrics.find(m => m.researcherId == id && m.window == window)
    )

  def rankResearchers(
      metric: CollaborationMetric,
      window: String,
      limit: Int
  ): R[Bounded[RankedValue]] =
    for {
      m <- rankedMetric(metric)
      n <- CollaborationRules.limit(limit, limits)
      _ <- loaded(window, ServingTables.RankingsTable)
      rows = snapshot.rankings
        .filter(r => r.metric == m && r.window == window)
        .sortBy(_.rank)
        .take(n + 1)
      b <- CollaborationRules.ranking("rankResearchers", rows, n)
    } yield b

  private def communityOf(c: String, w: String) =
    snapshot.communities.find(x => x.communityId == c && x.window == w)

  def community(communityId: String, window: String): R[Option[CommunityRecord]] =
    for {
      c <- label(communityId, "community ID", limits)
      _ <- loaded(window, ServingTables.CommunitiesTable)
    } yield communityOf(c, window)

  def communityMembers(
      communityId: String,
      window: String,
      limit: Int
  ): R[Option[Bounded[CommunityMembership]]] =
    for {
      c <- label(communityId, "community ID", limits)
      n <- CollaborationRules.limit(limit, limits)
      _ <- loaded(window, ServingTables.CommunitiesTable)
    } yield communityOf(c, window).map { _ =>
      val ms = snapshot.metrics
        .filter(_.window == window)
        .flatMap(_.community)
        .filter(_.communityId == c)
        .sortBy(_.researcherId)
      bounded(ms.take(n + 1), n)
    }

  private def edgesOf(c: String, w: String) =
    snapshot.crossEdges
      .filter(e => e.window == w && (e.communityA == c || e.communityB == c))
      .sortBy(_.edgeId)

  def crossCommunityEdges(
      communityId: String,
      window: String,
      limit: Int
  ): R[Option[Bounded[CrossCommunityEdge]]] =
    for {
      c <- label(communityId, "community ID", limits)
      n <- CollaborationRules.limit(limit, limits)
      _ <- loaded(window, ServingTables.CrossEdgesTable)
    } yield communityOf(c, window).map(_ => bounded(edgesOf(c, window).take(n + 1), n))

  def neighboringCommunities(
      communityId: String,
      window: String,
      limit: Int
  ): R[Option[Bounded[NeighboringCommunity]]] =
    for {
      c <- label(communityId, "community ID", limits)
      n <- CollaborationRules.limit(limit, limits)
      _ <- loaded(window, ServingTables.CrossEdgesTable)
      out <- communityOf(c, window) match {
        case None => Right(None)
        case Some(row) if row.crossCommunityEdgeCount > limits.maxNeighborScanEdges.toLong =>
          Left(
            ScanBoundExceeded(
              "neighboringCommunities",
              row.crossCommunityEdgeCount,
              limits.maxNeighborScanEdges
            )
          )
        case Some(_) =>
          CollaborationRules
            .neighbors(c, window, edgesOf(c, window), n, limits.maxNeighborEdgeIds)
            .left
            .map(Malformed("neighboringCommunities", _))
            .map(Some(_))
      }
    } yield out

  def component(componentId: String, window: String): R[Option[ComponentRecord]] =
    for {
      c <- label(componentId, "component ID", limits)
      _ <- loaded(window, ServingTables.ComponentsTable)
    } yield snapshot.components.find(x => x.componentId == c && x.window == window)

  private def edgesIn(w: String) = snapshot.coauthorEdges.filter(_.window == w)

  def coauthorsOf(researcherId: String, window: String, limit: Int): R[Bounded[Coauthor]] =
    for {
      r <- researcher(researcherId)
      n <- CollaborationRules.limit(limit, limits)
      _ <- loaded(window, "neptune")
    } yield {
      val cs = edgesIn(window).collect {
        case e if e.researcherA == r || e.researcherB == r =>
          val other = if (e.researcherA == r) e.researcherB else e.researcherA
          Coauthor(r, other, snapshot.researcherNames.get(other), e)
      }
      bounded(cs.sorted(coauthorOrder).take(n + 1), n)
    }

  def coauthorEdge(graphEdgeId: String): R[Option[CoauthorEdge]] =
    CollaborationRules
      .graphEdgeId(graphEdgeId)
      .map(id => snapshot.coauthorEdges.find(_.graphEdgeId == id))

  def coauthorEdgeSupport(
      coauthorEdgeId: String,
      window: String,
      limit: Int
  ): R[Bounded[SupportingWork]] =
    for {
      e <- CollaborationRules.coauthorEdgeId(coauthorEdgeId)
      n <- CollaborationRules.limit(limit, limits)
      _ <- loaded(window, ServingTables.SupportTable)
      ws = snapshot.support.filter(_.edgeId == e).sortBy(_.workId)
      _ <- ws.find(_.window != window) match {
        case Some(x) =>
          Left(InvalidParameters(s"coauthor edge $e belongs to window ${x.window}, not $window"))
        case None => Right(())
      }
    } yield bounded(ws.take(n + 1), n)

  def shortestPaths(
      from: String,
      to: String,
      window: String,
      maxDepth: Int,
      limit: Int
  ): R[ShortestPaths] =
    for {
      a <- researcher(from, "fromResearcherId")
      b <- researcher(to, "toResearcherId")
      _ <-
        if (a == b) Left(InvalidParameters("fromResearcherId equals toResearcherId")) else Right(())
      d <- CollaborationRules.depth(maxDepth, limits)
      n <- CollaborationRules.limit(limit, limits)
      _ <- loaded(window, "neptune")
    } yield {
      val edges = edgesIn(window)
      val adj = mutable.Map.empty[String, Vector[(String, CoauthorEdge)]]
      edges.foreach { e =>
        adj(e.researcherA) = adj.getOrElse(e.researcherA, Vector.empty) :+ (e.researcherB -> e)
        adj(e.researcherB) = adj.getOrElse(e.researcherB, Vector.empty) :+ (e.researcherA -> e)
      }
      def distances(src: String): Map[String, Int] = {
        val dist = mutable.Map(src -> 0)
        val queue = mutable.Queue(src)
        while (queue.nonEmpty) {
          val u = queue.dequeue()
          adj.getOrElse(u, Vector.empty).foreach { case (v, _) =>
            if (!dist.contains(v)) { dist(v) = dist(u) + 1; queue.enqueue(v) }
          }
        }
        dist.toMap
      }
      val fromA = distances(a)
      fromA.get(b).filter(_ <= d) match {
        case None =>
          ShortestPaths(a, b, window, d, None, Bounded(Vector.empty, n, truncated = false))
        case Some(dist) =>
          val toB = distances(b)
          val out = Vector.newBuilder[CollaborationPath]
          var count = 0
          def walk(u: String, ids: Vector[String], hops: Vector[PathHop]): Unit =
            if (count <= n) {
              if (u == b) { out += CollaborationPath(ids, hops); count += 1 }
              else
                adj.getOrElse(u, Vector.empty).sortBy(_._1).foreach { case (v, e) =>
                  if (fromA.get(v).contains(ids.size) && toB.get(v).contains(dist - ids.size))
                    walk(v, ids :+ v, hops :+ PathHop(u, v, e))
                }
            }
          walk(a, Vector(a), Vector.empty)
          ShortestPaths(a, b, window, d, Some(dist), bounded(out.result().take(n + 1), n))
      }
    }
}
