package scholarchain.er.run

import java.io.{FileOutputStream, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.zip.GZIPOutputStream

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{MatchDecision, MatchOutcome, SourceType, Wire}
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.TestData
import scholarchain.er.TestData.Author
import scholarchain.er.adjudication.{
  AdjudicationItem,
  BandSelection,
  FakeLlmClient,
  FakeReply,
  LlmClient,
  LlmClientChoice,
  LlmOutcome
}
import scholarchain.er.context.EntityContext
import scholarchain.er.policy.DecisionEngine

/**
 * Feature tests of the adjudication stage of the batch runner (chunk C2). Hand-built records only;
 * no gold label is read. Inputs have no works, so features come from the J06 candidate fields.
 */
class ResolveAdjudicationSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val root: Path = Files.createTempDirectory("er-adjudication-run-spec")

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

  private def dblp(key: String, title: String, authors: Author*) =
    TestData.work(SourceType.Dblp, key, title, Some(2020), authors.toVector)

  /** Identical name and one shared coauthor: probabilistic UNRESOLVED in the band. */
  private val bandJ06 = TestData.nameOnlyJ06 ++ Map("coauthorOverlap" -> 1.0)
  private val strongJ06 = TestData.nameOnlyJ06 ++ Map(
    "coauthorOverlap" -> 3.0,
    "coauthorJaccard" -> 0.6,
    "venueKnown" -> 1.0,
    "sameVenue" -> 1.0,
    "yearKnown" -> 1.0,
    "yearGap" -> 0.0,
    "titleTokenJaccard" -> 0.5
  )

  private val bandCandidates: Vector[MatchCandidate] = (1 to 6).toVector.map { i =>
    TestData.mentionCandidate(
      dblp(s"conf/a/A$i", "T1", Author("Ana Synth")),
      1,
      dblp(s"conf/b/B$i", "T2", Author("Ana Synth")),
      1,
      bandJ06
    )
  }
  private val otherCandidates: Vector[MatchCandidate] = Vector(
    TestData.mentionCandidate(
      dblp("conf/c/C1", "T3", Author("Ana Synth")),
      1,
      dblp("conf/d/D1", "T4", Author("Bo Lee")),
      1,
      TestData.nameOnlyJ06
    ),
    TestData.mentionCandidate(
      dblp("conf/e/E1", "T5", Author("Ana Synth")),
      1,
      dblp("conf/f/F1", "T6", Author("Ana Synth")),
      1,
      strongJ06
    ),
    TestData.workCandidate(
      dblp("conf/g/G1", "T7", Author("Ana Synth")),
      dblp("conf/h/H1", "T7", Author("Ana Synth")),
      Map("doiBothKnown" -> 0.0)
    )
  )
  private val all = bandCandidates ++ otherCandidates

  private val input = root.resolve("input")
  writeGz(input.resolve("candidates/part-r-00000.gz"), all.map(c => Wire.encode(c)))

  /** Eligibility computed independently of the runner, from the base engine on the same input. */
  private def eligibleKeys(cap: Int): Set[String] = {
    val s = TestData.policy.settings.copy(maxAdjudicationsPerRun = cap)
    all
      .map(c =>
        AdjudicationItem(
          c,
          DecisionEngine
            .decide(c, EntityContext.empty, TestData.policy, TestData.stamp)
            .fold(e => fail(e.mkString), identity)
        )
      )
      .filter(i => BandSelection.eligibility(i, s).isRight)
      .map(_.candidate.candidateKey)
      .toSet
  }

  private def args(out: String, client: String = LlmClientChoice.FakeAbstainAll): Vector[String] =
    Vector(
      "--candidates",
      input.resolve("candidates").toString,
      "--output",
      root.resolve(out).toString,
      "--attempt-nonce",
      "c" * 32,
      "--decided-at",
      "2026-11-07T00:00:00Z",
      "--llm-client",
      client
    )

  private def runWith(
      out: String,
      client: LlmClient,
      env: Map[String, String] = TestData.env
  ): ujson.Value =
    ResolveCandidates
      .runWith(args(out), env, _ => Right(client))
      .fold(e => fail(e.mkString("; ")), identity)

  private def decisions(dir: Path): Vector[MatchDecision] =
    ResolveCandidates
      .readParts(dir)
      .map(l => Wire.decode[MatchDecision](l).fold(e => fail(e.toString), identity))

  test("the hand-built input has 6 band-eligible pairs and 3 that are not") {
    assert(eligibleKeys(500) == bandCandidates.map(_.candidateKey).toSet)
  }

  test("the runner sends only band-eligible pairs, at most the configured cap") {
    val client = new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Abstain, 0.0))
    val env = TestData.env + ("SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN" -> "4")
    val summary = runWith("capped", client, env)
    val adj = summary("adjudication")
    assert(adj("cap").num == 4)
    assert(adj("eligible").num == 6)
    assert(adj("selected").num == 4 && adj("overCap").num == 2)
    assert(client.calls == 4)
    val sent = client.requests.map(_.metadata.candidateKey)
    assert(sent.distinct.size == 4)
    assert(sent.toSet.subsetOf(eligibleKeys(4)))
    // The sent pairs are the 4 best-ranked eligible keys (rank is independent of input order).
    val expected = eligibleKeys(4).toVector.sortBy(k => (BandSelection.rank(k), k)).take(4)
    assert(sent == expected)
    val overCap = ResolveCandidates.readParts(root.resolve("capped/adjudication-over-cap"))
    assert(overCap.map(l => ujson.read(l)("candidateKey").str).toSet == eligibleKeys(4) -- sent)
    // Excluded counts add up with the eligible ones to every offered item.
    val excluded = adj("excludedByReason").obj.values.map(_.num).sum
    assert(excluded + adj("eligible").num == adj("offered").num)
    assert(adj("offered").num == all.size)
    assert(adj("excludedByReason")("WORK_CANDIDATE").num == 1)
  }

  test("with the default cap of 500 every eligible pair is sent once and none is over the cap") {
    val client = new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Abstain, 0.0))
    val summary = runWith("uncapped", client)
    assert(summary("adjudication")("cap").num == 500)
    assert(client.calls == 6)
    assert(client.requests.map(_.metadata.candidateKey).toSet == eligibleKeys(500))
    assert(summary("adjudication")("overCap").num == 0)
  }

  test("the all-abstain run leaves every base decision unchanged and adjudicates to UNRESOLVED") {
    val abstain = runWith("abstain", FakeLlmClient.abstainAll())
    // Same name and model version, but an accepting script: only adjudicated records may differ.
    val accepting = runWith(
      "accepting",
      new FakeLlmClient(_ => FakeReply.Verdict(LlmOutcome.Accept, 0.99))
    )
    assert(abstain("runId") == accepting("runId"))
    val baseAbstain = ResolveCandidates.readDecisions(root.resolve("abstain"))
    assert(baseAbstain == ResolveCandidates.readDecisions(root.resolve("accepting")))
    assert(abstain("byKind") == accepting("byKind"))
    val base = decisions(root.resolve("abstain/decisions"))
    assert(base.size == all.size)
    assert(base.forall(_.modelVersion.isEmpty))

    val adjAbstain = decisions(root.resolve("abstain/adjudicated-decisions"))
    assert(adjAbstain.size == 6)
    // An adjudication has its own decision ID (match-decision-v2); its base is found by the pair.
    val baseById = base.map(d => (d.sourceId, d.targetId) -> d).toMap
    adjAbstain.foreach { d =>
      val b = baseById((d.sourceId, d.targetId))
      assert(d.decisionId != b.decisionId)
      assert(b.decision == MatchOutcome.Unresolved)
      assert(d.decision == MatchOutcome.Unresolved)
      assert(d.confidence == b.confidence)
      assert(d.reasonCodes.contains("LLM_ABSTAIN"))
      assert(d.modelVersion.contains(FakeLlmClient.ModelVersion))
      assert(d.promptVersion.contains("er-adjudication-prompt-v1"))
    }
    assert(abstain("adjudication")("byOutcome")("UNRESOLVED").num == 6)
    assert(abstain("adjudication")("byVerdict")("abstain").num == 6)
    // The accepting script does change the adjudicated records (so the test can fail).
    assert(accepting("adjudication")("byOutcome")("ACCEPTED").num == 6)
  }

  test("the adjudication output files are written and match the summary counts") {
    val summary = runWith("files", FakeLlmClient.abstainAll())
    val out = root.resolve("files")
    val adj = summary("adjudication")
    assert(adj("llmClient").str == LlmClientChoice.FakeAbstainAll)
    assert(adj("modelVersion").str == FakeLlmClient.ModelVersion)
    assert(adj("promptVersion").str == "er-adjudication-prompt-v1")
    assert(summary("schemaVersion").str == "er-decision-summary-v2")
    assert(
      Files.exists(
        out.resolve("adjudicated-decisions/kind=mention/outcome=UNRESOLVED/part-00000.jsonl.gz")
      )
    )
    val audit = ResolveCandidates.readParts(out.resolve("adjudication-audit")).map(ujson.read(_))
    assert(audit.size == adj("adjudicatedDecisions").num.toInt)
    assert(audit.size == adj("clientCalls").num.toInt)
    audit.foreach { a =>
      assert(a("schemaVersion").str == "er-adjudication-audit-v1")
      assert(a("runId").str == summary("runId").str)
      assert(a("verdict")("outcome").str == "abstain")
      assert(a("decision")("runId").str == summary("runId").str)
    }
    assert(Files.exists(out.resolve("adjudication-over-cap/part-00000.jsonl.gz")))
    assert(ResolveCandidates.readParts(out.resolve("adjudication-over-cap")).isEmpty)
    val report = ujson.read(Files.readAllBytes(out.resolve("_reports/adjudication-selection.json")))
    assert(report("eligible") == adj("eligible"))
    assert(report("excludedByReason") == adj("excludedByReason"))
    val onDisk = ujson.read(Files.readAllBytes(out.resolve("_reports/summary.json")))
    assert(onDisk == summary)
    assert(Files.exists(out.resolve("_SUCCESS")))
  }

  test("the client must be named explicitly and only the all-abstain fake is accepted") {
    val noFlag = args("noflag").dropRight(2)
    val e1 = ResolveCandidates.run(noFlag, TestData.env).left.toOption.get
    assert(e1.exists(_.contains("--llm-client is required")))
    val e2 = ResolveCandidates.run(args("live", "bedrock"), TestData.env).left.toOption.get
    assert(e2.exists(_.contains("not supported")))
    assert(!Files.exists(root.resolve("live")))
    assert(
      LlmClientChoice.resolve(LlmClientChoice.FakeAbstainAll).map(_.modelVersion) ==
        Right(FakeLlmClient.ModelVersion)
    )
  }

  test("a cap of 0 from configuration is refused before any output is written") {
    val env = TestData.env + ("SCHOLARCHAIN_ER_MAX_ADJUDICATIONS_PER_RUN" -> "0")
    assert(ResolveCandidates.run(args("zero"), env).isLeft)
    assert(!Files.exists(root.resolve("zero/_SUCCESS")))
  }
}
