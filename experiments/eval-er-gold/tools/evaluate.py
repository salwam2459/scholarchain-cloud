#!/usr/bin/env python3
"""evaluate.py - gold-set evaluation of researcher identity resolution (Phase 16, group 1).

Owner: experiment-engineer. Standard library only; no network, no AWS, no model call.

This is an independent re-implementation of the metric part of the Phase 5 evaluator
(modules/entity-resolution/.../evaluation, er-evaluation-v1): the same joins, strata, weights,
confusion matrices, treatments, coverage, unresolved rate and Wilson intervals, computed in the
same order, so that every recomputed field of docs/agent-runs/phase-05/evaluation/
er-v1-evaluation-metrics.json is reproduced exactly (doubles compared bit for bit). It adds Wilson
95% intervals for the rates and a seeded bootstrap for precision, recall and F1.

USAGE
  python3 evaluate.py metrics --labels <gold-review-labels.csv> --system-decisions <csv>
      --decisions-run <ResolveCandidates output dir> --adjudication-run <dir with adjudicated-decisions>
      --policy-label <label> --out-json <new file> --out-pairs <new file>
      [--reference <er-v1-evaluation-metrics.json> --out-reference-check <new file>]
      [--seed <int>] [--bootstrap <resamples>] [--note <text>]...
  python3 evaluate.py compare --a <pairs.tsv> --b <pairs.tsv> --out <new file>

EXIT CODES: 0 success; 1 an input does not join, trace or cross-check; 2 usage error; 3 the
  reference check found a difference (the outputs are still written, with the differences).

NOT REPRODUCED (listed in the output): the evaluation ID and fixed report text, the error notes and
  their cause categories (errors.byCategory, errors.items), the threshold sweep (sensitivity), the
  work-resolution description, and the J06 candidate and work-record trace (pairsTraced). Labels
  are read only here, as data; they never change a decision.
"""
import csv
import gzip
import hashlib
import io
import json
import math
import os
import random
import sys

OUTCOMES = ["ACCEPTED", "REJECTED", "CONFLICT", "UNRESOLVED"]  # Confusion.Columns order
LABELS = ["same", "different", "unsure"]  # GoldLabel.values order
DECISIVE = ["same", "different"]
TREATMENTS = [("unresolved-as-not-merged", ["REJECTED", "CONFLICT", "UNRESOLVED"]), ("decided-only", ["REJECTED", "CONFLICT"])]
STRATA = [
    "exact-id/accepted",
    "exact-id/conflict-supported-by-other-evidence",
    "exact-id/conflict-other",
    "deterministic-bibliographic/accepted",
    "probabilistic/accepted",
    "probabilistic/unresolved-source-id-blocked",
    "probabilistic/unresolved-llm-band",
    "probabilistic/unresolved-outside-llm-band",
    "probabilistic/rejected",
    "other",
]
MEASURED_PATHS = ["exact-id", "deterministic-bibliographic", "probabilistic"]
ERROR_KINDS = ["false-positive", "false-negative-decided", "false-negative-unresolved"]
NOT_REPRODUCED = {
    "schemaVersion, evaluationVersion, evaluationId, scope, treatment": "fixed report text and the evaluation ID preimage (grid config), not metrics",
    "inputs.pairsTraced": "this tool joins labels to decisions by candidate key and checks the decision fields; it does not re-trace each pair to its J06 candidate and work records",
    "errors.byCategory, errors.items": "cause categories and notes are a fixed reading of features in ErrorNotes.scala, not metrics",
    "sensitivity": "the threshold sweep needs the per-decision scoring rules (Sweep.scala), not part of the required metrics",
    "workResolution": "descriptive; work resolution is not evaluated as a model",
}


class InputError(Exception):
    pass


# ------------------------------------------------------------------ reading
def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def read_csv(path):
    with open(path, encoding="utf-8-sig", newline="") as f:
        return list(csv.DictReader(f))


def part_files(root):
    if not os.path.isdir(root):
        raise InputError("no decision directory %s" % root)
    out = []
    for dirpath, _, names in os.walk(root):
        for n in names:
            if n.startswith("part-"):
                out.append(os.path.join(dirpath, n))
    if not out:
        raise InputError("no decision files under %s" % root)
    return sorted(out)


