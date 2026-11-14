# Durable job registry (Phase 11 repair R3, human decision)

Owner: `storage-engineer`. Executable form: `scholarchain.storage.jobs.ItemStoreJobRegistry`
(ports in `scholarchain.storage.ports.JobRegistryPorts`). Terraform for the table and IAM belongs
to `infra-engineer`. Plan approval belongs to the human. Wiring into the services belongs to
`service-engineer`.

## Why

With more than one ECS task, in-process idempotency keys and job records let a retried
`Idempotency-Key` rerun the workflow on another task, and they make `GET /v1/jobs/{id}` return 404
there. This registry puts both record kinds in one DynamoDB table that every task shares.

## Configuration (`scholarchain.storage-loader.job-registry`, all keys required, no defaults)

| Key | Meaning | Check |
|---|---|---|
| `table` | unprefixed table name. Deployed name = core `storage.dynamodb-table-prefix` + `table` | `[A-Za-z0-9_.-]+`, differs from every other table |
| `idempotency-retention-seconds` | life of an Idempotency-Key binding (TTL) | >= 1, <= 2592000 (30 days), <= `job-retention-seconds` |
| `job-retention-seconds` | life of a job record after its last write (TTL) | >= 1, <= 2592000 (30 days); a larger value is refused at load, naming the key |
| `timeout-ms` | wall-time budget of one registry call, retries included | >= 1 |
| `api-call-timeout-ms` | SDK API-call timeout of one DynamoDB request | >= 1, < `timeout-ms` |
| `max-concurrent-calls`, `max-queued-calls` | bounded call pool. A full queue is `Throttled` | >= 1 |
| `max-id-bytes` | largest Idempotency-Key, job ID, or fingerprint (UTF-8) | >= 1, <= 1024 |
| `max-payload-bytes` | largest job payload (UTF-8) | >= 1, <= 393216 |
| `retry.max-attempts`, `retry.base-delay-ms`, `retry.max-delay-ms` | bounded exponential backoff with full jitter. Only transient errors and throttling are retried | attempts >= 1, delays >= 0, max >= base |

## Table

- Key schema: partition key `pk` (S, HASH), sort key `sk` (S, RANGE). Declare no other attribute.
- Capacity mode: on-demand (`PAY_PER_REQUEST`). Traffic is request-driven and bursty.
- TTL: enabled on attribute `expiresAt` (Number, epoch seconds). Both item kinds are disposable
  runtime state. The durable record of a query (QuerySession, EvidenceBundle, QueryAudit) lives in
  other tables. TTL deletion is lazy, so every read treats `expiresAt <= now` as absent.
- No GSI, no LSI, no streams. Point-in-time recovery is optional, because the data is disposable.
  That is an infra decision.
- Encryption: the DynamoDB default (AWS-owned key), the same as the other tables (human decision 8,
  Phase 9).

| Access pattern | Call | Key |
|---|---|---|
| J1 claim or look up an Idempotency-Key | `GetItem`, conditional `PutItem`, conditional `UpdateItem` (release) | pk `idempotency#<hex SHA-256 of the UTF-8 key>`, sk `idempotency` |
| J2 read a job | `GetItem` (strongly consistent) | pk `job#<jobId>`, sk `job` |
| J3 create or transition a job | conditional `PutItem` (create), conditional `UpdateItem` (transition) | same as J2 |

Idempotency item attributes: `pk`, `sk`, `recordType` = `IDEMPOTENCY`, `schemaVersion` =
`job-registry-idempotency-item-v1`, `fingerprint`, `jobId`, `bindingState` (`ACTIVE` or
`RELEASED`), `createdAt` (ISO-8601), `expiresAt`. The raw client key is never stored.

Job item attributes: `pk`, `sk`, `recordType` = `JOB`, `schemaVersion` =
`job-registry-job-item-v1`, `jobId`, `status` (`QUEUED`, `RUNNING`, `SUCCEEDED`, `FAILED`),
`version` (N, starts at 1), `payload` (the caller's opaque job view), `payloadSha256`, `createdAt`,
`updatedAt`, `expiresAt`.

## Write conditions (idempotency strategy)

| Operation | Condition expression |
|---|---|
| claim (new key) | `attribute_not_exists(pk)` |
| claim (take over an expired or released binding) | `jobId = :observed AND bindingState = :observed AND expiresAt = :observed` |
| release | `jobId = :mine AND fingerprint = :mine AND bindingState = ACTIVE`, sets `bindingState = RELEASED` |
| create job | `attribute_not_exists(pk)` |
| transition job | `version = :expected AND status = :observed`, sets `version = :expected + 1` |

No `DeleteItem`, `BatchWriteItem`, `Query`, `Scan`, or PartiQL call is ever made.

## IAM (least privilege, for infra-engineer)

The ECS task role of the query service needs exactly these actions on the job-registry table ARN
only (`arn:aws:dynamodb:<region>:<account>:table/<prefix><table>`). It needs no index ARN, because
there is no index.

- `dynamodb:GetItem`
- `dynamodb:PutItem`
- `dynamodb:UpdateItem`

We recommend an explicit Deny on the same ARN for `dynamodb:DeleteItem`, `dynamodb:BatchWriteItem`,
`dynamodb:Scan`, `dynamodb:Query`, `dynamodb:PartiQLInsert`, `dynamodb:PartiQLUpdate`,
`dynamodb:PartiQLDelete`, and `dynamodb:PartiQLSelect`. IAM cannot require that every write carry
its condition expression, so the condition is enforced by the code and its tests (the same accepted
residual risk as QueryAudit, Phase 9).

TTL deletion is done by the DynamoDB service and needs no task-role permission. Enabling TTL is a
Terraform `ttl { attribute_name = "expiresAt", enabled = true }` block on the table.

## Service limits used

| Limit | Value | Where it is enforced | Source |
|---|---|---|---|
| Item size | 400 KB | `max-payload-bytes` <= 393216 | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html |
| Partition key length | 2048 bytes | `max-id-bytes` <= 1024 (pk is `job#` + ID) | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/ServiceQuotas.html |
| TTL deletion delay | lazy, not immediate | reads ignore `expiresAt <= now` | https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/TTL.html |

Verification status: the aws-docs MCP server failed to connect in the Phase 11 repair session, so
these values were not re-read from current documentation in that session. The item-size source is
the one already cited in `serving-tables.md`. The partition-key bound and the TTL behavior must be
re-verified before the table is planned.

## Cleanup

TTL removes expired items. Removing the table is a human cleanup action (`scripts/cleanup.sh`).
