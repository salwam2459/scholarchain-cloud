package scholarchain.spark.jobs

import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.{functions => F, Column, DataFrame}
import scholarchain.spark.{Producers, ProvenanceColumn, RunContext, SemanticSettings, Windows}
import scholarchain.core.SourceType
import scholarchain.spark.FreshJoins._

/**
 * Job 10: semantic-context preparation. Plain structured summary records for later embedding (table
 * `semantic-summaries`, partitioned by window). No prompt, no rendering template, no chunking
 * (those belong to the RAG stage), and no metric that the earlier jobs did not compute.
 *
 * A summary is a list of facts. Every fact is `name`, `value` (the value as a string, copied from a
 * written table), `untrustedText` (true for source text such as titles, display names, and venue
 * names: data, never instructions), and `evidence`, a non-empty list of pointers. A pointer names a
 * written table, the window, the row key (the table's key columns joined by `|`, see
 * [[SemanticSummaryJob.EvidenceKeys]]), a column, and the value of that column in that row. Two
 * invariants are checked after writing ([[SemanticSummaryJob.verify]]): every pointer resolves to
 * an existing row whose column has exactly that value, and every fact's value equals the value or
 * the key of its first pointer.
 *
 * Kinds (`summaryKind`, `subjectId`):
 *
 *   - `RESEARCHER_PROFILE` (researcher ID): every researcher of the window. Identity facts
 *     (`researchers`), job 3 breadth and team-size metrics, component, community, bridge measures,
 *     coreness, and the top `semantic.max-coauthors-per-profile` coauthors by joint publication
 *     count (ties by coauthor ID) with the edge that supports each.
 *   - `COMMUNITY` (community ID): communities of at least `semantic.min-community-size` members.
 *     Size, component, internal and cross-community edge counts, and the top
 *     `semantic.max-members-per-community` members by weighted degree (ties by ID).
 *   - `COLLABORATION_PATH` (path query ID): every benchmark query. Endpoints, status, distance,
 *     shortest-path count, and each hop with its edge, weight, and representative works.
 *   - `WORK` (work ID): every row of `works` (one summary per work per window). Title, year,
 *     source, DOI, venue, author slot count, venue name, and the resolved authors (by author
 *     position). Source text is the title and the venue name only; no abstract is carried. The
 *     count is bounded by the `works` table itself; `semantic.max-work-summaries` is recorded in
 *     the run manifest and report but no longer limits the selection (it bounded the earlier
 *     path-hop-only selection, and is kept so existing configurations stay valid).
 *   - `INSTITUTION` (institution ID): every row of `institutions` (a reference table repeated in
 *     every window, rule ALL, so one summary per institution per window). Facts, in this order:
 *     `name` (untrusted), `countryCode` (omitted when null), `sourceNamespace`, `sourceKey`, and
 *     `sourceDataset`, which cites the nested column `provenance.sourceDataset`. Institution level
 *     only: no topic, work, or researcher linkage exists in the inputs, so none is stated.
 *
 * Topic summaries are not produced: the inputs hold topics only as a reference table with no link
 * to works or researchers, so any topic statement would be invented.
 *
 * A pointer column is a top-level column or a dotted path into a struct column
 * (`provenance.sourceDataset`); verification resolves both.
 *
 * `summaryId` is `sha256:` + SHA-256 of `<summaryVersion>|<kind>|<window>|<subjectId>`.
 *
 * Shuffles: joins of the per-researcher tables by (window, researcherId); the coauthor ranking
 * window by (window, researcherId) and the aggregation collecting the coauthor facts; the member
 * ranking window by (window, communityId); the hop aggregation by (window, queryId); the venue join
 * and the author aggregation by (window, workId); institutions need no shuffle (one projection).
 * Verification: one explode of the pointers, one union of the referenced (table, column) values,
 * one join by (table, window, key, column), and one aggregation per pointer.
 */
object SemanticSummaryJob {

  val SummaryVersion = "spark-semantic-summary-v1"

  val ResearcherProfile = "RESEARCHER_PROFILE"
  val Community = "COMMUNITY"
  val CollaborationPath = "COLLABORATION_PATH"
  val WorkKind = "WORK"
  val InstitutionKind = "INSTITUTION"

