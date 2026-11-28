package scholarchain.spark.identity

import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.{functions => F, DataFrame, Dataset}
import scholarchain.core.{ExternalIdScheme, MatchOutcome, Orcid, ResearcherId}
import scholarchain.spark.graph.ConnectedLabels
import scholarchain.spark.io.{DecisionRow, MentionRow}
import scholarchain.spark.FreshJoins._

/** One external identifier of a researcher (core `ExternalId`, as a Spark struct). */
final case class ExternalIdCol(scheme: String, value: String)

/**
 * Turns entity-resolution decisions into canonical researcher identities (rule
 * `spark-identity-cluster-v2`). Window-independent: one identity per researcher for every window,
 * so windows can be compared on the same IDs.
 *
 * Rule, in order:
 *
 *   1. Final decision per mention pair: an adjudicated decision supersedes the base decision for
 *      the same (sourceId, targetId). Every decision must carry the configured ER policy version
 *      (otherwise the run fails). A decision that names a mention absent from the mention table is
 *      an identity violation: it is emitted and takes no part in merging.
 *   2. Candidate clusters: connected components over ACCEPTED final decisions only.
 *   3. A candidate cluster is contradicted when any two of its mentions have a final decision that
 *      is not ACCEPTED (REJECTED, UNRESOLVED, or CONFLICT), when its mentions carry more than one
 *      distinct ORCID iD, or (since v2) when two of its mentions are author slots of the same work
 *      in the same source (equal `source` and `workId`): two slots of one author list are two
 *      coauthors, never one person, and merging them would turn a real coauthor edge into a dropped
 *      self pair (reason code `CLUSTER_SAME_SOURCE_WORK_MENTIONS`). A contradicted cluster is not
 *      merged: each of its mentions becomes its own researcher, with reason codes. This keeps "only
 *      ACCEPTED pairs merge" true after transitive closure.
 *   4. Every other mention (no ACCEPTED link) becomes its own researcher, with reason codes, so
 *      unresolved mentions are preserved and never force-merged.
 *   5. Researcher ID: `researcher:v1:orcid:<iD>` when the researcher's mentions carry exactly one
 *      ORCID iD and no other researcher carries it; otherwise `researcher-identity:v1:` from
 *      (identity policy version, anchor), where the anchor is the smallest member mention ID.
 *
 * Shuffles: the decision ranking (window by pair), the mention-existence semi joins, the
 * connected-labels loop, the same-source-work aggregation (by label, source, work), the
 * contradiction joins (by mention, then by label), the per-cluster and per-mention aggregations,
 * and the ORCID uniqueness aggregation. Intermediate results that are read more than once are
 * checkpointed (eager reliable checkpoint), which also cuts the lineage so query plans stay small;
 * jobs 1 and 2 read the checkpointed mention identity.
 */
object IdentityResolution {

  val Merged = "MERGED"
  val Singleton = "SINGLETON"
  val OrcidKind = "ORCID"
  val IdentityKind = "IDENTITY"

  /** Reason code: the candidate cluster holds two author slots of one work in one source. */
  val SameSourceWorkCode = "CLUSTER_SAME_SOURCE_WORK_MENTIONS"

  final case class Settings(
      acceptedPolicyVersion: String,
      identityPolicyVersion: String,
      maxIterations: Int,
      checkpointInterval: Int
  )

  /**
   * `mentionIdentity`: one row per mention (mentionId, workId, source, sourceRecordId, snapshot,
   * rawName, researcherId, resolutionStatus, reasonCodes, and decision counts by outcome).
   * `researchers`: one row per researcher. `identityViolations`: decisions naming unknown mentions.
   */
  final case class Output(
      mentionIdentity: DataFrame,
      researchers: DataFrame,
      identityViolations: DataFrame,
      stats: Map[String, Long]
  )

  private val outcomes =
    Seq(
      MatchOutcome.Accepted,
      MatchOutcome.Rejected,
      MatchOutcome.Unresolved,
      MatchOutcome.Conflict
    )
      .map(_.wire)

