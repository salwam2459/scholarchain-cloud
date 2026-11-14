package scholarchain.er.review

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Try

import com.typesafe.config.{Config, ConfigFactory, ConfigParseOptions}
import scholarchain.core.{
  AuthorMention,
  MatchDecision,
  MatchOutcome,
  Sha256,
  WorkIdNamespace,
  WorkRecord
}
import scholarchain.core.config.ConfigLoader
import scholarchain.core.resolution.MatchCandidate
import scholarchain.er.policy.MatchPath

/**
 * A sampling stratum of researcher (mention) decisions. Strata follow the match paths of
 * `er-rules-v1` and split the unresolved band. [[Stratum.Other]] collects decisions that fit no
 * stratum; it is counted and never sampled.
 */
sealed abstract class Stratum(val id: String, val outcome: Option[MatchOutcome])

object Stratum {
  import MatchOutcome._

  case object ExactIdAccepted extends Stratum("exact-id/accepted", Some(Accepted))
  case object ConflictSupported
      extends Stratum("exact-id/conflict-supported-by-other-evidence", Some(Conflict))
  case object ConflictOther extends Stratum("exact-id/conflict-other", Some(Conflict))
  case object DeterministicAccepted
      extends Stratum("deterministic-bibliographic/accepted", Some(Accepted))
  case object ProbabilisticAccepted extends Stratum("probabilistic/accepted", Some(Accepted))
  case object UnresolvedSourceIdBlocked
      extends Stratum("probabilistic/unresolved-source-id-blocked", Some(Unresolved))
  case object UnresolvedLlmBand
      extends Stratum("probabilistic/unresolved-llm-band", Some(Unresolved))
  case object UnresolvedOutsideBand
      extends Stratum("probabilistic/unresolved-outside-llm-band", Some(Unresolved))
  case object ProbabilisticRejected extends Stratum("probabilistic/rejected", Some(Rejected))
  case object Other extends Stratum("other", None)

  val sampled: Vector[Stratum] = Vector(
    ExactIdAccepted,
    ConflictSupported,
    ConflictOther,
    DeterministicAccepted,
    ProbabilisticAccepted,
    UnresolvedSourceIdBlocked,
    UnresolvedLlmBand,
    UnresolvedOutsideBand,
    ProbabilisticRejected
  )
  val all: Vector[Stratum] = sampled :+ Other

  def byId(id: String): Option[Stratum] = all.find(_.id == id)

  /** The stratum of one mention decision, from its outcome, rules fired, and reason codes. */
  def of(d: MatchDecision): Stratum = {
    val reasons = d.reasonCodes.toSet
    (MatchPath.fromRulesFired(d.rulesFired), d.decision) match {
      case (Some(MatchPath.ExactId), Accepted) => ExactIdAccepted
      case (Some(MatchPath.ExactId), Conflict) =>
        if (reasons.contains("CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE")) ConflictSupported
        else ConflictOther
      case (Some(MatchPath.DeterministicBibliographic), Accepted) => DeterministicAccepted
      case (Some(MatchPath.Probabilistic), Accepted)              => ProbabilisticAccepted
      case (Some(MatchPath.Probabilistic), Rejected)              => ProbabilisticRejected
      case (Some(MatchPath.Probabilistic), Unresolved) =>
        if (reasons.contains("SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT")) UnresolvedSourceIdBlocked
        else if (reasons.contains("LLM_BAND_ELIGIBLE")) UnresolvedLlmBand
        else UnresolvedOutsideBand
      case _ => Other
    }
  }
}

/** The versioned sampling design (`review-queue-v1.conf`). */
final case class ReviewQueueConfig(
    samplerVersion: String,
    targetPairs: Int,
    maxConflictPairs: Int,
    maxCoauthorsListed: Int,
    quotas: Vector[(Stratum, Int)]
) {
  def quotaOf(s: Stratum): Int = quotas.collectFirst { case (`s`, q) => q }.getOrElse(0)
}

object ReviewQueueConfig {
  val Resource = "scholarchain/er/review-queue-v1.conf"
  val Root = "review-queue"

  private val strict = ConfigParseOptions.defaults().setAllowMissing(false)

  def load(): Either[Vector[String], ReviewQueueConfig] =
    Try(ConfigFactory.parseResources(getClass.getClassLoader, Resource, strict)).toEither.left
      .map(e => Vector(s"$Resource: ${e.getMessage}"))
      .flatMap(fromConfig)

