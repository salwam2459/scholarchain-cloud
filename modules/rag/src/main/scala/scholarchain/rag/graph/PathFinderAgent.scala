package scholarchain.rag.graph

import scala.collection.mutable

import scholarchain.rag.agents.GraphAgentSettings
import scholarchain.rag.planner.{ExecutionPlan, PlanAllowlist, PlanStep}
import scholarchain.rag.resolver.ResolutionReport
import scholarchain.storage.ports.*

/** The coauthors and paths of one window. */
final case class WindowPaths(
    window: String,
    coauthors: Vector[CoauthorList],
    paths: Vector[PathSearch]
)

final case class PathsResult(windows: Vector[WindowPaths])

/**
 * PathFinderAgent (`path-finder-v1`). Deterministic: no model call, no query text. It executes only
 * the steps [[GraphStepRouting]] gives it (DIRECT_COAUTHORS graph steps, SHORTEST_PATH steps), of a
 * plan [[GraphInputs.accept]] accepted, once per execution window, through the bounded,
 * parameterized reads of `CollaborationReadPort` (values travel only as typed parameters):
 *
 *   - `graph:coauthors`: `coauthorsOf(researcher, window, graphLimit)` for each resolved
 *     researcher;
 *   - `graph:collaboration-paths`: `shortestPaths(a, b, window, maxPathDepth, graphLimit)` for each
 *     pair of resolved researchers in name order, at most `max-path-pairs` pairs;
 *   - `graph:coauthor-edge-evidence` and `graph:shared-works`: `coauthorEdgeSupport(coauthor edge,
 *     window, max-support-works-per-edge)` once per distinct edge of those results, at most
 *     `max-support-reads` edges.
 *
 * Depth is the plan's `maxPathDepth` and counts the plan's `graphLimit`, both within core bounds
 * (checked on acceptance) and storage bounds (checked by the port). The timeout is the port's
 * (`serving.read.timeout-ms`): a Timeout is missing evidence. Every hop carries researcher IDs,
 * edge weight (joint publication count), first and last years, run, snapshot, coauthor policy
 * version, supporting works, and its COAUTHOR_EDGE evidence ID; every path its GRAPH_PATH evidence
 * ID. No path within the depth is NO_PATH_WITHIN_DEPTH missing evidence, never a guessed distance.
 */
final class PathFinderAgent(port: CollaborationReadPort, settings: GraphAgentSettings) {
  import PathFinderAgent.*

  def run(ep: ExecutionPlan, resolution: ResolutionReport): GraphAgentOutcome[PathsResult] =
    GraphInputs.accept(ep, resolution, GraphAgentKind.Paths, settings) match {
      case Left(reasons) => GraphAgentOutcome.Refused(GraphInputs.queryIdOf(ep), Version, reasons)
      case Right(in) =>
        val ctx = new GraphReadContext(settings.maxStoreReads)
        val templates = in.steps.map(_.step).collect { case PlanStep.GraphTemplate(id) => id }
        if (templates.nonEmpty) ctx.subjectGaps(in, "paths:SUBJECT")
        val support = new SupportReader(
          ctx,
          templates.contains(PlanAllowlist.CoauthorEdgeEvidence) ||
            templates.contains(PlanAllowlist.SharedWorks)
        )
        val result = PathsResult(in.windowLabels.map { w =>
          val coauthors =
            if (templates.contains(PlanAllowlist.Coauthors))
              in.subjects.map(id => coauthorsOf(ctx, support, in, id, w))
            else Vector.empty
          val paths =
            if (templates.contains(PlanAllowlist.CollaborationPaths)) pathsIn(ctx, support, in, w)
            else Vector.empty
          WindowPaths(w, coauthors, paths)
        })
        GraphAgentOutcome.Completed(ctx.run(Version, in, result))
    }

  /** Supporting works per distinct coauthor edge, read once, at most `max-support-reads` edges. */
  final private class SupportReader(ctx: GraphReadContext, enabled: Boolean) {
    private val cache = mutable.Map.empty[String, EdgeSupport]
    private var used = 0
    private val limit = settings.maxSupportWorksPerEdge

