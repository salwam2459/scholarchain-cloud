package scholarchain.er.review

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable

import scholarchain.core.{MatchDecision, Sha256, Venue, Wire, WorkRecord}
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.er.run.ResolveCandidates

/** The first pass over the decisions: the filled sampler, the run, the policy, lines read. */
final case class SamplePass(
    sampler: StratifiedSampler,
    runId: String,
    policyVersion: String,
    read: Long
)

/** Command-line arguments of [[BuildReviewQueue]]. */
final case class ReviewQueueArgs(
    decisions: Path,
    candidates: Vector[Path],
    works: Vector[Path],
    venues: Vector[Path],
    seed: Long,
    output: Path
)

object ReviewQueueArgs {
  val Usage: String =
    "usage: BuildReviewQueue --decisions <ResolveCandidates output dir> --candidates <J06 dir>... " +
      "--works <dir>... [--venues <dir>...] --seed <integer> --output <new dir>"

  def parse(args: Vector[String]): Either[String, ReviewQueueArgs] = {
    val multi = mutable.LinkedHashMap.empty[String, Vector[String]]
    def loop(rest: List[String]): Either[String, Unit] = rest match {
      case Nil => Right(())
      case flag :: value :: tail if flag.startsWith("--") =>
        multi.update(flag, multi.getOrElse(flag, Vector.empty) :+ value); loop(tail)
      case other :: _ => Left(s"unexpected argument '$other'\n$Usage")
    }
    def one(flag: String): Either[String, String] = multi.get(flag) match {
      case Some(Vector(v)) => Right(v)
      case Some(_)         => Left(s"$flag given more than once")
      case None            => Left(s"$flag is required\n$Usage")
    }
    def many(flag: String, required: Boolean): Either[String, Vector[Path]] = {
      val v = multi.getOrElse(flag, Vector.empty).map(Paths.get(_))
      if (required && v.isEmpty) Left(s"$flag is required\n$Usage") else Right(v)
    }
    val known = Set("--decisions", "--candidates", "--works", "--venues", "--seed", "--output")
    for {
      _ <- loop(args.toList)
      _ <- multi.keys.find(k => !known.contains(k)).map(k => s"unknown flag $k\n$Usage").toLeft(())
      decisions <- one("--decisions")
      candidates <- many("--candidates", required = true)
      works <- many("--works", required = true)
      venues <- many("--venues", required = false)
      seedText <- one("--seed")
      seed <- seedText.toLongOption.toRight(s"--seed must be an integer, got '$seedText'")
      out <- one("--output")
    } yield ReviewQueueArgs(Paths.get(decisions), candidates, works, venues, seed, Paths.get(out))
  }
}

/**
 * Builds the gold-set review queue from the decisions of one [[ResolveCandidates]] run.
 *
 * It reads only system outputs and source records: MatchDecision lines under
 * `decisions/kind=mention/`, J06 MatchCandidate lines, WorkRecord lines, and optional Venue lines.
 * It never reads labels. It samples [[ReviewQueueConfig]] quotas per [[Stratum]] with
 * [[StratifiedSampler]] (deterministic for a seed), checks that every sampled pair traces to an
 * existing candidate, mentions, and works, and writes into a new directory (an existing one is
 * refused, so a labeled file is never overwritten):
 *
 *   - [[LabelFile]]: the labeling sheet, source data only, with an empty `label` column;
 *   - [[DecisionFile]]: the system decision of each pair, keyed by the same pair ID;
 *   - `README.md`: labeling instructions.
 *
 * Returns a summary (seed, run ID, strata populations and counts, file hashes). No AWS call.
 */
object BuildReviewQueue {
  val LabelFile = "gold-review-labels.csv"
  val DecisionFile = "gold-review-system-decisions.csv"
  val ReadmeFile = "README.md"

  def main(args: Array[String]): Unit =
    ReviewQueueConfig.load().flatMap(c => run(args.toVector, c)) match {
      case Right(summary) => println(ujson.write(summary, indent = 2))
      case Left(errors) =>
        errors.foreach(e => System.err.println(s"error: $e"))
        sys.exit(2)
    }

