# Phase 15 repair 02: EMR intra-cluster security group rules

Assembled by the orchestrator on the human's explicit instruction. Agent reports are verbatim.

## Baseline

- HEAD at the start of this repair: `4464671` (approval of the plan to turn on the EMR cluster for
  the Phase 15 Experiment A test). The working tree was clean.
- Repair 01 (NAT egress, `nat_mode = "single"`) was applied. In the Phase 15 Experiment A test
  cluster that followed, the primary node fully came up and the core and task nodes never logged
  anything, and bootstrap timed out again.

## Finding

Source: the human's Phase 15 work order (confirmed root cause).

- `infra/terraform/modules/emr/main.tf` creates its own primary and core security groups and passes
  them as `emr_managed_master_security_group` and `emr_managed_slave_security_group`.
- The human's root cause: when you supply your own groups this way, AWS does not add rules to them
  automatically. That happens only when EMR creates its own default groups.
- The module has only service access rules, HTTPS egress, and the VPC endpoint rules. It has no
  rules letting primary and core reach each other, or core reach itself.
- Required fix: four `aws_vpc_security_group_ingress_rule` resources, all `ip_protocol = "-1"`,
  security group to security group only:
  1. primary from core
  2. core from primary
  3. core from core
  4. primary from primary
- Owner: `infra-engineer` (L15). Review: `code-reviewer` (L14), which must specifically check that
  no new rule is broader than security group to security group.

## Fix (WO-15-R02, infra-engineer)

Diff (from `git diff`, as observed by the orchestrator; `git status --short` shows only
` M infra/terraform/modules/emr/main.tf`):

```diff
diff --git a/infra/terraform/modules/emr/main.tf b/infra/terraform/modules/emr/main.tf
index 331fa5b..75c9ea5 100644
--- a/infra/terraform/modules/emr/main.tf
+++ b/infra/terraform/modules/emr/main.tf
@@ -65,8 +65,40 @@ resource "aws_security_group" "service_access" {
   tags                   = merge(local.emr_tag, { Name = "${local.name}-service-access", component = "emr" })
 }
 
-# EMR adds its own intra-cluster rules to the managed groups. These are the rules EMR requires
-# for private subnets (9443 from the primary to the service access group and back to 8443).
+# Intra-cluster ingress. EMR does NOT add intra-cluster rules to managed groups that Terraform
+# creates and passes in as emr_managed_master_security_group and emr_managed_slave_security_group,
+# so primary and core must be opened to each other and to themselves here (security group to
+# security group only, all protocols). Without these, core nodes cannot reach the primary.
+resource "aws_vpc_security_group_ingress_rule" "primary_from_core" {
+  security_group_id            = aws_security_group.primary.id
+  description                  = "EMR intra-cluster: primary accepts all traffic from core and task nodes"
+  referenced_security_group_id = aws_security_group.core.id
+  ip_protocol                  = "-1"
+}
+
+resource "aws_vpc_security_group_ingress_rule" "core_from_primary" {
+  security_group_id            = aws_security_group.core.id
+  description                  = "EMR intra-cluster: core and task nodes accept all traffic from primary"
+  referenced_security_group_id = aws_security_group.primary.id
+  ip_protocol                  = "-1"
+}
+
+resource "aws_vpc_security_group_ingress_rule" "core_from_core" {
+  security_group_id            = aws_security_group.core.id
+  description                  = "EMR intra-cluster: core and task nodes accept all traffic from each other"
+  referenced_security_group_id = aws_security_group.core.id
+  ip_protocol                  = "-1"
+}
+
+resource "aws_vpc_security_group_ingress_rule" "primary_from_primary" {
+  security_group_id            = aws_security_group.primary.id
+  description                  = "EMR intra-cluster: primary accepts all traffic from itself"
+  referenced_security_group_id = aws_security_group.primary.id
+  ip_protocol                  = "-1"
+}
+
+# Service access rules EMR requires for private subnets (9443 from the primary to the service
+# access group and back to 8443).
 resource "aws_vpc_security_group_ingress_rule" "service_access_from_primary" {
   security_group_id            = aws_security_group.service_access.id
   description                  = "EMR service access 9443 from the primary node"
```

## WO-15-R02 report (infra-engineer), verbatim

