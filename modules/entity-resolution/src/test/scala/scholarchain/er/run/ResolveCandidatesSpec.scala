package scholarchain.er.run

import java.io.{FileOutputStream, OutputStreamWriter}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import java.util.zip.GZIPOutputStream

import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.{MatchDecision, SourceType, Wire}
import scholarchain.core.resolution.OrcidProfile
import scholarchain.er.TestData
import scholarchain.er.TestData.Author

class ResolveCandidatesSpec extends AnyFunSuite with BeforeAndAfterAll {
  private val root: Path = Files.createTempDirectory("er-resolve-spec")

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

  private val wa = TestData.work(
    SourceType.Dblp,
    "conf/a/A1",
    "Graph Mining",
    Some(2020),
    Vector(Author("Ana Synth"), Author("Bo Lee"))
  )
  private val wb = TestData.work(
    SourceType.OpenAlex,
    "W9",
    "Graph Mining",
    Some(2020),
    Vector(Author("Ana Synth"), Author("Bo Lee"))
  )
  private val wc =
    TestData.work(SourceType.Dblp, "conf/c/C1", "Other", Some(2001), Vector(Author("Ana Synth")))

  private val candidates = Vector(
    TestData.mentionCandidate(wa, 1, wb, 1, TestData.nameOnlyJ06),
    TestData.mentionCandidate(wa, 1, wc, 1, TestData.nameOnlyJ06 ++ Map("orcidBothKnown" -> 1.0)),
    TestData.mentionCandidate(wb, 1, wc, 1, TestData.nameOnlyJ06),
    TestData.workCandidate(wa, wb, Map("doiBothKnown" -> 0.0))
  )

  private val input = root.resolve("input")
  writeGz(
    input.resolve("candidates/kind=mention/part-r-00000.gz"),
    candidates.take(3).map(c => Wire.encode(c)) :+ "{not json"
  )
  writeGz(
    input.resolve("candidates/kind=work/part-r-00000.gz"),
    candidates.drop(3).map(c => Wire.encode(c))
  )
  writeGz(input.resolve("works/part-r-00000.gz"), Vector(wa, wb, wc).map(w => Wire.encode(w)))
  writeGz(
    input.resolve("orcid/part-r-00000.gz"),
    Vector(
      Wire.encode[OrcidProfile](TestData.profile(TestData.OrcidA, "Ana Synth", Vector(), Vector()))
    )
  )

  private def args(out: String, nonce: String = "a" * 32): Vector[String] = Vector(
    "--candidates",
    input.resolve("candidates").toString,
    "--works",
    input.resolve("works").toString,
    "--orcid-profiles",
    input.resolve("orcid").toString,
    "--output",
    root.resolve(out).toString,
    "--attempt-nonce",
    nonce,
    "--decided-at",
    "2026-11-07T00:00:00Z",
    "--llm-client",
    "fake-abstain-all"
  )

  private lazy val first = ResolveCandidates.run(args("out1"), TestData.env)

  test("the runner decides every valid candidate and rejects invalid lines") {
    val summary = first.fold(e => fail(e.mkString("; ")), identity)
    assert(summary("inputs")("candidatesRead").num == 5)
    assert(summary("inputs")("candidatesRejected").num == 1)
    assert(summary("inputs")("contextWorks").num == 3)
    assert(summary("inputs")("orcidProfilesRead").num == 1)
    val mention = summary("byKind")("mention")
    assert(mention("total").num == 3)
    assert(mention("byOutcome")("CONFLICT").num == 1)
    assert(mention("byPath")("deterministic-bibliographic")("ACCEPTED").num == 1)
    assert(mention("byPath")("exact-id")("CONFLICT").num == 1)
    val work = summary("byKind")("work")
    assert(work("total").num == 1 && work("byOutcome")("UNRESOLVED").num == 1)
    assert(work("unresolvedRate").num == 1.0)
    assert(summary("policyVersion").str == "er-v2")
    assert(summary("modelVersion").isNull)
    val decisions = ResolveCandidates.readDecisions(root.resolve("out1"))
    assert(decisions.size == 4)
    decisions.foreach(l => assert(Wire.decode[MatchDecision](l).isRight, l))
    assert(Files.exists(root.resolve("out1/_SUCCESS")))
    assert(
      new String(
        Files.readAllBytes(root.resolve("out1/rejects/candidates.jsonl")),
        "UTF-8"
      ).toLowerCase.contains("decode")
    )
  }

  test("two runs with the same inputs, nonce, and instant write identical decisions") {
    assert(first.isRight)
    val second =
      ResolveCandidates.run(args("out2"), TestData.env).fold(e => fail(e.mkString), identity)
    assert(second("runId") == first.toOption.get("runId"))
    assert(
      ResolveCandidates.readDecisions(root.resolve("out2")) == ResolveCandidates.readDecisions(
        root.resolve("out1")
      )
    )
  }

  test("a different attempt nonce gives a different run ID and decision IDs") {
    assert(first.isRight)
    val third = ResolveCandidates
      .run(args("out3", "b" * 32), TestData.env)
      .fold(e => fail(e.mkString), identity)
    assert(third("runId") != first.toOption.get("runId"))
    val ids1 = ResolveCandidates
      .readDecisions(root.resolve("out1"))
      .map(Wire.decode[MatchDecision](_).toOption.get.decisionId)
    val ids3 = ResolveCandidates
      .readDecisions(root.resolve("out3"))
      .map(Wire.decode[MatchDecision](_).toOption.get.decisionId)
    assert(ids1.toSet.intersect(ids3.toSet).isEmpty)
  }

  test("an existing output directory is refused (no overwrite)") {
    assert(first.isRight)
    val e = ResolveCandidates.run(args("out1"), TestData.env).left.toOption.get
    assert(e.exists(_.contains("refusing to overwrite")))
  }

  test("argument errors are reported") {
    assert(ResolveArgs.parse(Vector("--output", "x")).isLeft)
    assert(ResolveArgs.parse(Vector("--bogus", "1")).isLeft)
    assert(ResolveCandidates.run(args("out4", "short"), TestData.env).isLeft)
  }
}
