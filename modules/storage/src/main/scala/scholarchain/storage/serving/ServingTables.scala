package scholarchain.storage.serving

import scholarchain.storage.config.ServingTableNames
import scholarchain.storage.items.{Attr, TableDefinition}
import scholarchain.storage.ports.{CellValue, ExportRow, KeySchema}

/**
 * The five DynamoDB serving tables (Phase 9, human decision H2) and their item keys. The design
 * document for infra-engineer is `modules/storage/docs/serving-tables.md`; this object is its
 * executable form.
 *
 * Every serving key is '''run-scoped''': the partition key starts with the Spark run ID, so the
 * rows of two Spark runs never share a key. Loading is create-only (a conditional put that never
 * overwrites a different item), so a reload of the same run is a no-op, a new run is loaded beside
 * the old one, and readers select one run by configuration (`serving.read.run-id`). Removing an old
 * run is a human-approved cleanup (data destruction), never a loader action.
 *
 * Both key attributes are strings named `pk` and `sk`. Key components never contain `#` (the loader
 * refuses such a value), so the composite keys below are unambiguous.
 *
 * '''ResearcherMetrics''' (the five `-flat` tables, one item per Spark row)
 *   - M1: every metric row of one researcher in one window: Query(pk = `<runId>#<researcherId>`, sk
 *     begins_with `<window>#`), at most 5 items.
 *   - keys: pk `<runId>#<researcherId>`, sk `<window>#<kind>`, kind one of `stats`, `component`,
 *     `community`, `bridge`, `coreness`.
 *
 * '''CollaborationGroups''' (communities, components, community members, cross-community edges;
 * every fact about one community of one window is in one item collection)
 *   - G1: one community or component: GetItem(pk = `<runId>#<groupId>`, sk = `<window>`).
 *   - G2: the members of a community, by researcher ID: Query(pk = `<runId>#<communityId>`, sk
 *     begins_with `<window>#member#`), bounded.
 *   - G3: the cross-community edges of a community, by edge ID: Query(pk = `<runId>#<communityId>`,
 *     sk begins_with `<window>#edge#`), bounded. Every edge is stored twice, once under each
 *     endpoint community.
 *   - keys: pk `<runId>#<communityId or componentId>`; sk `<window>` (the group row),
 *     `<window>#member#<researcherId>` (a copy of the researcher's `researcher-communities-flat`
 *     row), `<window>#edge#<edgeId>` (a copy of the `cross-community-edges` row).
 *   - No GSI: these are adjacency items written by the loader. A GSI on `community_communityId` or
 *     `communityA`/`communityB` would be eventually consistent, so a member or edge list read right
 *     after the window's completion record could be silently short, and a bounded read could not
 *     report truncation exactly. Strongly consistent base-table queries can.
 *
 * '''MetricRankings''' (`researcher-metric-rankings`)
 *   - K1: the top positions of one metric in one window: Query(pk = `<runId>#<METRIC>#<window>`) in
 *     sort-key order, bounded.
 *   - keys: pk `<runId>#<rankingKey>`, sk the rank as 10 zero-padded decimal digits (string order
 *     equals rank order).
 *
 * '''CoauthorEdgeSupport''' (`coauthor-edge-support` v2)
 *   - S1: the supporting works of one coauthor edge, by work ID: Query(pk = `<runId>#<edgeId>`),
 *     bounded.
 *   - keys: pk `<runId>#<edgeId>`, sk `<workId>`.
 *
 * '''ServingCatalog''' (which (table, window) pairs of a run are completely loaded)
 *   - C1: is window W of table T loaded for run R: GetItem(pk = R, sk = `<T>#<W>`).
 *   - C2: the loaded windows of T for R: Query(pk = R, sk begins_with `<T>#`), bounded.
 *   - written by the loader only after every item of the (table, window) was created or found
 *     unchanged; a window with any rejected or conflicting item gets no record, so readers refuse
 *     it (`WindowNotLoaded`) instead of serving a partial window.
 *
 * TTL: none on any serving table (loaded Spark outputs are audit-relevant facts, not disposable
 * data). Capacity mode: on-demand (PAY_PER_REQUEST): loads are bursty, reads sporadic.
 */