  def fromConfig(c: Config): Either[Vector[String], ReviewQueueConfig] = {
    val errors = Vector.newBuilder[String]
    def at(k: String) = s"$Root.$k"
    // A quota key holds a `/`, so its HOCON path is quoted (`review-queue.quotas."exact-id/accepted"`);
    // errors name that path exactly.
    def quota(k: String) = s"""${at("quotas")}."$k""""
    def int(k: String, lo: Int): Int =
      Try(c.getInt(at(k))).fold(
        e => { errors += s"${at(k)}: ${e.getMessage}"; 0 },
        n => { if (n < lo) errors += s"${at(k)}: must be >= $lo, got $n"; n }
      )
    // Fail closed: the sampler version is written into every review row, so a blank, whitespace,
    // or placeholder value is refused naming the key.
    val version = Try(c.getString(at("sampler-version"))).fold(
      e => { errors += s"${at("sampler-version")}: ${e.getMessage}"; "" },
      v => {
        if (
          v.isEmpty || v.exists(ch => ch.isWhitespace || ch.isControl) ||
          v == ConfigLoader.Placeholder
        )
          errors += s"${at("sampler-version")}: must be non-empty without whitespace and not " +
            ConfigLoader.Placeholder
        v
      }
    )
    val target = int("target-pairs", 1)
    val maxConflict = int("max-conflict-pairs", 0)
    val maxCoauthors = int("max-coauthors-listed", 1)
    val quotaObj = Try(c.getConfig(at("quotas"))).toOption
    if (quotaObj.isEmpty) errors += s"${at("quotas")}: missing"
    val quoted: Map[String, Int] = quotaObj.toVector.flatMap { q =>
      q.root().keySet().asScala.toVector.sorted.map { k =>
        val path = "\"" + k + "\""
        k -> Try(q.getInt(path)).fold(
          e => { errors += s"${quota(k)}: ${e.getMessage}"; 0 },
          n => { if (n < 0) errors += s"${quota(k)}: must be >= 0, got $n"; n }
        )
      }
    }.toMap
    quoted.keys.toVector.sorted.foreach { k =>
      if (!Stratum.sampled.exists(_.id == k)) errors += s"${quota(k)}: unknown stratum"
    }
    Stratum.sampled.foreach { s =>
      if (quotaObj.isDefined && !quoted.contains(s.id))
        errors += s"${quota(s.id)}: missing"
    }
    val quotas = Stratum.sampled.map(s => s -> quoted.getOrElse(s.id, 0))
    val sum = quotas.map(_._2).sum
    if (quotaObj.isDefined && sum != target)
      errors += s"${at("quotas")}: quotas add up to $sum, target-pairs is $target"
    val conflicts = quotas.collect {
      case (s, q) if s.outcome.contains(MatchOutcome.Conflict) => q
    }.sum
    if (conflicts > maxConflict)
      errors += s"${at("quotas")}: CONFLICT quotas add up to $conflicts, above max-conflict-pairs $maxConflict"
    val found = errors.result()
    if (found.nonEmpty) Left(found)
    else Right(ReviewQueueConfig(version, target, maxConflict, maxCoauthors, quotas))
  }
}

/** One sampled decision with its sampling rank. */
final case class Sampled(
    stratum: Stratum,
    rank: String,
    candidateKey: String,
    decision: MatchDecision
)

/**
 * Deterministic stratified sampling without a random generator: each decision gets the rank
 * SHA-256(`<seed>|sample|<candidate key>`), and each stratum keeps the `quota` smallest ranks. The
 * sample depends only on the seed and the set of decisions (not on file or line order), and memory
 * is bounded by the quotas. The candidate key, not the decision ID, is ranked, so a rerun of entity
 * resolution over the same candidates selects the same pairs for the same seed.
 */
final class StratifiedSampler(config: ReviewQueueConfig, seed: Long) {
  private val heaps: Map[Stratum, mutable.PriorityQueue[Sampled]] =
    Stratum.sampled.map { s =>
      s -> mutable.PriorityQueue.empty[Sampled](
        Ordering.by((x: Sampled) => (x.rank, x.candidateKey))
      )
    }.toMap
  private val population = mutable.LinkedHashMap.empty[Stratum, Long]

  def offer(d: MatchDecision): Stratum = {
    val s = Stratum.of(d)
    population.update(s, population.getOrElse(s, 0L) + 1L)
    val quota = config.quotaOf(s)
    if (quota > 0) {
      val key = d.provenance.sourceRecordId
      val item = Sampled(s, StratifiedSampler.rank(seed, "sample", key), key, d)
      val heap = heaps(s)
      if (heap.size < quota) heap.enqueue(item)
      else if (
        Ordering[(String, String)].lt((item.rank, key), (heap.head.rank, heap.head.candidateKey))
      ) {
        heap.dequeue(); heap.enqueue(item)
      }
    }
    s
  }

