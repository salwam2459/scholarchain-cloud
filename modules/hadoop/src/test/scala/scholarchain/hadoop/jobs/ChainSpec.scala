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
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind, OrcidProfile}
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.common.{ChainKeys, HadoopKeys, JobResult}
import scholarchain.hadoop.matching.*
import scholarchain.hadoop.sources.SourceFixtures.*

/**
 * J01 -> J09 end to end with LocalJobRunner (HadoopPipeline scope `full`) on the main DBLP fixture
 * plus synthetic enrichment files. Every test needs the Hadoop runtime and cancels on Windows.
 *
 * Fixture facts: DBLP Alpha20 has DOI 10.0000/synth.alpha and its first author ORCID
 * 0000-0000-0000-001X; DBLP Beta21 has arXiv 0000.00001. OpenAlex W100 (requested alpha) carries
 * the same DOI and arXiv ID, so W100 links to two DBLP works (an exact conflict). OpenAlex W200 was
 * requested for 10.0000/synth.beta but returns another DOI. 10.0000/synth.missing was requested and
 * found nowhere.
 */
class ChainSpec extends AnyFunSuite with BeforeAndAfterAll {

  private lazy val workDir: JPath = Files.createTempDirectory("scholarchain-chain-spec")

  override def afterAll(): Unit =
    if (!TestSupport.isWindows && Files.exists(workDir))
      Files.walk(workDir).sorted(Comparator.reverseOrder()).iterator().asScala.foreach(Files.delete)

  private def file(dir: String, name: String, lines: Seq[String]): JPath = {
    val d = Files.createDirectories(workDir.resolve(dir))
    Files.write(d.resolve(name), (lines.mkString("\n") + "\n").getBytes(StandardCharsets.UTF_8))
  }

  private lazy val inputs: Map[String, String] = {
    val dblp = file("in", "dblp.xml", Seq(TestSupport.mainDocument))
    Files.write(dblp, TestSupport.mainDocument.getBytes(StandardCharsets.ISO_8859_1))
    val w200Authors = Seq(
      ujson.Obj(
        "raw_author_name" -> "Ana Synth",
        "author" -> ujson.Obj("id" -> "https://openalex.org/A3")
      ),
      ujson.Obj(
        "raw_author_name" -> "Carla Exemple",
        "author" -> ujson.Obj("id" -> "https://openalex.org/A4")
      )
    )
    val oa1 = file("in/oa-a", "works.jsonl", Seq(openAlex(), "{not json"))
    val oa2 = file(
      "in/oa-b",
      "works.jsonl",
      Seq(
        openAlex(),
        openAlex(
          requested = "10.0000/synth.beta",
          returned = Some("https://doi.org/10.0000/alias.beta"),
          id = "https://openalex.org/W200",
          title = "Beta Results.",
          authors = w200Authors
        )
      )
    )
    val cr = file("in/cr", "works.jsonl", Seq(crossref(year = 2019)))
    val orc = file(
      "in/orcid",
      "orcid-minimized.jsonl",
      Seq(orcid(), orcid(requested = orcidFor(2), recordOrcid = orcidFor(4)))
    )
    val req = file(
      "in/slice",
      "dois.tsv",
      Seq(
        doiRequestHeader,
        doiRequest(),
        doiRequest("10.0000/synth.beta", "conf/synth/Beta21"),
        doiRequest("10.0000/synth.missing", "conf/synth/Gamma21")
      )
    )
    val sOa = file(
      "in/status-oa",
      "status.tsv",
      Seq(
        "10.0000/synth.alpha\tok\t200\t1\tt",
        "10.0000/synth.beta\tok\t200\t1\tt",
        "10.0000/synth.missing\tmiss\t404\t1\tt"
      )
    )
    val sCr = file(
      "in/status-cr",
      "status.tsv",
      Seq(
        "10.0000/synth.alpha\tok\t200\t1\tt",
        "10.0000/synth.beta\tmiss\t404\t1\tt",
        "10.0000/synth.missing\tmiss\t404\t1\tt"
      )
    )
    val sOr = file(
      "in/status-orcid",
      "status.tsv",
      Seq(s"${orcidFor(1)}\tok\t200\t1\tt", s"${orcidFor(2)}\terror-too-large\t000\t1\tt")
    )
    def u(p: JPath*) = p.map(_.toUri.toString).mkString(",")
    Map(
      HadoopKeys.DblpInput -> u(dblp),
      ChainKeys.J02OpenAlex -> u(oa1, oa2),
      ChainKeys.J02Crossref -> u(cr),
      ChainKeys.J02Orcid -> u(orc),
      ChainKeys.J02DoiRequests -> u(req),
      ChainKeys.J02StatusOpenAlex -> u(sOa),
      ChainKeys.J02StatusCrossref -> u(sCr),
      ChainKeys.J02StatusOrcid -> u(sOr)
    )
  }

