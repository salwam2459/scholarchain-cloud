package scholarchain.er.evaluation

import scala.collection.mutable

import scholarchain.core.MatchOutcome
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.review.{Csv, ReviewQueue, Stratum}

/**
 * A human gold label of one researcher pair (stage L08). Only the evaluation package reads labels;
 * matching code never does (enforced by the no-label-leakage test in `ErPolicySpec`).
 */
sealed abstract class GoldLabel(val wire: String)

object GoldLabel {
  case object Same extends GoldLabel("same")
  case object Different extends GoldLabel("different")
  case object Unsure extends GoldLabel("unsure")

  val values: Vector[GoldLabel] = Vector(Same, Different, Unsure)

  /** The labels that enter the metrics (`unsure` is counted and excluded). */
  val decisive: Vector[GoldLabel] = Vector(Same, Different)

  /** Exact lowercase token; surrounding whitespace is ignored, anything else is refused. */
  def parse(cell: String): Option[GoldLabel] = values.find(_.wire == cell.trim)
}

/** One side of a labeled pair, as written in the labeling file (source-record view). */
final case class LabeledSide(
    source: String,
    mentionId: String,
    workId: String,
    sourceRecordId: String,
    name: String
)

/** One row of the labeling file with its human label. */
final case class LabeledPair(pairId: String, a: LabeledSide, b: LabeledSide, label: GoldLabel)

/** One row of the system-decision file written by the review-queue generator. */
final case class SystemPair(
    pairId: String,
    decisionId: String,
    candidateKey: String,
    sourceId: String,
    targetId: String,
    outcome: MatchOutcome,
    confidence: Double,
    score: Option[Double],
    matchPath: String,
    stratum: Stratum,
    rulesFired: Vector[String],
    reasonCodes: Vector[String],
    policyVersion: String,
    modelVersion: Option[String],
    promptVersion: Option[String],
    runId: String,
    decidedAt: String,
    sampleSeed: String,
    samplerVersion: String
)

/** A labeled pair joined to its system decision by pair ID. */
final case class GoldPair(labeled: LabeledPair, system: SystemPair) {
  def pairId: String = labeled.pairId
  def label: GoldLabel = labeled.label
  def outcome: MatchOutcome = system.outcome
}

/**
 * Reads the labeling file and the system-decision file of the review queue and joins them by pair
 * ID. Fails closed: a wrong header, a short row, an unknown label, outcome, or stratum, a duplicate
 * or missing pair ID, or a pair whose mention IDs or candidate key differ between the two files.
 */
object GoldSet {

  private def table(
      text: String,
      header: Vector[String],
      name: String
  ): Either[Vector[String], Vector[Map[String, String]]] =
    Csv.parse(text).left.map(e => Vector(s"$name: $e")).flatMap { rows =>
      if (rows.isEmpty) Left(Vector(s"$name: empty file"))
      else if (rows.head != header)
        Left(Vector(s"$name: header differs from the review-queue header"))
      else {
        val errors = rows.tail.zipWithIndex.collect {
          case (r, i) if r.size != header.size =>
            s"$name: row ${i + 2} has ${r.size} cells, expected ${header.size}"
        }
        if (errors.nonEmpty) Left(errors)
        else Right(rows.tail.map(r => header.zip(r.map(Csv.unguard)).toMap))
      }
    }

  private def unique[A](rows: Vector[A], id: A => String, name: String): Vector[String] =
    rows
      .groupBy(id)
      .collect { case (k, v) if v.size > 1 => s"$name: pair ID $k occurs twice" }
      .toVector
      .sorted

  private def side(r: Map[String, String], p: String): LabeledSide =
    LabeledSide(
      r(s"${p}_source"),
      r(s"${p}_mention_id"),
      r(s"${p}_work_id"),
      r(s"${p}_source_record_id"),
      r(s"${p}_name")
    )

  def parseLabels(text: String): Either[Vector[String], Vector[LabeledPair]] =
    table(text, ReviewQueue.LabelHeader, "labels").flatMap { rows =>
      val errors = Vector.newBuilder[String]
      val pairs = rows.flatMap { r =>
        val id = r("pair_id")
        GoldLabel.parse(r(ReviewQueue.LabelColumn)) match {
          case Some(l) => Some(LabeledPair(id, side(r, "a"), side(r, "b"), l))
          case None =>
            errors += s"labels: $id: label '${r(ReviewQueue.LabelColumn)}' is not one of " +
              GoldLabel.values.map(_.wire).mkString(", ")
            None
        }
      }
      val found = errors.result() ++ unique[LabeledPair](pairs, _.pairId, "labels")
      if (found.nonEmpty) Left(found) else Right(pairs)
    }

