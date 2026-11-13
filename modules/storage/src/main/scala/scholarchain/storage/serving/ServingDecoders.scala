package scholarchain.storage.serving

import scholarchain.core._
import scholarchain.storage.ports._
import scholarchain.storage.serving.ServingCodec.{check, stringArray}
import scholarchain.storage.serving.ServingTables._

/**
 * Serving items to port records. Strict and fail-closed: every attribute the record needs must be
 * present with its type, IDs must be well-formed core IDs, the item must be of the expected kind,
 * Spark table, window, and serving run, and bounded lists must agree with their counts. Anything
 * else is a reason string and the caller refuses the whole read.
 */
object ServingDecoders {

  private val Researcher = IdNamespace.researcherNamespaces

  /** The expected identity of an item: kind, Spark table, window, and serving run. */
  final case class Expect(kind: String, sparkTable: String, window: String, runId: String)

  private def header(item: Item, e: Expect): Either[String, ItemFields] = {
    val f = new ItemFields(item)
    for {
      schema <- f.str(scholarchain.storage.items.Attr.SchemaVersion)
      _ <- check(schema == ItemSchemaVersion, s"schemaVersion is $schema, not $ItemSchemaVersion")
      kind <- f.str(ItemKind)
      _ <- check(kind == e.kind, s"itemKind is $kind, not ${e.kind}")
      table <- f.str(SourceTable)
      _ <- check(table == e.sparkTable, s"$SourceTable is $table, not ${e.sparkTable}")
      w <- f.str(Window)
      _ <- check(w == e.window, s"window is $w, not ${e.window}")
    } yield f
  }

  private def source(f: ItemFields, e: Expect, schemaAttr: Option[String]) =
    for {
      p <- f.provenance
      _ <- check(p.runId == e.runId, s"provenance run ID ${p.runId} is not the serving run")
      schema <- schemaAttr match {
        case Some(a) => f.str(a).map(Some(_))
        case None    => Right(None)
      }
    } yield ServingSource(e.sparkTable, schema, p)

  private def id(f: ItemFields, n: String, ns: Vector[String]): Either[String, String] =
    f.str(n)
      .flatMap(v =>
        check(StableId.isWellFormed(v, ns), s"$n is not a core ${ns.mkString("/")} ID").map(_ => v)
      )

  private def anyId(f: ItemFields, n: String): Either[String, String] =
    f.str(n).flatMap(v => check(StableId.isWellFormed(v), s"$n is not a core ID").map(_ => v))

  def communityKey(label: String, window: String): Either[String, String] =
    TimeWindow.parse(window).flatMap(w => CommunityId.of(label, w))

  private def boundedIds(
      f: ItemFields,
      list: String,
      countAttr: String,
      flagAttr: String
  ): Either[String, BoundedList[String]] =
    for {
      text <- f.str(list)
      vs <- stringArray(text, list)
      total <- f.count(countAttr)
      flag <- f.bool(flagAttr)
      _ <- check(
        vs.size.toLong <= total,
        s"$list keeps ${vs.size} entries but $countAttr is $total"
      )
      _ <- check(flag == (vs.size.toLong < total), s"$flagAttr is $flag for ${vs.size} of $total")
      _ <- check(vs.distinct.size == vs.size, s"$list has duplicate entries")
      _ <- check(total <= Int.MaxValue, s"$countAttr exceeds an int")
    } yield BoundedList(vs, total.toInt, flag)

  def stats(item: Item, e: Expect): Either[String, CollaborationStats] =
    for {
      f <- header(item, e)
      r <- id(f, "researcherId", Researcher)
      src <- source(f, e, Some("stats_schemaVersion"))
      version <- f.str("stats_metricVersion")
      p <- f.count("stats_publicationCount")
      c <- f.count("stats_distinctCoauthorCount")
      t <- f.count("stats_totalCoauthorOccurrences")
      a <- f.dbl("stats_averageCoauthorsPerPaper")
      m <- f.count("stats_maximumCoauthorsOnOnePaper")
      w <- f.dbl("stats_weightedDegree")
      works <- boundedIds(
        f,
        "stats_maximumCoauthorsWorkIds",
        "stats_maximumCoauthorsWorkCount",
        "stats_maximumCoauthorsWorkIdsTruncated"
      )
    } yield CollaborationStats(r, e.window, version, p, c, t, a, m, w, works, src)