  private def conf(out: String, extra: (String, String)*): Configuration = {
    val c = new Configuration()
    c.set("mapreduce.framework.name", "local")
    c.set("fs.defaultFS", "file:///")
    c.set("hadoop.tmp.dir", workDir.resolve("hadoop-tmp").toString)
    val dtd = TestSupport.testDtdPath(Files.createDirectories(workDir.resolve("dtd")))
    (inputs ++ Map(
      HadoopKeys.RunId -> TestSupport.runId('5'),
      HadoopKeys.Snapshot -> TestSupport.Snapshot,
      ChainKeys.SnapshotOpenAlex -> snapshots.openAlex,
      ChainKeys.SnapshotCrossref -> snapshots.crossref,
      ChainKeys.SnapshotOrcid -> snapshots.orcid,
      HadoopKeys.OutputRoot -> workDir.resolve(out).toUri.toString,
      HadoopKeys.DblpDtd -> dtd.toUri.toString,
      HadoopKeys.DblpEncoding -> "ISO-8859-1",
      HadoopKeys.DblpRecordTypes -> "article,inproceedings,proceedings",
      HadoopKeys.DblpKeyPrefixes -> "journals/,conf/",
      HadoopKeys.DblpMaxRecordBytes -> "4096",
      HadoopKeys.TeamOversizeThreshold -> "5",
      HadoopKeys.TeamMaxExpansionSize -> "6",
      HadoopKeys.RejectExcerptChars -> "64",
      ChainKeys.MaxLineBytes -> "100000",
      ChainKeys.MaxPostings -> "50",
      ChainKeys.BlockMaxSize -> "50",
      ChainKeys.BlockMaxCoauthorKeys -> "5",
      HadoopKeys.IntermediateCodec -> "org.apache.hadoop.io.compress.DefaultCodec",
      HadoopKeys.OutputCodec -> "org.apache.hadoop.io.compress.GzipCodec"
    ) ++ Seq(
      HadoopKeys.J01Reducers,
      HadoopKeys.J07Reducers,
      HadoopKeys.J08Reducers,
      ChainKeys.J02Reducers,
      ChainKeys.J03Reducers,
      ChainKeys.J04Reducers,
      ChainKeys.J05Reducers,
      ChainKeys.J06Reducers,
      ChainKeys.J09Reducers
    ).map(_ -> "2") ++ extra.toMap)
      .foreach { case (k, v) => c.set(k, v) }
    c
  }

  private def full(c: Configuration): Map[String, JobResult] =
    HadoopPipeline.runFull(c).fold(e => fail(e.mkString("; ")), _.toMap)
  private def lines(c: Configuration, r: JobResult, sub: String): Vector[String] =
    OutputFiles.readDir(r.jobRoot.getFileSystem(c), new Path(r.jobRoot, sub), c)
  private def ctrOf(r: JobResult, group: String, name: String): Long =
    r.report("counters")(group)(name).num.toLong
  private def candidate(line: String): MatchCandidate =
    Wire.decode[MatchCandidate](line).fold(e => fail(e.mkString("; ")), identity)

  private lazy val mainConf = conf("out-main")
  private lazy val main = full(mainConf)

