---
title: The Ops Service and Console
description: Deploy the ops service, connect every service's failure ledger and static topology to it, and use its console to inspect topologies and find, retry and skip parked aggregates.
---

# The Ops Service and Console

Traditional Kafka consumer groups suffer from **head-of-line blocking**: one poison-pill message stalls an entire partition and blocks thousands of healthy entities behind it. Wow solves this at the subscription kernel with **per-aggregate failure parking** — isolating only the failing aggregate in its service's durable failure ledger while every other aggregate in the partition keeps moving ([Subscriptions, failures and replay](../concepts/subscriptions#failures-park-one-aggregate)).

The **Ops Service and Console** aggregate every service's failure ledger and static bounded-context topology into one control plane so operators can:

- **Triage & act surgically** — cluster failures across services, inspect exact versions/errors, and retry, skip, or tune backoff specs on single aggregates or bulk selections.
- **Visualize live service architecture** — explore synced L1 cross-context collaboration maps and drill into L2 aggregate/processor causal chains.
- **Operate safely at scale** — every action names the parking it was decided on (`parkingId`), so an operator never skips unseen events or mutates a stale parking.

## How it fits together {#how-it-fits-together}

```mermaid
sequenceDiagram
    autonumber
    participant S as Owning service
    participant K as Kafka
    participant O as Ops service
    actor Op as Operator
    S->>S: park an aggregate in its own ledger
    S->>K: record it (wow.ops.commands)
    K->>O: the entry's parked aggregate
    Op->>O: retry, skip, mark recoverable, apply a retry spec
    O->>K: system command wow.ledger.* (wow.<context>.commands)
    K->>S: run it on its ledger
    S->>K: record the outcome
    K->>O: the entry is resolved, or the refusal recorded
```