  def populationOf(s: Stratum): Long = population.getOrElse(s, 0L)

  /** The sample, strata in [[Stratum.sampled]] order, ranks ascending within a stratum. */
  def result: Vector[Sampled] =
    Stratum.sampled.flatMap(s => heaps(s).toVector.sortBy(x => (x.rank, x.candidateKey)))
}

object StratifiedSampler {
  def rank(seed: Long, purpose: String, key: String): String =
    Sha256.hexOfUtf8(s"$seed|$purpose|$key")
}

/** One side of a pair, as shown to the labeler. Every value is copied from a source record. */
final case class SideView(
    source: String,
    mentionId: String,
    workId: String,
    sourceRecordId: String,
    name: String,
    title: String,
    year: String,
    venue: String,
    coauthors: String,
    personIds: String,
    workIds: String
) {
  def cells: Vector[String] =
    Vector(
      source,
      mentionId,
      workId,
      sourceRecordId,
      name,
      title,
      year,
      venue,
      coauthors,
      personIds,
      workIds
    )
}

object SideView {
  val Fields: Vector[String] = Vector(
    "source",
    "mention_id",
    "work_id",
    "source_record_id",
    "name",
    "title",
    "year",
    "venue",
    "coauthors",
    "person_identifiers",
    "work_identifiers"
  )

  /** Other authors in author order, at most `max` names, then `(+N more)`. */
  def coauthors(w: WorkRecord, m: AuthorMention, max: Int): String = {
    val others = w.authors.sortBy(_.position).filter(_.mentionId != m.mentionId).map(_.rawName)
    val shown = others.take(max).mkString("; ")
    if (others.size > max) s"$shown; (+${others.size - max} more)" else shown
  }

  def personIds(m: AuthorMention): String =
    (m.orcid.map(o => s"orcid:$o").toVector ++
      m.sourcePersonKey.map { k =>
        val scheme = if (m.source.wire == "OPENALEX") "openalex-author" else "source-person-key"
        s"$scheme:$k"
      }.toVector).mkString("; ")

  def workIds(w: WorkRecord): String =
    (w.doi.map(d => s"doi:$d").toVector ++
      w.arxivId.map(a => s"arxiv:$a").toVector ++
      (if (w.workIdNamespace == WorkIdNamespace.OpenAlexWork)
         Vector(s"openalex-work:${w.workIdSource}")
       else Vector.empty)).mkString("; ")

  def of(
      m: AuthorMention,
      w: WorkRecord,
      venueNames: Map[String, String],
      maxCoauthors: Int
  ): SideView =
    SideView(
      m.source.wire,
      m.mentionId,
      w.workId,
      m.sourceRecordId,
      m.rawName,
      w.title,
      w.year.map(_.toString).getOrElse(""),
      w.venueId.map(v => venueNames.getOrElse(v, v)).getOrElse(""),
      coauthors(w, m, maxCoauthors),
      personIds(m),
      workIds(w)
    )
}

/** One row of the queue: the labeling view and the system decision, joined by `pairId`. */
final case class QueueRow(pairId: String, a: SideView, b: SideView, sampled: Sampled)

object ReviewQueue {
  val LabelColumn = "label"
  val AllowedLabels: Vector[String] = Vector("same", "different", "unsure")

  val LabelHeader: Vector[String] =
    ("pair_id" +: (SideView.Fields.map("a_" + _) ++ SideView.Fields.map("b_" + _))) :+ LabelColumn

  val DecisionHeader: Vector[String] = Vector(
    "pair_id",
    "decision_id",
    "candidate_key",
    "source_id",
    "target_id",
    "outcome",
    "confidence",
    "score",
    "match_path",
    "stratum",
    "rules_fired",
    "reason_codes",
    "policy_version",
    "model_version",
    "prompt_version",
    "run_id",
    "decided_at",
    "sample_seed",
    "sampler_version"
  )

  /** Words that must never appear in a labeling-file column name (system output). */
  val ForbiddenLabelColumnWords: Vector[String] =
    Vector(
      "decision",
      "outcome",
      "score",
      "confidence",
      "rule",
      "reason",
      "feature",
      "path",
      "stratum"
    )

  def labelCells(r: QueueRow): Vector[String] = (r.pairId +: (r.a.cells ++ r.b.cells)) :+ ""

