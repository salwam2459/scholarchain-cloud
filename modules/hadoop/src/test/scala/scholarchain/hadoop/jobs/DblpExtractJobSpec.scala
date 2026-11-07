package scholarchain.hadoop.jobs

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path as JPath}
import java.util.Comparator
import java.util.zip.GZIPOutputStream

import scala.jdk.CollectionConverters.*

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{FileSystem, Path}
import org.apache.hadoop.mapreduce.Job
import org.apache.hadoop.mapreduce.lib.input.FileInputFormat
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.common.HadoopKeys
import scholarchain.hadoop.dblp.DblpXmlInputFormat

/**
 * End-to-end J01 runs with Hadoop's LocalJobRunner on the local file system (no mini cluster: Phase
 * 4 decision 10). Every test here needs the Hadoop runtime and cancels on Windows.
 */
class DblpExtractJobSpec extends AnyFunSuite with BeforeAndAfterAll {

  private lazy val workDir: JPath = Files.createTempDirectory("scholarchain-j01-spec")

  override def afterAll(): Unit =
    if (!TestSupport.isWindows && Files.exists(workDir))
      Files.walk(workDir).sorted(Comparator.reverseOrder()).iterator().asScala.foreach(Files.delete)

  private def dir(name: String): JPath = Files.createDirectories(workDir.resolve(name))

  private def writeFile(d: JPath, name: String, text: String, charset: String): JPath = {
    val p = d.resolve(name)
    Files.write(p, text.getBytes(charset))
    p
  }

  private def gzip(d: JPath, name: String, text: String): JPath = {
    val bytes = new ByteArrayOutputStream()
    val gz = new GZIPOutputStream(bytes)
    gz.write(text.getBytes(StandardCharsets.ISO_8859_1))
    gz.close()
    Files.write(d.resolve(name), bytes.toByteArray)
  }

  private def conf(
      inputs: Seq[JPath],
      outRoot: JPath,
      extra: (String, String)*
  ): Configuration = {
    val c = new Configuration()
    c.set("mapreduce.framework.name", "local")
    c.set("fs.defaultFS", "file:///")
    c.set("hadoop.tmp.dir", workDir.resolve("hadoop-tmp").toString)
    val defaults = Map(
      HadoopKeys.RunId -> TestSupport.runId(),
      HadoopKeys.Snapshot -> TestSupport.Snapshot,
      HadoopKeys.OutputRoot -> outRoot.toUri.toString,
      HadoopKeys.DblpInput -> inputs.map(_.toUri.toString).mkString(","),
      HadoopKeys.DblpDtd -> TestSupport.testDtdPath(dir("dtd")).toUri.toString,
      HadoopKeys.DblpEncoding -> "ISO-8859-1",
      HadoopKeys.DblpRecordTypes -> "article,inproceedings,proceedings",
      HadoopKeys.DblpKeyPrefixes -> "journals/,conf/",
      HadoopKeys.DblpMaxRecordBytes -> "4096",
      HadoopKeys.TeamOversizeThreshold -> "5",
      HadoopKeys.RejectExcerptChars -> "64",
      HadoopKeys.J01Reducers -> "3",
      HadoopKeys.IntermediateCodec -> "org.apache.hadoop.io.compress.DefaultCodec",
      HadoopKeys.OutputCodec -> "org.apache.hadoop.io.compress.GzipCodec"
    ) ++ extra.toMap
    defaults.foreach { case (k, v) => c.set(k, v) }
    c
  }

  private def run(c: Configuration): DblpExtractJob.Result =
    DblpExtractJob.run(c).fold(e => fail(e.mkString("; ")), identity)

  private def lines(c: Configuration, r: DblpExtractJob.Result, sub: String): Vector[String] = {
    val fs = r.jobRoot.getFileSystem(c)
    OutputFiles.readDir(fs, new Path(r.jobRoot, sub), c)
  }

  /** Every output part file under the data directories: relative name -> decompressed lines. */
  private def dataFiles(c: Configuration, r: DblpExtractJob.Result): Map[String, Vector[String]] = {
    val fs = r.jobRoot.getFileSystem(c)
    Vector(
      DblpExtractJob.WorksDir,
      DblpExtractJob.MentionsDir,
      DblpExtractJob.VenuesDir,
      DblpExtractJob.LinksDir,
      DblpExtractJob.RejectsDir
    ).flatMap { sub =>
      val d = new Path(r.jobRoot, sub)
      if (!fs.exists(d)) Vector.empty
      else
        fs.listStatus(d).toVector.map(_.getPath).filterNot(_.getName.startsWith("_")).map { p =>
          s"$sub/${p.getName}" -> OutputFiles.readLines(fs, p, c)
        }
    }.toMap
  }

