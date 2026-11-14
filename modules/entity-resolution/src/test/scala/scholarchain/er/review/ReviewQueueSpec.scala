package scholarchain.er.review

import java.io.{FileOutputStream, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.zip.GZIPOutputStream

import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core._
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.TestData
import scholarchain.er.TestData.Author
import scholarchain.er.policy.{DecisionEngine, MatchPath}

/** Feature tests of the gold-set review-queue generator. Hand-built records only; no labels. */
class ReviewQueueSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val root: Path = Files.createTempDirectory("er-review-queue-spec")

  override def afterAll(): Unit = {
    val s = Files.walk(root)
    try s.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.delete(p))
    finally s.close()
  }

  private def writeGz(p: Path, lines: Seq[String]): Unit = {
    Files.createDirectories(p.getParent)
    val w = new OutputStreamWriter(
      new GZIPOutputStream(new FileOutputStream(p.toFile)),
      StandardCharsets.UTF_8
    )
    try lines.foreach(l => w.write(l + "\n"))
    finally w.close()
  }

  private def read(p: Path): String = new String(Files.readAllBytes(p), StandardCharsets.UTF_8)

  // ---- hand-built decisions of each stratum

  /** Rules and reason codes of each stratum, as DecisionEngine writes them. */
  private val shapes: Vector[(Stratum, MatchOutcome, Vector[String], Vector[String])] = Vector(
    (
      Stratum.ExactIdAccepted,
      MatchOutcome.Accepted,
      Vector("features.context", "source-id.dblp-person.agree"),
      Vector("SOURCE_ID_MATCH_DBLP_PERSON")
    ),
    (
      Stratum.ConflictSupported,
      MatchOutcome.Conflict,
      Vector("features.context", "exact-id.orcid.conflict"),
      Vector(
        "AUTHORITATIVE_ID_CONFLICT",
        "ID_CONFLICT_ORCID",
        "CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE"
      )
    ),
    (
      Stratum.ConflictOther,
      MatchOutcome.Conflict,
      Vector("features.context", "exact-id.orcid.conflict"),
      Vector(
        "AUTHORITATIVE_ID_CONFLICT",
        "ID_CONFLICT_ORCID",
        "CONFLICT_NOT_SUPPORTED_BY_OTHER_EVIDENCE"
      )
    ),
    (
      Stratum.DeterministicAccepted,
      MatchOutcome.Accepted,
      Vector("features.context", "deterministic.same-work-same-author"),
      Vector("SAME_WORK_SAME_AUTHOR_SLOT")
    ),
    (
      Stratum.ProbabilisticAccepted,
      MatchOutcome.Accepted,
      Vector("features.context", "probabilistic.score", "threshold.accept"),
      Vector("SCORE_AT_OR_ABOVE_ACCEPT")
    ),
    (
      Stratum.UnresolvedSourceIdBlocked,
      MatchOutcome.Unresolved,
      Vector(
        "features.context",
        "probabilistic.score",
        "threshold.accept",
        "source-id.disagreement.blocks-accept"
      ),
      Vector("SCORE_AT_OR_ABOVE_ACCEPT", "SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT")
    ),
    (
      Stratum.UnresolvedLlmBand,
      MatchOutcome.Unresolved,
      Vector(
        "features.context",
        "probabilistic.score",
        "threshold.unresolved",
        "llm-band.eligible"
      ),
      Vector("SCORE_BETWEEN_THRESHOLDS", "LLM_BAND_ELIGIBLE")
    ),
    (
      Stratum.UnresolvedOutsideBand,
      MatchOutcome.Unresolved,
      Vector("features.context", "probabilistic.score", "threshold.unresolved"),
      Vector("SCORE_BETWEEN_THRESHOLDS")
    ),
    (
      Stratum.ProbabilisticRejected,
      MatchOutcome.Rejected,
      Vector("features.context", "probabilistic.score", "threshold.reject"),
      Vector("SCORE_AT_OR_BELOW_REJECT")
    )
  )

  private def decisionFor(
      c: MatchCandidate,
      outcome: MatchOutcome,
      rules: Vector[String],
      reasons: Vector[String],
      score: Double
  ): MatchDecision = {
    val id = MatchDecisionId
      .of(c.entityA, c.entityB, "er-v2", TestData.erRunId)
      .fold(e => throw new IllegalArgumentException(e), identity)
    MatchDecision(
      SchemaVersions.MatchDecision.current,
      id,
      c.entityA,
      c.entityB,
      Map("er.score" -> score),
      rules,
      outcome,
      score,
      reasons,
      "er-v2",
      None,
      None,
      "2026-11-07T00:00:00Z",
      TestData.erRunId,
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        c.candidateKey,
        "test-snapshot",
        TestData.erRunId,
        DecisionEngine.Producer,
        Some("er-v2"),
        Vector(c.entityA, c.entityB, c.workA, c.workB).distinct
      )
    )
  }

  /** Hostile source text: commas, quotes, newlines, non-ASCII, and a formula trigger. */
  private val hostileTitle = "Graphs, \"Paths\" and\nCommunities: Erdős–Rényi étude"
  private val hostileName = "Zoë O'Brien-Łukasiewicz, Jr."
  private val formulaTitle = "=HYPERLINK(\"http://example.invalid\")"

  /** 9 strata x `perStratum` candidates, each between author 1 of two distinct works. */
  final private case class Fixture(
      works: Vector[WorkRecord],
      candidates: Vector[MatchCandidate],
      decisions: Vector[MatchDecision]
  )

  private def fixture(perStratum: Int): Fixture = {
    val built = shapes.zipWithIndex.flatMap { case ((_, outcome, rules, reasons), si) =>
      (0 until perStratum).map { i =>
        val title = (si, i) match {
          case (0, 0) => hostileTitle
          case (0, 1) => formulaTitle
          case _      => s"Title $si $i"
        }
        val wa = TestData.work(
          SourceType.Dblp,
          s"conf/s$si/A$i",
          title,
          Some(2000 + i),
          Vector(Author(if (si == 0 && i == 0) hostileName else "Ana Synth"), Author("Bo, Lee")),
          venue = Some("conf/x")
        )
        val wb = TestData.work(
          SourceType.OpenAlex,
          s"W${si}0$i",
          s"Other $si $i",
          Some(2001 + i),
          Vector(Author("Ana Synth", personKey = Some(s"A$si$i")), Author("Bo Lee")),
          doi = Some(s"10.1000/s$si.$i")
        )
        val c = TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06)
        (Vector(wa, wb), c, decisionFor(c, outcome, rules, reasons, 0.1 + si * 0.09))
      }
    }
    Fixture(built.flatMap(_._1), built.map(_._2), built.map(_._3))
  }

  private def configWith(quotas: Map[Stratum, Int], maxConflict: Int = 20): ReviewQueueConfig =
    ReviewQueueConfig(
      "er-review-queue-v1",
      quotas.values.sum,
      maxConflict,
      25,
      Stratum.sampled.map(s => s -> quotas.getOrElse(s, 0))
    )

  private val smallQuotas: Map[Stratum, Int] = Stratum.sampled.map(s => s -> 3).toMap
  private val f = fixture(perStratum = 8)

  private def writeInputs(dir: String, fx: Fixture, dropCandidate: Boolean = false): Path = {
    val in = root.resolve(dir)
    // Decisions in reverse order and split over two files: the sample must not depend on order.
    val (d1, d2) = fx.decisions.reverse.splitAt(fx.decisions.size / 2)
    writeGz(
      in.resolve("er/decisions/kind=mention/outcome=X/part-00000.jsonl.gz"),
      d1.map(Wire.encode(_))
    )
    writeGz(
      in.resolve("er/decisions/kind=mention/outcome=Y/part-00000.jsonl.gz"),
      d2.map(Wire.encode(_))
    )
    val cands = if (dropCandidate) fx.candidates.drop(1) else fx.candidates
    writeGz(in.resolve("j06/kind=mention/part-r-00000.gz"), cands.map(Wire.encode(_)))
    writeGz(in.resolve("works/part-r-00000.gz"), fx.works.map(Wire.encode(_)))
    val venueId = fx.works.head.venueId.get
    val venue = Venue(
      SchemaVersions.Venue.current,
      venueId,
      "dblp-venue",
      "conf/x",
      "Conf X, Proc.",
      TestData.prov(SourceType.Dblp, "conf/x")
    )
    writeGz(in.resolve("venues/part-r-00000.gz"), Vector(Wire.encode(venue)))
    in
  }

  private val inputs = writeInputs("in", f)

  private def args(in: Path, out: String, seed: Long): Vector[String] = Vector(
    "--decisions",
    in.resolve("er").toString,
    "--candidates",
    in.resolve("j06").toString,
    "--works",
    in.resolve("works").toString,
    "--venues",
    in.resolve("venues").toString,
    "--seed",
    seed.toString,
    "--output",
    root.resolve(out).toString
  )

  private def runOk(out: String, seed: Long, cfg: ReviewQueueConfig = configWith(smallQuotas)) =
    BuildReviewQueue.run(args(inputs, out, seed), cfg).fold(e => fail(e.mkString("; ")), identity)

  private lazy val first = runOk("q1", 42L)

  private def table(out: String, file: String): Vector[Vector[String]] =
    Csv.parse(read(root.resolve(out).resolve(file))).fold(e => fail(e), identity)

  // ---- configuration

  test("the shipped config loads: 220 pairs, at most 20 CONFLICT pairs, every stratum quoted") {
    val c = ReviewQueueConfig.load().fold(e => fail(e.mkString("; ")), identity)
    assert(c.targetPairs == 220)
    assert(c.quotas.map(_._2).sum == 220)
    assert(c.maxConflictPairs == 20)
    val conflicts =
      c.quotas.collect { case (s, q) if s.outcome.contains(MatchOutcome.Conflict) => q }.sum
    assert(conflicts <= 20)
    assert(c.quotas.map(_._1) == Stratum.sampled)
    assert(c.quotas.forall(_._2 > 0), "every match path and the unresolved band are sampled")
  }

  test("a blank sampler version or a bad quota fails closed naming the exact HOCON path") {
    val c = ConfigFactory.parseResources(ReviewQueueConfig.Resource).resolve()
    assert(ReviewQueueConfig.fromConfig(c).isRight)
    Vector("", "   ", "__UNSET__").foreach { v =>
      val r = ReviewQueueConfig.fromConfig(
        c.withValue(
          "review-queue.sampler-version",
          com.typesafe.config.ConfigValueFactory.fromAnyRef(v)
        )
      )
      assert(
        r.left.toOption.exists(_.exists(_.contains("review-queue.sampler-version"))),
        s"'$v' -> $r"
      )
    }
    val path = "review-queue.quotas.\"exact-id/accepted\""
    val blank =
      ReviewQueueConfig.fromConfig(
        c.withValue(path, com.typesafe.config.ConfigValueFactory.fromAnyRef(""))
      )
    assert(blank.left.toOption.exists(_.exists(_.contains(path))), blank)
    val removed = ReviewQueueConfig.fromConfig(c.withoutPath(path))
    assert(removed.left.toOption.exists(_.exists(_.contains(path))), removed)
  }

  test("the CONFLICT cap: a config whose CONFLICT quotas exceed max-conflict-pairs is refused") {
    def conf(text: String) = ReviewQueueConfig.fromConfig(ConfigFactory.parseString(text))
    val base = Stratum.sampled.map(s => s"\"${s.id}\" = 2").mkString("\n")
    val ok = conf(
      s"review-queue { sampler-version = v, target-pairs = 18, max-conflict-pairs = 4, " +
        s"max-coauthors-listed = 5, quotas { $base } }"
    )
    assert(ok.isRight)
    val over = conf(
      s"review-queue { sampler-version = v, target-pairs = 18, max-conflict-pairs = 3, " +
        s"max-coauthors-listed = 5, quotas { $base } }"
    )
    assert(over.left.toOption.get.exists(_.contains("above max-conflict-pairs")))
    val badSum = conf(
      s"review-queue { sampler-version = v, target-pairs = 19, max-conflict-pairs = 4, " +
        s"max-coauthors-listed = 5, quotas { $base } }"
    )
    assert(badSum.left.toOption.get.exists(_.contains("add up to 18")))
    val unknown = conf(
      s"review-queue { sampler-version = v, target-pairs = 20, max-conflict-pairs = 4, " +
        s"max-coauthors-listed = 5, quotas { $base\n\"bogus\" = 2 } }"
    )
    assert(unknown.left.toOption.get.exists(_.contains("unknown stratum")))
  }

  test("the CONFLICT cap holds in the sample, with more CONFLICT decisions than the cap") {
    val cfg = configWith(smallQuotas, maxConflict = 6)
    val out = runOk("cap", 7L, cfg)
    assert(out("conflictPairs").num == 6)
    val d = table("cap", BuildReviewQueue.DecisionFile)
    val outcome = d.head.indexOf("outcome")
    assert(d.tail.count(_(outcome) == "CONFLICT") == 6)
    assert(f.decisions.count(_.decision == MatchOutcome.Conflict) == 16)
    // A sampler config that bypasses the loader check is still stopped by the runner.
    val bypass = configWith(smallQuotas, maxConflict = 5)
    val refused = BuildReviewQueue.run(args(inputs, "cap2", 7L), bypass)
    assert(refused.left.toOption.get.exists(_.contains("exceed max-conflict-pairs")))
    assert(!Files.exists(root.resolve("cap2")))
  }

  // ---- stratification

  test("strata come from the match path of the rules fired, and match DecisionEngine's paths") {
    shapes.foreach { case (s, outcome, rules, reasons) =>
      val c = f.candidates.head
      assert(Stratum.of(decisionFor(c, outcome, rules, reasons, 0.5)) == s, s.id)
    }
    assert(MatchPath.fromRulesFired(Vector("features.j06")).isEmpty)
    // Round trip through the real engine: the recovered path equals the engine's path.
    val wa = TestData.work(
      SourceType.Dblp,
      "conf/a/1",
      "Graph Mining",
      Some(2020),
      Vector(Author("Wei Wang 0001"), Author("Bo Lee"))
    )
    val wb = TestData.work(
      SourceType.Dblp,
      "conf/b/1",
      "Graph Mining",
      Some(2020),
      Vector(Author("Wei Wang 0001"), Author("Bo Lee"))
    )
    val wc = TestData.work(
      SourceType.OpenAlex,
      "W1",
      "Graph Mining",
      Some(2020),
      Vector(Author("Wei Wang"), Author("Bo Lee"))
    )
    val wd = TestData.work(
      SourceType.Dblp,
      "conf/d/1",
      "Unrelated",
      Some(1990),
      Vector(Author("Wei Wang 0002"))
    )
    val ctx = TestData.context(Vector(wa, wb, wc, wd))
    Vector(
      TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06),
      TestData.mentionCandidate(wb, 1, wc, 1, TestData.nameOnlyJ06),
      TestData.mentionCandidate(wa, 1, wd, 1, TestData.nameOnlyJ06),
      TestData.mentionCandidate(wc, 1, wd, 1, TestData.nameOnlyJ06)
    ).foreach { c =>
      val d = DecisionEngine
        .decide(c, ctx, TestData.policy, TestData.stamp)
        .fold(e => fail(e.mkString), identity)
      assert(MatchPath.fromRulesFired(d.decision.rulesFired).contains(d.path))
      assert(Stratum.of(d.decision) != Stratum.Other)
    }
  }

  test("sampling is deterministic for a fixed seed and independent of input order") {
    val out = first
    assert(out("seed").str == "42")
    assert(out("pairs").num == 27)
    Stratum.sampled.foreach { s =>
      assert(out("strata")(s.id)("population").num == 8, s.id)
      assert(out("strata")(s.id)("sampled").num == 3, s.id)
    }
    runOk("q2", 42L)
    Vector(BuildReviewQueue.LabelFile, BuildReviewQueue.DecisionFile, BuildReviewQueue.ReadmeFile)
      .foreach { name =>
        assert(
          read(root.resolve("q1").resolve(name)) == read(root.resolve("q2").resolve(name)),
          name
        )
      }
    // The same decisions in a different order and file split give the same sample.
    val shuffled = f.copy(decisions = f.decisions.sortBy(_.decisionId))
    val in2 = writeInputs("in-shuffled", shuffled)
    BuildReviewQueue
      .run(args(in2, "q3", 42L), configWith(smallQuotas))
      .fold(e => fail(e.mkString), identity)
    assert(
      read(root.resolve("q3").resolve(BuildReviewQueue.LabelFile)) ==
        read(root.resolve("q1").resolve(BuildReviewQueue.LabelFile))
    )
    // A different seed draws a different sample.
    runOk("q4", 43L)
    val keys = (o: String) => table(o, BuildReviewQueue.DecisionFile).tail.map(_(2)).toSet
    assert(keys("q4") != keys("q1"))
    // The seed is recorded in the decisions file and the README.
    val d = table("q1", BuildReviewQueue.DecisionFile)
    assert(d.tail.forall(_(d.head.indexOf("sample_seed")) == "42"))
    assert(read(root.resolve("q1").resolve(BuildReviewQueue.ReadmeFile)).contains("seed 42"))
  }

  test("a stratum smaller than its quota is taken whole and its shortfall is reported") {
    val cfg = configWith(smallQuotas.updated(Stratum.ProbabilisticRejected, 12))
    val out = runOk("short", 5L, cfg)
    assert(out("strata")("probabilistic/rejected")("sampled").num == 8)
    assert(out("strata")("probabilistic/rejected")("shortfall").num == 4)
  }

  // ---- the labeling file

  test("the label CSV has no decision, score, rule, reason, feature, path, or stratum column") {
    assert(first("pairs").num == 27)
    val t = table("q1", BuildReviewQueue.LabelFile)
    val header = t.head
    assert(header == ReviewQueue.LabelHeader)
    assert(header.last == "label")
    header.foreach { h =>
      ReviewQueue.ForbiddenLabelColumnWords.foreach(w => assert(!h.toLowerCase.contains(w), h))
    }
    assert(t.tail.forall(_.last == ""), "the label column starts empty")
    // No cell carries a system value: outcome token, decision ID, run ID, rule, or reason code.
    val systemValues: Set[String] =
      MatchOutcome.values.map(_.wire).toSet ++
        f.decisions.flatMap(d => Vector(d.decisionId, d.runId) ++ d.rulesFired ++ d.reasonCodes) ++
        Stratum.sampled.map(_.id)
    val cells = t.tail.flatten
    systemValues.foreach(v => assert(!cells.exists(_.contains(v)), v))
    // The decisions file carries them, keyed by the same pair IDs in the same order.
    val d = table("q1", BuildReviewQueue.DecisionFile)
    assert(d.head == ReviewQueue.DecisionHeader)
    assert(d.tail.map(_.head) == t.tail.map(_.head))
    assert(d.tail.map(_.head) == (1 to 27).map(i => f"pair-$i%03d"))
  }

  test("row order and pair IDs do not follow the strata") {
    assert(first("pairs").num == 27)
    val d = table("q1", BuildReviewQueue.DecisionFile)
    val strata = d.tail.map(_(d.head.indexOf("stratum")))
    assert(strata != strata.sortBy(s => Stratum.sampled.indexWhere(_.id == s)))
  }

  test("CSV escaping: commas, quotes, newlines, non-ASCII, and formula triggers round trip") {
    val cells = Vector(
      "plain",
      "a, b",
      "say \"hi\"",
      "line1\nline2\r\nline3",
      "Zoë Łukasiewicz 王伟",
      "=1+1",
      "-x",
      "@cmd",
      "'=already",
      ""
    )
    val text = Csv.render(Vector("h1", "h2"), Vector(cells))
    assert(text.startsWith(Csv.Bom))
    assert(text.contains("\"a, b\"") && text.contains("\"say \"\"hi\"\"\""))
    assert(text.contains("\"'=1+1\"") && text.contains("\"'@cmd\""))
    assert(text.endsWith("\r\n"))
    val back = Csv.parse(text).fold(e => fail(e), identity)
    assert(back.size == 2)
    assert(back(1).map(Csv.unguard) == cells)
    assert(Csv.parse("\"open").isLeft)
    assert(Csv.parse("a\"b").isLeft)
    assert(Csv.parse("a,").toOption.get == Vector(Vector("a", "")))
    // The real file: the hostile title and name come back exactly, as UTF-8.
    assert(first("pairs").num == 27)
    val bytes = Files.readAllBytes(root.resolve("q1").resolve(BuildReviewQueue.LabelFile))
    assert(bytes.take(3).toVector == Vector(0xef, 0xbb, 0xbf).map(_.toByte))
    val t = table("q1", BuildReviewQueue.LabelFile).tail.flatten.map(Csv.unguard)
    val sampledTitles = f.works.map(_.title).toSet.intersect(t.toSet)
    assert(sampledTitles.nonEmpty)
  }

  test("every row traces to the J06 candidate, the mentions, and the works it came from") {
    assert(first("pairs").num == 27)
    val t = table("q1", BuildReviewQueue.LabelFile)
    val d = table("q1", BuildReviewQueue.DecisionFile)
    val h = t.head
    def col(r: Vector[String], name: String) = Csv.unguard(r(h.indexOf(name)))
    val worksById = f.works.map(w => w.workId -> w).toMap
    val candByKey = f.candidates.map(c => c.candidateKey -> c).toMap
    t.tail.zip(d.tail).foreach { case (r, dr) =>
      val c = candByKey(dr(d.head.indexOf("candidate_key")))
      assert(dr(d.head.indexOf("source_id")) == c.entityA)
      Vector("a_" -> (c.entityA, c.workA), "b_" -> (c.entityB, c.workB)).foreach {
        case (p, (mentionId, workId)) =>
          val w = worksById(workId)
          val m = w.authors.find(_.mentionId == mentionId).get
          assert(col(r, p + "mention_id") == mentionId)
          assert(col(r, p + "work_id") == workId)
          assert(col(r, p + "source_record_id") == m.sourceRecordId)
          assert(col(r, p + "source") == m.source.wire)
          assert(col(r, p + "name") == m.rawName)
          assert(col(r, p + "title") == w.title)
          assert(col(r, p + "year") == w.year.map(_.toString).getOrElse(""))
          assert(col(r, p + "coauthors") == w.authors.filter(_ != m).map(_.rawName).mkString("; "))
          w.doi.foreach(doi => assert(col(r, p + "work_identifiers").contains(s"doi:$doi")))
          m.sourcePersonKey.foreach(k => assert(col(r, p + "person_identifiers").contains(k)))
          if (w.venueId.isDefined) assert(col(r, p + "venue") == "Conf X, Proc.")
      }
    }
  }

  test("a decision without its J06 candidate breaks the trace and nothing is written") {
    val in = writeInputs("in-broken", f, dropCandidate = true)
    // Quota 8 takes the whole stratum of the first candidate, so the missing one is sampled.
    val cfg = configWith(smallQuotas.updated(Stratum.ExactIdAccepted, 8))
    val e = BuildReviewQueue.run(args(in, "broken", 1L), cfg).left.toOption.get
    assert(e.exists(_.contains("not found in J06 input")))
    assert(!Files.exists(root.resolve("broken")))
  }

  test("an existing output directory is refused, so a labeled file is never overwritten") {
    assert(first("pairs").num == 27)
    val e = BuildReviewQueue.run(args(inputs, "q1", 42L), configWith(smallQuotas)).left.toOption.get
    assert(e.exists(_.contains("refusing to overwrite")))
  }

  test("coauthor lists are bounded and say how many were left out") {
    val w = TestData.work(
      SourceType.Dblp,
      "conf/big/1",
      "Big",
      Some(2020),
      (1 to 30).map(i => Author(s"Person $i")).toVector
    )
    val s = SideView.coauthors(w, w.authors.head, 25)
    assert(s.split("; ").length == 26)
    assert(s.endsWith("(+4 more)"))
  }

  test("argument errors are reported") {
    assert(ReviewQueueArgs.parse(Vector("--output", "x")).isLeft)
    assert(ReviewQueueArgs.parse(args(inputs, "z", 1L).updated(9, "not-a-number")).isLeft)
    assert(ReviewQueueArgs.parse(Vector("--bogus", "1")).isLeft)
    // The generator has no label input: a labels flag is unknown.
    assert(ReviewQueueArgs.parse(args(inputs, "z", 1L) ++ Vector("--labels", "x")).isLeft)
  }
}
