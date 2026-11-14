package scholarchain.er.evaluation

import java.io.{FileOutputStream, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.zip.GZIPOutputStream

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core._
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.TestData
import scholarchain.er.TestData.Author
import scholarchain.er.policy.DecisionEngine
import scholarchain.er.review.{Csv, QueueRow, ReviewQueue, Sampled, SideView, Stratum}

/**
 * End-to-end feature tests of [[EvaluateGoldSet]] on a hand-built run: decisions, J06 candidates,
 * works, a run summary, an adjudication run, and a labeling file whose labels are written by the
 * test (no human gold file is read).
 */
class EvaluateGoldSetSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val root: Path = Files.createTempDirectory("er-evaluation-spec")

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

  private def writeText(p: Path, text: String): Path = {
    Files.createDirectories(p.getParent)
    Files.write(p, text.getBytes(StandardCharsets.UTF_8))
  }

  private val adjRunId: String =
    RunId
      .of("test.er", "v1", Sha256.contentHash("in3"), Sha256.contentHash("cfg3"), "2" * 32)
      .fold(e => throw new IllegalArgumentException(e), identity)

  private def decision(
      c: MatchCandidate,
      o: MatchOutcome,
      rules: Vector[String],
      reasons: Vector[String],
      score: Double,
      runId: String = TestData.erRunId
  ): MatchDecision =
    MatchDecision(
      SchemaVersions.MatchDecision.current,
      MatchDecisionId
        .of(c.entityA, c.entityB, "er-v2", runId)
        .fold(e => throw new IllegalArgumentException(e), identity),
      c.entityA,
      c.entityB,
      Map("er.score" -> score, "er.nameSimilarity" -> 1.0, "j06.coauthorOverlap" -> 0.0),
      rules,
      o,
      score,
      reasons,
      "er-v2",
      None,
      None,
      "2026-11-07T00:00:00Z",
      runId,
      Provenance(
        SchemaVersions.Provenance.current,
        SourceType.ScholarChain,
        c.candidateKey,
        "test-snapshot",
        runId,
        DecisionEngine.Producer,
        Some("er-v2"),
        Vector(c.entityA, c.entityB, c.workA, c.workB).distinct
      )
    )

  private val prob = Vector("features.context", "probabilistic.score")

  /** (stratum, outcome, rules, reasons, score, gold label or None when not sampled). */
  private val shapes
      : Vector[(Stratum, MatchOutcome, Vector[String], Vector[String], Double, Option[String])] =
    Vector(
      (
        Stratum.ExactIdAccepted,
        MatchOutcome.Accepted,
        Vector("features.context", "source-id.dblp-person.agree"),
        Vector("SOURCE_ID_MATCH_DBLP_PERSON"),
        0.6,
        Some("same")
      ),
      (
        Stratum.ExactIdAccepted,
        MatchOutcome.Accepted,
        Vector("features.context", "source-id.dblp-person.agree"),
        Vector("SOURCE_ID_MATCH_DBLP_PERSON"),
        0.6,
        None
      ),
      (
        Stratum.ConflictOther,
        MatchOutcome.Conflict,
        Vector("features.context", "exact-id.orcid.conflict"),
        Vector(
          "AUTHORITATIVE_ID_CONFLICT",
          "ID_CONFLICT_ORCID",
          "CONFLICT_NOT_SUPPORTED_BY_OTHER_EVIDENCE"
        ),
        0.5,
        Some("same")
      ),
      (
        Stratum.ProbabilisticAccepted,
        MatchOutcome.Accepted,
        prob :+ "threshold.accept",
        Vector("SCORE_AT_OR_ABOVE_ACCEPT"),
        0.95,
        Some("different")
      ),
      (
        Stratum.ProbabilisticAccepted,
        MatchOutcome.Accepted,
        prob :+ "threshold.accept",
        Vector("SCORE_AT_OR_ABOVE_ACCEPT"),
        0.96,
        Some("same")
      ),
      (
        Stratum.UnresolvedLlmBand,
        MatchOutcome.Unresolved,
        prob ++ Vector("threshold.unresolved", "llm-band.eligible"),
        Vector("SCORE_BETWEEN_THRESHOLDS", "LLM_BAND_ELIGIBLE"),
        0.8,
        Some("same")
      ),
      (
        Stratum.UnresolvedLlmBand,
        MatchOutcome.Unresolved,
        prob ++ Vector("threshold.unresolved", "llm-band.eligible"),
        Vector("SCORE_BETWEEN_THRESHOLDS", "LLM_BAND_ELIGIBLE"),
        0.7,
        Some("unsure")
      ),
      (
        Stratum.ProbabilisticRejected,
        MatchOutcome.Rejected,
        prob :+ "threshold.reject",
        Vector("SCORE_AT_OR_BELOW_REJECT"),
        0.2,
        Some("different")
      ),
      (
        Stratum.ProbabilisticRejected,
        MatchOutcome.Rejected,
        prob :+ "threshold.reject",
        Vector("SCORE_AT_OR_BELOW_REJECT"),
        0.1,
        None
      )
    )

  final private case class Fixture(
      works: Vector[WorkRecord],
      candidates: Vector[MatchCandidate],
      decisions: Vector[MatchDecision],
      rows: Vector[(QueueRow, String)]
  )

  private val fixture: Fixture = {
    val built = shapes.zipWithIndex.map { case ((s, o, rules, reasons, score, label), i) =>
      val wa = TestData.work(
        SourceType.Dblp,
        s"conf/e/A$i",
        s"Title $i",
        Some(2000 + i),
        Vector(Author("Ana Synth"), Author("Bo Lee")),
        venue = Some("conf/x")
      )
      val wb = TestData.work(
        SourceType.Dblp,
        s"conf/e/B$i",
        s"Other $i",
        Some(2002 + i),
        Vector(Author("Ana Synth"), Author("Cy Ko")),
        venue = Some("conf/x")
      )
      val c = TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06)
      val d = decision(c, o, rules, reasons, score)
      val ma = wa.authors
        .find(_.mentionId == c.entityA)
        .orElse(wb.authors.find(_.mentionId == c.entityA))
        .get
      val mb = wa.authors
        .find(_.mentionId == c.entityB)
        .orElse(wb.authors.find(_.mentionId == c.entityB))
        .get
      val (wka, wkb) = if (ma.workId == wa.workId) (wa, wb) else (wb, wa)
      val row = label.map { l =>
        val q = QueueRow(
          f"pair-$i%03d",
          SideView.of(ma, wka, Map.empty, 25),
          SideView.of(mb, wkb, Map.empty, 25),
          Sampled(s, "r", c.candidateKey, d)
        )
        (q, l)
      }
      (Vector(wa, wb), c, d, row)
    }
    Fixture(built.flatMap(_._1), built.map(_._2), built.map(_._3), built.flatMap(_._4))
  }

  private val summaryJson: String = {
    val d = fixture.decisions
    def count(o: MatchOutcome) = d.count(_.decision == o)
    ujson.write(
      ujson.Obj(
        "runId" -> TestData.erRunId,
        "policyVersion" -> "er-v2",
        "thresholds" -> ujson
          .Obj("accept" -> 0.93, "reject" -> 0.35, "llmBandMin" -> 0.65, "llmBandMax" -> 0.93),
        "inputs" -> ujson.Obj("candidatesRead" -> d.size, "worksRead" -> fixture.works.size),
        "byKind" -> ujson.Obj(
          "mention" -> ujson.Obj(
            "total" -> d.size,
            "byOutcome" -> ujson.Obj.from(
              MatchOutcome.values.map(o => o.wire -> ujson.Num(count(o).toDouble))
            ),
            "byPath" -> ujson.Obj(
              "exact-id" -> ujson.Obj("ACCEPTED" -> 2, "CONFLICT" -> 1),
              "deterministic-bibliographic" -> ujson.Obj("ACCEPTED" -> 0),
              "probabilistic" -> ujson.Obj("ACCEPTED" -> 2, "UNRESOLVED" -> 2, "REJECTED" -> 2)
            ),
            "unresolvedRate" -> 2.0 / 9.0,
            "llmBandEligible" -> 2,
            "reasonCodes" -> ujson.Obj()
          ),
          "work" -> ujson.Obj(
            "total" -> 0,
            "byOutcome" -> ujson.Obj(),
            "reasonCodes" -> ujson.Obj()
          )
        )
      )
    )
  }

  /** Writes the run, the adjudication run, the J06 and work inputs, and the two queue files. */
  private def inputs(
      name: String,
      rows: Vector[(QueueRow, String)] = fixture.rows
  ): Vector[String] = {
    val dir = root.resolve(name)
    val run = dir.resolve("run")
    fixture.decisions.groupBy(_.decision).foreach { case (o, ds) =>
      writeGz(
        run.resolve(s"decisions/kind=mention/outcome=${o.wire}/part-00000.jsonl.gz"),
        ds.map(Wire.encode(_))
      )
    }
    writeText(run.resolve("_reports/summary.json"), summaryJson)
    val adj = dir.resolve("adj")
    val rebased = fixture.decisions.zip(fixture.candidates).zip(shapes).map { case ((d, c), sh) =>
      decision(c, d.decision, sh._3, sh._4, sh._5, adjRunId)
    }
    writeGz(
      adj.resolve("decisions/kind=mention/outcome=ALL/part-00000.jsonl.gz"),
      rebased.map(Wire.encode(_))
    )
    val band = fixture.candidates(5)
    val adjudicatedBase = decision(
      band,
      MatchOutcome.Unresolved,
      shapes(5)._3 ++ Vector("llm-adjudication.adjudicated", "llm-adjudication.response.abstain"),
      shapes(5)._4 :+ "LLM_ABSTAIN",
      0.8,
      adjRunId
    ).copy(modelVersion = Some("fake:m"), promptVersion = Some("p"))
    val adjudicated = adjudicatedBase.copy(decisionId =
      MatchDecisionId.ofDecision(adjudicatedBase).fold(e => fail(e), identity)
    )
    writeGz(
      adj.resolve("adjudicated-decisions/kind=mention/outcome=UNRESOLVED/part-00000.jsonl.gz"),
      Vector(Wire.encode(adjudicated))
    )
    writeText(
      adj.resolve("_reports/summary.json"),
      ujson.write(
        ujson.Obj(
          "runId" -> adjRunId,
          "adjudication" -> ujson.Obj(
            "llmClient" -> "fake-abstain-all",
            "modelVersion" -> "fake:m",
            "promptVersion" -> "p",
            "selected" -> 1,
            "byVerdict" -> ujson.Obj("abstain" -> 1)
          )
        )
      )
    )
    writeGz(dir.resolve("j06/kind=mention/part-r-00000.gz"), fixture.candidates.map(Wire.encode(_)))
    writeGz(dir.resolve("works/part-r-00000.gz"), fixture.works.map(Wire.encode(_)))
    val labels = writeText(
      dir.resolve("labels.csv"),
      Csv.render(
        ReviewQueue.LabelHeader,
        rows.map { case (q, l) => ReviewQueue.labelCells(q).dropRight(1) :+ l }
      )
    )
    val system = writeText(
      dir.resolve("system.csv"),
      Csv.render(
        ReviewQueue.DecisionHeader,
        rows.map { case (q, _) => ReviewQueue.decisionCells(q, 7L, "s-v1") }
      )
    )
    Vector(
      "--labels",
      labels.toString,
      "--system-decisions",
      system.toString,
      "--decisions",
      run.toString,
      "--adjudication-run",
      adj.toString,
      "--candidates",
      dir.resolve("j06").toString,
      "--works",
      dir.resolve("works").toString,
      "--output",
      dir.resolve("out").toString
    )
  }

  private def out(args: Vector[String]): Path = java.nio.file.Paths.get(args.last)

  test("the evaluation traces every pair, writes the report, metrics JSON, and per-pair file") {
    val args = inputs("ok")
    val r = EvaluateGoldSet.run(args, TestData.env)
    assert(r.isRight, r)
    Vector(EvaluateGoldSet.ReportFile, EvaluateGoldSet.MetricsFile, EvaluateGoldSet.PairsFile)
      .foreach { f =>
        assert(Files.isRegularFile(out(args).resolve(f)), f)
      }
    val j = ujson.read(
      new String(Files.readAllBytes(out(args).resolve(EvaluateGoldSet.MetricsFile)), "UTF-8")
    )
    assert(
      j("labels")("same").num == 4 && j("labels")("different").num == 2 && j("labels")(
        "unsure"
      ).num == 1
    )
    val u = j("overall")("unweighted")
    // same: exact-id ACCEPTED, CONFLICT, prob ACCEPTED, band UNRESOLVED; different: prob ACCEPTED, REJECTED.
    assert(
      u("confusion")("same")("ACCEPTED").num == 2 && u("confusion")("same")("CONFLICT").num == 1
    )
    assert(
      u("confusion")("same")("UNRESOLVED").num == 1 && u("confusion")("different")(
        "ACCEPTED"
      ).num == 1
    )
    assert(u("unresolved-as-not-merged")("fn").num == 2 && u("decided-only")("fn").num == 1)
    assert(u("coverage").num == 5.0 / 6.0)
    // Weights: exact-id/accepted 2/1, prob/accepted 2/2, band 2/1 (the unsure pair carries none).
    val w = j("overall")("weighted")("confusion")
    assert(w("same")("ACCEPTED").num == 3.0 && w("same")("UNRESOLVED").num == 2.0)
    val llm = j("byPath")("llm-adjudicated")
    assert(llm("status").str == "not yet measured" && llm("goldPairsInLlmBand").num == 2)
    assert(llm("goldPairsInLlmBandAdjudicatedInRun").num == 1)
    assert(j("errors")("counts")("false-positive").num == 1)
    assert(j("errors")("counts")("false-negative-decided").num == 1)
    assert(j("errors")("counts")("false-negative-unresolved").num == 1)
    val md = new String(Files.readAllBytes(out(args).resolve(EvaluateGoldSet.ReportFile)), "UTF-8")
    assert(md.contains("not yet measured") && md.contains("Fewer than ten exist"))
  }

  /** The section of a Markdown report from `## Treatment of outcomes` to the next heading. */
  private def treatmentOf(md: String): Vector[String] = {
    val lines = md.split("\n", -1).toVector
    val from = lines.indexOf("## Treatment of outcomes")
    assert(from >= 0, "no treatment section")
    val to = lines.indexWhere(_.startsWith("## "), from + 1)
    assert(to > from, "no heading after the treatment section")
    lines.slice(from, to)
  }

  test("the generator emits the pairwise limitation and claims no bound on cluster precision") {
    val args = inputs("limitation")
    assert(EvaluateGoldSet.run(args, TestData.env).isRight)
    val md = new String(Files.readAllBytes(out(args).resolve(EvaluateGoldSet.ReportFile)), "UTF-8")
    // one unsure pair in the fixture
    assert(treatmentOf(md) == EvaluationReport.treatmentSection(1))
    assert(md.contains("\n- " + EvaluationReport.PairwiseLimitationText + "\n"))
    assert(
      EvaluationReport.PairwiseLimitationText.contains("do not bound them in either direction")
    )
    assert(!md.contains("upper bound on cluster-level precision"))
    assert(!md.contains("Downstream stages merge only ACCEPTED pairs"))
  }

  test("the committed er-v1 report carries the generator's treatment section, unedited") {
    val rel = "modules/entity-resolution/docs/er-v1-evaluation.md"
    val p0 = java.nio.file.Paths.get(rel)
    val p = if (Files.isRegularFile(p0)) p0 else java.nio.file.Paths.get("docs/er-v1-evaluation.md")
    assert(Files.isRegularFile(p), s"missing $rel")
    // a checkout may convert line endings; the text itself must be the generator's
    val doc = new String(Files.readAllBytes(p), "UTF-8").replace("\r\n", "\n")
    val generated = doc.split("\n---\n", 2).head
    // the gold set holds 8 unsure pairs
    assert(treatmentOf(generated) == EvaluationReport.treatmentSection(8))
    assert(!generated.contains("upper bound on cluster-level precision"))
    assert(!generated.contains("Correction ("))
  }

  test("the evaluation is deterministic: a rerun writes the same bytes") {
    val a = inputs("det-a")
    assert(EvaluateGoldSet.run(a, TestData.env).isRight)
    val second = a.updated(a.size - 1, root.resolve("det-a").resolve("out2").toString)
    assert(EvaluateGoldSet.run(second, TestData.env).isRight)
    Vector(EvaluateGoldSet.ReportFile, EvaluateGoldSet.MetricsFile, EvaluateGoldSet.PairsFile)
      .foreach { f =>
        assert(
          Files
            .readAllBytes(out(a).resolve(f))
            .sameElements(Files.readAllBytes(out(second).resolve(f))),
          f
        )
      }
  }

  test("a labeled pair without a system decision fails the evaluation") {
    val args = inputs("missing")
    val system = java.nio.file.Paths.get(args(3))
    val kept = fixture.rows.tail
    writeText(
      system,
      Csv.render(
        ReviewQueue.DecisionHeader,
        kept.map { case (q, _) => ReviewQueue.decisionCells(q, 7L, "s-v1") }
      )
    )
    val r = EvaluateGoldSet.run(args, TestData.env)
    assert(r.left.exists(_.exists(_.contains("has no system decision"))), r)
    assert(!Files.exists(out(args)), "nothing is written on failure")
  }

  test("a pair whose source record does not match the labeled one fails the trace") {
    val args = inputs("tampered")
    val (q, l) = fixture.rows.head
    val bad = q.copy(a = q.a.copy(sourceRecordId = "conf/e/OTHER"))
    val labels = java.nio.file.Paths.get(args(1))
    writeText(
      labels,
      Csv.render(
        ReviewQueue.LabelHeader,
        ((bad, l) +: fixture.rows.tail).map { case (x, y) =>
          ReviewQueue.labelCells(x).dropRight(1) :+ y
        }
      )
    )
    val r = EvaluateGoldSet.run(args, TestData.env)
    assert(r.left.exists(_.exists(_.contains("source record ID differs"))), r)
  }

  test("a candidate missing from the J06 input fails the evaluation") {
    val args = inputs("no-candidate")
    val j06 = java.nio.file.Paths.get(args(9)).resolve("kind=mention/part-r-00000.gz")
    writeGz(j06, fixture.candidates.tail.map(Wire.encode(_)))
    val r = EvaluateGoldSet.run(args, TestData.env)
    assert(r.isLeft, r)
  }

  test("a run summary whose counts differ from the decisions fails the population check") {
    val args = inputs("bad-summary")
    val summary = java.nio.file.Paths.get(args(5)).resolve("_reports/summary.json")
    writeText(summary, summaryJson.replace("\"llmBandEligible\":2", "\"llmBandEligible\":3"))
    val r = EvaluateGoldSet.run(args, TestData.env)
    assert(r.left.exists(_.exists(_.contains("unresolved-llm-band"))), r)
  }

  test("an unknown label and an existing output directory are refused") {
    val args = inputs("bad-label", fixture.rows.updated(0, fixture.rows.head.copy(_2 = "probably")))
    assert(EvaluateGoldSet.run(args, TestData.env).left.exists(_.exists(_.contains("probably"))))
    val ok = inputs("exists")
    Files.createDirectories(out(ok))
    assert(EvaluateGoldSet.run(ok, TestData.env).left.exists(_.exists(_.contains("exists"))))
  }

  test("join fails on mismatched mentions and on system rows without a labeled pair") {
    val labels = fixture.rows.map { case (q, l) =>
      LabeledPair(
        q.pairId,
        LabeledSide("DBLP", q.a.mentionId, q.a.workId, q.a.sourceRecordId, q.a.name),
        LabeledSide("DBLP", q.b.mentionId, q.b.workId, q.b.sourceRecordId, q.b.name),
        GoldLabel.parse(l).get
      )
    }
    val system = GoldSet
      .parseSystem(
        Csv.render(
          ReviewQueue.DecisionHeader,
          fixture.rows.map { case (q, _) =>
            ReviewQueue.decisionCells(q, 7L, "s-v1")
          }
        )
      )
      .toOption
      .get
    assert(GoldSet.join(labels, system).isRight)
    assert(
      GoldSet.join(labels.tail, system).left.exists(_.exists(_.contains("has no labeled pair")))
    )
    val swapped = labels.updated(0, labels.head.copy(a = labels.head.b))
    assert(GoldSet.join(swapped, system).left.exists(_.exists(_.contains("a_mention_id differs"))))
  }
}