def each_decision(root):
    for p in part_files(root):
        opener = gzip.open if p.endswith(".gz") else open
        with opener(p, "rt", encoding="utf-8") as f:
            for n, line in enumerate(f, 1):
                if line.strip():
                    try:
                        yield json.loads(line)
                    except ValueError as e:
                        raise InputError("%s:%d: %s" % (p, n, e))


def split_list(cell):
    return [x.strip() for x in cell.split(";") if x.strip()] if cell else []


# ------------------------------------------------------------------ the policy's path and stratum (DecisionEngine.scala, ReviewQueue.scala)
def match_path(rules):
    if "llm-adjudication.adjudicated" in rules:
        return "llm-adjudicated"
    if "work.exact-id-only" in rules:
        return "exact-id" if any(r.startswith("exact-id.") for r in rules) else "not-modeled"
    if "probabilistic.score" in rules:
        return "probabilistic"
    if any(r.startswith("deterministic.") for r in rules):
        return "deterministic-bibliographic"
    if any(r.startswith("exact-id.") or r.startswith("source-id.") for r in rules):
        return "exact-id"
    return None


def stratum_of(d):
    reasons = set(d.get("reasonCodes") or [])
    p, o = match_path(d.get("rulesFired") or []), d["decision"]
    if p == "exact-id" and o == "ACCEPTED":
        return "exact-id/accepted"
    if p == "exact-id" and o == "CONFLICT":
        return "exact-id/conflict-supported-by-other-evidence" if "CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE" in reasons else "exact-id/conflict-other"
    if p == "deterministic-bibliographic" and o == "ACCEPTED":
        return "deterministic-bibliographic/accepted"
    if p == "probabilistic" and o == "ACCEPTED":
        return "probabilistic/accepted"
    if p == "probabilistic" and o == "REJECTED":
        return "probabilistic/rejected"
    if p == "probabilistic" and o == "UNRESOLVED":
        if "SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT" in reasons:
            return "probabilistic/unresolved-source-id-blocked"
        if "LLM_BAND_ELIGIBLE" in reasons:
            return "probabilistic/unresolved-llm-band"
        return "probabilistic/unresolved-outside-llm-band"
    return "other"


# ------------------------------------------------------------------ metrics (Metrics.scala, Weighting.scala)
def confusion_of(items):
    """items: (label, outcome, weight) in order; per cell, weights are summed in item order."""
    cells = {}
    for l, o, w in items:
        cells.setdefault((l, o), []).append(w)
    return {k: sum(v) for k, v in cells.items()}


def cell(c, l, o):
    return c.get((l, o), 0.0)


def row(c, l):
    return sum([cell(c, l, o) for o in OUTCOMES])


def column(c, o):
    return sum([cell(c, l, o) for l in DECISIVE])


def labeled(c):
    return sum([row(c, l) for l in DECISIVE])


def ratio(n, d):
    return n / d if d > 0.0 else None


def rates(c, not_merged):
    tp = cell(c, "same", "ACCEPTED")
    fp = cell(c, "different", "ACCEPTED")
    fn = sum([cell(c, "same", o) for o in not_merged])
    tn = sum([cell(c, "different", o) for o in not_merged])
    p = ratio(tp, tp + fp)
    r = ratio(tp, tp + fn)
    f1 = 2.0 * p * r / (p + r) if p is not None and r is not None and p + r > 0.0 else None
    return {"tp": tp, "fp": fp, "fn": fn, "tn": tn, "precision": p, "recall": r, "f1": f1}


def metric_set(c):
    m = {"labeled": labeled(c), "confusion": {l: {o: cell(c, l, o) for o in OUTCOMES} for l in LABELS}}
    for tid, nm in TREATMENTS:
        m[tid] = rates(c, nm)
    m["coverage"] = ratio(sum([column(c, o) for o in OUTCOMES if o != "UNRESOLVED"]), labeled(c))
    m["unresolvedRate"] = ratio(column(c, "UNRESOLVED"), labeled(c))
    return m


def wilson(k, n):
    if n <= 0.0:
        return None
    z = 1.96
    p = k / n
    d = 1.0 + z * z / n
    centre = (p + z * z / (2.0 * n)) / d
    half = z * math.sqrt(p * (1.0 - p) / n + z * z / (4.0 * n * n)) / d
    return [max(0.0, centre - half), min(1.0, centre + half)]


