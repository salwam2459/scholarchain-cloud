package scholarchain.storage.graph

import scholarchain.core.IdNamespace

/**
 * The read templates behind the typed graph reads of `CollaborationReadPort` (Phase 9). Every one
 * takes a `fetchLimit` (one more than the caller's limit, so truncation is exact) or reads one edge
 * by ID, and returns per edge everything the graph holds about its origin: graph edge ID, coauthor
 * edge ID (`sourceEvidence`), window, joint publication count, first and last collaboration year,
 * policy version, evidence table, run ID, and snapshot.
 *
 * | id                    | parameters                                            |
 * |:----------------------|:------------------------------------------------------|
 * | coauthors-of          | researcherId, window, fetchLimit                      |
 * | coauthor-edge         | edgeId                                                |
 * | shortest-paths-d1..dN | fromResearcherId, toResearcherId, window, fetchLimit  |
 * | coauthors-after       | researcherId, window, afterCount, afterId, fetchLimit |
 * | researcher-node       | researcherId                                          |
 * | work-node             | workId                                                |
 *
 * `coauthors-after` is the keyset continuation of `coauthors-of` (Phase 10 graph exploration): the
 * coauthors strictly after (`afterCount`, `afterId`) in the order joint publication count
 * descending, then coauthor ID, so consecutive pages neither repeat nor skip a coauthor. The node
 * templates return the node's `name`, `runId`, and `snapshot`; `researcher-node` also returns every
 * `researcher-identity` property under the same aliases as `researcher-candidates-by-name` (an
 * absent property is null), so the same decoder reads both.
 *
 * `shortest-paths-d<d>` matches paths of exactly `d` hops (`*d..d`): openCypher accepts no
 * parameter in a variable-length pattern, so there is one allowlisted template per depth, from 1 to
 * the configured `neptune.max-path-depth`, and a caller's smaller depth bound is enforced by which
 * templates are run. The shortest-path read runs d = 1, 2, ... and stops at the first depth with a
 * path, so every returned path is a shortest one (and therefore simple). The store chooses which
 * paths are returned when there are more than `fetchLimit`; the adapter orders what it gets.
 */
object CollaborationTemplates {
  val CoauthorsOf = "coauthors-of"
  val CoauthorEdge = "coauthor-edge"
  def shortestPaths(depth: Int): String = s"shortest-paths-d$depth"
  val CoauthorsAfter = "coauthors-after"
  val ResearcherNode = "researcher-node"
  val WorkNode = "work-node"

  private val Researcher = ParamKind.StableIdOf(IdNamespace.researcherNamespaces)

  private val EdgeFields =
    """edgeId: id(e), coauthorEdgeId: e.sourceEvidence, window: e.window,
      |    jointPublicationCount: e.jointPublicationCount,
      |    firstCollaborationYear: e.firstCollaborationYear,
      |    lastCollaborationYear: e.lastCollaborationYear, policyVersion: e.policyVersion,
      |    evidenceTable: e.evidenceTable, runId: e.runId, snapshot: e.snapshot""".stripMargin

  def coauthorsOf: ReadTemplate =
    ReadTemplate(
      CoauthorsOf,
      s"""MATCH (r:RESEARCHER)-[e:COAUTHORED_WITH]-(c:RESEARCHER)
         |WHERE id(r) = $$researcherId AND e.window = $$window
         |RETURN id(c) AS coauthorId, c.name AS name, {$EdgeFields} AS edge,
         |  e.jointPublicationCount AS jointPublicationCount
         |ORDER BY jointPublicationCount DESC, coauthorId
         |LIMIT $$fetchLimit""".stripMargin,
      Map(
        "researcherId" -> Researcher,
        "window" -> ParamKind.Window,
        "fetchLimit" -> ParamKind.FetchLimit
      )
    )

