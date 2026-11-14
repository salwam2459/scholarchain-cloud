package scholarchain.er.evaluation

import com.typesafe.config.ConfigFactory
import org.scalatest.funsuite.AnyFunSuite
import scholarchain.core.MatchOutcome
import scholarchain.core.MatchOutcome.{Accepted, Conflict, Rejected, Unresolved}
import scholarchain.er.TestData
import scholarchain.er.policy.MatchPath
import scholarchain.er.review.Stratum

/** Feature tests of the evaluation arithmetic. Every matrix is hand-built; no gold file is read. */
class EvaluationMetricsSpec extends AnyFunSuite {
  import GoldLabel.{Different, Same, Unsure}

  private def close(a: Option[Double], b: Double): Boolean = a.exists(x => math.abs(x - b) < 1e-9)

  /** same: A 8, R 1, C 1, U 2; different: A 2, R 5, C 3, U 4; unsure: A 3, U 1. */
  private val hand: Confusion = Confusion.of(
    Vector(
      (Same, Accepted, 8.0),
      (Same, Rejected, 1.0),
      (Same, Conflict, 1.0),
      (Same, Unresolved, 2.0),
      (Different, Accepted, 2.0),
      (Different, Rejected, 5.0),
      (Different, Conflict, 3.0),
      (Different, Unresolved, 4.0),
      (Unsure, Accepted, 3.0),
      (Unsure, Unresolved, 1.0)
    )
  )

  // ---- metric arithmetic

  test("headline treatment: UNRESOLVED counted as not merged, over every labeled pair") {
    val r = Metrics.rates(hand, Treatment.UnresolvedAsNotMerged)
    assert(r.tp == 8.0 && r.fp == 2.0)
    assert(r.fn == 4.0, "same: REJECTED 1 + CONFLICT 1 + UNRESOLVED 2")
    assert(r.tn == 12.0, "different: REJECTED 5 + CONFLICT 3 + UNRESOLVED 4")
    assert(close(r.precision, 0.8))
    assert(close(r.recall, 8.0 / 12.0))
    assert(close(r.f1, 2 * 0.8 * (8.0 / 12.0) / (0.8 + 8.0 / 12.0)))
  }

  test("decided-only treatment leaves UNRESOLVED out; precision is identical in both") {
    val r = Metrics.rates(hand, Treatment.DecidedOnly)
    assert(r.tp == 8.0 && r.fp == 2.0 && r.fn == 2.0 && r.tn == 8.0)
    assert(close(r.precision, 0.8) && close(r.recall, 0.8) && close(r.f1, 0.8))
    assert(r.precision == Metrics.rates(hand, Treatment.UnresolvedAsNotMerged).precision)
  }

  test("coverage and unresolved rate are over labeled pairs and add up to 1") {
    assert(hand.labeled == 26.0)
    assert(close(Metrics.coverage(hand), 20.0 / 26.0))
    assert(close(Metrics.unresolvedRate(hand), 6.0 / 26.0))
  }

  test("zero denominators give no value rather than a number") {
    val onlyRejected = Confusion.unweighted(Vector((Different, Rejected)))
    val r = Metrics.rates(onlyRejected, Treatment.UnresolvedAsNotMerged)
    assert(r.precision.isEmpty && r.recall.isEmpty && r.f1.isEmpty)
    assert(Metrics.coverage(Confusion.empty).isEmpty)
  }

  // ---- unsure exclusion

  test("unsure pairs are counted but change no metric") {
    val without = Confusion(hand.cells.filter(_._1._1 != Unsure))
    assert(hand.unsure == 4.0 && without.unsure == 0.0)
    assert(Metrics.of(hand) == Metrics.of(without).copy(confusion = hand))
    assert(hand.column(Accepted) == 10.0, "the unsure ACCEPTED pairs are not in the column total")
  }

  test("label parsing: exact lowercase tokens, surrounding blanks ignored, others refused") {
    assert(GoldLabel.parse("same").contains(Same))
    assert(GoldLabel.parse(" unsure ").contains(Unsure))
    assert(GoldLabel.parse("Same").isEmpty)
    assert(GoldLabel.parse("").isEmpty)
    assert(GoldLabel.parse("maybe").isEmpty)
  }

  // ---- CONFLICT and UNRESOLVED treatment