  private def counter(r: DblpExtractJob.Result, name: String): Long =
    r.report("counters")(J01Counters.Group)(name).num.toLong

  private lazy val mainInput: JPath =
    writeFile(dir("in-main"), "dblp-main.xml", TestSupport.mainDocument, "ISO-8859-1")

  private lazy val mainConf = conf(Seq(mainInput), dir("out-main"))
  private lazy val mainRun = run(mainConf)

  test("J01 end to end: works, mentions, venues, rejects, and counters on the main fixture") {
    TestSupport.requireHadoopRuntime(this)
    val r = mainRun
    assert(!r.reused)
    val works = lines(mainConf, r, DblpExtractJob.WorksDir).map(l => Wire.decode[WorkRecord](l))
    assert(works.forall(_.isRight), works.collect { case Left(e) => e })
    val ws = works.collect { case Right(w) => w }
    assert(
      ws.map(_.sourceRecordId).toSet == Set(
        "journals/synth/Alpha20",
        "conf/synth/Beta21",
        "conf/synth/Gamma21",
        "conf/synth/Delta21",
        "journals/synth/Repeat22",
        "conf/synth/2021",
        "journals/synth/Big23"
      )
    )
    val alpha = ws.find(_.sourceRecordId == "journals/synth/Alpha20").get
    assert(alpha.authors.map(_.rawName) == Vector("Ana Synth", "Jürgen Müller 0001", "Bo Example"))

    val mentions =
      lines(mainConf, r, DblpExtractJob.MentionsDir).map(l => Wire.decode[AuthorMention](l))
    assert(mentions.forall(_.isRight))
    assert(mentions.size == 17)
    assert(mentions.collect { case Right(m) => m.mentionId }.distinct.size == 17)

    val venues = lines(mainConf, r, DblpExtractJob.VenuesDir).map(l => Wire.decode[Venue](l))
    assert(
      venues.collect { case Right(v) => (v.sourceKey, v.name) }.toSet ==
        Set("journals/synth" -> "Synth. J.", "conf/synth" -> "SYNTHCONF")
    )

    val rejects =
      lines(mainConf, r, DblpExtractJob.RejectsDir).map(l => upickle.default.read[DblpReject](l))
    assert(
      rejects.map(_.reasonCode).sorted ==
        Vector("MALFORMED_XML", "MISSING_KEY", "MISSING_TITLE", "UNDECLARED_ENTITY")
    )
    rejects.foreach { j =>
      assert(j.schemaVersion == "dblp-reject-v1")
      assert(Wire.validate(j.provenance).isRight)
      assert(j.byteOffset >= 0 && j.excerpt.length <= 64)
    }

    // Provenance on every output record.
    (ws.map(_.provenance) ++ mentions.collect { case Right(m) => m.provenance } ++
      venues.collect { case Right(v) => v.provenance } ++ rejects.map(_.provenance)).foreach { p =>
      assert(p.runId == TestSupport.runId() && p.snapshot == TestSupport.Snapshot)
    }

    val expected = Map(
      "INPUT_RECORDS" -> 13L,
      "SKIPPED_ELEMENT" -> 1L,
      "SKIPPED_KEY_PREFIX" -> 1L,
      "MAP_ACCEPTED" -> 7L,
      "MAP_REJECTED" -> 4L,
      "ACCEPTED_WORKS" -> 7L,
      "REJECTED_RECORDS" -> 4L,
      "REJECT_MISSING_KEY" -> 1L,
      "REJECT_MISSING_TITLE" -> 1L,
      "REJECT_UNDECLARED_ENTITY" -> 1L,
      "REJECT_MALFORMED_XML" -> 1L,
      "REJECT_SCHEMA_FAILURE" -> 0L,
      "DUPLICATE_RECORDS" -> 0L,
      "CONFLICT_KEYS" -> 0L,
      "OVERSIZE_AUTHOR_TEAM" -> 1L,
      "PAIR_EXPANSION_POTENTIAL" -> 23L,
      "AUTHOR_MENTIONS_EMITTED" -> 17L,
      "VENUES_EMITTED" -> 2L,
      "VENUE_NAME_VARIANTS" -> 1L,
      "YEAR_MALFORMED" -> 1L,
      "DUPLICATE_AUTHOR_NAME" -> 1L,
      "ORCID_INVALID_DROPPED" -> 1L,
      "NO_AUTHORS" -> 1L,
      "VENUE_MISSING" -> 1L,
      "TEAM_SIZE_0" -> 1L,
      "TEAM_SIZE_1" -> 1L,
      "TEAM_SIZE_2" -> 2L,
      "TEAM_SIZE_3" -> 2L,
      "TEAM_SIZE_6_10" -> 1L
    )
    expected.foreach { case (k, v) => assert(counter(r, k) == v, k) }
    J01Counters.all.foreach(n => assert(r.report("counters")(J01Counters.Group).obj.contains(n), n))

    val team = r.report("teamStats")
    assert(team("maxTeamSize").num == 6)
    assert(team("maxTeamSourceRecordId").str == "journals/synth/Big23")
    assert(team("largestPairExpansion").num == 15)

    val fs = FileSystem.get(mainConf)
    assert(fs.exists(r.reportPath))
    assert(fs.exists(new Path(r.jobRoot, "_SUCCESS")))
    assert(
      r.jobRoot.toString.contains(
        s"/j01-dblp-extract/snapshot=${TestSupport.Snapshot}/run_id=run-v1-"
      )
    )
    assert(r.report("intermediateCodec").str == "org.apache.hadoop.io.compress.DefaultCodec")
  }