object ServingTables {
  val ItemSchemaVersion = "serving-row-item-v1"
  val CatalogSchemaVersion = "serving-catalog-item-v1"

  val Pk = "pk"
  val Sk = "sk"
  val Keys: KeySchema = KeySchema(Pk, Sk)

  /** Attribute names every serving item uses besides its row columns. */
  val ItemKind = "itemKind"
  val SourceTable = "exportTable"
  val ProvenanceSchemaVersion = "provenanceSchemaVersion"
  val ProvenanceDerivedFrom = "provenanceDerivedFrom"

  /** Catalog item attributes. */
  val Window = "window"
  val Rows = "rows"
  val Items = "items"
  val TableChecksum = "tableChecksum"
  val JsonLinesChecksum = "jsonLinesChecksum"
  val SourceSchemaVersion = "manifestSchemaVersion"

  /** Names a Spark column may not use, because the item layout owns them. */
  val Reserved: Set[String] = Set(
    Pk,
    Sk,
    ItemKind,
    SourceTable,
    ProvenanceSchemaVersion,
    ProvenanceDerivedFrom,
    Attr.SourceDataset,
    Attr.SourceRecordId,
    Attr.Snapshot,
    Attr.RunId,
    Attr.Producer,
    Attr.PolicyVersion,
    Attr.SchemaVersion,
    Attr.ContentSha256,
    Attr.ExpiresAt
  )

  val ResearcherMetricsTable: TableDefinition =
    TableDefinition("ResearcherMetrics", Keys, None, ItemSchemaVersion)
  val CollaborationGroups: TableDefinition =
    TableDefinition("CollaborationGroups", Keys, None, ItemSchemaVersion)
  val MetricRankings: TableDefinition =
    TableDefinition("MetricRankings", Keys, None, ItemSchemaVersion)
  val CoauthorEdgeSupport: TableDefinition =
    TableDefinition("CoauthorEdgeSupport", Keys, None, ItemSchemaVersion)
  val ServingCatalog: TableDefinition =
    TableDefinition("ServingCatalog", Keys, None, CatalogSchemaVersion)

  val all: Vector[TableDefinition] =
    Vector(
      ResearcherMetricsTable,
      CollaborationGroups,
      MetricRankings,
      CoauthorEdgeSupport,
      ServingCatalog
    )

  def nameOf(d: TableDefinition, names: ServingTableNames): String = d match {
    case ResearcherMetricsTable => names.researcherMetrics
    case CollaborationGroups    => names.collaborationGroups
    case MetricRankings         => names.metricRankings
    case CoauthorEdgeSupport    => names.coauthorEdgeSupport
    case ServingCatalog         => names.servingCatalog
    case other => throw new IllegalArgumentException(s"unknown serving table ${other.logical}")
  }

  // ---- Item kinds

  object Kind {
    val Stats = "stats"
    val Component = "component"
    val Community = "community"
    val Bridge = "bridge"
    val Coreness = "coreness"
    val CommunityGroup = "community-group"
    val ComponentGroup = "component-group"
    val Member = "community-member"
    val CrossEdge = "cross-community-edge"
    val Ranking = "ranking"
    val Support = "edge-support"

    val researcherKinds: Vector[String] = Vector(Stats, Component, Community, Bridge, Coreness)
  }

  // ---- Keys

  val Sep: String = Attr.KeySeparator
  val MemberInfix = "member"
  val EdgeInfix = "edge"

  /** Digits of the zero-padded rank sort key (an Int has at most 10 digits). */
  val RankDigits = 10

