package scholarchain.spark.jobs

import org.apache.spark.sql.{functions => F, Column, DataFrame, Dataset}
import scholarchain.core.SourceType
import scholarchain.spark.identity.IdentityResolution
import scholarchain.spark.io.{AuthorPaperRow, EntityRow, WorkRow}
import scholarchain.spark.{Producers, ProvenanceColumn, RunContext, Windows}
import scholarchain.spark.FreshJoins._

/** Integrity violations share one schema across jobs (table `integrity-violations`). */
object Integrity {
  val Columns: Seq[String] = Seq(
    Windows.Label,
    Windows.Start,
    Windows.End,
    "job",
    "code",
    "subjectId",
    "objectId",
    "workId",
    "year"
  )

  def rows(
      df: DataFrame,
      job: String,
      code: Column,
      subjectId: Column,
      objectId: Column,
      workId: Column,
      year: Column
  ): DataFrame =
    df.select(
      F.col(Windows.Label),
      F.col(Windows.Start),
      F.col(Windows.End),
      F.lit(job).as("job"),
      code.as("code"),
      subjectId.cast("string").as("subjectId"),
      objectId.cast("string").as("objectId"),
      workId.cast("string").as("workId"),
      year.cast("int").as("year")
    )
}

/**
 * Job 1: canonical Researcher, Work, AUTHORED, Venue, Topic, and Institution tables, per configured
 * window, plus the preserved (unmerged) author mentions.
 *
 * Inputs: the identity resolution (window-independent), J09 works (every source), J09 author-paper
 * (the Hadoop J07 authorship records), and the J09 venue, topic, and institution tables.
 *
 * Inclusion rule per table (window `[s, e]`, see [[Windows]]):
 *   - `works`: works whose year is in the window (all sources). `inAuthorshipScope` marks works
 *     that have Hadoop author-paper records (dblp in this pipeline); the other sources' works are
 *     nodes without AUTHORED edges, because no work-level link was ACCEPTED and attributing them
 *     would count the same paper twice. `provenance.policyVersion` is the upstream WorkRecord's
 *     provenance policy version (the Hadoop normalization policy; null only if upstream is null).
 *   - `authored`: one edge per author-paper record whose year is in the window and that passed
 *     every integrity check (mention mapped, researcher node exists, work node exists, years and
 *     work IDs agree).
 *   - `researchers`: researchers with at least one valid AUTHORED edge in the window.
 *   - `preserved-mentions`: mentions kept as their own researcher (SINGLETON) whose work is in the
 *     window, with reason codes.
 *   - `venues`: venues referenced by a work in the window.
 *   - `topics`, `institutions`: reference tables with no year; every row appears in every window
 *     (rule `ALL`), so they carry the window columns but are not year-scoped.
 *
 * Integrity: every violation is emitted to `integrity-violations` (job `j1-authored` or
 * `j1-work-venue`) and counted; nothing is dropped silently.
 *
 * Shuffles: author-paper joins to the mention identity (by mentionId), to researcher nodes (by
 * researcherId), and to works (by workId); distinct researcher and venue IDs per window; the window
 * assignment is a broadcast join. The work nodes, windowed candidates, and valid AUTHORED edges are
 * checkpointed (read more than once; the checkpoint also cuts the lineage).
 */
object CanonicalAuthorshipJob {

  final case class Output(
      tables: Map[String, DataFrame],
      authored: DataFrame,
      violations: DataFrame,
      researcherNodes: DataFrame,
      workNodes: DataFrame
  )

