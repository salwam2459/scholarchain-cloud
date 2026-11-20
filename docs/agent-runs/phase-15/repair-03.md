# Phase 15 repair 03: EMR intra-cluster egress (corrects repair 02)

Assembled by the orchestrator on the human's explicit instruction. Agent reports are verbatim.

## Baseline

- HEAD: `4464671`. Repair 02 (`docs/agent-runs/phase-15/repair-02.md`) was never committed,
  planned, or applied. Its four ingress rules existed only in the working tree.

## Reason for the correction

- Repair 02 added four all-protocol security-group-to-security-group ingress rules, based on the
  premise that EMR adds no rules to groups the module creates itself.
- The repair 02 records already questioned that premise:
  - The infra-engineer report (RISKS 1 to 3) said the ingress rules alone are not enough, because
    the only egress on primary and core is `nodes_https` (TCP 443 to 0.0.0.0/0). It also said EMR
    may add its own rules, which could make apply fail with `InvalidPermission.Duplicate`.
  - The code-reviewer verdict was REQUEST_CHANGES. Its major finding was that core egress drops a
    core-to-primary connection (for example 8020) even with the new ingress. Its minor finding was
    that the 8443/9443 service-access path is open on one side only.
- The human then checked the deployed security groups live. This is human evidence, and no agent
  verified it:
  - EMR already adds full TCP, UDP, and ICMP ingress between primary and core, on both groups and
    from each group to itself.
  - EMR also adds TCP 8443 from service access into both groups.
  - Both groups have exactly one outbound rule, TCP 443 to 0.0.0.0/0.
  - So EMR does add ingress to these custom-created managed groups, and the real gap is egress.
- The human's required fix:
  - Revert the four repair 02 ingress rules.
  - Add security-group-to-security-group egress mirroring the live ingress: TCP and UDP 0-65535 for
    primary to core, core to primary, core to core, and primary to primary.
  - Add primary to service access egress on TCP 9443.
  - Rewrite the comments.
  - ICMP egress was not requested, so egress is intentionally narrower than the live ingress.
- Owner: `infra-engineer` (L15). Review: `code-reviewer` (L14), which must specifically check that
  every new rule is security group to security group and no broader than the live ingress.

## Fix (WO-15-R03, infra-engineer)

Diff against HEAD (from `git diff`, as observed by the orchestrator). `git status --short` shows
` M infra/terraform/modules/emr/main.tf` and `?? docs/agent-runs/phase-15/repair-02.md`; diffstat
`1 file changed, 62 insertions(+), 2 deletions(-)`. The orchestrator searched the added lines for
`cidr`, `prefix_list`, `ingress_rule`, `"-1"`, and `icmp` and found no match.