  def coauthorEdge: ReadTemplate =
    ReadTemplate(
      CoauthorEdge,
      s"""MATCH (a:RESEARCHER)-[e:COAUTHORED_WITH]->(b:RESEARCHER) WHERE id(e) = $$edgeId
         |RETURN id(a) AS researcherA, id(b) AS researcherB, {$EdgeFields} AS edge""".stripMargin,
      Map("edgeId" -> ParamKind.StableIdOf(Vector(IdNamespace.GraphEdge)))
    )

  def shortestPathsAt(depth: Int): ReadTemplate =
    ReadTemplate(
      shortestPaths(depth),
      s"""MATCH p = (a:RESEARCHER)-[:COAUTHORED_WITH*$depth..$depth]-(b:RESEARCHER)
         |WHERE id(a) = $$fromResearcherId AND id(b) = $$toResearcherId
         |  AND all(e IN relationships(p) WHERE e.window = $$window)
         |RETURN [n IN nodes(p) | id(n)] AS researcherIds,
         |  [e IN relationships(p) | {$EdgeFields}] AS hops
         |LIMIT $$fetchLimit""".stripMargin,
      Map(
        "fromResearcherId" -> Researcher,
        "toResearcherId" -> Researcher,
        "window" -> ParamKind.Window,
        "fetchLimit" -> ParamKind.FetchLimit
      )
    )

  def coauthorsAfter: ReadTemplate =
    ReadTemplate(
      CoauthorsAfter,
      s"""MATCH (r:RESEARCHER)-[e:COAUTHORED_WITH]-(c:RESEARCHER)
         |WHERE id(r) = $$researcherId AND e.window = $$window
         |  AND (e.jointPublicationCount < $$afterCount
         |    OR (e.jointPublicationCount = $$afterCount AND id(c) > $$afterId))
         |RETURN id(c) AS coauthorId, c.name AS name, {$EdgeFields} AS edge,
         |  e.jointPublicationCount AS jointPublicationCount
         |ORDER BY jointPublicationCount DESC, coauthorId
         |LIMIT $$fetchLimit""".stripMargin,
      Map(
        "researcherId" -> Researcher,
        "window" -> ParamKind.Window,
        "afterCount" -> ParamKind.Count,
        "afterId" -> Researcher,
        "fetchLimit" -> ParamKind.FetchLimit
      )
    )

  /** The RETURN aliases of the researcher identity, as in `researcher-candidates-by-name`. */
  private def identityReturns: String =
    ResearcherIdentityRows.Columns
      .filterNot(c => c == "researcherId" || c == ResearcherIdentityRows.PropertiesWindow)
      .map(c => s"r.$c AS $c")
      .:+(s"r.${GraphRecords.MetricsWindow} AS ${ResearcherIdentityRows.PropertiesWindow}")
      .grouped(3)
      .map(_.mkString(", "))
      .mkString(",\n  ")

  def researcherNode: ReadTemplate =
    ReadTemplate(
      ResearcherNode,
      s"""MATCH (r:RESEARCHER) WHERE id(r) = $$researcherId
         |RETURN id(r) AS researcherId, r.name AS name, r.runId AS runId, r.snapshot AS snapshot,
         |  $identityReturns""".stripMargin,
      Map("researcherId" -> Researcher)
    )

  def workNode: ReadTemplate =
    ReadTemplate(
      WorkNode,
      s"""MATCH (w:WORK) WHERE id(w) = $$workId
         |RETURN id(w) AS workId, w.name AS title, w.runId AS runId, w.snapshot AS snapshot""".stripMargin,
      Map("workId" -> ParamKind.StableIdOf(Vector(IdNamespace.Work)))
    )

  /**
   * Every template: one shortest-path template per depth 1 to `maxPathDepth`, and the graph
   * exploration templates.
   */
  def templates(maxPathDepth: Int): Vector[ReadTemplate] =
    Vector(coauthorsOf, coauthorEdge) ++ (1 to maxPathDepth).map(shortestPathsAt) ++
      Vector(coauthorsAfter, researcherNode, workNode)
}