def weights(pairs, population):
    out = []
    errors = []
    for s in STRATA:
        inside = [p for p in pairs if p["stratum"] == s]
        lab = sum(1 for p in inside if p["label"] in DECISIVE)
        n = population.get(s, 0)
        w = {"stratum": s, "population": n, "sampled": len(inside), "labeled": lab,
             "unsure": sum(1 for p in inside if p["label"] == "unsure"), "weight": (n / lab) if lab > 0 else None}
        if w["sampled"] > 0 and n == 0:
            errors.append("%s: %d gold pairs but no population" % (s, w["sampled"]))
        elif w["sampled"] > n:
            errors.append("%s: %d gold pairs exceed the population %d" % (s, w["sampled"], n))
        out.append(w)
    if errors:
        raise InputError("; ".join(errors))
    return out


def weighted_items(pairs, ws):
    w = {x["stratum"]: (x["weight"] if x["weight"] is not None else 0.0) for x in ws}
    return [(p["label"], p["outcome"], 0.0 if p["label"] == "unsure" else w.get(p["stratum"], 0.0)) for p in pairs]


def group(pairs, ws):
    return {"pairs": len(pairs),
            "unweighted": metric_set(confusion_of([(p["label"], p["outcome"], 1.0) for p in pairs])),
            "weighted": metric_set(confusion_of(weighted_items(pairs, ws)))}


# ------------------------------------------------------------------ intervals
def rate_intervals(m):
    """Wilson 95% intervals of the unweighted rates of one metric set."""
    out = {}
    for tid, _ in TREATMENTS:
        r = m[tid]
        out[tid] = {"precision": wilson(r["tp"], r["tp"] + r["fp"]), "recall": wilson(r["tp"], r["tp"] + r["fn"])}
    lab = m["labeled"]
    unres = m["confusion"]["same"]["UNRESOLVED"] + m["confusion"]["different"]["UNRESOLVED"]
    out["coverage"] = wilson(lab - unres, lab)
    out["unresolvedRate"] = wilson(unres, lab)
    return out


def quantile(sorted_vals, q):
    """Linear interpolation between order statistics (Hyndman and Fan type 7)."""
    if not sorted_vals:
        return None
    h = (len(sorted_vals) - 1) * q
    lo = math.floor(h)
    hi = min(lo + 1, len(sorted_vals) - 1)
    return sorted_vals[lo] + (h - lo) * (sorted_vals[hi] - sorted_vals[lo])


def summarize(samples, b):
    out = {}
    for k in ("precision", "recall", "f1"):
        vals = sorted(x[k] for x in samples if x[k] is not None)
        out[k] = {"defined": len(vals), "undefined": b - len(vals), "percentile95": [quantile(vals, 0.025), quantile(vals, 0.975)] if vals else None}
    return out


def bootstrap(pairs, population, seed, b):
    """Percentile bootstrap of the headline treatment (UNRESOLVED counted as not merged).

    unweighted: resample all gold pairs with replacement (unsure pairs enter no metric).
    weighted: stratified; resample each stratum's pairs with replacement, recompute N_h / m_h.
    """
    nm = TREATMENTS[0][1]
    rng = random.Random("%d:unweighted" % seed)
    n = len(pairs)
    unweighted = []
    for _ in range(b):
        sample = [pairs[rng.randrange(n)] for _ in range(n)]
        unweighted.append(rates(confusion_of([(p["label"], p["outcome"], 1.0) for p in sample]), nm))
    rng = random.Random("%d:stratified" % seed)
    by_stratum = [(s, [p for p in pairs if p["stratum"] == s]) for s in STRATA]
    weighted = []
    for _ in range(b):
        sample = []
        for _, inside in by_stratum:
            sample.extend(inside[rng.randrange(len(inside))] for _ in range(len(inside)))
        ws = weights(sample, population)
        weighted.append(rates(confusion_of(weighted_items(sample, ws)), nm))
    return {"seed": seed, "resamples": b, "treatment": TREATMENTS[0][0], "method": "percentile, type-7 quantiles 0.025 and 0.975",
            "unweighted": summarize(unweighted, b), "stratumWeighted": summarize(weighted, b)}


# ------------------------------------------------------------------ the evaluation
def masked(d):
    d = json.loads(json.dumps(d))
    d.pop("decisionId", None)
    d.pop("runId", None)
    if isinstance(d.get("provenance"), dict):
        d["provenance"].pop("runId", None)
    return d


