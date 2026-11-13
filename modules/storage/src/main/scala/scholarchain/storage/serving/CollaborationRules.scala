package scholarchain.storage.serving

import java.nio.charset.StandardCharsets

import scholarchain.core.{
  CoauthorEdgeId,
  CollaborationMetric,
  EdgeType,
  GraphEdgeId,
  IdNamespace,
  MetricValue,
  StableId,
  TimeWindow
}
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError.{InvalidParameters, Malformed}

/**
 * The parameter checks and selection rules every [[CollaborationReadPort]] implementation applies
 * (the DynamoDB and Neptune adapters and [[InMemoryCollaborationReads]]), so they agree on the same
 * data.
 */
object CollaborationRules {
  type R[A] = Either[CollaborationReadError, A]

  private def invalid(m: String) = Left(InvalidParameters(m))

  def window(w: String): R[TimeWindow] =
    if (w == null) invalid("window is null")
    else
      TimeWindow.parse(w) match {
        case Right(tw) if s"${tw.startYear}-${tw.endYear}" == w => Right(tw)
        case _ => invalid(s"window '$w' is not a canonical YYYY-YYYY window")
      }

  def researcher(id: String, what: String = "researcher ID"): R[String] =
    if (id != null && StableId.isWellFormed(id, IdNamespace.researcherNamespaces)) Right(id)
    else invalid(s"$what is not a core researcher ID")

  def coauthorEdgeId(id: String): R[String] =
    if (id != null && StableId.isWellFormed(id, Vector(IdNamespace.CoauthorEdge))) Right(id)
    else invalid("not a core coauthor edge ID")

  def graphEdgeId(id: String): R[String] =
    if (id != null && StableId.isWellFormed(id, Vector(IdNamespace.GraphEdge))) Right(id)
    else invalid("not a core graph edge ID")

  /** A Spark community or component ID (label), used exactly as written. */
  def label(id: String, what: String, l: CollaborationReadLimits): R[String] =
    if (id == null || id.trim.isEmpty) invalid(s"$what is empty")
    else if (id.contains(ServingTables.Sep)) invalid(s"$what contains '${ServingTables.Sep}'")
    else if (id.exists(Character.isISOControl)) invalid(s"$what contains a control character")
    else if (id.getBytes(StandardCharsets.UTF_8).length > l.maxLabelBytes)
      invalid(s"$what is longer than max-label-bytes ${l.maxLabelBytes}")
    else Right(id)

  def limit(n: Int, l: CollaborationReadLimits): R[Int] =
    if (n >= 1 && n <= l.maxResultLimit) Right(n)
    else invalid(s"limit $n is outside 1 to max-result-limit ${l.maxResultLimit}")

  def depth(d: Int, l: CollaborationReadLimits): R[Int] =
    if (d >= 1 && d <= l.maxPathDepth) Right(d)
    else invalid(s"maxDepth $d is outside 1 to max-path-depth ${l.maxPathDepth}")

  def researcherIds(ids: Vector[String], l: CollaborationReadLimits): R[Vector[String]] =
    if (ids == null || ids.isEmpty) invalid("no researcher IDs")
    else if (ids.size > l.maxResearchersPerRead)
      invalid(
        s"${ids.size} researcher IDs, above max-researchers-per-read ${l.maxResearchersPerRead}"
      )
    else if (ids.distinct.size != ids.size) invalid("researcher IDs repeat")
    else
      ids.foldLeft[R[Vector[String]]](Right(Vector.empty))((acc, id) =>
        acc.flatMap(v => researcher(id).map(v :+ _))
      )

  def rankedMetric(m: CollaborationMetric): R[CollaborationMetric] =
    if (m == null) invalid("metric is null")
    else if (m.communityLevel) invalid(s"${m.wire} is community-level; read it from community()")
    else Right(m)

  /** The first `limit` of `fetched` (at most `limit + 1` items), `truncated` when more came. */
  def bounded[A](fetched: Vector[A], limit: Int): Bounded[A] =
    Bounded(fetched.take(limit), limit, fetched.size > limit)

  /**
   * A ranking read from at most `limit + 1` stored positions: ranks must be 1, 2, ... in order,
   * every row must agree on `rankedCount` and `topK`, and `truncated` is set when another position
   * came back or when the ranked population is larger than what is returned.
   */
  def ranking(op: String, fetched: Vector[RankedValue], limit: Int): R[Bounded[RankedValue]] = {
    val ranks = fetched.map(_.rank)
    if (ranks != (1 to fetched.size).toVector)
      Left(Malformed(op, s"stored ranks ${ranks.mkString(",")} are not 1..${fetched.size}"))
    else if (fetched.map(r => (r.rankedCount, r.topK)).distinct.size > 1)
      Left(Malformed(op, "rows disagree on rankedCount or topK"))
    else if (fetched.map(_.researcherId).distinct.size != fetched.size)
      Left(Malformed(op, "a researcher holds two positions"))
    else if (
      fetched.sliding(2).exists {
        case Vector(a, b) => valueOf(a).compareTo(valueOf(b)) < 0
        case _            => false
      }
    )
      Left(Malformed(op, "values are not in descending order"))
    else {
      val items = fetched.take(limit)
      val ranked = fetched.headOption.map(_.rankedCount).getOrElse(0L)
      Right(Bounded(items, limit, fetched.size > limit || items.size.toLong < ranked))
    }
  }

