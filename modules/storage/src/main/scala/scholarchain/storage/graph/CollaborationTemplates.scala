package scholarchain.storage.graph

import scholarchain.core.IdNamespace

/**
 * The read templates behind the typed graph reads of `CollaborationReadPort` (Phase 9). Every one
 * takes a `fetchLimit` (one more than the caller's limit, so truncation is exact) or reads one edge
 * by ID, and returns per edge everything the graph holds about its origin: graph edge ID, coauthor
 * edge ID (`sourceEvidence`), window, joint publication count, first and last collaboration year,
 * policy version, evidence table, run ID, and snapshot.
 *
 * | id                    | parameters                                           |
 * |:----------------------|:-----------------------------------------------------|
 * | coauthors-of          | researcherId, window, fetchLimit                     |
 * | coauthor-edge         | edgeId                                               |
 * | shortest-paths-d1..dN | fromResearcherId, toResearcherId, window, fetchLimit |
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

  /** Every template, with one shortest-path template per depth 1 to `maxPathDepth`. */
  def templates(maxPathDepth: Int): Vector[ReadTemplate] =
    Vector(coauthorsOf, coauthorEdge) ++ (1 to maxPathDepth).map(shortestPathsAt)
}
