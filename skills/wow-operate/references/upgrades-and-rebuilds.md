# Rolling Upgrades, Snapshot Rebuilds, Access Walks and Replay

## Rolling upgrades within Wow 10.x

Adjacent minor versions (`10.N` and `10.N+1`) and patches within a minor interoperate side by side during a rolling update. Upgrade **one minor version at a time** and let each rollout complete before starting the next.

### Pre-upgrade checklist

1. **Format & contract check:** Verify the service's Manifest compatibility check passed (`checkWowManifest`) and no incompatible `wow_format` jump is skipped. Never edit `wow_format` manually.
2. **Two-release discipline for domain changes:**
   - **Event schema breaking change:** Deploy readers with `@Upgrade` from revision `n` to `n + 1` first; only after every node runs it, deploy writers emitting `n + 1`.
   - **Retiring an event:** Release 1 stops producing the event (keeping class & sourcing); Release 2 adds it to `@AggregateRoot(retiredEvents = [...])`.
   - **Adding a command property:** Upgrade receiving service nodes before clients, sagas, peers or schedules send the new property (unknown properties are refused with `400 wow.command.malformed` / `unknown-property`; note stored self-context schedules are read leniently by older nodes, so finish the rollout before scheduling commands using the new field).
   - **New schedule rule or cron syntax:** Roll out readers before writers; if a timer fails on an older node during rollout and exhausts `wow.timers.max-attempts`, it parks under `wow.timers.sends` and can be retried after rollout completes.
   - **Processor/handler rename:** Confirm `@Name` pins any existing subscription whose checkpoint must carry over; otherwise expect orphan-checkpoint warnings.
3. **Upgrade order across components:**
   - Upgrade **CoSec gateway** before services when path/id rules tighten.
   - Upgrade **service nodes before clients** (public port rejects unknown `Wow-*` headers from newer clients with `400`).
   - Upgrade **target services before calling services** when adding command properties or query features (peer reads fail closed with `400`).
4. **Shared-store safety during mixed minors:**
   - Do **not** call `POST /wow/ops/query-indexes/drop-unplanned` until 100% of nodes run the new version.
   - On Elasticsearch under `ddl: validate`, apply additive mappings for new `@Access` or searchable fields before rolling out nodes.
   - On CoCache, clear stale pre-upgrade entries after adding `@Sensitive` masking to an existing field.
   - Verify Jackson 3.1/3.2 alignment (`checkWowJackson` and startup check); mismatched Jackson minors refuse startup.
   - Ensure the OTel Collector has `memory_limiter` configured and headroom for dual-node metric series during rollout.

## Snapshot rebuilds

### 1. In-place rebuild via `@AggregateRoot(stateRevision = n)`

- Deploying a raised `stateRevision` claims the snapshot table at `n` and rewrites snapshots page by page in the background (`wow.snapshot.rebuild.page-size`, `wow.snapshot.rebuild.max-pages`).
- Older-version nodes continue writing at their revision during rollout; the store prevents them from overwriting already-rebuilt snapshots.
- While rebuilding, snapshot queries and descriptors carry `Wow-Rebuilding: true`. Completion logs: `The snapshots of <type> in <store> are rebuilt at state revision <n>.`
- **Unreadable aggregates do not block completion:** An aggregate whose history fails replay is parked under `wow.snapshot.rewrite` (logged once, counted in `wow.maintenance.skipped`, no automatic retries). Once a fix deploys, retry the parked entry to rewrite that snapshot.

### 2. Targeted rebuild on request

To rewrite specific aggregate snapshots from the log (for example after a bug fix without raising `stateRevision`):

```bash
curl -X POST "http://<service>/<context>/<aggregate>/wow.snapshot.rebuild-snapshot" \
  -H "Content-Type: application/json" \
  -d '{"ids": ["agg-1", "agg-2"]}'
```

Requires a `CommandAuthorizer` allowing the operational system command `wow.snapshot.RebuildSnapshot` (403 otherwise).

### 3. Recovering a removed or emptied snapshot table (`generation` renewal)

If a snapshot table/collection/index was dropped while `wow_snapshot_table` still records it:
- Queries fail closed with `409 wow.query.dataset-unavailable` (never serving empty data).
- Command loads fall back to log replay; snapshot writes skip the type without parking.
- Restoring the table manually does **not** unmark `removed`.

**Recovery procedure (also applies to an emptied table via `TRUNCATE` / `deleteMany`):**

