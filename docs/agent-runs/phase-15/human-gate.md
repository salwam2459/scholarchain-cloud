Plan reviewed. Course environment, 4 to add, 4 to change, 0 to destroy, 3 to replace. The 3 replacements are the api, ingestion and loader task definitions from the new commit image tag, same pattern as phase 14. The 1 iam and 1 security flagged change is the step function role policy, which also follows from the task definition replacement, not a new permission. The 4 add are the nat gateway, its elastic ip, and two new routes on app subnet route tables, one of them rtb-08d6b4c2bad340c77, the same route table already confirmed tied to the emr subnet. The high cost flag is the nat gateway itself.

Cost note. The nat gateway costs about 33 dollars a month while it runs, with no automatic shutoff. The window starts now. Nat mode goes back to none, and the two readme lines get reverted, once the emr test is done.

PLAN-APPROVED environment=course plan_sha256=8a3cb9516023c21704912b82e1c5be59b3c62759e5de2d91087d9dd97c55c71d git_sha=c2408390337f4475e3440825a5471265ac1e97c9 approver=salwa approved_on=2026-11-19



Plan reviewed. Course environment, 3 to add, 5 to change, 0 to destroy, 3 to replace. The 3 add are the emr cluster, its managed scaling policy, and a new alarm for failed emr applications, all expected from turning the toggle on. The 3 replace are again the api, ingestion and loader task definitions from the new commit image tag. The 5 in place changes are the step function state machines and iam policy from the task definition replacement, plus the dashboard picking up the new emr alarm widget. The high cost flag is the emr cluster itself.

PLAN-APPROVED environment=course plan_sha256=cde183d62c99efbd2d258df7b84dae3f5ac8e6cfbbbf84cf05e620b8e2bdd2cf git_sha=0bb9f63e6e0d62cbeedaed358e3f2c0011846954 approver=salwa approved_on=2026-11-19



Plan reviewed. Course environment, 12 to add, 5 to change, 0 to destroy, 3 to replace. The 3 replacements are the api, ingestion and loader task definitions from the new commit image tag, same pattern as before. 9 of the adds are from repair 03, the 8 intra cluster egress rules between primary and core in both directions and both protocols, plus primary to service access on port 9443. The other 3 adds are the emr cluster itself, its managed scaling policy, and the emr apps failed alarm, since the previous cluster is gone from state. The 5 in place changes are the dashboard, the step function iam policy, and three state machines picking up the new cluster id. No destroy, no CIDR, no existing rule widened. This plan is the real test of whether the egress fix resolves the bootstrap timeout.

PLAN-APPROVED environment=course plan_sha256=b0a38774884a531e95c20f5a3156e9aa80ab601e8bce113d3fdc2615eba54ef7 git_sha=0fffff248c127fbe06baede01c028cff4a84a72f approver=salwa approved_on=2026-11-20

## Experiment A approval (exp-a-pipeline-baseline)

EXPERIMENT-APPROVED experiment_id=exp-a-pipeline-baseline manifest_sha256=c4ee7edab9192aab8fee2b98ef90ca9313d0fea2bd082bb11ecfb0ba4e8fa0dd approver=salwa approved_on=2026-11-20 cost_bound_usd=5.00

- code.commitSha: d24205a92a6e7d8b2f1f79e42e62d07a46ca45f7
- Approved run config checksums:
  - infra/runs/exp-a-hadoop.course.conf: d82c3823c7be22180fdaecf253f424a213a1778ccd5ff0bea336628b9967cd9c
  - infra/runs/exp-a-spark.course.conf: 95d8cdb8907e4728eec19f5c738d24e82bc1540e5ba27010655b731cb0adc53d
  - modules/spark/src/main/resources/config/spark-emr-exp-a.conf: b72fbbdeb227f6413abd228158ee216a5ba902f456b0a993be647c0b39d08c7c
- Raw evidence: redacted at import; unredacted originals stay only in the evidence root outside the repo.
- Residual risk accepted: original sha256 values in redaction-record.json could help confirm a guessed account ID offline.

