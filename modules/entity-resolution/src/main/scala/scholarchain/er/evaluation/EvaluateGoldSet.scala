package scholarchain.er.evaluation

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.collection.mutable
import scala.util.Try

import scholarchain.core.{MatchDecision, MatchOutcome, Sha256, Wire, WorkRecord}
import scholarchain.core.resolution.{MatchCandidate, MatchCandidateKind}
import scholarchain.er.policy.ErPolicy
import scholarchain.er.review.{Csv, Stratum}
import scholarchain.er.run.ResolveCandidates

/** Command-line arguments of [[EvaluateGoldSet]]. */
final case class EvaluationArgs(
    labels: Path,
    systemDecisions: Path,
    decisions: Path,
    adjudicationRun: Path,
    candidates: Vector[Path],
    works: Vector[Path],
    output: Path
)

object EvaluationArgs {
  val Usage: String =
    "usage: EvaluateGoldSet --labels <gold-review-labels.csv> " +
      "--system-decisions <gold-review-system-decisions.csv> --decisions <ResolveCandidates output> " +
      "--adjudication-run <ResolveCandidates output with adjudication> --candidates <J06 dir>... " +
      "--works <dir>... --output <new dir>"

  def parse(args: Vector[String]): Either[String, EvaluationArgs] = {
    val multi = mutable.LinkedHashMap.empty[String, Vector[String]]
    def loop(rest: List[String]): Either[String, Unit] = rest match {
      case Nil => Right(())
      case flag :: value :: tail if flag.startsWith("--") =>
        multi.update(flag, multi.getOrElse(flag, Vector.empty) :+ value); loop(tail)
      case other :: _ => Left(s"unexpected argument '$other'\n$Usage")
    }
    def one(flag: String): Either[String, Path] = multi.get(flag) match {
      case Some(Vector(v)) => Right(Paths.get(v))
      case Some(_)         => Left(s"$flag given more than once")
      case None            => Left(s"$flag is required\n$Usage")
    }
    def many(flag: String): Either[String, Vector[Path]] =
      multi
        .get(flag)
        .filter(_.nonEmpty)
        .map(_.map(Paths.get(_)))
        .toRight(s"$flag is required\n$Usage")
    val known = Set(
      "--labels",
      "--system-decisions",
      "--decisions",
      "--adjudication-run",
      "--candidates",
      "--works",
      "--output"
    )
    for {
      _ <- loop(args.toList)
      _ <- multi.keys.find(k => !known.contains(k)).map(k => s"unknown flag $k\n$Usage").toLeft(())
      labels <- one("--labels")
      system <- one("--system-decisions")
      decisions <- one("--decisions")
      adjudication <- one("--adjudication-run")
      candidates <- many("--candidates")
      works <- many("--works")
      out <- one("--output")
    } yield EvaluationArgs(labels, system, decisions, adjudication, candidates, works, out)
  }
}

/** The run output read by the evaluation (only what the metrics and the trace need). */
final case class RunInputs(
    runId: String,
    population: Map[Stratum, Long],
    outcomes: Map[MatchOutcome, Long],
    goldDecisions: Map[String, MatchDecision],
    sweep: RunSweep,
    summary: ujson.Value
)

/**
 * Gold-set evaluation of researcher identity resolution (`er-evaluation-v1`).
 *
 * This is the only code that reads gold labels (stage L08, human-owned). It reads the labeling file
 * and the system-decision file of the review queue, joins them by pair ID, traces each pair to the
 * real run output, the J06 candidate, and both source records (failing on any break), and writes,
 * into a new directory:
 *
 *   - `er-v1-evaluation.md`: the report;
 *   - `er-v1-evaluation-metrics.json`: the same numbers, machine-readable;
 *   - `gold-pairs-evaluated.csv`: one row per gold pair (label, outcome, path, stratum, weight).
 *
 * Nothing is written back to any input, the policy is only loaded (never changed), and no AWS or
 * model call is made. The output is a function of the inputs and the evaluation config.
 */