  private def list(cell: String): Vector[String] =
    if (cell.trim.isEmpty) Vector.empty else cell.split("; ", -1).toVector

  private def opt(cell: String): Option[String] = if (cell.isEmpty) None else Some(cell)

  def parseSystem(text: String): Either[Vector[String], Vector[SystemPair]] =
    table(text, ReviewQueue.DecisionHeader, "system decisions").flatMap { rows =>
      val errors = Vector.newBuilder[String]
      val pairs = rows.flatMap { r =>
        val id = r("pair_id")
        def bad(m: String): Option[SystemPair] = { errors += s"system decisions: $id: $m"; None }
        val score = r("score")
        (
          MatchOutcome.fromWire(r("outcome")),
          Stratum.byId(r("stratum")).filter(Stratum.sampled.contains),
          r("confidence").toDoubleOption,
          if (score.isEmpty) Some(None) else score.toDoubleOption.map(Some(_))
        ) match {
          case (None, _, _, _) => bad(s"unknown outcome '${r("outcome")}'")
          case (_, None, _, _) => bad(s"unknown stratum '${r("stratum")}'")
          case (_, _, None, _) => bad(s"confidence '${r("confidence")}'")
          case (_, _, _, None) => bad(s"score '$score'")
          case (Some(o), Some(s), Some(c), Some(sc)) =>
            Some(
              SystemPair(
                id,
                r("decision_id"),
                r("candidate_key"),
                r("source_id"),
                r("target_id"),
                o,
                c,
                sc,
                r("match_path"),
                s,
                list(r("rules_fired")),
                list(r("reason_codes")),
                r("policy_version"),
                opt(r("model_version")),
                opt(r("prompt_version")),
                r("run_id"),
                r("decided_at"),
                r("sample_seed"),
                r("sampler_version")
              )
            )
        }
      }
      val found = errors.result() ++ unique[SystemPair](pairs, _.pairId, "system decisions")
      if (found.nonEmpty) Left(found) else Right(pairs)
    }

  /**
   * Joins labels and system decisions one to one by pair ID, in pair-ID order. Every labeled pair
   * needs a system decision and every system decision a labeled pair; the two files must name the
   * same mentions, and the candidate key must be the canonical key of those mentions. All system
   * decisions must come from one run, one policy, one seed, and one sampler.
   */
  def join(
      labels: Vector[LabeledPair],
      system: Vector[SystemPair]
  ): Either[Vector[String], Vector[GoldPair]] = {
    val errors = Vector.newBuilder[String]
    val byId = system.map(s => s.pairId -> s).toMap
    val labeledIds = labels.map(_.pairId).toSet
    system.filterNot(s => labeledIds.contains(s.pairId)).foreach { s =>
      errors += s"${s.pairId}: system decision has no labeled pair"
    }
    val joined = labels.flatMap { l =>
      byId.get(l.pairId) match {
        case None => errors += s"${l.pairId}: labeled pair has no system decision"; None
        case Some(s) =>
          val problems = mutable.ArrayBuffer.empty[String]
          if (l.a.mentionId != s.sourceId) problems += "a_mention_id differs from source_id"
          if (l.b.mentionId != s.targetId) problems += "b_mention_id differs from target_id"
          if (s.candidateKey != MatchCandidate.keyOf(s.sourceId, s.targetId))
            problems += "candidate_key is not source_id|target_id"
          if (problems.nonEmpty) {
            problems.foreach(p => errors += s"${l.pairId}: $p"); None
          } else Some(GoldPair(l, s))
      }
    }
    def single(name: String, values: Vector[String]): Unit =
      if (values.distinct.size > 1)
        errors += s"system decisions span ${values.distinct.size} values of $name"
    single("run_id", system.map(_.runId))
    single("policy_version", system.map(_.policyVersion))
    single("sample_seed", system.map(_.sampleSeed))
    single("sampler_version", system.map(_.samplerVersion))
    val keys = system.map(_.candidateKey)
    if (keys.distinct.size != keys.size) errors += "a candidate key occurs in two pairs"
    val found = errors.result()
    if (found.nonEmpty) Left(found) else Right(joined.sortBy(_.pairId))
  }
}
