package scholarchain.hadoop.jobs

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path as JPath}
import java.util.Comparator

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.Path
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.common.{HadoopKeys, JobResult}
import scholarchain.hadoop.dblp.{DblpNormalizer, DblpOutcome, DblpRecordParser}

/**
 * J01 -> J07 -> J08 end to end with LocalJobRunner on the local file system. Every test needs the
 * Hadoop runtime and cancels on Windows (Phase 4 decision 5).
 */
class PipelineSpec extends AnyFunSuite with BeforeAndAfterAll {

  private lazy val workDir: JPath = Files.createTempDirectory("scholarchain-pipeline-spec")

  override def afterAll(): Unit =
    if (!TestSupport.isWindows && Files.exists(workDir))
      Files.walk(workDir).sorted(Comparator.reverseOrder()).iterator().asScala.foreach(Files.delete)

  private def dir(name: String): JPath = Files.createDirectories(workDir.resolve(name))

  private lazy val input: JPath = {
    val p = dir("in").resolve("dblp.xml")
    Files.write(p, TestSupport.mainDocument.getBytes(StandardCharsets.ISO_8859_1))
  }

  private def conf(out: JPath, extra: (String, String)*): Configuration = {
    val c = new Configuration()
    c.set("mapreduce.framework.name", "local")
    c.set("fs.defaultFS", "file:///")
    c.set("hadoop.tmp.dir", workDir.resolve("hadoop-tmp").toString)
    (Map(
      HadoopKeys.RunId -> TestSupport.runId('3'),
      HadoopKeys.Snapshot -> TestSupport.Snapshot,
      HadoopKeys.OutputRoot -> out.toUri.toString,
      HadoopKeys.DblpInput -> input.toUri.toString,
      HadoopKeys.DblpDtd -> TestSupport.testDtdPath(dir("dtd")).toUri.toString,
      HadoopKeys.DblpEncoding -> "ISO-8859-1",
      HadoopKeys.DblpRecordTypes -> "article,inproceedings,proceedings",
      HadoopKeys.DblpKeyPrefixes -> "journals/,conf/",
      HadoopKeys.DblpMaxRecordBytes -> "4096",
      HadoopKeys.TeamOversizeThreshold -> "5",
      HadoopKeys.TeamMaxExpansionSize -> "6",
      HadoopKeys.RejectExcerptChars -> "64",
      HadoopKeys.J01Reducers -> "3",
      HadoopKeys.J07Reducers -> "2",
      HadoopKeys.J08Reducers -> "3",
      HadoopKeys.IntermediateCodec -> "org.apache.hadoop.io.compress.DefaultCodec",
      HadoopKeys.OutputCodec -> "org.apache.hadoop.io.compress.GzipCodec"
    ) ++ extra.toMap).foreach { case (k, v) => c.set(k, v) }
    c
  }

  private def pipeline(c: Configuration): Map[String, JobResult] =
    HadoopPipeline.runTeams(c).fold(e => fail(e.mkString("; ")), _.toMap)

  private def lines(c: Configuration, r: JobResult, sub: String): Vector[String] =
    OutputFiles.readDir(r.jobRoot.getFileSystem(c), new Path(r.jobRoot, sub), c)

  private def counter(r: JobResult, group: String, name: String): Long =
    r.report("counters")(group)(name).num.toLong

  private lazy val mainConf = conf(dir("out-main"))
  private lazy val main = pipeline(mainConf)
  private def j07 = main(PublicationTeamJob.Name)
  private def j08 = main(CoauthorPairExpansionJob.Name)

