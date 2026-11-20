
Plan reviewed. Course environment, 4 to add, 4 to change, 0 to destroy, 3 to replace. The 3 replacements are the api, ingestion and loader task definitions from the new commit image tag, same pattern as phase 14. The 1 iam and 1 security flagged change is the step function role policy, which also follows from the task definition replacement, not a new permission. The 4 add are the nat gateway, its elastic ip, and two new routes on app subnet route tables, one of them rtb-08d6b4c2bad340c77, the same route table already confirmed tied to the emr subnet. The high cost flag is the nat gateway itself.

Cost note. The nat gateway costs about 33 dollars a month while it runs, with no automatic shutoff. The window starts now. Nat mode goes back to none, and the two readme lines get reverted, once the emr test is done.

PLAN-APPROVED environment=course plan_sha256=8a3cb9516023c21704912b82e1c5be59b3c62759e5de2d91087d9dd97c55c71d git_sha=c2408390337f4475e3440825a5471265ac1e97c9 approver=salwa approved_on=2026-11-19