  test("J02: one normalizer per source, duplicates merged, versioned rejects, hazards counted") {
    TestSupport.requireHadoopRuntime(this)
    val r = main(SourceNormalizeJob.Name)
    val g = SourceNormalizeJob.ctr.group
    Map(
      "ACCEPTED_OPENALEX" -> 2L,
      "ACCEPTED_CROSSREF" -> 1L,
      "ACCEPTED_ORCID" -> 1L,
      "ACCEPTED_DOI_REQUEST" -> 3L,
      "HEADER_ROW" -> 1L,
      "DUPLICATE_RECORDS" -> 1L,
      "REJECT_MALFORMED_JSON" -> 1L,
      "REJECT_ORCID_MISMATCH" -> 1L,
      "OPENALEX_DOI_MISMATCH_REQUESTED_USED" -> 1L,
      "FETCH_GAP_OPENALEX_MISS" -> 1L,
      "FETCH_GAP_CROSSREF_MISS" -> 2L,
      "FETCH_GAP_ORCID_ERROR_TOO_LARGE" -> 1L,
      "FETCH_OK" -> 4L
    ).foreach { case (k, v) => assert(ctrOf(r, g, k) == v, k) }
    val works =
      lines(mainConf, r, SourceNormalizeJob.WorksDir).map(Wire.decode[WorkRecord](_).toOption.get)
    assert(works.map(_.sourceRecordId).sorted == Vector("10.0000/synth.alpha", "W100", "W200"))
    assert(
      works.find(_.sourceRecordId == "W200").flatMap(_.doi).contains("10.0000/synth.beta"),
      "join on requested_doi"
    )
    val rejects = lines(mainConf, r, StageKeys.RejectsDir).map(upickle.default.read[StageReject](_))
    assert(rejects.map(_.reasonCode).sorted == Vector("MALFORMED_JSON", "ORCID_MISMATCH"))
    assert(rejects.forall(_.schemaVersion == "hadoop-stage-reject-v1"))
    val fs = r.jobRoot.getFileSystem(mainConf)
    assert(fs.exists(new Path(r.jobRoot, s"${StageKeys.RejectsDir}/source=openalex")))
    assert(fs.exists(new Path(r.jobRoot, s"${StageKeys.RejectsDir}/source=orcid")))
    assert(r.report("joinHazards")("orcidDiscarded")("errorTooLarge").num == 1)
    assert(ctrOf(r, g, "REJECT_SCHEMA_FAILURE") == 0L, "the stricter core validators reject none")
    val profiles = lines(mainConf, r, SourceNormalizeJob.ProfilesDir)
      .map(l => Wire.decode[OrcidProfile](l).fold(e => fail(e.mkString("; ")), identity))
    assert(profiles.map(_.orcid) == Vector(orcidFor(1)))
    assert(profiles.forall(_.schemaVersion == "orcid-profile-v1"))
    works.foreach(w =>
      assert(Set(snapshots.openAlex, snapshots.crossref).contains(w.provenance.snapshot))
    )
  }

  test("J03: identifiers indexed by normalized value; requested-DOI match counters") {
    TestSupport.requireHadoopRuntime(this)
    val r = main(ExactIdentifierIndexJob.Name)
    val g = ExactIdentifierIndexJob.ctr.group
    Map(
      "REQUESTED_DOIS" -> 3L,
      "REQUESTED_WITH_OPENALEX" -> 2L,
      "REQUESTED_WITH_CROSSREF" -> 1L,
      "REQUESTED_WITH_DBLP_WORK" -> 1L,
      "REQUESTED_MISSING_BOTH" -> 1L
    ).foreach { case (k, v) => assert(ctrOf(r, g, k) == v, k) }
    val idx = lines(mainConf, r, ExactIdentifierIndexJob.IndexDir).map(
      upickle.default.read[IdentifierIndexEntry](_)
    )
    val alpha = idx.find(e => e.scheme == "doi" && e.value == "10.0000/synth.alpha").get
    assert(
      alpha.sources == Vector("CROSSREF", "DBLP", "OPENALEX"),
      "SYNTH.Alpha and synth.alpha meet"
    )
    val orcidEntry = idx.find(e => e.scheme == "orcid" && e.value == orcidFor(1)).get
    assert(orcidEntry.postings.map(_.kind).toSet == Set("mention", "profile"))
  }

