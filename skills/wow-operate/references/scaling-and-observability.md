# Scaling, Health Probes, Metrics and Alerting

## Cluster, partitions and scaling

- **Partitions:** `wow.log.partitions` defaults to `64` for a new log (power of two up to `4096`) and **cannot change once the log is created**; when unset, an existing log keeps the persisted count it was created with (setting another value or mixing counts across publishing contexts refuses startup). With `N` nodes, each owns ~`partitions / N` partitions. Adding nodes beyond `partitions` adds no partition owners (extra nodes only forward commands).
- **Forwarding & internal port:** Any node can receive a command and forwards it over the internal port to the partition owner. Restrict the internal port strictly to cluster peers via `NetworkPolicy` (never expose publicly); verify `wow.node.address` is reachable between pods (in dev profiles it defaults to `127.0.0.1` unless `wow.internal.host` is set).
- **Failover & graceful drain:** Graceful shutdown hands off partitions cleanly before closing connections; size Kubernetes `terminationGracePeriodSeconds` to cover drain. An abrupt node crash holds leases until `wow.cluster.lease-ttl` (10 s) expires, then surviving nodes acquire the partitions and resume subscriptions from checkpoints.

## Node backpressure limits

| Limit key | Default | Exceeded behavior |
|---|---|---|
| `wow.executor.max-in-flight` | `4096` | `429 wow.command.busy` with `Retry-After` |
| `wow.executor.lane-capacity` | `1024` | `429 wow.command.busy` for that hot aggregate (split work across aggregates; one aggregate is serial by design) |
| `wow.cluster.max-in-flight-per-node` | `1024` | `429 wow.command.busy` on forwards to that owner (`wow.command.forward.failures`, `wow.outcome=busy`) |
| Store concurrent queries (`wow.query.max-concurrent`) | Adaptive: 25%–50% of shared append pool (min 2), 100% of dedicated query pool, or 16 | `429 wow.query.busy`; adaptive bound halves automatically under write pressure |
| `wow.query.dataset.max-concurrent` | `8` (fixed) | Short queue, then `429 wow.query.busy` |
| `wow.subscription.max-in-flight` | `1024` | That subscription takes no more entries of the partition until its oldest unfinished one is done |
| `wow.subscription.max-catch-ups` | `4` | Lagging subscriptions >512 entries behind wait their turn (separate pools for local logs and topics; already-caught-up live subscriptions read immediately) so live commands keep DB connections (`catchUpWaitingPartitions` shows queued partitions) |

`429` with `Retry-After` is intentional backpressure, not an error. Sagas throttle live handlings and parked retries separately on backpressure and park an aggregate once `wow.subscription.backpressure.max-attempts` (20) refusals or `wow.subscription.retry.max-in-place-duration` (5 m) are spent on one entry.

## Actuator health probes and fatal states

Endpoints (with Spring Boot Actuator): `/actuator/health/readiness`, `/actuator/health/liveness`, and `/actuator/health/wow`. Details (`management.endpoint.health.show-details`) expose only counts, states, times, names and exception class names.

