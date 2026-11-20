# Phase 15 repair 01: NAT egress for the EMR private subnet

Assembled by the orchestrator on the human's explicit instruction. Agent reports are verbatim.

## Baseline

- Phase 14 `human-gate.md` final state: deploy succeeded, image digests match, smoke test passed
  with 0 failures, no critical alarms. Final approved course plan
  `plan_sha256=442c4bd5dc9f52849903e4c36c29695d2a3addb98dc6fa9bde6665bb4731843f` against
  `git_sha=8eb047fc4a978e39a7bf6902736b61d8c3475e20`. The EMR cluster test failed with a bootstrap
  timeout and was deferred to Phase 15.
- HEAD at the start of this repair: `06a647b` (phase 08, 12 and 13 `commit.txt` files). The
  working tree was clean.

## Finding

Source: the human's Phase 15 work order, based on the Phase 14 EMR cluster test.

- The EMR cluster runs in private subnet `subnet-0d30c5a3b9f73124f` in `vpc-0d02c5277935a9421`.
  It has no NAT gateway and no internet gateway, only the S3 and DynamoDB gateway endpoints.
- EMR release 7.0.0 does not get the automatic EMR service endpoint, which AWS added only at release
  8.0.0.
- The test cluster on 2026-11-18 timed out during bootstrap, with no logs for the second bootstrap
  action. That fits a call to another AWS service (KMS, STS, or CloudWatch) hanging because there is
  no network path.
- Required fix: one NAT gateway (not one per AZ) with an elastic IP, in a public subnet that routes
  to an internet gateway, and a `0.0.0.0/0` route to the NAT on the private subnet's route table.
- Owner: `infra-engineer` (L15).

## Fix (WO-15-R01, infra-engineer)

The network module already implements single NAT mode (Phase 12). The only change is in
`infra/terraform/environments/course/course.tfvars`: `nat_mode` goes from `"none"` to `"single"`,
and the network comment now gives the bounded-window guidance and a Phase 15 run-window marker. No
NAT, EIP, route, or security group resource was added, and no module code changed.

Diff (from `git diff`, as observed by the orchestrator):

```diff
diff --git a/infra/terraform/environments/course/course.tfvars b/infra/terraform/environments/course/course.tfvars
index 9ac7cd1..9d3269c 100644
--- a/infra/terraform/environments/course/course.tfvars
+++ b/infra/terraform/environments/course/course.tfvars
@@ -31,14 +31,19 @@ settings = {
     filter_by_project_tag = false
   }
 
-  # Network: two AZs, gateway endpoints only (S3, DynamoDB: no hourly cost), and NO NAT by default:
-  # an always-on NAT gateway alone is about 33 USD per month (README "Cost"). Set nat_mode = "single"
-  # only for a bounded run window (EMR, ingestion, or loader tasks need it to reach ECR, Bedrock, the
-  # EMR control plane, and S3 Vectors), then set it back to "none"; each change goes through
-  # plan.sh, human approval, and deploy.sh.
+  # Network: two AZs, gateway endpoints only (S3, DynamoDB: no hourly cost). The default between run
+  # windows is nat_mode = "none": an always-on NAT gateway alone is about 33 USD per month (README
+  # "Cost"). Use nat_mode = "single" only for a bounded run window (EMR, ingestion, or loader tasks
+  # need it to reach ECR, Bedrock, KMS, STS, CloudWatch, the EMR control plane, and S3 Vectors; EMR
+  # 7.x gets no automatic EMR service endpoint), then set it back to "none"; each change goes
+  # through plan.sh, human approval, and deploy.sh. "single" is one NAT gateway with one elastic IP
+  # in the first public subnet (first AZ, the AZ of the EMR subnet); every app route table gets
+  # 0.0.0.0/0 to it. The data tier never gets an internet route.
+  # PHASE 15 RUN WINDOW (WO-15-R01): "single" is ON for the Phase 15 EMR experiment window. Set it
+  # back to "none" when the window closes (plan.sh, human approval, deploy.sh).
   vpc_cidr                    = "10.42.0.0/16"
   az_count                    = 2
-  nat_mode                    = "none"
+  nat_mode                    = "single"
   interface_endpoint_services = []
   vpc_flow_logs_enabled       = true
 
```

## WO-15-R01 report (infra-engineer), verbatim

WO-15-R01 is done. The network module already builds the NAT path the human asked for, so the only change is one line in course.tfvars, `nat_mode` from "none" to "single", plus an updated comment. I added no NAT, EIP, route or security group resources. fmt and validate pass for modules/network, environments/course and environments/prod. No plan was run.

## Findings

**1. The module meets every requirement** (`C:\Users\majee\scholarchain-cloud\infra\terraform\modules\network\main.tf`):
- **Single NAT:** line 30 sets `local.nat_count` to 1 when `nat_mode = "single"`.
- **Elastic IP:** `aws_eip.nat` (lines 117-121) uses `domain = "vpc"`.
- **NAT placement:** `aws_nat_gateway.this` (lines 123-130) sits in `aws_subnet.public[0]` and has `depends_on` the internet gateway.
- **Public subnet reaches the internet:** `aws_route.public_internet` (lines 105-109) sends 0.0.0.0/0 to `aws_internet_gateway.this`, and that route table is attached to every public subnet (lines 111-115).
- **Private route:** `aws_route.app_nat` (lines 140-145) adds 0.0.0.0/0 to every `aws_route_table.app`, all pointing at NAT 0 in single mode.
- **Same AZ:** `public[0]` and `app[0]` are both `local.azs[0]` (lines 76 and 85), so the NAT is in the EMR subnet's AZ.
- **Data tier stays closed:** its route table (lines 153-163) has no default route, and this change does not touch it.

