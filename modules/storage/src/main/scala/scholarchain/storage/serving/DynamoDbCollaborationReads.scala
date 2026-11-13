package scholarchain.storage.serving

import java.util.concurrent.ConcurrentHashMap

import scholarchain.core.CollaborationMetric
import scholarchain.storage.config.{ServingReadSettings, ServingTableNames}
import scholarchain.storage.items.Attr
import scholarchain.storage.ports._
import scholarchain.storage.ports.CollaborationReadError._
import scholarchain.storage.retry.Retrier
import scholarchain.storage.serving.CollaborationRules._
import scholarchain.storage.serving.ServingDecoders.Expect
import scholarchain.storage.serving.ServingTables._

/**
 * The DynamoDB half of [[CollaborationReadPort]]: researcher metrics, rankings, communities and
 * their members, cross-community edges and neighbors, components, and coauthor edge support, read
 * from the serving tables ([[ServingTables]]) of the configured serving run.
 *
 *   - Every read first requires the ServingCatalog record of each (table, window) it reads; a
 *     missing record is [[CollaborationReadError.WindowNotLoaded]] with the run's loaded windows.
 *     Records are immutable once written, so a found record is cached for the adapter's lifetime; a
 *     missing one is checked again on the next call.
 *   - Every store call is a strongly consistent GetItem or Query under the shared bounded retry
 *     policy; queries are paged (`dynamodb.query-page-limit`) until `limit + 1` items or the end.
 *   - Each operation runs under [[ReadDeadline]] (`serving.read.timeout-ms`).
 *   - Lists are cross-checked against their group row when complete (member count equals
 *     `communitySize`, edge count equals `crossCommunityEdgeCount`); a disagreement is
 *     [[CollaborationReadError.Malformed]].
 */