| Component | `DOWN` (fails readiness unless noted) | `DEGRADED` (stays ready; alert) |
|---|---|---|
| `node` | Starting, draining, stopped, or met a fatal JVM error | — (stays `UP` with `unmodelledLogTypes` and non-refusing startup `failedChecks` listed in details) |
| `stores` | Write-path store failing for `wow.health.stores.down-after` (15 s) | Failed within `wow.health.stores.window` (1 m) |
| `secondaryStores` | Never fails readiness (read-only/search store outage degrades reads only) | Failed within `wow.health.stores.window` (1 m) |
| `ownership` | Lease store down, or node owns none of its share past `wow.health.ownership.handover-grace` (1 m) | Unbalanced share, recent lease failure, or `steppedOut`. Details include `missing`: sorted list of target partitions in this node's share it does not currently own while running and not stepped out (during handover or lease-store trouble; omitted when empty) |
| `topics` | Peer topic still joining (when `wow.health.topics.required: true`) | Joining with `wow.health.topics.required: false`, or a command topic whose `partitions` is not `expectedPartitions` (see `backends-triage.md` before any restart) |
| `queryIndexes` | Part of `/actuator/health/readiness` under `ddl: auto` while any planned `@QueryIndex` is missing, invalid, or still building | — (counts `unplanned` indexes without failing readiness) |
| `subscriptions` | Never fails readiness | Lag >= `10,000`, parked >= `100` or rising, paused partition, failing partition read (`failing`), `unread` (no head of the log or topic could be read; lag omitted and backlog gauges frozen), `unreadPartitions` (only those topic partitions' heads could not be read; lag covers the others and those partitions' backlog gauges stay frozen), or stalled attempt (`stalled-after` 1 m) |
| `schedules` | Never fails readiness | Undeclared `SYSTEM`/`TENANT` job ticks retrying on this node (`unknownJobs`: `<context>.<job>`); clears on hand-off or `disable-job` |
| `maintenance` | Never fails readiness | A snapshot table whose incomplete snapshots only a node of a newer release can rewrite, once this node has kept leaving it alone for 15 m without settling: `<store>/<context>.<aggregate>` with `incomplete`, `fields` (`<Event>:<class>.<field>`, or `many` past 128), `stuckMillis` and `waitMillis`; clears once the table seals |
| `loops` | Never fails readiness | A background loop whose rounds have kept failing for `wow.health.stores.down-after` (15 s), even while the store's probe answers: timers, subscription `checkpoints` and `parked scan`, lease and membership upkeep, snapshot maintenance, refreshes and startup audit, access walks, ledger publishing, job starts, command topic `partition check of <topic>` (broker unreachable; last known topic state stands meanwhile), peer topic `partition refresh of <topic>` (reported as `ownership/<group>/partition refresh of <topic>` when refreshing partition count or incarnation fails), sampler. Listed as `<component>/<name>/<loop>` with `failingMillis`, `failures`, `lastError`; its WARN line has the trace |
| `sinks` | Never fails readiness | Present when the node runs sinks: failed startup preparation, unwritten `wow_catalog` rows (names tables + missing columns or exception class; absent `wow_catalog` stays `UP`), or superseded `_state_flat` view lacking expected columns (not part of readiness) |
| `wowDatasetCatalog` | Never fails readiness (`DOWN` when initial catalog polls fail with no LKG snapshot; `OUT_OF_SERVICE` while initial sync is pending) | Present when `wow.query.dataset.catalog.enabled: true`: `DEGRADED` (`catalog-unreachable` while polls fail after initial sync or serving LKG, or while the catalog refuses the full feed due because its snapshots are rebuilding or behind (incremental polls continue), `catalog-feed-incomplete` while the last answer holds a publication that names no dataset (nothing is removed for being absent or saved to LKG, and every poll is full until it is gone), `lkg-persist-failed` when the last LKG write failed, or when `failedCommits` is non-empty) |
| `queries` | Never fails readiness | Present when the node queries stores or serves datasets: failed adaptive query limit evaluation (`evaluationFailures` / `lastEvaluationFailure`) or failed `QueryDatasets` listener commit (`datasetCommitFailures` / `failedDatasetCommits`); recovers to `UP` on next clean evaluation/commit. Also reports `observerFailures` / `lastObserverFailure` in details without changing status when a `QueryObserver` throws |
| `executor` | — | Running at >= 90% of `max-in-flight`, or detached `accepted` commands with `waitingForLedger > 0` or `overflow > 0` |
| `liveness` | **Fails liveness alone:** stuck for `wow.health.liveness.stall-timeout` (3 m), fatal JVM error, or an ended internal loop. Never fails for a store outage or drain | — |

- **Fatal JVM errors (`OutOfMemoryError`, `InternalError`, `UnknownError`):** Never retried or parked; `node` and `liveness` go permanently `DOWN`, `wow.node.fatal.errors` increments, and the node steps out of lease groups to hand off partitions. Always run JVMs with `-XX:+ExitOnOutOfMemoryError`. (`StackOverflowError` is not fatal — it retries and parks like a handler bug.)
- **ZGC in a memory-limited pod (`-XX:+UseZGC`):** Set `-XX:SoftMaxHeapSize` below `-Xmx` so ZGC collects earlier and returns unused heap (never below `-Xms`). The heap may still grow to `-Xmx`: size the container limit for `-Xmx` plus metaspace, direct memory, code cache, thread stacks and collector overhead. Wow sizes its caches from `Runtime.maxMemory()` (`-Xmx`), not from the soft limit.
- **Ended background loop (`ended` in liveness):** Uncaught error such as `LinkageError` kills a loop and fails liveness; if it is `lease renewals`, `heartbeat` or `read the members`, the node also steps out of its lease groups (`steppedOut`).