- **The failure ledger and automatic retries stay inside each owning service.** Parking must be as durable as the checkpoint beside it, so each service stores its ledger locally and drives automatic retries independently of whether the ops service is up.
  - The partition owner scans due retries every 10 seconds (`wow.subscription.parked.scan-interval`).
  - Defaults: `10` retries (`max-retries`), `3m` initial backoff (`initial-backoff`, doubling each attempt), and `2m` claim TTL (`claim-ttl`, preventing another owner from duplicating a retry without cancelling in-flight work). Override per subscription under `wow.subscriptions.[<context>.<processor.function>].parked.*` ([Parked aggregates](../guide/failures#parked-aggregates)).
  - The ops service never executes retries itself — it aggregates views across services and dispatches operator commands back to owning services.
- **Services auto-publish ledgers to ops.** Services emit ledger entries to the ops context on parking, retry exhaustion, resolution by a retry, post-operator action, and a 30-second scan (`wow.ops.publish.interval`) that catches up new, changed, resolved, and unacknowledged entries. A resolution that could not be sent is sent again until ops takes it. Two rare cases still leave a resolved entry shown as parked in ops: every node that told ops of the parking stops before it sends the resolution, or, after a partition handover, the new owner ends a parking (by a queued skip or a retry) before a publisher scan of its own listed that parking. A single operator action closes such an entry cleanly: the owning service answers that it no longer holds that parking, and handles nothing again. Each new or changed entry gets a one-shot confirmation re-send after 5 minutes (healing lost or reordered records and host retry-spec rollbacks), and unchanged delivered entries are re-sent once every 24 hours (phase-spread across scans). Ops never self-publishes its own entries — inspect ops's own parked entries directly on its `/wow/ops/parked` route.
  - Under `wow.ops.publish.enabled: auto` (default), publishing starts automatically once the ops command topic exists on the transport (checked at startup and every `wow.kafka.topics.partition-refresh-interval`, 30 seconds), logging `ops takes the failure ledger now: <service> publishes it (the ops publication).` (and `ops does not take the failure ledger: <service> stops publishing it.` if the topic disappears). When `auto` sees the topic return after an absence, standing entries re-publish immediately; after an ops database reset (or a topic recreated between checks), automatic recovery takes up to 24 hours, or restart the owning services to re-publish at once.
  - Without a transport, `auto` stays quiet; `true` always publishes (refusing startup without a transport); `false` disables publishing.
- **Owning services execute `wow.ledger.*` commands.** When an operator acts in the console, the ops saga sends a `wow.ledger.*` system command to the owning service's command topic. The owning service executes it against its local ledger and publishes the new state (or refusal) back.
  - While in flight, the entry shows the action as requested; an action targeting a parking the owning service no longer holds resolves that parking alone without closing a newer parking.
  - Any service publishing its ledger automatically consumes `wow.ledger.*` via `wow.ledger.commands` (from topic end) as long as its command topic exists with `wow.log.partitions` partitions at startup — even when `wow.kafka.command-intake.enabled` is off. (If the topic was created or fixed after startup, restart the node and repeat earlier actions.) Only commands from `wow.ops.publish.context` (`ops` by default) are accepted.
- **Ops pulls static topology from each listed service's `Manifest`.** Ops reads `GET /wow/manifest` on each peer listed under `wow.peers.<context>` (with `contract: manifest` and `url` pointing at the peer's internal port) every 5 minutes (retrying every minute on failure), plus its own local `Manifest`, maps each context to `SyncTopology`, and records it in `ops.topology` without blocking startup.
  - A failed read keeps the last recorded topology, degrades the `opsTopology` health indicator naming the failing context(s) without affecting readiness, and surfaces the failure code alongside each context's last good read time on `GET /ops/topology-reads` (kept in memory per ops node; unknown after a restart until the first good read, and two replicas may report different times).
  - During a rolling upgrade of a peer, alternating reads across old and new pods may append extra topology events until all pods run the new version.
  - Removing a context from ops while it is still listed in `wow.peers` causes it to reappear on the next successful read; remove it from ops's peer list first.

Each ops entry represents one parked aggregate in one subscription:

| Status | Meaning |
| --- | --- |
| `scheduled` | Parked; the owning service will retry it automatically with exponential backoff |
| `exhausted` | Automatic retries are spent; waiting for an operator decision |
| `unrecoverable` | Marked not worth retrying automatically, or skip-only (`skipOnly`, error type `skip-only`) because the source no longer retains the stopped position or because it records a detached `accepted` command without a stored body (`wow.commands.accepted`) |
| `resolved` | No longer parked (retried successfully or skipped). Visible in ops history only; the entry remembers the latest 16 `parkingId`s it saw resolved, so a late record of an earlier parking never reopens it while a new parking does |

## Deploy it {#deploy-it}

The ops service is a standard Wow service on MongoDB + Kafka (or PostgreSQL) behind CoSec, serving its console as static assets. [`deploy/ops`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/ops) contains Helm values for a two-node deployment matching the eShop setup ([Kubernetes](./kubernetes)):

1. Build the container image containing the console (or use a released image).
2. Provision MongoDB and Kafka (for PostgreSQL, layer `values-postgres.yaml` after `values.yaml`).
3. Pre-create the ops topics: `wow.ops.commands` and `wow.ops.receipts` with replication factor `3` and `min.insync.replicas=2` ([Kafka › Durability](./kafka#durability)); `wow.ops.commands` must match the ops log's partition count, and `wow.ops.receipts` must have at least the ops log's partition count. Neither `ops.parked` nor `ops.topology` publishes a state topic (on an upgraded cluster, pre-existing `wow.ops.parked.state` and `wow.ops.topology.state` topics do not block `wow.kafka.ddl: validate` and can be deleted once all ops replicas have rolled).
4. Place the CoSec gateway in front of both the console and ops routes so the gateway verifies tokens and forwards `CoSec-Identity` while the ops service holds no token secrets ([Secure a Deployment](./security#put-the-gateway-in-front)).

Every service sharing that Kafka cluster begins publishing its ledger automatically within `wow.kafka.topics.partition-refresh-interval` (opt out via `wow.ops.publish.enabled: false`). Ensure each service's own command topic exists with its log's partition count before startup so `wow.ledger.commands` binds automatically (otherwise restart after creating it and repeat earlier actions).

For static topology, list each service context in ops's `wow.peers.<context>` with `contract: manifest` and its internal port `url` (under `settings.wow.peers` in [`deploy/ops/values.yaml`](https://github.com/Ahoo-Wang/Wow/blob/main/deploy/ops/values.yaml)). Under Kubernetes `NetworkPolicy`, each listed service's internal policy must admit ops pods (`wow.ahoo.me/service: ops-service` via `networkPolicy.internal.from`, or share `partOf: wow-platform`).

- **Production memory sizing:** `deploy/ops/values.yaml` defaults to `requests.memory: 768Mi` / `limits.memory: 1Gi`. In production clusters handling **100k+ events or parked ledger entries**, raise `wow-ops-server` to at least **`limits.memory: 2Gi`** (for example, `requests.memory: 1536Mi`, `limits.memory: 2Gi`) to avoid OOM under ledger aggregation and topology sync load ([Kubernetes › Memory](./kubernetes#memory)).

## Who may do what {#who-may-do-what}

Operators sign in with a CoSec access token. The ops service reads tenant, subject, and roles from the gateway-verified identity:

<!-- sample: platform/ops/ops-server/src/main/resources/application.yaml#roles -->

```yaml
wow:
  cosec:
    mode: gateway
    # The operators and viewers, tenant-level callers (their scope has no owner): an operator acts on the entries, a
    # viewer reads them, and a principal with neither role reads nothing (403 wow.auth.forbidden). An entry is its
    # tenant's, so no caller's owner restricts its reads: the roles do. The services' ledgers publish every tenant's
    # entries to the platform's tenant, (platform), CoSec's too: the two roles are platform roles, which the edge
    # refuses to a principal of any other tenant.
    tenant-level:
      roles: ops.operator, ops.viewer
```

- **`ops.operator`:** Reads what a viewer reads, executes ledger actions (retry/skip/mark/spec), removes decommissioned contexts from the topology, and alone takes the ops service's own [whole-service actions](./security#whole-service-actions).
- **`ops.viewer`:** Read-only access to parked entries, topologies and their read freshness (`GET /ops/topology-reads`), and the ops service's own subscriptions (`GET /wow/ops/subscriptions`).
- **Cross-scope callers:** The `cosec` profile also lists both roles in `wow.cosec.cross-scope.roles`, since the subscriptions and the whole-service actions concern every tenant. That lets a viewer read the subscriptions, not take the actions: those still need `ops.operator`. A cross-scope role you add there reads nothing by itself.
- **No role / invalid token:** Principals with neither role receive `403 wow.auth.forbidden` on all reads, queries and service routes; invalid or expired tokens return `401` and sign the console out.

**Platform-tenant & internal-command isolation:**

- **Platform roles only (`(platform)`):** Ledgers publish every tenant's parked entries and static topologies (`ops.topology`) into `(platform)` ([Platform roles](./security#platform-roles)). Both `ops.operator` and `ops.viewer` apply *only* to `(platform)` principals — a non-platform tenant principal holding either role receives `403 wow.auth.forbidden` on every route, preventing tenant role admins from viewing other tenants' failures.
- **Using CoSec policy authorization (`wow.cosec.authorizer.enabled: true`):** Policies govern write actions (`ops:Retry`, `ops:Skip`, `ops:MarkRecoverable`, `ops:ApplyRetrySpec` on `parked/<id>`; `ops:RemoveTopology` on `topology/<id>`, [Action names](./security#action-names)) and query paths, while readers still require `ops.viewer` or `ops.operator`. Bind ops policies in `(platform)`'s tenant document (not CoSec's global platform document). Standalone `/wow/ops/parked` routes are authorized as `wow.ledger.*` commands.
- **Internal ingestion commands are locked down:** `ops.parked.RecordParked`, `RecordResolved`, and `RecordActionRefused` are `@InternalCommand` ([Keep a command internal](../guide/aggregates#keep-a-command-internal)) — `404` on the public port and refused to all external callers on the internal port (only ledgers and the ops saga emit them). `ops.topology.SyncTopology` is also `@InternalCommand` (`404` publicly; accepted on the internal port exclusively from `Caller.service`, `403` otherwise).

## Work with the console {#work-with-the-console}

- **Overview:** Live dashboard refreshing every 15 seconds — parked totals (windowed and overall), counts by status (`Needs attention`, `Scheduled`, `Unrecoverable`, `Resolved`), parked trends over time, and top failure clusters, contexts, and failing subscriptions. Click any KPI to jump straight into its queue.
- **Queues & Analytics:** Preset record views (_Needs attention_, _Scheduled_, _Unrecoverable_, _Resolved_, _Parked_, _All_) and built-in analyses (_Parked by context_, _Failure clusters_, _Top failing subscriptions_, _Parked over time_) with full filtering, sorting, and grouping.
- **Entry Detail:** Error type (`state.errorType`, including `skip-only`) and the whole sanitized reason (no stack traces or sensitive field values: [What a parked aggregate records](../guide/failures#what-a-parked-aggregate-records)), target aggregate and stopped version, attempt count vs. retry spec, latest operator action/outcome, and full history timeline.
- **Surgical Actions:** Execute on a single entry or bulk selection with explicit confirmation listing affected services, contexts, and subscriptions:
  - **Retry** (with reason) replays events from the stopped version forward, including newer events. Not offered on a skip-only entry; ops refuses it with `409 ops.parked.skip-only`.
  - **Skip** (with reason) advances past parked events — choose skip only when the subscription's side effect is unnecessary or compensated elsewhere. For an entry of `wow.transport-sink.<aggregate>`, other services never receive the skipped versions and mostly cannot notice the gap ([Kafka](./kafka#topics)); avoid skipping it, and if you must, list the versions held back first, find every Wow reader from `source.context` and `source.aggregates` in the services' Manifest baselines (an empty `source.aggregates` matches every aggregate of `source.context`) plus any external consumers in the topic's ACL, and tell each one to check.
  - **Mark recoverable** and **Apply retry spec** (max retries, initial backoff, claim TTL using `PT3M`, `3m`, or `1h 30m`; the form refuses an invalid count itself; the service refuses invalid counts and durations with `400 wow.command.invalid` or `wow.command.malformed`, and the form comes back with each refused field marked).
  - **Stale-parking protection:** Every console action names the displayed parking (`parkingId`, shown in the entry's detail). Each parking has its own, a failed retry's included, so if the aggregate parked again in the meantime, ops rejects with `ops.parked.stale` and the owning service with `wow.ledger.stale`. Direct API `skip` calls *require* `{"parkingId": "<the entry's parkingId>"}` (`400 wow.command.malformed` if omitted); direct `retry`, `mark-recoverable`, and `apply-retry-spec` calls may omit it. A blank one is refused with `400 wow.command.invalid`.
- **Topology (`/#/topology`):** Interactive static bounded-context map built from `Manifest` snapshots pulled by ops (`POST /ops/topology/snapshot/query`), with per-context read freshness from `GET /ops/topology-reads`:
  - **L1 Context Map:** All bounded contexts and cross-context edges (events, async commands/`derives`, sync calls/`calls`, receipts, schedules, plus commands referenced by class and system commands (`wow.*`) under an unnamed-context placeholder) with a right-hand contract inspector and per-context freshness badges. When the last read fails with no loaded contexts, the page reports an unknown estate instead of empty guidance.
  - **L2 Context Inside:** Drill down via _Inspect Inside_ to inspect inbound/outbound peer boundaries (including command receipts, with one-click jump to peers), aggregate cards (commands → `produces` → events), `SAGA`/`Projection`/`Reactor` processors, search (showing the first 12 matches and how many more are hidden), layer filters (marked on the Layers button and noting hidden items instead of "none"), and handler-level causal chain highlighting.
  - Operators (`ops.operator`) can remove decommissioned contexts — remove them from ops's `wow.peers` list first so the next read does not restore them; local `manifest.json` files can also be imported in-browser for offline preview.
- **Shared views (`view-store-service`):** By default (`wow.console.view-store.enabled: false`), saved views stay local to the browser, each caller's (tenant and user) apart. Set `wow.console.view-store.enabled: true` on the ops server (discovered via `GET /console-config.json`) and either route `/view-store/**` through your gateway (optionally via `wow.console.view-store.base-path`) or set `wow.console.view-store.upstream-url` for server-side relay (`wow.console.view-store.timeout`, default 15 s). The server-side relay refuses internal `Wow-` headers, attaches `X-Content-Type-Options: nosniff` and `Referrer-Policy: no-referrer` on normal and refused responses, and propagates fatal JVM errors rather than translating them to `502`. Keep `GET /console-config.json` reachable without authentication on any gateway in front of the console: the console refuses to start if that read fails with anything other than `404`.

## Without the ops service {#without-the-ops-service}

Any individual service can expose its own operational endpoints on the public port by enabling `wow.http.ops.enabled: true` (off by default):

- **Parked-entry routes (all `POST`, data in body so long tenant/aggregate IDs never break gateway path limits):**
  - `POST /wow/ops/parked/list` (`{"subscription", "after", "limit"}`, all optional)
  - `POST /wow/ops/parked/entry`
  - `POST /wow/ops/parked/retry`, `/skip`, `/mark-recoverable`, `/apply-retry-spec`
  - Request body identifies the entry with `{"subscription": "<context>.<processor.function>", "context": "…", "aggregate": "…", "tenantId": "…", "id": "…"}` plus action fields (`parkingId`, which every returned entry carries, `recoverable`, retry spec). Unknown fields and `Wow-Scope` headers are rejected with `400` (`tenantId` lives in the body; listings return all tenants the caller reaches).
  - Authorized via `CommandAuthorizer` as `wow.ledger.Read` and `wow.ledger.*` (without one, all routes return `403` and log a startup warning), and kept to the aggregate's own owner, space and `AccessPolicy` boundary before the authorizer is asked ([Authorize commands](./security#authorize-commands)). Actions on `SYSTEM`/`SHARDED` cross-tenant jobs require a cross-scope caller ([Actions that concern every tenant](./security#whole-service-actions)). Entries of another context's aggregates (not served by this node) cannot be acted on here, and entries under an `AccessPolicy` with no readable state are never shown here — deploy the Ops service to operate on those entries.
- **Subscriptions inspection (`GET /wow/ops/subscriptions`):** Read-only view of all subscriptions on the service — key, group (`service`, `group` as `<context>` / `topic:<topic>` / `intake:<context>`, and optional `incarnation`), source (`log` or `topic`), parked count, per-partition positions/heads/lags, `paused`/`throttled`/`stalled` (`stalledFor` ISO-8601 duration, no aggregate ID), and orphaned checkpoints (`orphans`). Requires a cross-tenant caller (`403` otherwise) and is authorized as route `wow:ops.subscriptions`.
- **On-demand schedule and timer triggers (`POST /wow/ops/schedules/run-job`, `POST /wow/ops/schedules/fire-timer`):**
  - `POST /wow/ops/schedules/run-job` (`{"context", "job"}` plus optional `"tenantId"`, `"aggregateIds"`, `"partition"` for `SHARDED` jobs, and `"now"` ISO-8601 instant) runs an `@OnSchedule` job immediately (`dispatched` when advancing a due pending slot's `wow.schedule.TickJob`, otherwise `executed` or `no-work` in-process without moving the tick timer).
  - `POST /wow/ops/schedules/fire-timer` (`{"context", "aggregate", "id", "key"}` plus optional `"tenantId"` and `"now"`) claims, fires, and settles an aggregate's pending timer immediately.
  - Authorized via `CommandAuthorizer` (`decidesOperational`) as `wow.schedule.RunJob` and `wow.schedule.FireTimer`; unscoped runs or tick timers of `SYSTEM`/`SHARDED` jobs require a cross-scope caller ([Actions that concern every tenant](./security#whole-service-actions)).

### Query indexes {#query-indexes}

Schema upgrades leave superseded query indexes in place so older-version nodes keep reading them ([PostgreSQL](./postgresql#manage-the-schema), [MongoDB](./mongodb)). Once all older nodes have stopped, operators drop obsolete managed indexes with `wow.http.ops.enabled: true`:

- **Drop endpoint:** `POST /wow/ops/query-indexes/drop-unplanned` with `{"aggregate": "<context>.<aggregate>"}` drops snapshot and log query indexes no longer planned by the calling node and returns `{"dropped": [...]}`.
- **Safety checks:** Drops *only* when every planned index for that aggregate type is ready on the node (otherwise drops nothing and returns `409 wow.query.indexes-unsettled` listing missing/invalid/building indexes; `404` if the type has no managed indexes). Nodes list unplanned indexes at startup and count them in readiness `queryIndexes` (without marking the node unready). On PostgreSQL, inspect all managed indexes via: `SELECT tablename, indexname FROM pg_indexes WHERE schemaname = current_schema() AND indexname ~ '__wq_[0-9a-f]{16}$'`.
- **Authorization & DDL:** Authorized as cross-tenant operational action `wow.query.DropUnplannedIndexes` (`403` without an operational authorizer or for single-tenant callers). Disabled under `ddl: validate` and `ddl: none`.

**Direct ledger action semantics & concurrency rules:**

- **`parkingId` fencing:** `skip` *requires* `{"parkingId": "<the entry's parkingId>"}` (`400` if missing); `retry`, `mark-recoverable` and `apply-retry-spec` accept it optionally (always sent by Ops Console); a blank or `null` one is refused with `400` everywhere. Read it from the entry (`/list` and `/entry` return it). Stale requests return `409 wow.ledger.stale`, checked atomically right before execution so a newer parking is never discarded. Pending partition-owner requests are dropped automatically if the aggregate parks again under a new `parkingId` (preserved if the same parking moves across partitions).
- **Synchronous vs. queued execution:** Returns `200` (`resolved` or `parked`) when executed directly by the partition owner, or `202` (`requested`) when queued for the owner's next scan (every 10 s default — also queued if the owner receives a retry before the subscription has caught up to the parked event, unless the entry can only be skipped or the topic no longer holds its offset). The owner claims queued requests for `claimTtl` (default 2 min) so crashed nodes hand off cleanly after expiry. `mark-recoverable` and `apply-retry-spec` write the ledger immediately.
- **No lost events under lease-stall races:** Even if a stalled former owner resolves a parking after another node took the partition, no held-back events are lost: nodes record held-back ranges in the ledger before advancing checkpoints, and the active owner detects the missing parking (on next event or scan), warns, re-parks, and replays held-back entries (at-least-once; a late skip may be undone and re-parked; unretainable sources stay parked for skip; skip-only entries clear cleanly).
- **Never delete a ledger row manually — always skip it:** Manually deleting a ledger entry leaves held-back entries unprocessed until the owner detects it on the next event or within 30 scans (~5 min) — and if the node stops or hands off the partition first, those entries are permanently lost.
- **Wire casing:** All wire values (`outcome`, `status`, `request`, `recoverable`) are lowercase.

## Rename and rewind {#rename-and-rewind}

A subscription's identity is `<context>.<processor.function>` (using `@Name` if present, otherwise class/function name), keying its checkpoints, parked entries, and settings:

- **Renaming creates a brand-new subscription.** Sagas and reactors start at the end (skipping unprocessed events); projections start at the beginning (rebuilding their read model). Old parked entries remain stranded under the old name.
- **Keep position with `@Name`:** Pin the original class or function name via `@Name` (there are no aliases).
- **Orphan warnings:** Every node logs `Subscription group <group> has checkpoints of subscriptions it no longer has: …` on startup, and `GET /wow/ops/subscriptions` surfaces them under `orphans`. Pin the name if the restart was accidental.
- **New name is the only rewind:** Checkpoints never move backward. To reprocess from an earlier point, deploy under a new name with `wow.subscriptions.[<context>.<processor.function>].start` set to `beginning`, `end`, or an instant ([Rebuild and Replay](./replay)) — remembering that sagas/reactors will re-emit commands and side effects.

## Webhooks {#webhooks}

Services can push real-time alerts when an aggregate parks or exhausts retries:

- **Configuration:** Set `wow.ops.webhook.url`, `wow.ops.webhook.format` (`generic` for Wow JSON or `wecom` for WeCom / WeChat Work robots), and `wow.ops.webhook.events` (`parked` and/or `exhausted`). The default notifier dials the webhook URL directly and ignores JVM proxy settings (`NO_PROXY`); a service behind an egress proxy declares its own `WebhookNotifier` bean with the webhook's URL and an `HttpClient` configured for that proxy, and leaves `wow.ops.webhook.url` unset: with it set, the default notifier runs beside the bean and still dials directly.
- **JSON payload (`generic`):** `{"event", "service", "group", "incarnation", "at", "entry", "text"}`, where `service`/`group`/`incarnation` match `GET /wow/ops/subscriptions` (`incarnation` omitted for log groups), `at` and all timestamps in `entry` are epoch milliseconds, and `text` is a human-readable Markdown summary.
- **Safe Markdown escaping & delivery diagnostics:** Rejection messages may echo client text (never embed sensitive data in rejections). The Markdown summary (`text` / WeCom body) collapses entries to one line, backslash-escapes CommonMark metacharacters (`` \ ` * _ ~ [ ] < ``), and inserts a zero-width space after every `<` to neutralize WeCom tags like `<@all>` or `<font>` (raw IDs live unescaped in `entry`; bare URLs may still auto-link in chat clients). Webhook delivery failures report only the HTTP status and response body length (or the WeCom `errcode`), never echoing receiver response bodies.