def read_run(run_dir, keys):
    population, outcomes, gold, run_ids = {}, {}, {}, set()
    for d in each_decision(os.path.join(run_dir, "decisions", "kind=mention")):
        s = stratum_of(d)
        population[s] = population.get(s, 0) + 1
        outcomes[d["decision"]] = outcomes.get(d["decision"], 0) + 1
        run_ids.add(d.get("runId"))
        k = d.get("provenance", {}).get("sourceRecordId")
        if k in keys:
            gold[k] = d
    if len(run_ids) != 1:
        raise InputError("%s: %d run IDs in the decisions" % (run_dir, len(run_ids)))
    with open(os.path.join(run_dir, "_reports", "summary.json"), encoding="utf-8") as f:
        summary = json.load(f)
    return population, outcomes, gold, run_ids.pop(), summary


def check_population(pop, outcomes, summary):
    m = summary.get("byKind", {}).get("mention", {})

    def p(*path):
        v = m
        for k in path:
            if not isinstance(v, dict) or k not in v:
                return None
            v = v[k]
        return v

    g = lambda s: pop.get(s, 0)
    blocked = p("reasonCodes", "SOURCE_ID_DISAGREEMENT_BLOCKS_ACCEPT") or 0
    band = p("llmBandEligible")
    prob_u = p("byPath", "probabilistic", "UNRESOLVED")
    expected = [
        ("total", p("total"), sum(pop.values())),
        ("exact-id/accepted", p("byPath", "exact-id", "ACCEPTED"), g("exact-id/accepted")),
        ("exact-id/conflict-supported-by-other-evidence", p("reasonCodes", "CONFLICT_SUPPORTED_BY_OTHER_EVIDENCE") or 0, g("exact-id/conflict-supported-by-other-evidence")),
        ("exact-id conflicts", p("byPath", "exact-id", "CONFLICT"), g("exact-id/conflict-supported-by-other-evidence") + g("exact-id/conflict-other")),
        ("deterministic-bibliographic/accepted", p("byPath", "deterministic-bibliographic", "ACCEPTED"), g("deterministic-bibliographic/accepted")),
        ("probabilistic/accepted", p("byPath", "probabilistic", "ACCEPTED"), g("probabilistic/accepted")),
        ("probabilistic/unresolved-source-id-blocked", blocked, g("probabilistic/unresolved-source-id-blocked")),
        ("probabilistic/unresolved-llm-band", band, g("probabilistic/unresolved-llm-band")),
        ("probabilistic/unresolved-outside-llm-band", None if None in (prob_u, band) else prob_u - blocked - band, g("probabilistic/unresolved-outside-llm-band")),
        ("probabilistic/rejected", p("byPath", "probabilistic", "REJECTED"), g("probabilistic/rejected")),
        ("other", 0, g("other")),
    ] + [("outcome " + o, p("byOutcome", o), outcomes.get(o, 0)) for o in OUTCOMES]
    errs = ["run summary: %s missing" % n if e is None else "stratum population %s: run summary says %s, decisions give %s" % (n, e, got)
            for n, e, got in expected if e is None or e != got]
    if errs:
        raise InputError("; ".join(errs))


def num(x):
    if isinstance(x, float) and x.is_integer() and abs(x) < 2 ** 53:
        return int(x)
    return x


def tidy(v):
    if isinstance(v, dict):
        return {k: tidy(x) for k, x in v.items()}
    if isinstance(v, list):
        return [tidy(x) for x in v]
    return num(v)


