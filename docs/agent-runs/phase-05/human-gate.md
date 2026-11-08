Phase 5 human gate



What I reviewed

1\. The agent reports for chunks A to D: core contracts, hadoop on the core contracts, the matching logic, the review queue, the LLM adjudication client, the evaluation.

2\. The 220 gold pairs. I labeled all of them myself: same 105, different 107, unsure 8.

3\. The evaluation report with precision, recall, F1, the confusion matrix, coverage, metrics by match path, error analysis and threshold sensitivity.

4\. The independent code review, the single repair, and the final sbt check.

5\. The evidence files in docs/agent-runs/phase-05.



What I accepted

1\. MatchCandidate and OrcidProfile moved into core as versioned contracts, with hadoop using them. The Phase 4 pipeline output is unchanged.

2\. Policy er-v1: exact ID rules (ORCID, DOI and arXiv conflicts become CONFLICT and never merge), 13 feature functions, separate accept, reject and LLM band thresholds, and the rule that a source ID disagreement blocks an accept, which was set from unlabeled outputs before any gold label existed.

3\. LLM adjudication through a client interface with a strict JSON schema (accept, reject, abstain), a four part cache key and a fake client. No live model call has been made.

4\. The evaluation results: exact ID and deterministic paths had no errors, the probabilistic path has precision of 71.8% with 11 false merges, 45% of pairs are unresolved.

5\. The review's one major finding (the LLM path could accept a pair whose source IDs disagree) and its repair. Base decisions and all metrics were identical after the repair.



What I rejected or changed

1\. Recommendations R1 (given name guard) and R2 (reject threshold change) are recorded but not adopted. They came from the gold labels, so adopting them needs a new policy version and a fresh gold sample.

2\. No hadoop change for the ORCID profile and affiliation features.

3\. A limit of 0 adjudications was rejected as not needed.

4\. No second review after the repair.



Manual changes

1\. I labeled the 220 pairs myself. To go faster I used a local page and a checker script kept outside the repo. Every label is my own decision.

2\. I copied the labeled file into the repo after the checker passed.

3\. I approved the agents' permission prompts and made the checkpoint commits.



Remaining risk

1\. The probabilistic path wrongly merges some researchers (precision 71.8% on the gold set). This affects the graph in later phases.

2\. The weighted evaluation figures are fragile because one label can carry a large weight.

3\. The affiliation, ORCID profile and citation neighborhood features never fire on real pairs.

4\. The LLM adjudicated path is not yet measured. It needs my own AWS account, the billing alarm, the Bedrock pricing and credit check, and a work order to send the 37 eligible gold pairs. The selection version label is bumped then.

5\. The adjudication cache is in memory only. The entity resolution JAR has no Main-Class.

6\. Work resolution is exact identifier matching and not a separate model.

7\. The cap of 500 adjudications leaves most of the LLM band unresolved.

8\. The repair's sbt check ran on Windows only, which is fine because it changed only the entity resolution module.

9\. The guard hook false positives continue, and the Phase 4 known limits carry over.



Accepted commit hash: 992e6a7