  /** Key columns of every table a pointer may cite (the pointer key joins them with `|`). */
  val EvidenceKeys: Map[String, Seq[String]] = Map(
    "researchers" -> Seq("researcherId"),
    "researcher-collaboration-stats" -> Seq("researcherId"),
    "researcher-components" -> Seq("researcherId"),
    "researcher-communities" -> Seq("researcherId"),
    "researcher-bridge-metrics" -> Seq("researcherId"),
    "researcher-coreness" -> Seq("researcherId"),
    "coauthor-edges" -> Seq("edgeId"),
    "communities" -> Seq("communityId"),
    "works" -> Seq("workId"),
    "venues" -> Seq("venueId"),
    "institutions" -> Seq("institutionId"),
    "authored" -> Seq("researcherId", "workId", "mentionId"),
    "path-queries" -> Seq("queryId"),
    "path-evidence" -> Seq("hopId")
  )

  private val W = Windows.Label

  /** The column an institution's `sourceDataset` fact cites (a path into the provenance struct). */
  val InstitutionSourceDatasetColumn = "provenance.sourceDataset"

  /** True when `column` (top-level or a dotted struct path) resolves against `df`. */
  private def resolves(df: DataFrame, column: String): Boolean =
    scala.util.Try(df.select(F.col(column))).isSuccess

  private def keyOf(table: String): Column =
    F.concat_ws("|", EvidenceKeys(table).map(F.col): _*)

  private def pointer(table: String, key: Column, column: Column, value: Column): Column =
    F.struct(
      F.lit(table).as("table"),
      F.col(W).as("window"),
      key.as("key"),
      column.as("column"),
      value.cast("string").as("value")
    )

  private def fact(name: Column, value: Column, untrusted: Boolean, evidence: Column*): Column =
    F.when(
      value.isNotNull,
      F.struct(
        name.as("name"),
        value.cast("string").as("value"),
        F.lit(untrusted).as("untrustedText"),
        F.array(evidence: _*).as("evidence")
      )
    )

  /** A fact copied from column `column` of `table`, read through the alias `alias`. */
  private def copied(
      table: String,
      key: Column,
      column: String,
      alias: String,
      untrusted: Boolean = false
  ): Column =
    fact(
      F.lit(column),
      F.col(alias),
      untrusted,
      pointer(table, key, F.lit(column), F.col(alias))
    )

  private def facts(cs: Seq[Column]): Column = F.filter(F.array(cs: _*), x => x.isNotNull)

  private def withExtra(base: Column, extra: Column): Column =
    F.when(extra.isNull, base).otherwise(F.concat(base, F.filter(extra, x => x.isNotNull)))

  /** `xs` (structs with a leading `rank` and fields `f1`, `f2`, ...) sorted, flattened to facts. */
  private def ranked(xs: Column, fields: Seq[String]): Column =
    F.flatten(F.transform(F.sort_array(xs), x => F.array(fields.map(x.getField): _*)))

  private def summaryRows(
      df: DataFrame,
      kind: String,
      subject: Column,
      ctx: RunContext
  ): DataFrame =
    df.select(
      (Windows.columns ++ Seq(
        F.concat(
          F.lit("sha256:"),
          F.sha2(F.concat_ws("|", F.lit(SummaryVersion), F.lit(kind), F.col(W), subject), 256)
        ).as("summaryId"),
        F.lit(kind).as("summaryKind"),
        subject.as("subjectId"),
        F.lit(SummaryVersion).as("summaryVersion"),
        F.col("facts"),
        F.size(F.col("facts")).as("factCount"),
        F.size(F.filter(F.col("facts"), x => x.getField("untrustedText"))).as("untrustedFactCount"),
        ProvenanceColumn(
          F.lit(SourceType.ScholarChain.wire),
          subject,
          F.lit(ctx.snapshot),
          ctx.runId,
          Producers.Semantic,
          F.lit(SummaryVersion),
          ctx.derivedFrom
        )
      )): _*
    )

  private def prefixed(df: DataFrame, p: String, keys: Seq[String], cols: Seq[String]): DataFrame =
    df.select((F.col(W) +: keys.map(F.col)) ++ cols.map(c => F.col(c).as(s"${p}__$c")): _*)