def evaluate(a):
    labels_rows = read_csv(a["labels"])
    system_rows = read_csv(a["system-decisions"])
    by_id = {}
    for s in system_rows:
        if s["pair_id"] in by_id:
            raise InputError("system decisions: pair %s twice" % s["pair_id"])
        by_id[s["pair_id"]] = s
    seen, pairs = set(), []
    for l in labels_rows:
        pid = l["pair_id"]
        if pid in seen:
            raise InputError("labels: pair %s twice" % pid)
        seen.add(pid)
        lab = (l.get("label") or "").strip()
        if lab not in LABELS:
            raise InputError("labels: %s has label %r, not one of %s" % (pid, lab, ", ".join(LABELS)))
        s = by_id.get(pid)
        if s is None:
            raise InputError("labels: %s has no system decision" % pid)
        if l["a_mention_id"] != s["source_id"] or l["b_mention_id"] != s["target_id"]:
            raise InputError("%s: labeled mentions differ from the system decision" % pid)
        if s["candidate_key"] != s["source_id"] + "|" + s["target_id"]:
            raise InputError("%s: candidate_key is not source_id|target_id" % pid)
        pairs.append({"pairId": pid, "label": lab, "key": s["candidate_key"], "system": s})
    extra = set(by_id) - seen
    if extra:
        raise InputError("system decisions without a labeled pair: %s" % ", ".join(sorted(extra)[:5]))
    for k in ("run_id", "policy_version", "sample_seed", "sampler_version"):
        if len({p["system"][k] for p in pairs}) != 1:
            raise InputError("system decisions span several values of %s" % k)
    keys = {p["key"] for p in pairs}

    population, outcomes, gold, run_id, summary = read_run(a["decisions-run"], keys)
    check_population(population, outcomes, summary)
    missing = keys - set(gold)
    if missing:
        raise InputError("%d gold candidate keys have no decision in the run, e.g. %s" % (len(missing), sorted(missing)[0]))
    system_run = pairs[0]["system"]["run_id"]
    same_run = system_run == run_id
    problems = []
    for p in pairs:
        d, s = gold[p["key"]], p["system"]
        p["outcome"] = d["decision"]
        p["stratum"] = stratum_of(d)
        p["matchPath"] = match_path(d.get("rulesFired") or []) or ""
        p["score"] = (d.get("features") or {}).get("er.score")
        p["decisionId"] = d["decisionId"]
        if d["sourceId"] != s["source_id"] or d["targetId"] != s["target_id"]:
            problems.append("%s: mentions differ from the run output" % p["pairId"])
        if same_run:  # the system decisions file was written from this run: every field must agree
            checks = [("decision ID", d["decisionId"] == s["decision_id"]), ("run ID", d["runId"] == s["run_id"]),
                      ("outcome", d["decision"] == s["outcome"]),
                      ("score", p["score"] == (float(s["score"]) if s["score"] else None)),
                      ("rules fired", (d.get("rulesFired") or []) == split_list(s["rules_fired"])),
                      ("reason codes", (d.get("reasonCodes") or []) == split_list(s["reason_codes"])),
                      ("policy version", d["policyVersion"] == s["policy_version"]),
                      ("match path", p["matchPath"] == s["match_path"]), ("stratum", p["stratum"] == s["stratum"])]
            problems += ["%s: %s differs from the run output" % (p["pairId"], n) for n, ok in checks if not ok]
    if problems:
        raise InputError("; ".join(problems[:20]))

    adjudicated, adj_base = {}, {}
    adj_dir = a["adjudication-run"]
    for d in each_decision(os.path.join(adj_dir, "adjudicated-decisions")):
        adjudicated[d["provenance"]["sourceRecordId"]] = d
    for d in each_decision(os.path.join(adj_dir, "decisions", "kind=mention")):
        k = d["provenance"]["sourceRecordId"]
        if k in keys:
            adj_base[k] = d
    differ = [k for k in sorted(keys) if masked(adj_base.get(k, {})) != masked(gold[k])]
    if differ:
        raise InputError("%d base decisions of the adjudication run differ from the run, e.g. %s" % (len(differ), differ[0]))
    with open(os.path.join(adj_dir, "_reports", "summary.json"), encoding="utf-8") as f:
        adj_summary = json.load(f)
    adj = adj_summary.get("adjudication", {})
    thresholds = summary.get("thresholds", {})

    ws = weights(pairs, population)
    overall = group(pairs, ws)
    by_path = {pth: group([p for p in pairs if p["matchPath"] == pth], ws) for pth in MEASURED_PATHS}
    band = [p for p in pairs if p["stratum"] == "probabilistic/unresolved-llm-band"]
    adj_out = {}
    for p in band:
        if p["key"] in adjudicated:
            o = adjudicated[p["key"]]["decision"]
            adj_out[o] = adj_out.get(o, 0) + 1
    by_path["llm-adjudicated"] = {
        "status": "not yet measured",
        "reason": "all-abstain fake client %s: every adjudicated pair stays UNRESOLVED" % adj.get("modelVersion", ""),
        "goldPairsInLlmBand": len(band),
        "goldPairsInLlmBandByLabel": {l: sum(1 for p in band if p["label"] == l) for l in LABELS},
        "goldPairsInLlmBandAdjudicatedInRun": sum(1 for p in band if p["key"] in adjudicated),
        "adjudicatedOutcomes": {o: adj_out[o] for o in sorted(adj_out)},
    }
    strata = []
    for w in ws:
        inside = [p for p in pairs if p["stratum"] == w["stratum"]]
        c = confusion_of([(p["label"], p["outcome"], 1.0) for p in inside])
        same, lab = row(c, "same"), labeled(c)
        strata.append(dict(w, sameShare=(same / lab) if lab > 0 else None, sameShareWilson95=wilson(same, lab),
                           confusion={l: {o: cell(c, l, o) for o in OUTCOMES} for l in LABELS}))
    total = sum(w["population"] for w in ws)
    represented = (sum(w["population"] for w in ws if w["weight"] is not None) / total) if total else None
    error_of = {("different", "ACCEPTED"): "false-positive", ("same", "REJECTED"): "false-negative-decided",
                ("same", "CONFLICT"): "false-negative-decided", ("same", "UNRESOLVED"): "false-negative-unresolved"}
    errors = {k: sum(1 for p in pairs if error_of.get((p["label"], p["outcome"])) == k) for k in ERROR_KINDS}
    mention = summary.get("byKind", {}).get("mention", {})
    reproduced = {
        "inputs": {
            "labelsFile": os.path.basename(a["labels"]), "labelsSha256": "sha256:" + sha256_file(a["labels"]),
            "systemDecisionsFile": os.path.basename(a["system-decisions"]),
            "systemDecisionsSha256": "sha256:" + sha256_file(a["system-decisions"]),
            "decisionsRunId": run_id, "adjudicationRunId": adj_summary.get("runId", ""),
            "candidatesRead": summary.get("inputs", {}).get("candidatesRead", 0),
            "worksRead": summary.get("inputs", {}).get("worksRead", 0),
            "sampleSeed": pairs[0]["system"]["sample_seed"], "samplerVersion": pairs[0]["system"]["sampler_version"],
        },
        "policy": {"policyVersion": summary.get("policyVersion"), "provenanceVersion": summary.get("provenanceVersion"),
                   "acceptThreshold": thresholds.get("accept"), "rejectThreshold": thresholds.get("reject"),
                   "llmBandMin": thresholds.get("llmBandMin"), "llmBandMax": thresholds.get("llmBandMax"),
                   "maxAdjudicationsPerRun": adj.get("cap")},
        "adjudication": {"llmClient": adj.get("llmClient", ""), "modelVersion": adj.get("modelVersion", ""),
                         "promptVersion": adj.get("promptVersion", ""), "promptTemplateHash": adj.get("promptTemplateHash", ""),
                         "adjudicationVersion": adj.get("adjudicationVersion", ""), "selected": adj.get("selected", 0),
                         "abstained": (adj.get("byVerdict") or {}).get("abstain", 0)},
        "labels": {"total": len(pairs), **{l: sum(1 for p in pairs if p["label"] == l) for l in LABELS},
                   "unsureByOutcome": {o: sum(1 for p in pairs if p["label"] == "unsure" and p["outcome"] == o) for o in OUTCOMES}},
        "overall": overall,
        "byPath": by_path,
        "strata": strata,
        "weightedPopulationRepresented": represented,
        "errors": {"counts": errors},
        "fullRun": {"mentionDecisions": mention.get("total", 0), "unresolvedRate": mention.get("unresolvedRate"),
                    "byOutcome": {o: (mention.get("byOutcome") or {}).get(o, 0) for o in OUTCOMES}},
    }
    fr = reproduced["fullRun"]
    if fr["mentionDecisions"] != sum(outcomes.values()) or any(fr["byOutcome"][o] != outcomes.get(o, 0) for o in OUTCOMES):
        raise InputError("run summary outcome counts differ from the decisions")
    computed_rate = outcomes.get("UNRESOLVED", 0) / sum(outcomes.values())
    if fr["unresolvedRate"] != computed_rate:
        raise InputError("run summary unresolvedRate %r differs from the decisions %r" % (fr["unresolvedRate"], computed_rate))

    intervals = {"overall": rate_intervals(overall["unweighted"]),
                 "byPath": {pth: rate_intervals(by_path[pth]["unweighted"]) for pth in MEASURED_PATHS},
                 "method": "Wilson score interval, z = 1.96, on the unweighted gold-pair counts"}
    result = {
        "schemaVersion": "eval-er-gold-metrics-v1",
        "policyLabel": a["policy-label"],
        "systemDecisionsRunId": system_run,
        "outcomesFrom": "decisions-run",
        "systemDecisionsCheck": "every field equal (same run)" if same_run else
            "the system decisions file is from run %s; the outcome, stratum and path of each gold pair come from run %s, joined by candidate key" % (system_run, run_id),
        "reproduced": tidy(reproduced),
        "unresolvedRate": {"gold": tidy(overall["unweighted"]["unresolvedRate"]), "goldStratumWeighted": tidy(overall["weighted"]["unresolvedRate"]),
                           "population": computed_rate, "populationDecisions": sum(outcomes.values())},
        "intervals": tidy(intervals),
        "bootstrap": tidy(bootstrap(pairs, population, a["seed"], a["bootstrap"])) if a["bootstrap"] > 0 else None,
        "notReproduced": NOT_REPRODUCED,
        "notes": a["note"],
    }
    pair_rows = ["\t".join(["pair_id", "label", "outcome", "match_path", "stratum", "score", "decision_id", "candidate_key"])]
    for p in pairs:
        pair_rows.append("\t".join([p["pairId"], p["label"], p["outcome"], p["matchPath"], p["stratum"],
                                    "" if p["score"] is None else repr(p["score"]), p["decisionId"], p["key"]]))
    return result, "\n".join(pair_rows) + "\n"