  test(
    "J04: exact matches across sources; a conflicting identifier links nothing; unmatched records"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val r = main(ExactIdentifierJoinJob.Name)
    val g = ExactIdentifierJoinJob.ctr.group
    val matches =
      lines(mainConf, r, ExactIdentifierJoinJob.MatchesDir).map(upickle.default.read[ExactMatch](_))
    val ww = matches.filter(_.kind == ExactMatch.WorkWork).map(m => Set(m.sourceA, m.sourceB))
    assert(ww.count(_ == Set("DBLP", "OPENALEX")) == 1, "W100 to Alpha by DOI only")
    assert(
      ww.count(_ == Set("DBLP", "CROSSREF")) == 1 && ww.count(_ == Set("OPENALEX", "CROSSREF")) == 1
    )
    // OpenAlex gives arXiv 0000.00001 to W100 and W200: a J03 identifier conflict, so J04 links
    // nothing through it: Beta-W100 and Beta-W200 are skipped (same-source W100, W200 never link).
    val j03 = main(ExactIdentifierIndexJob.Name)
    assert(ctrOf(j03, ExactIdentifierIndexJob.ctr.group, "CONFLICT_IDENTIFIERS") == 1L)
    val idConflicts = lines(mainConf, j03, ExactIdentifierIndexJob.ConflictsDir)
      .map(upickle.default.read[IdentifierConflict](_))
      .map(c => (c.scheme, c.value, c.source, c.entityIds))
    assert(
      idConflicts == Vector(
        (
          "arxiv",
          "0000.00001",
          "OPENALEX",
          Vector("work:v1:openalex:W100", "work:v1:openalex:W200")
        )
      )
    )
    assert(ctrOf(r, g, "LINKS_SKIPPED_CONFLICT") == 2L)
    assert(!matches.exists(_.identifiers.exists(_.startsWith("arxiv|"))))
    assert(ctrOf(r, g, "EXACT_CONFLICT") == 0L)
    assert(matches.exists(m => m.kind == ExactMatch.MentionProfile))
    matches.foreach(m => assert(m.entityA.compareTo(m.entityB) < 0))
    val unmatchedWorks = lines(mainConf, r, ExactIdentifierJoinJob.UnmatchedWorksDir).map(
      Wire.decode[WorkRecord](_).toOption.get.workId
    )
    assert(
      unmatchedWorks.contains("work:v1:openalex:W200") && !unmatchedWorks.contains(
        "work:v1:dblp:journals/synth/Alpha20"
      )
    )
    assert(ctrOf(r, g, "MATCHED_WORKS_DBLP") == 1L)
  }