  test("deterministic output: many small splits give byte-identical part files to one split") {
    TestSupport.requireHadoopRuntime(this)
    val splitConf =
      conf(
        Seq(mainInput),
        dir("out-splits"),
        "mapreduce.input.fileinputformat.split.maxsize" -> "256"
      )
    val job = Job.getInstance(splitConf)
    FileInputFormat.addInputPath(job, new Path(mainInput.toUri))
    assert(new DblpXmlInputFormat().getSplits(job).size > 5, "the fixture must really be split")
    val a = dataFiles(mainConf, mainRun)
    val b = dataFiles(splitConf, run(splitConf))
    assert(a.nonEmpty)
    assert(a == b)
  }

  test(
    "idempotent: the same run ID and snapshot reuse the finished output; a partial one is refused"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val first = mainRun
    val again = run(mainConf)
    assert(again.reused)
    assert(again.jobRoot == first.jobRoot)
    assert(again.report == first.report)

    val partialRoot = dir("out-partial")
    val c = conf(Seq(mainInput), partialRoot, HadoopKeys.RunId -> TestSupport.runId('2'))
    val jobRoot = DblpExtractJob.run(c).map(_.jobRoot).toOption.get
    val fs = jobRoot.getFileSystem(c)
    fs.delete(new Path(jobRoot, "_SUCCESS"), false)
    val refused = DblpExtractJob.run(c)
    assert(refused.isLeft)
    assert(refused.left.toOption.get.head.contains("without _SUCCESS"))
    assert(fs.exists(jobRoot), "nothing is deleted")
  }

  test("duplicates are counted once and conflicting records with one key go to rejects") {
    TestSupport.requireHadoopRuntime(this)
    val d = dir("in-dups")
    val changedBeta = TestSupport.mainRecords(1).replace("Beta Results.", "Beta Results, Revised.")
    val second = writeFile(
      d,
      "dblp-second.xml",
      TestSupport.document(Vector(TestSupport.mainRecords(0), changedBeta)),
      "ISO-8859-1"
    )
    val c = conf(Seq(mainInput, second), dir("out-dups"))
    val r = run(c)
    assert(counter(r, "DUPLICATE_RECORDS") == 1L)
    assert(counter(r, "CONFLICT_KEYS") == 1L)
    assert(counter(r, "ACCEPTED_WORKS") == 6L)
    val keys = lines(c, r, DblpExtractJob.WorksDir).map(l =>
      Wire.decode[WorkRecord](l).toOption.get.sourceRecordId
    )
    assert(keys.count(_ == "journals/synth/Alpha20") == 1)
    assert(!keys.contains("conf/synth/Beta21"))
    val conflicts = lines(c, r, DblpExtractJob.RejectsDir)
      .map(l => upickle.default.read[DblpReject](l))
      .filter(_.reasonCode == "DUPLICATE_KEY_CONFLICT")
    assert(conflicts.map(_.dblpKey) == Vector(Some("conf/synth/Beta21"), Some("conf/synth/Beta21")))
    assert(conflicts.map(_.inputFile).distinct.size == 2)
  }

