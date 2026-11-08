package scholarchain.er.adjudication

import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.SourceType
import scholarchain.er.TestData
import scholarchain.er.TestData.Author
import scholarchain.er.context.EntityContext
import scholarchain.er.policy.DecisionEngine

/** The streaming selection used by the batch runner equals [[BandSelection.select]]. */
class StreamingBandSelectionSpec extends AnyFunSuite {
  private val policy = TestData.policy

  private def dblp(key: String, name: String) =
    TestData.work(SourceType.Dblp, key, "T", Some(2020), Vector(Author(name)))

  private def item(i: Int, j06: Map[String, Double], other: String = "Ana Synth") = {
    val c = TestData.mentionCandidate(
      dblp(s"conf/a/A$i", "Ana Synth"),
      1,
      dblp(s"conf/b/B$i", other),
      1,
      j06
    )
    AdjudicationItem(
      c,
      DecisionEngine
        .decide(c, EntityContext.empty, policy, TestData.stamp)
        .fold(e => fail(e.mkString), identity)
    )
  }

  private val band = TestData.nameOnlyJ06 ++ Map("coauthorOverlap" -> 1.0)
  private val items =
    (1 to 12).toVector.map(i => item(i, band)) ++
      (13 to 15).toVector.map(i => item(i, TestData.nameOnlyJ06, "Bo Lee"))

  private def streamed(cap: Int, in: Vector[AdjudicationItem]) = {
    val s = new StreamingBandSelection(policy.settings.copy(maxAdjudicationsPerRun = cap))
    in.foreach(s.offer)
    s.result
  }

  test("for several caps and input orders the result equals BandSelection.select") {
    Vector(1, 5, 12, 500).foreach { cap =>
      Vector(items, items.reverse).foreach { in =>
        val expected =
          BandSelection.select(in, policy.settings.copy(maxAdjudicationsPerRun = cap))
        val got = streamed(cap, in).fold(e => fail(e.mkString), identity)
        assert(Right(got._1) == expected, s"cap $cap")
        assert(got._2.map(_.candidate.candidateKey) == got._1.selected.map(_.candidateKey))
      }
    }
    val r = streamed(5, items).toOption.get._1
    assert(r.selected.size == 5 && r.overCap.size == 7 && r.excluded.map(_._2).sum == 3)
  }

  test("a duplicate key and a cap of 0 fail the selection") {
    assert(streamed(5, items :+ items.head).isLeft)
    assert(streamed(0, items).isLeft)
  }
}