  private def valueOf(r: RankedValue): java.math.BigDecimal =
    MetricValue.parse(r.value).getOrElse(java.math.BigDecimal.ZERO)

  /** Neighbor communities grouped from every cross-community edge of `communityId`. */
  def neighbors(
      communityId: String,
      window: String,
      edges: Vector[CrossCommunityEdge],
      limit: Int,
      maxEdgeIds: Int
  ): Either[String, Bounded[NeighboringCommunity]] = {
    val foreign = edges.filterNot(e => e.communityA == communityId || e.communityB == communityId)
    if (foreign.nonEmpty) Left(s"edge ${foreign.head.edgeId} does not touch $communityId")
    else {
      val groups = edges
        .groupBy(_.otherCommunity(communityId))
        .toVector
        .map { case (other, es) =>
          val sorted = es.sortBy(_.edgeId)
          (other, sorted)
        }
      val built = groups.map { case (other, es) =>
        ServingDecoders.communityKey(other, window).map { key =>
          val ids = es.map(_.edgeId)
          NeighboringCommunity(
            communityId,
            other,
            key,
            window,
            es.size,
            BoundedList(ids.take(maxEdgeIds), ids.size, ids.size > maxEdgeIds),
            es.head
          )
        }
      }
      built.collectFirst { case Left(e) => e } match {
        case Some(e) => Left(e)
        case None =>
          val all = built
            .collect { case Right(n) => n }
            .sortBy(n => (-n.crossEdgeCount, n.neighborCommunityId))
          Right(Bounded(all.take(limit), limit, all.size > limit))
      }
    }
  }

  /** Coauthors in port order: joint publication count descending, then coauthor ID. */
  val coauthorOrder: Ordering[Coauthor] =
    Ordering.by((c: Coauthor) => (-c.edge.jointPublicationCount, c.coauthorId))

  /** Paths in port order: researcher ID sequence, element by element. */
  val pathOrder: Ordering[CollaborationPath] =
    Ordering.by((p: CollaborationPath) => p.researcherIds.mkString("\u0000"))

  /**
   * Why a path does not satisfy the port's path rules for (from, to, window, hops), or None:
   * `hops + 1` distinct researchers from `from` to `to`, every hop an edge of `window` joining two
   * consecutive researchers, whose coauthor edge ID equals core `CoauthorEdgeId.of` of the pair.
   */
  def pathProblem(
      p: CollaborationPath,
      from: String,
      to: String,
      window: TimeWindow,
      hops: Int
  ): Option[String] = {
    val ids = p.researcherIds
    val w = s"${window.startYear}-${window.endYear}"
    if (ids.size != hops + 1 || p.hops.size != hops)
      Some(s"path has ${ids.size} researchers and ${p.hops.size} hops, expected $hops hops")
    else if (ids.head != from || ids.last != to)
      Some("path does not join the requested researchers")
    else if (ids.distinct.size != ids.size) Some("path repeats a researcher")
    else
      p.hops.zipWithIndex.collectFirst {
        case (h, i) if h.fromResearcherId != ids(i) || h.toResearcherId != ids(i + 1) =>
          s"hop $i does not join researchers $i and ${i + 1}"
        case (h, i) if h.edge.window != w => s"hop $i is in window ${h.edge.window}, not $w"
        case (h, i) if !edgeJoins(h.edge, ids(i), ids(i + 1), window) =>
          s"hop $i edge ${h.edge.graphEdgeId} does not join ${ids(i)} and ${ids(i + 1)}"
      }
  }

  /** True when `e` is the window's coauthor edge of the pair (x, y), in either order. */
  def edgeJoins(e: CoauthorEdge, x: String, y: String, window: TimeWindow): Boolean = {
    val (a, b) = if (x < y) (x, y) else (y, x)
    e.researcherA == a && e.researcherB == b &&
    CoauthorEdgeId.of(a, b, window, e.provenance.policyVersion) == Right(e.coauthorEdgeId) &&
    GraphEdgeId.of(EdgeType.CoauthoredWith, a, b, e.provenance.policyVersion, e.coauthorEdgeId) ==
      Right(e.graphEdgeId)
  }
}
