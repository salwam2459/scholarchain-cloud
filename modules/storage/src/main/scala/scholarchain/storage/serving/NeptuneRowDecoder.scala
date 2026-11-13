package scholarchain.storage.serving

import scholarchain.core.TimeWindow
import scholarchain.storage.graph.CollaborationTemplates
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.serving.CollaborationRules._

/**
 * The row decoding shared by the Neptune adapters ([[NeptuneCollaborationReads]] and
 * [[NeptuneGraphExploration]]): JSON row access, the COAUTHORED_WITH edge check (core IDs, window,
 * counts and years, serving run), and the coauthor-list check. Fail closed: a row that does not
 * decode is a reason string, and the caller refuses the whole read.
 */
final private[serving] class NeptuneRowDecoder(servingRunId: String) {

  type J = Map[String, ujson.Value]

  def obj(v: ujson.Value, at: String): Either[String, J] = v match {
    case ujson.Obj(m) => Right(m.toMap)
    case _            => Left(s"$at is not an object")
  }
  def str(m: J, k: String): Either[String, String] = m.get(k) match {
    case Some(ujson.Str(s)) if s.trim.nonEmpty => Right(s)
    case _                                     => Left(s"$k is missing, blank, or not a string")
  }
  def optStr(m: J, k: String): Either[String, Option[String]] = m.get(k) match {
    case None | Some(ujson.Null) => Right(None)
    case Some(ujson.Str(s))      => Right(Some(s))
    case _                       => Left(s"$k is not a string")
  }
  def long(m: J, k: String): Either[String, Long] = m.get(k) match {
    case Some(ujson.Num(n)) if n.isWhole && math.abs(n) <= 9.007199254740991e15 => Right(n.toLong)
    case _ => Left(s"$k is missing or not an integer")
  }
  def int(m: J, k: String): Either[String, Int] =
    long(m, k).flatMap(n => if (n.isValidInt) Right(n.toInt) else Left(s"$k exceeds an int"))
  def arr(m: J, k: String): Either[String, Vector[ujson.Value]] = m.get(k) match {
    case Some(ujson.Arr(xs)) => Right(xs.toVector)
    case _                   => Left(s"$k is missing or not a list")
  }

  def researcherOf(m: J, k: String): Either[String, String] =
    str(m, k).flatMap(id => researcher(id).left.map(_ => s"$k is not a core researcher ID"))

  /** The node source of a node row (`runId`, `snapshot`), which must be the serving run. */
  def nodeSource(m: J, nodeId: String): Either[String, GraphNodeSource] =
    for {
      run <- str(m, "runId")
      snapshot <- str(m, "snapshot")
      _ <- ServingCodec.check(
        run == servingRunId,
        s"node $nodeId is from run $run, not the serving run $servingRunId"
      )
    } yield GraphNodeSource(run, snapshot)

  /** The edge map of a row, for the researchers x and y it must join, in window `w`. */
  def edge(v: ujson.Value, x: String, y: String, w: TimeWindow): Either[String, CoauthorEdge] = {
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

  /**
   * The coauthor rows of `r` returned by `template` (`coauthors-of` or `coauthors-after`), checked:
   * every row decodes, no coauthor twice, not `r` itself, in port order (joint publication count
   * descending, then coauthor ID), and, with `after`, every row strictly after it.
   */
  def coauthors(
      template: String,
      rows: Vector[ujson.Obj],
      r: String,
      w: TimeWindow,
      after: Option[(Long, String)]
  ): R[Vector[Coauthor]] = {
    val decoded = ServingCodec.traverse(rows.zipWithIndex) { case (row, i) =>
      (for {
        c <- researcherOf(row.value.toMap, "coauthorId")
        name <- optStr(row.value.toMap, "name")
        e <- row.value.get("edge").toRight("edge is missing").flatMap(edge(_, r, c, w))
      } yield Coauthor(r, c, name, e)).left.map(e => s"row ${i + 1}: $e")
    }
    decoded.left.map(Malformed(template, _)).flatMap { cs =>
      if (cs.map(_.coauthorId).distinct.size != cs.size)
        Left(Malformed(template, "a coauthor appears twice"))
      else if (cs.exists(_.coauthorId == r))
        Left(Malformed(template, "a researcher is its own coauthor"))
      else if (cs != cs.sorted(coauthorOrder))
        Left(Malformed(template, "rows are not in port order"))
      else
        after match {
          case Some((count, id))
              if cs.exists(c =>
                c.edge.jointPublicationCount > count ||
                  (c.edge.jointPublicationCount == count && c.coauthorId <= id)
              ) =>
            Left(Malformed(template, "a row is not after the cursor"))
          case _ => Right(cs)
        }
    }
  }
}

private[serving] object NeptuneRowDecoder {

  /** Runs an allowlisted template, mapping the graph port's errors to the read errors. */
  def read(
      graph: GraphReadPort,
      templateId: String,
      params: Map[String, QueryParam]
  ): R[Vector[ujson.Obj]] =
    graph.read(templateId, params).left.map {
      case GraphReadError.InvalidParameters(m) => InvalidParameters(m)
      case GraphReadError.UnknownTemplate(m)   => Store(StorageError.Permanent(templateId, m))
      case GraphReadError.Store(e)             => Store(e)
    }

  /**
   * One page of the coauthors of `r` in `window` (`fetch` rows at most): `coauthors-of` for the
   * first page, `coauthors-after` after a (joint publication count, coauthor ID) position.
   */
  def coauthorPage(
      graph: GraphReadPort,
      decoder: NeptuneRowDecoder,
      r: String,
      window: String,
      w: TimeWindow,
      fetch: Int,
      after: Option[(Long, String)],
      step: String => Unit
  ): R[Vector[Coauthor]] = {
    val base = Map(
      "researcherId" -> QueryParam.Text(r),
      "window" -> QueryParam.Text(window),
      "fetchLimit" -> QueryParam.Integer(fetch.toLong)
    )
    val (t, params) = after match {
      case None => (CollaborationTemplates.CoauthorsOf, base)
      case Some((count, id)) =>
        (
          CollaborationTemplates.CoauthorsAfter,
          base ++ Map("afterCount" -> QueryParam.Integer(count), "afterId" -> QueryParam.Text(id))
        )
    }
    step(t)
    read(graph, t, params).flatMap(rows => decoder.coauthors(t, rows, r, w, after))
  }
}
