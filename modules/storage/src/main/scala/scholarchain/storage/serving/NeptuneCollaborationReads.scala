package scholarchain.storage.serving

import scholarchain.core.TimeWindow
import scholarchain.storage.config.NeptuneSettings
import scholarchain.storage.graph.CollaborationTemplates
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.CollaborationRules._

/**
 * The Neptune half of [[CollaborationReadPort]]: direct coauthors, one coauthor edge, and shortest
 * collaboration paths, through the allowlisted templates of [[CollaborationTemplates]] (run by the
 * read-only [[GraphReadPort]], so only allowlisted text reaches the store).
 *
 *   - A window is loaded when it is one of the configured graph windows (`neptune.windows`, the
 *     windows the Neptune loader loads); otherwise [[CollaborationReadError.WindowNotLoaded]].
 *   - Every returned edge is checked against core: its coauthor edge ID must equal
 *     `CoauthorEdgeId.of(A, B, window, policyVersion)` of the researchers it joins, its graph edge
 *     ID `GraphEdgeId.of(COAUTHORED_WITH, A, B, policyVersion, coauthorEdgeId)`, its window the
 *     requested one, and its run ID the serving run (so graph and DynamoDB facts of one answer come
 *     from one Spark run). Anything else refuses the read ([[CollaborationReadError.Malformed]]).
 *   - Each operation runs under [[ReadDeadline]]; a timeout names the template in flight.
 */
