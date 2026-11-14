package scholarchain.tests.adversarial.empty

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.collection.JavaConverters._

import scholarchain.core._
import scholarchain.spark.SparkJobSettings
import scholarchain.spark.jobs.{CollaborationPipeline, PipelineArgs}
import scholarchain.sparkfixtures.{FixtureSpark, SparkFixtureSuite}

/**
 * Phase 11, category 7 (empty Hadoop pair input, end to end), test-engineer.
 *
 * Requirement R-EMPTY-E2E (spec: "empty and disconnected graphs ... outputs and load manifests must
 * be well-formed"): jobs 1 to 11 through `CollaborationPipeline.run` on a Hadoop J09 export whose
 * `pair-candidates` table is present but empty (every work has one author), with one configured
 * window (2003-2004) that holds no work at all. The run must finish; every empty table must be
 * described with 0 rows and no files; every load manifest must decode and validate through the core
 * `LoadManifest` contract; post-write dangling counts must be 0.
 *
 * Inputs (all synthetic, built with the core contracts like the module PipelineSpec):
 * {{{
 *   conf/e/S01 2001 Ann Lee      conf/e/S02 2002 Bo Chen      conf/e/S03 2001 Ann Lee
 * }}}
 * Windows 2001-2002 and 2003-2004, comparison 2001-2002 > 2003-2004. Pair candidates: an empty part
 * file. Variant 1: one ACCEPTED decision Ann(S01) ~ Ann(S03), so 2 researchers. Variant 2: the ER
 * run produced zero decisions (an empty part file and a valid ER summary), so 3 researchers.
 * Benchmark Ann -> Bo: UNREACHABLE in 2001-2002, ENDPOINT_NOT_IN_WINDOW in 2003-2004.
 */
class EmptyPairInputPipelineSpec extends SparkFixtureSuite {

  private lazy val root: Path =
    Files.createTempDirectory(FixtureSpark.workDir, "adversarial-empty-pairs")

  private val snapshot = "adv-empty-snapshot"
  private val policy = "adv-er-policy"
  private val Zero = "sha256:" + "0" * 64
  private def runIdOf(stage: String, nonce: Char): String =
    RunId.of(stage, "adv-code", Zero, Zero, nonce.toString * 32).fold(e => sys.error(e), x => x)
  private lazy val hadoopRun = runIdOf("hadoop.adv", '1')
  private lazy val erRun = runIdOf("er.adv", '2')

  private def get[A](e: Either[String, A]): A = e.fold(r => sys.error(r), x => x)

  private def prov(id: String, producer: String, run: String) =
    Provenance(
      SchemaVersions.Provenance.current,
      SourceType.Dblp,
      id,
      snapshot,
      run,
      producer,
      Some("p"),
      Vector.empty
    )

  private val workSpecs =
    Seq(
      ("conf/e/S01", 2001, "Ann Lee"),
      ("conf/e/S02", 2002, "Bo Chen"),
      ("conf/e/S03", 2001, "Ann Lee")
    )

  private def mentionId(key: String) = get(MentionId.of(SourceType.Dblp, key, 1))
  private def workId(key: String) = get(WorkId.of(WorkIdNamespace.DblpKey, key))

