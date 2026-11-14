package scholarchain.er.evaluation

import java.util.Locale

import scala.util.Try

import scholarchain.core.{MatchOutcome, Sha256}
import scholarchain.er.policy.{ErPolicy, MatchPath}

/**
 * Renders one evaluation as JSON (`er-evaluation-metrics-v1`) and as Markdown. Both are pure
 * functions of the result, so a rerun on the same inputs writes the same bytes.
 */
final case class EvaluationReport(
    config: EvaluationConfig,
    policy: ErPolicy,
    inputs: EvaluationInputs,
    result: EvaluationResult,
    runSummary: ujson.Value,
    adjudicationSummary: ujson.Value
) {
  import EvaluationReport._

  private val s = policy.settings
  private val recordedPoint = ThresholdPoint(s.acceptThreshold, s.rejectThreshold)

  /** A content hash of everything the evaluation depends on. */
  val evaluationId: String = Sha256.contentHash(
    Vector(
      s"evaluation-version=${config.evaluationVersion}",
      s"accept-grid=${config.acceptGrid.mkString(",")}",
      s"reject-grid=${config.rejectGrid.mkString(",")}",
      s"labels=${inputs.labelsSha256}",
      s"system-decisions=${inputs.systemSha256}",
      s"decisions-run=${inputs.decisionsRunId}",
      s"adjudication-run=${inputs.adjudicationRunId}",
      policy.render
    ).mkString("\n")
  )

  private def adj(k: String): String =
    Try(adjudicationSummary("adjudication")(k).str).getOrElse("")
  private def adjNum(k: String*): Long =
    Try(k.foldLeft(adjudicationSummary("adjudication"))((v, x) => v(x)).num.toLong).getOrElse(0L)
  private def runNum(k: String*): Long =
    Try(k.foldLeft(runSummary)((v, x) => v(x)).num.toLong).getOrElse(0L)
  private def runDouble(k: String*): Option[Double] =
    Try(k.foldLeft(runSummary)((v, x) => v(x)).num).toOption

  // ---------------------------------------------------------------------------------------------
  // JSON

  def json: ujson.Obj = {
    val llm = result.llm
    ujson.Obj(
      "schemaVersion" -> "er-evaluation-metrics-v1",
      "evaluationVersion" -> config.evaluationVersion,
      "evaluationId" -> evaluationId,
      "scope" -> "researcher identity resolution (mention pairs)",
      "inputs" -> ujson.Obj(
        "labelsFile" -> inputs.labelsFile,
        "labelsSha256" -> inputs.labelsSha256,
        "systemDecisionsFile" -> inputs.systemFile,
        "systemDecisionsSha256" -> inputs.systemSha256,
        "decisionsRunId" -> inputs.decisionsRunId,
        "adjudicationRunId" -> inputs.adjudicationRunId,
        "candidatesRead" -> n(inputs.candidatesRead),
        "worksRead" -> n(inputs.worksRead),
        "sampleSeed" -> inputs.sampleSeed,
        "samplerVersion" -> inputs.samplerVersion,
        "pairsTraced" -> n(result.pairs.size.toLong)
      ),
      "policy" -> ujson.Obj(
        "policyVersion" -> s.policyVersion,
        "provenanceVersion" -> policy.provenanceVersion,
        "acceptThreshold" -> s.acceptThreshold,
        "rejectThreshold" -> s.rejectThreshold,
        "llmBandMin" -> s.llmBandMin,
        "llmBandMax" -> s.llmBandMax,
        "maxAdjudicationsPerRun" -> n(s.maxAdjudicationsPerRun.toLong)
      ),
      "adjudication" -> ujson.Obj(
        "llmClient" -> adj("llmClient"),
        "modelVersion" -> adj("modelVersion"),
        "promptVersion" -> adj("promptVersion"),
        "promptTemplateHash" -> adj("promptTemplateHash"),
        "adjudicationVersion" -> adj("adjudicationVersion"),
        "selected" -> n(adjNum("selected")),
        "abstained" -> n(adjNum("byVerdict", "abstain"))
      ),
      "treatment" -> ujson.Obj(
        "positive" -> "gold label same",
        "predictedMerge" -> "ACCEPTED only",
        "rejected" -> "not merged",
        "conflict" -> "not merged (human scope decision 7)",
        "unresolved" -> "not a merge decision; own confusion-matrix column",
        "coverage" -> "share of labeled (same or different) pairs with ACCEPTED, REJECTED or CONFLICT",
        "unsure" -> "counted and excluded from every metric",
        "headline" -> Treatment.UnresolvedAsNotMerged.id,
        "treatments" -> ujson.Arr.from(
          Treatment.values.map(t => ujson.Obj("id" -> t.id, "description" -> t.description))
        )
      ),
      "labels" -> ujson.Obj(
        "total" -> n(result.pairs.size.toLong),
        "same" -> n(result.labelCounts(GoldLabel.Same).toLong),
        "different" -> n(result.labelCounts(GoldLabel.Different).toLong),
        "unsure" -> n(result.labelCounts(GoldLabel.Unsure).toLong),
        "unsureByOutcome" -> ujson.Obj.from(
          Confusion.Columns.map(o => o.wire -> n(result.unsureByOutcome.getOrElse(o, 0).toLong))
        )
      ),
      "overall" -> groupJson(result.overall),
      "byPath" -> ujson.Obj.from(
        result.byPath
          .map(g => g.id -> groupJson(g)) :+ (MatchPath.LlmAdjudicated.token -> ujson.Obj(
          "status" -> "not yet measured",
          "reason" -> s"all-abstain fake client ${adj("modelVersion")}: every adjudicated pair stays UNRESOLVED",
          "goldPairsInLlmBand" -> n(llm.goldInBand.toLong),
          "goldPairsInLlmBandByLabel" -> ujson.Obj.from(
            GoldLabel.values.map(l => l.wire -> n(llm.goldInBandByLabel.getOrElse(l, 0).toLong))
          ),
          "goldPairsInLlmBandAdjudicatedInRun" -> n(llm.goldInBandAdjudicated.toLong),
          "adjudicatedOutcomes" -> ujson.Obj.from(
            llm.adjudicatedOutcomes.toVector.sortBy(_._1.wire).map { case (o, c) =>
              o.wire -> n(c.toLong)
            }
          )
        ))
      ),
      "strata" -> ujson.Arr.from(result.strata.map { r =>
        val w = r.weight
        ujson.Obj(
          "stratum" -> w.stratum.id,
          "population" -> n(w.population),
          "sampled" -> n(w.sampled.toLong),
          "labeled" -> n(w.labeled.toLong),
          "unsure" -> n(w.unsure.toLong),
          "weight" -> optNum(w.weight),
          "sameShare" -> optNum(r.sameShare),
          "sameShareWilson95" -> r.sameShareInterval.fold[ujson.Value](ujson.Null) {
            case (lo, hi) =>
              ujson.Arr(lo, hi)
          },
          "confusion" -> confusionJson(r.confusion)
        )
      }),
      "weightedPopulationRepresented" -> optNum(result.representedShare),
      "errors" -> ujson.Obj(
        "counts" -> ujson.Obj.from(
          ErrorKind.values.map(k => k.id -> n(result.errors.count(_.kind == k).toLong))
        ),
        "byCategory" -> ujson.Obj.from(categories.map { case (c, k) => c -> n(k.toLong) }),
        "items" -> ujson.Arr.from(result.errors.map(errorJson))
      ),
      "sensitivity" -> ujson.Obj(
        "acceptGrid" -> ujson.Arr.from(config.acceptGrid.map(ujson.Num(_))),
        "rejectGrid" -> ujson.Arr.from(config.rejectGrid.map(ujson.Num(_))),
        "recorded" -> ujson.Obj("accept" -> s.acceptThreshold, "reject" -> s.rejectThreshold),
        "goldPairsThatMove" -> n(result.goldMoving.toLong),
        "goldPairsFixedByRules" -> n((result.pairs.size - result.goldMoving).toLong),
        "runDecisionsThatMove" -> n(result.runMoving),
        "runDecisionsFixedByRules" -> n(result.runTotal - result.runMoving),
        "points" -> ujson.Arr.from(result.sweep.map { r =>
          ujson.Obj(
            "accept" -> r.point.accept,
            "reject" -> r.point.reject,
            "gold" -> metricJson(r.gold),
            "goldWeighted" -> metricJson(r.goldWeighted),
            "run" -> ujson.Obj(
              "byOutcome" -> ujson.Obj.from(
                MatchOutcome.values.map(o => o.wire -> n(r.run.getOrElse(o, 0L)))
              ),
              "unresolvedRate" -> optNum(r.runUnresolvedRate)
            )
          )
        })
      ),
      "fullRun" -> ujson.Obj(
        "mentionDecisions" -> n(runNum("byKind", "mention", "total")),
        "unresolvedRate" -> optNum(runDouble("byKind", "mention", "unresolvedRate")),
        "byOutcome" -> ujson.Obj.from(
          MatchOutcome.values.map(o =>
            o.wire -> n(runNum("byKind", "mention", "byOutcome", o.wire))
          )
        )
      ),
      "workResolution" -> ujson.Obj(
        "evaluatedAsModel" -> false,
        "description" -> WorkResolutionText,
        "candidates" -> n(runNum("byKind", "work", "total")),
        "byOutcome" -> ujson.Obj.from(
          MatchOutcome.values.map(o => o.wire -> n(runNum("byKind", "work", "byOutcome", o.wire)))
        ),
        "reasonCodes" -> Try(runSummary("byKind")("work")("reasonCodes")).getOrElse(ujson.Obj())
      )
    )
  }

  private def categories: Vector[(String, Int)] =
    result.errors.groupBy(_.note.category).map { case (c, v) => c -> v.size }.toVector.sortBy(_._1)

  private def errorJson(e: ErrorItem): ujson.Obj = {
    val t = e.pair
    val d = t.decision
    ujson.Obj(
      "kind" -> e.kind.id,
      "pairId" -> t.gold.pairId,
      "label" -> t.gold.label.wire,
      "outcome" -> d.decision.wire,
      "score" -> optNum(d.features.get("er.score")),
      "matchPath" -> t.gold.system.matchPath,
      "stratum" -> t.gold.system.stratum.id,
      "a" -> sideJson(t.mentionA, t.workA),
      "b" -> sideJson(t.mentionB, t.workB),
      "candidateKey" -> t.candidate.candidateKey,
      "decisionId" -> d.decisionId,
      "rulesFired" -> ujson.Arr.from(d.rulesFired.map(ujson.Str(_))),
      "reasonCodes" -> ujson.Arr.from(d.reasonCodes.map(ujson.Str(_))),
      "category" -> e.note.category,
      "note" -> e.note.note
    )
  }

  private def sideJson(
      m: scholarchain.core.AuthorMention,
      w: scholarchain.core.WorkRecord
  ): ujson.Obj =
    ujson.Obj(
      "source" -> m.source.wire,
      "mentionId" -> m.mentionId,
      "workId" -> w.workId,
      "sourceRecordId" -> m.sourceRecordId,
      "name" -> m.rawName,
      "year" -> w.year.fold[ujson.Value](ujson.Null)(y => ujson.Num(y.toDouble))
    )

  // ---------------------------------------------------------------------------------------------
  // Markdown

  def markdown: String = {
    val b = new StringBuilder
    def line(t: String = ""): Unit = { b.append(t); b.append('\n') }
    val o = result.overall
    val head = o.unweighted.unresolvedAsNotMerged
    val headW = o.weighted.unresolvedAsNotMerged
    val llm = result.llm

    line("# Entity-resolution evaluation er-v1 (gold set, all-abstain fake adjudicator)")
    line()
    line(
      "Owner: entity-resolution-engineer. Generated by `scholarchain.er.evaluation.EvaluateGoldSet` " +
        s"(`${config.evaluationVersion}`); every number below comes from that run and the files it names."
    )
    line(s"Evaluation ID: `$evaluationId`.")
    line()
    line(
      "Scope: researcher identity resolution (mention pairs), the evaluated model (scope decision 1)."
    )
    line("Work resolution is described in its own section and is not evaluated as a model.")
    line()

    line("## Summary")
    line()
    line(
      s"- Gold set: ${result.pairs.size} human-labeled pairs: ${result.labelCounts(GoldLabel.Same)} same, " +
        s"${result.labelCounts(GoldLabel.Different)} different, ${result.labelCounts(GoldLabel.Unsure)} unsure " +
        s"(unsure excluded from every metric). All ${result.pairs.size} traced to their J06 candidate and both source records."
    )
    line(
      s"- Headline (unweighted, UNRESOLVED counted as not merged): precision ${pct(head.precision)}, " +
        s"recall ${pct(head.recall)}, F1 ${pct(head.f1)}; coverage ${pct(o.unweighted.coverage)}, " +
        s"unresolved rate ${pct(o.unweighted.unresolvedRate)}."
    )
    line(
      s"- Decided pairs only (unweighted): precision ${pct(o.unweighted.decidedOnly.precision)}, " +
        s"recall ${pct(o.unweighted.decidedOnly.recall)}, F1 ${pct(o.unweighted.decidedOnly.f1)}."
    )
    line(
      s"- Stratum-weighted estimate for the whole researcher candidate set (UNRESOLVED as not merged): " +
        s"precision ${pct(headW.precision)}, recall ${pct(headW.recall)}, F1 ${pct(headW.f1)}; coverage " +
        s"${pct(o.weighted.coverage)}, unresolved rate ${pct(o.weighted.unresolvedRate)}. Decided only: precision " +
        s"${pct(o.weighted.decidedOnly.precision)}, recall ${pct(o.weighted.decidedOnly.recall)}."
    )
    line(
      s"- Full real run (${fmtLong(runNum("byKind", "mention", "total"))} researcher decisions): unresolved rate " +
        s"${pct(runDouble("byKind", "mention", "unresolvedRate"))}."
    )
    line(
      s"- Errors: ${result.errors.count(_.kind == ErrorKind.FalsePositive)} false positives, " +
        s"${result.errors.count(_.kind == ErrorKind.FalseNegativeDecided)} decided false negatives (REJECTED or CONFLICT), " +
        s"${result.errors.count(_.kind == ErrorKind.FalseNegativeUnresolved)} gold-same pairs left UNRESOLVED."
    )
    line(
      s"- LLM-adjudicated path: not yet measured (${adj("modelVersion")}). ${llm.goldInBand} gold pairs lie in the " +
        s"LLM band (${llm.goldInBandByLabel.getOrElse(GoldLabel.Same, 0)} same, " +
        s"${llm.goldInBandByLabel.getOrElse(GoldLabel.Different, 0)} different, " +
        s"${llm.goldInBandByLabel.getOrElse(GoldLabel.Unsure, 0)} unsure)."
    )
    line()
    line("Representative errors (one per cause category; full lists below):")
    line()
    result.errors.groupBy(_.note.category).toVector.sortBy(_._1).foreach { case (c, items) =>
      val e = items.head
      line(
        s"- `$c` (${items.size}): ${e.pair.gold.pairId}, ${md(e.pair.mentionA.rawName)} / " +
          s"${md(e.pair.mentionB.rawName)}, ${e.pair.decision.decision.wire}. ${md(e.note.note)}"
      )
    }
    line()

    line("## Inputs and versions")
    line()
    line("| Item | Value |")
    line("|---|---|")
    line(s"| Labels | `${inputs.labelsFile}`, `${inputs.labelsSha256}` |")
    line(s"| System decisions | `${inputs.systemFile}`, `${inputs.systemSha256}` |")
    line(s"| Sample | seed ${inputs.sampleSeed}, sampler `${inputs.samplerVersion}` |")
    line(s"| Decisions run (base decisions) | `${inputs.decisionsRunId}` |")
    line(s"| Adjudication run (all-abstain fake) | `${inputs.adjudicationRunId}` |")
    line(s"| J06 candidates read (equal to the run's count) | ${fmtLong(inputs.candidatesRead)} |")
    line(s"| Works read (equal to the run's count) | ${fmtLong(inputs.worksRead)} |")
    line(s"| Policy | `${s.policyVersion}`; provenance `${policy.provenanceVersion}` |")
    line(
      s"| Thresholds | accept ${s.acceptThreshold}, reject ${s.rejectThreshold}, LLM band " +
        s"[${s.llmBandMin}, ${s.llmBandMax}], max adjudications per run ${s.maxAdjudicationsPerRun} |"
    )
    line(
      s"| Adjudication | `${adj("adjudicationVersion")}`, client `${adj("llmClient")}`, model `${adj("modelVersion")}`, " +
        s"prompt `${adj("promptVersion")}` (`${adj("promptTemplateHash")}`); ${adjNum("selected")} pairs sent, " +
        s"${adjNum("byVerdict", "abstain")} abstained |"
    )
    line(
      "| Base decisions | carry no model or prompt version (only adjudicated decisions do); " +
        "the base decisions of the gold pairs in the adjudication run equal the decisions run apart from run and decision IDs |"
    )
    line()

    treatmentSection(result.labelCounts(GoldLabel.Unsure)).foreach(line(_))

    line("## Overall metrics")
    line()
    metricTable(b, Vector("unweighted" -> o.unweighted, "stratum-weighted" -> o.weighted))
    line()
    line("Confusion matrix, unweighted (pairs):")
    line()
    confusionTable(b, o.unweighted.confusion, withUnsure = true, unsure = result.unsureByOutcome)
    line()
    line("Confusion matrix, stratum-weighted (estimated researcher candidates of the run):")
    line()
    confusionTable(b, o.weighted.confusion, withUnsure = false, unsure = Map.empty)
    line()

    line("## Weighting by stratum")
    line()
    line(
      "The sample is stratified (sampler `" + inputs.samplerVersion + "`), with fixed quotas, so the unweighted " +
        "metrics describe the sample, which over-represents small strata (exact ID, conflicts, deterministic). " +
        "The weighted metrics give each labeled pair the weight N_h / m_h (stratum population over its labeled pairs), " +
        "the inverse sampling fraction among labeled pairs; they estimate the metrics over the whole researcher " +
        "candidate set of the run. Populations are counted from the run's decisions with the sampler's stratum " +
        "function and checked against the run summary."
    )
    line()
    line(
      "Limits: 10 to 40 pairs per stratum; each pair in a large stratum stands for thousands of candidates " +
        "(see the weight column), so one label there moves the weighted figures by several points. The Wilson " +
        "intervals of the per-stratum `same` share show the width. Unsure pairs are assumed to resemble the labeled " +
        s"pairs of their stratum. Share of the population in strata with labeled pairs: ${pct(result.representedShare)}."
    )
    line()
    line(
      "| Stratum | Population N | Sampled n | Labeled m | Unsure | Weight N/m | same | different | same share (Wilson 95%) |"
    )
    line("|---|---:|---:|---:|---:|---:|---:|---:|---|")
    result.strata.foreach { r =>
      val w = r.weight
      val interval =
        r.sameShareInterval.map { case (lo, hi) => s" (${dec(lo)} to ${dec(hi)})" }.getOrElse("")
      line(
        s"| `${w.stratum.id}` | ${fmtLong(w.population)} | ${w.sampled} | ${w.labeled} | ${w.unsure} | " +
          s"${w.weight.map(x => dec1(x)).getOrElse("n/a")} | ${r.confusion.row(GoldLabel.Same).toInt} | " +
          s"${r.confusion.row(GoldLabel.Different).toInt} | ${r.sameShare.map(dec).getOrElse("n/a")}$interval |"
      )
    }
    line()

    line("## Metrics by match path")
    line()
    line(
      "The path is recovered from the rules fired of each decision. Precision is over the ACCEPTED pairs of the " +
        "path; recall is over the gold-same pairs of the path."
    )
    line()
    line(
      "| Path | Pairs | TP | FP | FN (decided) | TN (decided) | same UNRESOLVED | different UNRESOLVED | Precision | Recall, headline | Recall, decided | F1, headline | Coverage |"
    )
    line("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
    def pathRow(g: GroupMetrics, label: String, weighted: Boolean): Unit = {
      val m = if (weighted) g.weighted else g.unweighted
      val c = m.confusion
      val d = m.decidedOnly
      val f: Double => String = if (weighted) dec1 else x => x.toInt.toString
      line(
        s"| $label | ${g.pairs} | ${f(d.tp)} | ${f(d.fp)} | ${f(d.fn)} | ${f(d.tn)} | " +
          s"${f(c(GoldLabel.Same, MatchOutcome.Unresolved))} | ${f(c(GoldLabel.Different, MatchOutcome.Unresolved))} | " +
          s"${pct(d.precision)} | ${pct(m.unresolvedAsNotMerged.recall)} | ${pct(d.recall)} | " +
          s"${pct(m.unresolvedAsNotMerged.f1)} | ${pct(m.coverage)} |"
      )
    }
    result.byPath.foreach(g => pathRow(g, s"`${g.id}`", weighted = false))
    result.byPath.foreach(g => pathRow(g, s"`${g.id}` (weighted)", weighted = true))
    line(
      s"| `${MatchPath.LlmAdjudicated.token}` | ${llm.goldInBand} in band | not yet measured | | | | | | | | | | |"
    )
    line()
    line(
      s"LLM-adjudicated path: **not yet measured**. The adjudication run used the all-abstain fake client " +
        s"(`${adj("llmClient")}`, model `${adj("modelVersion")}`), so every adjudicated pair stayed UNRESOLVED " +
        s"(${adjNum("byVerdict", "abstain")} of ${adjNum("selected")} abstained). For the later real-model run: " +
        s"${llm.goldInBand} gold pairs lie in the LLM band (stratum `probabilistic/unresolved-llm-band`): " +
        s"${llm.goldInBandByLabel.getOrElse(GoldLabel.Same, 0)} same, ${llm.goldInBandByLabel.getOrElse(GoldLabel.Different, 0)} " +
        s"different, ${llm.goldInBandByLabel.getOrElse(GoldLabel.Unsure, 0)} unsure. ${llm.goldInBandAdjudicated} of " +
        s"them were among the ${adjNum("selected")} pairs the capped run sent to the fake " +
        s"(adjudicated outcomes: ${outcomesText(llm.adjudicatedOutcomes)}); the run selects band pairs by rank, not by gold " +
        s"membership. Measuring the path takes ${llm.goldInBand} model calls for the gold band pairs " +
        s"(${llm.goldInBand - llm.goldInBandByLabel.getOrElse(GoldLabel.Unsure, 0)} of them labeled same or different), " +
        s"within the cap of ${s.maxAdjudicationsPerRun}."
    )
    line()

    line("## Error analysis")
    line()
    ErrorKind.values.foreach { k =>
      val items = result.errors.filter(_.kind == k)
      line(s"### ${k.title}: ${items.size}")
      line()
      if (items.size < 10)
        line(s"Fewer than ten exist; all ${items.size} are listed.\n")
      else line(s"All ${items.size} are listed.\n")
      items.foreach { e =>
        val t = e.pair
        val d = t.decision
        line(
          s"- **${t.gold.pairId}**: ${d.decision.wire}, score ${d.features.get("er.score").map(dec3).getOrElse("n/a")}, " +
            s"path `${t.gold.system.matchPath}`, stratum `${t.gold.system.stratum.id}`, category `${e.note.category}`."
        )
        line(
          s"  - a: ${md(t.mentionA.rawName)} (${t.mentionA.source.wire}), mention `${t.mentionA.mentionId}`, " +
            s"work `${t.workA.workId}`, source record `${code(t.mentionA.sourceRecordId)}`"
        )
        line(
          s"  - b: ${md(t.mentionB.rawName)} (${t.mentionB.source.wire}), mention `${t.mentionB.mentionId}`, " +
            s"work `${t.workB.workId}`, source record `${code(t.mentionB.sourceRecordId)}`"
        )
        line(s"  - rules fired: `${d.rulesFired.mkString("; ")}`")
        line(s"  - reason codes: `${d.reasonCodes.mkString("; ")}`")
        line(s"  - note: ${md(e.note.note)}")
      }
      line()
    }

    line("## Threshold sensitivity")
    line()
    line(
      "Outcomes are recomputed from the recorded scores with the policy's own threshold classifier and the recorded " +
        "source-ID guard; the policy is not changed. Only probabilistic decisions move. Pairs decided by exact-ID, " +
        "deterministic-bibliographic, or conflict rules keep their outcome at every grid point: " +
        s"${result.pairs.size - result.goldMoving} of ${result.pairs.size} gold pairs and " +
        s"${fmtLong(result.runTotal - result.runMoving)} of ${fmtLong(result.runTotal)} run decisions. A pair blocked by " +
        "`SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT` stays UNRESOLVED above any accept threshold. At the recorded thresholds " +
        "the recomputation reproduces every recorded outcome (checked on the gold pairs and on the whole run)."
    )
    line()
    line(
      s"Grid: accept ${config.acceptGrid.mkString(", ")}; reject ${config.rejectGrid.mkString(", ")}. The full grid is in the metrics JSON."
    )
    line()
    line(s"Accept threshold varied, reject fixed at ${s.rejectThreshold}:")
    line()
    sweepTable(b, result.sweep.filter(_.point.reject == s.rejectThreshold))
    line()
    line(s"Reject threshold varied, accept fixed at ${s.acceptThreshold}:")
    line()
    sweepTable(b, result.sweep.filter(_.point.accept == s.acceptThreshold))
    line()

    line("## Work resolution (not a model)")
    line()
    line(WorkResolutionText)
    line()
    line(
      s"Work candidates in the run: ${fmtLong(runNum("byKind", "work", "total"))}: " +
        MatchOutcome.values
          .map(o => s"${o.wire} ${fmtLong(runNum("byKind", "work", "byOutcome", o.wire))}")
          .mkString(", ") +
        ". The CONFLICT pairs carry `ID_CONFLICT_DOI`; the UNRESOLVED pairs carry `WORK_NOT_MODELED` and `NO_SCORE`."
    )
    line()

    line("## Feature definitions and known limits")
    line()
    line(
      "Feature definitions, weights, and rules: `modules/entity-resolution/docs/er-v1-policy.md` " +
        s"(`${scholarchain.er.features.ResearcherFeatures.Version}`, " +
        s"`${scholarchain.er.policy.ErPolicy.RulesVersion}`). Known limits that bear on these numbers: `er.orcidProfileListsWork` and " +
        "`er.affiliationCompatibility` are unavailable on every real candidate, citation-neighborhood evidence is " +
        "unavailable, and no live model adjudicated any pair."
    )
    line()
    line(
      "Leakage: only the package `scholarchain.er.evaluation` reads the labels. No weight, threshold, or rule was " +
        "changed with them; the no-label-leakage test fails if matching code (policy, features, rules, scoring, " +
        "decision engine, adjudication, runner, review-queue generator) references the labels or this package."
    )
    b.toString
  }

  private def metricTable(b: StringBuilder, rows: Vector[(String, MetricSet)]): Unit = {
    b.append(
      "| Estimate | Treatment | Precision | Recall | F1 | TP | FP | FN | TN | Coverage | Unresolved rate |\n"
    )
    b.append("|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n")
    rows.foreach { case (name, m) =>
      Vector(
        Treatment.UnresolvedAsNotMerged -> m.unresolvedAsNotMerged,
        Treatment.DecidedOnly -> m.decidedOnly
      ).foreach { case (t, r) =>
        val f: Double => String = if (name == "unweighted") x => x.toInt.toString else dec1
        val label = if (t == Treatment.UnresolvedAsNotMerged) s"${t.id} (headline)" else t.id
        b.append(
          s"| $name | $label | ${pct(r.precision)} | ${pct(r.recall)} | ${pct(r.f1)} | ${f(r.tp)} | ${f(r.fp)} | " +
            s"${f(r.fn)} | ${f(r.tn)} | ${pct(m.coverage)} | ${pct(m.unresolvedRate)} |\n"
        )
      }
    }
  }

  private def confusionTable(
      b: StringBuilder,
      c: Confusion,
      withUnsure: Boolean,
      unsure: Map[MatchOutcome, Int]
  ): Unit = {
    val weighted = !withUnsure
    val f: Double => String = if (weighted) dec1 else x => x.toInt.toString
    b.append("| Gold \\ System | " + Confusion.Columns.map(_.wire).mkString(" | ") + " | Total |\n")
    b.append("|---|" + Confusion.Columns.map(_ => "---:").mkString("|") + "|---:|\n")
    GoldLabel.decisive.foreach { l =>
      b.append(
        s"| ${l.wire} | " + Confusion.Columns
          .map(o => f(c(l, o)))
          .mkString(" | ") + s" | ${f(c.row(l))} |\n"
      )
    }
    if (withUnsure)
      b.append(
        "| unsure (excluded) | " + Confusion.Columns
          .map(o => unsure.getOrElse(o, 0).toString)
          .mkString(" | ") +
          s" | ${unsure.values.sum} |\n"
      )
  }

  private def sweepTable(b: StringBuilder, rows: Vector[SweepRow]): Unit = {
    b.append(
      "| Accept | Reject | Precision | Recall, headline | Recall, decided | Coverage | Unresolved rate (gold) | " +
        "Weighted precision | Weighted recall, headline | Weighted unresolved rate | Run unresolved rate | Run ACCEPTED |\n"
    )
    b.append("|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n")
    rows.foreach { r =>
      val mark = if (r.point == recordedPoint) " (recorded)" else ""
      b.append(
        s"| ${r.point.accept}$mark | ${r.point.reject} | ${pct(r.gold.decidedOnly.precision)} | " +
          s"${pct(r.gold.unresolvedAsNotMerged.recall)} | ${pct(r.gold.decidedOnly.recall)} | ${pct(r.gold.coverage)} | " +
          s"${pct(r.gold.unresolvedRate)} | ${pct(r.goldWeighted.decidedOnly.precision)} | " +
          s"${pct(r.goldWeighted.unresolvedAsNotMerged.recall)} | ${pct(r.goldWeighted.unresolvedRate)} | " +
          s"${pct(r.runUnresolvedRate)} | ${fmtLong(r.run.getOrElse(MatchOutcome.Accepted, 0L))} |\n"
      )
    }
  }
}

object EvaluationReport {

  val WorkResolutionText: String =
    "Work resolution is not a separate model (human scope decision 1). It is exact identifier matching from J04: " +
      "two work records with the same DOI or arXiv ID are linked there, before entity resolution. Entity resolution " +
      "only applies the exact-ID work rule to the J06 work candidates (different DOIs give CONFLICT, an agreeing " +
      "identifier gives ACCEPTED, anything else stays UNRESOLVED with `WORK_NOT_MODELED`). It is described here and " +
      "not evaluated as a model; the gold set holds researcher pairs only."

  /**
   * The pairwise limitation of both treatments (review findings R8 and N3). It states only that
   * cluster-level figures are not measured and are not bounded by the pairwise ones: transitive
   * closure can add true or false merges, and the Spark identity stage can dissolve a cluster that
   * holds an ACCEPTED pair.
   */
  val PairwiseLimitationText: String =
    "Both treatments are **pairwise**: each labeled pair is scored by its own decision. They do not measure " +
      "what the graph receives. The Spark identity stage forms clusters by transitive closure over ACCEPTED " +
      "decisions and then dissolves contradicted clusters under its own rules, so two mentions can be merged in " +
      "the graph without an ACCEPTED decision of their own (A-B and B-C ACCEPTED can merge A and C), and an " +
      "ACCEPTED pair can end up not merged. Cluster-level precision and recall are not measured here, and the " +
      "pairwise figures do not bound them in either direction: cluster-level precision can be higher or lower " +
      "than pairwise precision. An UNRESOLVED gold-same pair is not necessarily a split identity in the graph."

  /**
   * The "Treatment of outcomes" section, from its heading to its trailing blank line, one element
   * per line. It depends only on the number of `unsure` pairs, so a committed report can be checked
   * against the generator text.
   */
  def treatmentSection(unsure: Int): Vector[String] = Vector(
    "## Treatment of outcomes",
    "",
    "- Positive = gold `same`. Predicted merge = ACCEPTED only.",
    "- REJECTED is not merged. CONFLICT is not merged (human scope decision 7).",
    "- UNRESOLVED is not a merge decision. It has its own column in every confusion matrix. Coverage is the share " +
      "of labeled (`same` or `different`) pairs that received ACCEPTED, REJECTED or CONFLICT; the unresolved rate is " +
      "1 - coverage.",
    "- Two treatments are reported. **Headline: UNRESOLVED counted as not merged**, over every labeled pair. " +
      "**Decided only** leaves UNRESOLVED pairs out and measures the decisions the system did make. Precision is " +
      "the same in both (an UNRESOLVED decision is never itself a merge); recall and F1 differ.",
    "- " + PairwiseLimitationText,
    s"- `unsure` pairs ($unsure) are counted and excluded from every metric.",
    ""
  )

  def outcomesText(m: Map[MatchOutcome, Int]): String =
    if (m.isEmpty) "none"
    else m.toVector.sortBy(_._1.wire).map { case (k, v) => s"${k.wire} $v" }.mkString(", ")

  def n(x: Long): ujson.Num = ujson.Num(x.toDouble)

  def optNum(x: Option[Double]): ujson.Value = x.fold[ujson.Value](ujson.Null)(ujson.Num(_))

  def ratesJson(r: Rates): ujson.Obj =
    ujson.Obj(
      "tp" -> r.tp,
      "fp" -> r.fp,
      "fn" -> r.fn,
      "tn" -> r.tn,
      "precision" -> optNum(r.precision),
      "recall" -> optNum(r.recall),
      "f1" -> optNum(r.f1)
    )

  def confusionJson(c: Confusion): ujson.Obj =
    ujson.Obj.from(GoldLabel.values.map { l =>
      l.wire -> ujson.Obj.from(Confusion.Columns.map(o => o.wire -> ujson.Num(c(l, o))))
    })

  def metricJson(m: MetricSet): ujson.Obj =
    ujson.Obj(
      "labeled" -> m.confusion.labeled,
      "confusion" -> confusionJson(m.confusion),
      Treatment.UnresolvedAsNotMerged.id -> ratesJson(m.unresolvedAsNotMerged),
      Treatment.DecidedOnly.id -> ratesJson(m.decidedOnly),
      "coverage" -> optNum(m.coverage),
      "unresolvedRate" -> optNum(m.unresolvedRate)
    )

  def groupJson(g: GroupMetrics): ujson.Obj =
    ujson.Obj(
      "pairs" -> n(g.pairs.toLong),
      "unweighted" -> metricJson(g.unweighted),
      "weighted" -> metricJson(g.weighted)
    )

  private def f(pattern: String, x: Double): String =
    String.format(Locale.ROOT, pattern, Double.box(x))

  def pct(x: Option[Double]): String = x.map(v => f("%.1f%%", v * 100.0)).getOrElse("n/a")
  def dec(x: Double): String = f("%.2f", x)
  def dec1(x: Double): String = f("%.1f", x)
  def dec3(x: Double): String = f("%.3f", x)
  def fmtLong(x: Long): String = String.format(Locale.ROOT, "%,d", Long.box(x))

  /** Text for inside a code span (backticks and line breaks would end it). */
  def code(t: String): String = t.replace("`", "'").replace("\r", " ").replace("\n", " ")

  /**
   * Markdown-safe inline text (source text is data: pipes, backticks, and newlines are
   * neutralized).
   */
  def md(t: String): String =
    t.replace("\\", "\\\\")
      .replace("|", "\\|")
      .replace("`", "'")
      .replace("\r", " ")
      .replace("\n", " ")
      .replace("*", "\\*")
      .replace("_", "\\_")
      .replace("<", "&lt;")
      .replace(">", "&gt;")
}