**2. EMR runs in the app tier, which gets the NAT route.** This is not a blocking finding.
- `modules/stack/main.tf` line 306 passes `subnet_ids = module.network.app_subnet_ids` to the EMR module.
- `modules/emr/main.tf` line 320 sets `subnet_id = var.subnet_ids[0]`. Both the optional long-running cluster (line 345) and the Step Functions cluster config (`modules/emr/outputs.tf` line 50) use it.
- Only Neptune uses the data subnets (`modules/stack/main.tf` line 203).
- I cannot check that the live subnet-0d30c5a3b9f73124f is `aws_subnet.app[0]` without AWS access. The human should confirm it in the replan or in state.

**3. Nothing else in the code blocks EMR egress once NAT exists:**
- **Security groups:** `aws_vpc_security_group_egress_rule.nodes_https` (`modules/emr/main.tf` lines 93-104) allows 443 to 0.0.0.0/0 for the primary and core groups. It is not limited to endpoint prefix lists, so KMS, STS, CloudWatch and the EMR control plane can be reached on 443 through the NAT. The service-access group has 9443 in from primary and 8443 out to the nodes (lines 70-91), as EMR requires for private subnets.
- **NACLs:** none are defined anywhere under `infra/terraform`, and `aws_default_network_acl` is not managed, so the VPC keeps the AWS default allow-all NACL.
- **Policies:** no policy in the modules uses `aws:SourceVpc`, `aws:SourceVpce` or `aws:SourceIp`, so traffic through the NAT to public endpoints is not denied by policy.
- **No security group change was made.**

## Diff (git diff, exact)

(Identical to the diff above.)

## Command output observed (WSL)

```
Terraform v1.17.2
on linux_amd64

== fmt
fmt exit=0
== modules/network
init exit=0
Success! The configuration is valid.
validate exit=0
== environments/course
init exit=0
Success! The configuration is valid.
validate exit=0
== environments/prod
init exit=0
Success! The configuration is valid.
validate exit=0
```

tfsec v1.28.14 on modules/network: 8 passed, 0 critical, 0 high, 1 medium, 0 low. The medium is `aws-ec2-require-vpc-flow-logs-for-all-vpcs` at main.tf:36-41. It was there before this change. I believe it is a false positive: tfsec does not link the count-gated `aws_flow_log.this` (lines 51-65), and course sets `vpc_flow_logs_enabled = true`. I did not change any module, so tfsec was not strictly required.

## Expected plan impact (an expectation, not observed plan output)

- **Add 4:**
  - `module.stack.module.network.aws_eip.nat[0]`
  - `module.stack.module.network.aws_nat_gateway.this[0]`
  - `module.stack.module.network.aws_route.app_nat[0]`
  - `module.stack.module.network.aws_route.app_nat[1]`
- **Change 0, destroy 0, no stateful replacements, no IAM changes.** Any drift from out-of-band changes would show up on top of this.
- **Cost:** one NAT gateway, about 33 USD per month while it exists, plus data processing per GB. Traffic from app[1] crosses AZs, which the code accepts for the course environment. The 25 USD course budget only allows a bounded window of under about 3 weeks for the NAT alone, before EMR costs.
- **prod:** no change; it stays `nat_mode = "per-az"`.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-15-R01 (Phase 15 repair 01, L15): NAT gateway egress for the EMR private subnet
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\environments\course\course.tfvars (nat_mode "none" -> "single"; comment updated with the bounded-window guidance and a Phase 15 marker)
COMMANDS RUN:
  - Read and grep of modules/network, modules/emr, modules/stack, modules/workflow, environments/course and environments/prod
  - Git Bash terraform attempt failed: terraform is not on the Git Bash PATH (exit 127); nothing ran
  - WSL: terraform version; terraform fmt -check -recursive in infra/terraform
  - WSL: for modules/network, environments/course and environments/prod: TF_DATA_DIR=$(mktemp -d /tmp/tfwo15r01.XXXX) terraform init -backend=false -input=false; terraform validate; then removed the temp dir and any lock file the init created
  - WSL: tfsec . --no-color in modules/network
  - git status --short; git diff
TEST RESULTS: not applicable (no application source changed; sbt check not required for a tfvars change)
VALIDATION RESULTS: fmt PASS (exit 0) / validate PASS for modules/network, environments/course and environments/prod / plan NOT RUN (not authorized); expected add 4, change 0, destroy 0 / bash -n not applicable (no scripts changed) / tfsec modules/network: 8 passed, 1 MEDIUM that predates this change (flow-logs check; I believe a false positive because aws_flow_log is count-gated and course enables it)
ASSUMPTIONS:
  - The live subnet-0d30c5a3b9f73124f is module.stack.module.network.aws_subnet.app[0]. Not verified: there is no AWS access in this session and the aws-api MCP server is not connected.
  - The 2026-11-18 bootstrap hang was caused by having no network path to AWS public endpoints, as the human diagnosed. I did not diagnose it myself.
