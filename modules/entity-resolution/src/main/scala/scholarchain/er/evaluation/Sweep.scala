package scholarchain.er.evaluation

import scala.collection.mutable

import scholarchain.core.{MatchDecision, MatchOutcome}
import scholarchain.core.config.EntityResolutionSettings
import scholarchain.er.policy.{DecisionEngine, MatchPath, Thresholds}

/**
 * What the threshold sweep needs from one recorded researcher decision: its path, its recorded
 * score, whether an accept guard applies (a source ID disagreed, the
 * `SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT` guard, or the given names conflict, the er-rules-v2
 * `GIVEN_NAME_CONFLICT_BLOCKS_ACCEPT` guard recorded as `GIVEN_NAMES_DIFFER`), and the recorded
 * outcome.
 */
final case class Scored(
    path: Option[MatchPath],
    score: Option[Double],
    acceptBlocked: Boolean,
    recorded: MatchOutcome
) {

  /**
   * Only probabilistic decisions move with the thresholds. Exact-ID, deterministic-bibliographic,
   * and conflict decisions are made by rules before any score is compared, so they never move.
   */
  def moves: Boolean = path.contains(MatchPath.Probabilistic) && score.isDefined
}

object Scored {
  val SourceIdDisagreementPrefix = "SOURCE_ID_DISAGREES_"

  /** The er-rules-v2 given-name conflict, recorded on every probabilistic decision it touches. */
  val GivenNamesDifferCode: String = DecisionEngine.GivenNamesDiffer

  def of(
      rulesFired: Vector[String],
      reasonCodes: Vector[String],
      score: Option[Double],
      o: MatchOutcome
  ): Scored =
    Scored(
      MatchPath.fromRulesFired(rulesFired),
      score,
      reasonCodes.exists(r =>
        r.startsWith(SourceIdDisagreementPrefix) || r == GivenNamesDifferCode
      ),
      o
    )

  def of(d: MatchDecision): Scored =
    of(d.rulesFired, d.reasonCodes, d.features.get("er.score"), d.decision)

  def of(s: SystemPair): Scored = of(s.rulesFired, s.reasonCodes, s.score, s.outcome)
}

/** One point of the grid: an accept and a reject threshold (reject strictly below accept). */
final case class ThresholdPoint(accept: Double, reject: Double)

/**
 * Recomputes outcomes from recorded scores at other thresholds, without changing the policy: the
 * policy's own [[Thresholds.classify]] is applied to a copy of the loaded settings, then the
 * recorded accept guards (an accept is UNRESOLVED when a source ID disagrees or the given names
 * conflict) are reapplied.
 */
object Sweep {

  def outcome(x: Scored, base: EntityResolutionSettings, p: ThresholdPoint): MatchOutcome =
    if (!x.moves) x.recorded
    else {
      val s = base.copy(acceptThreshold = p.accept, rejectThreshold = p.reject)
      val byScore = Thresholds.classify(x.score.get, s)
      if (byScore == MatchOutcome.Accepted && x.acceptBlocked) MatchOutcome.Unresolved
      else byScore
    }

  /**
   * Self-check: at the recorded thresholds the sweep must reproduce every recorded outcome. Returns
   * one message per decision it does not reproduce (empty when consistent).
   */
  def reproduces(
      xs: Iterable[(String, Scored)],
      base: EntityResolutionSettings
  ): Vector[String] = {
    val at = ThresholdPoint(base.acceptThreshold, base.rejectThreshold)
    xs.iterator.collect {
      case (id, x) if outcome(x, base, at) != x.recorded =>
        s"$id: sweep gives ${outcome(x, base, at).wire} at the recorded thresholds, recorded ${x.recorded.wire}"
    }.toVector
  }

  /** The grid points: every accept with every reject strictly below it, accept-major order. */
  def grid(accepts: Vector[Double], rejects: Vector[Double]): Vector[ThresholdPoint] =
    for {
      a <- accepts.distinct.sorted
      r <- rejects.distinct.sorted
      if r < a
    } yield ThresholdPoint(a, r)
}

/**
 * Outcome counts of a whole run under the grid, streaming: fixed decisions are counted once, and
 * only the scores of moving (probabilistic) decisions are kept (8 bytes and a flag per decision).
 */
final class RunSweep {
  private val fixed = mutable.Map.empty[MatchOutcome, Long]
  private val scores = mutable.ArrayBuilder.make[Double]
  private val blocked = mutable.ArrayBuilder.make[Boolean]
  private var moving = 0L

  def add(x: Scored): Unit =
    if (x.moves) {
      scores += x.score.get; blocked += x.acceptBlocked; moving += 1
    } else fixed.update(x.recorded, fixed.getOrElse(x.recorded, 0L) + 1L)

  private lazy val scoreArray = scores.result()
  private lazy val blockedArray = blocked.result()

  def total: Long = fixed.values.sum + moving
  def movingCount: Long = moving
  def fixedCounts: Map[MatchOutcome, Long] = fixed.toMap

  def counts(base: EntityResolutionSettings, p: ThresholdPoint): Map[MatchOutcome, Long] = {
    val c = mutable.Map.empty[MatchOutcome, Long] ++ fixed
    var i = 0
    while (i < scoreArray.length) {
      val o = Sweep.outcome(
        Scored(
          Some(MatchPath.Probabilistic),
          Some(scoreArray(i)),
          blockedArray(i),
          MatchOutcome.Unresolved
        ),
        base,
        p
      )
      c.update(o, c.getOrElse(o, 0L) + 1L)
      i += 1
    }
    MatchOutcome.values.map(o => o -> c.getOrElse(o, 0L)).toMap
  }
}