    def of(e: CoauthorEdge): EdgeSupport =
      if (!enabled) EdgeSupport(e.coauthorEdgeId, Vector.empty, limit, false, None)
      else
        cache.getOrElseUpdate(
          e.coauthorEdgeId, {
            val op = "coauthorEdgeSupport"
            if (used >= settings.maxSupportReads) {
              ctx.miss(
                MissingCode.SupportReadBound,
                op,
                Some(e.coauthorEdgeId),
                Some(e.window),
                s"graph.max-support-reads ${settings.maxSupportReads} reached"
              )
              EdgeSupport(
                e.coauthorEdgeId,
                Vector.empty,
                limit,
                false,
                Some(MissingCode.SupportReadBound)
              )
            } else {
              used += 1
              ctx.read(
                op,
                Some(e.window),
                Some(e.coauthorEdgeId),
                Some(limit),
                truncatedOf = (b: Bounded[SupportingWork]) => b.truncated
              )(port.coauthorEdgeSupport(e.coauthorEdgeId, e.window, limit)) match {
                case Left(code) =>
                  EdgeSupport(e.coauthorEdgeId, Vector.empty, limit, false, Some(code))
                case Right(b) =>
                  val foreign = b.items.exists(s =>
                    s.edgeId != e.coauthorEdgeId || s.window != e.window ||
                      Set(s.researcherA, s.researcherB) != Set(e.researcherA, e.researcherB)
                  )
                  if (foreign) {
                    ctx.miss(
                      MissingCode.Inconsistent,
                      op,
                      Some(e.coauthorEdgeId),
                      Some(e.window),
                      "a supporting work belongs to another edge, window, or pair"
                    )
                    EdgeSupport(
                      e.coauthorEdgeId,
                      Vector.empty,
                      limit,
                      b.truncated,
                      Some(MissingCode.Inconsistent)
                    )
                  } else {
                    val works = b.items.flatMap { s =>
                      ctx
                        .cite(
                          GraphEvidence.supportingWork(s),
                          op,
                          Some(e.coauthorEdgeId),
                          Some(e.window)
                        )
                        .map(SupportFact(s.workId, s.title, s.year, _))
                    }
                    if (b.items.isEmpty)
                      ctx.miss(
                        MissingCode.NoStoredRow,
                        op,
                        Some(e.coauthorEdgeId),
                        Some(e.window),
                        "no stored supporting work for this edge"
                      )
                    EdgeSupport(e.coauthorEdgeId, works, limit, b.truncated, None)
                  }
              }
            }
          }
        )
  }

  private def edgeFact(
      ctx: GraphReadContext,
      support: SupportReader,
      e: CoauthorEdge,
      op: String
  ): Option[EdgeFact] =
    ctx.cite(GraphEvidence.coauthorEdge(e), op, Some(e.graphEdgeId), Some(e.window)).map { eid =>
      EdgeFact(
        e.graphEdgeId,
        e.coauthorEdgeId,
        e.researcherA,
        e.researcherB,
        e.window,
        e.jointPublicationCount,
        e.firstCollaborationYear,
        e.lastCollaborationYear,
        e.provenance.runId,
        e.provenance.snapshot,
        e.provenance.policyVersion,
        eid,
        support.of(e)
      )
    }

  private def coauthorsOf(
      ctx: GraphReadContext,
      support: SupportReader,
      in: GraphInputs,
      id: String,
      w: String
  ): CoauthorList = {
    val limit = in.plan.limits.graphLimit
    val op = s"graph:${PlanAllowlist.Coauthors}"
    ctx.read(
      "coauthorsOf",
      Some(w),
      Some(id),
      Some(limit),
      truncatedOf = (b: Bounded[Coauthor]) => b.truncated
    )(port.coauthorsOf(id, w, limit)) match {
      case Left(code) => CoauthorList(id, w, limit, Vector.empty, false, Some(code))
      case Right(b) =>
        val bad = b.items.exists(c =>
          c.researcherId != id || c.edge.window != w ||
            Set(c.edge.researcherA, c.edge.researcherB) != Set(id, c.coauthorId)
        )
        if (bad) {
          ctx.miss(
            MissingCode.Inconsistent,
            op,
            Some(id),
            Some(w),
            "a coauthor edge does not join the pair"
          )
          CoauthorList(id, w, limit, Vector.empty, b.truncated, Some(MissingCode.Inconsistent))
        } else {
          if (b.items.isEmpty)
            ctx.miss(MissingCode.NoStoredRow, op, Some(id), Some(w), "no coauthor in this window")
          val cs = b.items.flatMap(c =>
            edgeFact(ctx, support, c.edge, op).map(CoauthorFact(c.coauthorId, c.coauthorName, _))
          )
          CoauthorList(id, w, limit, cs, b.truncated, None)
        }
    }
  }

