# Rolling Upgrades, Snapshot Rebuilds, Access Walks and Replay

## Rolling upgrades within Wow 10.x

Adjacent minor versions (`10.N` and `10.N+1`) and patches within a minor interoperate side by side during a rolling update. Upgrade **one minor version at a time** and let each rollout complete before starting the next. A node refuses to start (or to be activated from standby) beside a live node of its service on another major version or more than one minor version away, naming it. Going back two or more minors is not a rolling update: stop every node of the service first, then start the older version. After a hard kill, wait out `wow.cluster.member-ttl` (10 s default) for the stale member record to expire before starting again.

### Pre-upgrade checklist

1. **Format & contract check:** Verify the service's Manifest compatibility check passed (`checkWowManifest`) and no incompatible `wow_format` jump is skipped. Never edit `wow_format` manually.
2. **Two-release discipline for domain changes:**
   - **Event schema breaking change:** Deploy readers with `@Upgrade` from revision `n` to `n + 1` first; only after every node runs it, deploy writers emitting `n + 1`.
   - **Retiring an event:** Release 1 stops producing the event (keeping class & sourcing); Release 2 adds it to `@AggregateRoot(retiredEvents = [...])`.
   - **Adding a command property:** Upgrade receiving service nodes before clients, sagas, peers or schedules send the new property (unknown properties are refused with `400 wow.command.malformed` / `unknown-property`; note stored self-context schedules are read leniently by older nodes both when setting and when firing timers, and `checkWowManifest`/`updateWowManifestBaseline` print a rollout notice when a command scheduled by this service's Manifest gains a field — finish the rollout before scheduling commands using the new field).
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
- While rebuilding (including access-only snapshot rebuilds and mixed deployments), snapshot queries and descriptors carry `Wow-Freshness: rebuilding` (or `behind` if an entry of the type is parked). Completion logs: `The snapshots of <type> in <store> are rebuilt at epoch <e> (state revision <n>).`
- **Unreadable aggregates do not block completion:** An aggregate whose history fails replay is parked under `wow.snapshot.rewrite` (or `wow.snapshot.rewrite:<store>` for non-default snapshot stores; logged once, counted in `wow.maintenance.skipped`, no automatic retries). Once a fix deploys, retry the parked entry to rewrite that snapshot.
- **`Wow-Freshness: rebuilding` without a raised `stateRevision`:** an older node that reads an event without a new field writes an incomplete snapshot (`schemaFingerprint` ends in ` without <Event>:<class>.<field>`), and its table rebuilds until a node that knows the field has rewritten it. Finish the rollout; the freshness returns to `current` by itself, with nothing to retry or rebuild by hand. After a full rollback, or for an imported field that no release reads, it stays until a newer node runs again or a release names the field in `@JsonIgnoreProperties` on the class.
- **`Wow-Freshness: behind` on older-shape snapshots:** if a `*State` schema changed (including adding a nullable field with a `null` default) without raising `@AggregateRoot(stateRevision)` — or if a `wow.snapshot.rewrite` entry was skipped leaving an older-shape snapshot behind — untouched snapshots keep an older `schema_fingerprint` (stripped of ` without `) and the startup and hourly snapshot-shape check (`unknown` until the first check answers) keeps reporting `Wow-Freshness: behind` until every older-shape snapshot is rewritten (on a snapshotted aggregate, whenever `state.fingerprint` moves at an unchanged `stateRevision`, `checkWowManifest` and `updateWowManifestBaseline` name the next `stateRevision`: in a field-level rewrite notice or, when none applies, in the `Wow-Freshness: behind` shape notice; one bump per release is enough when batching several PRs). On Elasticsearch under `ddl: auto`, the automatic mapping rewrite keeps `_source` unchanged and does **not** replay events or update `schema_fingerprint`, so even a clean rewrite (no refused document logged, `_meta.wow_rewrite` cleared) leaves queries `behind`. Raise `@AggregateRoot(stateRevision)` and roll out to rebuild untouched snapshots upfront: a table-level change (such as a rebuild or backfill settling, or table removal) wakes the shape check immediately (`rebuilding` → `unknown` briefly → `current`), whereas a single-aggregate `wow.snapshot.rewrite` retry on a sealed table or targeted rebuild request below clears `behind` at the next hourly shape check (or on node restart).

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
- Queries fail closed with `409 wow.query.dataset-unavailable` (never serving empty data), under every `ddl`. When the message names `query-data-source` instead, no table was removed: the PostgreSQL `DataSource` the queries read through does not see it, so correct that and raise nothing.
- Command loads fall back to log replay; snapshot writes skip the type without parking (not under `ddl: none`, where only the queries look).
- Restoring the table manually does **not** unmark `removed`. Under `ddl: none` nothing marks it: an empty table put back is served at once, as if there were no snapshots, so follow the `none` order below.

**Recovery procedure (also applies to an emptied table via `TRUNCATE` / `deleteMany`):**

1. **Wait for any active `stateRevision` rebuild to finish** (do not renew a generation while an in-place revision rebuild is running long maintenance rounds).
2. **Delete the broken/stale table** (on Elasticsearch, delete the concrete index `<name>--1`, not just the alias). Under `ddl: validate`, create the empty table/index first.
3. **Raise the generation key** above the value in the error log (the key defaults to `1`, but the record may be higher, since Wow raises it itself when a type or a store returns; never lower it):
   - Primary snapshot table: `wow.aggregates.[<context>.<aggregate>].snapshot.generation`
   - Separate query copy: `wow.aggregates.[<context>.<aggregate>].query.snapshot.generation`
4. **Rolling-restart every node.** The first node at the raised generation recreates/resets the table record and starts a backfill subscription (`wow.snapshot:<store>#<aggregate>@<n>`, the default store's name too). Queries carry `Wow-Freshness: rebuilding` until caught up; procedure finishes once every node runs the raised generation.

**A type or a store that returns needs no key:** after a rollback to a release without the type, a switch back to a store used before, or a copy's store made the default one, the first node to start marks the table `rebuilding`, warns `The snapshot table of <type> in the store <store> may miss commits`, and fills the table again (raising the generation for a backfill when the store's subscription has checkpoints or another live node lacks the writer, else letting the store's own subscription catch up from 0). If it stays rebuilding, another node is still up that was already running, lacks the type, has snapshots disabled, or writes to another store: restart or stop those the warning names. A gap from before the first start that kept this record (or from rolling back to a release older than it) is not found; raise the generation for it.

**Under `ddl: none`** the store creates nothing and never records `removed`, so neither roll nor create the table while a node serves its queries (an empty one would be answered from at once). In this order: stop every node that serves the type's queries; create the table (PostgreSQL), the index `<name>--1` behind its alias (Elasticsearch) or the collection **with `owner_ix`** (MongoDB); raise the generation; start the nodes.

## Access attribute walks

Adding/removing `@Access` attributes or raising `@AggregateRoot(accessRevision = n)` (when derivation logic changes without changing attribute names/types) triggers a background **access walk** once the last node of the previous access schema stops.

- **Ordering:** The walk waits until `wow.access` and any stamping Sink (an Elasticsearch events index, a ClickHouse sink) have checkpointed past the walk's heads, then stamps the log, the Elasticsearch events index, and ClickHouse's `_state` aggregate by aggregate. Snapshot stores update their access attributes independently through snapshot maintenance (deriving from stored state without log replay when the state revision matches, reporting `Wow-Freshness: rebuilding` until sealed).
- **ClickHouse's `_state` is walked too**, so the datasets over it follow the walk and no rebuild is needed after it; the rows of `_state_events` and `_events` keep what they were written with.
- **Pacing & tuning:**
  - Defaults: `wow.access.walk-share` (`0.25`), `wow.access.walk-rate` (`500` aggregates/s), `wow.access.walk-batch` (`100`).
  - Automatically backs off (halving down to 1/8 of `walk-share`) under write pressure when the store's adaptive query bound is active (disabled if `wow.query.max-concurrent` is fixed).
  - On PostgreSQL, raising `walk-share` in a maintenance window mainly costs CPU; on **MongoDB**, full speed roughly doubles median command latency, and the first commit to an unstamped aggregate triggers unthrottled `wow.access` stamping — schedule new `@Access` attributes off-peak on MongoDB and lower `walk-share` if command latency spikes.
- **Monitoring:** Watch `wow.access.walk.pending` (`1` while pending or during mixed-schema rollout), `wow.access.walk.walked` (registry total), `wow.access.walked` (per-node counter), and `wow.access.stamped`. Estimate remaining aggregates against a snapshot count query (`{"kind": "count", "filter": {"op": "match-all"}}`) or `version = 1` log count.
- **Failures:** Unreadable aggregates park under `wow.access.walk` (`wow.maintenance.skipped`, kind `access-walk`) without blocking the walk; retry after deploying a fix. An aggregate parked under `wow.access` or a stamping Sink does not block it either: its retry stamps the copy that subscription writes once more (the log for `wow.access`, its own index for a Sink), and parks it under `wow.access.walk` when its history cannot be read or that store refuses the stamps.
- **Same Sinks on every node:** Raise the generation of a stamping Sink, or add one, only while `wow.access.walk.pending` reads `1` for none of the types it writes; when that cannot wait, stop every node and start them all with the new configuration instead of rolling them; if an older node ran beside the walk, raise `accessRevision` with it (next line).
- **No node of an older access schema beside a newer one** once the newer one's walk has begun: `wow_log_aggregate.access_walk` records the newer schema, or a newer node logged `The access walk of <type> is claimed for the schema [<schema>]`. A full rollback, every newer node stopped, is allowed: the older version walks again if that walk had begun. If it had not, or an older node ran all the same, the staying nodes as a rule warn and walk again: keep them running until `wow.access.walk.pending` reads `0`, and if all of them were replaced before that, raise `accessRevision` as below. Take away a version that keeps coming and going (a crash loop): it delays the end of a walk. After a rollback before that walk had begun which no older node stayed up through, none warns and nothing is pending. Only this is sure, and it is what to do then: once the other version's nodes are gone, raise `accessRevision` of every type whose schema differs to a number no version has run with, and roll the nodes. In an ordinary rolling deployment the previous version's nodes log that warning too, once a type: as long as the newer walk had not begun, do nothing.

## Projection replay and backups

- **Rebuild a projection side-by-side:** Deploy the projection under a new subscription name targeting a new table/index -> wait for `wow.subscription.backlog == 0`, `wow.subscription.progress == 1`, and zero parked entries for the subscription -> switch reads -> remove old projection and drop old table. Because removing a subscription is a breaking Manifest change, `checkWowManifest` fails until `updateWowManifestBaseline -Pwow.manifest.allowBreaking` records it once it is the only break listed. Never replay sagas or reactors blindly unless all effects are verified idempotent.
- **Backups:** Back up the event log, unique-key reservations, creation claims, timers, failure ledger, checkpoints, leases and `wow_format` **together**, in one consistent backup. Derived stores, caches and published topics are rebuilt or reset, not restored (a lost snapshot, warehouse or search copy: raise the generation that fills it; sinks have their own keys and defaults: `backends-triage.md`). To restore, follow the one runbook step by step, not this summary: [Backup and Recovery](https://wow.ahoo.me/operate/backup#restore-a-database). It covers:
  - stopping every node first, and starting them only after the Redis keys, topics and derived stores below are dealt with;
  - deleting the Redis keys of the `wow.cocache.publish` types **and** of the reader-only `StateViewCache` types, and flushing or restarting every running reader's local L2 cache;
  - draining downstream consumers, then recreating the published `*.state` Kafka topics, never `*.commands` or `*.receipts`;
  - clearing external derived stores (snapshots, events indices, warehouse) and raising their generations (after the start, watch `wow.snapshot.rejections` for rows that were missed);
  - what the startup safety net misses. For `wow-cocache`, a node refuses to start only when it finds a stored `commit:<partition>` marker whose commit the log lacks. Absent markers (`INFO` when a type has none) or unreadable ones (`WARN`) let it start, and reader-only types are never checked, so a clean start does not prove the caches were cleared.