  def componentMembership(item: Item, e: Expect): Either[String, ComponentMembership] =
    for {
      f <- header(item, e)
      r <- id(f, "researcherId", Researcher)
      src <- source(f, e, Some("component_schemaVersion"))
      version <- f.str("component_methodVersion")
      comp <- f.str("component_componentId")
      size <- f.count("component_componentSize")
      rep <- id(f, "component_representativeResearcherId", Researcher)
    } yield ComponentMembership(r, e.window, comp, size, rep, version, src)

  def communityMembership(item: Item, e: Expect): Either[String, CommunityMembership] =
    for {
      f <- header(item, e)
      r <- id(f, "researcherId", Researcher)
      src <- source(f, e, Some("community_schemaVersion"))
      version <- f.str("community_methodVersion")
      label <- f.str("community_communityId")
      key <- communityKey(label, e.window)
      size <- f.count("community_communitySize")
      rep <- id(f, "community_representativeResearcherId", Researcher)
      prop <- f.str("community_propagationLabel")
      comp <- f.str("community_componentId")
    } yield CommunityMembership(r, e.window, label, key, size, rep, prop, comp, version, src)

  def bridge(item: Item, e: Expect): Either[String, BridgeMetrics] =
    for {
      f <- header(item, e)
      r <- id(f, "researcherId", Researcher)
      src <- source(f, e, Some("bridge_schemaVersion"))
      version <- f.str("bridge_metricVersion")
      measure <- f.str("bridge_bridgeMeasure")
      community <- f.str("bridge_communityId")
      degree <- f.count("bridge_degree")
      cross <- f.count("bridge_crossCommunityDegree")
      pc <- f.optDbl("bridge_participationCoefficient")
      _ <- check(
        pc.forall(x => x >= 0.0 && x < 1.0),
        "bridge_participationCoefficient is outside [0, 1)"
      )
      distinct <- f.count("bridge_distinctCommunitiesConnected")
    } yield BridgeMetrics(
      r,
      e.window,
      version,
      measure,
      community,
      degree,
      cross,
      pc,
      distinct,
      src
    )

  def coreness(item: Item, e: Expect): Either[String, CorenessMetrics] =
    for {
      f <- header(item, e)
      r <- id(f, "researcherId", Researcher)
      src <- source(f, e, Some("coreness_schemaVersion"))
      version <- f.str("coreness_methodVersion")
      degree <- f.int("coreness_degree")
      core <- f.int("coreness_coreness")
      _ <- check(degree >= 0 && core >= 0, "coreness_degree or coreness_coreness is negative")
    } yield CorenessMetrics(r, e.window, version, degree, core, src)