  def run(rawArgs: Vector[String], config: ReviewQueueConfig): Either[Vector[String], ujson.Obj] =
    for {
      args <- ReviewQueueArgs.parse(rawArgs).left.map(Vector(_))
      _ <-
        if (Files.exists(args.output))
          Left(Vector(s"output ${args.output} exists; refusing to overwrite"))
        else Right(())
      pass <- sample(args, config)
      sampler = pass.sampler
      runId = pass.runId
      policyVersion = pass.policyVersion
      read = pass.read
      ordered = ReviewQueue.order(sampler.result, args.seed)
      keys = ordered.map(_._2.candidateKey).toSet
      _ <-
        if (keys.size == ordered.size) Right(())
        else Left(Vector("a candidate key occurs twice in the decisions"))
      candidates <- loadCandidates(args.candidates, keys)
      workIds = candidates.values.flatMap(c => Vector(c.workA, c.workB)).toSet
      works <- loadWorks(args.works, workIds)
      venueIds = works.values.flatMap(_.venueId).toSet
      venues <- loadVenues(args.venues, venueIds)
      rows <- ReviewQueue.buildRows(ordered, candidates, works, venues, config.maxCoauthorsListed)
      conflicts = rows.count(_.sampled.decision.decision.wire == "CONFLICT")
      _ <-
        if (conflicts <= config.maxConflictPairs) Right(())
        else Left(Vector(s"$conflicts CONFLICT pairs exceed max-conflict-pairs"))
      summary <- write(args, config, rows, sampler, runId, policyVersion, read)
    } yield summary

  private def sample(
      args: ReviewQueueArgs,
      config: ReviewQueueConfig
  ): Either[Vector[String], SamplePass] = {
    val root =
      args.decisions.resolve("decisions").resolve(s"kind=${MatchCandidateKind.Mention.wire}")
    val files = ResolveCandidates.partFiles(root)
    if (files.isEmpty) Left(Vector(s"no decision files under $root"))
    else {
      val sampler = new StratifiedSampler(config, args.seed)
      val errors = Vector.newBuilder[String]
      val runIds = mutable.LinkedHashSet.empty[String]
      val policies = mutable.LinkedHashSet.empty[String]
      var read = 0L
      files.foreach { p =>
        ResolveCandidates.eachLine(p) { (line, n) =>
          Wire.decode[MatchDecision](line) match {
            case Right(d) =>
              read += 1
              runIds += d.runId
              policies += d.policyVersion
              sampler.offer(d)
            case Left(e) => errors += s"${p.getFileName}:$n: ${e.map(_.message).mkString("; ")}"
          }
        }
      }
      val found = errors.result()
      if (found.nonEmpty) Left(found.take(20))
      else if (runIds.size != 1)
        Left(Vector(s"decisions must come from one run, found ${runIds.size}"))
      else if (policies.size != 1)
        Left(Vector(s"decisions must share one policy, found ${policies.size}"))
      else Right(SamplePass(sampler, runIds.head, policies.head, read))
    }
  }

  private def stream[A](roots: Vector[Path], decode: String => Either[String, A])(
      keep: A => Unit
  ): Vector[String] = {
    val errors = Vector.newBuilder[String]
    roots.flatMap(ResolveCandidates.partFiles).foreach { p =>
      ResolveCandidates.eachLine(p) { (line, n) =>
        decode(line).fold(e => errors += s"${p.getFileName}:$n: $e", keep)
      }
    }
    errors.result()
  }

  private def loadCandidates(
      roots: Vector[Path],
      keys: Set[String]
  ): Either[Vector[String], Map[String, MatchCandidate]] = {
    val out = mutable.LinkedHashMap.empty[String, MatchCandidate]
    val errors = stream[MatchCandidate](
      roots,
      l => Wire.decode[MatchCandidate](l).left.map(_.map(_.message).mkString("; "))
    ) { c =>
      if (keys.contains(c.candidateKey) && !out.contains(c.candidateKey))
        out.update(c.candidateKey, c)
    }
    if (errors.nonEmpty) Left(errors.take(20)) else Right(out.toMap)
  }