  def decisionCells(r: QueueRow, seed: Long, samplerVersion: String): Vector[String] = {
    val d = r.sampled.decision
    Vector(
      r.pairId,
      d.decisionId,
      r.sampled.candidateKey,
      d.sourceId,
      d.targetId,
      d.decision.wire,
      d.confidence.toString,
      d.features.get("er.score").map(_.toString).getOrElse(""),
      MatchPath.fromRulesFired(d.rulesFired).map(_.token).getOrElse(""),
      r.sampled.stratum.id,
      d.rulesFired.mkString("; "),
      d.reasonCodes.mkString("; "),
      d.policyVersion,
      d.modelVersion.getOrElse(""),
      d.promptVersion.getOrElse(""),
      d.runId,
      d.decidedAt,
      seed.toString,
      samplerVersion
    )
  }

  /**
   * Orders the sample by SHA-256(`<seed>|row|<candidate key>`) and numbers it `pair-001`... so
   * neither the row position nor the pair ID reveals the stratum or the decision.
   */
  def order(sample: Vector[Sampled], seed: Long): Vector[(String, Sampled)] = {
    val sorted =
      sample.sortBy(s => (StratifiedSampler.rank(seed, "row", s.candidateKey), s.candidateKey))
    val width = math.max(3, sorted.size.toString.length)
    sorted.zipWithIndex.map { case (s, i) => (s"pair-%0${width}d".format(i + 1), s) }
  }

  /**
   * Joins each sampled decision to its J06 candidate and source records, failing on any break in
   * the trace: the candidate must exist with the same two mentions, each mention must exist in its
   * candidate work, and each work must exist.
   */
  def buildRows(
      ordered: Vector[(String, Sampled)],
      candidates: Map[String, MatchCandidate],
      works: Map[String, WorkRecord],
      venueNames: Map[String, String],
      maxCoauthors: Int
  ): Either[Vector[String], Vector[QueueRow]] = {
    val errors = Vector.newBuilder[String]
    val rows = ordered.flatMap { case (pairId, s) =>
      val d = s.decision
      def side(mentionId: String, workId: String): Option[SideView] =
        works.get(workId) match {
          case None => errors += s"$pairId: work $workId not found"; None
          case Some(w) =>
            w.authors.find(_.mentionId == mentionId) match {
              case None => errors += s"$pairId: mention $mentionId not found in work $workId"; None
              case Some(m) => Some(SideView.of(m, w, venueNames, maxCoauthors))
            }
        }
      candidates.get(s.candidateKey) match {
        case None => errors += s"$pairId: candidate ${s.candidateKey} not found in J06 input"; None
        case Some(c) if c.entityA != d.sourceId || c.entityB != d.targetId =>
          errors += s"$pairId: candidate ${s.candidateKey} entities differ from the decision"; None
        case Some(c) =>
          for {
            a <- side(c.entityA, c.workA)
            b <- side(c.entityB, c.workB)
          } yield QueueRow(pairId, a, b, s)
      }
    }
    val found = errors.result()
    if (found.nonEmpty) Left(found) else Right(rows)
  }

  def readme(
      seed: Long,
      samplerVersion: String,
      runId: String,
      policyVersion: String,
      rows: Int
  ): String =
    s"""# Gold-set review queue (researcher pairs)
       |
       |`${BuildReviewQueue.LabelFile}` has $rows rows. Each row is one pair of author mentions (side `a`
       |and side `b`) taken from the entity-resolution candidates. Decide whether the two mentions
       |refer to the same researcher, and write one label in the last column, `label`:
       |
       |- `same`: both mentions are the same person.
       |- `different`: they are two different people.
       |- `unsure`: the information in the row and in the linked source records is not enough to
       |  decide.
       |
       |Rules:
       |
       |- One label per row, exactly one of `same`, `different`, `unsure` (lowercase). Leave no row
       |  empty when you are done.
       |- Do not edit, add, remove, or reorder any other column or row. The pair ID and the record
       |  IDs (`*_mention_id`, `*_work_id`, `*_source_record_id`) trace each row to its source records.
       |- A cell that starts with an apostrophe followed by `=`, `+`, `-`, or `@` was protected
       |  against spreadsheet formulas. The apostrophe is not part of the source text.
       |- Save as "CSV UTF-8 (comma delimited)" under the same file name.
       |
       |The system decisions for these pairs (outcome, score, rules, reason codes) are kept in a
       |separate file, `${BuildReviewQueue.DecisionFile}`. **Do not open it while labeling**, so the
       |labels stay independent of the system. Labels are used only for evaluation and never for
       |matching rules or thresholds.
       |
       |Sample: seed $seed, sampler `$samplerVersion`, entity-resolution run `$runId`, policy
       |`$policyVersion`.
       |""".stripMargin
}