```diff
diff --git a/infra/terraform/modules/emr/main.tf b/infra/terraform/modules/emr/main.tf
index 331fa5b..a15ba5e 100644
--- a/infra/terraform/modules/emr/main.tf
+++ b/infra/terraform/modules/emr/main.tf
@@ -65,8 +65,59 @@ resource "aws_security_group" "service_access" {
   tags                   = merge(local.emr_tag, { Name = "${local.name}-service-access", component = "emr" })
 }
 
-# EMR adds its own intra-cluster rules to the managed groups. These are the rules EMR requires
-# for private subnets (9443 from the primary to the service access group and back to 8443).
+# Intra-cluster traffic. EMR adds ingress rules to these groups automatically when a cluster
+# launches with them as emr_managed_master_security_group and emr_managed_slave_security_group:
+# full TCP, UDP, and ICMP between primary and core (and each group to itself), plus TCP 8443 from
+# the service access group into both. That ingress is not in this module and must not be
+# duplicated here. EMR never adds egress, so every outbound rule the cluster needs is declared
+# below (security group to security group only, TCP and UDP 0-65535).
+locals {
+  emr_intra_cluster_pairs = {
+    primary_to_core = {
+      from        = aws_security_group.primary.id
+      to          = aws_security_group.core.id
+      description = "primary to core and task nodes"
+    }
+    core_to_primary = {
+      from        = aws_security_group.core.id
+      to          = aws_security_group.primary.id
+      description = "core and task nodes to primary"
+    }
+    core_to_core = {
+      from        = aws_security_group.core.id
+      to          = aws_security_group.core.id
+      description = "core and task nodes to each other"
+    }
+    primary_to_primary = {
+      from        = aws_security_group.primary.id
+      to          = aws_security_group.primary.id
+      description = "primary to itself"
+    }
+  }
+  # One rule per (protocol, pair); keys are <pair>_<protocol>, for example primary_to_core_tcp.
+  emr_intra_cluster_egress = merge([
+    for protocol in ["tcp", "udp"] : {
+      for pair, rule in local.emr_intra_cluster_pairs :
+      "${pair}_${protocol}" => merge(rule, { protocol = protocol })
+    }
+  ]...)
+}
+
+resource "aws_vpc_security_group_egress_rule" "intra_cluster" {
+  for_each                     = local.emr_intra_cluster_egress
+  security_group_id            = each.value.from
+  description                  = "EMR intra-cluster egress: ${each.value.description} (${upper(each.value.protocol)} 0-65535)"
+  referenced_security_group_id = each.value.to
+  from_port                    = 0
+  to_port                      = 65535
+  ip_protocol                  = each.value.protocol
+}
+
+# Service access for clusters in private subnets. This module declares: 9443 ingress on the
+# service access group from the primary (service_access_from_primary), 9443 egress from the
+# primary to the service access group (primary_to_service_access), and 8443 egress from the
+# service access group to the primary and core nodes (service_access_to). EMR adds the matching
+# 8443 ingress on the primary and core groups itself.
 resource "aws_vpc_security_group_ingress_rule" "service_access_from_primary" {
   security_group_id            = aws_security_group.service_access.id
   description                  = "EMR service access 9443 from the primary node"
@@ -76,6 +127,15 @@ resource "aws_vpc_security_group_ingress_rule" "service_access_from_primary" {
   ip_protocol                  = "tcp"
 }
 
+resource "aws_vpc_security_group_egress_rule" "primary_to_service_access" {
+  security_group_id            = aws_security_group.primary.id
+  description                  = "EMR primary 9443 egress to the service access group"
+  referenced_security_group_id = aws_security_group.service_access.id
+  from_port                    = 9443
+  to_port                      = 9443
+  ip_protocol                  = "tcp"
+}
+
 resource "aws_vpc_security_group_egress_rule" "service_access_to" {
   for_each = {
     primary = aws_security_group.primary.id
```

## WO-15-R03 report (infra-engineer), verbatim

I made the WO-15-R03 change in `C:\Users\majee\scholarchain-cloud\infra\terraform\modules\emr\main.tf`. The four all-protocol ingress rules from repair 02 are gone, nine security-group-to-security-group egress rules replace them, and fmt and validate pass for all three directories. No plan was run, so there are no add/change/destroy counts or plan checksum yet.

**What changed (A, B, C):**
- **A. Revert:** `primary_from_core`, `core_from_primary`, `core_from_core` and `primary_from_primary` are removed. The diff against HEAD has no ingress additions.
- **B1–B5. Intra-cluster egress:** one resource, `aws_vpc_security_group_egress_rule.intra_cluster`, with `for_each` over a local built from 4 pairs × tcp/udp, giving 8 rules. All use ports 0–65535 and `referenced_security_group_id`.
  - Keys are `primary_to_core_tcp`, `core_to_primary_tcp`, `core_to_core_tcp`, `primary_to_primary_tcp` and the same four with `_udp`.
  - Each rule has its own description, for example "EMR intra-cluster egress: primary to core and task nodes (TCP 0-65535)".
  - There is no `cidr_ipv4`, `cidr_ipv6`, `prefix_list_id`, ICMP or `-1`.
- **B6. Service access egress:** new `aws_vpc_security_group_egress_rule.primary_to_service_access`, TCP 9443 from primary to service access.
- **C. Comments:** both comment blocks are rewritten as specified. The first says EMR adds the ingress (TCP/UDP/ICMP between the nodes and 8443 from service access) but never adds egress. The second lists the three service-access rules this module declares and says EMR adds the 8443 ingress on the nodes.
- `nodes_https`, `service_access_from_primary`, `service_access_to`, `endpoints_from_emr` and everything else are unchanged.

**Exact `git diff HEAD`:** (identical to the diff in the Fix section above; not repeated here)

**Observed validation output** (Terraform v1.17.2 in WSL, run on a clean copy at `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\9684baf2-e26d-49d7-bfaf-4d9291a01719\scratchpad\tfcopy\infra\terraform` with 0 `.terraform` directories):
```
== fmt
fmt rc=0
fmt-check rc=0
== modules/emr
init-ok
Success! The configuration is valid.

== environments/course
init-ok
Success! The configuration is valid.

== environments/prod
init-ok
Success! The configuration is valid.
```
The background run exited with code 0. Running `diff -r` between the repo and the copy (ignoring `.terraform` and lock files) printed "no fmt changes vs repo", so fmt changed nothing. `git status --short` shows only ` M infra/terraform/modules/emr/main.tf` and the existing `?? docs/agent-runs/phase-15/repair-02.md`, so committed lock files are untouched.