  def runScoped(runId: String, id: String): String = s"$runId$Sep$id"
  def metricSk(window: String, kind: String): String = s"$window$Sep$kind"
  def metricPrefix(window: String): String = s"$window$Sep"
  def memberSk(window: String, researcherId: String): String =
    s"$window$Sep$MemberInfix$Sep$researcherId"
  def memberPrefix(window: String): String = s"$window$Sep$MemberInfix$Sep"
  def edgeSk(window: String, edgeId: String): String = s"$window$Sep$EdgeInfix$Sep$edgeId"
  def edgePrefix(window: String): String = s"$window$Sep$EdgeInfix$Sep"
  def rankSk(rank: Int): String = String.format(s"%0${RankDigits}d", Integer.valueOf(rank))
  def rankingKey(metric: String, window: String): String = s"$metric$Sep$window"
  def catalogSk(table: String, window: String): String = s"$table$Sep$window"
  def catalogPrefix(table: String): String = s"$table$Sep"

  // ---- Spark tables served

  /** How a Spark table carries its row provenance. */
  sealed trait ProvenanceForm
  object ProvenanceForm {

    /** Eight `<prefix>provenance*` string columns (`derivedFrom` a JSON array string). */
    final case class Flat(prefix: String) extends ProvenanceForm

    /** One struct column (core Provenance fields, `derivedFrom` an array of strings). */
    final case class Struct(column: String) extends ProvenanceForm
  }

  /** The flat provenance column suffixes, in core Provenance order (Spark `ServingExport`). */
  val FlatProvenanceColumns: Vector[(String, String)] = Vector(
    "schemaVersion" -> "provenanceSchemaVersion",
    "sourceDataset" -> "provenanceSourceDataset",
    "sourceRecordId" -> "provenanceSourceRecordId",
    "snapshot" -> "provenanceSnapshot",
    "runId" -> "provenanceRunId",
    "producer" -> "provenanceProducer",
    "policyVersion" -> "provenancePolicyVersion",
    "derivedFrom" -> "provenanceDerivedFrom"
  )

  /** The columns of a provenance form (removed from the item; provenance is normalized). */
  def provenanceColumns(f: ProvenanceForm): Set[String] = f match {
    case ProvenanceForm.Flat(p)   => FlatProvenanceColumns.map(p + _._2).toSet
    case ProvenanceForm.Struct(c) => Set(c)
  }

  /**
   * One item a Spark row becomes: the table, the item kind, and the key (from the run ID and the
   * row, Left when a key column is missing or not a usable string).
   */
  final case class Projection(
      table: TableDefinition,
      kind: String,
      key: (String, String, ExportRow) => Either[String, (String, String)]
  )

  /**
   * A served Spark table: its provenance form, the columns its decoder needs with the Spark SQL
   * types accepted for each, and the items each row becomes.
   */
  final case class ServedTable(
      sparkTable: String,
      provenance: ProvenanceForm,
      required: Vector[(String, Set[String])],
      projections: Vector[Projection]
  )

  private val Str = Set("string")
  private val Integral = Set("int", "bigint")
  private val Dbl = Set("double")
  private val Bool = Set("boolean")

  private def flatColumns(
      p: String,
      fields: (String, Set[String])*
  ): Vector[(String, Set[String])] =
    Vector("window" -> Str, "researcherId" -> Str, s"${p}schemaVersion" -> Str) ++
      fields.map { case (n, t) => (p + n) -> t } ++
      FlatProvenanceColumns.map { case (_, c) => (p + c) -> Str }

  /** A key component: a non-empty string without `#`, or why not. */
  def component(row: ExportRow, column: String): Either[String, String] =
    row.at(column) match {
      case CellValue.Text(s) if s != null && s.trim.nonEmpty =>
        if (s.contains(Sep)) Left(s"$column contains '$Sep'")
        else if (s.exists(Character.isISOControl)) Left(s"$column contains a control character")
        else Right(s)
      case _ => Left(s"$column is null, empty, or not a string")
    }

  private def rank(row: ExportRow): Either[String, Int] =
    row.at("rank") match {
      case CellValue.Integral(n) if n >= 1 && n <= Int.MaxValue =>
        Right(n.toInt)
      case _ => Left("rank is not a positive int")
    }

  private def researcherMetric(kind: String): Projection =
    Projection(
      ResearcherMetricsTable,
      kind,
      (run, w, row) =>
        component(row, "researcherId").map(r => (runScoped(run, r), metricSk(w, kind)))
    )

