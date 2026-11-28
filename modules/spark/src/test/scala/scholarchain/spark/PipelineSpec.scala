package scholarchain.spark

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.ConcurrentLinkedQueue

import scala.collection.JavaConverters._

import org.apache.spark.ListenerBusDrain
import org.apache.spark.sql.catalyst.expressions.{Alias, Attribute}
import org.apache.spark.sql.catalyst.plans.logical.{Join, LogicalPlan, Project, ResolvedHint}
import org.apache.spark.sql.execution.QueryExecution
import org.apache.spark.sql.util.QueryExecutionListener
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core._
import scholarchain.spark.jobs.{CollaborationPipeline, PipelineArgs}

/**
 * Jobs 1 to 11 end to end through [[CollaborationPipeline.run]] on JSON-lines inputs written with
 * the core contracts (the same layout as the Hadoop J09 export and the ER decisions run). Needs the
 * Spark runtime.
 */
class PipelineSpec extends AnyFunSuite with BeforeAndAfterAll {

  private lazy val root: Path = Files.createTempDirectory(SparkTestSupport.workDir, "pipeline")

  override def afterAll(): Unit =
    if (!SparkTestSupport.isWindows) {
      SparkTestSupport.releaseCaches()
      SparkTestSupport.deleteRecursively(root)
    }

  private val snapshot = "test-snapshot"
  private val hadoopRun = SparkTestSupport.runId('3')
  private val erRun = SparkTestSupport.runId('4')
  private val policy = "test-er-policy"

  private def prov(ds: SourceType, id: String, producer: String, run: String = hadoopRun) =
    Provenance(
      SchemaVersions.Provenance.current,
      ds,
      id,
      snapshot,
      run,
      producer,
      Some("p"),
      Vector.empty
    )

  private def get[A](e: Either[String, A]): A =
    e.fold(r => throw new IllegalArgumentException(r), x => x)

  private val venueId = get(EntityKeyId.of(IdNamespace.Venue, "dblp-venue", "conf/t"))

  /** (dblp key, year, author names). */
  private val workSpecs = Seq(
    ("conf/t/A01", 2001, Seq("Ann Lee", "Bo Chen")),
    ("conf/t/B03", 2003, Seq("Ann Lee", "Cy Diaz")),
    ("journals/t/C04", 2004, Seq("Bo Chen"))
  )

  private def mentionId(key: String, pos: Int) = get(MentionId.of(SourceType.Dblp, key, pos))
  private def workId(key: String) = get(WorkId.of(WorkIdNamespace.DblpKey, key))

  // Researcher IDs as job 1 derives them (anchor: the smallest mention ID of the identity).
  private val identityPolicy = s"$policy+${SparkJobSettings.IdentityClusterVersion}"
  private def researcher(anchor: String) = get(ResearcherId.identity(identityPolicy, anchor))
  private lazy val ann = researcher(Seq(mentionId("conf/t/A01", 1), mentionId("conf/t/B03", 1)).min)
  private lazy val boA = researcher(mentionId("conf/t/A01", 2))
  private lazy val boC = researcher(mentionId("journals/t/C04", 1))
  private lazy val cy = researcher(mentionId("conf/t/B03", 2))

  /** Ann to Cy (direct), Bo (A01) to Cy (through Ann), Bo (C04, unmerged) to Ann (unreachable). */
  private lazy val benchmarkLines: Seq[String] =
    Seq(("b-ann-cy", ann, cy), ("b-bo-cy", boA, cy), ("b-boc-ann", boC, ann)).map {
      case (id, s, t) =>
        ujson.write(
          ujson.Obj("benchmarkId" -> id, "sourceResearcherId" -> s, "targetResearcherId" -> t)
        )
    }

  private def works: Seq[WorkRecord] = workSpecs.map { case (key, year, names) =>
    val p = prov(SourceType.Dblp, key, "hadoop.j01-dblp-extract")
    val authors = names.zipWithIndex.map { case (n, i) =>
      AuthorMention(
        SchemaVersions.AuthorMention.current,
        mentionId(key, i + 1),
        workId(key),
        SourceType.Dblp,
        key,
        i + 1,
        n,
        n.toLowerCase,
        None,
        None,
        p
      )
    }
    WorkRecord(
      SchemaVersions.WorkRecord.current,
      workId(key),
      WorkIdNamespace.DblpKey,
      key,
      SourceType.Dblp,
      key,
      s"Title $key",
      s"title $key",
      Some(year),
      Some(venueId),
      None,
      None,
      authors.toVector,
      None,
      p
    )
  }