  test(
    "J04 conflict and duplicates: a work exactly linked to two works of one source is an exact conflict"
  ) {
    TestSupport.requireHadoopRuntime(this)
    // Hand-built J03 index entries, so the J04 join is checked in isolation:
    //  - doi 10.0000/j04.x links DBLP X and OpenAlex W1; the entry is listed twice (duplicate input),
    //  - arxiv 0000.10001 links DBLP X and OpenAlex W2, so X has two OpenAlex works: EXACT_CONFLICT,
    //  - arxiv 0000.20002 is flagged as a J03 conflict (OpenAlex W3 and W4): no work link through it,
    //  - orcid 0000-0000-0000-0099 joins two mentions and one ORCID profile (never a conflict),
    //  - one malformed line goes to the versioned rejects.
    val x = "work:v1:dblp:journals/j04/X"
    val y = "work:v1:dblp:journals/j04/Y"
    val Seq(w1, w2, w3, w4) = (1 to 4).map(i => s"work:v1:openalex:W90$i")
    val (m1, m2) = ("mention:v1:dblp:journals/j04/X#1", "mention:v1:openalex:W901#1")
    val profile = "researcher:v1:orcid:0000-0000-0000-0099"
    def prov(id: String) = Provenance(
      SchemaVersions.Provenance.current,
      SourceType.ScholarChain,
      id,
      TestSupport.Snapshot,
      TestSupport.runId('5'),
      ExactIdentifierIndexJob.Producer,
      Some("hadoop-identifiers-v1"),
      Vector.empty
    )
    def work(scheme: String, value: String, id: String, src: String) =
      IdentifierPosting(scheme, value, IdentifierPosting.Work, id, src, id, Some(id))
    def entry(scheme: String, value: String, conflict: Boolean, ps: IdentifierPosting*) =
      upickle.default.write(
        IdentifierIndexEntry(
          IdentifierIndexEntry.SchemaVersion,
          scheme,
          value,
          ps.toVector,
          ps.map(_.source).distinct.sorted.toVector,
          conflict,
          prov(s"$scheme|$value")
        )
      )
    val doiX = entry(
      "doi",
      "10.0000/j04.x",
      false,
      work("doi", "10.0000/j04.x", x, "DBLP"),
      work("doi", "10.0000/j04.x", w1, "OPENALEX"),
      IdentifierPosting(
        "doi",
        "10.0000/j04.x",
        IdentifierPosting.Request,
        x,
        "DOI_REQUEST",
        "k",
        Some(x)
      )
    )
    val arxivX = entry(
      "arxiv",
      "0000.10001",
      false,
      work("arxiv", "0000.10001", x, "DBLP"),
      work("arxiv", "0000.10001", w2, "OPENALEX")
    )
    val arxivY = entry(
      "arxiv",
      "0000.20002",
      true,
      work("arxiv", "0000.20002", y, "DBLP"),
      work("arxiv", "0000.20002", w3, "OPENALEX"),
      work("arxiv", "0000.20002", w4, "OPENALEX")
    )
    val o = "0000-0000-0000-0099"
    val orcidE = entry(
      "orcid",
      o,
      false,
      IdentifierPosting("orcid", o, IdentifierPosting.Mention, m1, "DBLP", "X", Some(x)),
      IdentifierPosting("orcid", o, IdentifierPosting.Mention, m2, "OPENALEX", "W901", Some(w1)),
      IdentifierPosting("orcid", o, IdentifierPosting.Profile, profile, "ORCID", o, None)
    )
    val index1 = file("in-j04/index/scheme=a", "part-r-00000", Seq(doiX, arxivX, "{broken"))
    file("in-j04/index/scheme=b", "part-r-00000", Seq(doiX, arxivY, orcidE))
    val works = Files.createDirectories(workDir.resolve("in-j04/works"))
    val c = conf(
      "out-j04",
      ChainKeys.J04Index -> index1.getParent.getParent.toUri.toString,
      ChainKeys.J04Works -> works.toUri.toString
    )
    val r = ExactIdentifierJoinJob.run(c).fold(e => fail(e.mkString("; ")), identity)
    val g = ExactIdentifierJoinJob.ctr.group
    Map(
      "MAP_ACCEPTED" -> 5L,
      "MAP_REJECTED" -> 1L,
      "REJECT_SCHEMA_FAILURE" -> 1L,
      "REJECTED_RECORDS" -> 1L,
      "LINK_HALVES" -> 12L, // doi twice (2 x 2), arxiv X (2), orcid 3 links (6)
      "LINKS_SKIPPED_CONFLICT" -> 2L, // Y-W3 and Y-W4; W3-W4 share a source and never link
      "ENTITIES" -> 6L, // X, W1, W2, two mentions, the profile
      "EXACT_MATCHES" -> 5L,
      "EXACT_MATCHES_WORK_WORK" -> 2L,
      "EXACT_MATCHES_MENTION_MENTION" -> 1L,
      "EXACT_MATCHES_MENTION_PROFILE" -> 2L,
      "EXACT_CONFLICT" -> 1L
    ).foreach { case (k, v) => assert(ctrOf(r, g, k) == v, k) }

    val matches =
      lines(c, r, ExactIdentifierJoinJob.MatchesDir).map(upickle.default.read[ExactMatch](_))
    val ww =
      matches.filter(_.kind == ExactMatch.WorkWork).map(m => (m.entityA, m.entityB, m.identifiers))
    assert(
      ww.sortBy(_._2) == Vector(
        (x, w1, Vector("doi|10.0000/j04.x")),
        (x, w2, Vector("arxiv|0000.10001"))
      ),
      "the duplicated doi entry yields one match with one identifier"
    )
    assert(!matches.exists(m => Set(m.entityA, m.entityB).exists(Set(y, w3, w4))))
    assert(matches.map(m => (m.entityA, m.entityB)).distinct.size == matches.size)

    val conflicts = lines(c, r, ExactIdentifierJoinJob.ConflictsDir)
      .map(upickle.default.read[ExactConflict](_))
    assert(conflicts.size == 1)
    val cf = conflicts.head
    assert(cf.schemaVersion == ExactConflict.SchemaVersion)
    assert((cf.entityId, cf.otherSource, cf.others) == (x, "OPENALEX", Vector(w1, w2)))
    assert(cf.identifiers == Vector("arxiv|0000.10001", "doi|10.0000/j04.x"))
    assert(
      cf.provenance.runId == TestSupport
        .runId('5') && cf.provenance.derivedFrom == Vector(x, w1, w2)
    )

    val rejects = lines(c, r, StageKeys.RejectsDir).map(upickle.default.read[StageReject](_))
    assert(rejects.map(_.reasonCode) == Vector(StageRejectReason.SchemaFailure))
    assert(
      r.jobRoot.getFileSystem(c).exists(new Path(r.jobRoot, s"${StageKeys.RejectsDir}/input=index"))
    )
  }

