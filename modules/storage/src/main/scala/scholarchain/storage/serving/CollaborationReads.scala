package scholarchain.storage.serving

import scholarchain.core.CollaborationMetric
import scholarchain.storage.config.{NeptuneSettings, ServingReadSettings, ServingTableNames}
import scholarchain.storage.ports._
import scholarchain.storage.retry.Retrier

/**
 * The production [[CollaborationReadPort]]: metrics, rankings, communities, components, and edge
 * support from the DynamoDB serving tables; coauthors, edges, and paths from Neptune. Both halves
 * read the same serving run and share one [[ReadDeadline]]; [[close]] stops its threads.
 */
final class CollaborationReads(
    dynamo: DynamoDbCollaborationReads,
    graph: NeptuneCollaborationReads,
    deadline: ReadDeadline
) extends CollaborationReadPort
    with AutoCloseable {

  def researcherMetrics(ids: Vector[String], window: String) =
    dynamo.researcherMetrics(ids, window)
  def rankResearchers(metric: CollaborationMetric, window: String, limit: Int) =
    dynamo.rankResearchers(metric, window, limit)
  def community(communityId: String, window: String) = dynamo.community(communityId, window)
  def communityMembers(communityId: String, window: String, limit: Int) =
    dynamo.communityMembers(communityId, window, limit)
  def crossCommunityEdges(communityId: String, window: String, limit: Int) =
    dynamo.crossCommunityEdges(communityId, window, limit)
  def neighboringCommunities(communityId: String, window: String, limit: Int) =
    dynamo.neighboringCommunities(communityId, window, limit)
  def component(componentId: String, window: String) = dynamo.component(componentId, window)
  def coauthorsOf(researcherId: String, window: String, limit: Int) =
    graph.coauthorsOf(researcherId, window, limit)
  def coauthorEdge(graphEdgeId: String) = graph.coauthorEdge(graphEdgeId)
  def coauthorEdgeSupport(coauthorEdgeId: String, window: String, limit: Int) =
    dynamo.coauthorEdgeSupport(coauthorEdgeId, window, limit)
  def shortestPaths(from: String, to: String, window: String, maxDepth: Int, limit: Int) =
    graph.shortestPaths(from, to, window, maxDepth, limit)

  def close(): Unit = deadline.close()
}

object CollaborationReads {

  /**
   * Builds the port from configuration. `tables` are the resolved (prefixed) serving table names;
   * `store` and `graph` should be built with read-only credentials and the API-call timeout
   * `read.timeoutMillis` (`DynamoDbItemStore.client(region, timeout)`, `NeptuneData.client(
   * endpoint, region, timeout)`).
   */
  def fromSettings(
      store: ItemStore,
      tables: ServingTableNames,
      read: ServingReadSettings,
      queryPageLimit: Int,
      neptune: NeptuneSettings,
      graph: GraphReadPort,
      retrier: Retrier
  ): Either[String, CollaborationReads] = {
    val limits = read.limits(neptune.maxPathDepth)
    val deadline =
      new ReadDeadline(read.timeoutMillis, read.maxConcurrentReads, read.maxQueuedReads)
    NeptuneCollaborationReads(graph, neptune, read.runId, limits, deadline) match {
      case Left(e) => deadline.close(); Left(e)
      case Right(g) =>
        val d = new DynamoDbCollaborationReads(
          store,
          tables,
          read,
          limits,
          queryPageLimit,
          retrier,
          deadline
        )
        Right(new CollaborationReads(d, g, deadline))
    }
  }
}