### Recorded after the deploy-engineer dry runs on the new cluster (before --execute)
- Cluster ID: j-0691913U7LESAC3WADU (corrected on 2026-11-23: a placeholder replacement on 2026-11-22 wrote Experiment B attempt one's cluster, j-0143207BXQ2VJZ9N3KO, here)
- Hadoop resolved sha256: e1491b5d20b4c2dbae0e0cf3a870a75a400abe52f5336256a4737c14fda785ee (corrected on 2026-11-23: the same placeholder replacement wrote Experiment B attempt one's value, bfdba45a..., here)
- Spark resolved sha256: <S>
- Spark input folder digests:
  - 77cece8b J09 export: <sha256>
  - er-repair-20261108T212608Z/decisions-run: <sha256>
  - spark-c-20261109T024139Z benchmarks: <sha256>

Plan reviewed. Course environment, 1 to add, 6 to change, 0 to destroy, 4 to replace. The 1 add is the emr cluster, recreated since the previous one auto terminated on idle. The 4 replace are the api, ingestion and loader task definitions from the new commit image tag, plus the managed scaling policy, which must be replaced rather than updated since it's tied to the old cluster id that no longer exists. The 6 in place changes are the dashboard, the failed apps alarm, the step function iam policy, and three state machines, all picking up the new cluster id. No destroy, no CIDR, nothing unexpected.
PLAN-APPROVED environment=course plan_sha256=19c85547bd88d94fcba75cbed4b00d786ca37f938d81a37167d46575c554ec7c git_sha=fcc8bd6eec7bad3f37aae8f2328bbb8f39a225b5 approver=salwa approved_on=2026-11-20

### Recorded after the deploy-engineer dry runs on the new cluster (before --execute)
- Cluster ID: j-01761142G7TBZDBNRMEN
- Hadoop resolved sha256: e6687b712a4b7ead3fa4ea2a426c71dd8ab609404b0b819289612f57e8ae0843
- Spark resolved sha256: acac8cbbd4d70b6015e56753d6d3e68347dda68fce2256644a02576841f2e9ae
- Spark input folder digests:
  - 77cece8b J09 export: 75af7f3c1714b8aa57a6751719b8c30267c1a61c52c08b7ec9b08c5a27bd41ea
  - er-repair-20261108T212608Z/decisions-run: 322974a7ac52493fd9d5171156d6864e02110bc3207a50e6b5d67c9b90f98c16
  - spark-c-20261109T024139Z benchmarks: 56f38ef886304d76614bfe20f596370330d3def546bb6b260c5cf1f460761572

Plan reviewed. Course environment, 1 to add, 6 to change, 0 to destroy, 4 to replace. Same shape as the previous cluster recreation. The 1 add is the emr cluster, recreated after the previous one auto terminated on the 30 minute idle timer before the Experiment A execute could start. The 4 replace are the api, ingestion and loader task definitions from the new commit image tag plus the managed scaling policy tied to the old cluster id. The 6 in place changes are the dashboard, the failed apps alarm, the step function iam policy, and three state machines picking up the new cluster id.
PLAN-APPROVED environment=course plan_sha256=ce6aaaae0b84a03f13fe8cbf5044163939410554e82d336ae0a08ad5d1f23a63 git_sha=7a9c0fecd5ec96ff58de16b01030901cda0baadb approver=salwa approved_on=2026-11-21

The first cluster, j-01761142G7TBZDBNRMEN, auto terminated on the 30 minute idle timer before the Hadoop execute could start. The execute refused at the cluster state check, no AWS write happened, and the refused attempt is in the evidence root. The digests above were for that cluster and are superseded by the values below.

### Recorded after the dry runs on cluster j-02159413459NV9J89PXO (before --execute)
- Cluster ID: j-02159413459NV9J89PXO
- Hadoop resolved sha256: ec25502641f4ebaa23c5218ca9d2ce48e23113d410cbc81670dc708c324661f4
- Spark resolved sha256: 1ea157b61b208dd46088277c08690897acbca5dcc74ee5ba824482a6bd572d0a
- Spark input folder digests: unchanged from the section above


Plan reviewed. Course environment, 1 to add, 6 to change, 0 to destroy, 4 to replace. Same shape as the two previous cluster recreations. The 1 add is the emr cluster, recreated after the second cluster idled out overnight while the run script bug was being fixed. The planned commit carries that fix, reading instance groups from describe-cluster and refusing on CLI errors instead of parsing a failure as zero instances. The 4 replace are the three task definitions from the new commit image tag plus the managed scaling policy tied to the old cluster id. The 6 in place changes are the dashboard, the failed apps alarm, the step function iam policy, and three state machines picking up the new cluster id.
PLAN-APPROVED environment=course plan_sha256=cdb60efb556ed4b5abcbed2ff69101cd9a4201117e707ef9b28728ea0ab32409 git_sha=7bf9ac8969dba283014acab929839199ab657cb7 approver=salwa approved_on=2026-11-21

The second cluster, j-02159413459NV9J89PXO, idled out overnight while the run script bug was fixed. The one execute attempted against it refused at the cluster state check, no AWS write happened. The digests for it are superseded by the values below.

### Recorded after the dry runs on cluster j-0122345YEBEVGBBWX8H (before --execute)
- Cluster ID: j-0122345YEBEVGBBWX8H
- Run script fix commit: 7bf9ac8969dba283014acab929839199ab657cb7
- Hadoop resolved sha256: 7a3be0271391500e309a9823a3e8273a90a7ded38322a0c21512a8e952c109bd
- Spark resolved sha256: 47eee15cbb38feb0e6e1b4c389964152a724463ebfad918755d46249f7d4d712
- Spark input folder digests: unchanged from the first dry run section

Plan reviewed. Course environment, 1 to add, 6 to change, 0 to destroy, 4 to replace. Same shape as the three previous cluster recreations. The 1 add is the emr cluster, recreated after the third cluster idled out while the steps.json payload bug was fixed. The planned commit carries that second fix, emitting flattened step objects in the form the installed CLI requires. The 4 replace are the three task definitions from the new commit image tag plus the managed scaling policy tied to the old cluster id. The 6 in place changes are the dashboard, the failed apps alarm, the step function iam policy, and three state machines picking up the new cluster id.
PLAN-APPROVED environment=course plan_sha256=02e1d2b442f223d4036e3b9df8b7ed6943490d099caf88853448bd15856496c0 git_sha=707f485b1b3c9889d39293170602a2012a52c8cf approver=salwa approved_on=2026-11-21

The third cluster, j-0122345YEBEVGBBWX8H, idled out after its one execute attempt refused at the add-steps payload check. The S3 staging uploads from that attempt are create only and remain valid. Digests superseded by the values below.

### Recorded after the dry runs on cluster j-0691913U7LESAC3WADU (before --execute)
- Cluster ID: j-0691913U7LESAC3WADU
- Second run script fix commit: 707f485b1b3c9889d39293170602a2012a52c8cf
- Hadoop resolved sha256: e1491b5d20b4c2dbae0e0cf3a870a75a400abe52f5336256a4737c14fda785ee
- Spark resolved sha256: 2676cfacd50cc784303c8a7230baa77a16f5fd21fb9895f3f2f5896f50119298
- Spark input folder digests: unchanged from the first dry run section

Plan reviewed. Course environment, 1 to add, 6 to change, 0 to destroy, 4 to replace. Same shape as the four previous cluster recreations. The 1 add is the emr cluster, recreated for the Spark arm after the fourth cluster idled out while the Spark input lineage was rebuilt. The 4 replace are the three task definitions from the new commit image tag plus the managed scaling policy tied to the old cluster id. The 6 in place changes are the dashboard, the failed apps alarm, the step function iam policy, and three state machines picking up the new cluster id.
PLAN-APPROVED environment=course plan_sha256=98fe1c2fa84de69b8ba7c75673d2707823cb0dee09309cc546df318c670b43fb git_sha=4a2ae1e745882b6e320bdfcdc4d66083c390f52c approver=salwa approved_on=2026-11-21

## Experiment A approval, revised Spark arm (exp-a-pipeline-baseline)

The earlier approval of manifest c4ee7edab9192aab8fee2b98ef90ca9313d0fea2bd082bb11ecfb0ba4e8fa0dd is superseded by the approval below. The Spark arm failed on cluster j-0691913U7LESAC3WADU because the 77cece8b export predates Phase 9 (no author-affiliations table), and its input lineage was changed to the e7ca4a95 EMR Hadoop export with fresh er-v2 entity-resolution decisions and remapped path benchmarks. The Hadoop arm, its run config and its evidence are unchanged.

EXPERIMENT-APPROVED experiment_id=exp-a-pipeline-baseline manifest_sha256=a5953594671b521812197f727d7b593d5ac4206570dafb589b6db29a7eca423d approver=salwa approved_on=2026-11-21 cost_bound_usd=5.00

- code.commitSha: 9ab89ff26c7ef8ea05a07e191eda6e0dd5b7058a
- Pinned run config checksums:
  - infra/runs/exp-a-spark.course.conf: 746af99648e74938c7e2cd1ab08f9c96fb5709afacd1672abe31f2911f5f2c32
  - modules/spark/src/main/resources/config/spark-emr-exp-a.conf: 8fb780264379f0857c442453d7fed172b1cfb39ce143075c7ad9bcbf4e649749
  - infra/runs/exp-a-hadoop.course.conf (unchanged): d82c3823c7be22180fdaecf253f424a213a1778ccd5ff0bea336628b9967cd9c
- Spark input folder digests:
  - hadoop-export: 23647dde871e78a40e05f62b8c5207cccc9227b3fb4d503aa9ca641d5761667f
  - er-decisions: 31f0e6a1355016cd03e2889730f4271b8025dfdec5dcc99321e81a1a1b963aac
  - path-benchmarks: 50c1703e961d47bcf944c694e2cf775be4a4290686b0bb05e07d007be60e6f97

### Recorded after the deploy-engineer Spark dry run on the new cluster (before --execute)
- Cluster ID: j-01872673UB2RO9VA0EJY (corrected on 2026-11-23: a placeholder replacement on 2026-11-22 wrote Experiment B attempt one's cluster, j-0143207BXQ2VJZ9N3KO, here; this dry run ran on the fifth cluster, as recorded below)
- Spark resolved sha256: <S>

Plan reviewed. Course environment, 1 to add, 6 to change, 0 to destroy, 4 to replace. Same shape as the five previous cluster recreations. The 1 add is the emr cluster, recreated after the fifth cluster idled out before the Spark execute. The Spark dry run on that cluster passed and confirmed all three input folder digests against the pinned values. The 4 replace are the three task definitions from the new commit image tag plus the managed scaling policy tied to the old cluster id. The 6 in place changes are the dashboard, the failed apps alarm, the step function iam policy, and three state machines picking up the new cluster id.
PLAN-APPROVED environment=course plan_sha256=b36a308a74d6c3e532ef9f54fced3813ac7fc91f81de482562e59ec4c9c13aab git_sha=7e4ad21bb4f6a804e73776cdaba150a86fb911b7 approver=salwa approved_on=2026-11-21

### Recorded after the Spark dry run on cluster j-072942910AZQLB02A2DX (before --execute)
- Cluster ID: j-072942910AZQLB02A2DX
- Spark resolved sha256: 481e976a237db24f86cc65b81b3cd77c38323ac520b7c3d56566496a977b1cf1
- Input folder digests confirmed by the dry run on the fifth cluster, j-01872673UB2RO9VA0EJY, which idled out before execute: hadoop-export 23647dde871e78a40e05f62b8c5207cccc9227b3fb4d503aa9ca641d5761667f, er-decisions 31f0e6a1355016cd03e2889730f4271b8025dfdec5dcc99321e81a1a1b963aac, path-benchmarks 50c1703e961d47bcf944c694e2cf775be4a4290686b0bb05e07d007be60e6f97

Plan reviewed. Course environment, 2 to add, 6 to change, 0 to destroy, 4 to replace. The 2 adds are the emr cluster, recreated for Experiment B after the sixth cluster idled out, and the Spot task group at bid 0.20, created by spot_task_enabled. The 4 replace are the managed scaling policy, with maximum on demand going from 3 to 2 and the ceiling staying at 3, plus the three task definitions from the new commit image tag. The 6 in place changes are the dashboard, the failed apps alarm, the step function iam policy, and three state machines picking up the new cluster id.
PLAN-APPROVED environment=course plan_sha256=b9c2498581375541660d319941933db6397d54adbbe253cfdb4711f300e4966e git_sha=5f3246cdc5848569482dc0ed7ec8f67bad0a3252 approver=salwa approved_on=2026-11-22

## Experiment B approval (exp-b-hadoop-burst)

EXPERIMENT-APPROVED experiment_id=exp-b-hadoop-burst manifest_sha256=d67b609770f8ef404edd0cc366a9a92827cf9d8af4b1646f794fbe152d1728c0 approver=salwa approved_on=2026-11-22 cost_bound_usd=2.50

- code.commitSha: 6dcd6ccdd273e9fd713216b4b257d027b9871b8b
- Pinned checksums:
  - infra/runs/exp-b-hadoop.course.conf: 1f852055388baf38e831cd0261632ccae198adaf0bbb41ee8642b7f19ec152f7
  - modules/hadoop/conf/exp-b-burst.xml: 62a52f2ae2d38167940489b2570810c1ee2d49838f10d50be02e73769b9912fd
  - infra/terraform/environments/course/course.tfvars: 4ef07f5871d5c14cae7c0cab8817d2202eaf4c67d9bf45bbf3d5391ed73d3c4f
  - Experiment A input manifest (experiments/exp-a-pipeline-baseline/runs/exp-a-pipeline-baseline.20261121T210223Z.f697f3dcc4d4/raw/hadoop/input-manifest.txt): ca8a34e80907b72da189816c0ac9a2043687286154800084ec904435fdfd12be

### Recorded after the deploy-engineer Hadoop dry run on the new cluster (before --execute)
- Cluster ID: j-0143207BXQ2VJZ9N3KO
- Hadoop resolved sha256: bfdba45a57d2f3896d4b965080e1c167a9f3124641f7553c977d96a92195019f

Plan reviewed. Course environment, 2 to add, 6 to change, 0 to destroy, 4 to replace. Replan of the approved Experiment B plan at the approval commit, because the manifest approval block lives under experiments/ and deploy.sh accepts only docs/agent-runs/ or releases/ changes on top of a planned commit. Content is unchanged: the emr cluster and the Spot task group at bid 0.20 are the 2 adds, the scaling policy is replaced with maximum on demand 3 to 2 and the ceiling at 3, the three task definitions are replaced from the new image tag, and the usual six in place changes.
PLAN-APPROVED environment=course plan_sha256=cc49a93818a328c16246a0b60d00598d4849decbcac0fe534620869b07c73c30 git_sha=575932ccb16ad186f1da7d69f973305137210dbf approver=salwa approved_on=2026-11-22

Plan reviewed. Course environment, 3 to add, 6 to change, 0 to destroy, 4 to replace. Experiment B attempt two. The 3 adds are the emr cluster, the Spot task group at bid 0.20, and the EC2 Spot service linked role, which attempt one showed the account was missing. The scaling policy is replaced with maximum on demand 2 and the ceiling at 3, the three task definitions are replaced from the new image tag, and the usual six in place changes. The role is untagged and the Spot group depends on it.
PLAN-APPROVED environment=course plan_sha256=026479b17737ecff017ada540c6986d69c658147d1e23cf5b5929a1b08818272 git_sha=454535a4b4a1807333fca80d864c32056e9216a0 approver=salwa approved_on=2026-11-23

### Recorded after the Experiment B attempt two dry run on cluster j-0140413126UCCMV1P7W4 (before --execute)
- Cluster ID: j-0140413126UCCMV1P7W4
- Hadoop resolved sha256: 1e5043169e17ff864bf1b0d91ff1120f0bb25ad87dbd1cfe0b0b6214ba2ff96d
- Attempt one on j-0143207BXQ2VJZ9N3KO completed its steps but the Spot group never provisioned, missing EC2 Spot service linked role. Recorded as a failed scale out, archive 20261123T045420Z-exp-b-a1-p15.

Plan reviewed. Course environment, 2 to add, 6 to change, 0 to destroy, 4 to replace. Experiment B attempt two, second cluster, after the first one idled out before execute. The 2 adds are the emr cluster and the Spot task group at bid 0.20. The EC2 Spot service linked role already exists from the previous apply. The scaling policy is replaced with maximum on demand 2 and the ceiling at 3, the three task definitions are replaced from the new image tag, and the usual six in place changes.
PLAN-APPROVED environment=course plan_sha256=e936f743696ffbd393bd1e24029965d6c5c28812b36fbaf0d3323e1b7a6ca6f4 git_sha=e243ec634326655eef3d1eb3043776af8d65d9a9 approver=salwa approved_on=2026-11-23
- Second cluster for attempt two, after j-0140413126UCCMV1P7W4 idled out before execute: j-0728104168HI78QOZS5V
- Hadoop resolved sha256 on it: ba9dafb293958a9695a53912e30ef3516a9623b36f0a82b30d1cd2f618947cf3

## Experiment B approval, attempt two (exp-b-hadoop-burst)

The earlier approval of manifest d67b609770f8ef404edd0cc366a9a92827cf9d8af4b1646f794fbe152d1728c0 covered attempt one. The manifest was updated for attempt two after the Spot role fix (code.commitSha 5d8bbdbf67b42abb198104c064a5996ee623565b, limitation 11 recording attempt one as spot-not-granted). This approval is recorded after attempt two ran on j-0728104168HI78QOZS5V. The human approvals that gated the execute, the plan, the config checksum and the resolved digest, were in the gate before the run. The manifest approval line followed because deploy.sh rejects experiments/ changes on top of a planned commit.

EXPERIMENT-APPROVED experiment_id=exp-b-hadoop-burst manifest_sha256=7d9e19d7c2d0966f8432c0fae51b29fb369ff656706a76f3caeb1a240404578d approver=salwa approved_on=2026-11-23 cost_bound_usd=2.50

Decision, 2026-11-23: Experiment B attempt one (j-0143207BXQ2VJZ9N3KO, archive 20261123T045420Z-exp-b-a1-p15) is imported under the approval that covered it, manifest_sha256=d67b609770f8ef404edd0cc366a9a92827cf9d8af4b1646f794fbe152d1728c0 with code.commitSha 6dcd6ccdd273e9fd713216b4b257d027b9871b8b, not under the attempt two approval. The importer gets an option to verify a superseded approval recorded above before the import.
Revised 2026-11-23: the superseded-approval importer option was dropped. Attempt one is imported through the existing --note path under the current approved manifest 7d9e19d7c2d0966f8432c0fae51b29fb369ff656706a76f3caeb1a240404578d, the same way as A's Spark attempt one, not through a new importer mode.

Plan reviewed. Course environment, 2 to add, 6 to change, 0 to destroy, 4 to replace. Experiment A attempt three, Spark arm only, with the defensive join fix at eacece2c. The 2 adds are the emr cluster and the Spot task group at bid 0.20, the scaling policy is replaced, the three task definitions are replaced from the new image tag, and the usual six in place changes. The EC2 Spot service linked role already exists.
PLAN-APPROVED environment=course plan_sha256=cdef897f6152b98763a893eb0b388efe2e366c25618ee342f2e20f0b8d6f4511 git_sha=73fd7275fe415453caf3dbab791ae39c9f10137a approver=salwa approved_on=2026-11-28

### Recorded after the Spark dry run for attempt three on cluster j-07630492EHUA1TBFQQV0 (before --execute)
- Cluster ID: j-07630492EHUA1TBFQQV0
- Spark resolved sha256: 3b2d2e7628a9f7ff1cfab4da967a407ec7cb64c69df4f3e36774815441dd6e08

Plan reviewed. Course environment, 2 to add, 6 to change, 0 to destroy, 4 to replace. Experiment A attempt four, Spark arm only, with the general join fix at 9c1424d applied to all 132 joins. The 2 adds are the emr cluster and the Spot task group at bid 0.20, the scaling policy is replaced, the three task definitions are replaced from the new image tag, and the usual six in place changes. Attempt four is the last cluster for this experiment whatever the outcome.
PLAN-APPROVED environment=course plan_sha256=4f950b08816b72f1f5b2e7c033e93d21e0b563232e03f15b8b6369795487e3e1 git_sha=661cccc9b342e799eee067b9374d6624077fd973 approver=salwa approved_on=2026-11-28

### Recorded after the Spark dry run for attempt four on cluster j-06793071YRG91EJ0CVGA (before --execute)
- Cluster ID: j-06793071YRG91EJ0CVGA
- Spark resolved sha256: c9ca26c91219e224c7d9425c1c366901f38427ca121e942c5f419db1387943bb