  test("J05 and J06: bounded blocks give feature-only candidates; no decisions") {
    TestSupport.requireHadoopRuntime(this)
    val blocks = lines(mainConf, main(BlockingKeyJob.Name), BlockingKeyJob.BlocksDir)
      .map(upickle.default.read[BlockRecord](_))
    assert(
      blocks.forall(b =>
        b.size >= 2 && b.size <= 50 && b.members.map(_.entityId) == b.members.map(_.entityId).sorted
      )
    )
    assert(blocks.exists(_.blockKey == "M0|example|b"))
    val cands = lines(mainConf, main(CandidateJoinJob.Name), CandidateJoinJob.CandidatesDir)
      .map(candidate)
    val ana = cands.find(c =>
      c.kind == MatchCandidateKind.Mention &&
        Set(c.sourceA, c.sourceB) == Set(SourceType.Dblp, SourceType.OpenAlex) &&
        c.blockKeys.contains("M0|synth|a")
    )
    assert(ana.isDefined, "DBLP Beta's Ana and OpenAlex W200's Ana")
    assert(
      ctrOf(main(CandidateJoinJob.Name), CandidateJoinJob.ctr.group, "REJECT_SCHEMA_FAILURE") == 0L
    )
    cands.foreach { c =>
      assert(c.schemaVersion == SchemaVersions.MatchCandidate.current)
      assert(
        c.entityA.compareTo(
          c.entityB
        ) < 0 && c.workA != c.workB || c.kind == MatchCandidateKind.Work
      )
      assert(c.features.map(_._1) == c.features.map(_._1).sorted)
      assert(!upickle.default.write(c).toLowerCase.contains("decision"))
    }
    assert(cands.map(_.candidateKey).distinct.size == cands.size)
  }

  test(
    "J05 oversize policy: a level-0 block above max-size is recorded, and a fallback key rescues a pair"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val c = conf("out-small-blocks", ChainKeys.BlockMaxSize -> "2")
    val rs = full(c)
    val r5 = rs(BlockingKeyJob.Name)
    assert(ctrOf(r5, BlockingKeyJob.ctr.group, "OVERSIZE_BLOCK") >= 1L)
    val over = lines(c, r5, BlockingKeyJob.OversizeDir).map(upickle.default.read[OversizeBlock](_))
    assert(over.exists(o => o.blockKey == "M0|example|b" && o.size == 3 && o.maxBlockSize == 2))
    assert(r5.report("largestBlockingGroup")("oversize").bool)
    val cands = lines(c, rs(CandidateJoinJob.Name), CandidateJoinJob.CandidatesDir)
      .map(candidate)
    val bo = cands.filter(x => x.blockKeys.exists(_.startsWith("M1|example|b|")))
    assert(bo.nonEmpty, "DBLP Bo and OpenAlex Bo (both 2020) meet in M1|example|b|y2020")
    assert(bo.forall(!_.blockKeys.contains("M0|example|b")))
  }