  /**
   * A decision as the ER run writes it. Policy-stage decisions may be `match-decision-v1` (their ID
   * formula is unchanged in v2); an adjudicated decision is v2 and carries the adjudicated-stage ID
   * (core MatchDecisionId.adjudicated), so it never shares its base decision's ID.
   */
  private def decision(
      s: String,
      t: String,
      outcome: MatchOutcome,
      adjudicated: Boolean,
      schemaVersion: String = SchemaVersions.MatchDecision.current
  ) =
    MatchDecision(
      schemaVersion,
      get(
        if (adjudicated)
          MatchDecisionId.adjudicated(s, t, policy, erRun, "fake-model", "fake-prompt")
        else MatchDecisionId.of(s, t, policy, erRun)
      ),
      s,
      t,
      Map("er.score" -> 0.9),
      Vector("probabilistic.score"),
      outcome,
      0.9,
      Vector("TEST"),
      policy,
      if (adjudicated) Some("fake-model") else None,
      if (adjudicated) Some("fake-prompt") else None,
      "2026-01-01T00:00:00Z",
      erRun,
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        s"$s|$t",
        snapshot,
        erRun,
        "entity-resolution.decide",
        Some(policy),
        Vector(s, t)
      )
    )

  private lazy val institutionId = get(EntityKeyId.of(IdNamespace.Institution, "ror", "r1"))

  private def affiliation(key: String, pos: Int, ids: Vector[String], raw: Vector[String]) =
    AuthorAffiliation(
      SchemaVersions.AuthorAffiliation.current,
      mentionId(key, pos),
      workId(key),
      SourceType.Dblp,
      key,
      pos,
      ids,
      raw,
      prov(SourceType.Dblp, key, "hadoop.j09-graph-candidate-export").copy(
        derivedFrom = Vector(workId(key))
      )
    )

  private def write(dir: Path, lines: Seq[String]): Unit = {
    Files.createDirectories(dir)
    Files.write(
      dir.resolve("part-00000.jsonl"),
      (if (lines.isEmpty) "" else lines.mkString("\n") + "\n").getBytes(StandardCharsets.UTF_8)
    )
  }

  private def writeErSummary(er: Path): Unit = {
    Files.createDirectories(er.resolve("_reports"))
    Files.write(
      er.resolve("_reports/summary.json"),
      s"""{"runId": "$erRun", "policyVersion": "$policy"}""".getBytes(StandardCharsets.UTF_8)
    )
  }

  /** An ER run that wrote zero decisions: an empty part file and a valid summary. */
  private lazy val zeroDecisionEr: Path = {
    inputs
    val er = root.resolve("er-zero")
    write(er.resolve("decisions/kind=mention/outcome=ACCEPTED"), Seq.empty)
    writeErSummary(er)
    er
  }

  /** A Hadoop export whose every table is an empty part file, with a valid manifest. */
  private lazy val emptyExport: Path = {
    inputs
    val ex = root.resolve("j09-empty")
    Seq(
      "works/source=dblp",
      "author-mentions/source=dblp",
      "author-paper/year=all",
      "pair-candidates/year=all",
      "venues/namespace=dblp-venue",
      "topics/namespace=openalex-topic",
      "institutions/namespace=ror",
      "author-affiliations/source=dblp"
    ).foreach(t => write(ex.resolve(s"export/$t"), Seq.empty))
    Files.createDirectories(ex.resolve("_reports"))
    val manifest = ujson.read(
      new String(
        Files.readAllBytes(inputs._1.resolve("_reports/export-manifest.json")),
        StandardCharsets.UTF_8
      )
    )
    manifest("tables")(0)("records") = 0
    Files.write(
      ex.resolve("_reports/export-manifest.json"),
      ujson.write(manifest).getBytes(StandardCharsets.UTF_8)
    )
    ex
  }

  private lazy val inputs: (Path, Path, Path) = {
    val export = root.resolve("j09")
    val er = root.resolve("er")
    val ws = works
    val mentions = ws.flatMap(_.authors)
    write(export.resolve("export/works/source=dblp"), ws.map(w => Wire.encode(w)) :+ "{not json")
    write(export.resolve("export/author-mentions/source=dblp"), mentions.map(m => Wire.encode(m)))
    write(
      export.resolve("export/author-paper/year=all"),
      ws.flatMap(w =>
        w.authors.map(a =>
          Wire.encode(
            AuthorPaperRecord(
              SchemaVersions.AuthorPaperRecord.current,
              a.mentionId,
              w.workId,
              SourceType.Dblp,
              w.sourceRecordId,
              a.position,
              w.year,
              prov(SourceType.Dblp, w.sourceRecordId, "hadoop.j07-publication-team")
            )
          )
        )
      )
    )
    write(
      export.resolve("export/pair-candidates/year=all"),
      ws.filter(_.authors.size == 2).map { w =>
        val Seq(a, b) = w.authors
        Wire.encode(
          get(
            MentionPairCandidate.canonical(
              (a.mentionId, 1),
              (b.mentionId, 2),
              w.workId,
              SourceType.Dblp,
              w.sourceRecordId,
              w.year,
              2,
              prov(SourceType.Dblp, w.sourceRecordId, "hadoop.j08-coauthor-pair-expansion")
            )
          )
        )
      }
    )
    write(
      export.resolve("export/venues/namespace=dblp-venue"),
      Seq(
        Wire.encode(
          Venue(
            SchemaVersions.Venue.current,
            venueId,
            "dblp-venue",
            "conf/t",
            "Test Conference",
            prov(SourceType.Dblp, "conf/t", "hadoop.j01-dblp-extract")
          )
        )
      )
    )
    write(
      export.resolve("export/topics/namespace=openalex-topic"),
      Seq(
        Wire.encode(
          Topic(
            SchemaVersions.Topic.current,
            get(EntityKeyId.of(IdNamespace.Topic, "openalex-topic", "T1")),
            "openalex-topic",
            "T1",
            "Topic One",
            prov(SourceType.OpenAlex, "T1", "hadoop.j02-source-normalize")
          )
        )
      )
    )
    write(
      export.resolve("export/institutions/namespace=ror"),
      Seq(
        Wire.encode(
          Institution(
            SchemaVersions.Institution.current,
            get(EntityKeyId.of(IdNamespace.Institution, "ror", "r1")),
            "ror",
            "r1",
            "Test University",
            Some("US"),
            prov(SourceType.OpenAlex, "r1", "hadoop.j02-source-normalize")
          )
        )
      )
    )
    // Affiliations of Ann's two mentions (one with an institution ID, one raw-only) and one
    // invalid record (no institution and no raw string) for Cy, which core rejects. The fixture's
    // works are all dblp, so the records name dblp mentions; the contract accepts any source but
    // SCHOLARCHAIN.
    write(
      export.resolve("export/author-affiliations/source=dblp"),
      Seq(
        affiliation("conf/t/A01", 1, Vector(institutionId), Vector.empty),
        affiliation("conf/t/B03", 1, Vector.empty, Vector("Test Lab, Dept. of Testing")),
        affiliation("conf/t/B03", 2, Vector.empty, Vector.empty)
      ).map(a => Wire.encode(a))
    )
    Files.createDirectories(export.resolve("_reports"))
    Files.write(
      export.resolve("_reports/export-manifest.json"),
      ujson
        .write(
          ujson.Obj(
            "snapshot" -> snapshot,
            "runId" -> hadoopRun,
            "tables" -> ujson.Arr(
              ujson.Obj(
                "table" -> "author-affiliations",
                "path" -> "export/author-affiliations",
                "schemaVersion" -> SchemaVersions.AuthorAffiliation.current,
                "contract" -> "core",
                "partitionColumn" -> "source",
                "records" -> 3,
                "derivedFrom" -> "source-extras"
              )
            )
          )
        )
        .getBytes(StandardCharsets.UTF_8)
    )
    val annA = mentionId("conf/t/A01", 1)
    val annB = mentionId("conf/t/B03", 1)
    val boA = mentionId("conf/t/A01", 2)
    val boC = mentionId("journals/t/C04", 1)
    write(
      er.resolve("decisions/kind=mention/outcome=ACCEPTED"),
      Seq(
        Wire.encode(
          decision(annA, annB, MatchOutcome.Accepted, false, SchemaVersions.MatchDecisionV1)
        )
      )
    )
    write(
      er.resolve("decisions/kind=mention/outcome=UNRESOLVED"),
      Seq(Wire.encode(decision(boA, boC, MatchOutcome.Unresolved, false)))
    )
    write(
      er.resolve("adjudicated-decisions/kind=mention/outcome=UNRESOLVED"),
      Seq(Wire.encode(decision(boA, boC, MatchOutcome.Unresolved, true)))
    )
    writeErSummary(er)
    val bench = root.resolve("benchmarks.jsonl")
    Files.write(bench, benchmarkLines.mkString("\n").getBytes(StandardCharsets.UTF_8))
    (export, er, bench)
  }

  private def args(nonce: Char): PipelineArgs =
    PipelineArgs(
      SparkTestSupport.resource("/config/spark-test-v1.conf").toString,
      inputs._1.toString,
      inputs._2.toString,
      root.resolve("out").toString,
      root.resolve("checkpoints").toString,
      inputs._3.toString,
      nonce.toString * 32,
      "test-code",
      snapshot,
      None
    )

  private lazy val settings: SparkJobSettings =
    SparkJobSettings
      .load(SparkTestSupport.resource("/config/spark-test-v1.conf").toString, Map.empty)
      .fold(e => throw new IllegalStateException(e.mkString("; ")), x => x)

  private lazy val firstRun: String =
    CollaborationPipeline.run(SparkTestSupport.spark, args('a'), settings, "2026-11-08T00:00:00Z")

  private def summary(out: String): ujson.Value =
    ujson.read(
      new String(
        Files.readAllBytes(java.nio.file.Paths.get(out, "_reports", "summary.json")),
        StandardCharsets.UTF_8
      )
    )

  test("writes every table partitioned by window under the run's snapshot and run ID") {
    SparkTestSupport.requireSparkRuntime(this)
    val out = firstRun
    assert(out.contains(s"/spark-collaboration/snapshot=$snapshot/run_id=run-v1-"))
    CollaborationPipeline.TableKeys
      .map(_._1)
      .filterNot(
        Set(
          "dropped-self-pairs",
          "integrity-violations",
          "cross-community-edges",
          "researcher-temporal-changes"
        )
      )
      .foreach { t =>
        assert(Files.isDirectory(java.nio.file.Paths.get(out, t, "window=2001-2004")), t)
      }
    // The temporal table is partitioned by the later window of its one comparison.
    assert(
      Files.isDirectory(
        java.nio.file.Paths.get(out, "researcher-temporal-changes", "window=2003-2004")
      )
    )
    assert(
      Files.isDirectory(java.nio.file.Paths.get(out, "semantic-summaries", "window=2001-2004"))
    )
    val spark = SparkTestSupport.spark
    val edges = spark.read.parquet(s"$out/coauthor-edges")
    assert(edges.where("window = '2001-2004'").count() == 2)
    assert(edges.where("window = '2001-2002'").count() == 1)
    assert(edges.where("window = '2003-2004'").count() == 1)
    val researchers = spark.read.parquet(s"$out/researchers").where("window = '2001-2004'")
    assert(researchers.count() == 4) // Ann (merged), Bo on A01, Bo on C04 (UNRESOLVED), Cy
    assert(researchers.where("resolutionStatus = 'MERGED'").count() == 1)
  }

  test("the summary reports rejects, identity, contract checks, and zero dangling edges") {
    SparkTestSupport.requireSparkRuntime(this)
    val s = summary(firstRun)
    assert(s("inputs")("rejectsTotal").num == 2)
    assert(s("inputs")("tables")("works")("rejects").num == 1)
    assert(s("inputs")("tables")("author-affiliations")("rejects").num == 1)
    assert(s("inputs")("tables")("author-affiliations")("rows").num == 2)
    assert(s("upstream")("hadoopRunId").str == hadoopRun)
    assert(s("upstream")("erRunId").str == erRun)
    assert(s("identity")("researchers").num == 4)
    assert(s("identity")("decisionsSupersededByAdjudication").num == 1)
    // A match-decision-v1 policy decision, a v2 policy decision, and a v2 adjudication (its own
    // adjudicated-stage ID) all decode; none is rejected.
    assert(s("inputs")("tables")("decisions")("rows").num == 2)
    assert(s("inputs")("tables")("decisions")("rejects").num == 0)
    assert(s("inputs")("tables")("adjudicated-decisions")("rows").num == 1)
    assert(s("inputs")("tables")("adjudicated-decisions")("rejects").num == 0)
    s("contractChecks").obj.foreach { case (t, r) =>
      assert(r("invalid").num == 0, t)
      assert(r("checked").num > 0, t)
    }
    s("postWriteDangling").obj.foreach { case (k, v) => assert(v.num == 0, k) }
    assert(
      s("windows").arr.map(_("window").str).toSeq == Seq("2001-2002", "2001-2004", "2003-2004")
    )
    assert(s("distributions")("2001-2004")("publicationCount")("max").num == 2)
    assert(s("stageMetrics").obj.contains("spark.j2-coauthor-graph"))
  }

  test("jobs 4, 6, 7, 8: per-window graph results, parameters, and zero coverage gaps") {
    SparkTestSupport.requireSparkRuntime(this)
    val s = summary(firstRun)
    // 2001-2004: Ann (merged) coauthors with Bo (A01) and Cy; Bo on C04 (UNRESOLVED) is alone.
    val g = s("graphAnalytics")("perWindow")("2001-2004")
    assert(g("components")("researchers").num == 4)
    assert(g("components")("componentCount").num == 2)
    assert(g("components")("largestComponentFraction").num == 0.75)
    assert(g("components")("singletonResearchers").num == 1)
    assert(g("coreness")("maxCoreness").num == 1)
    assert(g("communities")("propagationConverged").bool)
    assert(g("bridges")("participationCoefficientUndefined").num == 1)
    val params = s("graphAnalytics")("parameters")
    assert(params("communities")("seedText").str == "11")
    assert(params("communities")("updateProbability").num == 0.5)
    assert(params("bridges")("measure").str == SparkJobSettings.SupportedBridgeMeasure)
    assert(!params("bridges")("sampleSizeAndSeedUsed").bool)
    Seq("spark.j4-components", "spark.j6-communities", "spark.j7-bridges", "spark.j8-kcore")
      .foreach(j => assert(s("stageMetrics").obj.contains(j), j))
    assert(s("integrityViolations").arr.isEmpty)
    val spark = SparkTestSupport.spark
    val coreness =
      spark.read.parquet(s"$firstRun/researcher-coreness").where("window = '2001-2004'")
    assert(coreness.where("coreness = 0").count() == 1)
    val sizes = spark.read.parquet(s"$firstRun/communities").where("window = '2001-2004'")
    assert(sizes.agg(org.apache.spark.sql.functions.sum("communitySize")).head().getLong(0) == 4L)
  }

  test("the run manifest is a valid core RunManifest") {
    SparkTestSupport.requireSparkRuntime(this)
    val text = new String(
      Files.readAllBytes(java.nio.file.Paths.get(firstRun, "_reports", "run-manifest.json")),
      StandardCharsets.UTF_8
    )
    val m = Wire.decode[RunManifest](text.trim).fold(e => fail(e.toString), x => x)
    assert(m.stage == CollaborationPipeline.Stage && m.attemptNonce == "a" * 32)
    assert(firstRun.endsWith(m.runId.replace(':', '-')))
  }

  test("an existing run output is never overwritten") {
    SparkTestSupport.requireSparkRuntime(this)
    firstRun
    val e = intercept[IllegalStateException](
      CollaborationPipeline.run(SparkTestSupport.spark, args('a'), settings, "2026-11-08T00:00:00Z")
    )
    assert(e.getMessage.contains("output exists"))
  }

  test("a second attempt with another nonce gives a new run ID and identical tables") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    val second = CollaborationPipeline.run(spark, args('b'), settings, "2026-11-08T00:00:00Z")
    assert(second != firstRun)
    Seq(
      "coauthor-edges",
      "researchers",
      "researcher-collaboration-stats",
      "authored",
      "researcher-components",
      "researcher-communities",
      "researcher-bridge-metrics",
      "researcher-coreness",
      "path-queries",
      "path-evidence",
      "path-length-estimates",
      "researcher-temporal-changes",
      "semantic-summaries",
      "researcher-collaboration-stats-flat",
      "researcher-metric-rankings"
    ).foreach { t =>
      val a = spark.read
        .parquet(s"$firstRun/$t")
        .drop("provenance")
        .transform(df => df.drop(df.columns.filter(_.endsWith("rovenanceRunId")): _*))
        .collect()
        .map(_.toString)
        .sorted
        .toSeq
      val b = spark.read
        .parquet(s"$second/$t")
        .drop("provenance")
        .transform(df => df.drop(df.columns.filter(_.endsWith("rovenanceRunId")): _*))
        .collect()
        .map(_.toString)
        .sorted
        .toSeq
      assert(a == b, t)
    }
  }

  private def table(t: String): org.apache.spark.sql.DataFrame =
    SparkTestSupport.spark.read.parquet(s"$firstRun/$t")

  private def readJson(rel: String): ujson.Value =
    ujson.read(
      new String(Files.readAllBytes(java.nio.file.Paths.get(firstRun, rel)), StandardCharsets.UTF_8)
    )

  private def sha256(p: Path): String = {
    val d = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))
    "sha256:" + d.map(b => "%02x".format(b & 0xff)).mkString
  }

  private def runDirs(): Set[String] = {
    val dir = root.resolve("out/spark-collaboration").resolve(s"snapshot=$snapshot")
    if (!Files.isDirectory(dir)) Set.empty
    else Files.list(dir).iterator().asScala.map(_.getFileName.toString).toSet
  }

  test("job 5: benchmark statuses per window, the tie-free path through Ann, and hop evidence") {
    SparkTestSupport.requireSparkRuntime(this)
    val q = table("path-queries")
    def row(w: String, b: String) =
      q.where(s"window = '$w' and benchmarkId = '$b'").collect().toSeq match {
        case Seq(r) => r
        case rs     => fail(s"$w $b: ${rs.size} rows")
      }
    val annCy = row("2001-2004", "b-ann-cy")
    assert(annCy.getAs[String]("status") == "FOUND" && annCy.getAs[Int]("distance") == 1)
    assert(annCy.getAs[Seq[String]]("path") == Seq(ann, cy))
    val boCy = row("2001-2004", "b-bo-cy")
    assert(boCy.getAs[String]("status") == "FOUND" && boCy.getAs[Int]("distance") == 2)
    assert(boCy.getAs[Seq[String]]("path") == Seq(boA, ann, cy))
    assert(boCy.getAs[Long]("shortestPathCount") == 1L)
    val boCAnn = row("2001-2004", "b-boc-ann")
    assert(
      boCAnn.getAs[String]("status") == "UNREACHABLE" && boCAnn.isNullAt(
        boCAnn.fieldIndex("distance")
      )
    )
    // Cy has no work in 2001-2002.
    assert(row("2001-2002", "b-ann-cy").getAs[String]("status") == "ENDPOINT_NOT_IN_WINDOW")
    assert(row("2003-2004", "b-ann-cy").getAs[String]("status") == "FOUND")
    assert(q.count() == 9) // 3 benchmarks x 3 windows

    val hops = table("path-evidence")
      .where("queryId = 'path-query:2001-2004:b-bo-cy'")
      .orderBy("hopIndex")
      .collect()
      .toSeq
    assert(hops.map(_.getAs[Int]("hopIndex")) == Seq(0, 1))
    assert(
      hops.map(h => (h.getAs[String]("fromResearcherId"), h.getAs[String]("toResearcherId"))) ==
        Seq((boA, ann), (ann, cy))
    )
    assert(
      hops.map(_.getAs[Seq[String]]("representativeWorkIds")) ==
        Seq(Seq(workId("conf/t/A01")), Seq(workId("conf/t/B03")))
    )
    val edges = table("coauthor-edges").where("window = '2001-2004'")
    hops.foreach { h =>
      val e = edges
        .where(org.apache.spark.sql.functions.col("edgeId") === h.getAs[String]("edgeId"))
        .collect()
      assert(e.length == 1)
      assert(
        Set(e.head.getAs[String]("researcherA"), e.head.getAs[String]("researcherB")) ==
          Set(h.getAs[String]("fromResearcherId"), h.getAs[String]("toResearcherId"))
      )
      assert(h.getAs[String]("supportTable") == "coauthor-edge-support")
    }
    val est = table("path-length-estimates").where("window = '2001-2004'").collect().toSeq
    // One component of size >= 2 (Ann, Bo A01, Cy: a path Bo - Ann - Cy), sampled fully (3 >= 3).
    assert(est.size == 1)
    val e = est.head
    assert(e.getAs[Long]("componentSize") == 3L && e.getAs[Boolean]("exact"))
    // Ordered pairs: 4 at distance 1, 2 at distance 2: mean 8 / 6.
    assert(math.abs(e.getAs[Double]("averagePathLength") - 8.0 / 6.0) < 1e-12)
    assert(e.getAs[Int]("effectiveDiameter") == 2 && e.getAs[Int]("maxObservedDistance") == 2)
  }

  test("job 9: the 2001-2002 > 2003-2004 comparison, with presence, deltas, and overlap") {
    SparkTestSupport.requireSparkRuntime(this)
    val t = table("researcher-temporal-changes").collect().toSeq
    assert(t.map(_.getAs[String]("comparisonId")).toSet == Set("2001-2002>2003-2004"))
    assert(
      t.forall(r =>
        r.getAs[String]("window") == "2003-2004" && r.getAs[String]("fromWindow") == "2001-2002"
      )
    )
    val byId = t.map(r => r.getAs[String]("researcherId") -> r).toMap
    assert(byId.keySet == Set(ann, boA, boC, cy))
    assert(byId(ann).getAs[String]("presence") == "BOTH")
    assert(byId(boA).getAs[String]("presence") == "FROM_ONLY")
    assert(byId(cy).getAs[String]("presence") == "TO_ONLY")
    val a = byId(ann)
    assert(
      a.getAs[Long]("distinctCoauthorCountFrom") == 1L && a.getAs[Long](
        "distinctCoauthorCountTo"
      ) == 1L
    )
    assert(a.getAs[Long]("distinctCoauthorCountDelta") == 0L)
    assert(a.getAs[Double]("componentOverlapJaccard") == 1.0)
    assert(byId(boA).isNullAt(byId(boA).fieldIndex("distinctCoauthorCountDelta")))
    assert(byId(boA).isNullAt(byId(boA).fieldIndex("componentOverlapJaccard")))
    val s = summary(firstRun)("temporal")
    assert(s("comparisons")(0)("researchers")("both").num == 1)
    assert(s("notCompared").arr.map(_.str).toSeq == Seq("2001-2004"))
  }

  test("job 10: summaries hold only written values, and every evidence pointer resolves") {
    SparkTestSupport.requireSparkRuntime(this)
    val v = summary(firstRun)("semanticSummaries")("verification")
    assert(v("pointers").num > 0)
    assert(v("unresolvedPointers").num == 0 && v("factValueMismatches").num == 0)
    assert(v("factsWithoutEvidence").num == 0)
    val s = table("semantic-summaries").where("window = '2001-2004'")
    def kind(k: String) = s.where(s"summaryKind = '$k'").collect().toSeq
    assert(kind("RESEARCHER_PROFILE").size == 4)
    assert(kind("COLLABORATION_PATH").size == 3)
    // Every work of the window, also C04, which is on no benchmark path.
    assert(
      kind("WORK").map(_.getAs[String]("subjectId")).toSet ==
        Set(workId("conf/t/A01"), workId("conf/t/B03"), workId("journals/t/C04"))
    )
    val profile = kind("RESEARCHER_PROFILE").find(_.getAs[String]("subjectId") == ann).get
    val facts = profile.getAs[Seq[org.apache.spark.sql.Row]]("facts")
    val pubs = facts.find(_.getAs[String]("name") == "publicationCount").get
    assert(pubs.getAs[String]("value") == "2")
    val ptr = pubs.getAs[Seq[org.apache.spark.sql.Row]]("evidence").head
    assert(ptr.getAs[String]("table") == "researcher-collaboration-stats")
    assert(ptr.getAs[String]("key") == ann && ptr.getAs[String]("column") == "publicationCount")
    val stats = table("researcher-collaboration-stats")
      .where(s"window = '2001-2004' and researcherId = '$ann'")
      .collect()
      .head
    assert(stats.getAs[Long]("publicationCount") == 2L)
    val titles = kind("WORK")
      .flatMap(_.getAs[Seq[org.apache.spark.sql.Row]]("facts"))
      .filter(_.getAs[String]("name") == "title")
    assert(titles.nonEmpty && titles.forall(_.getAs[Boolean]("untrustedText")))
  }

  private def hexSha(s: String): String =
    java.security.MessageDigest
      .getInstance("SHA-256")
      .digest(s.getBytes(StandardCharsets.UTF_8))
      .map(b => "%02x".format(b & 0xff))
      .mkString

  private def expectedSummaryId(kind: String, window: String, subject: String): String =
    "sha256:" + hexSha(s"spark-semantic-summary-v1|$kind|$window|$subject")

  private type R = org.apache.spark.sql.Row

  /** (name, value, untrustedText, [(table, window, key, column, value)]) of a summary's facts. */
  private def factTuples(
      r: R
  ): Seq[(String, String, Boolean, Seq[(String, String, String, String, String)])] =
    r.getAs[Seq[R]]("facts").map { f =>
      (
        f.getAs[String]("name"),
        f.getAs[String]("value"),
        f.getAs[Boolean]("untrustedText"),
        f.getAs[Seq[R]]("evidence")
          .map(p =>
            (
              p.getAs[String]("table"),
              p.getAs[String]("window"),
              p.getAs[String]("key"),
              p.getAs[String]("column"),
              p.getAs[String]("value")
            )
          )
      )
    }

  test("job 10: one WORK summary per works row and window, title and venue as the only text") {
    SparkTestSupport.requireSparkRuntime(this)
    val s = table("semantic-summaries").where("summaryKind = 'WORK'")
    val works = table("works")
    // One summary per (window, work), in every window, whether or not the work is on a path.
    assert(s.count() == works.count())
    def subjects(w: String) =
      s.where(s"window = '$w'").collect().map(_.getAs[String]("subjectId")).toSet
    assert(subjects("2001-2002") == Set(workId("conf/t/A01")))
    assert(subjects("2003-2004") == Set(workId("conf/t/B03"), workId("journals/t/C04")))
    assert(s.select("summaryId").distinct().count() == s.count())
    val c04 = workId("journals/t/C04")
    val row = s.where(s"window = '2003-2004' and subjectId = '$c04'").collect().toSeq
    assert(row.size == 1)
    val r = row.head
    assert(r.getAs[String]("summaryId") == expectedSummaryId("WORK", "2003-2004", c04))
    assert(r.getAs[String]("summaryVersion") == "spark-semantic-summary-v1")
    val p = r.getAs[R]("provenance")
    assert(p.getAs[String]("sourceDataset") == "SCHOLARCHAIN")
    assert(p.getAs[String]("sourceRecordId") == c04 && p.getAs[String]("runId").nonEmpty)
    val fs = factTuples(r)
    assert(
      fs.map(_._1) == Seq(
        "title",
        "year",
        "source",
        "venueId",
        "authorSlotCount",
        "venueName",
        "author[1].researcherId"
      )
    ) // doi is null in the fixture, so that fact is omitted
    assert(r.getAs[Int]("factCount") == 7 && r.getAs[Int]("untrustedFactCount") == 2)
    assert(fs.filter(_._3).map(_._1) == Seq("title", "venueName"))
    assert(!fs.exists(_._1.toLowerCase.contains("abstract")))
    val byName = fs.map(f => f._1 -> f).toMap
    assert(
      byName("title") == (
        "title",
        "Title journals/t/C04",
        true,
        Seq(("works", "2003-2004", c04, "title", "Title journals/t/C04"))
      )
    )
    assert(
      byName("venueName") == (
        "venueName",
        "Test Conference",
        true,
        Seq(("venues", "2003-2004", venueId, "name", "Test Conference"))
      )
    )
    val author = byName("author[1].researcherId")
    assert(author._2 == boC)
    assert(
      author._4 == Seq(
        (
          "authored",
          "2003-2004",
          s"$boC|$c04|${mentionId("journals/t/C04", 1)}",
          "researcherId",
          boC
        )
      )
    )
  }

  test("job 10: one INSTITUTION summary per institutions row and window, institution facts only") {
    SparkTestSupport.requireSparkRuntime(this)
    val s = table("semantic-summaries").where("summaryKind = 'INSTITUTION'")
    val inst = get(EntityKeyId.of(IdNamespace.Institution, "ror", "r1"))
    assert(table("institutions").count() == 3) // one reference row, repeated in 3 windows
    val rows = s.collect().toSeq.sortBy(_.getAs[String]("window"))
    assert(rows.map(_.getAs[String]("window")) == Seq("2001-2002", "2001-2004", "2003-2004"))
    rows.foreach { r =>
      val w = r.getAs[String]("window")
      assert(r.getAs[String]("subjectId") == inst)
      assert(r.getAs[String]("summaryId") == expectedSummaryId("INSTITUTION", w, inst))
      assert(r.getAs[Int]("factCount") == 5 && r.getAs[Int]("untrustedFactCount") == 1)
      assert(r.getAs[R]("provenance").getAs[String]("sourceRecordId") == inst)
      def ptr(col: String, v: String) = Seq(("institutions", w, inst, col, v))
      assert(
        factTuples(r) == Seq(
          ("name", "Test University", true, ptr("name", "Test University")),
          ("countryCode", "US", false, ptr("countryCode", "US")),
          ("sourceNamespace", "ror", false, ptr("sourceNamespace", "ror")),
          ("sourceKey", "r1", false, ptr("sourceKey", "r1")),
          ("sourceDataset", "OPENALEX", false, ptr("provenance.sourceDataset", "OPENALEX"))
        )
      )
    }
  }

  test("job 10: verification resolves the nested provenance.sourceDataset pointer, and a change") {
    SparkTestSupport.requireSparkRuntime(this)
    import org.apache.spark.sql.{functions => F}
    val written = (jobs.SemanticSummaryJob.EvidenceKeys.keys.toSeq :+
      CollaborationPipeline.SummaryTable).map(t => t -> table(t)).toMap
    val inst = written(CollaborationPipeline.SummaryTable).where("summaryKind = 'INSTITUTION'")
    val clean = jobs.SemanticSummaryJob.verify(inst, written)
    assert(clean.pointers == 15 && clean.unresolvedPointers == 0)
    assert(clean.factValueMismatches == 0 && clean.factsWithoutEvidence == 0)
    val isDataset = (f: org.apache.spark.sql.Column) => f.getField("name") === "sourceDataset"
    val changed = inst.withColumn(
      "facts",
      F.transform(
        F.col("facts"),
        f =>
          F.when(
            isDataset(f),
            f.withField("value", F.lit("DBLP"))
              .withField(
                "evidence",
                F.transform(f.getField("evidence"), p => p.withField("value", F.lit("DBLP")))
              )
          ).otherwise(f)
      )
    )
    val v = jobs.SemanticSummaryJob.verify(changed, written)
    assert(v.unresolvedPointers == 3 && v.unresolvedByTable == Map("institutions" -> 3L))
  }

  test("job 10: verification catches a changed fact value and a changed pointer value") {
    SparkTestSupport.requireSparkRuntime(this)
    import org.apache.spark.sql.{functions => F}
    val written = (jobs.SemanticSummaryJob.EvidenceKeys.keys.toSeq :+
      CollaborationPipeline.SummaryTable).map(t => t -> table(t)).toMap
    val s = written(CollaborationPipeline.SummaryTable)
    val clean = jobs.SemanticSummaryJob.verify(s, written)
    assert(clean.unresolvedPointers == 0 && clean.factValueMismatches == 0)
    val isPubs = (f: org.apache.spark.sql.Column) => f.getField("name") === "publicationCount"
    val profiles = s.where("summaryKind = 'RESEARCHER_PROFILE'").count()
    val factOnly = s.withColumn(
      "facts",
      F.transform(
        F.col("facts"),
        f => F.when(isPubs(f), f.withField("value", F.lit("999"))).otherwise(f)
      )
    )
    val v1 = jobs.SemanticSummaryJob.verify(factOnly, written)
    assert(v1.factValueMismatches == profiles && v1.unresolvedPointers == 0)
    val both = s.withColumn(
      "facts",
      F.transform(
        F.col("facts"),
        f =>
          F.when(
            isPubs(f),
            f.withField("value", F.lit("999"))
              .withField(
                "evidence",
                F.transform(f.getField("evidence"), p => p.withField("value", F.lit("999")))
              )
          ).otherwise(f)
      )
    )
    val v2 = jobs.SemanticSummaryJob.verify(both, written)
    assert(v2.unresolvedPointers == profiles && v2.factValueMismatches == 0)
    assert(v2.unresolvedByTable == Map("researcher-collaboration-stats" -> profiles))
  }

  test("job 11: load manifests list every table with row counts and checksums of the files") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    val targets = Seq("neptune", "dynamodb", "s3-vectors", "s3")
    val ms = targets.map(t => t -> readJson(s"_reports/load-manifests/$t.json")).toMap
    targets.foreach { t =>
      assert(ms(t)("target").str == t && ms(t)("schemaVersion").str == "spark-load-manifest-v2")
      assert(firstRun.endsWith(ms(t)("runId").str.replace(':', '-')))
    }
    val objects = ms("s3")("objects").arr
    assert(objects.map(_("table").str).toSet == CollaborationPipeline.AllTableKeys.map(_._1).toSet)
    objects.foreach { o =>
      val t = o("table").str
      val onDisk = Files
        .walk(java.nio.file.Paths.get(firstRun, t))
        .iterator()
        .asScala
        .filter(p => Files.isRegularFile(p) && p.getFileName.toString.startsWith("part-"))
        .map(p => java.nio.file.Paths.get(firstRun).relativize(p).toString.replace('\\', '/') -> p)
        .toMap
      // An empty table has no part file (and no schema to infer); the manifest still lists it.
      val byWindow =
        if (onDisk.isEmpty) Map.empty[String, Long]
        else
          spark.read
            .parquet(s"$firstRun/$t")
            .groupBy("window")
            .count()
            .collect()
            .map(r => r.getString(0) -> r.getLong(1))
            .toMap
      assert(o("rows").num == byWindow.values.sum, t)
      assert(o("rowsByWindow").obj.map { case (w, n) => w -> n.num.toLong }.toMap == byWindow, t)
      assert(o("duplicateKeys").num == 0, t)
      assert(o("columns").arr.nonEmpty, t)
      val listed = o("files").arr.map(f => f("path").str -> f).toMap
      assert(listed.keySet == onDisk.keySet, t)
      listed.foreach { case (rel, f) =>
        assert(f("sha256").str == sha256(onDisk(rel)), rel)
        assert(f("bytes").num == Files.size(onDisk(rel)).toDouble, rel)
      }
      val sum = Sha256.contentHash(
        o("files").arr
          .map(f => s"${f("path").str} ${f("bytes").num.toLong} ${f("sha256").str}")
          .mkString("\n")
      )
      assert(o("checksum").str == sum, t)
    }
    // Every mapped table of the other manifests is described identically to the s3 manifest.
    val byTable = objects.map(o => o("table").str -> o("checksum").str).toMap
    Seq(
      ("neptune", "nodes"),
      ("neptune", "edges"),
      ("neptune", "nodeProperties"),
      ("dynamodb", "items"),
      ("s3-vectors", "vectors")
    ).foreach { case (m, g) =>
      ms(m)(g).arr.foreach(e => assert(e("checksum").str == byTable(e("table").str), s"$m $g"))
    }
    assert(ms("s3-vectors")("vectors")(0)("table").str == "semantic-summaries")
    assert(
      ms("neptune")("edges").arr.map(_("edgeType").str).toSet ==
        Set("AUTHORED", "COAUTHORED_WITH", "PUBLISHED_IN")
    )
  }

  private val manifestTargets = Seq("neptune", "dynamodb", "s3-vectors", "s3")

  private def manifestTables(m: ujson.Value): Seq[ujson.Value] =
    Seq("nodes", "edges", "nodeProperties", "items", "vectors", "objects")
      .flatMap(g => m.obj.get(g).toSeq.flatMap(_.arr))

  test("job 11: every load manifest decodes and validates as a core v2 LoadManifest") {
    SparkTestSupport.requireSparkRuntime(this)
    manifestTargets.foreach { t =>
      val text = new String(
        Files.readAllBytes(
          java.nio.file.Paths.get(firstRun, "_reports", "load-manifests", s"$t.json")
        ),
        StandardCharsets.UTF_8
      )
      val m = Wire.decode[LoadManifest](text).fold(e => fail(s"$t: $e"), x => x)
      assert(m.schemaVersion == SchemaVersions.LoadManifestV2 && m.target.wire == t)
      assert(m.tables.nonEmpty && m.tables.forall(_.jsonLines.isDefined), t)
      // The core writer gives back exactly what Spark wrote (field names, order, and values).
      assert(ujson.write(ujson.read(Wire.encode(m))) == ujson.write(ujson.read(text)), t)
    }
    // A table named in several groups and manifests carries one identical description.
    val all =
      manifestTargets.flatMap(t => manifestTables(readJson(s"_reports/load-manifests/$t.json")))
    val tableFields = Set(
      "table",
      "path",
      "format",
      "partitionColumn",
      "keyColumns",
      "uniqueKey",
      "rows",
      "rowsByWindow",
      "duplicateKeys",
      "columns",
      "fileCount",
      "bytes",
      "checksum",
      "files",
      "jsonLines"
    )
    all.groupBy(_("table").str).foreach { case (name, es) =>
      val described =
        es.map(e => ujson.write(ujson.Obj.from(e.obj.filter(kv => tableFields(kv._1)))))
      assert(described.distinct.size == 1, name)
      // jsonLines is the last table field (after files, before the mapping's own fields).
      val keys = es.head.obj.keys.toVector
      assert(keys.indexOf("jsonLines") == keys.indexOf("files") + 1, name)
    }
  }

  test("job 11: researcher-identity is a RESEARCHER node-property table of scalar columns") {
    SparkTestSupport.requireSparkRuntime(this)
    val t = jobs.ResearcherIdentityExport.Table
    val neptune = readJson("_reports/load-manifests/neptune.json")
    val entries = neptune("nodeProperties").arr.filter(_("table").str == t)
    assert(entries.size == 1)
    val e = entries.head
    assert(e("nodeType").str == "RESEARCHER" && e("idColumn").str == "researcherId")
    // Read back from Parquet, the partition column comes last.
    val (window, rest) = jobs.ResearcherIdentityExport.Columns.partition(_._1 == "window")
    assert(e("columns").arr.map(c => c("name").str -> c("type").str).toVector == rest ++ window)
    assert(neptune("note").str.contains(jobs.ResearcherIdentityExport.ListEncoding))
    // One row per researchers row and window; the fixture's four researchers in 2001-2004.
    val ids = table(t).select("window", "researcherId").collect().map(_.toString).toSet
    assert(
      ids == table("researchers").select("window", "researcherId").collect().map(_.toString).toSet
    )
    val all = table(t).where("window = '2001-2004'").collect()
    assert(all.length == 4)
    val annRow = all.find(_.getAs[String]("researcherId") == ann).get
    assert(annRow.getAs[String]("nameKey") == "ann lee")
    assert(annRow.getAs[String]("resolutionStatus") == "MERGED")
    assert(annRow.getAs[Long]("mentionCount") == 2L)
    assert(annRow.getAs[Double]("identityConfidence") == 0.9)
    assert(annRow.getAs[String]("externalIds") == "[]")
    assert(
      annRow.getAs[String]("provenanceRunId") ==
        readJson("_reports/run-manifest.json")("runId").str
    )
    val boRow = all.find(_.getAs[String]("researcherId") == boC).get
    assert(
      ujson.read(boRow.getAs[String]("reasonCodes")).arr.map(_.str).toVector ==
        Vector("HAS_UNRESOLVED_DECISION", "NO_ACCEPTED_DECISION")
    )
    val s = summary(firstRun)("researcherIdentity")
    assert(s("schemaVersion").str == jobs.ResearcherIdentityExport.SchemaVersion)
    assert(s("perWindow")("2001-2004")("rows").num == 4)
    assert(s("perWindow")("2001-2004")("merged").num == 1)
    assert(s("parameters")("maxExternalIds").num == 2)
    assert(s("parameters")("maxAffiliationInstitutions").num == 2)
    assert(s("parameters")("maxAffiliationRawStrings").num == 2)
    assert(!s.obj.contains("notExported"))
  }

  test("researcher-identity: affiliations from the decoded J09 author-affiliations table") {
    SparkTestSupport.requireSparkRuntime(this)
    val t = jobs.ResearcherIdentityExport.Table
    val all = table(t).where("window = '2001-2004'").collect()
    def row(id: String) = all.find(_.getAs[String]("researcherId") == id).get
    // Ann (merged from two mentions): the A01 institution with its institutions name, and the
    // raw-only B03 string.
    val annRow = row(ann)
    assert(
      annRow.getAs[String]("affiliationInstitutions") ==
        s"""[{"institutionId":"$institutionId","name":"Test University"}]"""
    )
    assert(annRow.getAs[Int]("affiliationInstitutionCount") == 1)
    assert(annRow.getAs[Int]("affiliationInstitutionsUnnamedCount") == 0)
    assert(annRow.getAs[String]("affiliationRawStrings") == """["Test Lab, Dept. of Testing"]""")
    assert(annRow.getAs[Long]("affiliationMentionCount") == 2L)
    // Cy's only record was rejected by core validation; Bo has none.
    Seq(cy, boA, boC).foreach { id =>
      assert(row(id).getAs[String]("affiliationInstitutions") == "[]", id)
      assert(row(id).getAs[String]("affiliationRawStrings") == "[]", id)
      assert(row(id).getAs[Long]("affiliationMentionCount") == 0L, id)
    }
    val s = summary(firstRun)("researcherIdentity")
    val a = s("affiliations")
    assert(a("manifestRecords").num == 3 && a("directoryPresent").bool)
    assert(a("inputSchemaVersion").str == SchemaVersions.AuthorAffiliation.current)
    assert(a("counts")("records").num == 2 && a("counts")("recordsLinked").num == 2)
    assert(a("counts")("recordsMentionUnknown").num == 0)
    assert(a("counts")("recordsWorkMismatch").num == 0)
    assert(a("counts")("institutionIdsWithoutInstitutionRecord").num == 0)
    val w = s("perWindow")("2001-2004")
    assert(w("withAffiliations").num == 1 && w("withAffiliationInstitutions").num == 1)
    assert(w("withAffiliationRawStrings").num == 1 && w("withRawStringsOnly").num == 0)
    val rejects = SparkTestSupport.spark.read
      .parquet(java.nio.file.Paths.get(firstRun, "_reports", "input-rejects").toString)
      .where("table = 'author-affiliations'")
      .collect()
    assert(rejects.length == 1)
    assert(rejects.head.getAs[String]("errorCodes").contains("MISSING_FIELD"))
    // The input digest covers the affiliation files.
    val files = readJson("_reports/reproduction-manifest.json")("inputs")("files").arr.map(_.str)
    assert(files.exists(_.startsWith("export/author-affiliations/source=dblp/")))
  }

  test("job 11: no RESEARCHER node property repeats across mappings, and every column is scalar") {
    SparkTestSupport.requireSparkRuntime(this)
    val props = readJson("_reports/load-manifests/neptune.json")("nodeProperties").arr
      .filter(_("nodeType").str == "RESEARCHER")
    val tables = props.map(_("table").str).toVector
    assert(
      tables == jobs.ServingExport.FlatResearcherTables :+ jobs.ResearcherIdentityExport.Table
    )
    // The analytic metric tables (struct provenance, array columns, shared names) are not mapped.
    assert(tables.intersect(jobs.ExportJob.ResearcherMetricTables).isEmpty)
    val cols = props.map { p =>
      assert(p("idColumn").str == "researcherId" && p("partitionColumn").str == "window")
      p("table").str -> p("columns").arr.map(c => c("name").str -> c("type").str).toVector
    }.toVector
    val names = cols.flatMap(_._2.map(_._1)).filterNot(Set("researcherId", "window"))
    assert(names.distinct.size == names.size, names.diff(names.distinct))
    cols.foreach { case (t, cs) =>
      cs.foreach { case (n, ty) =>
        assert(jobs.ServingExport.ScalarTypes.contains(ty), s"$t.$n $ty")
        assert(n.matches(jobs.ServingExport.PropertyNamePattern), s"$t.$n")
        assert(!jobs.ServingExport.ReservedNodePropertyNames.contains(n), s"$t.$n")
      }
    }
    assert(jobs.ServingExport.nodePropertyProblems(cols, "researcherId", "window").isEmpty)
    // Each flat table's manifest columns are its declared columns (Parquet puts window last).
    jobs.ServingExport.FlatTables.foreach { t =>
      val (w, rest) = t.columns.partition(_._1 == "window")
      assert(cols.toMap.apply(t.table) == rest ++ w, t.table)
    }
  }

  test("job 11: flat metric tables copy their source rows and values exactly") {
    SparkTestSupport.requireSparkRuntime(this)
    import org.apache.spark.sql.{functions => F}
    jobs.ServingExport.FlatTables.foreach { t =>
      val flat = table(t.table)
      val src = table(t.source)
      assert(flat.count() == src.count() && flat.count() > 0, t.table)
      val scalar = t.fields
        .map(_.name)
        .filterNot(Set("maximumCoauthorsWorkIds", "maximumCoauthorsWorkIdsTruncated"))
      val key = Seq(F.col("window"), F.col("researcherId"))
      val a = src.select((key ++ scalar.map(F.col) :+ F.col("provenance.runId").as("run")): _*)
      val b = flat.select(
        (key ++ scalar.map(c => F.col(t.prefix + c).as(c)) :+
          F.col(t.prefix + "provenanceRunId").as("run")): _*
      )
      assert(a.except(b).count() == 0 && b.except(a).count() == 0, t.table)
    }
    val s = summary(firstRun)("serving")
    assert(s("flatTableParity").obj.values.forall(p => p("rows").num == p("sourceRows").num))
    assert(
      s("tableSchemas")(jobs.ServingExport.RankingsTable)("schemaVersion").str ==
        jobs.ServingExport.RankingsSchemaVersion
    )
    assert(
      s("tableSchemas")("coauthor-edge-support")("schemaVersion").str ==
        jobs.CoauthorGraphJob.SupportSchemaVersion
    )
  }

  test("job 11: rankings hold the top-k stored values per metric and window, ties explicit") {
    SparkTestSupport.requireSparkRuntime(this)
    val r = table(jobs.ServingExport.RankingsTable).collect().toVector
    val topK = settings.rankings.topK
    val groups = r.groupBy(x => (x.getAs[String]("window"), x.getAs[String]("metric")))
    // Every configured window and every core researcher-level metric has a ranking.
    settings.windows.map(SparkJobSettings.label).foreach { w =>
      CollaborationMetric.researcherLevel
        .foreach(m => assert(groups.contains(w -> m.wire), s"$w ${m.wire}"))
    }
    groups.foreach { case (k, rs) =>
      assert(
        rs.size <= topK && rs.size == math.min(topK.toLong, rs.head.getAs[Long]("rankedCount")),
        k
      )
      assert(rs.map(_.getAs[Int]("rank")).sorted == (1 to rs.size).toVector, k)
    }
    // Each row's value is the stored value of its source table and column, exactly.
    r.foreach { x =>
      val src = table(x.getAs[String]("sourceTable"))
        .where(
          s"window = '${x.getAs[String]("window")}' and researcherId = '${x.getAs[String]("researcherId")}'"
        )
        .head()
      val col = x.getAs[String]("sourceColumn")
      val stored = src.getAs[Any](col)
      val m = CollaborationMetric.fromWire(x.getAs[String]("metric")).get
      val expected =
        if (m.integral) MetricValue.ofLong(stored.asInstanceOf[Number].longValue)
        else MetricValue.ofDouble(stored.asInstanceOf[Double]).toOption.get
      assert(x.getAs[String]("value") == expected, x)
      assert(x.getAs[String]("rankingKey") == s"${m.wire}#${x.getAs[String]("window")}")
    }
    // The fixture's 2001-2004 publication counts: Ann 2, every other researcher 1 (a cut tie).
    val pubs = groups("2001-2004" -> "PUBLICATION_COUNT").sortBy(_.getAs[Int]("rank"))
    assert(
      pubs.head.getAs[String]("researcherId") == ann && pubs.head.getAs[String]("value") == "2"
    )
    assert(
      pubs(1).getAs[Int]("competitionRank") == 2 && pubs(1).getAs[Boolean]("tieExtendsBeyondTopK")
    )
    assert(summary(firstRun)("serving")("rankings")("topK").num == topK)
  }

  test("job 2: coauthor-edge-support rows carry the supporting work's year and title") {
    SparkTestSupport.requireSparkRuntime(this)
    val support = table("coauthor-edge-support")
    assert(support.where("title is null or year is null").count() == 0)
    val works = table("works").select("window", "workId", "title", "year")
    val joined = support.join(works.toDF("window", "workId", "t", "y"), Seq("window", "workId"))
    assert(joined.count() == support.count())
    assert(joined.where("t != title or y != year").count() == 0)
    assert(
      support.select("supportSchemaVersion").distinct().collect().map(_.getString(0)).toSeq ==
        Seq(jobs.CoauthorGraphJob.SupportSchemaVersion)
    )
  }

  test("job 11: DynamoDB item keys are unique over the whole table, across all windows") {
    SparkTestSupport.requireSparkRuntime(this)
    import org.apache.spark.sql.{functions => F}
    val items = readJson("_reports/load-manifests/dynamodb.json")("items").arr
    val keys =
      items.map(i => i("table").str -> (i("partitionKeyColumn").str, i("sortKeyColumn").str)).toMap
    assert(keys("path-queries") == ("queryId" -> "window"))
    assert(keys("path-evidence") == ("hopId" -> "window"))
    assert(keys("researcher-temporal-changes") == ("researcherId" -> "comparisonWindowKey"))
    assert(keys("cross-community-edges") == ("edgeId" -> "window"))
    assert(keys("coauthor-edge-support") == ("edgeId" -> "workId"))
    assert(keys("researcher-metric-rankings") == ("rankingKey" -> "rank"))
    assert(keys("communities") == ("communityId" -> "window"))
    assert(keys("components") == ("componentId" -> "window"))
    jobs.ServingExport.FlatResearcherTables.foreach(t =>
      assert(keys(t) == ("researcherId" -> "window"), t)
    )
    // Researcher metrics are served from the flat tables only.
    assert(keys.keySet.intersect(jobs.ExportJob.ResearcherMetricTables.toSet).isEmpty)
    // A table without rows has no Parquet file (the fixture has no cross-community edge).
    items.filter(_("rows").num > 0).foreach { i =>
      val t = i("table").str
      val (pk, sk) = keys(t)
      val df = table(t)
      val rows = df.count()
      // Independently: distinct item keys over all windows equal rows, and equal the distinct
      // declared keys plus window (the item key loses nothing of the declared key).
      val distinctItems = df.select(pk, sk).distinct().count()
      val declared = i("keyColumns").arr.map(_.str).toSeq :+ "window"
      assert(distinctItems == rows, t)
      assert(df.select(declared.distinct.map(F.col): _*).distinct().count() == rows, t)
      assert(i("duplicateItemKeys").num == 0, t)
      assert(df.where(F.col(pk).isNull || F.col(sk).isNull).count() == 0, t)
    }
    // Some item keys repeat their partition key across windows: only the sort key separates them.
    val stats = table("researcher-collaboration-stats")
    assert(stats.select("researcherId").distinct().count() < stats.count())
    val temporal = table("researcher-temporal-changes").collect().toSeq
    assert(temporal.nonEmpty)
    temporal.foreach { r =>
      assert(
        r.getAs[String]("comparisonWindowKey") ==
          s"${r.getAs[String]("comparisonId")}#${r.getAs[String]("window")}"
      )
    }
    val e = readJson("_reports/summary.json")("export")("dynamoDbItemKeys")
    assert(e.obj.size == items.size && e.obj.values.forall(_("duplicateItemKeys").num == 0))
  }

  test("job 11: item-key duplicates are counted over all windows, not per window") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import spark.implicits._
    // r1 has one row in each of two windows; (comparisonId, researcherId) repeats across windows.
    val df = Seq(("2001-2002", "r1", "c1"), ("2003-2004", "r1", "c1"), ("2003-2004", "r2", "c1"))
      .toDF("window", "researcherId", "comparisonId")
    assert(jobs.ExportJob.itemKeyDuplicates(df, "researcherId", "window") == 0L)
    assert(jobs.ExportJob.itemKeyDuplicates(df, "researcherId", "comparisonId") == 1L)
  }

  test("job 11: a JSON Lines copy writes nulls explicitly, also inside structs and arrays") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    import org.apache.spark.sql.{functions => F}
    val dir = Files.createTempDirectory(root, "jsonl-unit")
    val df = spark
      .range(3)
      .select(
        F.when(F.col("id") < 2, F.lit("2001-2002")).otherwise(F.lit("2003-2004")).as("window"),
        F.concat(F.lit("k"), F.col("id").cast("string")).as("key"),
        F.when(F.col("id") === 1, F.lit(null).cast("string")).otherwise(F.lit("x")).as("text"),
        F.struct(
          F.col("id").as("n"),
          F.when(F.col("id") === 0, F.lit(null).cast("string")).otherwise(F.lit("y")).as("s")
        ).as("nested"),
        F.array(F.lit("a"), F.lit(null).cast("string")).as("list")
      )
    val d = jobs.ExportJob.writeJsonLines(
      spark,
      dir.toString,
      "unit",
      df,
      Seq("key"),
      Map("2001-2002" -> 2L, "2003-2004" -> 1L),
      2
    )
    assert(d.path == "jsonl/unit" && d.rows == 3L)
    assert(d.files.map(_.path).forall(_.startsWith("jsonl/unit/window=")))
    assert(d.files.exists(_.path.startsWith("jsonl/unit/window=2003-2004/")))
    val rows = d.files
      .flatMap(f =>
        // A file of an empty write task holds no line (zero rows is valid JSON Lines).
        new String(Files.readAllBytes(dir.resolve(f.path)), StandardCharsets.UTF_8)
          .split("\n")
          .filter(_.nonEmpty)
      )
      .map(ujson.read(_))
      .map(r => r("key").str -> r)
      .toMap
    assert(rows.keySet == Set("k0", "k1", "k2"))
    assert(rows("k1")("text") == ujson.Null)
    assert(rows("k0")("nested") == ujson.Obj("n" -> 0, "s" -> ujson.Null))
    assert(rows("k2")("list") == ujson.Arr("a", ujson.Null))
    assert(rows("k2")("window").str == "2003-2004" && rows("k0")("window").str == "2001-2002")
    // A wrong Parquet count fails the copy.
    val e = intercept[IllegalStateException](
      jobs.ExportJob
        .writeJsonLines(spark, dir.toString, "unit2", df, Seq("key"), Map("2001-2002" -> 5L), 2)
    )
    assert(e.getMessage.contains("5 Parquet rows"))
  }

  test("job 11: PUBLISHED_IN names the works policy version column, and it is never null") {
    SparkTestSupport.requireSparkRuntime(this)
    import org.apache.spark.sql.{functions => F}
    val m = readJson("_reports/load-manifests/neptune.json")
    val published = m("edges").arr.find(_("edgeType").str == "PUBLISHED_IN").get
    assert(published("table").str == "works")
    assert(published("policyVersionColumn").str == "provenance.policyVersion")
    m("edges").arr.foreach(e => assert(e.obj.contains("policyVersionColumn"), e("edgeType").str))
    val worksType = published("columns").arr.find(_("name").str == "provenance").get("type").str
    assert(worksType.contains("policyVersion:string"))
    val works = table("works").where(published("rowFilter").str)
    assert(works.count() > 0)
    // The fixture's WorkRecord provenance policy version is "p", copied unchanged.
    assert(
      works
        .select(F.col("provenance.policyVersion"))
        .distinct()
        .collect()
        .map(_.getString(0))
        .toSeq ==
        Seq("p")
    )
    assert(
      readJson("_reports/summary.json")("export")("publishedInEdgesWithoutPolicyVersion").num == 0
    )
    // The node entry of works carries the same columns as the edge entry.
    val node = m("nodes").arr.find(_("table").str == "works").get
    assert(node("columns") == published("columns"))
  }

  test("job 11: JSON Lines copies hold the Parquet rows per window, with nulls and structs") {
    SparkTestSupport.requireSparkRuntime(this)
    val spark = SparkTestSupport.spark
    val objects = readJson("_reports/load-manifests/s3.json")("objects").arr
    assert(objects.nonEmpty)
    var sawNull = false
    var sawStruct = false
    objects.foreach { o =>
      val t = o("table").str
      val j = o("jsonLines")
      assert(j("format").str == "jsonl" && j("path").str == s"jsonl/$t", t)
      assert(j("rows") == o("rows") && j("rowsByWindow") == o("rowsByWindow"), t)
      val copyRoot = java.nio.file.Paths.get(firstRun, "jsonl", t)
      val onDisk =
        if (!Files.isDirectory(copyRoot)) Map.empty[String, Path]
        else
          Files
            .walk(copyRoot)
            .iterator()
            .asScala
            .filter(p => Files.isRegularFile(p) && p.getFileName.toString.startsWith("part-"))
            .map(p =>
              java.nio.file.Paths.get(firstRun).relativize(p).toString.replace('\\', '/') -> p
            )
            .toMap
      val listed = j("files").arr.map(_("path").str).toVector
      assert(listed == listed.sorted && listed.distinct == listed, t)
      assert(listed.toSet == onDisk.keySet, t)
      assert(j("fileCount").num == listed.size, t)
      j("files").arr.foreach { f =>
        val p = onDisk(f("path").str)
        assert(f("sha256").str == sha256(p) && f("bytes").num == Files.size(p).toDouble, t)
        assert(f("path").str.matches(s"jsonl/$t/window=[0-9]{4}-[0-9]{4}/part-[^/]+\\.json"), t)
      }
      assert(j("bytes").num == onDisk.values.map(Files.size).sum.toDouble, t)
      val files =
        j("files").arr.map(f => ExportFile(f("path").str, f("bytes").num.toLong, f("sha256").str))
      assert(j("checksum").str == ExportTable.checksumOf(files.toVector), t)
      val columns = o("columns").arr.map(_("name").str).toVector
      val windows = o("rowsByWindow").obj.keys.toVector
      windows.foreach { w =>
        val inWindow = onDisk.filter(_._1.startsWith(s"jsonl/$t/window=$w/")).values.toVector
        assert(inWindow.nonEmpty, s"$t $w")
        val lines = inWindow.flatMap { p =>
          val bytes = Files.readAllBytes(p)
          if (bytes.nonEmpty) {
            assert(!(bytes(0) == 0xef.toByte && bytes(1) == 0xbb.toByte), s"BOM in $p")
            assert(bytes.last == '\n'.toByte, s"$p does not end with a newline")
            assert(!bytes.contains('\r'.toByte), s"$p has a carriage return")
          }
          new String(bytes, StandardCharsets.UTF_8).split("\n", -1).toVector.dropRight(1)
        }
        val fromJson = lines.map(ujson.read(_))
        fromJson.foreach { r =>
          assert(r.obj.keys.toVector == columns, s"$t $w")
          assert(r("window").str == w, s"$t $w")
          if (r.obj.values.exists(_ == ujson.Null)) sawNull = true
          if (r.obj.get("provenance").exists(_.isInstanceOf[ujson.Obj])) sawStruct = true
        }
        val fromParquet = spark.read
          .parquet(s"$firstRun/$t")
          .where(org.apache.spark.sql.functions.col("window") === w)
          .select(columns.map(org.apache.spark.sql.functions.col): _*)
          .collect()
          .toVector
          .map(r => ujson.read(r.json))
        assert(fromJson.size == o("rowsByWindow")(w).num.toLong, s"$t $w")
        assert(
          fromJson.map(ujson.write(_)).sorted == fromParquet.map(ujson.write(_)).sorted,
          s"$t $w"
        )
      }
    }
    assert(sawNull && sawStruct)
    // Explicit nulls inside a struct: the works' provenance has every field, doi is null.
    val worksLine = Files
      .walk(java.nio.file.Paths.get(firstRun, "jsonl", "works"))
      .iterator()
      .asScala
      .filter(p => p.getFileName.toString.startsWith("part-"))
      .flatMap(p => new String(Files.readAllBytes(p), StandardCharsets.UTF_8).split("\n"))
      .filter(_.nonEmpty)
      .map(ujson.read(_))
      .next()
    assert(worksLine("doi") == ujson.Null)
    assert(worksLine("provenance")("policyVersion").str == "p")
    assert(
      worksLine("provenance").obj.keys.toVector ==
        Vector(
          "schemaVersion",
          "sourceDataset",
          "sourceRecordId",
          "snapshot",
          "runId",
          "producer",
          "policyVersion",
          "derivedFrom"
        )
    )
  }

  test("the reproduction manifest records arguments, config, parameters, and input checksums") {
    SparkTestSupport.requireSparkRuntime(this)
    val r = readJson("_reports/reproduction-manifest.json")
    val core = readJson("_reports/run-manifest.json")
    assert(
      r("runId").str == core("runId").str && r("inputFingerprint").str == core(
        "inputFingerprint"
      ).str
    )
    assert(r("mainClass").str == CollaborationPipeline.MainClass)
    assert(r("arguments")("path-benchmarks").str == inputs._3.toString)
    val config = SparkTestSupport.resource("/config/spark-test-v1.conf")
    assert(r("config")("fileSha256").str == sha256(config))
    assert(r("config")("configDigest").str == Sha256.contentHash(settings.canonicalText))
    val lines = r("config")("settings").arr.map(_.str)
    Seq(
      "pathsMaxDepth=4",
      "pathsEstimateSeed=5",
      "temporalComparisons=2001-2002>2003-2004",
      "semanticMaxWorkSummaries=3"
    ).foreach(l => assert(lines.contains(l), l))
    assert(r("inputs")("pathBenchmarks")("sha256").str == sha256(inputs._3))
    assert(r("inputs")("pathBenchmarks")("pairs").num == 3)
    val files = r("inputs")("files").arr.map(_.str)
    assert(files.nonEmpty)
    files.foreach { line =>
      val Array(rel, bytes, sha) = line.split(' ')
      val p = if (rel.startsWith("export/")) inputs._1.resolve(rel) else inputs._2.resolve(rel)
      assert(sha == sha256(p) && bytes.toLong == Files.size(p), rel)
    }
    val manifestText = new String(
      Files.readAllBytes(java.nio.file.Paths.get(firstRun, "_reports", "input-manifest.txt")),
      StandardCharsets.UTF_8
    ).stripSuffix("\n")
    assert(Sha256.contentHash(manifestText) == r("inputs")("inputManifestDigest").str)
    assert(r("inputs")("inputManifestDigest").str == core("inputManifestDigest").str)
  }

  test("a malformed benchmark file fails the run before any output is written") {
    SparkTestSupport.requireSparkRuntime(this)
    firstRun
    val before = runDirs()
    val bad = root.resolve("bad-benchmarks.jsonl")
    Files.write(
      bad,
      s"""{"benchmarkId": "x", "sourceResearcherId": "$ann"}""".getBytes(StandardCharsets.UTF_8)
    )
    val e = intercept[IllegalArgumentException](
      CollaborationPipeline.run(
        SparkTestSupport.spark,
        args('c').copy(pathBenchmarks = bad.toString),
        settings,
        "2026-11-08T00:00:00Z"
      )
    )
    assert(e.getMessage.contains("fields must be exactly"))
    assert(runDirs() == before)
  }

  test("a zero-row ER decision table is valid input: every mention is its own researcher") {
    SparkTestSupport.requireSparkRuntime(this)
    firstRun
    val out = CollaborationPipeline.run(
      SparkTestSupport.spark,
      args('e').copy(erDecisions = zeroDecisionEr.toString),
      settings,
      "2026-11-08T00:00:00Z"
    )
    val s = summary(out)
    // Five dblp mentions (Ann twice, Bo twice, Cy once) and no ACCEPTED link: five researchers.
    assert(s("identity")("researchers").num == 5)
    assert(s("identity")("researchersMerged").num == 0)
    assert(s("inputs")("tables")("decisions")("rows").num == 0)
    assert(s("upstream")("erRunId").str == erRun)
    s("postWriteDangling").obj.foreach { case (k, v) => assert(v.num == 0, k) }
    val reasons = SparkTestSupport.spark.read
      .parquet(s"$out/preserved-mentions")
      .where("window = '2001-2004'")
      .count()
    assert(reasons == 5L)
  }

  test("a completely empty Hadoop export fails closed, naming the condition") {
    SparkTestSupport.requireSparkRuntime(this)
    firstRun
    val before = runDirs()
    val e = intercept[IllegalStateException](
      CollaborationPipeline.run(
        SparkTestSupport.spark,
        args('f').copy(hadoopExport = emptyExport.toString),
        settings,
        "2026-11-08T00:00:00Z"
      )
    )
    assert(e.getMessage.contains("holds no valid record in any table"), e.getMessage)
    assert(e.getMessage.contains("empty Hadoop export fails closed"), e.getMessage)
    assert(runDirs() == before)
  }

  // ---- WO-16-S3: no join may see one attribute ID on both sides (see FreshJoins).
  //
  // Apache Spark's Dataset.join deduplicates conflicting right-side attributes before it returns,
  // so the analyzed plan of an Apache run never shows the conflict that failed on EMR
  // 3.5.0-amzn-0. The tests below therefore check three things on one full pipeline run:
  //   1. every analyzed Join node has disjoint children (the EMR CheckAnalysis condition);
  //   2. every Join child in every analyzed plan is a fresh re-alias projection, so the inputs
  //      were disjoint before deduplication;
  //   3. every join made through FreshJoins had disjoint sides, including joins whose results are
  //      checkpointed. Static: no raw join call remains in modules/spark outside FreshJoins.
  // Plans come from a QueryExecutionListener, which also sees each checkpoint() action and so the
  // plan of every checkpointed frame before it is cut.

  final private class JoinAudit(
      val records: Seq[FreshJoins.JoinRecord],
      val plans: Seq[(String, LogicalPlan)]
  )

  private lazy val joinAudit: JoinAudit = {
    firstRun
    val spark = SparkTestSupport.spark
    val records = new ConcurrentLinkedQueue[FreshJoins.JoinRecord]()
    val plans = new ConcurrentLinkedQueue[(String, LogicalPlan)]()
    val listener = new QueryExecutionListener {
      override def onSuccess(funcName: String, qe: QueryExecution, durationNs: Long): Unit =
        plans.add((funcName, qe.analyzed))
      override def onFailure(funcName: String, qe: QueryExecution, exception: Exception): Unit =
        plans.add((funcName, qe.analyzed))
    }
    spark.listenerManager.register(listener)
    try
      FreshJoins.recording(r => { records.add(r); () }) {
        CollaborationPipeline.run(
          spark,
          args('d').copy(
            outputRoot = root.resolve("out-join-audit").toString,
            checkpointDir = root.resolve("checkpoints-join-audit").toString
          ),
          settings,
          "2026-11-08T00:00:00Z"
        )
      }
    finally {
      ListenerBusDrain.drain(spark.sparkContext, 120000L)
      spark.listenerManager.unregister(listener)
    }
    new JoinAudit(records.asScala.toVector, plans.asScala.toVector)
  }

  private def joins(plan: LogicalPlan): Seq[Join] = plan.collect { case j: Join => j }

  private def stripHint(p: LogicalPlan): LogicalPlan = p match {
    case ResolvedHint(child, _) => stripHint(child)
    case other                  => other
  }

  /** A projection that re-aliases every input column to itself (what FreshJoins.fresh builds). */
  private def isFresh(p: LogicalPlan): Boolean = stripHint(p) match {
    case Project(list, _) =>
      list.nonEmpty && list.forall {
        case a: Alias =>
          a.child.isInstanceOf[Attribute] && a.child.asInstanceOf[Attribute].name == a.name
        case _ => false
      }
    case _ => false
  }

  private def describe(j: Join): String = {
    def side(p: LogicalPlan) = {
      val hint = if (p.isInstanceOf[ResolvedHint]) "hinted " else ""
      hint + p.output.map(a => s"${a.name}#${a.exprId.id}").mkString("[", ", ", "]")
    }
    s"${j.joinType} join: left ${side(j.left)} right ${side(j.right)}"
  }

  /** The job 3 join that adds the window columns to the researcher stats (EMR attempt three). */
  private def isStatsWindowJoin(j: Join): Boolean =
    stripHint(j.right).output.map(_.name) == Seq(Windows.Label, Windows.Start, Windows.End) &&
      j.left.output.map(_.name).contains("weightedDegreeLong")

  test("join audit: every analyzed Join node has disjoint children") {
    SparkTestSupport.requireSparkRuntime(this)
    val all = joinAudit.plans.flatMap(p => joins(p._2))
    assert(all.nonEmpty)
    val bad = all.filter(j => j.left.outputSet.intersect(j.right.outputSet).nonEmpty)
    if (bad.nonEmpty) fail(bad.map(describe).distinct.mkString("\n"))
  }

  test("join audit: every Join child in every analyzed plan is a fresh re-alias projection") {
    SparkTestSupport.requireSparkRuntime(this)
    val all = joinAudit.plans.flatMap(p => joins(p._2).map(j => (p._1, j)))
    // The fixture reaches the join that failed on EMR in attempt three (through its checkpoint).
    assert(all.exists(x => isStatsWindowJoin(x._2)), "the job 3 window-columns join was not seen")
    val bad = all.filter(x => !isFresh(x._2.left) || !isFresh(x._2.right))
    val stats = bad.filter(x => isStatsWindowJoin(x._2))
    if (stats.nonEmpty)
      fail(
        "job 3 window-columns join (CollaborationStatsJob, broadcast windowCols) has an input " +
          "that is not re-aliased: " + stats
            .map(x => s"(${x._1}) ${describe(x._2)}")
            .distinct
            .mkString("\n")
      )
    if (bad.nonEmpty)
      fail(
        s"${bad.size} Join nodes with an input that is not re-aliased:\n" +
          bad.map(x => s"(${x._1}) ${describe(x._2)}").distinct.mkString("\n")
      )
  }

  test("join audit: every join through FreshJoins had disjoint sides, in every job") {
    SparkTestSupport.requireSparkRuntime(this)
    val records = joinAudit.records
    val stats = records.filter(r =>
      r.site.startsWith("CollaborationStatsJob.scala:") &&
        r.rightInput.map(_._1) == Seq(Windows.Label, Windows.Start, Windows.End) &&
        r.leftInput.map(_._1).contains("weightedDegreeLong")
    )
    if (stats.isEmpty)
      fail(
        "no FreshJoins join recorded for the job 3 window-columns join (CollaborationStatsJob, " +
          "broadcast windowCols); recorded sites: " + records
            .map(_.site)
            .distinct
            .sorted
            .mkString(", ")
      )
    // Non-vacuous: some joins of this run had inputs sharing an attribute ID before re-aliasing.
    val sharedBefore = records.filter { r =>
      val leftIds = r.leftInput.map(_._2).toSet
      r.rightInput.exists(a => leftIds.contains(a._2))
    }
    assert(sharedBefore.nonEmpty, "no join input pair shared an attribute ID before re-aliasing")
    info(
      s"${records.size} joins recorded, ${sharedBefore.size} with inputs sharing an ID before " +
        "re-aliasing, at: " + sharedBefore.map(_.site).distinct.sorted.mkString(", ")
    )
    val bad = records.filter { r =>
      val leftIds = r.leftJoined.map(_._2).toSet
      r.rightJoined.exists(a => leftIds.contains(a._2))
    }
    if (bad.nonEmpty) fail(bad.mkString("\n"))
    // Every source file that joins through FreshJoins is exercised by this run.
    val recordedFiles = records.map(_.site.takeWhile(_ != ':')).toSet
    val callingFiles = mainSources
      .filter(_._2.contains("Fresh"))
      .map(_._1.getFileName.toString)
      .filterNot(_ == "FreshJoins.scala")
      .toSet
    assert(callingFiles.nonEmpty)
    assert((callingFiles -- recordedFiles).isEmpty, (callingFiles -- recordedFiles).toSeq.sorted)
  }

  /** Every main Scala source of modules/spark, with its text. */
  private lazy val mainSources: Seq[(Path, String)] = {
    val dir = Seq("src/main/scala", "modules/spark/src/main/scala")
      .map(Paths.get(_))
      .find(Files.isDirectory(_))
      .getOrElse(
        fail("modules/spark/src/main/scala not found from " + Paths.get("").toAbsolutePath)
      )
    Files
      .walk(dir)
      .iterator()
      .asScala
      .filter(_.toString.endsWith(".scala"))
      .toVector
      .sortBy(_.toString)
      .map(p => (p, new String(Files.readAllBytes(p), StandardCharsets.UTF_8)))
  }

  test("join audit: no raw join call remains in modules/spark outside FreshJoins") {
    val raw = """\.(join|crossJoin|joinWith)\(""".r
    val found = for {
      (p, text) <- mainSources if p.getFileName.toString != "FreshJoins.scala"
      (line, n) <- text.split("\n").zipWithIndex if raw.findFirstIn(line).isDefined
    } yield s"${p.getFileName}:${n + 1}: ${line.trim}"
    if (found.nonEmpty) fail(s"${found.size} raw join calls:\n" + found.mkString("\n"))
  }
}