  private lazy val works: Seq[WorkRecord] = workSpecs.map { case (key, year, name) =>
    val p = prov(key, "hadoop.j01-dblp-extract", hadoopRun)
    val m = AuthorMention(
      SchemaVersions.AuthorMention.current,
      mentionId(key),
      workId(key),
      SourceType.Dblp,
      key,
      1,
      name,
      name.toLowerCase,
      None,
      None,
      p
    )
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
      None,
      None,
      None,
      Vector(m),
      None,
      p
    )
  }

  private def write(dir: Path, lines: Seq[String]): Unit = {
    Files.createDirectories(dir)
    val text = if (lines.isEmpty) "" else lines.mkString("\n") + "\n"
    Files.write(dir.resolve("part-00000.jsonl"), text.getBytes(StandardCharsets.UTF_8))
  }

  private def writeText(p: Path, text: String): Unit = {
    Files.createDirectories(p.getParent)
    Files.write(p, text.getBytes(StandardCharsets.UTF_8))
  }

  /**
   * The Hadoop J09 export: empty pair-candidates, venues, topics, institutions; no affiliations.
   */
  private lazy val exportDir: Path = {
    val ex = root.resolve("j09")
    write(ex.resolve("export/works/source=dblp"), works.map(w => Wire.encode(w)))
    write(
      ex.resolve("export/author-mentions/source=dblp"),
      works.flatMap(_.authors).map(m => Wire.encode(m))
    )
    write(
      ex.resolve("export/author-paper/year=all"),
      works.map(w =>
        Wire.encode(
          AuthorPaperRecord(
            SchemaVersions.AuthorPaperRecord.current,
            w.authors.head.mentionId,
            w.workId,
            SourceType.Dblp,
            w.sourceRecordId,
            1,
            w.year,
            prov(w.sourceRecordId, "hadoop.j07-publication-team", hadoopRun)
          )
        )
      )
    )
    write(ex.resolve("export/pair-candidates/year=all"), Seq.empty)
    write(ex.resolve("export/venues/namespace=dblp-venue"), Seq.empty)
    write(ex.resolve("export/topics/namespace=openalex-topic"), Seq.empty)
    write(ex.resolve("export/institutions/namespace=ror"), Seq.empty)
    writeText(
      ex.resolve("_reports/export-manifest.json"),
      ujson.write(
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
              "records" -> 0,
              "derivedFrom" -> "source-extras"
            )
          )
        )
      )
    )
    ex
  }

  private def decision(s: String, t: String) =
    MatchDecision(
      SchemaVersions.MatchDecision.current,
      get(MatchDecisionId.of(s, t, policy, erRun)),
      s,
      t,
      Map("er.score" -> 0.9),
      Vector("probabilistic.score"),
      MatchOutcome.Accepted,
      0.9,
      Vector("TEST"),
      policy,
      None,
      None,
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

  private def erDir(name: String, decisions: Seq[MatchDecision]): Path = {
    val er = root.resolve(name)
    write(er.resolve("decisions/kind=mention/outcome=ACCEPTED"), decisions.map(d => Wire.encode(d)))
    writeText(
      er.resolve("_reports/summary.json"),
      s"""{"runId": "$erRun", "policyVersion": "$policy"}"""
    )
    er
  }

  private val config: String =
    s"""scholarchain {
       |  config-version = 1
       |  environment = "test"
       |  aws.region = "test-region-placeholder"
       |  graph {
       |    windows = ["2001-2002", "2003-2004"]
       |    coauthor-policy-version = "adv-coauthor-policy"
       |    bridge {
       |      measure = "${SparkJobSettings.SupportedBridgeMeasure}"
       |      sample-size = 10
       |      seed = 7
       |    }
       |  }
       |  spark {
       |    shuffle-partitions = 2
       |    output-partitions = 1
       |    max-representative-work-ids = 2
       |    max-responsible-work-ids = 2
       |    checkpoint-interval = 2
       |    quantile-accuracy = 10000
       |    components.max-iterations = 20
       |    communities {
       |      max-iterations = 50
       |      seed = 11
       |      update-probability = 0.5
       |    }
       |    kcore.max-iterations = 20
       |    paths {
       |      max-depth = 4
       |      max-benchmark-pairs = 10
       |      estimate {
       |        sample-size = 3
       |        seed = 5
       |        max-depth = 10
       |        effective-diameter-quantile = 0.9
       |      }
       |    }
       |    temporal.comparisons = ["2001-2002>2003-2004"]
       |    semantic {
       |      max-coauthors-per-profile = 2
       |      max-members-per-community = 2
       |      min-community-size = 2
       |      max-work-summaries = 3
       |    }
       |    identity {
       |      accepted-er-policy-version = "$policy"
       |      max-iterations = 20
       |    }
       |    identity-export {
       |      max-external-ids = 2
       |      max-reason-codes = 2
       |      max-affiliation-institutions = 2
       |      max-affiliation-raw-strings = 2
       |    }
       |    rankings.top-k = 2
       |  }
       |}
       |""".stripMargin

  private lazy val configPath: Path = {
    val p = root.resolve("adv-empty.conf")
    writeText(p, config)
    p
  }

  private lazy val settings: SparkJobSettings =
    SparkJobSettings
      .load(configPath.toString, Map.empty)
      .fold(e => throw new IllegalStateException(e.mkString("; ")), x => x)

  private val identityPolicy = s"$policy+${SparkJobSettings.IdentityClusterVersion}"
  private def researcher(anchor: String) = get(ResearcherId.identity(identityPolicy, anchor))
  private lazy val ann = researcher(Seq(mentionId("conf/e/S01"), mentionId("conf/e/S03")).min)
  private lazy val bo = researcher(mentionId("conf/e/S02"))

  private lazy val benchmarks: Path = {
    val p = root.resolve("benchmarks.jsonl")
    writeText(
      p,
      ujson.write(
        ujson.Obj(
          "benchmarkId" -> "ann-bo",
          "sourceResearcherId" -> ann,
          "targetResearcherId" -> bo
        )
      ) + "\n"
    )
    p
  }

  private def runPipeline(er: Path, out: String, nonce: Char): String =
    CollaborationPipeline.run(
      FixtureSpark.spark,
      PipelineArgs(
        configPath.toString,
        exportDir.toString,
        er.toString,
        root.resolve(out).toString,
        root.resolve(s"$out-checkpoints").toString,
        benchmarks.toString,
        nonce.toString * 32,
        "adv-code",
        snapshot,
        None
      ),
      settings,
      "2026-11-13T00:00:00Z"
    )

  private lazy val run1: String =
    runPipeline(
      erDir("er-one", Seq(decision(mentionId("conf/e/S01"), mentionId("conf/e/S03")))),
      "out1",
      'a'
    )

  private def readJson(run: String, rel: String): ujson.Value =
    ujson.read(new String(Files.readAllBytes(Paths.get(run, rel)), StandardCharsets.UTF_8))

  private val targets = Seq("neptune", "dynamodb", "s3-vectors", "s3")

  fixtureTest("R-EMPTY-E2E: an empty pair table runs jobs 1 to 11 and reports zero edges") {
    val out = run1
    val s = readJson(out, "_reports/summary.json")
    assert(s("identity")("researchers").num == 2.0)
    s("postWriteDangling").obj.foreach { case (k, v) => assert(v.num == 0.0, k) }
    s("contractChecks").obj.foreach { case (t, r) => assert(r("invalid").num == 0.0, t) }
    assert(s("contractChecks")("coauthor-edges")("checked").num == 0.0)
    val g = s("graphAnalytics")("perWindow")
    assert(g("2001-2002")("components")("researchers").num == 2.0)
    assert(g("2001-2002")("components")("componentCount").num == 2.0)
    assert(g("2001-2002")("components")("singletonResearchers").num == 2.0)
    assert(g("2001-2002")("coreness")("maxCoreness").num == 0.0)
    assert(g("2003-2004")("components")("researchers").num == 0.0)
    assert(g("2003-2004")("components")("largestComponentFraction").isNull)
    val spark = FixtureSpark.spark
    val q = spark.read
      .parquet(s"$out/path-queries")
      .collect()
      .map(r => r.getAs[String]("window") -> r.getAs[String]("status"))
      .toMap
    assert(q == Map("2001-2002" -> "UNREACHABLE", "2003-2004" -> "ENDPOINT_NOT_IN_WINDOW"))
  }

  fixtureTest(
    "R-EMPTY-E2E: every load manifest is a valid core LoadManifest; empty tables 0 rows"
  ) {
    val out = run1
    val ms = targets.map { t =>
      val text =
        new String(
          Files.readAllBytes(Paths.get(out, "_reports", "load-manifests", s"$t.json")),
          StandardCharsets.UTF_8
        )
      t -> Wire.decode[LoadManifest](text).fold(e => fail(s"$t: $e"), x => x)
    }.toMap
    ms.foreach { case (t, m) => assert(m.target.wire == t && m.tables.nonEmpty, t) }
    val tables = ms("s3").tables.map(x => x.table -> x).toMap
    assert(tables.keySet == CollaborationPipeline.AllTableKeys.map(_._1).toSet)
    Seq(
      "coauthor-edges",
      "coauthor-edge-support",
      "dropped-self-pairs",
      "cross-community-edges",
      "path-evidence",
      "path-length-estimates"
    ).foreach { t =>
      val x = tables(t)
      assert(x.rows == 0L && x.rowsByWindow.isEmpty, t)
      assert(x.fileCount == 0L && x.files.isEmpty && x.bytes == 0L, t)
      assert(x.duplicateKeys == 0L && x.columns.nonEmpty, s"$t keeps its schema")
      assert(x.jsonLines.exists(j => j.rows == 0L && j.files.isEmpty), t)
    }
    assert(tables("researchers").rowsByWindow == Map("2001-2002" -> 2L))
    assert(tables("researcher-collaboration-stats").rowsByWindow == Map("2001-2002" -> 2L))
    assert(tables("researcher-components").rowsByWindow == Map("2001-2002" -> 2L))
    assert(tables("path-queries").rowsByWindow == Map("2001-2002" -> 1L, "2003-2004" -> 1L))
    tables.values.foreach { x =>
      assert(x.fileCount == x.files.size.toLong, x.table)
      x.files.foreach(f => assert(Files.isRegularFile(Paths.get(out, f.path)), f.path))
      assert(x.rows == x.rowsByWindow.values.sum, x.table)
    }
    val runManifest =
      new String(
        Files.readAllBytes(Paths.get(out, "_reports", "run-manifest.json")),
        StandardCharsets.UTF_8
      )
    assert(Wire.decode[RunManifest](runManifest.trim).isRight)
  }

  fixtureTest("R-EMPTY-E2E: stats rows of the empty-pair run are zero-valued, not missing") {
    val spark = FixtureSpark.spark
    val stats = spark.read
      .parquet(s"$run1/researcher-collaboration-stats")
      .collect()
      .map(r => r.getAs[String]("researcherId") -> r)
      .toMap
    assert(stats.keySet == Set(ann, bo))
    val a = stats(ann)
    assert(a.getAs[Long]("publicationCount") == 2L && a.getAs[Long]("distinctCoauthorCount") == 0L)
    assert(
      a.getAs[Double]("weightedDegree") == 0.0 && a.getAs[Long]("totalCoauthorOccurrences") == 0L
    )
    val dirs =
      Files.list(Paths.get(run1, "coauthor-edges")).iterator().asScala.map(_.getFileName.toString)
    assert(!dirs.exists(_.startsWith("window=")), "no phantom edge partition")
  }

  /**
   * An ER run over a dataset where no block holds two mentions writes zero decisions and a valid
   * summary. Nothing can then contradict the summary's run ID, so the Spark run should proceed with
   * every mention a singleton (3 researchers), exactly like an empty pair table.
   */
  fixtureTest("R-EMPTY-E2E: zero ER decisions (an empty decision table) is a valid input") {
    val out = runPipeline(erDir("er-zero", Seq.empty), "out2", 'b')
    val s = readJson(out, "_reports/summary.json")
    assert(s("identity")("researchers").num == 3.0)
    s("postWriteDangling").obj.foreach { case (k, v) => assert(v.num == 0.0, k) }
  }
}