  /** Reason codes of one mention (pure; unit-tested without Spark). */
  def reasonCodes(
      contradicted: Boolean,
      contradictingOutcomes: Seq[String],
      orcidConflict: Boolean,
      sameWorkConflict: Boolean,
      singleton: Boolean,
      decisionCounts: Map[String, Long],
      invalidOrcid: Boolean
  ): Seq[String] = {
    val base =
      if (contradicted)
        contradictingOutcomes.distinct.sorted.map(o => s"CLUSTER_CONTRADICTED_BY_$o") ++
          (if (orcidConflict) Seq("CLUSTER_ORCID_CONFLICT") else Seq.empty) ++
          (if (sameWorkConflict) Seq(SameSourceWorkCode) else Seq.empty)
      else if (!singleton) Seq.empty
      else if (decisionCounts.values.sum == 0L) Seq("NO_MATCH_CANDIDATE")
      else
        "NO_ACCEPTED_DECISION" +: outcomes
          .filter(o => decisionCounts.getOrElse(o, 0L) > 0L)
          .map(o => s"HAS_${o}_DECISION")
    (base ++ (if (invalidOrcid) Seq("INVALID_ORCID_IGNORED") else Seq.empty)).distinct.sorted
  }

  /** The researcher ID for an identity kind (pure; fails loudly on an impossible input). */
  def researcherId(kind: String, orcid: String, anchor: String, policyVersion: String): String = {
    val id =
      if (kind == OrcidKind) ResearcherId.orcid(orcid)
      else ResearcherId.identity(policyVersion, anchor)
    id.fold(reason => throw new IllegalArgumentException(s"researcher ID: $reason"), identity)
  }

  /** [[researcherId]], or null for an impossible input (the job then fails on the null ID). */
  def researcherIdOrNull(kind: String, orcid: String, anchor: String, policy: String): String =
    try researcherId(kind, orcid, anchor, policy)
    catch { case _: IllegalArgumentException => null }

  /** External IDs of one mention: its ORCID and its source person key (OpenAlex, dblp). */
  def externalIds(source: String, orcid: String, personKey: String): Seq[ExternalIdCol] = {
    val o = Option(orcid)
      .flatMap(v => Orcid.normalize(v).toOption)
      .map(v => ExternalIdCol(ExternalIdScheme.Orcid.wire, v))
    val schemeFor: Option[ExternalIdScheme] = source match {
      case "OPENALEX" => Some(ExternalIdScheme.OpenAlexAuthor)
      case "DBLP"     => Some(ExternalIdScheme.DblpPerson)
      case _          => None
    }
    val k = for {
      key <- Option(personKey)
      scheme <- schemeFor
      v <- ResearcherId.normalizeExternal(scheme, key).toOption
    } yield ExternalIdCol(scheme.wire, v)
    (o.toSeq ++ k.toSeq).distinct
  }