  test("a CONFLICT is never a merge: gold same + CONFLICT is a false negative in both treatments") {
    val c = Confusion.unweighted(Vector((Same, Conflict), (Different, Conflict)))
    Treatment.values.foreach { t =>
      val r = Metrics.rates(c, t)
      assert(r.tp == 0.0 && r.fp == 0.0 && r.fn == 1.0 && r.tn == 1.0, t.id)
    }
    assert(close(Metrics.coverage(c), 1.0), "CONFLICT counts as decided")
  }

  test("UNRESOLVED is its own column: a false negative only under the headline treatment") {
    val c =
      Confusion.unweighted(Vector((Same, Unresolved), (Same, Accepted), (Different, Unresolved)))
    val head = Metrics.rates(c, Treatment.UnresolvedAsNotMerged)
    val decided = Metrics.rates(c, Treatment.DecidedOnly)
    assert(head.fn == 1.0 && head.tn == 1.0)
    assert(decided.fn == 0.0 && decided.tn == 0.0)
    assert(close(head.recall, 0.5) && close(decided.recall, 1.0))
    assert(close(Metrics.coverage(c), 1.0 / 3.0))
    assert(Confusion.Columns.contains(Unresolved))
  }

  test("error kinds: FP = different+ACCEPTED, FN = same+REJECTED/CONFLICT, same+UNRESOLVED apart") {
    assert(ErrorKind.of(Different, Accepted).contains(ErrorKind.FalsePositive))
    assert(ErrorKind.of(Same, Conflict).contains(ErrorKind.FalseNegativeDecided))
    assert(ErrorKind.of(Same, Rejected).contains(ErrorKind.FalseNegativeDecided))
    assert(ErrorKind.of(Same, Unresolved).contains(ErrorKind.FalseNegativeUnresolved))
    assert(ErrorKind.of(Different, Conflict).isEmpty && ErrorKind.of(Unsure, Accepted).isEmpty)
  }

  test("Wilson interval: bounded, contains the share, narrower with more pairs") {
    val (lo10, hi10) = Metrics.wilson(5, 10).get
    val (lo100, hi100) = Metrics.wilson(50, 100).get
    assert(lo10 < 0.5 && hi10 > 0.5 && lo10 >= 0.0 && hi10 <= 1.0)
    assert(hi100 - lo100 < hi10 - lo10)
    assert(Metrics.wilson(0, 10).get._1 == 0.0)
    assert(Metrics.wilson(0, 0).isEmpty)
  }

  // ---- weighting by strata

  private def gold(id: String, s: Stratum, l: GoldLabel, o: MatchOutcome): GoldPair = {
    val side = LabeledSide("DBLP", s"m-$id", s"w-$id", s"r-$id", "N")
    GoldPair(
      LabeledPair(id, side, side, l),
      SystemPair(
        id,
        s"d-$id",
        s"k-$id",
        "a",
        "b",
        o,
        0.5,
        Some(0.5),
        "probabilistic",
        s,
        Vector.empty,
        Vector.empty,
        "er-v2",
        None,
        None,
        "run",
        "t",
        "1",
        "v"
      )
    )
  }

  test("stratum weights are N / labeled pairs, and the weighted matrix uses them") {
    val pairs = Vector(
      gold("p1", Stratum.ProbabilisticAccepted, Same, Accepted),
      gold("p2", Stratum.ProbabilisticAccepted, Different, Accepted),
      gold("p3", Stratum.ProbabilisticAccepted, Unsure, Accepted),
      gold("p4", Stratum.ExactIdAccepted, Same, Accepted)
    )
    val pop =
      Map[Stratum, Long](Stratum.ProbabilisticAccepted -> 1000L, Stratum.ExactIdAccepted -> 10L)
    val ws = Weighting.weights(pairs, pop).toOption.get
    val prob = ws.find(_.stratum == Stratum.ProbabilisticAccepted).get
    assert(prob.sampled == 3 && prob.labeled == 2 && prob.unsure == 1)
    assert(prob.weight.contains(500.0), "1000 / 2 labeled pairs; the unsure pair carries no weight")
    assert(ws.find(_.stratum == Stratum.ExactIdAccepted).get.weight.contains(10.0))
    assert(ws.find(_.stratum == Stratum.Other).get.weight.isEmpty)
    val c = Weighting.weighted(pairs, ws)
    assert(c(Same, Accepted) == 510.0 && c(Different, Accepted) == 500.0 && c.unsure == 0.0)
    assert(close(Metrics.rates(c, Treatment.DecidedOnly).precision, 510.0 / 1010.0))
    assert(
      close(
        Metrics
          .rates(Confusion.unweighted(pairs.map(p => (p.label, p.outcome))), Treatment.DecidedOnly)
          .precision,
        2.0 / 3.0
      )
    )
    assert(close(Weighting.representedShare(ws), 1.0))
  }