  def run(
      written: Map[String, DataFrame],
      settings: SemanticSettings,
      ctx: RunContext
  ): DataFrame = {
    val spark = written("researchers").sparkSession
    import spark.implicits._
    val rid = Seq(W, "researcherId")
    val ridKey = F.col("researcherId")

    // Researcher profiles.
    val identityCols = Seq("displayName", "resolutionStatus", "mentionCount")
    val statsCols = Seq(
      "publicationCount",
      "distinctCoauthorCount",
      "totalCoauthorOccurrences",
      "averageCoauthorsPerPaper",
      "maximumCoauthorsOnOnePaper",
      "weightedDegree",
      "maximumCoauthorsWorkIds"
    )
    val parts = Seq(
      ("researcher-collaboration-stats", "s", statsCols),
      ("researcher-components", "c", Seq("componentId", "componentSize")),
      ("researcher-communities", "m", Seq("communityId", "communitySize")),
      (
        "researcher-bridge-metrics",
        "b",
        Seq("crossCommunityDegree", "participationCoefficient", "distinctCommunitiesConnected")
      ),
      ("researcher-coreness", "k", Seq("coreness"))
    )
    val base = parts.foldLeft(
      written("researchers").select(
        (Windows.columns ++ (F.col("researcherId") +: identityCols
          .map(c => F.col(c).as(s"r__$c")))): _*
      )
    ) { case (acc, (table, p, cols)) =>
      acc.joinFresh(prefixed(written(table), p, Seq("researcherId"), cols), rid, "left")
    }
    val baseFacts = facts(
      identityCols.map(c => copied("researchers", ridKey, c, s"r__$c", c == "displayName")) ++
        parts.flatMap { case (table, p, cols) =>
          cols.map(c => copied(table, ridKey, c, s"${p}__$c"))
        }
    )
    val edges = written("coauthor-edges")
    val directed = edges
      .select(
        F.col(W),
        $"researcherA".as("researcherId"),
        $"researcherB".as("coauthorId"),
        F.lit("researcherB").as("coauthorColumn"),
        $"edgeId",
        $"jointPublicationCount"
      )
      .union(
        edges.select(
          F.col(W),
          $"researcherB".as("researcherId"),
          $"researcherA".as("coauthorId"),
          F.lit("researcherA").as("coauthorColumn"),
          $"edgeId",
          $"jointPublicationCount"
        )
      )
    val edgeKey = F.col("edgeId")
    val coauthorFacts = directed
      .withColumn(
        "rank",
        F.row_number()
          .over(
            Window
              .partitionBy(W, "researcherId")
              .orderBy($"jointPublicationCount".desc, $"coauthorId")
          )
      )
      .where($"rank" <= settings.maxCoauthorsPerProfile)
      .groupBy(W, "researcherId")
      .agg(
        F.collect_list(
          F.struct(
            $"rank",
            fact(
              F.concat(F.lit("coauthor["), $"rank".cast("string"), F.lit("].researcherId")),
              $"coauthorId",
              false,
              pointer("coauthor-edges", edgeKey, $"coauthorColumn", $"coauthorId")
            ).as("f1"),
            fact(
              F.concat(
                F.lit("coauthor["),
                $"rank".cast("string"),
                F.lit("].jointPublicationCount")
              ),
              $"jointPublicationCount",
              false,
              pointer(
                "coauthor-edges",
                edgeKey,
                F.lit("jointPublicationCount"),
                $"jointPublicationCount"
              )
            ).as("f2")
          )
        ).as("cs")
      )
      .select(F.col(W), $"researcherId", ranked($"cs", Seq("f1", "f2")).as("coauthorFacts"))
    val profiles = summaryRows(
      base
        .joinFresh(coauthorFacts, rid, "left")
        .withColumn("facts", withExtra(baseFacts, $"coauthorFacts")),
      ResearcherProfile,
      $"researcherId",
      ctx
    )

    // Communities.
    val communityKey = F.col("communityId")
    val communityCols = Seq(
      "communitySize",
      "componentId",
      "representativeResearcherId",
      "internalEdgeCount",
      "crossCommunityEdgeCount"
    )
    val communities = written("communities")
      .where($"communitySize" >= settings.minCommunitySize)
      .select(
        (Windows.columns ++ (F.col("communityId") +: communityCols
          .map(c => F.col(c).as(s"q__$c")))): _*
      )
    val memberFacts = written("researcher-communities")
      .select(W, "researcherId", "communityId")
      .joinFresh(
        written("researcher-collaboration-stats").select(W, "researcherId", "weightedDegree"),
        rid,
        "left"
      )
      .withColumn(
        "rank",
        F.row_number()
          .over(
            Window
              .partitionBy(W, "communityId")
              .orderBy($"weightedDegree".desc_nulls_last, $"researcherId")
          )
      )
      .where($"rank" <= settings.maxMembersPerCommunity)
      .groupBy(W, "communityId")
      .agg(
        F.collect_list(
          F.struct(
            $"rank",
            fact(
              F.concat(F.lit("member["), $"rank".cast("string"), F.lit("].researcherId")),
              $"researcherId",
              false,
              pointer("researcher-communities", ridKey, F.lit("communityId"), $"communityId")
            ).as("f1"),
            fact(
              F.concat(F.lit("member["), $"rank".cast("string"), F.lit("].weightedDegree")),
              $"weightedDegree",
              false,
              pointer(
                "researcher-collaboration-stats",
                ridKey,
                F.lit("weightedDegree"),
                $"weightedDegree"
              )
            ).as("f2")
          )
        ).as("ms")
      )
      .select(F.col(W), $"communityId", ranked($"ms", Seq("f1", "f2")).as("memberFacts"))
    val communitySummaries = summaryRows(
      communities
        .joinFresh(memberFacts, Seq(W, "communityId"), "left")
        .withColumn(
          "facts",
          withExtra(
            facts(communityCols.map(c => copied("communities", communityKey, c, s"q__$c"))),
            F.filter($"memberFacts", x => x.isNotNull)
          )
        ),
      Community,
      $"communityId",
      ctx
    )

    // Collaboration paths.
    val queryKey = F.col("queryId")
    val queryCols = Seq(
      "benchmarkId",
      "sourceResearcherId",
      "targetResearcherId",
      "status",
      "distance",
      "shortestPathCount",
      "maxDepth"
    )
    val hopKey = F.col("hopId")
    val hopCols = Seq(
      "fromResearcherId",
      "toResearcherId",
      "edgeId",
      "jointPublicationCount",
      "representativeWorkIds"
    )
    val hops = written("path-evidence")
    val hopFacts = hops
      .groupBy(W, "queryId")
      .agg(
        F.collect_list(
          F.struct(
            ($"hopIndex" +: hopCols.map { c =>
              fact(
                F.concat(F.lit("hop["), $"hopIndex".cast("string"), F.lit(s"].$c")),
                F.col(c),
                false,
                pointer("path-evidence", hopKey, F.lit(c), F.col(c))
              ).as(c)
            }): _*
          )
        ).as("hs")
      )
      .select(F.col(W), $"queryId", ranked($"hs", hopCols).as("hopFacts"))
    val pathSummaries = summaryRows(
      written("path-queries")
        .select(
          (Windows.columns ++ (F.col("queryId") +: queryCols.map(c => F.col(c).as(s"p__$c")))): _*
        )
        .joinFresh(hopFacts, Seq(W, "queryId"), "left")
        .withColumn(
          "facts",
          withExtra(
            facts(queryCols.map(c => copied("path-queries", queryKey, c, s"p__$c"))),
            F.filter($"hopFacts", x => x.isNotNull)
          )
        ),
      CollaborationPath,
      $"queryId",
      ctx
    )

    // Every work.
    val workKey = F.col("workId")
    val workCols = Seq("title", "year", "source", "doi", "venueId", "authorSlotCount")
    val works = written("works")
      .select(
        (Windows.columns ++ (F.col("workId") +: workCols.map(c => F.col(c).as(s"w__$c")))): _*
      )
      .joinFresh(
        written("venues").select(F.col(W), $"venueId".as("w__venueId"), $"name".as("v__name")),
        Seq(W, "w__venueId"),
        "left"
      )
    val authorFacts = written("authored")
      .groupBy(W, "workId")
      .agg(
        F.collect_list(
          F.struct(
            $"authorPosition",
            $"researcherId",
            fact(
              F.concat(F.lit("author["), $"authorPosition".cast("string"), F.lit("].researcherId")),
              $"researcherId",
              false,
              pointer("authored", keyOf("authored"), F.lit("researcherId"), $"researcherId")
            ).as("f1")
          )
        ).as("as")
      )
      .select(F.col(W), $"workId", ranked($"as", Seq("f1")).as("authorFacts"))
    val workSummaries = summaryRows(
      works
        .joinFresh(authorFacts, Seq(W, "workId"), "left")
        .withColumn(
          "facts",
          withExtra(
            facts(
              workCols.map(c => copied("works", workKey, c, s"w__$c", c == "title")) :+
                fact(
                  F.lit("venueName"),
                  $"v__name",
                  true,
                  pointer("venues", $"w__venueId", F.lit("name"), $"v__name")
                )
            ),
            $"authorFacts"
          )
        ),
      WorkKind,
      $"workId",
      ctx
    )

    // Every institution (institution level only).
    val institutionKey = F.col("institutionId")
    val institutionCols = Seq("name", "countryCode", "sourceNamespace", "sourceKey")
    val institutionSummaries = summaryRows(
      written("institutions")
        .select(
          (Windows.columns ++ (F.col("institutionId") +: institutionCols.map(c =>
            F.col(c).as(s"i__$c")
          )) :+ F.col(InstitutionSourceDatasetColumn).as("i__sourceDataset")): _*
        )
        .withColumn(
          "facts",
          facts(
            institutionCols
              .map(c => copied("institutions", institutionKey, c, s"i__$c", c == "name")) :+
              fact(
                F.lit("sourceDataset"),
                $"i__sourceDataset",
                false,
                pointer(
                  "institutions",
                  institutionKey,
                  F.lit(InstitutionSourceDatasetColumn),
                  $"i__sourceDataset"
                )
              )
          )
        ),
      InstitutionKind,
      $"institutionId",
      ctx
    )

    profiles
      .unionByName(communitySummaries)
      .unionByName(pathSummaries)
      .unionByName(workSummaries)
      .unionByName(institutionSummaries)
      .checkpoint()
  }

