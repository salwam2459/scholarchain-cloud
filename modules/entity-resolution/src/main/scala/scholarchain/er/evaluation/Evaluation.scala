package scholarchain.er.evaluation

import scala.jdk.CollectionConverters._
import scala.util.Try

import com.typesafe.config.{Config, ConfigFactory, ConfigParseOptions}
import scholarchain.core.MatchOutcome
import scholarchain.core.config.{ConfigLoader, EntityResolutionSettings}
import scholarchain.er.policy.MatchPath
import scholarchain.er.review.Stratum

/** The versioned evaluation design (`evaluation-v1.conf`): the sweep grid. No label enters it. */
final case class EvaluationConfig(
    evaluationVersion: String,
    acceptGrid: Vector[Double],
    rejectGrid: Vector[Double]
)

object EvaluationConfig {
  val Resource = "scholarchain/er/evaluation-v1.conf"
  private val strict = ConfigParseOptions.defaults().setAllowMissing(false)

  def load(): Either[Vector[String], EvaluationConfig] =
    Try(ConfigFactory.parseResources(getClass.getClassLoader, Resource, strict)).toEither.left
      .map(e => Vector(s"$Resource: ${e.getMessage}"))
      .flatMap(fromConfig)

  def fromConfig(c: Config): Either[Vector[String], EvaluationConfig] = {
    def grid(k: String): Either[String, Vector[Double]] =
      Try(c.getDoubleList(s"evaluation.$k").asScala.toVector.map(_.doubleValue)).toEither.left
        .map(e => s"evaluation.$k: ${e.getMessage}")
        .flatMap { v =>
          if (v.isEmpty) Left(s"evaluation.$k: empty")
          else if (v.exists(x => !(x > 0.0 && x < 1.0)))
            Left(s"evaluation.$k: values must be in (0, 1)")
          else Right(v.distinct.sorted)
        }
    // Fail closed: the version is recorded in every report, so a blank, whitespace, or placeholder
    // value is refused naming the key.
    val version = Try(c.getString("evaluation.evaluation-version")).toEither.left
      .map(e => s"evaluation.evaluation-version: ${e.getMessage}")
      .flatMap { v =>
        if (
          v.isEmpty || v.exists(ch => ch.isWhitespace || ch.isControl) ||
          v == ConfigLoader.Placeholder
        )
          Left(
            "evaluation.evaluation-version: must be non-empty without whitespace and not " +
              ConfigLoader.Placeholder
          )
        else Right(v)
      }
    (version, grid("accept-grid"), grid("reject-grid")) match {
      case (Right(v), Right(a), Right(r)) => Right(EvaluationConfig(v, a, r))
      case (v, a, r)                      => Left(Vector(v, a, r).collect { case Left(e) => e })
    }
  }
}

/** Metrics of one group (all pairs, one path, or one stratum), unweighted and weighted. */
final case class GroupMetrics(id: String, pairs: Int, unweighted: MetricSet, weighted: MetricSet)

/**
 * One stratum: its weight and its unweighted matrix, with the Wilson interval of the `same` share.
 */
final case class StratumReport(
    weight: StratumWeight,
    confusion: Confusion,
    sameShare: Option[Double],
    sameShareInterval: Option[(Double, Double)]
)

/** One listed error with its traced records and note. */
final case class ErrorItem(kind: ErrorKind, pair: TracedPair, note: ErrorNote)

/** One grid point: gold metrics (unweighted and weighted) and the full run's outcome counts. */
final case class SweepRow(
    point: ThresholdPoint,
    gold: MetricSet,
    goldWeighted: MetricSet,
    run: Map[MatchOutcome, Long]
) {
  def runTotal: Long = run.values.sum
  def runUnresolvedRate: Option[Double] =
    if (runTotal == 0L) None
    else Some(run.getOrElse(MatchOutcome.Unresolved, 0L).toDouble / runTotal)
}

/** The LLM-adjudicated path: not measured with the all-abstain fake; sizing for the later run. */
final case class LlmBandSizing(
    goldInBand: Int,
    goldInBandByLabel: Map[GoldLabel, Int],
    goldInBandAdjudicated: Int,
    adjudicatedOutcomes: Map[MatchOutcome, Int]
)