  def ranking(item: Item, e: Expect, metric: CollaborationMetric): Either[String, RankedValue] =
    for {
      f <- header(item, e)
      src <- source(f, e, Some("rankingSchemaVersion"))
      m <- f.str("metric")
      _ <- check(m == metric.wire, s"metric is $m, not ${metric.wire}")
      key <- f.str("rankingKey")
      _ <- check(key == rankingKey(m, e.window), s"rankingKey $key does not match the row")
      rank <- f.int("rank")
      r <- id(f, "researcherId", Researcher)
      value <- f.str("value")
      vl <- f.optLong("valueLong")
      vd <- f.optDbl("valueDouble")
      typed =
        if (metric.integral) vl.map(MetricValue.ofLong)
        else vd.flatMap(d => MetricValue.ofDouble(d).toOption)
      _ <- check(
        MetricValue.isCanonicalFor(metric, value) && typed.contains(value),
        s"value $value is not the canonical form of its typed value"
      )
      _ <- check(
        if (metric.integral) vd.isEmpty else vl.isEmpty,
        "both valueLong and valueDouble are set"
      )
      comp <- f.int("competitionRank")
      ties <- f.count("tieCount")
      beyond <- f.bool("tieExtendsBeyondTopK")
      ranked <- f.count("rankedCount")
      topK <- f.int("topK")
      _ <- check(
        rank >= 1 && comp >= 1 && comp <= rank && ties >= 1 && rank.toLong <= ranked &&
          rank <= topK && comp.toLong + ties - 1 >= rank.toLong,
        s"rank $rank, competitionRank $comp, tieCount $ties, rankedCount $ranked, topK $topK disagree"
      )
      _ <- check(
        beyond == (comp.toLong + ties - 1 > topK.toLong),
        s"tieExtendsBeyondTopK is $beyond for competitionRank $comp, tieCount $ties, topK $topK"
      )
      sourceTable <- f.str("sourceTable")
      sourceColumn <- f.str("sourceColumn")
      version <- f.str("metricVersion")
    } yield RankedValue(
      metric,
      e.window,
      rank,
      r,
      value,
      vl,
      vd,
      comp,
      ties,
      beyond,
      ranked,
      topK,
      sourceTable,
      sourceColumn,
      version,
      src
    )

  def community(item: Item, e: Expect): Either[String, CommunityRecord] =
    for {
      f <- header(item, e)
      src <- source(f, e, None)
      label <- f.str("communityId")
      key <- communityKey(label, e.window)
      size <- f.count("communitySize")
      rep <- id(f, "representativeResearcherId", Researcher)
      comp <- f.str("componentId")
      internal <- f.count("internalEdgeCount")
      cross <- f.count("crossCommunityEdgeCount")
      version <- f.str("methodVersion")
    } yield CommunityRecord(label, key, e.window, size, rep, comp, internal, cross, version, src)

  def component(item: Item, e: Expect): Either[String, ComponentRecord] =
    for {
      f <- header(item, e)
      src <- source(f, e, None)
      c <- f.str("componentId")
      size <- f.count("componentSize")
      rep <- id(f, "representativeResearcherId", Researcher)
      version <- f.str("methodVersion")
    } yield ComponentRecord(c, e.window, size, rep, version, src)

  def crossEdge(item: Item, e: Expect): Either[String, CrossCommunityEdge] =
    for {
      f <- header(item, e)
      src <- source(f, e, None)
      edge <- id(f, "edgeId", Vector(IdNamespace.CoauthorEdge))
      a <- id(f, "researcherA", Researcher)
      ca <- f.str("communityA")
      b <- id(f, "researcherB", Researcher)
      cb <- f.str("communityB")
      _ <- check(a < b, "researcherA does not sort before researcherB")
      _ <- check(ca != cb, "communityA equals communityB")
      n <- f.count("jointPublicationCount")
      first <- f.int("firstCollaborationYear")
      last <- f.int("lastCollaborationYear")
      _ <- check(
        n >= 1 && first <= last,
        "jointPublicationCount or the collaboration years disagree"
      )
      version <- f.str("methodVersion")
    } yield CrossCommunityEdge(edge, e.window, a, ca, b, cb, n, first, last, version, src)

  def support(item: Item, e: Expect): Either[String, SupportingWork] =
    for {
      f <- header(item, e)
      src <- source(f, e, Some("supportSchemaVersion"))
      edge <- id(f, "edgeId", Vector(IdNamespace.CoauthorEdge))
      work <- anyId(f, "workId")
      title <- f.optStr("title")
      year <- f.int("year")
      a <- id(f, "researcherA", Researcher)
      b <- id(f, "researcherB", Researcher)
      _ <- check(a < b, "researcherA does not sort before researcherB")
    } yield SupportingWork(edge, work, title, year, e.window, a, b, src)
}