## Key metrics, logging and alerts

Requires `wow-observability` (`wow.observability.enabled: true` by default).

### High-priority alert signals

| Signal | Threshold / condition | First diagnostic action |
|---|---|---|
| Readiness `DOWN` | Persisting > 2–3 m | Check `/actuator/health/wow` (`stores` vs `ownership` vs `topics`) |
| `wow.node.fatal.errors` | `> 0` | Check ERROR log for OOM/fatal error; verify heap sizing and `-XX:+ExitOnOutOfMemoryError` |
| `wow.node.step.failures` | `> 0` | Non-fatal startup check, upkeep, or stop step failed (by step and exception class); check `node` `failedChecks` in `/actuator/health/wow` and startup WARN logs |
| `wow.snapshot.rejections` | `> 0` | Stored snapshot rejected as undecodable, diverged from the log, or ahead of it (by context, aggregate, store, reason); verify after a restore or upgrade (`upgrades-and-rebuilds.md`) |
| `wow.subscription.parked.aggregates` | `> 0` (especially `exhausted` / `unrecoverable`) | Open Ops Console or `POST /wow/ops/parked/list`; fix root cause before retry |
| `wow.subscription.paused.partitions` | `> 0` sustained | Read subscription logs for systemic store/downstream error; check store health |
| `wow.subscription.failing.partitions` | `> 0` for 5 m | Check `failing` under `subscriptions` in `/actuator/health/wow` (names partition and failure class); inspect log store or broker |
| `wow.subscription.stalled` | `> 0` | Read WARN log naming subscription, partition and aggregate; capture thread dump / trace |
| `wow.subscription.backlog` & `wow.subscription.lag` | Growing | Check handler latency, `throttled.partitions`, store indexes, or add nodes |
| `wow.subscription.offset.gaps` | `> 0` | Increase Kafka topic retention; verify `wow.kafka.offset-gap` |
| `wow.command.topic.mismatches` | Increasing | A command topic gained partitions or was deleted: commands on the added ones are read by no node. Do not restart nodes; recover the topic (`backends-triage.md`) |
| `wow.reservation.losses` | `> 0` | A commit reserved a key that is no longer its own: `wow.reservation` parked its aggregate, unrecoverable. The ERROR log and the parked reason name the namespace and both aggregates (or that nobody holds the key), never the key. Either have the parked aggregate release the key by a command, then retry the entry; or free the key, skip the parked entry, and have the parked aggregate reserve it again by a command so `wow.reservation` confirms it into `conf` |
| `wow.command.hook.failures` | `> 0` | A decide function's `onAppendFailure` (`wow.kind=compensation`) or `afterAppend` (`wow.kind=after-append`) hook threw; each action is tried once. Inspect the WARN log (names command id, command type, aggregate and reason) or failed command error log, and reconcile any outside act whose undo failed |
| `wow.snapshot.incomplete` | `> 0` for longer than a rollout takes | Snapshots lack event fields no running node's classes know (after a rollback or an import); their table stays `rebuilding`. Read the field names under `maintenance` in `/actuator/health/wow` (up to 128, or `many`); the log line `leaves … snapshots to a node of a newer release` names up to 5. Check whether the stored events hold values in them, then roll forward to a release that reads them, or name them in `@JsonIgnoreProperties` and redeploy. Each node that tried reports the table: take the max, not the sum |
| `wow.timer.delay` | Growing | Check node load, timers store latency, and `wow.timers.*` backlog |
| `wow.timer.overdue` | Growing | Due timers are not sent, including those in retry backoff (`wow.timer.delay` records only those that fire); failing reads omit the series and surface in `loops` as `reads of <context>`: read `loops` in `/actuator/health/wow`, then check the timers' store and their targets |
| `wow.command.refusals` (`error.type=wow.command.busy`) | Sustained | Check `wow.command.duration` and store append latency; scale nodes or store, or split hot aggregate |
| `wow.query.limit.current` | Dropping repeatedly | Inspect store write pressure; consider dedicated query pool, read replica (answers may lag: `backends-triage.md`), or indexes |

### Command timeouts & structured logs