1. **Wait for any active `stateRevision` rebuild to finish** (do not renew a generation while an in-place revision rebuild is running long maintenance rounds).
2. **Delete the broken/stale table** (on Elasticsearch, delete the concrete index `<name>--1`, not just the alias). Under `ddl: validate` or `none`, create the empty table/index first.
3. **Raise the generation key** above the value in the error log (default is `1`, so first renewal is `2`; never lower it):
   - Primary snapshot table: `wow.aggregates.[<context>.<aggregate>].snapshot.generation`
   - Separate query copy: `wow.aggregates.[<context>.<aggregate>].query.snapshot.generation`
4. **Rolling-restart every node.** The first node at the raised generation recreates/resets the table record and starts a backfill subscription (`wow.snapshot[:<store>]#<aggregate>@<n>`). Queries carry `Wow-Rebuilding: true` until caught up; procedure finishes once every node runs the raised generation.

## Access attribute walks

Adding/removing `@Access` attributes or raising `@AggregateRoot(accessRevision = n)` (when derivation logic changes without changing attribute names/types) triggers a background **access walk** once the last node of the previous access schema stops.

- **Ordering:** The walk waits until `wow.access` and any stamping Sink (an Elasticsearch events index, a ClickHouse sink) have checkpointed past the walk's heads, then stamps the log, all snapshot stores, the Elasticsearch events index, and ClickHouse's `_state` aggregate by aggregate.
- **ClickHouse's `_state` is walked too**, so the datasets over it follow the walk and no rebuild is needed after it; the rows of `_state_events` and `_events` keep what they were written with.
- **Pacing & tuning:**
  - Defaults: `wow.access.walk-share` (`0.25`), `wow.access.walk-rate` (`500` aggregates/s), `wow.access.walk-batch` (`100`).
  - Automatically backs off (halving down to 1/8 of `walk-share`) under write pressure when the store's adaptive query bound is active (disabled if `wow.query.max-concurrent` is fixed).
  - On PostgreSQL, raising `walk-share` in a maintenance window mainly costs CPU; on **MongoDB**, full speed roughly doubles median command latency, and the first commit to an unstamped aggregate triggers unthrottled `wow.access` stamping — schedule new `@Access` attributes off-peak on MongoDB and lower `walk-share` if command latency spikes.
- **Monitoring:** Watch `wow.access.walk.pending` (`1` while pending or during mixed-schema rollout), `wow.access.walk.walked` (registry total), `wow.access.walked` (per-node counter), and `wow.access.stamped`. Estimate remaining aggregates against a snapshot count query (`{"kind": "count", "filter": {"op": "match-all"}}`) or `version = 1` log count.
- **Failures:** Unreadable aggregates park under `wow.access.walk` (`wow.maintenance.skipped`, kind `access-walk`) without blocking the walk; retry after deploying a fix. An aggregate parked under `wow.access` or a stamping Sink does not block it either: its retry stamps the copy that subscription writes once more (the log for `wow.access`, its own index for a Sink), and parks it under `wow.access.walk` when its history cannot be read or that store refuses the stamps.
- **Same Sinks on every node:** Raise the generation of a stamping Sink, or add one, only while `wow.access.walk.pending` reads `1` for none of the types it writes; when that cannot wait, stop every node and start them all with the new configuration instead of rolling them; after a node of another access schema stopped, only once the walk is claimed (next line).
- **An older node came back:** Keep one of the nodes that ran beside it up until a node logs `The access walk of <type> is claimed for the schema [...]` after it stopped, for each type that the log holds streams of and whose access schema differs between the two versions, normally within a minute: from then on the log records the walk that is left, and any node resumes it. While such nodes keep coming back, the walk starts over each time and does not complete (`wow.access.walk.pending` stays `1`): stop them.

## Projection replay and backups

- **Rebuild a projection side-by-side:** Deploy the projection under a new subscription name targeting a new table/index -> wait for `wow.subscription.backlog == 0` and `wow.subscription.progress == 1` -> switch reads -> remove old projection and drop old table. Never replay sagas or reactors blindly unless all effects are verified idempotent.
- **Backups:** Always back up the event log, checkpoints, leases, failure ledger, reservations and timers **together** at a consistent point. Snapshots and warehouse/search copies can be rebuilt from the log if lost; restoring a stale snapshot table alongside a newer log requires raising `generation`. After a restore, delete the Redis keys of every type listed in `wow.cocache.publish` before the nodes start: they refuse to start on a cache that names a commit the log no longer holds.