  test("gzip input is read whole by one mapper and gives the same works as plain input") {
    TestSupport.requireHadoopRuntime(this)
    val gz = gzip(dir("in-gz"), "dblp-main.xml.gz", TestSupport.mainDocument)
    val c = conf(Seq(gz), dir("out-gz"))
    val r = run(c)
    assert(
      lines(c, r, DblpExtractJob.WorksDir) == lines(mainConf, mainRun, DblpExtractJob.WorksDir)
    )
    assert(
      lines(c, r, DblpExtractJob.MentionsDir) ==
        lines(mainConf, mainRun, DblpExtractJob.MentionsDir)
    )
  }

  test(
    "repair D1: an unclosed record is rejected as UNCLOSED_RECORD and later records are kept, " +
      "the same for one split, many splits, and gzip"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val broken = "<article mdate=\"2020-01-01\" key=\"journals/synth/Broken20\">" +
      "<author>Bro Ken</author><title>Missing close.</title>"
    val afterOne = "<inproceedings mdate=\"2020-01-01\" key=\"conf/synth/AfterOne20\">" +
      "<author>Af Ter</author><title>After one.</title><year>2020</year></inproceedings>"
    val afterTwo = "<article mdate=\"2020-01-01\" key=\"journals/synth/AfterTwo20\">" +
      "<author>Af Ter Two</author><title>After two.</title><year>2020</year></article>"
    val doc = TestSupport.document(
      Vector(TestSupport.mainRecords(0), broken, afterOne, afterTwo, TestSupport.mainRecords(2))
    )
    val plainIn = writeFile(dir("in-unclosed"), "unclosed.xml", doc, "ISO-8859-1")
    val plain = conf(Seq(plainIn), dir("out-unclosed"))
    val split = conf(
      Seq(plainIn),
      dir("out-unclosed-splits"),
      "mapreduce.input.fileinputformat.split.maxsize" -> "64"
    )
    val gz = conf(
      Seq(gzip(dir("in-unclosed-gz"), "unclosed.xml.gz", doc)),
      dir("out-unclosed-gz")
    )
    val results = Vector(plain, split, gz).map(c => (c, run(c)))
    results.foreach { case (c, r) =>
      assert(counter(r, "REJECT_UNCLOSED_RECORD") == 1L)
      assert(counter(r, "REJECT_MALFORMED_XML") == 0L)
      assert(counter(r, "ACCEPTED_WORKS") == 4L, "Alpha20, AfterOne20, AfterTwo20, Gamma21")
      val keys = lines(c, r, DblpExtractJob.WorksDir)
        .map(l => Wire.decode[WorkRecord](l).toOption.get.sourceRecordId)
        .sorted
      assert(
        keys == Vector(
          "conf/synth/AfterOne20",
          "conf/synth/Gamma21",
          "journals/synth/AfterTwo20",
          "journals/synth/Alpha20"
        )
      )
      val rej = lines(c, r, DblpExtractJob.RejectsDir).map(upickle.default.read[DblpReject](_))
      assert(
        rej.map(r => (r.reasonCode, r.recordBytes)) == Vector(
          ("UNCLOSED_RECORD", broken.length.toLong)
        )
      )
      assert(rej.head.byteOffset == doc.indexOf(broken).toLong)
    }
    val works = results.map { case (c, r) => lines(c, r, DblpExtractJob.WorksDir).sorted }
    assert(works.distinct.size == 1, "one split, 64-byte splits, and gzip give the same works")
  }

  test("an oversize record is rejected with its size and does not stop the job") {
    TestSupport.requireHadoopRuntime(this)
    val huge = "<article mdate=\"2020-01-01\" key=\"journals/synth/Huge20\"><author>Huge</author>" +
      "<title>" + ("Long title words " * 400) + "</title><year>2020</year></article>"
    val doc = TestSupport.document(Vector(huge, TestSupport.mainRecords(2)))
    val c = conf(Seq(writeFile(dir("in-huge"), "huge.xml", doc, "ISO-8859-1")), dir("out-huge"))
    val r = run(c)
    assert(counter(r, "REJECT_OVERSIZE_RECORD") == 1L)
    assert(counter(r, "ACCEPTED_WORKS") == 1L)
    val rej = lines(c, r, DblpExtractJob.RejectsDir).map(l => upickle.default.read[DblpReject](l))
    assert(rej.map(_.reasonCode) == Vector("OVERSIZE_RECORD"))
    assert(rej.head.recordBytes == huge.length.toLong)
  }