WO-15-R02 is done: the four intra-cluster ingress rules are added to `infra/terraform/modules/emr/main.tf`, and fmt and validate pass for the module and both environments. The analysis below finds that **these four rules alone will not let core reach primary or nodes reach each other on Hadoop, YARN or Spark ports.** Egress rules are also needed, and the work order told me not to add them.

### Change
Only `C:\Users\majee\scholarchain-cloud\infra\terraform\modules\emr\main.tf` changed. It is uncommitted. (The exact `git diff` is in the Fix section above.)

The four rules are group-to-group only, with no CIDR or prefix list. No other rules were added. The `service_access_to` egress and the `run_job_flow_parameters` output (outputs.tf lines 51-53) already use the same groups, so this change covers both cluster paths: Step Functions transient and long-running.

### Command output
- **terraform:** not on the Windows PATH, so I ran it through WSL (`/usr/bin/terraform`, `Terraform v1.17.2 on linux_amd64`).
- **fmt (in the repo):** `terraform fmt modules/emr` exited 0 and changed nothing. `terraform fmt -check -recursive modules/emr environments/course environments/prod` exited 0.
- **init and validate (in the repo):**
  - With `-lockfile=readonly` (so the committed lock files stay unchanged), prod init exited 0 and validate printed "Success! The configuration is valid."
  - `modules/emr` init failed because it has no lock file, so its validate also failed.
  - Course init failed with "Error: No valid credential sources found ... no EC2 IMDS role found", most likely from its existing Windows `.terraform` directory. Its validate still printed "Success! The configuration is valid."
- **init and validate (clean copy):** I made a copy without `.terraform` at `C:\Users\majee\AppData\Local\Temp\claude\e292b923b167ee5c\9684baf2-e26d-49d7-bfaf-4d9291a01719\scratchpad\tfcopy\terraform` and ran `terraform init -backend=false` and `terraform validate` there. Each of `modules/emr`, `environments/course` and `environments/prod` showed:
  - "Installed hashicorp/aws v6.73.0 (signed by HashiCorp)"
  - "Terraform has been successfully initialized!" (init exit=0)
  - "Success! The configuration is valid." (validate exit=0)
- `git status --short` shows only ` M infra/terraform/modules/emr/main.tf`.

### Analysis for RISKS (not fixed, as ordered)
1. **The four ingress rules are not enough on their own.**
   - Security groups are stateful only for the return traffic of a connection that is already allowed. The group of the node opening the connection must also allow egress.
   - `aws_security_group.primary` (lines 44-50) and `aws_security_group.core` (lines 52-58) have no inline egress. Terraform removes the default allow-all egress when it creates a group.
   - So the only egress either group has is `nodes_https` (lines 125-136): `cidr_ipv4 = "0.0.0.0/0"` with port 443 tcp only (lines 132-135). That does cover 443 inside the VPC, but nothing else.
   - Traffic that stays blocked at the sender's egress includes:
     - core to primary: HDFS NameNode 8020, YARN ResourceManager 8025/8030/8031/8032, node and instance-controller agents.
     - primary to core: NodeManager, DataNode 9866/9864, Spark executors.
     - core to core: shuffle, HDFS replication.
     - primary to itself on any port other than 443.
   - Matching group-to-group egress rules are needed (all protocols): primary to core, core to primary, core to core, and primary to itself. This is likely why the worker nodes logged nothing.
2. **Service access.**
   - The service access group allows 9443 in from primary (lines 102-109), but primary has no egress on 9443, only 443. That connection is blocked at primary's egress.
   - `service_access_to` (lines 111-122) allows 8443 out of the service access group to primary and core. Neither primary nor core has an ingress rule for 8443 from the service access group. With the four new rules, primary's ingress comes only from core and from itself.
   - AWS's private-subnet guidance requires the primary group to accept 8443 from the service access group. So the 8443 path is open on one side only and is effectively blocked.
3. **This conflicts with my understanding of AWS's documented behaviour (UNVERIFIED: the aws-docs MCP server failed to connect).**
   - As I recall, EMR adds its default rules to groups passed as EMR-managed groups, including custom ones. Terraform's `aws_security_group` without inline rule blocks does not remove rules added outside Terraform.
   - If EMR did add rules to these groups in Phase 15, the root cause may be partly elsewhere, for example missing egress. Also, `terraform apply` could fail with `InvalidPermission.Duplicate` for any identical all-traffic group rule EMR already added.
   - **Suggestion:** a read-only `ec2 describe-security-groups` on the three `*-emr-*` groups before planning would settle this. The aws-api MCP is also down, and I made no AWS calls.