**Expected plan effect (not yet checked):** 9 egress rules to add and the 4 repair-02 ingress rules no longer present. Repair 02 was never committed or applied, so nothing should be destroyed. There should be no stateful replacements. This is a security-group change that needs human review.

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-15-R03 (Phase 15 repair 03, corrects WO-15-R02)
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\emr\main.tf
COMMANDS RUN: git diff HEAD; copied infra/terraform without .terraform to the scratchpad (tar --exclude); in WSL: terraform fmt -recursive, terraform fmt -check -recursive, then terraform init -backend=false -input=false and terraform validate for modules/emr, environments/course, environments/prod; diff -r repo vs copy; git status --short
TEST RESULTS: not applicable (Terraform-only change; no sbt sources touched)
VALIDATION RESULTS: fmt PASS (rc=0, no changes) / validate PASS for modules/emr, environments/course, environments/prod / plan NOT RUN (not authorized by work order; no add/change/destroy counts) / bash -n NOT APPLICABLE (no scripts changed) / security scan NOT RUN (not requested in this work order)
ASSUMPTIONS: The human's live check is accurate: EMR adds intra-cluster TCP/UDP/ICMP ingress and 8443 ingress from service access to these groups, and adds no egress. Repair 02 was never applied, so dropping its four ingress rules removes nothing deployed.
RISKS: (1) Without ICMP egress (excluded as instructed), EMR's ICMP ingress cannot be answered by outbound ICMP from a peer node; path-MTU discovery or ping between nodes may be affected. (2) The 0-65535 TCP/UDP egress is broad but limited to the cluster's own groups. (3) The fix only takes effect after the human-approved plan and apply; unverified until a plan shows 9 adds and 0 destroys.
MANUAL ACTION REQUIRED: Human reviews this security-group change; authorize a plan (scripts/plan.sh course) in a follow-up work order, then approve the plan checksum before deploy-engineer applies. The human commits the accepted change.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer review of the diff; then a plan authorized by the human (infra-engineer), human approval of the plan checksum (L16), and apply through deploy-engineer via scripts/deploy.sh (L17).
```

## WO-15-R03R review (code-reviewer), verbatim

**WO-15-R03R review: APPROVE, with one minor comment finding**

The change does what the work order says. All 9 new egress rules go from one cluster security group to another, and none is wider than the ingress the human saw live. The four repair-02 ingress rules are gone and nothing else changed. The one finding is about wording in a comment, not the rules.

I could not run `git diff`. I rebuilt HEAD from the diff quoted in `docs/agent-runs/phase-15/repair-02.md:37-85`. I also cannot see the live AWS state; anything about live rules below rests on the human's description.

**Check 1: every new rule is group to group and mirrors live ingress — PASS** (`infra/terraform/modules/emr/main.tf:74-114, 130-137`)

How the expression expands:
- `merge([ for protocol in ["tcp","udp"] : { for pair, rule in local.emr_intra_cluster_pairs : "${pair}_${protocol}" => merge(rule, {protocol = protocol}) } ]...)` builds a list of two maps with four keys each.
- The `_tcp` and `_udp` suffixes keep the two maps from overlapping, so merging them gives exactly 8 keys.

| Key | `security_group_id` (from) | `referenced_security_group_id` (to) | Protocol | Ports | Mirrors this live ingress |
|---|---|---|---|---|---|
| `primary_to_core_tcp` | primary | core | tcp | 0-65535 | core ingress TCP from primary |
| `primary_to_core_udp` | primary | core | udp | 0-65535 | core ingress UDP from primary |
| `core_to_primary_tcp` | core | primary | tcp | 0-65535 | primary ingress TCP from core |
| `core_to_primary_udp` | core | primary | udp | 0-65535 | primary ingress UDP from core |
| `core_to_core_tcp` | core | core | tcp | 0-65535 | core ingress TCP from itself |
| `core_to_core_udp` | core | core | udp | 0-65535 | core ingress UDP from itself |
| `primary_to_primary_tcp` | primary | primary | tcp | 0-65535 | primary ingress TCP from itself |
| `primary_to_primary_udp` | primary | primary | udp | 0-65535 | primary ingress UDP from itself |

- The from and to values (lines 77-93) are only `aws_security_group.primary.id` or `aws_security_group.core.id`.
- `intra_cluster` (lines 106-114) sets only `security_group_id`, `referenced_security_group_id`, ports 0/65535 and `ip_protocol` (tcp or udp).
- No rule has `cidr_ipv4`, `cidr_ipv6`, `prefix_list_id`, ICMP or `-1`.
- ICMP is left out, so the egress is narrower than the live ingress, never wider. Reply traffic needs no rule because security groups are stateful.
- `primary_to_service_access` (lines 130-137) goes from primary to service access on TCP 9443. It is the egress twin of `service_access_from_primary` (lines 121-128: service access accepts TCP 9443 from primary). It also has no CIDR or prefix list.
- A search of all `*.tf` files under `infra/terraform` found no other rules touching the EMR groups apart from the ones already in the module (`nodes_https`, `service_access_to`, `endpoints_from_emr`).

**Check 2: repair-02 rules removed, nothing else changed — PASS**
- No match anywhere under `infra/terraform` for `primary_from_core`, `core_from_primary`, `core_from_core` or `primary_from_primary`, and nothing points at them (no `depends_on`, `moved` or `removed` block refers to them).
- Line-shift check against HEAD:
  - `service_access_from_primary` moved from 70 to 121. That is +51: lines 68-120 replace the old 2-line comment at 68-69.
  - `service_access_to` moved from 79 to 139 and `nodes_https` from 93 to 153. That is +60, the +51 plus the 9 lines of `primary_to_service_access` with its blank line.
  - The cluster's security group lines are at 407-409. Repair-02's 379-381 minus its 32-line insertion is 347, and 347 + 60 = 407.
- The existing rules are not widened:
  - `service_access_to` is TCP 8443.
  - `nodes_https` is TCP 443 to 0.0.0.0/0.
  - `endpoints_from_emr` is TCP 443.
  - `service_access_from_primary` is TCP 9443.

**Check 3: comment accuracy**
- Lines 68-72 (EMR adds full TCP, UDP and ICMP ingress between primary and core and to each group itself, plus 8443 from service access) match the human's live evidence as relayed. I cannot check live state myself.
- Lines 116-120 match the code exactly.
- Lines 72-73 are inaccurate in two ways. This is the minor finding below.

**Check 4: Terraform correctness — PASS**
- The `for_each` keys are fixed strings built from literal pair names and protocol literals, so they are always known at plan time.
- The security group IDs appear only as values, so an unknown ID at plan time would not break `for_each`. Here the groups already exist anyway.
- Every value has the same object type (`from`, `to`, `description`, `protocol`), so the expression yields a map that `for_each` accepts.
- The descriptions use only characters AWS allows in rule descriptions (letters, spaces, `:`, `(`, `)`, `-`) and are well under 255 characters.
- `aws_security_group` has no inline `ingress` or `egress` blocks, so the rules EMR added outside Terraform do not show as drift.
- Expected plan effect for this file: 8 `intra_cluster` adds plus 1 `primary_to_service_access` add, which is 9 adds, 0 changes and 0 destroys. This assumes the deployed state equals HEAD, since repair-02 was never applied.

**Check 5: ownership — PASS.** `infra/**` belongs to infra-engineer, and this is the only modified file.

**Finding**
- **[minor] `infra/terraform/modules/emr/main.tf:72-73`.** Two problems with this comment:
  - It says "every outbound rule the cluster needs is declared below (security group to security group only, TCP and UDP 0-65535)". But the rules below it include `nodes_https` (a CIDR rule, 0.0.0.0/0 on TCP 443, lines 153-164) and `primary_to_service_access` (TCP 9443 only, lines 130-137). A reader auditing the CIDR exposure could wrongly conclude the EMR groups have no CIDR egress at all.
  - "EMR never adds egress" is stated as a general fact. The evidence is one live look at one cluster.
  - Impact: documentation only, no security effect. Owner: infra-engineer. It could be fixed on the next pass and need not block this one.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-15-R03R (Phase 15 repair 03 review, L14)
VERDICT: APPROVE
FINDINGS:
  - [minor] infra/terraform/modules/emr/main.tf:72-73 - comment says every outbound rule "declared below" is "security group to security group only, TCP and UDP 0-65535", but nodes_https below (153-164) is cidr_ipv4 0.0.0.0/0 tcp 443 and primary_to_service_access (130-137) is tcp 9443 only; "EMR never adds egress" generalizes one live observation - a reader auditing CIDR exposure could wrongly conclude the EMR groups have no CIDR egress; documentation only, no security effect - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Check 1 PASS (8 for_each keys hand-expanded as listed; all SG-to-SG with primary/core ids only; tcp/udp 0-65535; no CIDR, prefix list, ICMP or -1; each the egress mirror of the described live ingress; 9443 rule mirrors service_access_from_primary 121-128). Check 2 PASS (repair-02 resources absent from the tree; line shifts +51/+60 consistent with HEAD as quoted in repair-02.md; existing rules unchanged). Check 3: lines 68-72 and 116-120 accurate against the code and the human's relayed evidence (live state not verifiable by me); lines 72-73 minor inaccuracy. Check 4 PASS (static keys, unique, uniform value type; expected 9 adds, 0 changes, 0 destroys for this file against HEAD state). Check 5 PASS.
ASSUMPTIONS: HEAD matches the diff quoted in docs/agent-runs/phase-15/repair-02.md; deployed state equals HEAD; the human's live security group description is accurate.
RISKS: (1) If the aws_emr_cluster from the failed 0bb9f63 run is still in state (failed or tainted), the course plan may show cluster replacement or destruction unrelated to this diff; check the plan's destroy count separately. (2) Whether these egress rules are enough for bootstrap is a hypothesis; only a cluster run proves it.
MANUAL ACTION REQUIRED: Human reviews the plan (security change: new SG-to-SG egress) and confirms 9 adds and 0 destroys in the emr module.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: infra-engineer plan (bash scripts/plan.sh course) when authorized, optionally fixing the comment at main.tf:72-73; L16 human plan approval; deploy-engineer.
```

Orchestrator note on the review: the reviewer could not run `git diff`. The orchestrator ran it
directly (see the Fix section). It confirms that `main.tf` is the only modified source file and that
no added line contains a CIDR, prefix list, ingress rule, `-1`, or ICMP.

## Status

- Ready for the human to replan. Review verdict: APPROVE, with one minor finding about comment
  wording (`main.tf:72-73`). It has no security effect and is left open for the human to decide.
- fmt and validate pass for `modules/emr`, `environments/course`, and `environments/prod`.
- What the plan should show (an expectation, not observed plan output): 9 adds, 0 changes, and 0
  destroys in the emr module. Check the overall destroy and replace count separately, in case the
  failed cluster from `0bb9f63` is still in state.
- Open points:
  1. The live security group state is the human's evidence. No agent verified it.
  2. ICMP egress is intentionally not declared.
  3. Only a cluster run will prove that these rules fix the bootstrap failure.
- No plan was run.

## Comment fix (WO-15-R03a, infra-engineer)

The human requested two wording fixes to the `main.tf:72-73` comment before committing. They
respond to the minor finding in WO-15-R03R.
1. The comment now describes only the `intra_cluster` egress rules it is attached to, and notes
   that other outbound rules such as `nodes_https` (0.0.0.0/0 on TCP 443) are declared separately.
2. "EMR never adds egress" now reads as an observation from the Phase 15 live check, not as a
   documented AWS guarantee.

The orchestrator compared the `git diff` before and after this fix. Only the comment lines changed:

```diff
-# duplicated here. EMR never adds egress, so every outbound rule the cluster needs is declared
-# below (security group to security group only, TCP and UDP 0-65535).
+# duplicated here. The Phase 15 live check of the deployed security groups found no egress beyond
+# this module's own rules (an observation, not a documented AWS guarantee), so the intra-cluster
+# egress is declared here by the intra_cluster rules below: security group to security group
+# only, TCP and UDP 0-65535, between primary and core and each group to itself. Other outbound
+# rules, such as nodes_https, are declared separately.
```

Validation reported by infra-engineer (Terraform v1.17.2 in WSL, clean filtered copy):
`fmt -check -recursive` rc=0, and `fmt`, `init -backend=false`, and `validate` rc=0 with "Success!
The configuration is valid." for `modules/emr`, `environments/course`, and `environments/prod`.
The agent's first `tar` copy attempt was blocked by guard-dangerous `[SECRET-READ]`. It was not
retried. The copy used only `*.tf`, lock, `*.tftpl`, `*.json`, and `*.sh` files. No state, plan, or
tfvars files were read. The code review was not re-run, because only comments changed.

Committed and pushed on the human's explicit instruction, together with `repair-02.md` and this
file.

Confirmed live. Cluster j-01628762B8R26LYYOMQM reached WAITING, Cluster ready to run steps, with all three instances RUNNING, primary and both core nodes. This is the first cluster in phase 15 that bootstrapped successfully. The egress fix is confirmed as the resolution to the bootstrap timeout.
