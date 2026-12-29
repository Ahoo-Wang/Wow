---
title: Rebuild and Replay
description: Rebuild read models and snapshots from the log, the only fact; a new subscription from the beginning, snapshot rebuilds by revision or by request, and the access attributes of streams written before them.
outline: deep
---

# Rebuild and Replay

**The log is the only fact** — rebuild read models, snapshots, search indexes, and ClickHouse warehouses online from the event log without migration scripts or downtime. Because every derived store converges from the immutable log, Day-2 schema changes, store migrations, and recovery become routine background operations rather than risky maintenance windows.

## Which rebuild do I need? {#which-rebuild-do-i-need}

| Scenario | Mechanism | Downtime? | Runbook |
| --- | --- | --- | --- |
| New or redesigned projection read model | Deploy under a new subscription name (`@Name`) writing to a new table/index | None | [A read model: a new subscription](#a-read-model-a-new-subscription) |
| Aggregate state structure changed | Raise `@AggregateRoot(stateRevision = n)` and roll out | None | [Snapshots: raise the state revision](#snapshots-raise-the-state-revision) |
| Fix specific corrupted snapshots | `POST …/wow.snapshot.rebuild-snapshot` with aggregate IDs | None | [Snapshots: rebuild some on request](#snapshots-rebuild-some-on-request) |
| Move snapshots to a new store or add an ES copy | Configure `.query.snapshot.store` → `.snapshot.store` | None | [A new snapshot store](#a-new-snapshot-store) |
| Snapshot table dropped, deleted, or emptied | Raise `.snapshot.generation` / `.query.snapshot.generation` | None (`ddl: auto`/`validate`); brief stop under `ddl: none` | [Fill it again: raise its generation](#fill-it-again-raise-its-generation) |
| New access attribute or changed derivation | Automatic access walk (or raise `@AggregateRoot(accessRevision = n)`) | None | [Access attributes](#access-attributes) |
| Rebuild ClickHouse warehouse tables | Drop mismatched tables and raise the sink generation | None | [The warehouse](#the-warehouse) |
| Rebuild all derived stores while preserving the event log | Drop derived snapshot/ES/ClickHouse stores and raise their generations (leaving `wow_log__*` and Saga/reactor checkpoints untouched) | None for PostgreSQL/Elasticsearch/ClickHouse under `ddl: auto`/`validate`; brief stop for MongoDB snapshots or `ddl: none` | [Log-preserving full derived-store rebuild](#log-preserving-full-derived-store-rebuild) |
| Replay aggregates parked by a handler failure | Fix root cause, then retry via Ops Console or `/wow/ops/parked` | None | [Parked aggregates](#parked-aggregates) |

## A read model: a new subscription {#a-read-model-a-new-subscription}

A projection's position is its subscription checkpoint, so rebuilding a read model is simply deploying the projection under a fresh subscription name:

1. **Deploy under a new name** (a new class or `@Name`) targeting a new table or index. Without an existing checkpoint, a projection starts at the beginning of the log and backfills history automatically.
   - To start from a specific timestamp instead, set `wow.subscriptions.[<context>.<processor.function>].start` to an instant: on first startup, each partition scans once from the beginning without handling events until the first entry written at or after that instant, then processes every entry from that point onward regardless of written timestamp. The scan runs beside the partition's other work, so the node starts and takes commands meanwhile; until it ends, the backlog stays above `0` and the progress at `0`, so step 2 holds for it as it stands.
2. **Wait for catch-up:** confirm `wow.subscription.backlog` drops to `0`, `wow.subscription.progress` reaches `1`, and nothing of this subscription is parked (a parked aggregate is passed over on admit, so a backlog of zero alone does not say every commit was written).
3. **Cut reads over** to the new table or index.
4. **Retire the old projection** and drop its old store. Because removing a subscription is a breaking change in the Manifest, verify it is the only listed break and run `updateWowManifestBaseline -Pwow.manifest.allowBreaking`.

Old and new read models run side by side until cut-over, so readers never see a half-built table. A projection of another context's published stream starts at the earliest record that topic still retains rather than the whole history: the publisher sets the topic's retention ([Reading other contexts' streams](./kafka#reading-other-contexts-streams)), so compare the new store with the old one before you drop the old store. Reactors and sagas are never replayed this way by default: a new reactor or saga starts at the *end* of the log so deploying it never repeats past side effects or commands.

## Snapshots: raise the state revision {#snapshots-raise-the-state-revision}

When stored snapshots can no longer be deserialized into the new state or lack newly derived fields, raise `@AggregateRoot(stateRevision = n)` and deploy ([Evolve Events](../guide/event-evolution#change-the-state-s-structure)). Wow rebuilds stored snapshots in place in the background:

1. **Claiming during a rolling update.** New-revision nodes claim the snapshot table at revision `n` with a monotonic claim `epoch` (and `accessSchema`). Old-revision nodes keep writing at their older revision while the store prevents them from overwriting rebuilt snapshots and marks any older-epoch or refused writes pending so the table stays rebuilding. Every rewrite uses a four-field tag compare-and-set (`version`, `epoch`, `schemaFingerprint`, `staleVersion`) so a concurrent write is never clobbered.
2. **Single-leader background rewrite.** One node at a time rewrites the table's snapshots from the log (or derives access attributes directly from the stored state in one read when only the access schema changed), page by page. A snapshot computed without an event field that the rewriting node does not recognize holds the table in rebuilding state for a release that knows that field ([What an older node does with a new field](../guide/event-evolution#what-an-older-node-does-with-a-new-field)).
3. **Atomic seal after a clean scan.** Once a clean scan from the first key finds only parked snapshots (and none missing an event field) and no node of another model revision or access schema remains, the node atomically seals the table via whole-record compare-and-set (including the table's `marks` counter):
   - Any concurrent mark made since the scan began bumps `marks`, so the seal CAS is refused and the node restarts from the first key.
   - When the seal succeeds, the rebuild finishes and logs `The snapshots of <type> in <store> are rebuilt at epoch <e> (state revision <n>).`
   - *Mixed deployment visibility:* Snapshot queries report `Wow-Freshness: rebuilding` throughout a mixed deployment and during an access-only snapshot rebuild until the table seals. If a state schema changed without raising `stateRevision`, queries report `Wow-Freshness: behind` (checked at startup and hourly) while any stored snapshot still carries the older shape; raising `stateRevision` rebuilds the table and ends `behind` once sealed.
4. **Handling unrewritable snapshots (parking).** A broken aggregate never blocks the rest of the table:
   - Snapshots whose history fails to replay (unreadable event, throwing sourcing function), whose rewrite is rejected by the store for its own data, or whose log holds no stream are parked in the failure ledger under `wow.snapshot.rewrite` (or `wow.snapshot.rewrite:<store>` for non-default snapshot stores), logged once (`The snapshot-rewrite of <type> skipped <aggregate> (<reason>)`), and counted in `wow.maintenance.skipped` (`kind = snapshot-rewrite`).
   - Transient store outages, overload, or slowness do **not** park aggregates: the run stops and resumes where it left off on the next round.
   - Once only parked snapshots remain (and none missing an event field), the table is marked rebuilt; while any entry of the type remains parked in `wow.snapshot.rewrite` (or `wow.snapshot.rewrite:<store>`), snapshot queries report `Wow-Freshness: behind` (and return to `current` once resolved or skipped). A parked snapshot stays at its older revision: queries return it like any unrewritten snapshot, while commands replay the log and fail at the same point.
   - Parked entries are **not** retried automatically ([Parked aggregates](#parked-aggregates)). After deploying a fix that can read the history again, retry the entry to rewrite the snapshot at the table's revision and resolve it (retrying on a node of a different revision defers it to nodes at the claimed revision). Skipping resolves the ledger entry while leaving the snapshot pending and keeping the skip count.

## Snapshots: rebuild some on request {#snapshots-rebuild-some-on-request}

To rewrite specific snapshots from the log (for example, after fixing a state-computation defect):

```bash
curl -X POST "http://<service>/<context>/<aggregate>/wow.snapshot.rebuild-snapshot" \
  -H "Content-Type: application/json" \
  -d '{"ids": ["SO-261031-1", "SO-261031-2"]}'
```

This endpoint sends the system command `wow.snapshot.RebuildSnapshot` through normal admission, so your authorizer controls access; on the public port it returns `403 wow.auth.forbidden` unless an authorizer explicitly evaluates Wow operational commands ([Authorize commands](./security#authorize-commands)). A built-in subscription rewrites each named snapshot from the log across every target store. Any ID whose history cannot replay or whose write is rejected by a store is parked under that store's `wow.snapshot.rewrite` subscription (`wow.snapshot.rewrite:<store>` for non-default stores, [Snapshots: raise the state revision](#snapshots-raise-the-state-revision)), while the remaining IDs succeed normally.

## A new snapshot store {#a-new-snapshot-store}

Whenever an aggregate type first writes to a snapshot store — whether switching its primary store (`wow.snapshot.store` or `wow.aggregates.[<context>.<aggregate>].snapshot.store`) or adding a query copy (`.query.snapshot.store`, such as Elasticsearch beside PostgreSQL) — Wow backfills it from the beginning of the log:

- A brand-new store's own snapshot subscription starts at the beginning of the log.
- If the target store's subscription has already advanced past the beginning (including the default store) — or during a rolling restart while live nodes do not write to it yet — a dedicated backfill subscription catches that aggregate type up and stops once both it and the store's own subscription have caught up.
- While backfilling, snapshot queries report `rebuilding`, uncached commands replay the log until their snapshot is written, and the old store remains untouched.

**Throttling large backfills on shared stores:** By default, backfills run unthrottled at each store's own concurrency. During large multi-service rebuilds on a shared database, bound backfill writes per node and bounded context with `wow.snapshot.backfill.max-concurrent-writes` (`0` bounds none), `wow.snapshot.backfill.write-rate` (average snapshots/second actually written, with bursts up to `slots × wow.snapshot.write-batch`; `0` bounds none), and `wow.snapshot.backfill.write-share` (average wall-time share between `0.001` and `1.0`, backing off automatically as store latency rises). Divide your target cluster budget by the node count, and set `write-rate` above the node's live commit rate for any backfilling type so the backfill can catch up instead of staying `rebuilding`. These knobs govern both dedicated backfill subscriptions and a brand-new store's or query copy's initial backfill (including new commits of a type still being filled) until marked caught up, while live steady-state writes of already-caught-up types are never throttled. Enabling any throttle also bounds concurrent in-flight backfill entries per node and context to `slots × wow.snapshot.write-batch` (`slots` is `max-concurrent-writes`, `1` when only `write-share < 1.0`, or `2` when only `write-rate > 0`); pacing waits run outside handler timeouts so queued entries do not time out or park, though a low `max-concurrent-writes` on a slow store can lengthen partition hand-overs while an active batch awaits its write permit.

**Move a primary snapshot store in two steps:** Because a command's default wait finishes only once the aggregate type's *own* snapshot store writes the commit, switching in one step can cause wait timeouts while the new store catches up (even though commands commit). Instead:

1. Point `.query.snapshot.store` to the new store first and wait until snapshot queries no longer report `rebuilding`. (A type whose queries already read a copy keeps that key and moves in one step.)
2. Switch `.snapshot.store` to the new store. Prefer the aggregate type's own key in step 2 to `wow.snapshot.store`: a copy's store that becomes the default store is written by another subscription from then on, so its tables are filled once more, from where the copy stood, and queries report `rebuilding` until that is done.

**Returning to a previously used store, or to an aggregate type:** A store misses what is committed while a type is kept elsewhere, and so does the table of a type that a rollback to an earlier release took away. Wow records which snapshot subscription writes which table, so nothing needs to be raised by hand: the first node that writes the table again marks it `rebuilding`, logs a warning that it `may miss commits`, and fills it from the log — raising its generation for a dedicated backfill whenever the store's subscription has checkpoints or another live node lacks the writer, or letting the store's own subscription catch up from the beginning at the current generation when it has no checkpoints yet.

- **After a partial rollback, restart every node.** A node that was already running does not run the new backfill in the partitions it owns, so the table stays `rebuilding` until each of them has restarted or stopped; the warning names them.
- **A live node without the type or writing to another store holds the mark back.** No table is marked caught up while another live node of the context runs without the type, with snapshots disabled, or writing it to another store.
- **Rolling back to a release older than this record is not recorded.** Older releases do not update the writer rows, so their rows stay marked written; after rolling forward again, raise `snapshot.generation` (or `query.snapshot.generation` for a copy) to refill ([Fill it again: raise its generation](#fill-it-again-raise-its-generation)).
- **Do not run two store configurations side by side** beyond a rolling restart: each writes only its own stores, and each start of the other one fills its tables again.
- **Renaming the default snapshot store counts as moving to another store**, so its tables are filled again.
- **The first start that keeps this record takes already-backfilled tables as they are,** while an unbackfilled `SUBSCRIPTION`-filled table beside a live member lacking the writer switches to a new-generation backfill. A gap from before this record still needs its generation raised ([Fill it again: raise its generation](#fill-it-again-raise-its-generation)).

## A snapshot table removed under its record {#a-snapshot-table-removed-under-its-record}

Each store creates an aggregate type's snapshot table (Elasticsearch index, PostgreSQL table, or MongoDB collection) *before* registering it in `wow_snapshot_table`, and never silently recreates it afterward. If the table disappears while its record exists, Wow refuses to serve stale empty results:

- **Queries are refused** with `409 wow.query.dataset-unavailable`, naming the type and cause (and logging the store).
- **Commands and strong state reads keep working** by replaying the event log.
- **Writes stop safely:** the snapshot subscription skips the type's entries without parking aggregates; neither [rebuild requests](#snapshots-rebuild-some-on-request) nor raised state revisions write to it or mark it rebuilt.
- **Errors and `removed` state:** nodes log an `ERROR` at startup and upon detection naming the type, store, and generation key to raise ([below](#fill-it-again-raise-its-generation)), marking the record `removed` for every node.
- **Restoring the table alone does not re-enable it** (whether from backup or by hand): once marked `removed`, it stays refused until its generation is raised to backfill from the log — except under `ddl: none`, where nothing writes `removed` ([below](#fill-it-again-under-ddl-none)).

**How each backend detects removal:**

- **PostgreSQL & Elasticsearch:** Detected on first startup use or at the first runtime statement hitting the missing table/index (write, query, or PostgreSQL load). No aggregate is parked and nothing is recreated.
- **MongoDB:** Detected at the next record check (a `wow.snapshot.maintenance-interval` round, rebuild request, access walk page, or in-place rebuild page). Until then, MongoDB auto-recreates collections on write and queries return post-recreation writes. Wow treats the `owner_ix` index (created with the collection before recording the table) as the collection marker — dropping `owner_ix` alone marks the collection removed ([MongoDB](./mongodb#the-collections)). Emptying a table in place (delete-by-query, `TRUNCATE`, `deleteMany`) does *not* count as missing.
- **Under `ddl: none`:** Queries are refused identically, but no node writes `removed`. On Elasticsearch/PostgreSQL, a query missing the table checks the record; on MongoDB, every query checks the record and `owner_ix` on the primary (two short reads). Writes fail on Elasticsearch/PostgreSQL or recreate the collection without `owner_ix` on MongoDB. Because `removed` is never persisted, recreating an empty table while nodes are running serves empty results immediately without error — always follow [Fill it again under `ddl: none`](#fill-it-again-under-ddl-none) with nodes stopped. Always pre-create snapshot tables (including `owner_ix` on MongoDB) before starting nodes; a table with no record has never been used and answers empty.

### Fill it again: raise its generation {#fill-it-again-raise-its-generation}

Every snapshot table record holds a `generation` (starting at `1`). Raising it launches a fresh backfill subscription, named after the store, the default one too (`wow.snapshot:<store>#<aggregate>@<n>`; generation 1 is `…#<aggregate>`). Wow raises it itself when a type or a store returns ([A new snapshot store](#a-new-snapshot-store)), so the record can stand above the key:

1. **Delete the table (or leave it deleted).** On Elasticsearch, delete the concrete index `<name>--1` directly because aliases cannot delete indices ([Elasticsearch](./elasticsearch#rebuild)). A kept table is *not* cleared — backfill overwrites older versions with each aggregate's latest log state, leaving rows not exceeded by or absent from the log untouched. Always delete the table first if it may contain data absent from the log (for example, after a point-in-time log restore or cross-environment copy). Restoring a snapshot table from backup alone is insufficient because nodes skipped entries while it was refused ([Backup and Recovery](./backup#what-to-back-up)).
2. **Raise the generation key** above the value reported in the error: `wow.aggregates.[<context>.<aggregate>].snapshot.generation` for the primary table, or `.query.snapshot.generation` for a query copy. The key's default is `1`, but the record may be higher: go by the error or, for a table emptied in place, by the record's generation, which nodes log at startup when their key is below it. A key raised only to the record's own generation fills nothing.
3. **Roll-restart nodes one by one.** The first node starting at the higher generation recreates the table and resets its record (clearing `removed`, setting the new generation, and starting backfill while keeping `stateRevision` and rebuilding state). Queries return `rebuilding` until catch-up completes.
4. **Verify completion.** The table serves queries again once the backfill marks caught up and has zero parked aggregates (retry or skip any parked entry). The procedure is complete once every node runs the raised generation. Any node still on a lower generation logs both numbers once (at startup or on its next maintenance round after renewal), as a warning, or as information when its key is at the default `1`, and the record's higher generation wins.

**Operational assumptions and edge cases:**

- **Matching maintenance intervals (`wow.snapshot.maintenance-interval`):** Unrestarted nodes skip entries until their next maintenance round reads the renewed record. To cover that window safely, Wow waits at least two rounds after first observing the new generation before checking against fresh log heads and marking the table caught up.
- **Avoid overlapping with in-place state-revision rebuilds:** A node running a long maintenance round — such as an in-place `stateRevision` rebuild (`wow.snapshot.rebuild.max-pages` × `wow.snapshot.rebuild.page-size` per table sequentially) — or a paused node can skip entries past those heads, leaving affected aggregates stale until their next event or a [rebuild request](#snapshots-rebuild-some-on-request). Wait until every `stateRevision` rebuild logs `The snapshots of <type> in <store> are rebuilt at epoch <e> (state revision <n>).` before raising a generation (or raise it once more after the rebuild finishes).
- **Safe properties:** Command loads are never disrupted (missing/older snapshots always replay from the log); lowering a generation is ignored with a one-time log entry rather than refused; a concurrent node noticing a missing table during renewal never overwrites the new generation with `removed` (atomic check on generation + non-removed state).
- **Housekeeping & store quirks:** Earlier generation backfill checkpoints remain visible in startup orphan warnings while the new backfill runs. A table emptied in place (delete-by-query, `TRUNCATE`, `deleteMany`) uses the exact same generation bump (Wow cannot auto-detect an emptied table). A table first claimed while a generation key is already raised claims at `1` then renews once. A generation whose backfill already ran, left by a store that was deleted with its records say, is passed over for the next one, so the record can end above the key.
- **DDL modes:** Under `ddl: validate`, renewal refuses a missing table just like first use — pre-create it, then restart. Under `ddl: none`, follow the stopped-cluster order below.

### Fill it again under `ddl: none` {#fill-it-again-under-ddl-none}

Under `ddl: none`, Wow creates neither tables nor MongoDB's `owner_ix`, and never persists `removed` — so creating an empty table while nodes are running causes immediate empty query answers. Do **not** roll node by node; follow this exact order:

1. **Stop every node serving queries for the aggregate type.** Any node left at the lower generation would answer from the empty table without `rebuilding` until its next maintenance round.
2. **Create the table manually** matching `ddl: auto`: table + indexes on PostgreSQL, concrete index `<name>--1` behind its alias on Elasticsearch, or collection + `owner_ix` on MongoDB.
3. **Raise the generation key** (`snapshot.generation` or `query.snapshot.generation`).
4. **Start the nodes.** The first node resets the record and backfills from the beginning of the log while queries report `rebuilding`.

Nodes log this same sequence with the exact table name on the first refused query.

## Access attributes {#access-attributes}

Every committed stream, snapshot, and sink record stores the aggregate's access attributes (including owner and space). Whenever a commit changes them, the built-in `wow.access` subscription stamps the new attributes across all earlier streams of that aggregate (and Elasticsearch's event sink stamps its earlier event documents) so historical queries always reflect current ownership. Each stream in the log and in an Elasticsearch events index ends with the attributes of the latest `(accessVersion, accessEpoch)` pair, whatever order the stamps arrive in, also when a commit comes while they are stamped.

Streams imported from 9.x carry no access attributes initially and are hidden from access-policy, owner, and space event queries until stamped by each aggregate type's background **access walk**:

**1. Lifecycle & claiming**

- **When a walk starts:** A node claims a walk when the type's log has no walk recorded, or holds a walk for a *different* access schema (declared attribute names, types, multiplicity, and `accessRevision`) and no node of that old schema remains. Rolling out a new attribute therefore begins walking automatically as soon as the last old-version node stops.
- **No wasted walks on fresh types:** A type with no streams yet is not walked and creates no empty table/collection. First append (or startup query-index creation) marks the walk completed for the current schema with zero stamping. For types without a store yet, nodes check after 1 round, backing off exponentially up to 16 rounds (~80 seconds at default interval). Imports claim a walk as soon as first streams land (replacing an empty creation walk), while already-running nodes stamp imported streams via `wow.access`. After 9.x migration, `migrate-data snapshot` stamps history upfront and marks each walk complete when every instance completes without unread fields on an `@Access` type (otherwise it leaves the walk open for V10 nodes, or warns when a catch-up leaves new streams unstamped on an already-completed walk; see [The access attributes](../migrate/data#_7-the-access-attributes)).
- **No node of an older access schema beside a newer one** once the newer one's walk has begun (the log's registry records the newer schema, or a node logged `The access walk of <type> is claimed for the schema [<schema>]`). A full rollback stopping every newer-version node is allowed: if that walk had begun, the older version walks history again and becomes the newer one. If it had not begun, if an older node ran alongside all the same, or if the newer version created a type's store while the older one still ran, staying nodes warn (naming the type), hold `wow.access.walk.pending = 1`, and walk again from the start once the other version's nodes are gone — keep them running until it reads `0` (if all were replaced before then, raise `accessRevision` below). A flapping version (such as crash-looping pods) delays completion and must be removed. After a rollback before the walk began where no older node stayed up throughout, nothing warns and nothing is pending: once the other version's nodes are gone, raise `@AggregateRoot(accessRevision = n)` on every type whose access schema differs to an unused number and roll the nodes. (In an ordinary rolling deploy changing a schema, older nodes also log that warning once per type — harmless as long as the newer walk has not begun.)

**2. Execution & copies updated**

- **Barrier wait before stamping:** After claiming, the walk waits until every log-driven writer for that type (`wow.access` and stamping sinks like Elasticsearch events) checkpoints at or past the walk's heads in every non-empty partition, preventing late stamps from overwriting newer attributes. A stream an older node commits after that is left to `wow.access`, which stamps it once the Sinks have passed it (see **Sinks catch up first** below). An aggregate parked under one of them does not hold the walk: once a retry handles what the parking held back, its history is stamped once more with the aggregate's current state attributes before the parking resolves. A Sink's retry stamps its own store; one of `wow.access` stamps the Sinks' stores and then the log (the log only where a stream holds others), so it stays parked while such a store does not answer. An aggregate whose history cannot replay or whose stamps the store refuses parks under `wow.access.walk` without blocking resolution of the retried parking, while skipping the parking stamps nothing. While a writer is behind, `wow.access.walk.pending` stays `1` and logs name the lagging subscription and lag; restore any stalled store or parked failure to let the walk proceed.
- **Paged, lock-free stamping:** Once writers pass the heads, one node at a time pages aggregates (`wow.access.walk-batch`, default `100`, sized to ~5 seconds of work), stamping each aggregate's history in short individual statements — holding no locks across aggregates and at most one log-store connection at a time. Progress checkpoints after each page in `wow_log_aggregate` so restarts resume cleanly.
- **Stores updated:** The access walk stamps the event log, Elasticsearch's events index, and ClickHouse's `_state` table (used by datasets; historical `_state_events` and `_events` keep write-time values). Snapshot tables update their access attributes independently through snapshot maintenance (deriving attributes from stored state in one read per row when the state revision matches, and reporting `rebuilding` until sealed). Until a copy catches up, pre-existing records lack new attributes and any rule reading them (including `isNull()`) denies access (fail-closed: never grants more than permitted).
- **The same Sinks on every node:** A walk waits for the stamping Sinks of the node running it, so every node must run the same ones while a walk runs. Raise the generation of a stamping Sink ([Elasticsearch](./elasticsearch#rebuild), [ClickHouse](./clickhouse#rebuild-the-warehouse)) or add one only while `wow.access.walk.pending` is `0` for all types it writes; when that cannot wait, stop every node and start them all with the new configuration instead of rolling (and raise `accessRevision` as above if an older-schema node ran beside the walk).

**3. Throttling, throughput & tuning**

- **Adaptive pacing:** After each aggregate, the walk sleeps so stamping consumes at most `wow.access.walk-share` of wall time (default `25%`, e.g., 3 ms work → 9 ms sleep), capped at `wow.access.walk-rate` aggregates/sec (default `500`). Every second it checks log-store write pressure via the adaptive query bound (connection waits or elevated append latency): under pressure, share halves down to 1/8 of `walk-share`, recovering by 1/8 per second once pressure clears. History reads share the log store's query bulkhead; bulkhead rejections count as pressure and retry after 1 second. (Stores with a fixed `query.max-concurrent` expose no pressure signal and keep their configured share.)
- **Measured throughput (4-core benchmark runner, 200 cmd/s, 10 streams/aggregate):** Default `walk-share` stamps ~150 aggregates/sec on PostgreSQL and ~40/sec on MongoDB — roughly 11 min / 40 min for 100k aggregates, or 19 h / 3 days for 10M aggregates (up to 8× slower under sustained write pressure). These were measured before the post-page commit check, so each aggregate now includes that key lookup and a walk takes somewhat longer.
- **Maintenance-window tuning:** Raise `wow.access.walk-share` up to `1` during quiet windows (restore afterward). In benchmarks, full-speed walks left PostgreSQL command p99 within noise (CPU cost only), whereas on MongoDB full speed roughly doubled median command latency — tune down if command latency climbs while `wow.access.walk.pending == 1`.
- **MongoDB new-attribute warning:** After declaring a new attribute on MongoDB, each aggregate's *first* subsequent commit triggers unthrottled `wow.access` stamping across its earlier streams (up to ~7× median latency in worst-case benchmarks where every command hits an unstamped aggregate). Schedule such rollouts outside peak traffic.

**4. Unreadable aggregates & observability**

- **Parking broken aggregates:** An aggregate whose history fails to replay or whose stamp/read is rejected by the store for its own data is parked under `wow.access.walk`, logged once, and counted in `wow.maintenance.skipped` (`kind = access-walk`), while the walk finishes the rest (store outages pause and resume at the cursor instead). Parked streams keep their old attributes (fail-closed for missing attributes). After deploying a fix, retry the entry to stamp and resolve it, or skip it to resolve without stamping.
- **Metrics & ETA estimation:**
  - `wow.access.walk.pending`: `1` until the node's schema walk completes (also `1` while another schema's walk is recorded during rollouts; absent if no walk exists).
  - `wow.access.walk.walked`: total aggregates stamped for the node's schema (from the log registry, identical across nodes; `0` while another schema is recorded).
  - `wow.access.walked` / `wow.access.stamped`: per-node aggregates walked and streams stamped (by reason; [Metrics](../reference/observability#metrics)).
  - **Estimate remaining time:** Get total aggregate count via snapshot `count` query (`{ "kind": "count", "filter": { "op": "match-all" } }`, [Querying](../data/querying)) or directly from the log (PostgreSQL: `SELECT count(*) FROM wow_log__<context>__<aggregate> WHERE version = 1`; MongoDB: `countDocuments({ version: 1 })`), subtract `wow.access.walk.walked`, and divide by summed `rate(wow_access_walked_total[5m])`.
  - **Inspect registry state:** PostgreSQL `SELECT context, aggregate, access_walk FROM wow_log_aggregate`; MongoDB `access_walk` field in `wow_log_aggregate`. Completion logs `The access walk of <type> is completed: <n> aggregates stamped.`

**After changing a derivation formula:** Changing *how* an attribute is derived without changing its name, type, or multiplicity leaves the access schema unchanged — no walk runs and history retains old values until each aggregate commits again. (Events queries, snapshot queries, and datasets compare stored attributes, whereas strong point state reads always evaluate the current model's derivation: on the snapshot when it fits the model, else on the state replayed from the log, up to `wow.query.state.max-replay` streams, and never on the attributes it stored: [Read State](../guide/reading-state#who-sees-a-state).) To restamp history with the new formula, raise `@AggregateRoot(accessRevision = n)` ([Declare access attributes](../guide/ownership#declare-access-attributes)), which appends `;revision=n` to the schema (`department:string;revision=2`) and runs a full access walk across the log, snapshots, Elasticsearch events, and ClickHouse `_state` once old nodes stop (rolling back walks again).

**When an attribute is derived from a new event field:** Raise `accessRevision` in the same release. A node of the earlier release computes the aggregate's state without the field, so it neither writes attributes on the streams it commits nor stamps them over the history, and logs one warning per aggregate type; those streams stay out of event queries under an access policy until a node that knows the field stamps them ([Upgrade a Deployment](./upgrades#your-code-access-attributes)). Nothing passes them for done meanwhile, whether or not the attribute is derived from the field:

- **`wow.access` parks the aggregate** when it runs on such a node and has to stamp it, once its retries are spent. The earlier streams keep their former attributes until then, so a reader the commit revoked still sees them. The entry is retried automatically, and stamps the history once a node that knows the field owns the partition; retry it by hand after the upgrade when its automatic retries are spent. A stamping Sink's own parked aggregate stays parked on retry on such a node for the same reason, rather than resolving with stale attributes on its earlier documents.
- **An access walk leaves the aggregate unstamped and stamps the rest** of the aggregates the node knows whole, while the walk stays open (`wow.access.walk.pending = 1`) with its cursor before that page. The node first leaves the walk for 1 minute to one that knows the field, which goes on from the cursor and completes it. If none does, the node stamps the remaining pages itself, over as many runs as they take, without moving the cursor. Then it is done with that walk: it does not take it again, and only repeats its log line, which names the aggregate, after 2, 4 and 8 minutes and every 15 minutes from then on (a restarted node starts over). A node that knows the field can take the walk over at any time. After a rollback, every other aggregate is still stamped; for the ones left, name the field in `@JsonIgnoreProperties`, or upgrade again.

**Sinks catch up first:** When `wow.access` catches up on an aggregate (a stream committed under an earlier access schema, or without attributes), it stamps nothing until the checkpoint of every Sink that stamps the type (Elasticsearch's events index, ClickHouse's `_state` table) has passed that stream. It then stamps the history through the last stream all of them have passed, the Sinks' stores first and the log last; each later stream is stamped at its own entry. Retries, access walks and operator retries of `wow.access.walk` entries never stamp the log past what the Sinks have passed either. A Sink usually passes a stream within a second or two, during `wow.access`' retries; one that stays behind has the aggregate parked under `wow.access`, retried like any parked entry. Until then the log and the Sinks' stores both keep the former attributes of the streams not yet stamped. Nothing waits in memory: a node that stops or crashes at any point leaves the entry to the partition's next owner, which starts it over.

## The warehouse {#the-warehouse}

The ClickHouse sink is a log subscription too: its tables are derived from the event log and stay exact even under redelivery ([ClickHouse](./clickhouse#delivered-once-read-once)).

If a ClickHouse table does not match the sink's expected shape (missing sink format comment, different columns, or missing computed columns), sink writes fail and name the table ([Schema management](./clickhouse#schema-management)). Because the warehouse holds nothing that is not already in the log, drop the mismatched table and raise the sink's generation so fresh subscriptions refill it cleanly from the log ([Rebuild the warehouse](./clickhouse#rebuild-the-warehouse)).

## Log-preserving full derived-store rebuild {#log-preserving-full-derived-store-rebuild}

When a cluster needs a clean rebuild of every derived read store—snapshots (MongoDB, PostgreSQL, or Elasticsearch), Elasticsearch event search indices, and ClickHouse warehouse tables—without losing domain history or replaying Sagas and reactors, keep the primary database's fact tables untouched and drive every rebuild through **generation bumps**:

| Store / Data | Preserve or Reset | How |
| --- | --- | --- |
| Event log (`wow_log__*`, `wow_log_partition__<context>`, `wow_log_aggregate`, `wow_format`), reservations, creation claims, timers, failure ledger (`wow_failure_ledger`), snapshot table registries (`wow_snapshot_table`, `[<prefix>_]wow_snapshot_table`) | **Preserve** | Never drop, truncate, or edit rows; the event log is the sole source of truth and `wow_snapshot_table` tracks snapshot generations |
| Saga, Reactor, and custom processor checkpoints in `wow_checkpoint` | **Preserve** | Leave untouched so Sagas and reactors never re-emit historical commands or side effects |
| Primary & query-copy snapshot tables/collections/indices (`wow_snapshot__*`) | **Reset & refill** | Drop/delete only per-aggregate snapshot tables, collections (with nodes stopped on MongoDB), or `<name>--1` indices and raise `snapshot.generation` / `query.snapshot.generation` |
| Elasticsearch events indices (`[<prefix>_]wow_events__*`) | **Reset & refill** | Delete concrete `<name>--1` indices and raise `wow.stores.<name>.sink.generation` |
| ClickHouse sink tables & views (`_state_events`, `_state`, `_events`, `_state_mv`, `_events_mv`, `_state_flat`) | **Reset & refill** | Drop derived sink tables/views (keep `wow_catalog` and any custom-view database) and raise `wow.clickhouse.sink.generation` |
| State view caches (`wow-cocache` in Redis) | **Clear (if used)** | Clear cached keys before starting nodes ([After a restore](../guide/extensions/cocache#after-a-restore)) |

> [!WARNING]
> **Never delete rows in `wow_checkpoint` or `wow_failure_ledger` by hand to trigger a derived-store rebuild.** Hand-deleting checkpoints risks replaying Sagas/reactors or losing held-back parked entries. Raising snapshot and sink generations starts fresh backfill subscriptions (`wow.snapshot:<store>#<aggregate>@<n>`, `wow.elasticsearch-sink@<n>.<aggregate>`, `wow.clickhouse-sink@<n>.<aggregate>`) from sequence `0` while leaving Saga and reactor checkpoints intact.

Follow this sequence per service:

1. **Quiesce background migrations (and stop nodes when required):** Wait until no `stateRevision` rebuild is active (`The snapshots of <type> in <store> are rebuilt at epoch <e> (state revision <n>).`) and `wow.access.walk.pending` is `0` for every aggregate type written by the rebuilt sinks. **Stop every node of the service before step 2** whenever:
   - any rebuilt snapshot store runs on **MongoDB** (dropping any Wow MongoDB collection under a running node is unsupported and unsafe under every `wow.ddl` because writes silently auto-recreate it without `owner_ix` or query indexes, leaving queries incomplete until the next maintenance check: [MongoDB](./mongodb#the-collections));
   - any rebuilt store runs under **`ddl: none`**; or
   - waiting for an active access walk is not possible.
2. **Delete derived stores only (leave `wow_log__*`, `wow_snapshot_table`, `wow_checkpoint`, and `wow_failure_ledger` intact):**
   - **Snapshots:** Drop per-aggregate snapshot tables/collections (`wow_snapshot__*`, never `wow_snapshot_table`) on PostgreSQL/MongoDB, or delete concrete `<name>--1` indices on Elasticsearch. Under `ddl: validate` or `ddl: none`, pre-create the replacement empty tables/collections (including `owner_ix` on MongoDB) or `<name>--1` + write alias on Elasticsearch.
   - **Elasticsearch events:** Delete concrete `[<prefix>_]wow_events__*--1` indices. Under `ddl: validate` or `ddl: none`, pre-create the replacement empty `<name>--1` index and its write alias `<name>`.
   - **ClickHouse warehouse:** Drop the aggregate sink tables and views (including shard `_local` tables on a cluster, while leaving `wow_catalog` intact unless rebuilding every service sharing that database). Under `ddl: validate` or `ddl: none`, pre-create the replacement empty tables and views before starting nodes.
   - **Redis state view cache (`wow-cocache`):** Clear keys for affected aggregate types if state schemas changed or stale entries exist.
3. **Raise every derived store's generation** above the highest generation that ever ran (check startup logs or `GET /wow/ops/subscriptions` `orphans` if a generation was bumped previously):
   - Primary snapshots: `wow.aggregates.[<context>.<aggregate>].snapshot.generation` (default `1` → `2`+)
   - Query-copy snapshots: `wow.aggregates.[<context>.<aggregate>].query.snapshot.generation` (default `1` → `2`+)
   - Elasticsearch events sink: `wow.stores.<name>.sink.generation` (default `1` → `2`+), renaming any `wow.subscriptions.[…wow.elasticsearch-sink…]` overrides to `wow.elasticsearch-sink@<new>.<aggregate>`
   - ClickHouse sink: `wow.clickhouse.sink.generation` (default `2` → `3`+), renaming any `wow.subscriptions.[…wow.clickhouse-sink…]` overrides to `wow.clickhouse-sink@<new>.<aggregate>`
4. **Roll-restart nodes** (or start all nodes together if stopped in step 1). New-generation subscriptions backfill every derived store from the beginning of the preserved event log while commands keep committing and Sagas/reactors stay at their saved checkpoints. Sinks refresh their `wow_catalog` rows automatically on startup.
5. **Verify catch-up and clean up:**
   - Confirm `GET /wow/ops/subscriptions` shows every partition's `lag` is `0` and each new-generation backfill and sink subscription's `parked` is `0` (and confirm metrics `wow.subscription.backlog == 0` and `wow.subscription.progress == 1`).
   - Confirm snapshot, events, and dataset queries transition from `Wow-Freshness: rebuilding` / `behind` back to `Wow-Freshness: current`.
   - In Ops Console, skip any stranded parked entries belonging to emptied prior generations listed under `orphans` ([Rename and rewind](./ops-console#rename-and-rewind)).
   - If the Analytics Catalog watches rebuilt ClickHouse tables whose column types changed, verify or republish affected datasets ([Rebuild the warehouse](./clickhouse#rebuild-the-warehouse)).

## Parked aggregates {#parked-aggregates}

An aggregate parked by a failing subscription is never lost: retrying it replays its stream from the exact version where it stopped so the handler sees every missed event in order ([Failures and Retries](../guide/failures#parked-aggregates)).
