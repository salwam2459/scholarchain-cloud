package scholarchain.hadoop.matching

import org.apache.hadoop.fs.Path
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.*
import scholarchain.core.normalization.TextNormalization
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.hadoop.TestSupport
import scholarchain.hadoop.common.StageSettings
import scholarchain.hadoop.jobs.CandidateJoinJob

class BlockingSpec extends AnyFunSuite {

  private def mention(
      name: String,
      coauthors: Vector[String] = Vector("bo example", "cy other"),
      year: Option[Int] = Some(2021),
      venue: Option[String] = Some("venue:v1:x"),
      team: Int = 3
  ) =
    BlockMember(
      "mention:v1:a",
      Blocking.MentionFamily,
      "DBLP",
      "work:v1:dblp:a",
      name,
      "a title",
      year,
      venue,
      coauthors,
      None,
      None,
      team
    )

  test("mention keys: one level-0 key, level-1 year, venue, and coauthor fallbacks") {
    val keys =
      Blocking.mentionKeys(mention("ana maria synth"), maxCoauthorKeys = 5, oversizeTeam = 100)
    assert(keys.filter(_.level == 0).map(_.key) == Vector("M0|synth|a"))
    assert(
      keys.filter(_.level == 1).map(_.key).toSet == Set(
        "M1|synth|a|y2020",
        "M1|synth|a|vvenue:v1:x",
        "M1|synth|a|cexample",
        "M1|synth|a|cother"
      )
    )
  }

  test("coauthor fallbacks are bounded, sorted, and skipped for oversize teams") {
    val many = (1 to 9).map(i => s"x person$i").toVector
    val k = Blocking.mentionKeys(
      mention("ana synth", coauthors = many),
      maxCoauthorKeys = 3,
      oversizeTeam = 100
    )
    assert(
      k.filter(_.key.contains("|c")).map(_.key) == Vector(
        "M1|synth|a|cperson1",
        "M1|synth|a|cperson2",
        "M1|synth|a|cperson3"
      )
    )
    val big = Blocking.mentionKeys(mention("ana synth", coauthors = many, team = 200), 3, 100)
    assert(!big.exists(_.key.contains("|c")))
  }

  test("single-token and empty names") {
    assert(
      Blocking
        .mentionKeys(mention("plato", year = None, venue = None), 5, 100)
        .map(_.key)
        .head == "M0|plato|_"
    )
    assert(Blocking.mentionKeys(mention(""), 5, 100).isEmpty)
  }

  test("work keys need two significant title tokens") {
    val w = BlockMember(
      "work:v1:dblp:a",
      Blocking.WorkFamily,
      "DBLP",
      "work:v1:dblp:a",
      "",
      "a deep study of graphs",
      Some(2020),
      None,
      Vector("ana synth"),
      None,
      None,
      1
    )
    assert(
      Blocking.workKeys(w).map(_.key) == Vector(
        "W0|deep|study",
        "W1|deep|study|y2020",
        "W1|deep|study|asynth"
      )
    )
    assert(Blocking.workKeys(w.copy(title = "on it")).isEmpty)
  }
}

class FeaturesSpec extends AnyFunSuite {

  private def m(
      id: String,
      name: String,
      work: String,
      co: Vector[String],
      year: Option[Int] = Some(2020),
      orcid: Option[String] = None
  ) =
    BlockMember(
      id,
      Blocking.MentionFamily,
      "DBLP",
      work,
      name,
      "graph study",
      year,
      Some("venue:v1:x"),
      co,
      orcid,
      None,
      3
    )

  test("Jaro-Winkler: hand-checked values and edge cases") {
    assert(math.abs(Features.jaroWinkler("martha", "marhta") - 0.961111) < 1e-6)
    assert(Features.jaroWinkler("", "") == 1.0 && Features.jaroWinkler("a", "") == 0.0)
    assert(Features.jaroWinkler("abc", "xyz") == 0.0)
  }

  test("mention features: name, coauthor, venue, year, and ORCID evidence; sorted and finite") {
    val a = m("mention:v1:a", "ana synth", "w1", Vector("bo example", "cy other"))
    val b = m("mention:v1:b", "ana synth", "w2", Vector("bo example"), year = Some(2023))
    val f = Features.mention(a, b, 2).toMap
    assert(f("nameExact") == 1.0 && f("lastNameEqual") == 1.0 && f("firstInitialEqual") == 1.0)
    assert(f("coauthorOverlap") == 1.0 && f("coauthorJaccard") == 0.5)
    assert(f("yearGap") == 3.0 && f("sameVenue") == 1.0 && f("blockCount") == 2.0)
    assert(f("orcidBothKnown") == 0.0)
    val names = Features.mention(a, b, 2).map(_._1)
    assert(names == names.sorted)
    assert(Features.mention(a, b, 2).forall { case (_, v) => !v.isNaN && !v.isInfinite })
    assert(Features.mention(a, b.copy(year = None), 1).toMap.apply("yearGap") == -1.0)
  }

  test("work features: title, author, and DOI evidence") {
    val a = BlockMember(
      "w:a",
      Blocking.WorkFamily,
      "DBLP",
      "w:a",
      "",
      "deep graph study",
      Some(2020),
      None,
      Vector("ana synth", "bo example"),
      None,
      Some("10.0000/a"),
      2
    )
    val b = a.copy(
      entityId = "w:b",
      source = "OPENALEX",
      workId = "w:b",
      title = "deep graph studies",
      people = Vector("ana synth"),
      doi = None,
      teamSize = 1
    )
    val f = Features.work(a, b, 1).toMap
    assert(f("titleExact") == 0.0 && f("titleTokenJaccard") == 0.5)
    assert(f("authorCountGap") == 1.0 && f("authorLastNameJaccard") == 0.5)
    assert(f("doiBothKnown") == 0.0 && f("sameSource") == 0.0)
  }
}