  def resolve(
      mentions: Dataset[MentionRow],
      decisions: Dataset[DecisionRow],
      s: Settings
  ): Output = {
    val spark = mentions.sparkSession
    import spark.implicits._

    val wrongPolicy = decisions.where($"policyVersion" =!= s.acceptedPolicyVersion).count()
    if (wrongPolicy > 0)
      throw new IllegalStateException(
        s"$wrongPolicy decision(s) are not under ER policy ${s.acceptedPolicyVersion}"
      )

    val normOrcid = F.udf((o: String) =>
      if (o == null) null else Orcid.normalize(o).fold(_ => null: String, v => v)
    )
    val m = mentions
      .toDF()
      .select(
        $"mentionId",
        $"workId",
        $"source",
        $"sourceRecordId",
        $"rawName",
        $"orcid",
        $"sourcePersonKey",
        $"snapshot"
      )
      .withColumn("normOrcid", normOrcid($"orcid"))
      .withColumn("invalidOrcid", $"orcid".isNotNull && $"normOrcid".isNull)
    val ids = m.select($"mentionId")

    // 1. Final decision per pair (adjudicated first), and mention existence.
    val ranked = decisions
      .toDF()
      .withColumn(
        "rank",
        F.row_number()
          .over(
            Window
              .partitionBy("sourceId", "targetId")
              .orderBy($"adjudicated".desc, $"decisionId")
          )
      )
      .checkpoint()
    val superseded = ranked.where($"rank" > 1).count()
    val finalDecisions = ranked.where($"rank" === 1).drop("rank")
    val known = finalDecisions
      .joinFresh(ids.withColumnRenamed("mentionId", "sourceId"), Seq("sourceId"), "left_semi")
      .joinFresh(ids.withColumnRenamed("mentionId", "targetId"), Seq("targetId"), "left_semi")
      .checkpoint()
    val violations = finalDecisions
      .joinFresh(known.select("decisionId"), Seq("decisionId"), "left_anti")
      .joinFresh(
        ids.withColumnRenamed("mentionId", "sourceId").withColumn("sourceKnown", F.lit(true)),
        Seq("sourceId"),
        "left"
      )
      .joinFresh(
        ids.withColumnRenamed("mentionId", "targetId").withColumn("targetKnown", F.lit(true)),
        Seq("targetId"),
        "left"
      )
      .select(
        $"decisionId",
        $"sourceId",
        $"targetId",
        $"outcome",
        F.when($"sourceKnown".isNull && $"targetKnown".isNull, "DECISION_BOTH_MENTIONS_UNKNOWN")
          .when($"sourceKnown".isNull, "DECISION_SOURCE_MENTION_UNKNOWN")
          .otherwise("DECISION_TARGET_MENTION_UNKNOWN")
          .as("code")
      )
      .checkpoint()

    // 2. Candidate clusters over ACCEPTED links.
    val accepted = known
      .where($"outcome" === MatchOutcome.Accepted.wire)
      .select($"sourceId".as("src"), $"targetId".as("dst"), $"confidence")
      .checkpoint()
    val cc = ConnectedLabels.compute(
      accepted.select("src", "dst"),
      s.maxIterations,
      s.checkpointInterval
    )
    val labelled = m
      .joinFresh(cc.labels.withColumnRenamed("vertex", "mentionId"), Seq("mentionId"), "left")
      .withColumn("label", F.coalesce($"label", $"mentionId"))
      .checkpoint()

    // 3. Contradictions inside candidate clusters.
    val labelOf = labelled.select($"mentionId", $"label")
    val contradictions = known
      .where($"outcome" =!= MatchOutcome.Accepted.wire)
      .select($"sourceId", $"targetId", $"outcome")
      .joinFresh(labelOf.toDF("sourceId", "labelA"), Seq("sourceId"))
      .joinFresh(labelOf.toDF("targetId", "labelB"), Seq("targetId"))
      .where($"labelA" === $"labelB")
      .groupBy($"labelA".as("label"))
      .agg(F.collect_set($"outcome").as("contradictingOutcomes"))
    val orcidConflicts = labelled
      .where($"normOrcid".isNotNull)
      .groupBy("label")
      .agg(F.countDistinct($"normOrcid").as("orcidCount"))
      .where($"orcidCount" > 1)
      .select($"label", F.lit(true).as("orcidConflict"))
    // Two mentions of one (source, workId) are two slots of one author list: coauthors, not one
    // person. A cluster holding such a pair is contradicted.
    val sameWorkConflicts = labelled
      .groupBy("label", "source", "workId")
      .agg(F.count(F.lit(1)).as("slots"))
      .where($"slots" > 1)
      .select($"label")
      .distinct()
      .withColumn("sameWorkConflict", F.lit(true))
    val candidateSize = labelled.groupBy("label").agg(F.count(F.lit(1)).as("candidateSize"))

    // Decision counts per mention, by final outcome.
    val perMentionOutcome = known
      .select($"sourceId".as("mentionId"), $"outcome")
      .union(known.select($"targetId".as("mentionId"), $"outcome"))
      .groupBy("mentionId")
      .pivot("outcome", outcomes)
      .count()
    val countCols = outcomes.map(o => s"decisions$o")
    val counts = outcomes.zip(countCols).foldLeft(perMentionOutcome) { case (df, (o, c)) =>
      df.withColumnRenamed(o, c)
    }

    val reasonUdf = F.udf(
      (
          contradicted: Boolean,
          contradicting: Seq[String],
          orcidConflict: Boolean,
          sameWorkConflict: Boolean,
          singleton: Boolean,
          acc: Long,
          rej: Long,
          unr: Long,
          con: Long,
          invalidOrcid: Boolean
      ) =>
        reasonCodes(
          contradicted,
          Option(contradicting).getOrElse(Seq.empty),
          orcidConflict,
          sameWorkConflict,
          singleton,
          outcomes.zip(Seq(acc, rej, unr, con)).toMap,
          invalidOrcid
        )
    )

    val clustered = labelled
      .joinFresh(contradictions, Seq("label"), "left")
      .joinFresh(orcidConflicts, Seq("label"), "left")
      .joinFresh(sameWorkConflicts, Seq("label"), "left")
      .joinFresh(candidateSize, Seq("label"))
      .joinFresh(counts, Seq("mentionId"), "left")
      .na
      .fill(0L, countCols)
      .withColumn("orcidConflict", F.coalesce($"orcidConflict", F.lit(false)))
      .withColumn("sameWorkConflict", F.coalesce($"sameWorkConflict", F.lit(false)))
      .withColumn(
        "contradicted",
        $"candidateSize" > 1 &&
          ($"contradictingOutcomes".isNotNull || $"orcidConflict" || $"sameWorkConflict")
      )
      .withColumn(
        "clusterKey",
        F.when($"contradicted", $"mentionId").otherwise($"label")
      )
    val finalSize = clustered.groupBy("clusterKey").agg(F.count(F.lit(1)).as("clusterSize"))
    val withStatus = clustered
      .joinFresh(finalSize, Seq("clusterKey"))
      .withColumn(
        "resolutionStatus",
        F.when($"clusterSize" > 1, F.lit(Merged)).otherwise(F.lit(Singleton))
      )
      .withColumn(
        "reasonCodes",
        reasonUdf(
          $"contradicted",
          $"contradictingOutcomes",
          $"orcidConflict",
          $"sameWorkConflict",
          $"clusterSize" === 1,
          F.col(countCols(0)),
          F.col(countCols(1)),
          F.col(countCols(2)),
          F.col(countCols(3)),
          $"invalidOrcid"
        )
      )
      .checkpoint()

    // 4. Researchers.
    val extUdf =
      F.udf((source: String, orcid: String, key: String) => externalIds(source, orcid, key))
    val nameCounts = withStatus
      .groupBy("clusterKey", "rawName")
      .agg(F.count(F.lit(1)).as("n"))
      .withColumn(
        "rank",
        F.row_number()
          .over(Window.partitionBy("clusterKey").orderBy($"n".desc, $"rawName"))
      )
      .where($"rank" === 1)
      .select($"clusterKey", $"rawName".as("displayName"))
    val keyOf = withStatus.select($"mentionId", $"clusterKey")
    val mergeConfidence = accepted
      .joinFresh(keyOf.toDF("src", "keyA"), Seq("src"))
      .joinFresh(keyOf.toDF("dst", "keyB"), Seq("dst"))
      .where($"keyA" === $"keyB")
      .groupBy($"keyA".as("clusterKey"))
      .agg(F.min("confidence").as("mergeConfidence"))
    val clusters = withStatus
      .withColumn("ext", extUdf($"source", $"normOrcid", $"sourcePersonKey"))
      .groupBy("clusterKey")
      .agg(
        F.min("mentionId").as("identityAnchor"),
        F.sort_array(F.collect_list("mentionId")).as("mentionIds"),
        F.sort_array(F.collect_set("normOrcid")).as("orcids"),
        F.sort_array(F.array_distinct(F.flatten(F.collect_list("ext")))).as("externalIds"),
        F.sort_array(F.array_distinct(F.flatten(F.collect_list("reasonCodes"))))
          .as("memberReasonCodes"),
        F.first("resolutionStatus").as("resolutionStatus"),
        F.count(F.lit(1)).as("mentionCount")
      )
    val orcidOwners = clusters
      .where(F.size($"orcids") === 1)
      .groupBy(F.element_at($"orcids", 1).as("orcid"))
      .agg(F.count(F.lit(1)).as("owners"))
    val idUdf = F.udf((kind: String, orcid: String, anchor: String) =>
      researcherIdOrNull(kind, orcid, anchor, s.identityPolicyVersion)
    )
    val researchers = clusters
      .withColumn("orcid", F.when(F.size($"orcids") === 1, F.element_at($"orcids", 1)))
      .joinFresh(orcidOwners, Seq("orcid"), "left")
      .joinFresh(nameCounts, Seq("clusterKey"))
      .joinFresh(mergeConfidence, Seq("clusterKey"), "left")
      .withColumn("orcidShared", $"owners".isNotNull && $"owners" > 1)
      .withColumn(
        "idKind",
        F.when($"orcid".isNotNull && !$"orcidShared", F.lit(OrcidKind))
          .otherwise(F.lit(IdentityKind))
      )
      .withColumn("researcherId", idUdf($"idKind", $"orcid", $"identityAnchor"))
      .withColumn(
        "reasonCodes",
        F.sort_array(
          F.array_distinct(
            F.concat(
              $"memberReasonCodes",
              F.when($"orcidShared", F.array(F.lit("ORCID_SHARED_ACROSS_RESEARCHERS")))
                .otherwise(F.array().cast("array<string>"))
            )
          )
        )
      )
      .withColumn(
        "confidence",
        F.when($"resolutionStatus" === Merged, $"mergeConfidence").otherwise(F.lit(1.0))
      )
      .withColumn("identityPolicyVersion", F.lit(s.identityPolicyVersion))
      .select(
        $"clusterKey",
        $"researcherId",
        $"idKind",
        F.when($"idKind" === OrcidKind, $"orcid").as("orcid"),
        $"identityAnchor",
        $"identityPolicyVersion",
        $"displayName",
        $"resolutionStatus",
        $"mentionCount",
        $"mentionIds",
        $"externalIds",
        $"confidence",
        $"reasonCodes"
      )
      .checkpoint()

    val mentionIdentity = withStatus
      .joinFresh(researchers.select("clusterKey", "researcherId"), Seq("clusterKey"))
      .select(
        (Seq(
          $"mentionId",
          $"workId",
          $"source",
          $"sourceRecordId",
          $"snapshot",
          $"rawName",
          $"researcherId",
          $"resolutionStatus",
          $"reasonCodes"
        ) ++ countCols.map(F.col)): _*
      )
      .checkpoint()

    val researcherCount = researchers.count()
    val missingIds = researchers.where($"researcherId".isNull).count()
    if (missingIds > 0)
      throw new IllegalStateException(s"$missingIds researcher(s) have no valid core researcher ID")
    val distinctIds = researchers.select("researcherId").distinct().count()
    if (distinctIds != researcherCount)
      throw new IllegalStateException(
        s"researcher ID collision: $researcherCount researchers, $distinctIds distinct IDs"
      )
    val stats: Map[String, Long] = Map(
      "mentions" -> m.count(),
      "decisionsRead" -> decisions.count(),
      "decisionsSupersededByAdjudication" -> superseded,
      "finalDecisionsWithKnownMentions" -> known.count(),
      "identityViolations" -> violations.count(),
      "acceptedLinks" -> accepted.count(),
      "connectedLabelIterations" -> cc.iterations.toLong,
      "candidateClustersMultiMention" -> candidateSize.where($"candidateSize" > 1).count(),
      "contradictedClusters" -> clustered.where($"contradicted").select("label").distinct().count(),
      "mentionsInContradictedClusters" -> clustered.where($"contradicted").count(),
      "clustersWithSameSourceWorkMentions" -> clustered
        .where($"contradicted" && $"sameWorkConflict")
        .select("label")
        .distinct()
        .count(),
      "researchers" -> researcherCount,
      "researchersMerged" -> researchers.where($"resolutionStatus" === Merged).count(),
      "researchersSingleton" -> researchers.where($"resolutionStatus" === Singleton).count(),
      "researchersWithOrcidId" -> researchers.where($"idKind" === OrcidKind).count(),
      "researchersOrcidShared" -> researchers
        .where(F.array_contains($"reasonCodes", "ORCID_SHARED_ACROSS_RESEARCHERS"))
        .count(),
      "largestResearcherMentionCount" -> Option(
        researchers.agg(F.max("mentionCount")).head().get(0)
      ).map(_.asInstanceOf[Long]).getOrElse(0L),
      "mentionsWithInvalidOrcid" -> m.where($"invalidOrcid").count()
    )
    Output(mentionIdentity, researchers, violations, stats)
  }
}