object EvaluateGoldSet {
  val ReportFile = "er-v1-evaluation.md"
  val MetricsFile = "er-v1-evaluation-metrics.json"
  val PairsFile = "gold-pairs-evaluated.csv"

  def main(args: Array[String]): Unit =
    run(args.toVector, sys.env) match {
      case Right(summary) => println(ujson.write(summary, indent = 2))
      case Left(errors) =>
        errors.foreach(e => System.err.println(s"error: $e"))
        sys.exit(2)
    }

  private def readText(p: Path): Either[Vector[String], (String, String)] =
    Try(Files.readAllBytes(p)).toEither.left.map(e => Vector(s"$p: ${e.getMessage}")).map { b =>
      (new String(b, StandardCharsets.UTF_8), "sha256:" + Sha256.hex(b))
    }

  private def readJson(p: Path): Either[Vector[String], ujson.Value] =
    readText(p).flatMap { case (t, _) =>
      Try(ujson.read(t)).toEither.left.map(e => Vector(s"$p: ${e.getMessage}"))
    }

  private def decisionsOf(
      root: Path,
      keep: MatchDecision => Unit
  ): Vector[String] = {
    val files = ResolveCandidates.partFiles(root)
    if (files.isEmpty) Vector(s"no decision files under $root")
    else {
      val errors = Vector.newBuilder[String]
      files.foreach { p =>
        ResolveCandidates.eachLine(p) { (line, n) =>
          Wire.decode[MatchDecision](line) match {
            case Right(d) => keep(d)
            case Left(e)  => errors += s"$p:$n: ${e.map(_.message).mkString("; ")}"
          }
        }
      }
      errors.result().take(20)
    }
  }

  private def num(v: ujson.Value, path: String*): Option[Long] =
    Try(path.foldLeft(v)((x, k) => x(k)).num.toLong).toOption

  /**
   * Streams the run's researcher decisions: stratum populations (as the sampler counted them),
   * outcome counts, the sweep input, and the decisions of the gold candidate keys. The populations
   * are cross-checked against the run summary.
   */
  def readRun(
      dir: Path,
      goldKeys: Set[String],
      settings: scholarchain.core.config.EntityResolutionSettings
  ): Either[Vector[String], RunInputs] = {
    val population = mutable.Map.empty[Stratum, Long]
    val outcomes = mutable.Map.empty[MatchOutcome, Long]
    val gold = mutable.LinkedHashMap.empty[String, MatchDecision]
    val runIds = mutable.LinkedHashSet.empty[String]
    val sweep = new RunSweep
    val mismatches = Vector.newBuilder[String]
    var mismatchCount = 0
    val at = ThresholdPoint(settings.acceptThreshold, settings.rejectThreshold)
    val root = dir.resolve("decisions").resolve(s"kind=${MatchCandidateKind.Mention.wire}")
    val errors = decisionsOf(
      root,
      { d =>
        val s = Stratum.of(d)
        population.update(s, population.getOrElse(s, 0L) + 1L)
        outcomes.update(d.decision, outcomes.getOrElse(d.decision, 0L) + 1L)
        runIds += d.runId
        val x = Scored.of(d)
        sweep.add(x)
        if (Sweep.outcome(x, settings, at) != d.decision) {
          mismatchCount += 1
          if (mismatchCount <= 20)
            mismatches += s"${d.decisionId}: sweep does not reproduce the outcome"
        }
        val key = d.provenance.sourceRecordId
        if (goldKeys.contains(key)) gold.update(key, d)
      }
    )
    for {
      _ <- if (errors.nonEmpty) Left(errors) else Right(())
      _ <- if (mismatchCount == 0) Right(()) else Left(mismatches.result())
      _ <- if (runIds.size == 1) Right(()) else Left(Vector(s"$root: ${runIds.size} run IDs"))
      summary <- readJson(dir.resolve("_reports").resolve("summary.json"))
      _ <- checkPopulation(population.toMap, outcomes.toMap, summary)
    } yield RunInputs(runIds.head, population.toMap, outcomes.toMap, gold.toMap, sweep, summary)
  }