  test("weights fail closed when a stratum has gold pairs but no or too little population") {
    val pairs = Vector(gold("p1", Stratum.ProbabilisticRejected, Different, Rejected))
    assert(Weighting.weights(pairs, Map.empty).isLeft)
    val two = pairs :+ gold("p2", Stratum.ProbabilisticRejected, Different, Rejected)
    assert(Weighting.weights(two, Map(Stratum.ProbabilisticRejected -> 1L)).isLeft)
  }

  test("a stratum with population but no labeled pair is reported as not represented") {
    val pairs = Vector(gold("p1", Stratum.ProbabilisticRejected, Different, Rejected))
    val pop =
      Map[Stratum, Long](Stratum.ProbabilisticRejected -> 30L, Stratum.UnresolvedLlmBand -> 70L)
    val ws = Weighting.weights(pairs, pop).toOption.get
    assert(close(Weighting.representedShare(ws), 0.3))
  }

  // ---- threshold sweep

  private val settings = TestData.policy.settings
  private def prob(score: Double, o: MatchOutcome, blocked: Boolean = false): Scored =
    Scored(Some(MatchPath.Probabilistic), Some(score), blocked, o)

  test("sweep moves probabilistic outcomes with the thresholds, from the recorded score") {
    val x = prob(0.90, Unresolved)
    assert(Sweep.outcome(x, settings, ThresholdPoint(0.93, 0.35)) == Unresolved)
    assert(Sweep.outcome(x, settings, ThresholdPoint(0.90, 0.35)) == Accepted, "inclusive accept")
    assert(Sweep.outcome(x, settings, ThresholdPoint(0.95, 0.90)) == Rejected, "inclusive reject")
    assert(settings.acceptThreshold == 0.93, "the loaded policy is not changed")
  }

  test("sweep keeps the source-ID guard: an accept with a disagreeing source ID stays UNRESOLVED") {
    val x = prob(0.97, Unresolved, blocked = true)
    assert(Sweep.outcome(x, settings, ThresholdPoint(0.93, 0.35)) == Unresolved)
    assert(Sweep.outcome(x, settings, ThresholdPoint(0.99, 0.98)) == Rejected)
  }

  test("exact-ID, deterministic, and conflict decisions never move with the thresholds") {
    val fixed = Vector(
      Scored(Some(MatchPath.ExactId), Some(0.10), acceptBlocked = false, Accepted),
      Scored(Some(MatchPath.ExactId), Some(0.99), acceptBlocked = false, Conflict),
      Scored(
        Some(MatchPath.DeterministicBibliographic),
        Some(0.20),
        acceptBlocked = false,
        Accepted
      )
    )
    val grid = Sweep.grid(Vector(0.5, 0.93, 0.99), Vector(0.05, 0.35, 0.6))
    fixed.foreach { x =>
      assert(!x.moves)
      grid.foreach(p => assert(Sweep.outcome(x, settings, p) == x.recorded))
    }
  }

  test("scored decisions come from rules fired and reason codes as written") {
    val x = Scored.of(
      Vector("features.context", "probabilistic.score", "threshold.unresolved"),
      Vector("SCORE_BETWEEN_THRESHOLDS", "SOURCE_ID_DISAGREES_DBLP_PERSON"),
      Some(0.5),
      Unresolved
    )
    assert(x.moves && x.acceptBlocked)
    val e = Scored.of(
      Vector("features.context", "exact-id.orcid.conflict"),
      Vector(),
      Some(0.9),
      Conflict
    )
    assert(!e.moves)
  }