  test("J09: partitioned export tables with a manifest; every record has provenance") {
    TestSupport.requireHadoopRuntime(this)
    val r = main(GraphCandidateExportJob.Name)
    val fs = r.jobRoot.getFileSystem(mainConf)
    val manifestPath = new Path(r.jobRoot, "_reports/export-manifest.json")
    assert(fs.exists(manifestPath))
    val manifest = upickle.default.read[ujson.Value](
      new String(fs.open(manifestPath).readAllBytes(), StandardCharsets.UTF_8)
    )
    val tables = manifest("tables").arr.map(t => t("table").str -> t("records").num.toLong).toMap
    assert(tables("works") == 10L, "7 DBLP + 2 OpenAlex + 1 Crossref")
    assert(tables("pair-candidates") == 23L && tables("teams") == 6L)
    assert(tables("exact-matches") > 0 && tables("match-candidates") > 0)
    assert(
      fs.exists(new Path(r.jobRoot, "export/works/source=dblp")) && fs.exists(
        new Path(r.jobRoot, "export/works/source=openalex")
      )
    )
    assert(fs.exists(new Path(r.jobRoot, "export/pair-candidates/year=2020")))
    val exported = lines(mainConf, r, "export/works").map(ujson.read(_))
    assert(exported.forall(_("provenance")("runId").str == TestSupport.runId('5')))
    assert(ctrOf(r, GraphCandidateExportJob.ctr.group, "REJECTED_RECORDS") == 0L)
  }

  test(
    "J09 author-affiliations: core records derived from source-extras, counted, in the manifest"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val r = main(GraphCandidateExportJob.Name)
    val fs = r.jobRoot.getFileSystem(mainConf)
    val g = GraphCandidateExportJob.ctr.group
    val manifest = upickle.default.read[ujson.Value](
      new String(
        fs.open(new Path(r.jobRoot, "_reports/export-manifest.json")).readAllBytes(),
        StandardCharsets.UTF_8
      )
    )
    val entry = manifest("tables").arr.find(_("table").str == "author-affiliations").get
    assert(entry("path").str == "export/author-affiliations")
    assert(entry("schemaVersion").str == "author-affiliation-v1" && entry("contract").str == "core")
    assert(entry("partitionColumn").str == "source" && entry("derivedFrom").str == "source-extras")
    // OpenAlex W100 Ana (institution + raw string) and Crossref alpha Ana (raw only); W100 is read
    // twice in J02 but merged there. Bo and the W200 authors have no affiliation.
    assert(entry("records").num.toLong == 2L)
    assert(ctrOf(r, g, "EXPORTED_AUTHOR_AFFILIATIONS") == 2L)
    assert(ctrOf(r, g, "AFFILIATION_RECORDS_DERIVED") == 2L)
    assert(ctrOf(r, g, "AFFILIATION_RECORDS_REJECTED") == 0L)
    assert(ctrOf(r, g, "AFFILIATION_MENTIONS_WITHOUT_AFFILIATION") == 4L)
    assert(ctrOf(r, g, "AFFILIATION_INSTITUTION_IDS_TRUNCATED") == 0L)
    assert(r.report("counters")(g).obj.contains("AFFILIATION_RAW_AFFILIATIONS_TRUNCATED"))
    assert(fs.exists(new Path(r.jobRoot, "export/author-affiliations/source=openalex")))
    assert(fs.exists(new Path(r.jobRoot, "export/author-affiliations/source=crossref")))
    val affs = lines(mainConf, r, "export/author-affiliations").map(l =>
      Wire.decode[AuthorAffiliation](l).fold(e => fail(e.mkString("; ")), identity)
    )
    val mentionIds = lines(mainConf, r, "export/author-mentions")
      .map(l => Wire.decode[AuthorMention](l).toOption.get.mentionId)
      .toSet
    assert(affs.forall(a => mentionIds.contains(a.mentionId)))
    assert(affs.forall(_.provenance.runId == TestSupport.runId('5')))
    val oa = affs.find(_.source == SourceType.OpenAlex).get
    assert(
      oa.institutionIds.nonEmpty && oa.rawAffiliations == Vector("Synthetic University, Nowhere")
    )
    val cr = affs.find(_.source == SourceType.Crossref).get
    assert(cr.institutionIds.isEmpty && cr.rawAffiliations == Vector("Synthetic University"))
    assert(ctrOf(r, g, "REJECTED_RECORDS") == 0L)
  }