  /** The strata populations must agree with the counts that the run summary recorded. */
  def checkPopulation(
      pop: Map[Stratum, Long],
      outcomes: Map[MatchOutcome, Long],
      summary: ujson.Value
  ): Either[Vector[String], Unit] = {
    val m = Seq("byKind", "mention")
    def p(path: String*): Option[Long] = num(summary, (m ++ path): _*)
    def g(s: Stratum): Long = pop.getOrElse(s, 0L)
    val probUnresolved = p("byPath", "probabilistic", "UNRESOLVED")
    val blocked = p("reasonCodes", "SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT").orElse(Some(0L))
    val band = p("llmBandEligible")
    val expected: Vector[(String, Option[Long], Long)] = Vector(
      ("total", p("total"), pop.values.sum),
      ("exact-id/accepted", p("byPath", "exact-id", "ACCEPTED"), g(Stratum.ExactIdAccepted)),
      (
        "exact-id/conflict-supported-by-other-evidence",
        p("reasonCodes", "CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE").orElse(Some(0L)),
        g(Stratum.ConflictSupported)
      ),
      (
        "exact-id conflicts",
        p("byPath", "exact-id", "CONFLICT"),
        g(Stratum.ConflictSupported) + g(Stratum.ConflictOther)
      ),
      (
        "deterministic-bibliographic/accepted",
        p("byPath", "deterministic-bibliographic", "ACCEPTED"),
        g(Stratum.DeterministicAccepted)
      ),
      (
        "probabilistic/accepted",
        p("byPath", "probabilistic", "ACCEPTED"),
        g(Stratum.ProbabilisticAccepted)
      ),
      ("probabilistic/unresolved-source-id-blocked", blocked, g(Stratum.UnresolvedSourceIdBlocked)),
      ("probabilistic/unresolved-llm-band", band, g(Stratum.UnresolvedLlmBand)),
      (
        "probabilistic/unresolved-outside-llm-band",
        for { u <- probUnresolved; b <- blocked; l <- band } yield u - b - l,
        g(Stratum.UnresolvedOutsideBand)
      ),
      (
        "probabilistic/rejected",
        p("byPath", "probabilistic", "REJECTED"),
        g(Stratum.ProbabilisticRejected)
      ),
      ("other", Some(0L), g(Stratum.Other))
    ) ++ MatchOutcome.values.map(o =>
      (s"outcome ${o.wire}", p("byOutcome", o.wire), outcomes.getOrElse(o, 0L))
    )
    val errors = expected.collect {
      case (name, None, _) => s"run summary: $name missing"
      case (name, Some(e), got) if e != got =>
        s"stratum population $name: run summary says $e, decisions give $got"
    }
    if (errors.nonEmpty) Left(errors) else Right(())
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
    errors.result().take(20)
  }

  /** Masks what legitimately differs between two runs over the same candidates. */
  private def masked(d: MatchDecision): MatchDecision =
    d.copy(decisionId = "", runId = "", provenance = d.provenance.copy(runId = ""))