# ------------------------------------------------------------------ reference check
def compare_values(ref, got, path, diffs):
    if isinstance(ref, dict):
        if not isinstance(got, dict):
            diffs.append("%s: expected an object, got %r" % (path, got))
            return
        for k in ref:
            if k not in got:
                diffs.append("%s.%s: missing" % (path, k))
            else:
                compare_values(ref[k], got[k], "%s.%s" % (path, k), diffs)
        for k in got:
            if k not in ref:
                diffs.append("%s.%s: not in the reference" % (path, k))
    elif isinstance(ref, list):
        if not isinstance(got, list) or len(got) != len(ref):
            diffs.append("%s: expected a list of %d" % (path, len(ref)))
            return
        for i, (x, y) in enumerate(zip(ref, got)):
            compare_values(x, y, "%s[%d]" % (path, i), diffs)
    elif isinstance(ref, bool) or isinstance(got, bool) or ref is None or got is None or isinstance(ref, str):
        if ref != got or type(ref) is not type(got):
            diffs.append("%s: reference %r, computed %r" % (path, ref, got))
    else:  # numbers: exact equality of the doubles (an integral double equals its integer)
        if not isinstance(got, (int, float)) or float(ref) != float(got):
            diffs.append("%s: reference %r, computed %r" % (path, ref, got))


