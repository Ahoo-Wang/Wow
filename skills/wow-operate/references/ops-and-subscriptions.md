# Ops Console, Failure Ledgers and Subscriptions

## Ops service and failure ledger model

- **Ledgers stay with each owning service.** Every service stores its own failure ledger alongside its checkpoints and automatically retries parked entries on the partition owner every `wow.subscription.parked.scan-interval` (10 s default), with `max-retries` (10), `initial-backoff` (3 m, exponential), and `claim-ttl` (2 m). Per-subscription overrides live under `wow.subscriptions.[<context>.<processor.function>].parked.*`.
- **Ops service aggregates views; it never mutates another service's store directly.** Services publish ledger state to `wow.ops.commands` when `wow.ops.publish.enabled` is `auto` (default, activates automatically when Kafka has `wow.ops.commands`) or `true`, with a 30 s scan (`wow.ops.publish.interval`) for new, changed, resolved, and unacknowledged entries, a one-shot 5 m confirmation after each new or changed entry, and 24 h phase-spread drift reconciliation for unchanged delivered entries (`auto` re-publishes immediately when `wow.ops.commands` returns after an absence; after an ops database reset or a topic recreated between checks, recovery takes up to 24 h or restart the owning services to re-publish immediately; ops never self-publishes its own entries — inspect ops's own parked entries on `/wow/ops/parked`). Operator actions recorded in Ops are dispatched by the Ops saga as `wow.ledger.*` system commands on the owning service's command topic (`wow.<context>.commands`), handled by the owning service's `wow.ledger.commands` subscription even when `wow.kafka.command-intake.enabled` is off. Under `wow.kafka.ddl: validate` with `auto` publishing, a missing command topic warns and runs without ledger actions rather than refusing startup; any non-ledger command arriving on that topic while intake is off is passed over with no receipt, counted in `wow.command.refusals` as `wow.command.unhandled`, and warned once per command type.
- **Static topology.** Ops polls `GET /wow/manifest` on each peer listed in ops's `wow.peers.<context>` (`contract: manifest` and internal port `url`) every 5 minutes (1 minute retry on failure), plus its own `Manifest`, exposing per-context freshness on `GET /ops/topology-reads` and reporting failing peers in the `opsTopology` health indicator (`DEGRADED`, readiness unaffected).
- **Topology access and removal.** Each listed service's internal `NetworkPolicy` must admit `wow.ahoo.me/service: ops-service` (or share ops's `partOf` label). The Ops Console renders L1 Context Map and L2 Context Inside with per-context freshness; `ops.operator` can remove decommissioned contexts (remove them from ops's `wow.peers` first so the next poll does not restore them).
- **Access control on Ops.** All parked entries and topologies live in the platform tenant `(platform)`. `ops.operator` reads and acts; `ops.viewer` reads only. Both are platform roles refused (`403 wow.auth.forbidden`) for non-`(platform)` tenants.

## Parked entry statuses and actions

| Status | Meaning | Operator action |
|---|---|---|
| `scheduled` | Automatic retries are still pending with exponential backoff | Inspect error type/message; wait or fix cause, then optionally retry immediately |
| `exhausted` | Automatic retries spent; waiting for operator | Fix handler or downstream first, then **Retry** (or adjust retry spec) |
| `unrecoverable` | Marked unrecoverable, or `skip-only` (source no longer retains parked position, or a detached `accepted` command parked under `wow.commands.accepted` without a stored body) | Investigate; `skip-only` entries can never be retried and can only be **Skipped** |
| `resolved` | Retried successfully or skipped (only shown in Ops history) | No action allowed |

### Direct service operator routes (without Ops Console)

Enable `wow.http.ops.enabled: true` (off by default) and configure a `CommandAuthorizer` covering `wow.ledger.*` (and `wow.query.DropUnplannedIndexes` / schedule actions); without an authorizer, public ops routes return `403`. Callers must also reach the aggregate itself (tenant-level or cross-scope for owner-scoped aggregates, plus any `AccessPolicy`): unreadable aggregates answer `404` and readable-but-not-writable aggregates answer `403` on actions.

- **Read parked entries:**
  - `POST /wow/ops/parked/list` — body `{"subscription", "after", "limit"}` (all optional). A page may be short or empty while `next` is non-null when hidden entries are scanned: keep passing `next` back as `after` until `next` is `null`; a `400` on `after` means restart without `after`, and a `503` (with `Retry-After`) means resend the same request.
  - `POST /wow/ops/parked/entry` — body `{"subscription", "context", "aggregate", "tenantId", "id"}`.
- **Act on parked entries:**
  - `POST /wow/ops/parked/retry` — re-reads the aggregate's stream from the parked version (plus later commits) and hands it to the subscription again. `parkingId` is optional.
  - `POST /wow/ops/parked/skip` — advances past the parked events. **`parkingId` (from the entry read) is mandatory** (400 if omitted or blank) so a newer parking is never silently discarded. Use skip only when the subscription's side effect is unnecessary or already compensated. **Do not skip an entry of `<context>.wow.transport-sink.<aggregate>`: fix the cause and Retry, the log still holds the versions.** That subscription publishes the aggregate to other contexts: after a skip they never get the versions held back, and mostly cannot notice (`wow.subscription.version-gap` triggers only while a reader remembers the aggregate in memory). If you must skip, first list the held-back versions via `GET /<context>/<aggregate>/{id}/state/trace?from=<fromVersion>` (with `Wow-Scope: tenant="<entry's aggregate.tenantId>", owner=?0, space=?0` when outside your tenant, else it reads your own tenant; list again once skipped), find every reader from the services' `manifest/baseline.json` (`source.context` and `source.aggregates`) plus external topic consumers, and have each check its data for those versions.
  - `POST /wow/ops/parked/mark-recoverable` — body adds `"recoverable": "recoverable" | "unrecoverable" | "unknown"` (optional `parkingId`).
  - `POST /wow/ops/parked/apply-retry-spec` — body adds `"maxRetries"`, `"initialBackoff"`, `"claimTtl"` (optional `parkingId`).
- **Stale guard & partition ownership:** Each parking has its own `parkingId`, a failed retry's included. If the aggregate no longer holds the one an action names, the action returns `409 wow.ledger.stale` (`ops.parked.stale` via Ops): re-read the entry before acting. If the receiving node owns the partition, retry/skip runs immediately (`200`, `resolved` or `parked`); otherwise it records the request (`202`, `requested`) for the owner's next scan. A retry the owner receives before its subscription has read up to the parked version yet (a backlog, after a 9.x import say) is recorded as a request too, and runs once it has — unless the entry can only be skipped or the topic no longer holds its offset, in which case the owner refuses it immediately.
- **Webhooks:** Configure `wow.ops.webhook.url`, `wow.ops.webhook.format` (`generic` or `wecom`), and `wow.ops.webhook.events` (`parked`, `exhausted`).
- **Policy startup guard & relay/proxy defaults:** With `wow.query.enabled: false`, any `AccessPolicy` bean or any `ReadAuthorizer` bean other than `ReadAuthorizer.ALLOW_ALL` refuses startup in every mode (including dev profiles and CoSec). Outbound platform console-relay requests strip `Forwarded` and all `X-Forwarded-*` headers, disable redirects and transparent decompression, clamp positive connect timeouts to >= 1 ms, and bypass JVM system proxies (`noProxy()`; `WebhookNotifier` and `InternalHttp` likewise use `NO_PROXY`).

### Cross-context saga rejections & receipts

- An unhandled rejection receipt from another context parks the saga's source aggregate under the **deriving handler's subscription** (not `wow.receipts.<context>`), so retrying re-runs the deriving handler.
- Only a compensation's rejection, or one whose deriving handler is gone, no longer takes the source aggregate or reads a source that cannot be re-read by version, parks under `wow.receipts.<context>` marked `unrecoverable`, until skipped or fixed by a release.
- `wow.commands` / `wow.ledger.commands` parks a command if its receipt could not be written to a missing, too small or unwritable receipts topic — create it, give it at least the partitions of the log of the context that reads it, or grant `Write` on it before retrying; skipping drops the receipt permanently.

## Subscription inspection, failures, rename and rewind

### Inspect subscriptions

`GET /wow/ops/subscriptions` (requires `wow.http.ops.enabled: true` and a cross-tenant caller authorized for `wow:ops.subscriptions`) returns each subscription's group, source (`log` or `topic`), parked count, per-partition position, head, lag, `paused`, `throttled`, `stalledFor`, plus `orphans` (checkpoints whose subscription name no longer exists).

### Distinguish failure modes

| Symptom | Metric / signal | Meaning | Remediation |
|---|---|---|---|
| One aggregate stops, others proceed | `wow.subscription.parked.aggregates > 0` | Poison event, handler bug, or unhandled rejection | Fix cause, then **Retry** in Ops Console or `/wow/ops/parked/retry` |
| Whole partition stops, nothing parks | `wow.subscription.paused.partitions > 0` | Systemic outage (store or downstream unavailable) | Restore dependency; partition probes and resumes automatically. After `wow.subscription.systemic.max-inferred-pause` (1 m) with no classified systemic error, inferred pauses end and failing aggregates park |
| Partition slows down | `wow.subscription.throttled.partitions > 0` | Downstream/store backpressure (429 / wait timeout) | Relieve downstream pressure; do not manually restart |
| One attempt hangs | `wow.subscription.stalled > 0` + `WARN` log naming subscription/partition/aggregate | Attempt ran past `wow.subscription.stalled-after` (1 m default); timeout (5 m default) eventually cancels and parks it unless handler swallows interrupts | Inspect the blocked call from thread dump/trace; fix or raise both timeout and `stalled-after` for legitimately long work |
| Subscription reads nothing in a partition | `subscriptions` health lists it under `failing` | Log or topic unreadable, or a state view cache not checked against the log yet; a `remedy` there means it waits for the operator | Restore what the failure's class names, or do what `remedy` says; the partition goes on by itself |
| Log partition stands still with nothing in flight | `subscriptions` health lists it under `waiting` (`waitingMillis`) | Tail waits at a missing log sequence or an unregistered log table/collection (`wow_log_aggregate`) | Check the node's warning naming the partition and sequence; if a table or collection is unregistered, grant `INSERT` on `wow_log_aggregate` (`insert` on MongoDB) so a node writes the row on next use (never insert a row or placeholder by hand); if a log entry was lost, stop every node and restore a complete backup |
| Backlog grows | `wow.subscription.backlog` rising, `subscriptions` health `DEGRADED` or `catchUpWaitingPartitions > 0` | Handler slower than write rate, or lagging catch-up gated by `wow.subscription.max-catch-ups` (default 4, isolated between local logs and topics) | Profile handler/store indexes; add nodes to spread partitions; raise `max-catch-ups` only if store has headroom |

### Rename vs rewind

- **Identity is `<context>.<processor.function>`.** Renaming a processor/handler class or function creates a brand-new subscription: projections start at the beginning (rebuilding), while sagas/reactors start at the end (skipping missed events), leaving old checkpoints as `orphans` (logged at startup and shown in `GET /wow/ops/subscriptions`).
- **Keep position across a refactor:** Pin the old name with `@Name`.
- **Rewind:** Checkpoints only move forward. To replay from an earlier point, deploy under a new subscription name and configure `wow.subscriptions.[<context>.<processor.function>].start` (`beginning`, `end`, or an ISO-8601 instant). An instant is searched for from each partition's first entry, beside its other work: until it is found, `wow.subscription.backlog` stays above 0 and `wow.subscription.progress` at 0. For sagas/reactors, verify downstream idempotency before replaying; they pass over history imported from 9.x whatever the start.

## On-demand schedules and query index cleanup

- **Immediate schedule triggers** (`wow.http.ops.enabled: true`, authorized):
  - `POST /wow/ops/schedules/run-job` — runs an `@OnSchedule` job once immediately.
  - `POST /wow/ops/schedules/fire-timer` — claims, fires and settles an aggregate's pending timer immediately.
  - Any run of a `SYSTEM` or `SHARDED` job (with or without `tenantId`), that job's timer, its `enable-job`, `reschedule-job` and `disable-job`, and actions on its parked entry take a cross-tenant caller (403 `wow.auth.forbidden` otherwise).
- **Drop unplanned query indexes:**
  - `POST /wow/ops/query-indexes/drop-unplanned` with `{"aggregate": "<context>.<aggregate>"}` (authorized as `wow.query.DropUnplannedIndexes`, for a cross-tenant caller only; unavailable under `ddl: validate` or `none`).
  - Refuses with `409 wow.query.indexes-unsettled` if any planned index is missing, invalid or still building.
  - **Gate:** Only run after **every** node in the service runs the new version — never while older-version nodes are still live and reading the previous index set.
