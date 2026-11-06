package scholarchain.hadoop.jobs

import org.apache.hadoop.fs.Path
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.common.StageSettings
import scholarchain.hadoop.dblp.{DblpNormalizer, DblpOutcome, DblpRecordParser}

/** J07 team building and J08 pair building, without the Hadoop runtime (runs everywhere). */
class TeamAndPairSpec extends AnyFunSuite {

  private val parser = new DblpRecordParser(TestSupport.entities)
  private val stage =
    StageSettings(TestSupport.runId('7'), TestSupport.Snapshot, new Path("/o"), 1, "c", None, 64, 5)

  private def work(authors: Int, key: String = "journals/synth/T", year: String = "2020") = {
    val xml = s"""<article key="$key">""" +
      (1 to authors).map(i => s"<author>Author $i</author>").mkString +
      s"<title>T.</title><year>$year</year></article>"
    DblpNormalizer.normalize(parser.parse(xml).toOption.get, TestSupport.context()) match {
      case a: DblpOutcome.Accepted => a.work
      case other                   => fail(other.toString)
    }
  }

  private def team(n: Int, year: String = "2020"): MentionPublicationTeam =
    PublicationTeamJob.build(stage, work(n, year = year)).toOption.get.get._1

  private def pairs(n: Int): Vector[MentionPairCandidate] =
    CoauthorPairExpansionJob.expand(stage, team(n)).toOption.get._1

  test("J07: a team holds every author slot in order, with valid core records and provenance") {
    val w = work(3)
    val (t, papers) = PublicationTeamJob.build(stage, w).toOption.get.get
    assert(Wire.validate(t).isRight)
    assert(t.memberMentionIds == w.authors.map(_.mentionId))
    assert(t.teamSize == 3 && t.year.contains(2020))
    assert(
      papers.map(p => (p.mentionId, p.authorPosition)) == w.authors.map(a =>
        (a.mentionId, a.position)
      )
    )
    papers.foreach(p => assert(Wire.validate(p).isRight))
    assert(t.provenance.runId == stage.runId && t.provenance.snapshot == TestSupport.Snapshot)
    assert(t.provenance.producer == "hadoop.j07-publication-team")
    assert(t.provenance.policyVersion.contains("hadoop-team-v1"))
    assert(t.provenance.derivedFrom == Vector(w.workId))
    assert(t.provenance.sourceDataset == SourceType.Dblp)
  }

  test("J07: a single-author paper is a team of one; a work without authors gives no team") {
    assert(team(1).teamSize == 1)
    assert(PublicationTeamJob.build(stage, work(0)) == Right(None))
  }

  test("J07: a work without a usable year still gives a team with year None") {
    assert(team(2, year = "0000").year.isEmpty)
  }

  test("J07: authors from another source record make a mixed-source team") {
    val w = work(2)
    val foreign = w.authors(1).copy(sourceRecordId = "journals/synth/Other")
    assert(PublicationTeamJob.mixedSource(w).isEmpty)
    assert(
      PublicationTeamJob.mixedSource(w.copy(authors = Vector(w.authors(0), foreign))).isDefined
    )
  }

  test("J08: 1, 2, 3, and 6 authors give 0, 1, 3, and 15 pairs") {
    assert(pairs(1).isEmpty)
    assert(pairs(2).size == 1)
    assert(pairs(3).size == 3)
    assert(pairs(6).size == 15)
  }

  test("J08: three authors give the three hand-checked position pairs, canonical and valid") {
    val t = team(3)
    val ps = pairs(3)
    assert(ps.map(p => Set(p.positionA, p.positionB)).toSet == Set(Set(1, 2), Set(1, 3), Set(2, 3)))
    ps.foreach { p =>
      assert(Wire.validate(p).isRight)
      assert(p.mentionA.compareTo(p.mentionB) < 0)
      assert(t.memberMentionIds(p.positionA - 1) == p.mentionA)
      assert(t.memberMentionIds(p.positionB - 1) == p.mentionB)
      assert(p.workId == t.workId && p.year == t.year && p.teamSize == 3)
      assert(p.provenance.producer == "hadoop.j08-coauthor-pair-expansion")
      assert(p.provenance.derivedFrom == Vector(t.workId))
    }
  }

  test("J08: a large team gives n(n-1)/2 distinct pairs over every position combination") {
    val n = 40
    val ps = CoauthorPairExpansionJob.expand(stage, team(n)).toOption.get._1
    assert(ps.size.toLong == 780L)
    assert(
      ps.map(p => Set(p.positionA, p.positionB)).toSet ==
        (1 to n).combinations(2).map(_.toSet).toSet
    )
    assert(ps.map(p => (p.mentionA, p.mentionB)).distinct.size == ps.size)
  }

  test("J08: expansion is deterministic") {
    assert(pairs(5) == pairs(5))
    assert(pairs(5).map(Wire.encode(_)) == pairs(5).map(Wire.encode(_)))
  }
}