  private def statsFlat = ServedTable(
    "researcher-collaboration-stats-flat",
    ProvenanceForm.Flat("stats_"),
    flatColumns(
      "stats_",
      "metricVersion" -> Str,
      "publicationCount" -> Integral,
      "distinctCoauthorCount" -> Integral,
      "totalCoauthorOccurrences" -> Integral,
      "averageCoauthorsPerPaper" -> Dbl,
      "maximumCoauthorsOnOnePaper" -> Integral,
      "weightedDegree" -> Dbl,
      "maximumCoauthorsWorkIds" -> Str,
      "maximumCoauthorsWorkCount" -> Integral,
      "maximumCoauthorsWorkIdsTruncated" -> Bool
    ),
    Vector(researcherMetric(Kind.Stats))
  )

  private def componentsFlat = ServedTable(
    "researcher-components-flat",
    ProvenanceForm.Flat("component_"),
    flatColumns(
      "component_",
      "methodVersion" -> Str,
      "componentId" -> Str,
      "componentSize" -> Integral,
      "representativeResearcherId" -> Str
    ),
    Vector(researcherMetric(Kind.Component))
  )

  private def communitiesFlat = ServedTable(
    "researcher-communities-flat",
    ProvenanceForm.Flat("community_"),
    flatColumns(
      "community_",
      "methodVersion" -> Str,
      "communityId" -> Str,
      "communitySize" -> Integral,
      "representativeResearcherId" -> Str,
      "propagationLabel" -> Str,
      "componentId" -> Str
    ),
    Vector(
      researcherMetric(Kind.Community),
      Projection(
        CollaborationGroups,
        Kind.Member,
        (run, w, row) =>
          for {
            c <- component(row, "community_communityId")
            r <- component(row, "researcherId")
          } yield (runScoped(run, c), memberSk(w, r))
      )
    )
  )

  private def bridgeFlat = ServedTable(
    "researcher-bridge-metrics-flat",
    ProvenanceForm.Flat("bridge_"),
    flatColumns(
      "bridge_",
      "metricVersion" -> Str,
      "bridgeMeasure" -> Str,
      "communityId" -> Str,
      "degree" -> Integral,
      "crossCommunityDegree" -> Integral,
      "participationCoefficient" -> Dbl,
      "distinctCommunitiesConnected" -> Integral
    ),
    Vector(researcherMetric(Kind.Bridge))
  )

  private def corenessFlat = ServedTable(
    "researcher-coreness-flat",
    ProvenanceForm.Flat("coreness_"),
    flatColumns(
      "coreness_",
      "methodVersion" -> Str,
      "degree" -> Integral,
      "coreness" -> Integral
    ),
    Vector(researcherMetric(Kind.Coreness))
  )

  private def rankings = ServedTable(
    "researcher-metric-rankings",
    ProvenanceForm.Flat(""),
    Vector(
      "window" -> Str,
      "rankingKey" -> Str,
      "rank" -> Integral,
      "metric" -> Str,
      "researcherId" -> Str,
      "value" -> Str,
      "valueLong" -> Integral,
      "valueDouble" -> Dbl,
      "competitionRank" -> Integral,
      "tieCount" -> Integral,
      "tieExtendsBeyondTopK" -> Bool,
      "rankedCount" -> Integral,
      "topK" -> Integral,
      "sourceTable" -> Str,
      "sourceColumn" -> Str,
      "metricVersion" -> Str,
      "rankingSchemaVersion" -> Str
    ) ++ FlatProvenanceColumns.map { case (_, c) => c -> Str },
    Vector(
      Projection(
        MetricRankings,
        Kind.Ranking,
        (run, _, row) =>
          for {
            k <- rankingKeyOf(row)
            n <- rank(row)
          } yield (runScoped(run, k), rankSk(n))
      )
    )
  )