/** Everything the report shows, computed deterministically from the traced pairs and the run. */
final case class EvaluationResult(
    pairs: Vector[TracedPair],
    labelCounts: Map[GoldLabel, Int],
    overall: GroupMetrics,
    unsureByOutcome: Map[MatchOutcome, Int],
    byPath: Vector[GroupMetrics],
    strata: Vector[StratumReport],
    representedShare: Option[Double],
    llm: LlmBandSizing,
    errors: Vector[ErrorItem],
    sweep: Vector[SweepRow],
    goldMoving: Int,
    runMoving: Long,
    runTotal: Long
)

object Evaluation {

  /** The paths reported with metrics. LLM-adjudicated is reported separately (not yet measured). */
  val MeasuredPaths: Vector[MatchPath] =
    Vector(MatchPath.ExactId, MatchPath.DeterministicBibliographic, MatchPath.Probabilistic)

  private def group(
      id: String,
      pairs: Vector[TracedPair],
      ws: Vector[StratumWeight]
  ): GroupMetrics = {
    val gold = pairs.map(_.gold)
    GroupMetrics(
      id,
      gold.size,
      Metrics.of(Confusion.unweighted(gold.map(g => (g.label, g.outcome)))),
      Metrics.of(Weighting.weighted(gold, ws))
    )
  }

  def compute(
      pairs: Vector[TracedPair],
      ws: Vector[StratumWeight],
      settings: EntityResolutionSettings,
      config: EvaluationConfig,
      run: RunSweep
  ): EvaluationResult = {
    val gold = pairs.map(_.gold)
    val overall = group("all", pairs, ws)
    val byPath = MeasuredPaths.map { p =>
      group(p.token, pairs.filter(_.gold.system.matchPath == p.token), ws)
    }
    val strata = ws.map { w =>
      val in = gold.filter(_.system.stratum == w.stratum)
      val c = Confusion.unweighted(in.map(g => (g.label, g.outcome)))
      val same = c.row(GoldLabel.Same)
      StratumReport(
        w,
        c,
        if (c.labeled > 0) Some(same / c.labeled) else None,
        Metrics.wilson(same, c.labeled)
      )
    }
    val band = pairs.filter(_.gold.system.stratum == Stratum.UnresolvedLlmBand)
    val llm = LlmBandSizing(
      band.size,
      GoldLabel.values.map(l => l -> band.count(_.gold.label == l)).toMap,
      band.count(_.adjudicated.isDefined),
      band
        .flatMap(_.adjudicated)
        .groupBy(_.decision)
        .map { case (o, v) => o -> v.size }
    )
    val errors = ErrorKind.values.flatMap { k =>
      pairs
        .filter(p => ErrorKind.of(p.gold.label, p.gold.outcome).contains(k))
        .map(p => ErrorItem(k, p, ErrorNotes.of(p)))
    }
    val wByStratum = ws.map(w => w.stratum -> w.weight.getOrElse(0.0)).toMap
    val scored = gold.map(g => g -> Scored.of(g.system))
    val sweep = Sweep.grid(config.acceptGrid, config.rejectGrid).map { pt =>
      val moved = scored.map { case (g, x) => (g, Sweep.outcome(x, settings, pt)) }
      SweepRow(
        pt,
        Metrics.of(Confusion.unweighted(moved.map { case (g, o) => (g.label, o) })),
        Metrics.of(Confusion.of(moved.map { case (g, o) =>
          val w =
            if (g.label == GoldLabel.Unsure) 0.0 else wByStratum.getOrElse(g.system.stratum, 0.0)
          (g.label, o, w)
        })),
        run.counts(settings, pt)
      )
    }
    EvaluationResult(
      pairs,
      GoldLabel.values.map(l => l -> gold.count(_.label == l)).toMap,
      overall,
      MatchOutcome.values
        .map(o => o -> gold.count(g => g.label == GoldLabel.Unsure && g.outcome == o))
        .toMap,
      byPath,
      strata,
      Weighting.representedShare(ws),
      llm,
      errors,
      sweep,
      scored.count(_._2.moves),
      run.movingCount,
      run.total
    )
  }
}
