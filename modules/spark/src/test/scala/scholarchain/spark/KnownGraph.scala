package scholarchain.spark

import org.apache.spark.sql.{Dataset, SparkSession}
import scholarchain.spark.io._

/**
 * A hand-checkable collaboration fixture (rows, as decoded from the inputs).
 *
 * Works and their author mentions (all dblp):
 * {{{
 *   w1 2001: a1 (Alice), b1 (Bob), c1 (Carol)
 *   w2 2002: a2 (Alice), b2 (Bob)
 *   w3 2003: a3 (Alice), a3x (A. Alice, a second slot of the same author list), b3 (Bob)
 *   w4 2003: d1 (Dan)
 *   w5 2004: c2 (Carol?), e1 (Eve)
 *   w6 2004: d2 (Dan)
 * }}}
 * ER decisions: a1~a2, a2~a3, b1~b2, b2~b3, d1~d2 ACCEPTED; c1~c2 UNRESOLVED. a3x has no decision:
 * two slots of one author list are two coauthors (rule spark-identity-cluster-v2 would not merge
 * them even if ER accepted them, see IdentityResolutionSpec and the same-work test).
 *
 * Researchers: A {a1, a2, a3}, AX {a3x}, B {b1, b2, b3}, C {c1}, C2 {c2}, D {d1, d2}, E {e1}.
 *
 * Integrity violations planted: an author-paper row for an unknown mention on w1, and one for d1 on
 * a work w9 that does not exist; a pair candidate on w1 whose first mention is unknown.
 *
 * Expected edges, window 2001-2004: A-B joint 3 (w1, w2, w3; 2001..2003), A-C 1, B-C 1, A-AX 1,
 * AX-B 1, C2-E 1. Window 2001-2002: A-B 2, A-C 1, B-C 1. Window 2003-2004: A-B 1 (w3), A-AX 1, AX-B
 * 1, C2-E 1. The self-pair drop and the within-work duplicate collapse are exercised by mapping a3x
 * to A directly in the mention identity (a defensive path that identity resolution can no longer
 * produce, see KnownGraphSpec).
 */
object KnownGraph {

  private def m(id: String, work: String, pos: Int, name: String, orcid: Option[String] = None) =
    MentionRow(
      s"mention:$id",
      s"work:$work",
      "DBLP",
      s"key/$work",
      pos,
      name,
      orcid,
      None,
      "snap",
      runIdH
    )

  val runIdH: String = SparkTestSupport.runId('6')
  val runIdE: String = SparkTestSupport.runId('7')

  val years: Map[String, Int] =
    Map("w1" -> 2001, "w2" -> 2002, "w3" -> 2003, "w4" -> 2003, "w5" -> 2004, "w6" -> 2004)

  val mentions: Seq[MentionRow] = Seq(
    m("a1", "w1", 1, "Alice"),
    m("b1", "w1", 2, "Bob"),
    m("c1", "w1", 3, "Carol"),
    m("a2", "w2", 1, "Alice"),
    m("b2", "w2", 2, "Bob"),
    m("a3", "w3", 1, "Alice"),
    m("a3x", "w3", 2, "A. Alice"),
    m("b3", "w3", 3, "Bob"),
    m("d1", "w4", 1, "Dan"),
    m("c2", "w5", 1, "Carol"),
    m("e1", "w5", 2, "Eve"),
    m("d2", "w6", 1, "Dan")
  )

  val works: Seq[WorkRow] = years.toSeq.sorted.map { case (w, y) =>
    WorkRow(
      s"work:$w",
      "DBLP",
      s"key/$w",
      s"Title $w",
      Some(y),
      None,
      None,
      mentions.count(_.workId == s"work:$w"),
      "snap",
      runIdH
    )
  }

  val authorPaper: Seq[AuthorPaperRow] =
    mentions.map(x =>
      AuthorPaperRow(
        x.mentionId,
        x.workId,
        "DBLP",
        x.sourceRecordId,
        x.position,
        Some(years(x.workId.stripPrefix("work:"))),
        "snap",
        runIdH
      )
    ) ++ Seq(
      AuthorPaperRow("mention:zz", "work:w1", "DBLP", "key/w1", 4, Some(2001), "snap", runIdH),
      AuthorPaperRow("mention:d1", "work:w9", "DBLP", "key/w9", 1, Some(2003), "snap", runIdH)
    )

  private def pair(a: String, b: String, w: String) = {
    val (ma, mb) =
      (mentions.find(_.mentionId == s"mention:$a"), mentions.find(_.mentionId == s"mention:$b"))
    PairRow(
      s"mention:$a",
      s"mention:$b",
      s"work:$w",
      "DBLP",
      s"key/$w",
      Some(years(w)),
      ma.map(_.position).getOrElse(9),
      mb.map(_.position).getOrElse(8),
      mentions.count(_.workId == s"work:$w"),
      "snap",
      runIdH
    )
  }

  val pairs: Seq[PairRow] = Seq(
    pair("a1", "b1", "w1"),
    pair("a1", "c1", "w1"),
    pair("b1", "c1", "w1"),
    pair("a2", "b2", "w2"),
    pair("a3", "a3x", "w3"),
    pair("a3", "b3", "w3"),
    pair("a3x", "b3", "w3"),
    pair("c2", "e1", "w5"),
    pair("zz", "a1", "w1")
  )

  def decision(
      s: String,
      t: String,
      outcome: String,
      adjudicated: Boolean = false,
      confidence: Double = 0.95
  ): DecisionRow =
    DecisionRow(
      s"match-decision:$s-$t-$adjudicated",
      s"mention:$s",
      s"mention:$t",
      outcome,
      confidence,
      "test-er-policy",
      runIdE,
      adjudicated
    )

  val decisions: Seq[DecisionRow] = Seq(
    decision("a1", "a2", "ACCEPTED", confidence = 0.97),
    decision("a2", "a3", "ACCEPTED", confidence = 0.94),
    decision("b1", "b2", "ACCEPTED"),
    decision("b2", "b3", "ACCEPTED"),
    decision("d1", "d2", "ACCEPTED"),
    decision("c1", "c2", "UNRESOLVED", confidence = 0.7)
  )

  final case class Data(
      mentions: Dataset[MentionRow],
      works: Dataset[WorkRow],
      authorPaper: Dataset[AuthorPaperRow],
      pairs: Dataset[PairRow],
      decisions: Dataset[DecisionRow],
      empty: Dataset[EntityRow]
  )

  def data(spark: SparkSession): Data = {
    import spark.implicits._
    Data(
      mentions.toDS(),
      works.toDS(),
      authorPaper.toDS(),
      pairs.toDS(),
      decisions.toDS(),
      spark.emptyDataset[EntityRow]
    )
  }
}