  test(
    "J09 author-affiliations: an invalid derived record is rejected, counted, and not exported"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val upstream = main(GraphCandidateExportJob.Name).report("inputs")
    val base = scholarchain.hadoop.sources.SourceNormalizers.openAlex(openAlex(), ctx) match {
      case scholarchain.hadoop.sources.SourceOutcome.Accepted(b) => b.extras.get
      case other                                                 => fail(other.toString)
    }
    val wrong = MentionId.of(SourceType.OpenAlex, "W999", 1).toOption.get
    val bad = base.copy(affiliations = base.affiliations.map(_.copy(mentionId = wrong)))
    val extrasFile = file("in/bad-extras", "part-00000", Seq(upickle.default.write(bad)))
    val c = conf("out-bad-affiliation")
    GraphCandidateExportJob.inputTableNames.foreach { t =>
      c.set(ChainKeys.j09Input(t), upstream(t).arr.map(_.str).mkString(","))
    }
    c.set(ChainKeys.j09Input("source-extras"), extrasFile.getParent.toUri.toString)
    val r = GraphCandidateExportJob.run(c).fold(e => fail(e.mkString("; ")), identity)
    val g = GraphCandidateExportJob.ctr.group
    assert(ctrOf(r, g, "AFFILIATION_RECORDS_REJECTED") == 1L, "Ana's entry has a wrong mention ID")
    assert(ctrOf(r, g, "AFFILIATION_RECORDS_DERIVED") == 0L)
    assert(ctrOf(r, g, "EXPORTED_AUTHOR_AFFILIATIONS") == 0L)
    assert(
      ctrOf(r, g, "EXPORTED_SOURCE_EXTRAS") == 1L,
      "the extras record itself is still exported"
    )
    val rejects = lines(c, r, "rejects/schema=hadoop-stage-reject-v1/table=author_affiliations")
      .map(upickle.default.read[StageReject](_))
    assert(rejects.size == 1)
    assert(rejects.head.reasonCode == StageRejectReason.SchemaFailure)
    assert(rejects.head.reasons.exists(_.contains("mentionId")))
  }

  test(
    "determinism: a second full run (new run ID, other reducer counts) is logically equivalent"
  ) {
    TestSupport.requireHadoopRuntime(this)
    val other = conf(
      "out-second",
      HadoopKeys.RunId -> TestSupport.runId('6'),
      ChainKeys.J02Reducers -> "1",
      ChainKeys.J03Reducers -> "3",
      ChainKeys.J05Reducers -> "1",
      ChainKeys.J09Reducers -> "3"
    )
    val second = full(other)
    def logical(
        c: Configuration,
        rs: Map[String, JobResult],
        runId: String
    ): Map[String, Vector[String]] =
      Vector(
        SourceNormalizeJob.Name -> SourceNormalizeJob.WorksDir,
        ExactIdentifierIndexJob.Name -> ExactIdentifierIndexJob.IndexDir,
        ExactIdentifierJoinJob.Name -> ExactIdentifierJoinJob.MatchesDir,
        BlockingKeyJob.Name -> BlockingKeyJob.BlocksDir,
        CandidateJoinJob.Name -> CandidateJoinJob.CandidatesDir,
        GraphCandidateExportJob.Name -> GraphCandidateExportJob.ExportDir
      ).map { case (j, d) =>
        s"$j/$d" -> lines(c, rs(j), d).map(_.replace(runId, "RUN")).sorted
      }.toMap
    val a = logical(mainConf, main, TestSupport.runId('5'))
    val b = logical(other, second, TestSupport.runId('6'))
    assert(a.values.forall(_.nonEmpty))
    assert(a == b)
  }
}