  test("J07: teams and author-paper records for every work with authors, with counters") {
    TestSupport.requireHadoopRuntime(this)
    val teams =
      lines(mainConf, j07, PublicationTeamJob.TeamsDir).map(Wire.decode[MentionPublicationTeam](_))
    assert(teams.forall(_.isRight), teams.collect { case Left(e) => e })
    val ts = teams.collect { case Right(t) => t }
    assert(
      ts.map(t => t.sourceRecordId -> t.teamSize).toMap == Map(
        "journals/synth/Alpha20" -> 3,
        "conf/synth/Beta21" -> 2,
        "conf/synth/Gamma21" -> 1,
        "conf/synth/Delta21" -> 2,
        "journals/synth/Repeat22" -> 3,
        "journals/synth/Big23" -> 6
      )
    )
    val papers =
      lines(mainConf, j07, PublicationTeamJob.AuthorPaperDir).map(Wire.decode[AuthorPaperRecord](_))
    assert(papers.forall(_.isRight) && papers.size == 17)
    val g = PublicationTeamJob.Group
    Map(
      "INPUT_RECORDS" -> 7L,
      "MAP_ACCEPTED" -> 7L,
      "ACCEPTED_TEAMS" -> 6L,
      "AUTHOR_PAPER_EMITTED" -> 17L,
      "WORKS_WITHOUT_AUTHORS" -> 1L,
      "TEAMS_WITHOUT_YEAR" -> 1L,
      "OVERSIZE_AUTHOR_TEAM" -> 1L,
      "PAIR_EXPANSION_POTENTIAL" -> 23L,
      "REJECTED_RECORDS" -> 0L,
      "DUPLICATE_RECORDS" -> 0L,
      "CONFLICT_KEYS" -> 0L,
      "TEAM_SIZE_0" -> 1L,
      "TEAM_SIZE_1" -> 1L,
      "TEAM_SIZE_2" -> 2L,
      "TEAM_SIZE_3" -> 2L,
      "TEAM_SIZE_6_10" -> 1L
    ).foreach { case (k, v) => assert(counter(j07, g, k) == v, k) }
    assert(j07.report("teamStats")("maxTeamSourceRecordId").str == "journals/synth/Big23")
    assert(
      j07.jobRoot.toString.contains(
        s"/j07-publication-team/snapshot=${TestSupport.Snapshot}/run_id=run-v1-"
      )
    )
  }

  test("J08: n(n-1)/2 pairs per team (1, 2, 3, 6 authors), valid, with provenance and counters") {
    TestSupport.requireHadoopRuntime(this)
    val ps = lines(mainConf, j08, CoauthorPairExpansionJob.PairsDir).map(
      Wire.decode[MentionPairCandidate](_)
    )
    assert(ps.forall(_.isRight), ps.collect { case Left(e) => e })
    val pairs = ps.collect { case Right(p) => p }
    val perWork = pairs.groupBy(_.sourceRecordId).view.mapValues(_.size).toMap
    assert(
      perWork == Map(
        "journals/synth/Alpha20" -> 3,
        "conf/synth/Beta21" -> 1,
        "conf/synth/Delta21" -> 1,
        "journals/synth/Repeat22" -> 3,
        "journals/synth/Big23" -> 15
      )
    )
    assert(!perWork.contains("conf/synth/Gamma21"), "a single author gives no pair")
    assert(pairs.filter(_.sourceRecordId == "journals/synth/Repeat22").forall(_.year.isEmpty))
    pairs.foreach { p =>
      assert(p.provenance.runId == TestSupport.runId('3'))
      assert(p.provenance.snapshot == TestSupport.Snapshot)
    }
    val g = CoauthorPairExpansionJob.Group
    Map(
      "INPUT_RECORDS" -> 6L,
      "TEAMS_EXPANDED" -> 6L,
      "TEAMS_WITHOUT_PAIRS" -> 1L,
      "EMITTED_PAIR" -> 23L,
      "PAIR_EXPANSION_POTENTIAL" -> 23L,
      "PAIRS_WITHOUT_YEAR" -> 3L,
      "OVERSIZE_AUTHOR_TEAM" -> 1L,
      "OVERSIZE_TEAM_NOT_EXPANDED" -> 0L,
      "PAIRS_NOT_EXPANDED" -> 0L,
      "SELF_PAIRS_DROPPED" -> 0L,
      "REJECTED_RECORDS" -> 0L
    ).foreach { case (k, v) => assert(counter(j08, g, k) == v, k) }
    assert(j08.report("teamStats")("largestPairExpansion").num == 15)
    val summary = new Path(
      mainConf.get(HadoopKeys.OutputRoot),
      s"pipeline/snapshot=${TestSupport.Snapshot}/run_id=${TestSupport.runId('3').replace(':', '-')}/_reports/pipeline.json"
    )
    assert(summary.getFileSystem(mainConf).exists(summary))
  }

