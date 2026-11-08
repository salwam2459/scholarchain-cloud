package scholarchain.er.evaluation

import scholarchain.core.MatchOutcome

/**
 * How UNRESOLVED enters precision and recall. Positive = gold `same`; predicted merge = ACCEPTED
 * only; REJECTED and CONFLICT (human scope decision 7) are "not merged" in both treatments.
 */
sealed abstract class Treatment(val id: String, val description: String)

object Treatment {

  /** Only pairs that received ACCEPTED, REJECTED, or CONFLICT; UNRESOLVED pairs are left out. */
  case object DecidedOnly
      extends Treatment(
        "decided-only",
        "pairs with ACCEPTED, REJECTED or CONFLICT only; UNRESOLVED pairs left out"
      )

  /** Every labeled pair; an UNRESOLVED pair is not merged (a false negative when gold `same`). */
  case object UnresolvedAsNotMerged
      extends Treatment(
        "unresolved-as-not-merged",
        "every labeled pair; UNRESOLVED counted as not merged"
      )

  val values: Vector[Treatment] = Vector(UnresolvedAsNotMerged, DecidedOnly)
}

/**
 * A confusion matrix: gold label (rows `same` and `different`) by system outcome (columns ACCEPTED,
 * REJECTED, CONFLICT, UNRESOLVED). Cells hold weights (1.0 per pair unweighted). `unsure` pairs are
 * kept in their own row so they can be counted, and never enter a metric.
 */
final case class Confusion(cells: Map[(GoldLabel, MatchOutcome), Double]) {

  def apply(l: GoldLabel, o: MatchOutcome): Double = cells.getOrElse(l -> o, 0.0)

  def row(l: GoldLabel): Double = Confusion.Columns.map(apply(l, _)).sum

  def column(o: MatchOutcome): Double = GoldLabel.decisive.map(apply(_, o)).sum

  /** Pairs labeled `same` or `different` (the metric population). */
  def labeled: Double = GoldLabel.decisive.map(row).sum

  def unsure: Double = row(GoldLabel.Unsure)

  def +(o: Confusion): Confusion =
    Confusion(
      (cells.keySet ++ o.cells.keySet).map(k => k -> (apply(k._1, k._2) + o(k._1, k._2))).toMap
    )
}

object Confusion {

  /** Column order of every report. UNRESOLVED is its own column, never folded into another. */
  val Columns: Vector[MatchOutcome] =
    Vector(
      MatchOutcome.Accepted,
      MatchOutcome.Rejected,
      MatchOutcome.Conflict,
      MatchOutcome.Unresolved
    )

  val empty: Confusion = Confusion(Map.empty)

  /** Builds a matrix from (label, outcome, weight) triples. */
  def of(items: Seq[(GoldLabel, MatchOutcome, Double)]): Confusion =
    Confusion(items.groupBy(i => (i._1, i._2)).map { case (k, v) => k -> v.map(_._3).sum })

  def unweighted(items: Seq[(GoldLabel, MatchOutcome)]): Confusion =
    of(items.map { case (l, o) => (l, o, 1.0) })
}

/** True and false positives and negatives with the derived rates (None on a zero denominator). */
final case class Rates(
    tp: Double,
    fp: Double,
    fn: Double,
    tn: Double,
    precision: Option[Double],
    recall: Option[Double],
    f1: Option[Double]
)

/** Every metric of one matrix, both treatments, never collapsed into one score. */
final case class MetricSet(
    confusion: Confusion,
    unresolvedAsNotMerged: Rates,
    decidedOnly: Rates,
    coverage: Option[Double],
    unresolvedRate: Option[Double]
)

object Metrics {

  def merged(o: MatchOutcome): Boolean = o == MatchOutcome.Accepted

  /** ACCEPTED, REJECTED, and CONFLICT are decisions; UNRESOLVED is not. */
  def decided(o: MatchOutcome): Boolean = o != MatchOutcome.Unresolved

  private def ratio(n: Double, d: Double): Option[Double] = if (d > 0.0) Some(n / d) else None

  def rates(c: Confusion, t: Treatment): Rates = {
    val columns = t match {
      case Treatment.DecidedOnly           => Confusion.Columns.filter(decided)
      case Treatment.UnresolvedAsNotMerged => Confusion.Columns
    }
    val notMerged = columns.filterNot(merged)
    val tp = c(GoldLabel.Same, MatchOutcome.Accepted)
    val fp = c(GoldLabel.Different, MatchOutcome.Accepted)
    val fn = notMerged.map(c(GoldLabel.Same, _)).sum
    val tn = notMerged.map(c(GoldLabel.Different, _)).sum
    val precision = ratio(tp, tp + fp)
    val recall = ratio(tp, tp + fn)
    val f1 = for {
      p <- precision
      r <- recall
      if p + r > 0.0
    } yield 2.0 * p * r / (p + r)
    Rates(tp, fp, fn, tn, precision, recall, f1)
  }

  /**
   * Share of labeled (`same` or `different`) pairs that received ACCEPTED, REJECTED or CONFLICT.
   */
  def coverage(c: Confusion): Option[Double] =
    ratio(Confusion.Columns.filter(decided).map(c.column).sum, c.labeled)

  /** Share of labeled pairs that stayed UNRESOLVED (1 - coverage). */
  def unresolvedRate(c: Confusion): Option[Double] =
    ratio(c.column(MatchOutcome.Unresolved), c.labeled)

  def of(c: Confusion): MetricSet =
    MetricSet(
      c,
      rates(c, Treatment.UnresolvedAsNotMerged),
      rates(c, Treatment.DecidedOnly),
      coverage(c),
      unresolvedRate(c)
    )

  /**
   * Wilson score interval (z = 1.96) for a proportion of `k` in `n`; None when n = 0. Used for the
   * per-stratum shares, to show how wide a 10 to 40 pair stratum is.
   */
  def wilson(k: Double, n: Double): Option[(Double, Double)] =
    if (n <= 0.0) None
    else {
      val z = 1.96
      val p = k / n
      val d = 1.0 + z * z / n
      val centre = (p + z * z / (2.0 * n)) / d
      val half = z * math.sqrt(p * (1.0 - p) / n + z * z / (4.0 * n * n)) / d
      Some((math.max(0.0, centre - half), math.min(1.0, centre + half)))
    }
}
