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

  private def read(templateId: String, params: Map[String, QueryParam]): R[Vector[ujson.Obj]] =
    graph.read(templateId, params).left.map {
      case GraphReadError.InvalidParameters(m) => InvalidParameters(m)
      case GraphReadError.UnknownTemplate(m)   => Store(StorageError.Permanent(templateId, m))
      case GraphReadError.Store(e)             => Store(e)
    }

  // ---- JSON rows

  private type J = Map[String, ujson.Value]

  private def obj(v: ujson.Value, at: String): Either[String, J] = v match {
    case ujson.Obj(m) => Right(m.toMap)
    case _            => Left(s"$at is not an object")
  }
  private def str(m: J, k: String): Either[String, String] = m.get(k) match {
    case Some(ujson.Str(s)) if s.trim.nonEmpty => Right(s)
    case _                                     => Left(s"$k is missing, blank, or not a string")
  }
  private def optStr(m: J, k: String): Either[String, Option[String]] = m.get(k) match {
    case None | Some(ujson.Null) => Right(None)
    case Some(ujson.Str(s))      => Right(Some(s))
    case _                       => Left(s"$k is not a string")
  }
  private def long(m: J, k: String): Either[String, Long] = m.get(k) match {
    case Some(ujson.Num(n)) if n.isWhole && math.abs(n) <= 9.007199254740991e15 => Right(n.toLong)
    case _ => Left(s"$k is missing or not an integer")
  }
  private def int(m: J, k: String): Either[String, Int] =
    long(m, k).flatMap(n => if (n.isValidInt) Right(n.toInt) else Left(s"$k exceeds an int"))
  private def arr(m: J, k: String): Either[String, Vector[ujson.Value]] = m.get(k) match {
    case Some(ujson.Arr(xs)) => Right(xs.toVector)
    case _                   => Left(s"$k is missing or not a list")
  }

  /** The edge map of a row, for the researchers x and y it must join, in window `w`. */
  private def edge(
      v: ujson.Value,
      x: String,
      y: String,
      w: TimeWindow
  ): Either[String, CoauthorEdge] = {
    val (a, b) = if (x < y) (x, y) else (y, x)
    for {
      m <- obj(v, "edge")
      id <- str(m, "edgeId")
      coauthor <- str(m, "coauthorEdgeId")
      window <- str(m, "window")
      n <- long(m, "jointPublicationCount")
      first <- int(m, "firstCollaborationYear")
      last <- int(m, "lastCollaborationYear")
      policy <- str(m, "policyVersion")
      table <- optStr(m, "evidenceTable")
      run <- str(m, "runId")
      snapshot <- str(m, "snapshot")
      e = CoauthorEdge(
        id,
        coauthor,
        a,
        b,
        window,
        n,
        first,
        last,
        GraphProvenance(run, snapshot, policy, coauthor, table)
      )
      expected = s"${w.startYear}-${w.endYear}"
      _ <- ServingCodec.check(window == expected, s"edge $id is in window $window, not $expected")
      _ <- ServingCodec.check(
        n >= 1 && first <= last && w.contains(first) && w.contains(last),
        s"edge $id counts or years disagree"
      )
      _ <- ServingCodec.check(edgeJoins(e, a, b, w), s"edge $id IDs do not match core for $a, $b")
      _ <- ServingCodec.check(
        run == servingRunId,
        s"edge $id is from run $run, not the serving run $servingRunId"
      )
    } yield e
  }

  private def researcherOf(m: J, k: String): Either[String, String] =
    str(m, k).flatMap(id => researcher(id).left.map(_ => s"$k is not a core researcher ID"))

  // ---- Reads

  def coauthorsOf(researcherId: String, window: String, limit: Int): R[Bounded[Coauthor]] = {
    val t = CollaborationTemplates.CoauthorsOf
    for {
      r <- researcher(researcherId)
      n <- CollaborationRules.limit(limit, limits)
      w <- windowLoaded(window)
      out <- deadline.run("coauthorsOf") { step =>
        step(t)
        read(
          t,
          Map(
            "researcherId" -> QueryParam.Text(r),
            "window" -> QueryParam.Text(window),
            "fetchLimit" -> QueryParam.Integer(n.toLong + 1)
          )
        ).flatMap { rows =>
          val decoded = ServingCodec.traverse(rows.zipWithIndex) { case (row, i) =>
            (for {
              c <- researcherOf(row.value.toMap, "coauthorId")
              name <- optStr(row.value.toMap, "name")
              e <- row.value.get("edge").toRight("edge is missing").flatMap(edge(_, r, c, w))
            } yield Coauthor(r, c, name, e)).left.map(e => s"row ${i + 1}: $e")
          }
          decoded.left.map(Malformed(t, _)).flatMap { cs =>
            if (cs.map(_.coauthorId).distinct.size != cs.size)
              Left(Malformed(t, "a coauthor appears twice"))
            else if (cs.exists(_.coauthorId == r))
              Left(Malformed(t, "a researcher is its own coauthor"))
            else if (cs != cs.sorted(coauthorOrder))
              Left(Malformed(t, "rows are not in port order"))
            else Right(bounded(cs, n))
          }
        }
      }
    } yield out
  }

  def coauthorEdge(graphEdgeId: String): R[Option[CoauthorEdge]] = {
    val t = CollaborationTemplates.CoauthorEdge
    for {
      id <- CollaborationRules.graphEdgeId(graphEdgeId)
      out <- deadline.run("coauthorEdge") { step =>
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
      out <- deadline.run("shortestPaths") { step =>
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