  private def pathsIn(
      ctx: GraphReadContext,
      support: SupportReader,
      in: GraphInputs,
      w: String
  ): Vector[PathSearch] = {
    val op = s"graph:${PlanAllowlist.CollaborationPaths}"
    val pairs = for {
      i <- in.subjects.indices.toVector
      j <- (i + 1 until in.subjects.size).toVector
    } yield (in.subjects(i), in.subjects(j))
    if (in.subjects.size == 1)
      ctx.miss(
        MissingCode.PathNeedsTwoResearchers,
        op,
        in.subjects.headOption,
        Some(w),
        "a path needs two RESOLVED researchers"
      )
    if (pairs.size > settings.maxPathPairs)
      ctx.miss(
        MissingCode.PathPairBound,
        op,
        None,
        Some(w),
        s"${pairs.size} researcher pairs, graph.max-path-pairs is ${settings.maxPathPairs}; the rest are not searched"
      )
    pairs.take(settings.maxPathPairs).map { case (a, b) => search(ctx, support, in, a, b, w) }
  }

  private def search(
      ctx: GraphReadContext,
      support: SupportReader,
      in: GraphInputs,
      a: String,
      b: String,
      w: String
  ): PathSearch = {
    val depth = in.plan.limits.maxPathDepth
    val limit = in.plan.limits.graphLimit
    val op = s"graph:${PlanAllowlist.CollaborationPaths}"
    val subject = Some(s"$a->$b")
    ctx.read(
      "shortestPaths",
      Some(w),
      subject,
      Some(limit),
      Some(depth),
      truncatedOf = (s: ShortestPaths) => s.paths.truncated
    )(port.shortestPaths(a, b, w, depth, limit)) match {
      case Left(code) => PathSearch(a, b, w, depth, limit, None, Vector.empty, false, Some(code))
      case Right(sp) =>
        val wrongRequest =
          sp.fromResearcherId != a || sp.toResearcherId != b || sp.window != w || sp.maxDepth != depth
        val tooDeep = sp.distance.exists(d => d < 1 || d > depth)
        if (wrongRequest || tooDeep) {
          ctx.miss(
            MissingCode.Inconsistent,
            op,
            subject,
            Some(w),
            "paths answer another request or exceed the depth"
          )
          PathSearch(
            a,
            b,
            w,
            depth,
            limit,
            None,
            Vector.empty,
            false,
            Some(MissingCode.Inconsistent)
          )
        } else
          sp.distance match {
            case None =>
              ctx.miss(
                MissingCode.NoPathWithinDepth,
                op,
                subject,
                Some(w),
                s"no coauthorship path of at most $depth hops"
              )
              PathSearch(a, b, w, depth, limit, None, Vector.empty, false, None)
            case Some(d) =>
              val facts = sp.paths.items.flatMap(p => pathFact(ctx, support, p, a, b, w, d, depth))
              PathSearch(a, b, w, depth, limit, Some(d), facts, sp.paths.truncated, None)
          }
    }
  }

  private def pathFact(
      ctx: GraphReadContext,
      support: SupportReader,
      p: CollaborationPath,
      a: String,
      b: String,
      w: String,
      distance: Int,
      depth: Int
  ): Option[PathFact] = {
    val op = s"graph:${PlanAllowlist.CollaborationPaths}"
    val ids = p.researcherIds
    val shapeOk =
      ids.size == distance + 1 && p.hops.size == distance && ids.headOption.contains(a) &&
        ids.lastOption.contains(b) && ids.distinct.size == ids.size &&
        p.hops.zipWithIndex.forall { case (h, i) =>
          h.fromResearcherId == ids(i) && h.toResearcherId == ids(i + 1) && h.edge.window == w &&
          Set(h.edge.researcherA, h.edge.researcherB) == Set(ids(i), ids(i + 1))
        }
    if (!shapeOk) {
      ctx.miss(
        MissingCode.Inconsistent,
        op,
        Some(s"$a->$b"),
        Some(w),
        "a path's hops do not chain its researchers"
      )
      None
    } else {
      val hops = p.hops.map(h =>
        edgeFact(ctx, support, h.edge, op).map(HopFact(h.fromResearcherId, h.toResearcherId, _))
      )
      if (hops.exists(_.isEmpty)) None
      else
        ctx
          .cite(GraphEvidence.path(p, w, depth), op, Some(s"$a->$b"), Some(w))
          .map(PathFact(ids, hops.flatten, _))
    }
  }
}

object PathFinderAgent {
  val Version = "path-finder-v1"
}