final class DynamoDbCollaborationReads(
    store: ItemStore,
    tables: ServingTableNames,
    settings: ServingReadSettings,
    limits: CollaborationReadLimits,
    queryPageLimit: Int,
    retrier: Retrier,
    deadline: ReadDeadline
) {
  private val runId = settings.runId
  private val loaded = ConcurrentHashMap.newKeySet[String]()
  private def name(d: scholarchain.storage.items.TableDefinition) = nameOf(d, tables)

  private def attempt[A](op: String)(call: => Either[StorageError, A]): R[A] =
    retrier.run(op, _ => ())(call).left.map(Store(_))

  private def malformed[A](op: String)(e: Either[String, A]): R[A] = e.left.map(Malformed(op, _))

  private def get(d: scholarchain.storage.items.TableDefinition, pk: String, sk: String) =
    attempt("GetItem")(store.get(name(d), ItemKey(Keys, pk, sk)))

  /** Up to `max` items of one partition (optionally one sort-key prefix), in sort-key order. */
  private def queryUpTo(
      d: scholarchain.storage.items.TableDefinition,
      pk: String,
      prefix: Option[String],
      max: Int
  ): R[Vector[Item]] = {
    val t = name(d)
    @annotation.tailrec
    def loop(acc: Vector[Item], after: Option[ItemKey]): R[Vector[Item]] = {
      val want = math.min(max - acc.size, queryPageLimit)
      attempt("Query")(store.query(t, Keys, pk, prefix, want, after)) match {
        case Left(e) => Left(e)
        case Right(page) =>
          val all = acc ++ page.items
          if (all.size >= max || page.lastKey.isEmpty) Right(all.take(max))
          else loop(all, page.lastKey)
      }
    }
    loop(Vector.empty, None)
  }

  private def requireLoaded(table: String, window: String): R[Unit] = {
    val k = catalogSk(table, window)
    if (loaded.contains(k)) Right(())
    else
      get(ServingCatalog, runId, k).flatMap {
        case Some(item) =>
          val f = new ItemFields(item)
          val ok = for {
            s <- f.str(Attr.SchemaVersion)
            _ <- ServingCodec.check(s == CatalogSchemaVersion, s"schemaVersion is $s")
            t <- f.str(SourceTable)
            _ <- ServingCodec.check(t == table, s"catalog record names table $t")
            w <- f.str(Window)
            _ <- ServingCodec.check(w == window, s"catalog record names window $w")
          } yield ()
          malformed("ServingCatalog")(ok).map { _ =>
            loaded.add(k); ()
          }
        case None =>
          queryUpTo(ServingCatalog, runId, Some(catalogPrefix(table)), settings.maxCatalogWindows)
            .flatMap { items =>
              val ws = items.flatMap(_.string(Window)).sorted
              Left(WindowNotLoaded(window, ws, table))
            }
      }
  }

  private def requireAll(tables: Vector[String], window: String): R[Unit] =
    tables.foldLeft[R[Unit]](Right(()))((acc, t) => acc.flatMap(_ => requireLoaded(t, window)))

  private def decodeAll[A](op: String, items: Vector[Item])(
      f: Item => Either[String, A]
  ): R[Vector[A]] =
    malformed(op)(ServingCodec.traverse(items.zipWithIndex) { case (i, n) =>
      f(i).left.map(e => s"item ${n + 1} (${i.string(Sk).getOrElse("?")}): $e")
    })

  // ---- Researcher metrics

  def researcherMetrics(
      researcherIds: Vector[String],
      window: String
  ): R[Vector[(String, Option[ResearcherMetrics])]] =
    for {
      _ <- CollaborationRules.window(window)
      ids <- CollaborationRules.researcherIds(researcherIds, limits)
      out <- deadline.run("researcherMetrics") { step =>
        requireAll(ResearcherMetricTables, window).flatMap { _ =>
          ids.foldLeft[R[Vector[(String, Option[ResearcherMetrics])]]](Right(Vector.empty)) {
            (acc, id) =>
              acc.flatMap { done =>
                step(id)
                metricsOf(id, window).map(m => done :+ (id -> m))
              }
          }
        }
      }
    } yield out

  private def metricsOf(id: String, w: String): R[Option[ResearcherMetrics]] = {
    val op = "researcherMetrics"
    val kinds = Kind.researcherKinds
    queryUpTo(ResearcherMetricsTable, runScoped(runId, id), Some(metricPrefix(w)), kinds.size + 1)
      .flatMap { items =>
        val byKind = items.groupBy(i => i.string(ItemKind).getOrElse(""))
        val unknown = byKind.keySet -- kinds
        val repeated = byKind.collect { case (k, xs) if xs.size > 1 => k }
        if (unknown.nonEmpty)
          Left(Malformed(op, s"$id: unexpected item kinds ${unknown.mkString(", ")}"))
        else if (repeated.nonEmpty)
          Left(Malformed(op, s"$id: repeated kinds ${repeated.mkString(", ")}"))
        else if (items.isEmpty) Right(None)
        else {
          def one[A](kind: String, table: String)(
              d: (Item, Expect) => Either[String, A]
          ): R[Option[A]] =
            byKind.get(kind).flatMap(_.headOption) match {
              case None => Right(None)
              case Some(item) =>
                malformed(op)(
                  d(item, Expect(kind, table, w, runId)).left.map(e => s"$id $kind: $e")
                ).map(Some(_))
            }
          for {
            s <- one(Kind.Stats, ResearcherMetricTables(0))(ServingDecoders.stats)
            c <- one(Kind.Component, ResearcherMetricTables(1))(ServingDecoders.componentMembership)
            m <- one(Kind.Community, ResearcherMetricTables(2))(ServingDecoders.communityMembership)
            b <- one(Kind.Bridge, ResearcherMetricTables(3))(ServingDecoders.bridge)
            k <- one(Kind.Coreness, ResearcherMetricTables(4))(ServingDecoders.coreness)
            ids = Vector(
              s.map(_.researcherId),
              c.map(_.researcherId),
              m.map(_.researcherId),
              b.map(_.researcherId),
              k.map(_.researcherId)
            ).flatten
            _ <-
              if (ids.forall(_ == id)) Right(())
              else Left(Malformed(op, s"an item under $id names another researcher"))
          } yield Some(ResearcherMetrics(id, w, s, c, m, b, k))
        }
      }
  }

  // ---- Rankings

  def rankResearchers(
      metric: CollaborationMetric,
      window: String,
      limit: Int
  ): R[Bounded[RankedValue]] =
    for {
      m <- rankedMetric(metric)
      _ <- CollaborationRules.window(window)
      n <- CollaborationRules.limit(limit, limits)
      out <- deadline.run("rankResearchers") { _ =>
        for {
          _ <- requireLoaded(RankingsTable, window)
          items <- queryUpTo(
            MetricRankings,
            runScoped(runId, rankingKey(m.wire, window)),
            None,
            n + 1
          )
          rows <- decodeAll("rankResearchers", items)(
            ServingDecoders.ranking(_, Expect(Kind.Ranking, RankingsTable, window, runId), m)
          )
          b <- CollaborationRules.ranking("rankResearchers", rows, n)
        } yield b
      }
    } yield out

  // ---- Groups

  private def group(
      op: String,
      id: String,
      window: String,
      kind: String,
      table: String
  ): R[Option[Item]] =
    get(CollaborationGroups, runScoped(runId, id), window).flatMap {
      case None => Right(None)
      case Some(item) =>
        item.string(ItemKind) match {
          case Some(k) if k == kind => Right(Some(item))
          case Some(k) if k == Kind.CommunityGroup || k == Kind.ComponentGroup =>
            Left(InvalidParameters(s"$id is a $k, not a $kind"))
          case other =>
            Left(Malformed(op, s"$id has item kind ${other.getOrElse("none")} in $table"))
        }
    }

  private def communityRow(op: String, id: String, window: String): R[Option[CommunityRecord]] =
    group(op, id, window, Kind.CommunityGroup, CommunitiesTable).flatMap {
      case None => Right(None)
      case Some(item) =>
        malformed(op)(
          ServingDecoders
            .community(item, Expect(Kind.CommunityGroup, CommunitiesTable, window, runId))
            .flatMap(c =>
              ServingCodec.check(c.communityId == id, s"row names ${c.communityId}").map(_ => c)
            )
        ).map(Some(_))
    }

  def community(communityId: String, window: String): R[Option[CommunityRecord]] =
    for {
      _ <- CollaborationRules.window(window)
      c <- label(communityId, "community ID", limits)
      out <- deadline.run("community") { _ =>
        requireLoaded(CommunitiesTable, window).flatMap(_ => communityRow("community", c, window))
      }
    } yield out

  def communityMembers(
      communityId: String,
      window: String,
      limit: Int
  ): R[Option[Bounded[CommunityMembership]]] = {
    val op = "communityMembers"
    for {
      _ <- CollaborationRules.window(window)
      c <- label(communityId, "community ID", limits)
      n <- CollaborationRules.limit(limit, limits)
      out <- deadline.run(op) { _ =>
        requireAll(Vector(CommunitiesTable, CommunityMembersTable), window).flatMap { _ =>
          communityRow(op, c, window).flatMap {
            case None => Right(None)
            case Some(row) =>
              for {
                items <- queryUpTo(
                  CollaborationGroups,
                  runScoped(runId, c),
                  Some(memberPrefix(window)),
                  n + 1
                )
                ms <- decodeAll(op, items)(
                  ServingDecoders.communityMembership(
                    _,
                    Expect(Kind.Member, CommunityMembersTable, window, runId)
                  )
                )
                _ <- ms.find(_.communityId != c) match {
                  case Some(x) =>
                    Left(Malformed(op, s"member ${x.researcherId} is in ${x.communityId}"))
                  case None => Right(())
                }
                b = bounded(ms, n)
                _ <-
                  if (!b.truncated && b.items.size.toLong != row.communitySize)
                    Left(
                      Malformed(
                        op,
                        s"${b.items.size} members stored, communitySize is ${row.communitySize}"
                      )
                    )
                  else Right(())
              } yield Some(b)
          }
        }
      }
    } yield out
  }

  private def edgesOf(
      op: String,
      c: String,
      window: String,
      max: Int
  ): R[Vector[CrossCommunityEdge]] =
    for {
      items <- queryUpTo(CollaborationGroups, runScoped(runId, c), Some(edgePrefix(window)), max)
      es <- decodeAll(op, items)(
        ServingDecoders.crossEdge(_, Expect(Kind.CrossEdge, CrossEdgesTable, window, runId))
      )
      _ <- es.find(e => e.communityA != c && e.communityB != c) match {
        case Some(e) => Left(Malformed(op, s"edge ${e.edgeId} under $c does not touch it"))
        case None    => Right(())
      }
    } yield es

  def crossCommunityEdges(
      communityId: String,
      window: String,
      limit: Int
  ): R[Option[Bounded[CrossCommunityEdge]]] = {
    val op = "crossCommunityEdges"
    for {
      _ <- CollaborationRules.window(window)
      c <- label(communityId, "community ID", limits)
      n <- CollaborationRules.limit(limit, limits)
      out <- deadline.run(op) { _ =>
        requireAll(Vector(CommunitiesTable, CrossEdgesTable), window).flatMap { _ =>
          communityRow(op, c, window).flatMap {
            case None => Right(None)
            case Some(row) =>
              edgesOf(op, c, window, n + 1).flatMap { es =>
                val b = bounded(es, n)
                if (!b.truncated && b.items.size.toLong != row.crossCommunityEdgeCount)
                  Left(
                    Malformed(
                      op,
                      s"${b.items.size} edges stored, crossCommunityEdgeCount is ${row.crossCommunityEdgeCount}"
                    )
                  )
                else Right(Some(b))
              }
          }
        }
      }
    } yield out
  }

  def neighboringCommunities(
      communityId: String,
      window: String,
      limit: Int
  ): R[Option[Bounded[NeighboringCommunity]]] = {
    val op = "neighboringCommunities"
    for {
      _ <- CollaborationRules.window(window)
      c <- label(communityId, "community ID", limits)
      n <- CollaborationRules.limit(limit, limits)
      out <- deadline.run(op) { _ =>
        requireAll(Vector(CommunitiesTable, CrossEdgesTable), window).flatMap { _ =>
          communityRow(op, c, window).flatMap {
            case None => Right(None)
            case Some(row) if row.crossCommunityEdgeCount > limits.maxNeighborScanEdges.toLong =>
              Left(ScanBoundExceeded(op, row.crossCommunityEdgeCount, limits.maxNeighborScanEdges))
            case Some(row) =>
              edgesOf(op, c, window, limits.maxNeighborScanEdges + 1).flatMap { es =>
                if (es.size.toLong != row.crossCommunityEdgeCount)
                  Left(
                    Malformed(
                      op,
                      s"${es.size} edges stored, crossCommunityEdgeCount is ${row.crossCommunityEdgeCount}"
                    )
                  )
                else
                  malformed(op)(
                    CollaborationRules.neighbors(c, window, es, n, limits.maxNeighborEdgeIds)
                  ).map(Some(_))
              }
          }
        }
      }
    } yield out
  }

  def component(componentId: String, window: String): R[Option[ComponentRecord]] =
    for {
      _ <- CollaborationRules.window(window)
      c <- label(componentId, "component ID", limits)
      out <- deadline.run("component") { _ =>
        requireLoaded(ComponentsTable, window).flatMap { _ =>
          group("component", c, window, Kind.ComponentGroup, ComponentsTable).flatMap {
            case None => Right(None)
            case Some(item) =>
              malformed("component")(
                ServingDecoders
                  .component(item, Expect(Kind.ComponentGroup, ComponentsTable, window, runId))
                  .flatMap(x =>
                    ServingCodec
                      .check(x.componentId == c, s"row names ${x.componentId}")
                      .map(_ => x)
                  )
              ).map(Some(_))
          }
        }
      }
    } yield out

  // ---- Coauthor edge support

  def coauthorEdgeSupport(
      coauthorEdgeId: String,
      window: String,
      limit: Int
  ): R[Bounded[SupportingWork]] = {
    val op = "coauthorEdgeSupport"
    for {
      _ <- CollaborationRules.window(window)
      e <- CollaborationRules.coauthorEdgeId(coauthorEdgeId)
      n <- CollaborationRules.limit(limit, limits)
      out <- deadline.run(op) { _ =>
        for {
          _ <- requireLoaded(SupportTable, window)
          items <- queryUpTo(CoauthorEdgeSupport, runScoped(runId, e), None, n + 1)
          _ <- items.flatMap(_.string(Window)).find(_ != window) match {
            case Some(w) =>
              Left(InvalidParameters(s"coauthor edge $e belongs to window $w, not $window"))
            case None => Right(())
          }
          ws <- decodeAll(op, items)(
            ServingDecoders.support(_, Expect(Kind.Support, SupportTable, window, runId))
          )
          _ <- ws.find(_.edgeId != e) match {
            case Some(x) => Left(Malformed(op, s"work ${x.workId} under $e names edge ${x.edgeId}"))
            case None    => Right(())
          }
        } yield bounded(ws, n)
      }
    } yield out
  }
}