  test("UTF-8 input with non-Latin text is decoded with the configured charset") {
    TestSupport.requireHadoopRuntime(this)
    val rec =
      "<article mdate=\"2020-01-01\" key=\"journals/synth/Uni20\"><author>Zoë Ångström</author>" +
        "<author>李 小龙</author><title>Ωmega 漢字 𝔘.</title><year>2020</year>" +
        "<journal>Synth. J.</journal></article>"
    val doc = TestSupport.document(Vector(rec), "UTF-8")
    val c = conf(
      Seq(writeFile(dir("in-utf8"), "utf8.xml", doc, "UTF-8")),
      dir("out-utf8"),
      HadoopKeys.DblpEncoding -> "UTF-8"
    )
    val r = run(c)
    val w = Wire.decode[WorkRecord](lines(c, r, DblpExtractJob.WorksDir).head).toOption.get
    assert(w.title == "Ωmega 漢字 𝔘.")
    assert(w.authors.map(_.normalizedName) == Vector("zoe angstrom", "李 小龙"))
  }

  test("work-links side record: ee, url, record type, publtype, input file, per work ID") {
    TestSupport.requireHadoopRuntime(this)
    val links = lines(mainConf, mainRun, DblpExtractJob.LinksDir)
      .map(l => upickle.default.read[scholarchain.hadoop.dblp.DblpWorkLinks](l))
    val works = lines(mainConf, mainRun, DblpExtractJob.WorksDir)
      .map(l => Wire.decode[WorkRecord](l).toOption.get)
    assert(links.map(_.workId).toSet == works.map(_.workId).toSet)
    assert(counter(mainRun, "WORK_LINKS_EMITTED") == 7L)
    val alpha = links.find(_.dblpKey == "journals/synth/Alpha20").get
    assert(alpha.recordType == "article")
    assert(alpha.mdate.contains("2020-01-01"))
    assert(alpha.ees == Vector("https://doi.org/10.0000/SYNTH.Alpha"))
    assert(alpha.urls == Vector("db/journals/synth/synth1.html#Alpha20"))
    assert(alpha.inputFiles == Vector(new Path(mainInput.toUri).toString))
    assert(alpha.provenance.runId == TestSupport.runId())
    assert(links.find(_.dblpKey == "conf/synth/2021").map(_.recordType).contains("proceedings"))
  }

  test("several inputs in one run: one snapshot, per-input counters, input files recorded") {
    TestSupport.requireHadoopRuntime(this)
    val d = dir("in-multi")
    val a =
      writeFile(d, "a.xml", TestSupport.document(TestSupport.mainRecords.take(4)), "ISO-8859-1")
    val bDir = Files.createDirectories(workDir.resolve("in-multi-dir"))
    writeFile(bDir, "b.xml", TestSupport.document(TestSupport.mainRecords.drop(8)), "ISO-8859-1")
    val c = conf(Seq(a, bDir), dir("out-multi"))
    val r = run(c)
    val inputs = r.report("inputs").arr
    assert(inputs.size == 2)
    assert(inputs.map(_("inputRecords").num.toLong) == Seq(4L, 5L))
    assert(inputs.map(_("mapAccepted").num.toLong) == Seq(4L, 3L))
    assert(r.report("counters")(J01Counters.InputGroup)("INPUT_00_RECORDS").num == 4)
    assert(r.report("counters")(J01Counters.InputGroup)("INPUT_01_RECORDS").num == 5)
    assert(counter(r, "ACCEPTED_WORKS") == 7L)
    val works =
      lines(c, r, DblpExtractJob.WorksDir).map(l => Wire.decode[WorkRecord](l).toOption.get)
    assert(works.forall(w => w.provenance.snapshot == TestSupport.Snapshot))
    val links = lines(c, r, DblpExtractJob.LinksDir)
      .map(l => upickle.default.read[scholarchain.hadoop.dblp.DblpWorkLinks](l))
    val byFile = links.groupBy(_.inputFiles.head.split("/").last).view.mapValues(_.size).toMap
    assert(byFile == Map("a.xml" -> 4, "b.xml" -> 3))
  }

  test("configuration errors fail before any job is submitted") {
    TestSupport.requireHadoopRuntime(this)
    val c = conf(
      Seq(mainInput),
      dir("out-bad"),
      HadoopKeys.DblpDtd -> workDir.resolve("missing.dtd").toUri.toString
    )
    val r = DblpExtractJob.run(c)
    assert(r.left.toOption.exists(_.exists(_.contains("not found"))))
    assert(!Files.exists(workDir.resolve("out-bad").resolve("j01-dblp-extract")))
    assert(
      new String(Files.readAllBytes(mainInput), StandardCharsets.ISO_8859_1).contains("<dblp>")
    )
  }
}