  private def loadWorks(
      roots: Vector[Path],
      ids: Set[String]
  ): Either[Vector[String], Map[String, WorkRecord]] = {
    val out = mutable.LinkedHashMap.empty[String, WorkRecord]
    val errors = stream[WorkRecord](
      roots,
      l => Wire.decode[WorkRecord](l).left.map(_.map(_.message).mkString("; "))
    ) { w =>
      if (ids.contains(w.workId) && !out.contains(w.workId)) out.update(w.workId, w)
    }
    if (errors.nonEmpty) Left(errors.take(20)) else Right(out.toMap)
  }

  private def loadVenues(
      roots: Vector[Path],
      ids: Set[String]
  ): Either[Vector[String], Map[String, String]] = {
    val out = mutable.LinkedHashMap.empty[String, String]
    val errors =
      stream[Venue](roots, l => Wire.decode[Venue](l).left.map(_.map(_.message).mkString("; "))) {
        v => if (ids.contains(v.venueId) && !out.contains(v.venueId)) out.update(v.venueId, v.name)
      }
    if (errors.nonEmpty) Left(errors.take(20)) else Right(out.toMap)
  }

  private def write(
      args: ReviewQueueArgs,
      config: ReviewQueueConfig,
      rows: Vector[QueueRow],
      sampler: StratifiedSampler,
      runId: String,
      policyVersion: String,
      read: Long
  ): Either[Vector[String], ujson.Obj] = {
    val labels = Csv.render(ReviewQueue.LabelHeader, rows.map(ReviewQueue.labelCells))
    val decisions = Csv.render(
      ReviewQueue.DecisionHeader,
      rows.map(r => ReviewQueue.decisionCells(r, args.seed, config.samplerVersion))
    )
    val readme =
      ReviewQueue.readme(args.seed, config.samplerVersion, runId, policyVersion, rows.size)
    // Self-check before anything is written: both files parse back to the same table.
    val check = for {
      l <- Csv.parse(labels)
      d <- Csv.parse(decisions)
      _ <-
        if (l.size == rows.size + 1 && l.forall(_.size == ReviewQueue.LabelHeader.size)) Right(())
        else Left("label file does not parse back to its rows")
      _ <-
        if (d.size == rows.size + 1 && d.forall(_.size == ReviewQueue.DecisionHeader.size))
          Right(())
        else Left("decision file does not parse back to its rows")
    } yield ()
    check.left.map(Vector(_)).map { _ =>
      Files.createDirectories(args.output)
      val files = Vector(
        LabelFile -> labels,
        DecisionFile -> decisions,
        ReadmeFile -> readme
      )
      files.foreach { case (name, text) =>
        Files.write(args.output.resolve(name), text.getBytes(StandardCharsets.UTF_8))
      }
      val strata = Stratum.all.map { s =>
        val quota = config.quotaOf(s)
        val got = rows.count(_.sampled.stratum == s)
        s.id -> ujson.Obj(
          "population" -> ujson.Num(sampler.populationOf(s).toDouble),
          "quota" -> ujson.Num(quota.toDouble),
          "sampled" -> ujson.Num(got.toDouble),
          "shortfall" -> ujson.Num((quota - got).max(0).toDouble)
        )
      }
      ujson.Obj(
        "schemaVersion" -> "er-review-queue-summary-v1",
        "samplerVersion" -> config.samplerVersion,
        "seed" -> ujson.Str(args.seed.toString),
        "decisionsRunId" -> runId,
        "policyVersion" -> policyVersion,
        "mentionDecisionsRead" -> ujson.Num(read.toDouble),
        "pairs" -> ujson.Num(rows.size.toDouble),
        "targetPairs" -> ujson.Num(config.targetPairs.toDouble),
        "conflictPairs" ->
          ujson.Num(rows.count(_.sampled.decision.decision.wire == "CONFLICT").toDouble),
        "maxConflictPairs" -> ujson.Num(config.maxConflictPairs.toDouble),
        "strata" -> ujson.Obj.from(strata),
        "labelColumns" -> ujson.Arr.from(ReviewQueue.LabelHeader.map(ujson.Str(_))),
        "files" -> ujson.Obj.from(files.map { case (name, text) =>
          name -> ujson.Str(Sha256.contentHash(text))
        })
      )
    }
  }
}