  test("the sweep reapplies the er-rules-v2 given-name guard from GIVEN_NAMES_DIFFER") {
    val blocked = Scored.of(
      Vector("features.context", "probabilistic.score", "threshold.accept"),
      Vector(
        "SCORE_AT_OR_ABOVE_ACCEPT",
        "GIVEN_NAME_CONFLICT_BLOCKS_ACCEPT",
        scholarchain.er.policy.DecisionEngine.GivenNamesDiffer
      ),
      Some(0.97),
      Unresolved
    )
    assert(blocked.moves && blocked.acceptBlocked)
    assert(Sweep.reproduces(Vector("x" -> blocked), settings).isEmpty)
    // Below the accept threshold the conflict is recorded too, so a lower accept threshold in the
    // sweep never turns it into a merge.
    val low = Scored.of(
      Vector("features.context", "probabilistic.score", "threshold.unresolved"),
      Vector("SCORE_BETWEEN_THRESHOLDS", scholarchain.er.policy.DecisionEngine.GivenNamesDiffer),
      Some(0.80),
      Unresolved
    )
    assert(low.acceptBlocked)
    assert(Sweep.outcome(low, settings, ThresholdPoint(0.75, 0.35)) == Unresolved)
    val plain = Scored.of(
      Vector("features.context", "probabilistic.score", "threshold.unresolved"),
      Vector("SCORE_BETWEEN_THRESHOLDS"),
      Some(0.80),
      Unresolved
    )
    assert(Sweep.outcome(plain, settings, ThresholdPoint(0.75, 0.35)) == Accepted)
  }

  test("sweep self-check flags an outcome it cannot reproduce at the recorded thresholds") {
    val ok =
      Vector("a" -> prob(0.95, Accepted), "b" -> prob(0.5, Unresolved), "c" -> prob(0.2, Rejected))
    assert(Sweep.reproduces(ok, settings).isEmpty)
    val bad = ok :+ ("d" -> prob(0.95, Rejected))
    assert(Sweep.reproduces(bad, settings).map(_.takeWhile(_ != ':')) == Vector("d"))
  }

  test("grid pairs every accept with every strictly lower reject") {
    val g = Sweep.grid(Vector(0.9, 0.5), Vector(0.5, 0.3))
    assert(
      g == Vector(ThresholdPoint(0.5, 0.3), ThresholdPoint(0.9, 0.3), ThresholdPoint(0.9, 0.5))
    )
  }

  test("run sweep: fixed decisions counted once, moving decisions reclassified per point") {
    val r = new RunSweep
    Vector(
      prob(0.95, Accepted),
      prob(0.80, Unresolved),
      prob(0.20, Rejected),
      prob(0.96, Unresolved, blocked = true),
      Scored(Some(MatchPath.ExactId), Some(0.1), acceptBlocked = false, Conflict)
    ).foreach(r.add)
    assert(r.total == 5L && r.movingCount == 4L)
    val at = r.counts(settings, ThresholdPoint(0.93, 0.35))
    assert(at(Accepted) == 1L && at(Unresolved) == 2L && at(Rejected) == 1L && at(Conflict) == 1L)
    val low = r.counts(settings, ThresholdPoint(0.75, 0.35))
    assert(low(Accepted) == 2L && low(Unresolved) == 1L, "the blocked pair stays UNRESOLVED")
    val high = r.counts(settings, ThresholdPoint(0.99, 0.85))
    assert(high(Rejected) == 2L && high(Unresolved) == 2L && high(Accepted) == 0L)
  }

  // ---- evaluation design

  test("the evaluation config loads and holds the recorded thresholds in its grid") {
    val c = EvaluationConfig.load().toOption.get
    assert(c.evaluationVersion == "er-evaluation-v1")
    assert(c.acceptGrid.contains(settings.acceptThreshold))
    assert(c.rejectGrid.contains(settings.rejectThreshold))
  }

  test("the evaluation config fails closed on an empty or out-of-range grid") {
    def parse(h: String) = EvaluationConfig.fromConfig(ConfigFactory.parseString(h))
    assert(
      parse(
        """evaluation { evaluation-version = "x", accept-grid = [], reject-grid = [0.3] }"""
      ).isLeft
    )
    assert(
      parse(
        """evaluation { evaluation-version = "x", accept-grid = [1.2], reject-grid = [0.3] }"""
      ).isLeft
    )
    assert(parse("""evaluation { accept-grid = [0.9], reject-grid = [0.3] }""").isLeft)
  }

  test("a blank, whitespace, or placeholder evaluation version fails closed naming the key") {
    def parse(h: String) = EvaluationConfig.fromConfig(ConfigFactory.parseString(h))
    Vector("\"\"", "\"   \"", "\"__UNSET__\"", "\"er evaluation\"").foreach { v =>
      val r = parse(
        s"""evaluation { evaluation-version = $v, accept-grid = [0.9], reject-grid = [0.3] }"""
      )
      assert(
        r.left.toOption.exists(_.exists(_.contains("evaluation.evaluation-version"))),
        s"$v -> $r"
      )
    }
    assert(
      parse(
        """evaluation { evaluation-version = "x", accept-grid = [0.9], reject-grid = [0.3] }"""
      ).isRight
    )
  }
}