/** J06 writes core's MatchCandidate only through the core validator (Phase 5, chunk A2). */
class CandidateContractSpec extends AnyFunSuite {

  private val stage =
    StageSettings(TestSupport.runId('6'), TestSupport.Snapshot, new Path("/o"), 1, "c", None, 64, 5)

  private def wid(k: String) = WorkId.of(WorkIdNamespace.DblpKey, k).toOption.get
  private def mid(k: String) = MentionId.of(SourceType.Dblp, k, 1).toOption.get

  private def member(key: String, source: String = "DBLP") =
    BlockMember(
      mid(key),
      Blocking.MentionFamily,
      source,
      wid(key),
      "ana synth",
      "a title",
      Some(2021),
      None,
      Vector("bo example"),
      None,
      None,
      2
    )

  private def pair(a: BlockMember, b: BlockMember, keys: String*) = {
    val (x, y) = if (a.entityId.compareTo(b.entityId) < 0) (a, b) else (b, a)
    keys.toVector.map(k => PairEvidence(k, x, y))
  }

  test("a valid pair encodes to a core MatchCandidate that decodes with the core validator") {
    val ev = pair(member("conf/x/A20"), member("conf/x/B21", "OPENALEX"), "M1|b", "M0|a")
    val (c, json) = CandidateJoinJob.encode(stage, ev).fold(e => fail(e.mkString("; ")), identity)
    assert(Wire.decode[MatchCandidate](json) == Right(c))
    assert(c.schemaVersion == "hadoop-match-candidate-v1")
    assert(
      c.kind == MatchCandidateKind.Mention && Set(c.sourceA, c.sourceB) == Set(
        SourceType.Dblp,
        SourceType.OpenAlex
      )
    )
    assert(c.candidateKey == MatchCandidate.keyOf(c.entityA, c.entityB))
    assert(c.blockKeys == Vector("M0|a", "M1|b"))
    assert(c.featureVersion == "hadoop-candidate-features-v1")
    assert(c.features.map(_._1) == c.features.map(_._1).sorted.distinct)
    // The Phase 4 wire shape: kind and sources stay plain strings, features [name, value] arrays.
    val j = ujson.read(json)
    assert(j("kind").str == "mention" && j("sourceA").str == c.sourceA.wire)
    assert(Set(j("sourceA").str, j("sourceB").str) == Set("DBLP", "OPENALEX"))
    assert(j("features").arr.head.arr.size == 2)
  }

  test("a candidate the core validator refuses is a Left (rejected), never JSON") {
    val a = member("conf/x/A20")
    // Two mentions of one work: the validator refuses workA == workB.
    val sameWork = pair(
      a,
      a.copy(entityId = MentionId.of(SourceType.Dblp, "conf/x/A20", 2).toOption.get),
      "M0|a"
    )
    val r1 = CandidateJoinJob.encode(stage, sameWork)
    assert(r1.left.exists(_.exists(_.contains("workB"))), r1.toString)
    // An empty block key.
    val r2 = CandidateJoinJob.encode(stage, pair(a, member("conf/x/B21"), ""))
    assert(r2.left.exists(_.exists(_.contains("blockKeys"))), r2.toString)
    // A malformed entity ID.
    val r3 =
      CandidateJoinJob.encode(stage, pair(a, member("conf/x/B21").copy(entityId = "x"), "M0|a"))
    assert(r3.isLeft)
  }

  test("an unknown source or family token is a Left naming the field") {
    val r =
      CandidateJoinJob.encode(stage, pair(member("conf/x/A20"), member("conf/x/B21", "NOPE"), "k"))
    assert(r.left.exists(_.exists(_.contains("unknown token 'NOPE'"))), r.toString)
    val f = member("conf/x/B21").copy(family = "team")
    val r2 =
      CandidateJoinJob.encode(stage, pair(member("conf/x/A20").copy(family = "team"), f, "k"))
    assert(r2.left.exists(_.exists(_.contains("kind"))), r2.toString)
  }

  // Moved from the deleted hadoop TextNormalizationSpec: blocking keys use core's normalization.
  test("repair D2: a soft hyphen or joiner inside a title word does not change work keys") {
    import TextNormalization.normalizeTitle
    val plain = "Efficient Graph Algorithms"
    val hyphenated = "Ef­ficient Graph Algo­rithms"
    val joined = "Effi‍cient⁠ Graph Algorithms"
    assert(normalizeTitle(hyphenated) == "efficient graph algorithms")
    assert(normalizeTitle(joined) == "efficient graph algorithms")
    def workKeys(t: String) =
      Blocking
        .workKeys(
          BlockMember(
            "w1",
            Blocking.WorkFamily,
            "DBLP",
            "w1",
            "",
            normalizeTitle(t),
            Some(2020),
            None,
            Vector("ana synth"),
            None,
            None,
            1
          )
        )
        .map(_.key)
    assert(workKeys(hyphenated) == workKeys(plain))
    assert(workKeys(plain).head == "W0|efficient|graph")
    assert(TextNormalization.Version == "hadoop-normalization-v2")
  }
}