  /** The ranking key, which contains exactly one `#` (`<metric>#<window>`, Spark's own). */
  private def rankingKeyOf(row: ExportRow): Either[String, String] =
    row.at("rankingKey") match {
      case CellValue.Text(k) =>
        (row.at("metric"), row.at("window")) match {
          case (
                CellValue.Text(m),
                CellValue.Text(w)
              ) if k == rankingKey(m, w) && !m.contains(Sep) && !w.contains(Sep) =>
            Right(k)
          case _ => Left("rankingKey is not <metric>#<window> of the row")
        }
      case _ => Left("rankingKey is null or not a string")
    }

  private val structProvenance = ProvenanceForm.Struct("provenance")
  private def struct = "provenance" -> Set("struct")

  private def communities = ServedTable(
    "communities",
    structProvenance,
    Vector(
      "window" -> Str,
      "communityId" -> Str,
      "communitySize" -> Integral,
      "representativeResearcherId" -> Str,
      "componentId" -> Str,
      "internalEdgeCount" -> Integral,
      "crossCommunityEdgeCount" -> Integral,
      "methodVersion" -> Str,
      struct
    ),
    Vector(
      Projection(
        CollaborationGroups,
        Kind.CommunityGroup,
        (run, w, row) => component(row, "communityId").map(c => (runScoped(run, c), w))
      )
    )
  )

  private def components = ServedTable(
    "components",
    structProvenance,
    Vector(
      "window" -> Str,
      "componentId" -> Str,
      "componentSize" -> Integral,
      "representativeResearcherId" -> Str,
      "methodVersion" -> Str,
      struct
    ),
    Vector(
      Projection(
        CollaborationGroups,
        Kind.ComponentGroup,
        (run, w, row) => component(row, "componentId").map(c => (runScoped(run, c), w))
      )
    )
  )

  private def crossEdge(side: String) =
    Projection(
      CollaborationGroups,
      Kind.CrossEdge,
      (run, w, row) =>
        for {
          c <- component(row, side)
          e <- component(row, "edgeId")
        } yield (runScoped(run, c), edgeSk(w, e))
    )

  private def crossCommunityEdges = ServedTable(
    "cross-community-edges",
    structProvenance,
    Vector(
      "window" -> Str,
      "edgeId" -> Str,
      "researcherA" -> Str,
      "communityA" -> Str,
      "researcherB" -> Str,
      "communityB" -> Str,
      "jointPublicationCount" -> Integral,
      "firstCollaborationYear" -> Integral,
      "lastCollaborationYear" -> Integral,
      "methodVersion" -> Str,
      struct
    ),
    Vector(crossEdge("communityA"), crossEdge("communityB"))
  )

  private def support = ServedTable(
    "coauthor-edge-support",
    structProvenance,
    Vector(
      "window" -> Str,
      "edgeId" -> Str,
      "researcherA" -> Str,
      "researcherB" -> Str,
      "workId" -> Str,
      "year" -> Integral,
      "title" -> Str,
      "supportSchemaVersion" -> Str,
      struct
    ),
    Vector(
      Projection(
        CoauthorEdgeSupport,
        Kind.Support,
        (run, _, row) =>
          for {
            e <- component(row, "edgeId")
            wk <- component(row, "workId")
          } yield (runScoped(run, e), wk)
      )
    )
  )

  /** Every served Spark table, by name. Other manifest tables are registered only. */
  val served: Map[String, ServedTable] =
    Vector(
      statsFlat,
      componentsFlat,
      communitiesFlat,
      bridgeFlat,
      corenessFlat,
      rankings,
      communities,
      components,
      crossCommunityEdges,
      support
    ).map(t => t.sparkTable -> t).toMap

  /** The Spark tables whose rows make the ResearcherMetricsTable items of one window. */
  val ResearcherMetricTables: Vector[String] = Vector(
    "researcher-collaboration-stats-flat",
    "researcher-components-flat",
    "researcher-communities-flat",
    "researcher-bridge-metrics-flat",
    "researcher-coreness-flat"
  )
  val RankingsTable = "researcher-metric-rankings"
  val CommunitiesTable = "communities"
  val ComponentsTable = "components"
  val CrossEdgesTable = "cross-community-edges"
  val SupportTable = "coauthor-edge-support"
  val CommunityMembersTable = "researcher-communities-flat"
}