RISKS:
  - The NAT costs about 33 USD per month while on, against a 25 USD course budget. The window must be closed by setting nat_mode back to "none" through plan.sh, human approval and deploy.sh.
  - Intra-cluster egress, not verified: Terraform-managed aws_security_group resources drop the AWS default allow-all egress, and the EMR primary and core groups declare only 443 egress to 0.0.0.0/0 (modules/emr/main.tf lines 93-104). Node-to-node traffic (YARN, HDFS) relies on EMR adding its own rules to the managed groups at launch. I could not confirm against AWS docs (aws-docs MCP not connected). If bootstrap succeeds but node communication fails after NAT is on, this is the next place to look. It would be a separate SECURITY CHANGE. Not changed here because it is not needed for the NAT path.
  - tfsec ran only 8 checks on modules/network, so it gives limited assurance.
  - Any plan checksum approved before this change is stale for course.
MANUAL ACTION REQUIRED:
  - Human: run or authorize bash scripts/plan.sh course; confirm add 4 / change 0 / destroy 0 and that the NAT subnet is public[0], in the same AZ as subnet-0d30c5a3b9f73124f; record the plan checksum in docs/agent-runs/phase-15/human-gate.md.
  - Human: approve the NAT cost window and record when it will be closed (nat_mode back to "none").