  def run(
      identity: IdentityResolution.Output,
      works: Dataset[WorkRow],
      authorPaper: Dataset[AuthorPaperRow],
      venues: Dataset[EntityRow],
      topics: Dataset[EntityRow],
      institutions: Dataset[EntityRow],
      windows: DataFrame,
      identityPolicyVersion: String,
      ctx: RunContext
  ): Output = {
    val spark = works.sparkSession
    import spark.implicits._

    val inScope =
      authorPaper.select($"workId").distinct().withColumn("inAuthorshipScope", F.lit(true))
    val workNodes = works
      .toDF()
      .joinFresh(inScope, Seq("workId"), "left")
      .withColumn("inAuthorshipScope", F.coalesce($"inAuthorshipScope", F.lit(false)))
      .checkpoint()

    val researcherNodes = identity.researchers

    // Authorship candidates with every integrity check.
    val candidates = authorPaper
      .toDF()
      .joinFresh(
        identity.mentionIdentity.select(
          $"mentionId",
          $"researcherId",
          $"resolutionStatus",
          $"workId".as("mentionWorkId")
        ),
        Seq("mentionId"),
        "left"
      )
      .joinFresh(
        researcherNodes.select(
          $"researcherId",
          $"confidence".as("matchConfidence"),
          F.lit(true).as("researcherExists")
        ),
        Seq("researcherId"),
        "left"
      )
      .joinFresh(
        workNodes.select($"workId", $"year".as("workYear"), F.lit(true).as("workExists")),
        Seq("workId"),
        "left"
      )
      .withColumn(
        "violationCodes",
        F.filter(
          F.array(
            F.when($"researcherId".isNull, F.lit("AUTHORED_MENTION_UNMAPPED")),
            F.when(
              $"researcherId".isNotNull && $"researcherExists".isNull,
              F.lit("AUTHORED_RESEARCHER_NODE_MISSING")
            ),
            F.when($"workExists".isNull, F.lit("AUTHORED_WORK_NODE_MISSING")),
            F.when(
              $"mentionWorkId".isNotNull && $"mentionWorkId" =!= $"workId",
              F.lit("AUTHORED_MENTION_WORK_MISMATCH")
            ),
            F.when(
              $"workExists".isNotNull && !($"year" <=> $"workYear"),
              F.lit("AUTHORED_YEAR_MISMATCH")
            )
          ),
          c => c.isNotNull
        )
      )
    val windowed =
      Windows.assign(candidates, windows, $"year").checkpoint()

    val violations = Integrity.rows(
      windowed
        .where(F.size($"violationCodes") > 0)
        .withColumn("code", F.explode($"violationCodes")),
      "j1-authored",
      $"code",
      $"mentionId",
      $"researcherId",
      $"workId",
      $"year"
    )

    val authored = windowed
      .where(F.size($"violationCodes") === 0)
      .select(
        (Windows.columns ++ Seq(
          $"researcherId",
          $"workId",
          $"mentionId",
          $"authorPosition",
          $"year",
          $"matchConfidence",
          $"resolutionStatus",
          ProvenanceColumn(
            $"source",
            $"sourceRecordId",
            $"snapshot",
            ctx.runId,
            Producers.Canonical,
            F.lit(identityPolicyVersion),
            ctx.derivedFrom
          )
        )): _*
      )
      .checkpoint()

    val researchersInWindow = authored.select(Windows.Label, "researcherId").distinct()
    val researchers = researchersInWindow
      .joinFreshBroadcast(windows, Seq(Windows.Label))
      .joinFresh(researcherNodes, Seq("researcherId"))
      .select(
        (Windows.columns ++ Seq(
          $"researcherId",
          $"idKind",
          $"orcid",
          $"identityAnchor",
          $"identityPolicyVersion",
          $"displayName",
          $"resolutionStatus",
          $"mentionCount",
          $"mentionIds",
          $"externalIds",
          $"confidence",
          $"reasonCodes",
          ProvenanceColumn(
            F.lit(SourceType.ScholarChain.wire),
            $"identityAnchor",
            F.lit(ctx.snapshot),
            ctx.runId,
            Producers.Identity,
            $"identityPolicyVersion",
            ctx.derivedFrom
          )
        )): _*
      )

    val workTable = Windows
      .assign(workNodes, windows, $"year")
      .select(
        (Windows.columns ++ Seq(
          $"workId",
          $"source",
          $"sourceRecordId",
          $"title",
          $"year",
          $"venueId",
          $"doi",
          $"authorSlotCount",
          $"inAuthorshipScope",
          // policyVersion: the upstream WorkRecord's provenance.policyVersion (job 1 copies the
          // work and its venue link unchanged, so the policy that made them is the upstream one).
          // It is the PUBLISHED_IN edge's policy version in the Neptune load manifest.
          ProvenanceColumn(
            $"source",
            $"sourceRecordId",
            $"snapshot",
            ctx.runId,
            Producers.Canonical,
            $"policyVersion",
            ctx.derivedFrom
          )
        )): _*
      )

    val preserved = Windows
      .assign(
        identity.mentionIdentity
          .where($"resolutionStatus" === IdentityResolution.Singleton)
          .joinFresh(workNodes.select($"workId", $"year"), Seq("workId"), "left"),
        windows,
        $"year"
      )
      .select(
        (Windows.columns ++ Seq(
          $"mentionId",
          $"workId",
          $"year",
          $"source",
          $"rawName",
          $"researcherId",
          $"resolutionStatus",
          $"reasonCodes",
          $"decisionsACCEPTED",
          $"decisionsREJECTED",
          $"decisionsUNRESOLVED",
          $"decisionsCONFLICT",
          ProvenanceColumn(
            $"source",
            $"sourceRecordId",
            $"snapshot",
            ctx.runId,
            Producers.Identity,
            F.lit(identityPolicyVersion),
            ctx.derivedFrom
          )
        )): _*
      )

    val venueRefs = Windows
      .assign(workNodes.where($"venueId".isNotNull), windows, $"year")
      .select(Windows.Label, "venueId", "workId", "year")
    val venueRows = venues.toDF().withColumnRenamed("entityId", "venueId")
    val venueViolations = Integrity.rows(
      venueRefs
        .joinFresh(venueRows.select("venueId"), Seq("venueId"), "left_anti")
        .joinFreshBroadcast(windows, Seq(Windows.Label)),
      "j1-work-venue",
      F.lit("WORK_VENUE_NODE_MISSING"),
      $"workId",
      $"venueId",
      $"workId",
      $"year"
    )
    val venueTable = venueRefs
      .select(Windows.Label, "venueId")
      .distinct()
      .joinFreshBroadcast(windows, Seq(Windows.Label))
      .joinFresh(venueRows, Seq("venueId"))
      .select((Windows.columns ++ entityColumns("venueId", "name", ctx)): _*)

    val topicTable = Windows
      .everyWindow(topics.toDF().withColumnRenamed("entityId", "topicId"), windows)
      .select((Windows.columns ++ entityColumns("topicId", "label", ctx, "name")): _*)
    val institutionTable = Windows
      .everyWindow(institutions.toDF().withColumnRenamed("entityId", "institutionId"), windows)
      .select(
        (Windows.columns ++ entityColumns("institutionId", "name", ctx) :+ $"countryCode"): _*
      )

    Output(
      tables = Map(
        "researchers" -> researchers,
        "works" -> workTable,
        "authored" -> authored,
        "preserved-mentions" -> preserved,
        "venues" -> venueTable,
        "topics" -> topicTable,
        "institutions" -> institutionTable
      ),
      authored = authored,
      violations = violations.unionByName(venueViolations),
      researcherNodes = researcherNodes,
      workNodes = workNodes
    )
  }

  private def entityColumns(
      idCol: String,
      nameAs: String,
      ctx: RunContext,
      nameCol: String = "name"
  ): Seq[Column] =
    Seq(
      F.col(idCol),
      F.col("sourceNamespace"),
      F.col("sourceKey"),
      F.col(nameCol).as(nameAs),
      ProvenanceColumn(
        F.col("sourceDataset"),
        F.col("sourceKey"),
        F.col("snapshot"),
        ctx.runId,
        Producers.Canonical,
        F.lit(null).cast("string"),
        ctx.derivedFrom
      )
    )
}