  def run(rawArgs: Vector[String], env: Map[String, String]): Either[Vector[String], ujson.Obj] =
    for {
      args <- EvaluationArgs.parse(rawArgs).left.map(Vector(_))
      _ <-
        if (Files.exists(args.output))
          Left(Vector(s"output ${args.output} exists; refusing to overwrite"))
        else Right(())
      config <- EvaluationConfig.load()
      policy <- ErPolicy.load(env)
      labelsIn <- readText(args.labels)
      systemIn <- readText(args.systemDecisions)
      labels <- GoldSet.parseLabels(labelsIn._1)
      system <- GoldSet.parseSystem(systemIn._1)
      pairs <- GoldSet.join(labels, system)
      _ <-
        if (pairs.forall(_.system.policyVersion == policy.policyVersion)) Right(())
        else
          Left(Vector(s"gold pairs were decided under another policy than ${policy.policyVersion}"))
      keys = pairs.map(_.system.candidateKey).toSet
      runIn <- readRun(args.decisions, keys, policy.settings)
      _ <- checkThresholds(runIn.summary, policy)
      _ <-
        if (pairs.forall(_.system.runId == runIn.runId)) Right(())
        else Left(Vector(s"system decisions are not from run ${runIn.runId}"))
      candidates <- {
        val out = mutable.LinkedHashMap.empty[String, MatchCandidate]
        var read = 0L
        val errors = stream[MatchCandidate](
          args.candidates,
          l => Wire.decode[MatchCandidate](l).left.map(_.map(_.message).mkString("; "))
        ) { c =>
          read += 1
          if (keys.contains(c.candidateKey) && !out.contains(c.candidateKey))
            out.update(c.candidateKey, c)
        }
        val expected = num(runIn.summary, "inputs", "candidatesRead")
        if (errors.nonEmpty) Left(errors)
        else if (!expected.contains(read))
          Left(Vector(s"J06 input has $read candidates, the run read ${expected.getOrElse("?")}"))
        else Right(out.toMap)
      }
      works <- {
        val ids = candidates.values.flatMap(c => Vector(c.workA, c.workB)).toSet
        val out = mutable.LinkedHashMap.empty[String, WorkRecord]
        var read = 0L
        val errors = stream[WorkRecord](
          args.works,
          l => Wire.decode[WorkRecord](l).left.map(_.map(_.message).mkString("; "))
        ) { w =>
          read += 1
          if (ids.contains(w.workId) && !out.contains(w.workId)) out.update(w.workId, w)
        }
        val expected = num(runIn.summary, "inputs", "worksRead")
        if (errors.nonEmpty) Left(errors)
        else if (!expected.contains(read))
          Left(Vector(s"work input has $read works, the run read ${expected.getOrElse("?")}"))
        else Right(out.toMap)
      }
      adjudicated <- {
        val out = mutable.LinkedHashMap.empty[String, MatchDecision]
        val root = args.adjudicationRun.resolve("adjudicated-decisions")
        val errors = decisionsOf(root, d => out.update(d.provenance.sourceRecordId, d))
        if (errors.nonEmpty) Left(errors) else Right(out.toMap)
      }
      adjudicationBase <- {
        val out = mutable.LinkedHashMap.empty[String, MatchDecision]
        val root = args.adjudicationRun.resolve("decisions").resolve("kind=mention")
        val errors = decisionsOf(
          root,
          d =>
            if (keys.contains(d.provenance.sourceRecordId))
              out.update(d.provenance.sourceRecordId, d)
        )
        if (errors.nonEmpty) Left(errors) else Right(out.toMap)
      }
      _ <- {
        val differ = keys.toVector.sorted.filter { k =>
          !(adjudicationBase.get(k).map(masked) == runIn.goldDecisions.get(k).map(masked))
        }
        if (differ.isEmpty) Right(())
        else
          Left(
            differ
              .take(20)
              .map(k => s"$k: base decision of the adjudication run differs from the run")
          )
      }
      adjSummary <- readJson(args.adjudicationRun.resolve("_reports").resolve("summary.json"))
      traced <- Trace.verify(pairs, runIn.goldDecisions, candidates, works, adjudicated)
      _ <- {
        val bad = Sweep.reproduces(pairs.map(p => p.pairId -> Scored.of(p.system)), policy.settings)
        if (bad.isEmpty) Right(()) else Left(bad)
      }
      ws <- Weighting.weights(pairs, runIn.population)
      result = Evaluation.compute(traced, ws, policy.settings, config, runIn.sweep)
      inputs = EvaluationInputs(
        labelsFile = args.labels.getFileName.toString,
        labelsSha256 = labelsIn._2,
        systemFile = args.systemDecisions.getFileName.toString,
        systemSha256 = systemIn._2,
        decisionsRunId = runIn.runId,
        adjudicationRunId = Try(adjSummary("runId").str).getOrElse(""),
        candidatesRead = num(runIn.summary, "inputs", "candidatesRead").getOrElse(0L),
        worksRead = num(runIn.summary, "inputs", "worksRead").getOrElse(0L),
        sampleSeed = pairs.head.system.sampleSeed,
        samplerVersion = pairs.head.system.samplerVersion
      )
      report = EvaluationReport(config, policy, inputs, result, runIn.summary, adjSummary)
      written <- write(args.output, report, result, ws)
    } yield written

