package scholarchain.rag.graph

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

import scholarchain.core.{CoauthorEdge as _, *}
import scholarchain.storage.ports.*

/**
 * Builds core `evidence-item-v2` items from typed collaboration reads (rule `graph-evidence-v1`).
 * Every item gets its ID from core [[EvidenceId.of]] and passes core validation, or it is not built
 * (the caller reports EVIDENCE_INVALID). Values are copied exactly as stored; nothing is computed.
 *
 * Source URIs name where a fact was read and bind the facts that have no typed evidence slot (edge
 * weight and years, ranking position, component, bridge-row counts), so the evidence ID changes
 * when any of them changes. Form: `<scheme>:<segment>/<segment>?<key>=<value>&...`, every segment
 * and value URL-encoded (UTF-8), keys in the fixed order given here.
 *
 * | Evidence              | Type          | Target          | Source URI                                                                                                                                                                            |
 * |:----------------------|:--------------|:----------------|:--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
 * | researcher metric     | METRIC        | researcher      | `serving:<served table>/<spark table>/<column>?metricVersion=`                                                                                                                        |
 * | community metric      | METRIC        | community ID    | same, `communityId` set to the label                                                                                                                                                  |
 * | ranking position      | METRIC        | researcher      | `serving:<served table>/rankings/<METRIC>?column=&metricVersion=&rank=&competitionRank=&tieCount=&tieExtendsBeyondTopK=&rankedCount=&topK=`                                           |
 * | community membership  | COMMUNITY     | researcher      | `serving:<served table>/researcher-communities?communitySize=&methodVersion=`                                                                                                         |
 * | neighboring community | COMMUNITY     | community ID    | `serving:<served table>/cross-community-edges?crossEdgeCount=&anchorEdgeId=&methodVersion=`                                                                                           |
 * | component membership  | SOURCE_RECORD | researcher      | `serving:<served table>/researcher-components?componentId=&componentSize=&methodVersion=`                                                                                             |
 * | bridge row            | SOURCE_RECORD | researcher      | `serving:<served table>/researcher-bridge-metrics?bridgeMeasure=&communityId=&degree=&crossCommunityDegree=&distinctCommunitiesConnected=&metricVersion=`                             |
 * | max-team work         | SOURCE_RECORD | work            | `serving:<served table>/researcher-collaboration-stats/maximumCoauthorsWorkIds?researcherId=&metricVersion=`                                                                          |
 * | coauthor edge (graph) | COAUTHOR_EDGE | graph edge      | `graph:COAUTHORED_WITH?coauthorEdgeId=&researcherA=&researcherB=&jointPublicationCount=&firstCollaborationYear=&lastCollaborationYear=`                                               |
 * | cross-community edge  | COAUTHOR_EDGE | coauthor edge   | `serving:<served table>/cross-community-edges?researcherA=&communityA=&researcherB=&communityB=&jointPublicationCount=&firstCollaborationYear=&lastCollaborationYear=&methodVersion=` |
 * | supporting work       | SOURCE_RECORD | work            | `serving:<served table>/coauthor-edge-support?coauthorEdgeId=&year=`; `text` is the title                                                                                             |
 * | shortest path         | GRAPH_PATH    | last researcher | `graph:shortest-paths?maxDepth=&distance=`                                                                                                                                            |
 *
 * Provenance: stored rows keep their own core Provenance (Spark run ID, snapshot, policy). A graph
 * edge carries GraphProvenance only, so its item records SCHOLARCHAIN, the coauthor edge ID, the
 * edge's run and snapshot, producer [[EdgeProducer]], and the coauthor policy version. A path item
 * records the first hop's graph edge ID with every hop's graph edge ID in `derivedFrom`, the shared
 * run and snapshot of its hops, producer [[PathProducer]], and the coauthor policy version.
 *
 * BRIDGE_SCORE: core has no slot naming the bridge measure, so the item's source URI names the
 * Spark column the value came from (`participationCoefficient`) and its metric version, and the
 * bridge row item names the stored `bridgeMeasure`.
 */
object GraphEvidence {
  val Version = "graph-evidence-v1"
  val EdgeProducer = "collaboration-read.coauthor-edge"
  val PathProducer = "collaboration-read.shortest-paths"

  private def enc(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)

  def uri(scheme: String, segments: Vector[String], params: Vector[(String, String)]): String = {
    val path = segments.map(enc).mkString("/")
    val query =
      if (params.isEmpty) ""
      else params.map { case (k, v) => s"$k=${enc(v)}" }.mkString("?", "&", "")
    s"$scheme:$path$query"
  }

  def window(label: String): Either[String, TimeWindow] =
    TimeWindow.parse(label).flatMap { w =>
      if (s"${w.startYear}-${w.endYear}" == label) Right(w)
      else Left(s"window '$label' is not canonical")
    }

