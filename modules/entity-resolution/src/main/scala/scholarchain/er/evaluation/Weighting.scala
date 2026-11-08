package scholarchain.er.evaluation

import scholarchain.er.review.Stratum

/**
 * The sampling weight of one stratum.
 *
 *   - `population`: researcher decisions of the run in the stratum (N_h);
 *   - `sampled`: gold pairs drawn from it (n_h, including `unsure`);
 *   - `labeled`: gold pairs labeled `same` or `different` (m_h);
 *   - `weight`: N_h / m_h, the inverse sampling fraction among the pairs that enter the metrics.
 *     Dividing by m_h instead of n_h assumes the `unsure` pairs of a stratum resemble its labeled
 *     pairs. None when the stratum has no labeled pair (its population is then not represented).
 */
final case class StratumWeight(
    stratum: Stratum,
    population: Long,
    sampled: Int,
    labeled: Int,
    unsure: Int,
    weight: Option[Double]
)

object Weighting {

  /**
   * The weight of every sampled stratum and of [[Stratum.Other]]. Fails when a gold pair lies in a
   * stratum with no population (the strata and the population do not belong together), or when a
   * stratum has more gold pairs than population.
   */
  def weights(
      pairs: Vector[GoldPair],
      population: Map[Stratum, Long]
  ): Either[Vector[String], Vector[StratumWeight]] = {
    val out = Stratum.all.map { s =>
      val in = pairs.filter(_.system.stratum == s)
      val labeled = in.count(p => GoldLabel.decisive.contains(p.label))
      val n = population.getOrElse(s, 0L)
      StratumWeight(
        s,
        n,
        in.size,
        labeled,
        in.count(_.label == GoldLabel.Unsure),
        if (labeled > 0) Some(n.toDouble / labeled) else None
      )
    }
    val errors = out.collect {
      case w if w.sampled > 0 && w.population == 0L =>
        s"${w.stratum.id}: ${w.sampled} gold pairs but no population"
      case w if w.sampled.toLong > w.population =>
        s"${w.stratum.id}: ${w.sampled} gold pairs exceed the population ${w.population}"
    }
    if (errors.nonEmpty) Left(errors) else Right(out)
  }

  /** Share of the population that lies in strata with at least one labeled pair. */
  def representedShare(ws: Vector[StratumWeight]): Option[Double] = {
    val total = ws.map(_.population).sum
    if (total == 0L) None
    else Some(ws.filter(_.weight.isDefined).map(_.population).sum.toDouble / total)
  }

  /** The (label, outcome, weight) triples of the pairs; `unsure` pairs carry weight 0 here. */
  def weighted(
      pairs: Vector[GoldPair],
      ws: Vector[StratumWeight]
  ): Confusion = {
    val w = ws.map(x => x.stratum -> x.weight.getOrElse(0.0)).toMap
    Confusion.of(pairs.map { p =>
      val weight = if (p.label == GoldLabel.Unsure) 0.0 else w.getOrElse(p.system.stratum, 0.0)
      (p.label, p.outcome, weight)
    })
  }
}