  test("J08 oversize policy: a team above the expansion cap is recorded, not expanded") {
    TestSupport.requireHadoopRuntime(this)
    val c = conf(dir("out-cap"), HadoopKeys.TeamMaxExpansionSize -> "5")
    val r = pipeline(c)(CoauthorPairExpansionJob.Name)
    val g = CoauthorPairExpansionJob.Group
    assert(counter(r, g, "EMITTED_PAIR") == 8L)
    assert(counter(r, g, "OVERSIZE_TEAM_NOT_EXPANDED") == 1L)
    assert(counter(r, g, "PAIRS_NOT_EXPANDED") == 15L)
    assert(
      counter(r, g, "EMITTED_PAIR") + counter(r, g, "PAIRS_NOT_EXPANDED") ==
        counter(r, g, "PAIR_EXPANSION_POTENTIAL")
    )
    val over =
      lines(c, r, CoauthorPairExpansionJob.OversizeDir).map(upickle.default.read[OversizeTeam](_))
    assert(
      over.map(o => (o.sourceRecordId, o.teamSize, o.pairsNotExpanded)) ==
        Vector(("journals/synth/Big23", 6, 15L))
    )
  }

  test(
    "determinism: a second run (new run ID, other reducer counts) gives the same logical output"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val other = conf(
      dir("out-second"),
      HadoopKeys.RunId -> TestSupport.runId('4'),
      HadoopKeys.J01Reducers -> "1",
      HadoopKeys.J07Reducers -> "4",
      HadoopKeys.J08Reducers -> "1"
    )
    val second = pipeline(other)
    def logical(c: Configuration, rs: Map[String, JobResult], runId: String) =
      Vector(
        DblpExtractJob.Name -> DblpExtractJob.WorksDir,
        DblpExtractJob.Name -> DblpExtractJob.MentionsDir,
        DblpExtractJob.Name -> DblpExtractJob.LinksDir,
        DblpExtractJob.Name -> DblpExtractJob.RejectsDir,
        PublicationTeamJob.Name -> PublicationTeamJob.TeamsDir,
        PublicationTeamJob.Name -> PublicationTeamJob.AuthorPaperDir,
        CoauthorPairExpansionJob.Name -> CoauthorPairExpansionJob.PairsDir
      ).map { case (j, d) =>
        s"$j/$d" -> lines(c, rs(j), d).map(_.replace(runId, "RUN")).sorted
      }.toMap
    val a = logical(mainConf, main, TestSupport.runId('3'))
    val b = logical(other, second, TestSupport.runId('4'))
    assert(a.values.map(_.size).sum > 0)
    assert(a == b)
  }

  test("idempotent: rerunning the same run ID reuses every finished job") {
    TestSupport.requireHadoopRuntime(this)
    val again = pipeline(mainConf)
    assert(again.values.forall(_.reused))
    assert(again.map { case (k, v) => k -> v.report } == main.map { case (k, v) => k -> v.report })
  }