  /** Verification counts of the written summaries against the written tables. */
  final case class Verification(
      summaries: Long,
      facts: Long,
      pointers: Long,
      unresolvedPointers: Long,
      factValueMismatches: Long,
      factsWithoutEvidence: Long,
      unresolvedByTable: Map[String, Long]
  )

  /**
   * Checks both invariants: every pointer resolves to a row of the named table (same window and
   * key) whose column, as a string, equals the pointer value; and every fact's value equals the
   * value or the key of its first pointer. Only counts reach the driver (plus the small distinct
   * set of cited (table, column) pairs).
   */
  def verify(summaries: DataFrame, tables: Map[String, DataFrame]): Verification = {
    val spark = summaries.sparkSession
    import spark.implicits._
    // Flat columns only and no cache: the exploded facts are recomputed per aggregation, which
    // keeps the nested fact arrays out of the in-memory columnar cache.
    val factRows = summaries
      .select($"summaryId", F.posexplode($"facts").as(Seq("factIndex", "fact")))
    val first = $"fact.evidence".getItem(0)
    val factCounts = factRows
      .select(
        F.size($"fact.evidence").as("pointers"),
        ($"fact.value" === first.getField("value") || $"fact.value" === first.getField("key"))
          .as("matchesFirst")
      )
      .agg(
        F.count(F.lit(1)).as("facts"),
        F.sum(F.when($"pointers" === 0, 1L).otherwise(0L)).as("withoutEvidence"),
        F.sum(
          F.when($"pointers" > 0 && !F.coalesce($"matchesFirst", F.lit(false)), 1L).otherwise(0L)
        ).as("mismatches")
      )
      .head()
    def nonNull(r: org.apache.spark.sql.Row, i: Int): Long = if (r.isNullAt(i)) 0L else r.getLong(i)
    val pointers = factRows
      .select(
        $"summaryId",
        $"factIndex",
        F.posexplode($"fact.evidence").as(Seq("pointerIndex", "p"))
      )
      .select(
        $"summaryId",
        $"factIndex",
        $"pointerIndex",
        $"p.table".as("table"),
        $"p.window".as("window"),
        $"p.key".as("key"),
        $"p.column".as("column"),
        $"p.value".as("value")
      )
    val cited = pointers
      .select("table", "column")
      .distinct()
      .collect()
      .map(r => r.getString(0) -> r.getString(1))
      .toVector
      .sorted
    val known = cited.filter { case (t, c) =>
      EvidenceKeys.contains(t) && tables.get(t).exists(resolves(_, c))
    }
    val actual = known
      .map { case (t, c) =>
        tables(t).select(
          F.lit(t).as("table"),
          F.col(W).as("window"),
          keyOf(t).as("key"),
          F.lit(c).as("column"),
          F.col(c).cast("string").as("actual")
        )
      }
      .reduceOption(_ unionByName _)
    val resolved = actual match {
      case None => pointers.select($"table", F.lit(false).as("ok"))
      case Some(a) =>
        pointers
          .joinFresh(a, Seq("table", "window", "key", "column"), "left")
          .groupBy("summaryId", "factIndex", "pointerIndex", "table")
          .agg(F.max(F.coalesce($"actual" <=> $"value", F.lit(false))).as("ok"))
    }
    val byTable = resolved
      .groupBy("table")
      .agg(F.count(F.lit(1)).as("n"), F.sum(F.when($"ok", 0L).otherwise(1L)).as("bad"))
      .collect()
      .map(r => (r.getString(0), r.getLong(1), r.getLong(2)))
    Verification(
      summaries = summaries.count(),
      facts = nonNull(factCounts, 0),
      pointers = byTable.map(_._2).sum,
      unresolvedPointers = byTable.map(_._3).sum,
      factValueMismatches = nonNull(factCounts, 2),
      factsWithoutEvidence = nonNull(factCounts, 1),
      unresolvedByTable = byTable.collect { case (t, _, bad) if bad > 0 => t -> bad }.toMap
    )
  }
}