  /** The loaded policy must be the policy the run recorded (same version and thresholds). */
  def checkThresholds(summary: ujson.Value, policy: ErPolicy): Either[Vector[String], Unit] = {
    val s = policy.settings
    def d(k: String): Option[Double] = Try(summary("thresholds")(k).num).toOption
    val checks = Vector(
      ("policyVersion", Try(summary("policyVersion").str).toOption.contains(s.policyVersion)),
      ("accept", d("accept").contains(s.acceptThreshold)),
      ("reject", d("reject").contains(s.rejectThreshold)),
      ("llmBandMin", d("llmBandMin").contains(s.llmBandMin)),
      ("llmBandMax", d("llmBandMax").contains(s.llmBandMax))
    )
    val bad = checks.collect { case (k, false) => s"run summary $k differs from the loaded policy" }
    if (bad.isEmpty) Right(()) else Left(bad)
  }

  /** Recorded features copied into the per-pair file (column, feature key). */
  val FeatureColumns: Vector[(String, String)] = Vector(
    "name_similarity" -> "er.nameSimilarity",
    "initials_compatibility" -> "er.initialsCompatibility",
    "coauthor_overlap" -> "er.coauthorOverlap",
    "shared_coauthors" -> "j06.coauthorOverlap",
    "title_similarity" -> "er.titleSimilarity",
    "venue_compatibility" -> "er.venueCompatibility",
    "year_gap" -> "j06.yearGap",
    "external_id_agreement" -> "er.externalIdAgreement"
  )

  private def write(
      out: Path,
      report: EvaluationReport,
      result: EvaluationResult,
      ws: Vector[StratumWeight]
  ): Either[Vector[String], ujson.Obj] = {
    val json = ujson.write(report.json, indent = 2) + "\n"
    val md = report.markdown
    val weight = ws.map(w => w.stratum -> w.weight).toMap
    val header = Vector(
      "pair_id",
      "label",
      "outcome",
      "score",
      "match_path",
      "stratum",
      "stratum_weight",
      "adjudicated_outcome",
      "candidate_key",
      "a_source_record_id",
      "b_source_record_id",
      "a_name",
      "b_name"
    ) ++ FeatureColumns.map(_._1)
    val rows = result.pairs.map { t =>
      val s = t.gold.system
      Vector(
        t.gold.pairId,
        t.gold.label.wire,
        s.outcome.wire,
        s.score.map(_.toString).getOrElse(""),
        s.matchPath,
        s.stratum.id,
        weight.get(s.stratum).flatten.map(_.toString).getOrElse(""),
        t.adjudicated.map(_.decision.wire).getOrElse(""),
        s.candidateKey,
        t.mentionA.sourceRecordId,
        t.mentionB.sourceRecordId,
        t.mentionA.rawName,
        t.mentionB.rawName
      ) ++ FeatureColumns.map(c => t.decision.features.get(c._2).map(_.toString).getOrElse(""))
    }
    val csv = Csv.render(header, rows)
    Try {
      Files.createDirectories(out)
      Vector(ReportFile -> md, MetricsFile -> json, PairsFile -> csv).map { case (name, text) =>
        Files.write(out.resolve(name), text.getBytes(StandardCharsets.UTF_8))
        name -> ujson.Str(Sha256.contentHash(text))
      }
    }.toEither.left.map(e => Vector(s"$out: ${e.getMessage}")).map { files =>
      ujson.Obj(
        "schemaVersion" -> "er-evaluation-summary-v1",
        "evaluationId" -> report.evaluationId,
        "pairs" -> ujson.Num(result.pairs.size.toDouble),
        "files" -> ujson.Obj.from(files)
      )
    }
  }
}

/** Identifying facts of the inputs (file hashes and run IDs), recorded in the report. */
final case class EvaluationInputs(
    labelsFile: String,
    labelsSha256: String,
    systemFile: String,
    systemSha256: String,
    decisionsRunId: String,
    adjudicationRunId: String,
    candidatesRead: Long,
    worksRead: Long,
    sampleSeed: String,
    samplerVersion: String
)