4. **Exposure.** The new rules allow all protocols, but only between the cluster's own groups. Nothing outside the cluster is opened.
5. **Not run:** no plan was run (not authorized), and no security scan was run (not in this work order's validation list).

```text
STATUS: COMPLETE
OWNER: infra-engineer
WORK ORDER: WO-15-R02 (Phase 15 repair 02): EMR intra-cluster security group ingress rules
FILES CREATED: none
FILES MODIFIED: C:\Users\majee\scholarchain-cloud\infra\terraform\modules\emr\main.tf
COMMANDS RUN: git status/diff; WSL terraform version; terraform fmt modules/emr; terraform fmt -check -recursive (emr, course, prod); terraform init -backend=false -lockfile=readonly + validate in repo (course and prod validate OK; emr init failed, no lock file; course init failed on a credentials error); terraform init -backend=false + validate on a clean scratch copy for emr, course and prod (all OK)
TEST RESULTS: n/a (no application source changed)
VALIDATION RESULTS: fmt PASS (exit 0) / validate PASS for modules/emr, environments/course, environments/prod (clean-copy init -backend=false, aws v6.73.0) / plan NOT RUN (not authorized) / bash -n n/a (no scripts changed) / security scan NOT RUN (not in work order)
ASSUMPTIONS: The human's root cause stands as given. WSL Terraform 1.17.2 is an acceptable validator because the Windows PATH has no terraform. Lock files were not changed.
RISKS: (1) The four ingress rules alone are not enough: the only node egress is nodes_https, tcp 443 to 0.0.0.0/0 (lines 125-136), so primary-core, core-core and primary-self traffic on non-443 ports is still blocked at the sender's egress, and group-to-group egress rules are needed. (2) Primary has no egress on 9443 to the service access group (ingress at lines 102-109). Primary and core have no ingress on 8443 from the service access group, although service_access_to (lines 111-122) targets them. (3) UNVERIFIED: EMR may add its own rules to custom managed groups; if it did, the root cause may be partly elsewhere and apply may hit InvalidPermission.Duplicate. (4) Security change: all-protocol group-to-group ingress, limited to the cluster's own groups.
MANUAL ACTION REQUIRED: The human decides whether to authorize a follow-up adding the group-to-group egress rules and the 8443/9443 service-access rules. Optionally, the human runs a read-only check of the current rules on the EMR groups. Then plan authorization and human review of this security change.
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: code-reviewer diff review; human decision on the egress and service-access follow-up; infra-engineer plan (bash scripts/plan.sh course) when authorized; human plan approval; then deploy-engineer
```

## WO-15-R02R review (code-reviewer), verbatim

### Review of WO-15-R02R: Phase 15 repair 02, EMR intra-cluster security group ingress

**Verdict: REQUEST_CHANGES.** The four new rules are correct and stay security group to security group. I am requesting changes for two reasons. The new comment states something as fact that nobody has checked against AWS docs. And the change cannot do what that comment says it does, because core and primary have no egress except 443.

#### Check 1: Each rule is SG-to-SG only, and its direction matches its name
File: `C:\Users\majee\scholarchain-cloud\infra\terraform\modules\emr\main.tf`

| # | Resource | Lines | Target (`security_group_id`) | Source (`referenced_security_group_id`) | Protocol | Human's list |
|---|---|---|---|---|---|---|
| 1 | `primary_from_core` | 72-77 | primary (73) | core (75) | `-1` | primary <- core. Matches. |
| 2 | `core_from_primary` | 79-84 | core (80) | primary (82) | `-1` | core <- primary. Matches. |
| 3 | `core_from_core` | 86-91 | core (87) | core (89) | `-1` | core <- core. Matches. |
| 4 | `primary_from_primary` | 93-98 | primary (94) | primary (96) | `-1` | primary <- primary. Matches. |

- None of the four has `cidr_ipv4`, `cidr_ipv6` or `prefix_list_id`.
- None refers to `service_access`, `var.endpoints_security_group_id` or any group outside the cluster.
- They have no ports, which is correct for `-1`.
- Each description matches its direction.

#### Check 2: Nothing else changed and no existing rule was widened
I could not run `git diff`, so I rebuilt the change from the line numbers cited in `docs/agent-runs/phase-15/repair-01.md`:
- That report put `service_access_from_primary` at lines 70-77 (now 102-109) and `nodes_https` at 93-104 (now 125-136).
- Both moved down by exactly 32 lines. That equals the inserted block at lines 68-99: the 4-line comment, the four resources and their blank lines.
- The old comment above `service_access_from_primary` took 2 lines (68-69). The rewritten one also takes 2 lines (100-101).

These existing rules are unchanged and no broader than before:
- `service_access_from_primary`: tcp 9443 from primary.
- `service_access_to`: tcp 8443 to primary and core.
- `nodes_https`: tcp 443 to 0.0.0.0/0.
- `endpoints_from_emr`: tcp 443.

The security groups (44-66), IAM, the security configuration, the cluster block and `outputs.tf` match what repair-01 described. The only limit is that I cannot see the old comment's exact wording.

#### Check 3: Ownership
`infra/**` belongs to `infra-engineer` (docs/agents.md section 2). No violation.

#### Check 4: infra-engineer's risk that ingress alone is not enough. Confirmed in the code.
- I searched all of `infra/terraform` for egress rules. The primary and core groups have exactly one egress rule each: `nodes_https` (`main.tf:125-136`, tcp 443 to 0.0.0.0/0).
- No inline `ingress`/`egress` blocks or `aws_security_group_rule` resources exist anywhere.
- The only other egress rules are in `modules/network/main.tf` (244, 279, 292). They belong to the ALB and ECS task groups, not to EMR.
- Terraform removes the default allow-all egress from `aws_security_group`, which repair-01 line 210 also notes.

What that means:
- **Gap a.** A core node opening a new connection to primary on a port other than 443 is blocked at core's egress, even with `primary_from_core`. Examples: HDFS NameNode, YARN ResourceManager. The same holds primary to core and node to node. Security groups being stateful only covers reply traffic, not new connections.
- **Gap b.** `service_access_to` lets 8443 out of service_access to the nodes. But neither primary nor core has an ingress rule allowing 8443 from service_access.
- **Gap c.** `service_access_from_primary` lets 9443 into service_access from primary. But primary has no 9443 egress to service_access.

So this works only if EMR adds its own rules to these groups when it creates the cluster.

**What I cannot verify without AWS docs:** whether EMR adds its required rules to managed groups that the customer created and passed in as `EmrManagedMasterSecurityGroup`, `EmrManagedSlaveSecurityGroup` and `ServiceAccessSecurityGroup` (`main.tf:379-381`, `outputs.tf:51-53`). I recall that EMR does manage rules on custom managed groups. If so, these four rules are redundant but harmless. I did not check this and it is not a finding. `revoke_rules_on_delete = true` (lines 48, 56, 64) is consistent with rules being added outside Terraform, but proves nothing.

#### Findings
1. **[major] `main.tf:68-71` – comment and code contradict each other.**
   - The comment states as fact that "EMR does NOT add intra-cluster rules to managed groups that Terraform creates". It ends: "Without these, core nodes cannot reach the primary."
   - If that premise is true, adding ingress is still not enough. A core node starting a connection to primary (for example a DataNode on 8020) is dropped at core's egress, since only `nodes_https` 443 exists (125-136). The cluster would still fail to form, even though the comment implies this repair fixes it.
   - If the premise is false, the comment is simply wrong.
   - The claim is unverified. infra-engineer said in `repair-01.md:210` that it could not confirm this without aws-docs.
   - Impact: the human may approve a plan and turn on a cluster believing node-to-node traffic is fixed, then hit the same failure again. That wastes a costly EMR run.
   - Fix: the comment must say this is unverified, and that intra-cluster egress (and gaps b and c) are still open unless EMR adds rules. Any new egress rules are a security change that the human must scope explicitly. The human limited this work order to exactly four ingress rules, so infra-engineer correctly added none.
   - Owner: infra-engineer (comment). Human decides whether to authorize egress.
2. **[minor] `main.tf:100-101` – the service-access comment overstates what is configured.**
   - It reads "9443 from the primary to the service access group and back to 8443". That suggests both paths are complete.
   - The code only has 9443 ingress on service_access (102-109) and 8443 egress on service_access (111-122). The matching primary 9443 egress and the node 8443 ingress are absent.
   - Failure case: if EMR does not add those rules, the EMR control-plane path in the private subnet is dropped and cluster provisioning fails. The comment would steer a reader away from the cause.
   - Owner: infra-engineer.

No security widening, ownership violation, secret or CIDR exposure was found in the diff.

```text
STATUS: COMPLETE
OWNER: code-reviewer
WORK ORDER: WO-15-R02R (Phase 15 repair 02 review, L14)
VERDICT: REQUEST_CHANGES
FINDINGS:
  - [major] infra/terraform/modules/emr/main.tf:68-71 - comment states unverified fact "EMR does NOT add intra-cluster rules" and "Without these, core nodes cannot reach the primary", yet primary/core egress is only nodes_https tcp 443 (main.tf:125-136) and no other egress for these groups exists in infra/terraform; under the comment's own premise a core->primary connection on 8020 is dropped at core egress - human may approve and run an EMR cluster believing the fault is fixed, repeating a failed costly run - owner: infra-engineer (comment); human decides any egress rules (security change)
  - [minor] infra/terraform/modules/emr/main.tf:100-101 - comment implies a complete 9443/8443 service-access path; code lacks primary egress 9443 to service_access and primary/core ingress 8443 from service_access - misleading diagnosis if EMR does not add these rules - owner: infra-engineer
FILES CREATED: none
FILES MODIFIED: none
COMMANDS RUN: none
TEST RESULTS: not run (read-only reviewer)
VALIDATION RESULTS: Check 1 PASS (all four rules SG-to-SG only, target/source match names and human's list 1-4, no cidr_ipv4/cidr_ipv6/prefix_list_id, no other group referenced). Check 2 PASS as far as can be rebuilt (32-line insertion consistent with repair-01 line citations; existing rules unchanged and not widened; git diff not observed). Check 3 PASS (infra/** owned by infra-engineer). Check 4 CONFIRMED in code (only egress for primary/core is nodes_https 443; 8443 node ingress from service_access and 9443 primary egress missing).
ASSUMPTIONS: The pre-change file matched the line numbers cited in docs/agent-runs/phase-15/repair-01.md; the old 2-line comment text above service_access_from_primary could not be seen.
RISKS: Whether EMR adds rules to customer-created managed security groups is unverified (no aws-docs access). If it does, the four rules are redundant but harmless. If it does not, the cluster still lacks intra-cluster and service-access egress/ingress and will fail to form.
MANUAL ACTION REQUIRED: Human to decide whether to authorize SG-to-SG egress rules (primary<->core all traffic, primary->service_access 9443) and 8443 ingress on primary/core from service_access, or to have this checked against AWS EMR docs first (aws-docs MCP is allowed for infra-engineer).
BLOCKED-ON OWNER: none
BLOCKED-ON EVIDENCE: none
NEXT GATE: infra-engineer corrects comments at main.tf:68-71 and 100-101 (and adds egress only if the human authorizes it), then re-review, then L15 plan.sh, then L16 human plan approval.
```

Orchestrator note on the review: the reviewer could not run `git diff`. The orchestrator observed it
directly (see the Fix section). It confirms the change is limited to the 32-line insertion and the
2-line comment rewrite, and that no existing rule changed.

## Status

- The four ingress rules are in place, security group to security group only (review check 1 PASS).
- fmt and validate pass for `modules/emr`, `environments/course` and `environments/prod`.
- Review verdict: REQUEST_CHANGES (one major and one minor finding, both about comment accuracy and
  open egress and service-access gaps). Neither finding widens security.
- Open human decisions, before any replan:
  1. Whether to authorize security group to security group egress rules (primary to core, core to
     primary, core to core, primary to itself, and primary to service access on 9443) and 8443
     ingress on primary and core from service access. This is a security change.
  2. Whether to check the live EMR security group rules read-only, or the AWS EMR docs, first. The
     aws-api and aws-docs MCP servers did not connect in this session.
- No plan was run. Nothing was committed.