def reference_check(reference_path, reproduced):
    with open(reference_path, encoding="utf-8") as f:
        ref = json.load(f)
    diffs, compared = [], []
    for k in reproduced:
        if k == "inputs":
            ref_inputs = ref.get("inputs", {})
            for x in reproduced["inputs"]:
                if x not in ref_inputs:
                    diffs.append("$.inputs.%s: not in the reference" % x)
                else:
                    compare_values(ref_inputs[x], reproduced["inputs"][x], "$.inputs." + x, diffs)
        elif k == "errors":
            compare_values(ref.get("errors", {}).get("counts"), reproduced["errors"]["counts"], "$.errors.counts", diffs)
        else:
            if k not in ref:
                diffs.append("$.%s: not in the reference" % k)
                continue
            compare_values(ref[k], reproduced[k], "$." + k, diffs)
        compared.append(k)
    uncompared = sorted(set(ref) - set(reproduced))
    return {"reference": os.path.basename(reference_path), "referenceSha256": sha256_file(reference_path),
            "comparedTopLevelKeys": compared, "comparedPartially": {"inputs": "every field except pairsTraced", "errors": "counts only"},
            "notCompared": uncompared, "rule": "every compared field equal; numbers as IEEE doubles, exactly",
            "differences": diffs, "result": "reproduced" if not diffs else "DIFFERENT"}