- `504 wow.wait.timeout`: wait expired; **command may have committed** — retry with the **same** `Wow-Request-Id` and inspect lagging/parked subscriptions in the wait chain.
- `504 wow.command.decide-timeout`: decision exceeded `wow.executor.decide-timeout` (2 m default); **nothing committed** — check WARN log for slow query or call inside decide.
- `503 wow.command.unknown`: commit outcome unknown (forward/broker/store timeout, a `SHARDED` job command only some instances took with `taken`/`total` extensions and reasons in `detail`, or a newer node's status this one does not know: finish the upgrade) — safe to retry with the **same** `Wow-Request-Id`.
- `500 wow.aggregate.history-incomplete`: the aggregate's log lost a version or holds one twice; **nothing committed** and retries fail alike — inspect the ERROR log (`NonContiguousHistoryException`) and restore a complete event-log backup.
- Structured loggers: `wow.command.rejection` (rejections at INFO, admission refusals at DEBUG) and `wow.saga.rejection` (accepted saga rejections at INFO).
- **OTel Collector sizing:** Always place `memory_limiter` first in every Collector pipeline and size memory for rolling-upgrade peaks (new + old node series overlap; e.g., 1.5 GiB limit for an 8-service 2-node cluster prevents OOM metric gaps).

### Persistent `Wow-Freshness: behind` triage (snapshot queries)

Rule out the four causes of `Wow-Freshness: behind` on snapshot queries in order (parked entries and refused Elasticsearch rewrites outrank `rebuilding`):

1. **Parked entries:** Check `wow.subscription.parked.aggregates > 0` (tagged by `wow.subscription`) or `POST /wow/ops/parked/list` (Ops Console) across the query snapshot subscription, active/configured backfill subscriptions, and `wow.snapshot.rewrite` / `wow.snapshot.rewrite:<store>` (`/actuator/health/wow`'s `subscriptions` component covers running subscriptions only, not `wow.snapshot.rewrite`). Fix the cause and retry parked entries. (After retrying an older-shape snapshot under `wow.snapshot.rewrite` on an already-sealed table, `behind` clears at the next hourly shape check or on node restart.)
2. **Subscription lag:** On the partition's owning node, confirm via `GET /wow/ops/subscriptions` that a partition's `position` is still below the `head` observed at least 1 minute earlier (a growing `wow.subscription.backlog` is a hint, not proof); check `/actuator/health/wow` (`ownership`, `subscriptions`) for unowned, `paused`, `stalled`, `waiting` (see `ops-and-subscriptions.md`), or `failing` partitions.
3. **Elasticsearch rewrite skipped refused documents:** Check node `ERROR` logs and the snapshot index mapping's `_meta.wow_rewrite`. If the mapping rewrite skipped HTTP 400 refused documents, `_meta.wow_rewrite` stays owed on `ddl: auto` nodes even after those aggregates are rewritten: write each refused aggregate with values fitting the mapping and then **restart or roll one `ddl: auto` node** so it loads the schema afresh, reruns the rewrite, and clears `_meta.wow_rewrite` — or rebuild the index (`backends-triage.md`).
4. **Older `schema_fingerprint` on stored snapshots:** When parked entries = `0`, partition ownership and checkpoints are healthy, and any Elasticsearch mapping rewrite finished cleanly (no refused document in the node logs, `_meta.wow_rewrite` cleared; the rewrite does not update `schema_fingerprint`), first rule out a `wow.snapshot.rewrite` retry or targeted rebuild completed within the last hour (those clear at the next hourly shape check or node restart). Otherwise distinguish two cases:
   - **Unraised `stateRevision`:** Inspect the deployed release's `manifest/baseline.json` (or `GET /wow/manifest` on the internal port, or on the public port when `wow.http.manifest.enabled: true`) for `state.fingerprint` and `snapshot.stateRevision` (omitted when still `1`) against recent `*State` changes. Raise `@AggregateRoot(stateRevision)` (updating the Manifest baseline) and roll out to rebuild upfront (a table-level rebuild sealing triggers an immediate re-check: `rebuilding` → `unknown` briefly → `current`; `upgrades-and-rebuilds.md`).
   - **Skipped rewrite entry:** A previous `wow.snapshot.rewrite` entry was skipped, leaving an older-shape snapshot behind. For a replay or store-write failure, fix the defect and run the targeted snapshot rebuild request (`upgrades-and-rebuilds.md`; `behind` clears at the next hourly shape check or node restart). If it was parked because `The log holds no stream of it.`, a targeted rebuild leaves the snapshot unchanged — confirm the log is complete, then raise `stateRevision` so the rebuild parks it again and **Retry** the entry to delete the orphan snapshot (prefer Retry over Skip for this reason in the first place), or delete the table and raise its generation.