BLOCKED-ON OWNER: none for authoring. Apply: human (plan approval), then deploy-engineer via scripts/deploy.sh.
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of this diff; human plan approval (L16) with the recorded checksum; deploy-engineer applies through scripts/deploy.sh (L17)
```

## WO-15-R01R review (code-reviewer), verbatim

## Review of WO-15-R01 (code-reviewer, WO-15-R01R)

**Verdict: APPROVE.** The one-line change at `C:\Users\majee\scholarchain-cloud\infra\terraform\environments\course\course.tfvars:46` (`nat_mode = "single"`) builds what you asked for using module code that already exists. All four of infra-engineer's claims hold up against the files. I found two minor documentation findings and nothing that blocks the change.

### Claims checked against the files

**1. The network module already meets every requirement.** Confirmed in `infra/terraform/modules/network/main.tf`:
- Line 30: `nat_count` is 1 when `nat_mode` is "single".
- Lines 117-121: `aws_eip.nat` uses `domain = "vpc"`.
- Lines 123-130: `aws_nat_gateway.this` sits in `aws_subnet.public[count.index]`, which is `public[0]` when the count is 1, and has `depends_on` the internet gateway.
- Lines 105-115: `aws_route.public_internet` sends 0.0.0.0/0 to the internet gateway, and the one public route table is associated with every public subnet.
- Lines 140-145: `aws_route.app_nat` adds 0.0.0.0/0 to every app route table, pointing at NAT index 0 when the count is 1.
- Lines 76 and 85: `public[i]` and `app[i]` share `local.azs[i]`, so `public[0]` and `app[0]` are in the same AZ.
- Lines 154-163: the data route table has no default route. Only the S3 gateway endpoint is attached to it (line 172).
- The variable validation (`variables.tf:32-35`) accepts "single". The value reaches the module through `environments/course/main.tf:58` and `modules/stack/main.tf:159`.

**2. EMR runs in the app tier.** Confirmed:
- `modules/stack/main.tf:306` passes `module.network.app_subnet_ids`.
- `modules/emr/main.tf:320` sets `subnet_id = var.subnet_ids[0]`.
- The long-running cluster uses it at `modules/emr/main.tf:345`, and the Step Functions RunJobFlow config uses it at `modules/emr/outputs.tf:50`.

**3. Nothing else blocks egress.** Confirmed in the code:
- `modules/emr/main.tf:93-104` allows 443 out to 0.0.0.0/0 from both the primary and core security groups.
- A repo-wide search for `network_acl`, `SourceVpc`, `SourceVpce` and `SourceIp` returned no Terraform hits.
- No S3 gateway endpoint policy is set (`network/main.tf:168-174`), so the default full-access policy applies.

**4. Plan impact: add 4, change 0, destroy 0, no IAM changes.** Correct as far as the code shows:
- The only resources keyed on `nat_count` are `aws_eip.nat`, `aws_nat_gateway.this` and `aws_route.app_nat`. With `az_count = 2` that is 1 + 1 + 2 = 4.
- No output, other module or script reads `nat_mode` or the NAT resources. The only other readers are two stack preconditions (`modules/stack/main.tf:92` and `:114`), and "single" passes both: the course environment is ephemeral and the API service is off.
- `scripts/lib/terraform-cleanup.sh` and the `cleanup_mode` logic do not depend on NAT.
- `scripts/lib/deploy-common.sh:41` lists `aws_nat_gateway` as a high-cost type, so plan.sh will report `high_cost_creates=1`. That is expected and correct.
- None of the new resource types are in the IAM or security list (`deploy-common.sh:39`).

### Your specific questions

**Security group egress for bootstrap and node-to-node traffic.**
- Ephemeral-port return traffic is fine. Security groups are stateful, and no NACLs exist.
- The Amazon DNS resolver and instance metadata service are not filtered by security groups. That is general AWS behaviour I did not check against docs.
- The service-access group has 9443 in from primary (`emr/main.tf:70-77`) and 8443 out to primary and core (`:79-90`). That matches the documented private-subnet pattern as I understand it.
- The real gap is unverified. Terraform removes the default allow-all egress, and the code only adds 443 egress. Node-to-node traffic (HDFS, YARN) and 8443 in from service-access depend on EMR adding rules to its managed groups at cluster creation. I could not confirm that against AWS docs (no aws-docs access).
- This gap is in existing code, not in this diff. If bootstrap now succeeds but nodes cannot talk to each other, the first fix to try is explicit primary↔core all-traffic egress rules (owner: infra-engineer).

**tfsec `aws-ec2-require-vpc-flow-logs-for-all-vpcs`.** It is a false positive in the code: `aws_flow_log.this` (`network/main.tf:51-65`) is created when `enable_flow_logs` is true. The value is true at `course.tfvars:48`, the default is true at `environments/course/main.tf:61`, and it is passed through at `stack/main.tf:164-165`. Note that it logs `REJECT` traffic only. I did not see the tfsec output myself.

**Is the new comment accurate?** Yes, every statement is supported:
- "First public subnet, first AZ, the AZ of the EMR subnet" is true (points 1 and 2 above).
- "Every app route table gets 0.0.0.0/0" is true (line 141).
- "The data tier never gets an internet route" is true.
- "About 33 USD per month" matches `infra/terraform/README.md:90`, which labels that figure as an unverified estimate.
- It does not mention the cross-AZ data charge for `app[1]`, but `network/main.tf:132-133` documents it.

**Constitution fit.**
- Configuration stays externalized: only a tfvars value changed.
- Ownership is respected: the file sits under `infra/**`, which belongs to infra-engineer.
- No secrets or account IDs were added.
- "Bounded by default" relies on the human closing the window by hand, since no timer enforces it. That is flagged in the risks.

### Findings (both minor)
- **README says course has no NAT.** `C:\Users\majee\scholarchain-cloud\infra\terraform\README.md:66` says "`course` (ephemeral) has no NAT by default (`nat_mode = "none"`)", but the committed tfvars now says "single". A reader comparing the two sees a contradiction until the window closes. Owner: infra-engineer.
- **Course main.tf header is stale in the same way.** `C:\Users\majee\scholarchain-cloud\infra\terraform\environments\course\main.tf:2` says "no NAT ... by default". This is harmless because it describes the default posture. Owner: infra-engineer.

### Not verified
- That `subnet-0d30c5a3b9f73124f` in `vpc-0d02c5277935a9421` is `app[0]` in live state.
- That live state has no drift. Out-of-band EMR rules, or other pending changes, would make the plan bigger than add 4.
- That EMR 7.0.0 really has no automatic EMR service endpoint.
- Exactly which rules EMR adds to Terraform-created managed groups.
- The NAT prices.
- Any plan.sh, tfsec or `terraform validate` output.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-15-R01R (Phase 15, L14) - read-only review of WO-15-R01 (infra-engineer)
VERDICT: APPROVE
FINDINGS:
  - [minor] infra/terraform/README.md:66 - reader compares README ("course has no NAT by default, nat_mode = none") with course.tfvars:46 (nat_mode = "single") during the Phase 15 window - doc contradiction; no runtime effect - owner: infra-engineer
  - [minor] infra/terraform/environments/course/main.tf:2 - same "no NAT by default" header while the window is open - stale posture comment; no runtime effect - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Claims 1-4 confirmed against the files: network/main.tf:30,76,85,105-115,117-130,140-145,154-163; stack/main.tf:92,114,159,306; emr/main.tf:93-104,320,345; emr/outputs.tf:50. Expected plan add 4 / change 0 / destroy 0 / IAM 0, plus highCost=1 (aws_nat_gateway, deploy-common.sh:41). No NACLs and no aws:SourceVpc/SourceVpce/SourceIp policies in Terraform. tfsec flow-log MEDIUM is a false positive in the code (network/main.tf:51-65, course.tfvars:48, course/main.tf:61, stack/main.tf:164-165). The new tfvars comment (lines 34-43) is accurate against the code.
ASSUMPTIONS: Live state matches the committed config with nat_mode = "none" (last commit 8eb047f). The live subnet subnet-0d30c5a3b9f73124f is aws_subnet.app[0].
RISKS: (1) EMR managed SGs have only 443 egress in Terraform (emr/main.tf:93-104); intra-cluster egress and 8443 ingress from service-access depend on EMR adding rules itself (unverified, no aws-docs). If bootstrap gets further but nodes cannot reach each other, add explicit primary<->core egress (infra-engineer). (2) Nothing enforces the end of the NAT window; budget alerts at 50 percent are the only backstop. (3) Cross-AZ data charges from app[1] through NAT 0. (4) The diagnosis (hung KMS/STS/CloudWatch call) is the human's; the code supports it but it is not proven. The cluster defines only one bootstrap action (max-lifetime-halt, which makes no AWS call), so the "second bootstrap action" is EMR-internal or misnamed.
MANUAL ACTION REQUIRED: Human commits course.tfvars (deploy.sh refuses a dirty tree, deploy-common.sh:59-65), runs plan.sh course, checks add 4/change 0/destroy 0/highCost 1 with no IAM or SG changes, records the plan checksum in phase-15 human-gate.md, deploy.sh. Afterwards set nat_mode back to "none" through the same path.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: L15 plan.sh course output review (counts above) then L16 human plan approval; optional infra-engineer follow-up on the two minor doc findings and the EMR SG egress risk.
```

## Human decision

Fix the two stale lines, `infra/terraform/README.md:66` and
`infra/terraform/environments/course/main.tf:2`, so they no longer say course has no NAT by default.
Keep the record in this same repair file.

## WO-15-R01 follow-up 1 (infra-engineer, stale NAT lines), verbatim

I fixed both stale lines. Neither file now says course has no NAT by default. `terraform fmt -check -recursive` passed, and `terraform validate` for environments/course passed ("Success! The configuration is valid.").

STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-15-R01 follow-up 1 (Phase 15 repair 01, L15): fix the two minor findings from code-reviewer WO-15-R01R.

FILES CREATED: none

FILES MODIFIED:
- C:\Users\majee\scholarchain-cloud\infra\terraform\README.md (lines 66-68; line 66 grew into three lines)
- C:\Users\majee\scholarchain-cloud\infra\terraform\environments\course\main.tf (header line 2; it now wraps onto two lines)

Exact git diff:
```
diff --git a/infra/terraform/README.md b/infra/terraform/README.md
index 5d162b9..7bad241 100644
--- a/infra/terraform/README.md
+++ b/infra/terraform/README.md
@@ -63,7 +63,9 @@ The environments differ only in their tfvars.
 | `TF_VAR_alert_email_addresses`, `TF_VAR_deployer_trusted_principal_arns` | human shell | optional |
 | `TF_VAR_phase8_import` | human shell (course) | see the Phase 8 import plan |
 
-`course` (ephemeral) has no NAT by default (`nat_mode = "none"`) and uses gateway endpoints only.
+`course` (ephemeral) uses gateway endpoints only. Between bounded run windows it has no NAT
+(`nat_mode = "none"`). `course.tfvars` currently sets `nat_mode = "single"` (one NAT gateway) for
+the Phase 15 EMR run window; each change goes through plan.sh, human approval, and deploy.sh.
 Neptune is off by default (`neptune.enabled = false`). EMR is transient, through Step Functions.
 The budget is 25 USD with alerts at 50, 80, and 100 percent, and logs are kept 14 days.
 
diff --git a/infra/terraform/environments/course/main.tf b/infra/terraform/environments/course/main.tf
index bc83ac7..b2d4cdb 100644
--- a/infra/terraform/environments/course/main.tf
+++ b/infra/terraform/environments/course/main.tf
@@ -1,5 +1,6 @@
 # Course environment (ephemeral). Owner: infra-engineer.
-# Cost posture: no NAT and no Neptune by default (bounded windows only), no interface endpoints,
+# Cost posture: no NAT between bounded run windows (nat_mode = "single" is currently on for the
+# Phase 15 EMR run window; see course.tfvars), no Neptune by default, no interface endpoints,
 # transient EMR through Step Functions (no long-running cluster), api service off by default for
 # cost (it is usable since Phase 13; see course.tfvars), budget on.
 # Cleanup mode is an explicit, reviewed tfvars change (settings.cleanup_mode = true) followed by a
```

COMMANDS RUN:
- `git diff -- infra/terraform/README.md infra/terraform/environments/course/main.tf`
- Under WSL, in /mnt/c/Users/majee/scholarchain-cloud/infra/terraform: `terraform fmt -check -recursive`
- Under WSL, with `TF_DATA_DIR=$(mktemp -d)`, in environments/course: `terraform init -backend=false -input=false -no-color`, then `terraform validate -no-color`, then removed the temporary TF_DATA_DIR

TEST RESULTS: not applicable (comment and documentation changes only; no Scala or behavior change).

VALIDATION RESULTS:
- fmt: no output, `fmt exit=0`
- init: `init exit=0`; last lines of its log: "If you ever set or change modules or backend configuration for Terraform, rerun this command to reinitialize your working directory. If you forget, other commands will detect it and remind you to do so if necessary."
- validate: "Success! The configuration is valid." `validate exit=0`
- plan: not run, as the work order says (add/change/destroy not applicable)
- bash -n: not applicable (no scripts changed)
- security scan: not run (no Terraform logic changed)

ASSUMPTIONS:
- The new wording follows the course.tfvars comment ("none" between run windows, "single" ON for the Phase 15 EMR run window, every change through plan.sh, human approval and deploy.sh).
- I added no cost figures. The README's 25 USD budget line is unchanged.

RISKS:
- Both edited lines say "currently on for the Phase 15 EMR run window", so they go stale again when course.tfvars goes back to "none". They need the same revert at that point.

MANUAL ACTION REQUIRED: The human reviews the diff. Nothing is committed.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of these two files, then the human gate for Phase 15 repair 01.

## WO-15-R01R re-review (code-reviewer), verbatim

I'm approving WO-15-R01R. Both earlier findings are fixed, and the new text agrees with `course.tfvars`. I found one older stale claim that this follow-up did not cause.

**1. Both findings are fixed**
- `infra/terraform/README.md:66-68` now says course has no NAT (`nat_mode = "none"`) between bounded run windows. It says `course.tfvars` currently sets `nat_mode = "single"` (one NAT gateway) for the Phase 15 EMR run window, with each change going through plan.sh, human approval and deploy.sh. This matches the diff you were given.
- `infra/terraform/environments/course/main.tf:2-3` now says there is no NAT between bounded run windows and that `nat_mode = "single"` is currently on for the Phase 15 EMR window (see course.tfvars). This also matches the diff.
- Both agree with `course.tfvars`:
  - Lines 34-41 give "none" as the default between run windows and "single" only for a bounded run window, changed through plan.sh, approval and deploy.sh.
  - Lines 42-43 say "PHASE 15 RUN WINDOW (WO-15-R01): "single" is ON".
  - Line 46 is `nat_mode = "single"`.
  - "One NAT gateway" matches tfvars lines 39-40.

**2. No other statement contradicts "single"**
I searched both files for NAT and `nat_mode`. Every other mention describes the default or the run-window process, not the current state, so none contradicts it:
- README:20 (network module description), README:72 (prod uses a NAT per AZ)
- README:92 (cost table, "Course default: off; enable only for run windows"), README:99-104 (windowed cost model)
- README:120 (NAT window via `nat_mode`), README:157 (decision c, "off by default ... on only for run windows")
- README:216-220 (API cost note)
- main.tf: only lines 2-3 mention NAT; line 59 just passes `local.s.nat_mode` through.

**3. No unsupported claims in the new text**
The new text claims nothing the code does not support. The rest of main.tf lines 1-7 (no Neptune by default, no interface endpoints, transient EMR, API off by default, budget on) matches tfvars lines 92, 47, 112, 59 and 28.

**Finding (minor, older than this follow-up, not blocking)**
- `infra/terraform/README.md:76-78`: it says "`neptune.engine_version` is set to `VERIFY-ME` in both tfvars on purpose. Validation fails as soon as Neptune is enabled." The actual values are `"1.4.8.1"` in `course.tfvars:93` and `prod.tfvars:59`. Someone following the README would expect enabling Neptune to fail validation, but it would not. The safeguard the README describes does not exist. Owner: infra-engineer.

**What I could not verify**
- I have no shell or git access, so I could not see the actual diff against HEAD. I could not prove that nothing else changed in `README.md`, `main.tf` or `course.tfvars`; I could only confirm that the lines I read match the claimed new text and that the rest is consistent.
- The git status snapshot shows all three files modified, which fits the WO-15-R01 tfvars change plus this follow-up.
- Whether README:76-78 was stale before Phase 15 is unknown; it falls outside this diff.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-15-R01R (Phase 15, L14) re-review of WO-15-R01 follow-up 1
VERDICT: APPROVE
FINDINGS:
  - [minor] infra/terraform/README.md:76 - a reader enables Neptune expecting validation to stop on VERIFY-ME, but course.tfvars:93 and prod.tfvars:59 both set "1.4.8.1" - stale doc claim, the described safeguard does not exist; older than this follow-up and not blocking - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Both prior findings fixed (README.md:66-68, main.tf:2-3) and consistent with course.tfvars:34-46 (nat_mode = "single" at line 46). No remaining "no NAT" or nat_mode statement in either file contradicts the current state; all other mentions describe the default or the run-window process.
ASSUMPTIONS: The orchestrator's claimed diff is the only follow-up change; I checked it against file contents, not against git.
RISKS: I could not confirm no other edits without git diff. README:76-78 Neptune engine-version claim is stale. After the Phase 15 window closes, README:67-68 and main.tf:2-3 must be updated along with nat_mode = "none" or they will become stale in turn.
MANUAL ACTION REQUIRED: The human may confirm with git diff that only the quoted lines changed in README.md and main.tf.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Orchestrator routes the minor README:76 finding to infra-engineer (optional); human gate for Phase 15.
```

## Human decision (follow-up 2)

Fix `infra/terraform/README.md:76-78` so it no longer says `neptune.engine_version` is
`VERIFY-ME`, since both tfvars files have used `1.4.8.1` since `f7f9a33`. Keep the record in this
same repair file.

## WO-15-R01 follow-up 2 (infra-engineer, Neptune engine version line), verbatim

I fixed the stale Neptune statement at `infra/terraform/README.md:76-78`. Nothing else in the README makes the same claim, and `terraform fmt -check -recursive` passed (exit 0).

Facts checked before the edit:
- `course.tfvars:93` and `prod.tfvars:59` both set `engine_version = "1.4.8.1"`. `git show f7f9a33 --stat` shows only those two tfvars lines changed, in "Phase 12: set verified Neptune engine version 1.4.8.1".
- A validation still exists, but it only checks the format. In `modules/neptune/variables.tf:12-15` the condition is `can(regex("^1\\.[0-9]+\\.[0-9]+\\.[0-9]+$", var.engine_version))`.
- The neptune module is instantiated only when `var.neptune.enabled` is true (`count = var.neptune.enabled ? 1 : 0` in `modules/stack/main.tf`, line 198 by my count of the excerpt). So the check runs only when Neptune is enabled, and nothing checks that the version actually exists. The new text says exactly this.
- `modules/stack/variables.tf:332` declares `engine_version` as a plain `string` with no extra check of its own.

Other matches in README.md:
- After the edit, no line contains `VERIFY-ME`.
- Lines 76 and 79 are the rewritten paragraph.
- Line 247 says "variable is left unset on purpose". That is about `storage-loader.neptune.load-role-arn` when `neptune.enabled = false`, not the engine version. It is a different claim, so I left it alone.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-15-R01 follow-up 2 (Phase 15 repair 01, L15): fix the stale VERIFY-ME claim at infra/terraform/README.md:76-78
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\README.md (lines 76-79 only in this follow-up)
COMMANDS RUN:
  - Grep "VERIFY-ME|engine_version" across infra/
  - sed reads of modules/neptune/variables.tf, modules/stack/main.tf, modules/stack/variables.tf, README.md:243-250
  - git log --oneline -1 f7f9a33; git show f7f9a33 --stat
  - git diff -- infra/terraform/README.md
  - grep -n -i "VERIFY-ME\|engine.version\|unset" infra/terraform/README.md
  - wsl: cd infra/terraform && terraform fmt -check -recursive
TEST RESULTS: not applicable (documentation-only change, no source or tests touched)
VALIDATION RESULTS:
  fmt: terraform fmt -check -recursive printed nothing; observed "exit=0"
  validate: not run. Not needed: the change is README-only, no .tf or .tfvars file changed.
  plan: not run (not authorized by the work order; no AWS calls made)
  bash -n: not applicable (no scripts changed)
  security scan: not run (no Terraform changed)

  Full observed `git diff -- infra/terraform/README.md`:
  ----
  diff --git a/infra/terraform/README.md b/infra/terraform/README.md
  index 5d162b9..2eec4e0 100644
  --- a/infra/terraform/README.md
  +++ b/infra/terraform/README.md
  @@ -63,7 +63,9 @@ The environments differ only in their tfvars.
   | `TF_VAR_alert_email_addresses`, `TF_VAR_deployer_trusted_principal_arns` | human shell | optional |
   | `TF_VAR_phase8_import` | human shell (course) | see the Phase 8 import plan |
   
  -`course` (ephemeral) has no NAT by default (`nat_mode = "none"`) and uses gateway endpoints only.
  +`course` (ephemeral) uses gateway endpoints only. Between bounded run windows it has no NAT
  +(`nat_mode = "none"`). `course.tfvars` currently sets `nat_mode = "single"` (one NAT gateway) for
  +the Phase 15 EMR run window; each change goes through plan.sh, human approval, and deploy.sh.
   Neptune is off by default (`neptune.enabled = false`). EMR is transient, through Step Functions.
   The budget is 25 USD with alerts at 50, 80, and 100 percent, and logs are kept 14 days.
   
  @@ -71,9 +73,10 @@ The budget is 25 USD with alerts at 50, 80, and 100 percent, and logs are kept 1
   to 8 NCU with one reader and 7-day backups, and 90-day logs. Deletion protection is always on, and
   the API is HTTPS only.
   
  -`neptune.engine_version` is set to `VERIFY-ME` in both tfvars on purpose. Validation fails as soon
  -as Neptune is enabled, until the human sets a real engine version. The read-only
  -`aws neptune describe-db-engine-versions --engine neptune` lists the available versions.
  +Both tfvars set the verified `neptune.engine_version = "1.4.8.1"` (commit f7f9a33). The neptune
  +module checks only the format (`1.N.N.N`), and only when Neptune is enabled; it does not check that
  +the version exists. Before changing it, list the available versions with the read-only
  +`aws neptune describe-db-engine-versions --engine neptune`.
   
   ## Cost (course bound: 25 USD)
   
  ----
  Hunk 1 (@@ -63,7 +63,9 @@, the NAT text) is the earlier follow-up 1 change.
  Hunk 2 (@@ -71,9 +73,10 @@, the Neptune engine version text) is NEW in this follow-up.

ASSUMPTIONS: "Verified" means the version the human verified and committed in f7f9a33 (commit subject "set verified Neptune engine version 1.4.8.1"). I made no AWS call to re-check that the version exists.
RISKS: Low. Documentation only. The README now says plainly that Terraform checks only the format of the version, so a typo such as 1.4.9.9 would pass validation and fail only at apply.
MANUAL ACTION REQUIRED: Human reviews the diff. The human commits the accepted phase.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer re-review of infra/terraform/README.md (WO-15-R01R), then the human gate
```

## WO-15-R01R second re-review (code-reviewer), verbatim

WO-15-R01R second re-review: APPROVE. The earlier minor finding (README:76-78 saying the engine version was "VERIFY-ME") is fixed, and every checkable claim in the new text matches the code. I have no new findings.

**1. The finding is resolved.**
- `C:\Users\majee\scholarchain-cloud\infra\terraform\environments\course\course.tfvars:93` sets `engine_version = "1.4.8.1"`.
- `C:\Users\majee\scholarchain-cloud\infra\terraform\environments\prod\prod.tfvars:59` sets `engine_version = "1.4.8.1"`.
- No file under `infra/` contains "VERIFY-ME" (case-insensitive search).

**2. Each claim in the new README text (`C:\Users\majee\scholarchain-cloud\infra\terraform\README.md:76-79`) checked against the code.**
- **"checks only the format (`1.N.N.N`)":** supported. `C:\Users\majee\scholarchain-cloud\infra\terraform\modules\neptune\variables.tf:12-15` is the only validation on the version. It is a regex, `^1\.[0-9]+\.[0-9]+\.[0-9]+$`.
- **"only when Neptune is enabled":** supported.
  - `modules/stack/main.tf:198` creates the module with `count = var.neptune.enabled ? 1 : 0`. With count 0, the module's variable validation never runs.
  - `modules/stack/variables.tf:328-340` declares `engine_version = string` with no validation block.
  - Across `infra/`, `engine_version` appears only in the two tfvars, neptune `main.tf:25,113`, neptune `variables.tf:8-14`, stack `main.tf:202` and stack `variables.tf:332`. Nothing outside the neptune module validates the version on its own.
  - Minor nuance, not a defect: neptune `main.tf:25` builds the parameter group family from the version (`split`/`slice`). That code also only runs when the module exists.
- **"does not check that the version exists":** supported. There is no data source or lookup on the version anywhere, only the regex.
- **"verified" and "(commit f7f9a33)":** I cannot confirm these. I have no git or AWS access, so I cannot check that commit f7f9a33 introduced 1.4.8.1. I also cannot check that 1.4.8.1 is an available Neptune engine version.

**3. No other stale claim in the README.**
- A case-insensitive search for "engine version", "engine_version", "describe-db-engine" and "VERIFY" in the infra/terraform markdown files finds only lines 76 and 79.
- Line 247 ("left unset on purpose") is part of the Phase 13 residual at lines 245-249. Its subject is `storage-loader.neptune.load-role-arn`, not the engine version. That matches what infra-engineer said.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-15-R01R second re-review (Phase 15, L14)
VERDICT: APPROVE
FINDINGS:
  - none
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Both tfvars set engine_version = "1.4.8.1" (course.tfvars:93, prod.tfvars:59). The only engine_version validation is the format regex at modules/neptune/variables.tf:12-15, inside a module with count = var.neptune.enabled ? 1 : 0 (modules/stack/main.tf:198). Stack variables.tf:328-340 has no validation on engine_version. No existence check exists. No VERIFY-ME anywhere under infra/. README:247 concerns storage-loader.neptune.load-role-arn.
ASSUMPTIONS: The orchestrator's statement that the README hunk is the only new change is accepted. I reviewed the current file contents, not a git diff.
RISKS: "verified" and "(commit f7f9a33)" in README:76 are not confirmed here. I cannot run git or AWS. Whether 1.4.8.1 is a real, available Neptune version will only be tested at plan or apply time with Neptune enabled.
MANUAL ACTION REQUIRED: Optionally, the human runs git show f7f9a33 to confirm the commit reference.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: Human gate for phase 15 (docs/agent-runs/phase-15/human-gate.md)
```

## Final finding status

| ID | Status |
|---|---|
| No NAT egress for the EMR app subnet | RESOLVED in code (`nat_mode = "single"`). Not yet confirmed by a plan or a live apply. |
| Review minor 1: `infra/terraform/README.md:66` says course has no NAT | RESOLVED (follow-up 1, re-review APPROVE). |
| Review minor 2: `environments/course/main.tf:2` header says no NAT by default | RESOLVED (follow-up 1, re-review APPROVE). |
| Re-review minor: `infra/terraform/README.md:76-78` still says `neptune.engine_version` is `VERIFY-ME` (actual `"1.4.8.1"` since `f7f9a33`) | RESOLVED (follow-up 2, second re-review APPROVE, no new findings). |
| Risk: EMR node security groups declare only 443 egress | OPEN, risk note, existing code, not in this diff. Look here first if nodes cannot reach each other. |
| Risk: README:67-68 and `course/main.tf:2-3` say NAT is "currently on" | OPEN. They must be reverted together with `nat_mode = "none"` when the window closes. |

## Orchestrator notes

- The orchestrator saw the diff (`git diff`) and the tree state (only
  `infra/terraform/environments/course/course.tfvars` modified, plus this file). The orchestrator
  did not observe infra-engineer's fmt, validate, or tfsec output directly.
- After follow-up 1, the orchestrator ran `git status --short` and `git diff`. The modified files are
  `infra/terraform/README.md`, `infra/terraform/environments/course/course.tfvars`, and
  `infra/terraform/environments/course/main.tf`, plus this untracked folder. The README and
  `main.tf` diffs match the follow-up 1 diff above line for line. That covers the reviewer's "could
  not verify without git diff" point. The orchestrator did not observe the follow-up's fmt or
  validate output directly.
- After follow-up 2, the orchestrator ran `git status --short` and `git diff`. The same three files
  are modified. The only new hunk in `infra/terraform/README.md` is `@@ -71,9 +73,10 @@`, which
  matches the follow-up 2 diff above. The orchestrator also read
  `modules/neptune/variables.tf:10-15` (the format-only regex) and `modules/stack/main.tf:198`
  (`count = var.neptune.enabled ? 1 : 0`). Earlier in this session it had run `git show f7f9a33`,
  whose diff changes `engine_version` from `"VERIFY-ME"` to `"1.4.8.1"` in `course.tfvars` and
  `prod.tfvars`. That confirms the commit reference the reviewer could not check. No agent checked
  against AWS whether 1.4.8.1 is an available Neptune version. The orchestrator did not observe the
  follow-up's fmt output directly.
- The aws-api and aws-docs MCP servers failed to connect in this session. No agent could confirm
  that `subnet-0d30c5a3b9f73124f` is `aws_subnet.app[0]`, or check AWS documentation.
- The reviewer notes that the cluster defines only one bootstrap action (`max-lifetime-halt`), so
  the "second bootstrap action" in the Phase 14 failure is either EMR-internal or misnamed.
- The final Phase 14 course plan (`442c4bd5...`, `8eb047f`) is stale for course once this change is
  committed.

## Status

Ready for the human to do four things:

1. Review and commit this repair: `course.tfvars`, `README.md`, `course/main.tf`, and this file
   (`deploy.sh` refuses a dirty tree).
2. Authorize a fresh `bash scripts/plan.sh course`.
3. Check the plan: add 4, change 0, destroy 0, `high_cost_creates=1`, no IAM or security group
   changes, and the NAT in `public[0]`, in the same AZ as `subnet-0d30c5a3b9f73124f`.
4. Record the new checksum and the NAT cost window in the Phase 15 `human-gate.md`, then apply
   through `deploy-engineer`.