def compare_pairs(a_path, b_path):
    def load(p):
        with open(p, encoding="utf-8") as f:
            rows = list(csv.DictReader(f, delimiter="\t"))
        return {r["pair_id"]: r for r in rows}, [r["pair_id"] for r in rows]
    a, order = load(a_path)
    b, _ = load(b_path)
    if set(a) != set(b):
        raise InputError("the two pair files hold different pairs")
    out = ["\t".join(["pair_id", "label", "outcome_a", "outcome_b", "stratum_a", "stratum_b", "change"])]
    for pid in order:
        x, y = a[pid], b[pid]
        if x["label"] != y["label"]:
            raise InputError("%s: labels differ between the pair files" % pid)
        if x["outcome"] != y["outcome"] or x["stratum"] != y["stratum"]:
            out.append("\t".join([pid, x["label"], x["outcome"], y["outcome"], x["stratum"], y["stratum"],
                                  "outcome" if x["outcome"] != y["outcome"] else "stratum"]))
    return "\n".join(out) + "\n", len(out) - 1


# ------------------------------------------------------------------ command line
def parse(argv, spec):
    a = {k: v for k, v in spec.items() if not isinstance(v, type)}
    a.setdefault("note", [])
    i = 0
    while i < len(argv):
        k = argv[i]
        if not k.startswith("--") or k[2:] not in spec or i + 1 >= len(argv):
            raise SystemExit(2)
        name = k[2:]
        if name == "note":
            a["note"].append(argv[i + 1])
        else:
            a[name] = int(argv[i + 1]) if spec[name] is int or isinstance(spec[name], int) else argv[i + 1]
        i += 2
    missing = [k for k, v in spec.items() if isinstance(v, type) and k not in a and v is not list]
    if missing:
        print("missing: " + ", ".join("--" + m for m in missing), file=sys.stderr)
        raise SystemExit(2)
    return a


def write_new(path, text):
    with open(path, "x", encoding="utf-8") as f:
        f.write(text)


def main(argv):
    try:
        if argv and argv[0] == "metrics":
            a = parse(argv[1:], {"labels": str, "system-decisions": str, "decisions-run": str, "adjudication-run": str,
                                 "policy-label": str, "out-json": str, "out-pairs": str, "reference": "",
                                 "out-reference-check": "", "seed": 20261123, "bootstrap": 2000, "note": list})
            if bool(a["reference"]) != bool(a["out-reference-check"]):
                print("--reference and --out-reference-check go together", file=sys.stderr)
                return 2
            result, pairs_tsv = evaluate(a)
            code = 0
            if a["reference"]:
                chk = reference_check(a["reference"], result["reproduced"])
                write_new(a["out-reference-check"], json.dumps(chk, indent=2, sort_keys=True) + "\n")
                result["referenceCheck"] = {"result": chk["result"], "differences": len(chk["differences"])}
                code = 0 if chk["result"] == "reproduced" else 3
                for d in chk["differences"][:20]:
                    print("DIFF " + d, file=sys.stderr)
            write_new(a["out-json"], json.dumps(result, indent=2, sort_keys=True) + "\n")
            write_new(a["out-pairs"], pairs_tsv)
            print("OK policy=%s pairs=%d f1=%r reference=%s" % (a["policy-label"], result["reproduced"]["labels"]["total"],
                  result["reproduced"]["overall"]["unweighted"]["unresolved-as-not-merged"]["f1"],
                  result.get("referenceCheck", {}).get("result", "none")))
            return code
        if argv and argv[0] == "compare":
            a = parse(argv[1:], {"a": str, "b": str, "out": str})
            text, n = compare_pairs(a["a"], a["b"])
            write_new(a["out"], text)
            print("OK changed=%d" % n)
            return 0
    except InputError as e:
        print("ERROR %s" % e, file=sys.stderr)
        return 1
    except FileExistsError as e:
        print("ERROR refusing to overwrite %s (outputs are write-once)" % e.filename, file=sys.stderr)
        return 1
    except OSError as e:
        print("ERROR %s: %s" % (e.filename, e.strerror), file=sys.stderr)
        return 1
    except SystemExit as e:
        if e.code == 2:
            print(__doc__, file=sys.stderr)
        return 2
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