  test(
    "J07 and J08 rejects: malformed, missing key, snapshot mismatch, conflict, duplicate, mixed source"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val parser = new DblpRecordParser(TestSupport.entities)
    def work(i: Int): WorkRecord =
      DblpNormalizer.normalize(
        parser.parse(TestSupport.mainRecords(i)).toOption.get,
        TestSupport.context()
      ) match {
        case a: DblpOutcome.Accepted => a.work
        case other                   => fail(other.toString)
      }
    val alpha = work(0)
    val beta = work(1)
    val delta = work(3)
    val mixed =
      beta.copy(authors = Vector(beta.authors(0), delta.authors(1).copy(workId = beta.workId)))
    assert(Wire.validate(mixed).isRight, "the mixed work is valid on its own")
    val gamma = work(2)
    val lines07 = Vector(
      "{not json",
      Wire.encode(alpha).replace(s"\"workId\":\"${alpha.workId}\",", ""),
      Wire.encode(gamma.copy(provenance = gamma.provenance.copy(snapshot = "other-snapshot"))),
      Wire.encode(delta),
      Wire.encode(delta),
      Wire.encode(mixed),
      Wire.encode(work(8)),
      Wire.encode(work(8).copy(title = "Changed title."))
    )
    val in07 = dir("in-j07-bad").resolve("part-r-00000")
    Files.write(in07, lines07.mkString("\n").getBytes(StandardCharsets.UTF_8))
    val c = conf(dir("out-j07-bad"), HadoopKeys.J07Input -> in07.toUri.toString)
    val r = PublicationTeamJob.run(c).fold(e => fail(e.mkString("; ")), identity)
    val g = PublicationTeamJob.Group
    Map(
      "INPUT_RECORDS" -> 8L,
      "REJECT_SCHEMA_FAILURE" -> 1L,
      "REJECT_MISSING_KEY" -> 1L,
      "REJECT_SNAPSHOT_MISMATCH" -> 1L,
      "REJECT_MIXED_SOURCE_TEAM" -> 1L,
      "REJECT_DUPLICATE_KEY_CONFLICT" -> 2L,
      "CONFLICT_KEYS" -> 1L,
      "DUPLICATE_RECORDS" -> 1L,
      "ACCEPTED_TEAMS" -> 1L,
      "REJECTED_RECORDS" -> 6L
    ).foreach { case (k, v) => assert(counter(r, g, k) == v, k) }
    val rejects = lines(c, r, StageKeys.RejectsDir).map(upickle.default.read[StageReject](_))
    assert(
      rejects.map(_.reasonCode).sorted == Vector(
        "DUPLICATE_KEY_CONFLICT",
        "DUPLICATE_KEY_CONFLICT",
        "MISSING_KEY",
        "MIXED_SOURCE_TEAM",
        "SCHEMA_FAILURE",
        "SNAPSHOT_MISMATCH"
      )
    )
    rejects.foreach(j => assert(Wire.validate(j.provenance).isRight && j.excerpt.length <= 64))

    val goodTeam = lines(mainConf, j07, PublicationTeamJob.TeamsDir).head
    val t = Wire.decode[MentionPublicationTeam](goodTeam).toOption.get
    val in08 = dir("in-j08-bad").resolve("part-r-00000")
    Files.write(
      in08,
      Vector("[]", goodTeam, Wire.encode(t.copy(year = Some(1999))))
        .mkString("\n")
        .getBytes(StandardCharsets.UTF_8)
    )
    val c8 = conf(dir("out-j08-bad"), HadoopKeys.J08Input -> in08.toUri.toString)
    val r8 = CoauthorPairExpansionJob.run(c8).fold(e => fail(e.mkString("; ")), identity)
    val g8 = CoauthorPairExpansionJob.Group
    assert(counter(r8, g8, "REJECT_SCHEMA_FAILURE") == 1L)
    assert(counter(r8, g8, "CONFLICT_KEYS") == 1L)
    assert(counter(r8, g8, "EMITTED_PAIR") == 0L)
    assert(counter(r8, g8, "REJECTED_RECORDS") == 3L)
  }
}