  private def build(
      evidenceType: EvidenceType,
      targetId: String,
      workId: Option[String],
      sourceUri: String,
      graphPath: Option[Vector[String]],
      metric: Option[CollaborationMetric],
      value: Option[String],
      w: Option[TimeWindow],
      communityId: Option[String],
      relatedCommunityId: Option[String],
      text: Option[String],
      provenance: Provenance
  ): Either[String, EvidenceItem] = {
    val textHash = text.map(Sha256.contentHash)
    for {
      id <- EvidenceId.of(
        evidenceType,
        targetId,
        workId,
        sourceUri,
        None,
        graphPath,
        metric,
        value,
        w,
        communityId,
        relatedCommunityId,
        textHash,
        provenance
      )
      item = EvidenceItem(
        SchemaVersions.EvidenceItem.current,
        id,
        evidenceType,
        targetId,
        workId,
        sourceUri,
        None,
        graphPath,
        metric,
        value,
        w,
        communityId,
        relatedCommunityId,
        0.0,
        text,
        textHash,
        provenance
      )
      valid <- Wire.validate(item).left.map(_.map(e => s"${e.path}: ${e.message}").mkString("; "))
    } yield valid
  }

  /**
   * METRIC evidence for an exact stored reading. `communityLabel` is required for a community-level
   * metric (the target is then the community ID of the label and window).
   */
  def metric(
      r: MetricReading,
      communityLabel: Option[String] = None
  ): Either[String, EvidenceItem] =
    window(r.window).flatMap { w =>
      build(
        EvidenceType.Metric,
        r.subjectId,
        None,
        uri(
          "serving",
          Vector(r.source.sourceTable, r.sourceTable, r.sourceColumn),
          Vector("metricVersion" -> r.metricVersion)
        ),
        None,
        Some(r.metric),
        Some(r.value),
        Some(w),
        if (r.metric.communityLevel) communityLabel else None,
        None,
        None,
        r.source.provenance
      )
    }

  /** METRIC evidence for one stored ranking position (the position facts are in the URI). */
  def rankingPosition(r: RankedValue): Either[String, EvidenceItem] =
    window(r.window).flatMap { w =>
      build(
        EvidenceType.Metric,
        r.researcherId,
        None,
        uri(
          "serving",
          Vector(r.source.sourceTable, "rankings", r.metric.wire),
          Vector(
            "sourceTable" -> r.sourceTable,
            "column" -> r.sourceColumn,
            "metricVersion" -> r.metricVersion,
            "rank" -> r.rank.toString,
            "competitionRank" -> r.competitionRank.toString,
            "tieCount" -> r.tieCount.toString,
            "tieExtendsBeyondTopK" -> r.tieExtendsBeyondTopK.toString,
            "rankedCount" -> r.rankedCount.toString,
            "topK" -> r.topK.toString
          )
        ),
        None,
        Some(r.metric),
        Some(r.value),
        Some(w),
        None,
        None,
        None,
        r.source.provenance
      )
    }

  def membership(m: CommunityMembership): Either[String, EvidenceItem] =
    window(m.window).flatMap { w =>
      build(
        EvidenceType.Community,
        m.researcherId,
        None,
        uri(
          "serving",
          Vector(m.source.sourceTable, "researcher-communities"),
          Vector(
            "communitySize" -> m.communitySize.toString,
            "methodVersion" -> m.methodVersion
          )
        ),
        None,
        None,
        None,
        Some(w),
        Some(m.communityId),
        None,
        None,
        m.source.provenance
      )
    }

  def neighbor(n: NeighboringCommunity): Either[String, EvidenceItem] =
    window(n.window).flatMap { w =>
      CommunityId.of(n.communityId, w).flatMap { key =>
        build(
          EvidenceType.Community,
          key,
          None,
          uri(
            "serving",
            Vector(n.firstEdge.source.sourceTable, "cross-community-edges"),
            Vector(
              "crossEdgeCount" -> n.crossEdgeCount.toString,
              "anchorEdgeId" -> n.firstEdge.edgeId,
              "methodVersion" -> n.firstEdge.methodVersion
            )
          ),
          None,
          None,
          None,
          Some(w),
          Some(n.communityId),
          Some(n.neighborCommunityId),
          None,
          n.firstEdge.source.provenance
        )
      }
    }

  def component(c: ComponentMembership): Either[String, EvidenceItem] =
    window(c.window).flatMap { w =>
      build(
        EvidenceType.SourceRecord,
        c.researcherId,
        None,
        uri(
          "serving",
          Vector(c.source.sourceTable, "researcher-components"),
          Vector(
            "componentId" -> c.componentId,
            "componentSize" -> c.componentSize.toString,
            "methodVersion" -> c.methodVersion
          )
        ),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        None,
        c.source.provenance
      )
    }

