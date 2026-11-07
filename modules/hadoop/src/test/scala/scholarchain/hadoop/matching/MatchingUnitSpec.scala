package scholarchain.hadoop.matching

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.hadoop.normalize.Identifiers

class IdentifiersSpec extends AnyFunSuite {
  import Identifiers.*

  test("DOI: case, resolver, and doi: prefix forms meet on one key") {
    val forms = Vector(
      "10.0000/SYNTH.Alpha",
      "https://doi.org/10.0000/synth.alpha",
      "http://dx.doi.org/10.0000/Synth.Alpha",
      "doi:10.0000/synth.alpha",
      " 10.0000/synth.alpha "
    )
    assert(forms.map(doi).distinct == Vector(Right("10.0000/synth.alpha")))
    assert(doi("not-a-doi").isLeft)
  }

  test("arXiv: prefix, URL, and version forms meet; malformed IDs are refused") {
    val forms = Vector(
      "arXiv:0000.00001v2",
      "0000.00001",
      "https://arxiv.org/abs/0000.00001v1",
      "http://arxiv.org/pdf/0000.00001v3.pdf",
      "ARXIV:0000.00001"
    )
    assert(forms.map(arxiv).distinct == Vector(Right("0000.00001")))
    assert(arxiv("cs/0000001v2") == Right("cs/0000001"))
    assert(arxiv("12345").isLeft)
  }

  test("OpenAlex IDs: prefix stripped, uppercase, letter checked") {
    assert(openAlexWork("https://openalex.org/w123") == Right("W123"))
    assert(openAlexAuthor("A9") == Right("A9"))
    assert(openAlexWork("A9").isLeft && openAlexAuthor("W1").isLeft && openAlexWork("Wx").isLeft)
  }

  test("ORCID and dblp keys use core normalization; unknown schemes fail") {
    assert(orcid("https://orcid.org/0000-0000-0000-001x") == Right("0000-0000-0000-001X"))
    assert(orcid("0000-0000-0000-0000").isLeft)
    assert(dblpKey(" conf/x/Y20 ") == Right("conf/x/Y20"))
    assert(normalize("s2", "1").isLeft)
    assert(key(Doi_, "10.0000/a") == "doi|10.0000/a")
  }
}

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