final class NeptuneCollaborationReads private (
    graph: GraphReadPort,
    windows: Vector[String],
    servingRunId: String,
    limits: CollaborationReadLimits,
    deadline: ReadDeadline
) {

  private def windowLoaded(w: String): R[TimeWindow] =
    CollaborationRules
      .window(w)
      .flatMap(tw =>
        if (windows.contains(w)) Right(tw) else Left(WindowNotLoaded(w, windows.sorted, "neptune"))
      )

  private val decoder = new NeptuneRowDecoder(servingRunId)
  import decoder._

  private def read(templateId: String, params: Map[String, QueryParam]): R[Vector[ujson.Obj]] =
    NeptuneRowDecoder.read(graph, templateId, params)

  // ---- Reads

  def coauthorsOf(researcherId: String, window: String, limit: Int): R[Bounded[Coauthor]] =
    for {
      r <- researcher(researcherId)
      n <- CollaborationRules.limit(limit, limits)
      w <- windowLoaded(window)
      out <- deadline.run("coauthorsOf", CollaborationTemplates.CoauthorsOf) { step =>
        NeptuneRowDecoder
          .coauthorPage(graph, decoder, r, window, w, n + 1, None, step)
          .map(bounded(_, n))
      }
    } yield out

  def coauthorEdge(graphEdgeId: String): R[Option[CoauthorEdge]] = {
    val t = CollaborationTemplates.CoauthorEdge
    for {
      id <- CollaborationRules.graphEdgeId(graphEdgeId)
      out <- deadline.run("coauthorEdge", t) { step =>
        step(t)
        read(t, Map("edgeId" -> QueryParam.Text(id))).flatMap {
          case Vector() => Right(None)
          case Vector(row) =>
            val m = row.value.toMap
            (for {
              a <- researcherOf(m, "researcherA")
              b <- researcherOf(m, "researcherB")
              _ <- ServingCodec.check(a < b, "researcherA does not sort before researcherB")
              window <- m
                .get("edge")
                .toRight("edge is missing")
                .flatMap(obj(_, "edge"))
                .flatMap(str(_, "window"))
              tw <- TimeWindow.parse(window)
              e <- edge(m("edge"), a, b, tw)
              _ <- ServingCodec.check(e.graphEdgeId == id, s"row is edge ${e.graphEdgeId}, not $id")
            } yield Some(e)).left.map(Malformed(t, _))
          case rows => Left(Malformed(t, s"${rows.size} rows for one edge ID"))
        }
      }
    } yield out
  }

  def shortestPaths(
      fromResearcherId: String,
      toResearcherId: String,
      window: String,
      maxDepth: Int,
      limit: Int
  ): R[ShortestPaths] =
    for {
      from <- researcher(fromResearcherId, "fromResearcherId")
      to <- researcher(toResearcherId, "toResearcherId")
      _ <-
        if (from == to) Left(InvalidParameters("fromResearcherId equals toResearcherId"))
        else Right(())
      d <- CollaborationRules.depth(maxDepth, limits)
      n <- CollaborationRules.limit(limit, limits)
      w <- windowLoaded(window)
      out <- deadline.run("shortestPaths", CollaborationTemplates.shortestPaths(1)) { step =>
        def at(depth: Int): R[ShortestPaths] =
          if (depth > d)
            Right(
              ShortestPaths(from, to, window, d, None, Bounded(Vector.empty, n, truncated = false))
            )
          else {
            val t = CollaborationTemplates.shortestPaths(depth)
            step(t)
            read(
              t,
              Map(
                "fromResearcherId" -> QueryParam.Text(from),
                "toResearcherId" -> QueryParam.Text(to),
                "window" -> QueryParam.Text(window),
                "fetchLimit" -> QueryParam.Integer(n.toLong + 1)
              )
            ).flatMap { rows =>
              if (rows.isEmpty) at(depth + 1)
              else
                ServingCodec
                  .traverse(rows.zipWithIndex) { case (row, i) =>
                    path(row.value.toMap, from, to, w, depth).left.map(e => s"row ${i + 1}: $e")
                  }
                  .left
                  .map(Malformed(t, _))
                  .flatMap { ps =>
                    if (ps.map(_.researcherIds).distinct.size != ps.size)
                      Left(Malformed(t, "a path appears twice"))
                    else
                      Right(
                        ShortestPaths(
                          from,
                          to,
                          window,
                          d,
                          Some(depth),
                          bounded(ps.sorted(pathOrder), n)
                        )
                      )
                  }
            }
          }
        at(1)
      }
    } yield out

  private def path(
      m: J,
      from: String,
      to: String,
      w: TimeWindow,
      depth: Int
  ): Either[String, CollaborationPath] =
    for {
      idsRaw <- arr(m, "researcherIds")
      ids <- ServingCodec.traverse(idsRaw.zipWithIndex) {
        case (ujson.Str(s), _) =>
          researcher(s).left.map(_ => "researcherIds holds a non-researcher ID")
        case (_, i) => Left(s"researcherIds[$i] is not a string")
      }
      hopsRaw <- arr(m, "hops")
      _ <- ServingCodec.check(
        ids.size == hopsRaw.size + 1,
        s"${ids.size} researchers for ${hopsRaw.size} hops"
      )
      hops <- ServingCodec.traverse(hopsRaw.zipWithIndex) { case (h, i) =>
        edge(h, ids(i), ids(i + 1), w)
          .map(PathHop(ids(i), ids(i + 1), _))
          .left
          .map(e => s"hop $i: $e")
      }
      p = CollaborationPath(ids, hops)
      _ <- pathProblem(p, from, to, w, depth).toLeft(())
    } yield p
}

object NeptuneCollaborationReads {

  /**
   * The adapter, or why the bounds do not fit the graph's allowlist: the port's result limit must
   * be at most `neptune.max-result-limit` (templates take `limit + 1`), and its path depth at most
   * `neptune.max-path-depth` (one template per depth exists up to it).
   */
  def apply(
      graph: GraphReadPort,
      neptune: NeptuneSettings,
      servingRunId: String,
      limits: CollaborationReadLimits,
      deadline: ReadDeadline
  ): Either[String, NeptuneCollaborationReads] =
    if (limits.maxResultLimit > neptune.maxResultLimit)
      Left(
        s"serving.read.max-result-limit ${limits.maxResultLimit} exceeds neptune.max-result-limit ${neptune.maxResultLimit}"
      )
    else if (limits.maxPathDepth > neptune.maxPathDepth)
      Left(
        s"path depth ${limits.maxPathDepth} exceeds neptune.max-path-depth ${neptune.maxPathDepth}"
      )
    else
      Right(new NeptuneCollaborationReads(graph, neptune.windows, servingRunId, limits, deadline))
}