  def bridgeRow(b: BridgeMetrics): Either[String, EvidenceItem] =
    window(b.window).flatMap { w =>
      build(
        EvidenceType.SourceRecord,
        b.researcherId,
        None,
        uri(
          "serving",
          Vector(b.source.sourceTable, "researcher-bridge-metrics"),
          Vector(
            "bridgeMeasure" -> b.bridgeMeasure,
            "communityId" -> b.communityId,
            "degree" -> b.degree.toString,
            "crossCommunityDegree" -> b.crossCommunityDegree.toString,
            "distinctCommunitiesConnected" -> b.distinctCommunitiesConnected.toString,
            "metricVersion" -> b.metricVersion
          )
        ),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        None,
        b.source.provenance
      )
    }

  def maxTeamWork(s: CollaborationStats, workId: String): Either[String, EvidenceItem] =
    window(s.window).flatMap { w =>
      build(
        EvidenceType.SourceRecord,
        workId,
        Some(workId),
        uri(
          "serving",
          Vector(
            s.source.sourceTable,
            "researcher-collaboration-stats",
            "maximumCoauthorsWorkIds"
          ),
          Vector("researcherId" -> s.researcherId, "metricVersion" -> s.metricVersion)
        ),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        None,
        s.source.provenance
      )
    }

  def edgeProvenance(e: CoauthorEdge): Provenance =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      e.coauthorEdgeId,
      e.provenance.snapshot,
      e.provenance.runId,
      EdgeProducer,
      Some(e.provenance.policyVersion),
      Vector.empty
    )

  def coauthorEdge(e: CoauthorEdge): Either[String, EvidenceItem] =
    window(e.window).flatMap { w =>
      build(
        EvidenceType.CoauthorEdge,
        e.graphEdgeId,
        None,
        uri(
          "graph",
          Vector(EdgeType.CoauthoredWith.wire),
          Vector(
            "coauthorEdgeId" -> e.coauthorEdgeId,
            "researcherA" -> e.researcherA,
            "researcherB" -> e.researcherB,
            "jointPublicationCount" -> e.jointPublicationCount.toString,
            "firstCollaborationYear" -> e.firstCollaborationYear.toString,
            "lastCollaborationYear" -> e.lastCollaborationYear.toString
          )
        ),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        None,
        edgeProvenance(e)
      )
    }

  def crossEdge(e: CrossCommunityEdge): Either[String, EvidenceItem] =
    window(e.window).flatMap { w =>
      build(
        EvidenceType.CoauthorEdge,
        e.edgeId,
        None,
        uri(
          "serving",
          Vector(e.source.sourceTable, "cross-community-edges"),
          Vector(
            "researcherA" -> e.researcherA,
            "communityA" -> e.communityA,
            "researcherB" -> e.researcherB,
            "communityB" -> e.communityB,
            "jointPublicationCount" -> e.jointPublicationCount.toString,
            "firstCollaborationYear" -> e.firstCollaborationYear.toString,
            "lastCollaborationYear" -> e.lastCollaborationYear.toString,
            "methodVersion" -> e.methodVersion
          )
        ),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        None,
        e.source.provenance
      )
    }

  /** SOURCE_RECORD for a supporting work; the untrusted title is the item's `text` (data). */
  def supportingWork(s: SupportingWork): Either[String, EvidenceItem] =
    window(s.window).flatMap { w =>
      build(
        EvidenceType.SourceRecord,
        s.workId,
        Some(s.workId),
        uri(
          "serving",
          Vector(s.source.sourceTable, "coauthor-edge-support"),
          Vector("coauthorEdgeId" -> s.edgeId, "year" -> s.year.toString)
        ),
        None,
        None,
        None,
        Some(w),
        None,
        None,
        s.title,
        s.source.provenance
      )
    }

  /**
   * GRAPH_PATH for one path whose hops share a run, snapshot, and coauthor policy version (a path
   * mixing loads is refused: it is not one graph fact).
   */
  def path(p: CollaborationPath, windowLabel: String, maxDepth: Int): Either[String, EvidenceItem] =
    for {
      w <- window(windowLabel)
      first <- p.hops.headOption.toRight("path has no hops")
      origins = p.hops.map(h => (h.edge.provenance.runId, h.edge.provenance.snapshot))
      policies = p.hops.map(_.edge.provenance.policyVersion)
      _ <-
        if (origins.distinct.size == 1 && policies.distinct.size == 1) Right(())
        else Left("path hops come from different graph loads or coauthor policies")
      item <- build(
        EvidenceType.GraphPath,
        p.researcherIds.last,
        None,
        uri(
          "graph",
          Vector("shortest-paths"),
          Vector("maxDepth" -> maxDepth.toString, "distance" -> p.hops.size.toString)
        ),
        Some(p.researcherIds),
        None,
        None,
        Some(w),
        None,
        None,
        None,
        Provenance(
          SchemaVersions.Provenance.current,
          SourceType.ScholarChain,
          first.edge.graphEdgeId,
          first.edge.provenance.snapshot,
          first.edge.provenance.runId,
          PathProducer,
          Some(first.edge.provenance.policyVersion),
          p.hops.map(_.edge.graphEdgeId)
        )
      )
    } yield item
}
