---
title: Backup and Recovery
description: What a Wow service must back up, what it rebuilds instead, and how to restore it, from a lost read model to a lost database.
---

# Backup and Recovery

In Wow, **the event log is the only fact** — dramatically shrinking your backup surface. Instead of coordinating fragile multi-store snapshots across databases, search clusters, caches, and warehouses, you back up **one consistent primary database per service** (PostgreSQL or MongoDB) and let Wow rebuild everything derived from the log automatically.

| Category | Scope | Recovery strategy |
| --- | --- | --- |
| **Must back up together** | Primary service database (event log, reservations, creation claims, timers, failure ledger, checkpoints, leases, format records) | Consistent database backup + point-in-time recovery (PITR) |
| **Rebuilt automatically by Wow** | Projection read models, external snapshot stores (Elasticsearch), ClickHouse warehouse, `wow-cocache` Redis caches, published Kafka topics | Online rebuild from the event log — no backup required for correctness |

## What to back up {#what-to-back-up}

Take **one consistent backup** of each service's primary database (PostgreSQL or MongoDB) using the database's native backup tooling. That single backup protects every piece of state that cannot be reconstructed from the log alone:

| Data | Why it cannot be rebuilt from the log alone |
| --- | --- |
| **Event log** (committed streams & partition counters) | It is the authoritative source of truth |
| **Unique-key reservations** | Records which aggregate holds each unique key. Keys imported from 9.x appear in no commit, and sequential holders across different partitions have no global cross-partition order |
| **Creation claims (MongoDB)** | Maps idempotent creation requests (without caller-supplied IDs when the generator cannot target a partition) so retries never create duplicates |
| **Timers** | Commands scheduled to execute in the future |
| **Failure ledger** | Aggregates parked by failing subscriptions awaiting operator action |
| **Checkpoints and leases** | Each subscription's exact position in the log and partition ownership |
| **Format records (`wow_format`)** | Schema format version each table or collection was created with |

**Always back up these tables together.** Restoring the log without checkpoints leaves subscriptions unaware of their last processed position; restoring a log *behind* its checkpoints leaves checkpoints past the log head, causing nodes to refuse startup. See [PostgreSQL](./postgresql#the-tables) and [MongoDB](./mongodb#the-collections) for the complete table and collection lists.

Snapshots stored in the same primary database are captured automatically alongside the log, so they match on restore together with their table records. However, snapshots are never required to be current for correctness — and restoring a single dropped snapshot table from backup alone will not make it serve queries again because nodes skipped commits while it was marked `removed`. Raise its generation instead to backfill cleanly from the log ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation)).

## What not to back up {#what-not-to-back-up}

Everything outside the primary database is derived from the log and rebuildable online:

- **Projection read models** in separate stores: replayed cleanly by deploying under a new subscription name.
- **External snapshots** (such as [Elasticsearch](./elasticsearch)): backfilled automatically from the log.
- **Analytics warehouse** ([ClickHouse](./clickhouse)): refilled from the log by raising the ClickHouse sink generation.
- **State view caches** (`wow-cocache` in Redis): rebuilt lazily on cache miss and updated by the owner's sink (must be cleared on database restore: [Restore a database](#restore-a-database)).
- **Published Kafka topics**: carry log-derived copies for cross-context consumers.

Because rebuilding from scratch takes longer than restoring a snapshot, you may still back up very large read models for faster recovery time (RTO) — but correctness never depends on those backups.

## Recover a read model {#recover-a-read-model}

When a projection view, snapshot table, search index, or cache is lost or corrupted, **rebuild it from the log** rather than restoring stale state ([Rebuild and Replay](./replay)):

- **Projection view:** Deploy under a new subscription name (which starts from the beginning of the log) and switch reads over once caught up.
- **Snapshots:** Rebuild specific aggregates on request or move to a new store; for a table dropped under its record, raise its generation to refill from the beginning ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation)).
- **Warehouse and search index:** Clear them and raise their sink generation to backfill from the log ([ClickHouse](./clickhouse#rebuild-the-warehouse), [Elasticsearch](./elasticsearch#rebuild)).
- **State view caches** (`wow.cocache.publish` and any types cached via `StateViewCache`): drop stale entries so readers reload from the owner and the owner's sink writes subsequent commits ([Drop a state from the cache](../guide/extensions/cocache#drop-a-state-from-the-cache)).

Commands and writes continue serving uninterrupted throughout the rebuild.

## Restore a database {#restore-a-database}

Follow this exact sequence when restoring a service's primary database:

1. **Stop every node of the service.** No node may write to a database while it is being restored.
2. **Restore the latest consistent backup** of the primary database.
3. **Clear the service's `wow-cocache` Redis keys before starting nodes:** delete `<keyPrefix>wow.<context>.<aggregate>:*` (by default `cocache:wow.<context>.<aggregate>:*`) for every aggregate type in `wow.cocache.publish` **and** for every other type of this service that readers cache via `StateViewCache` (reader-only types, which this service's configuration does not list).
   - *Why:* `StateViewWriter` (`putIfNewer` / `invalidateIfNewer`) and `StateViewLoader` only overwrite older aggregate versions. Stale entries or deletion tombstones left over from lost post-backup history act as version barriers that silently drop new commits at equal or lower versions — or hide live aggregates — until TTL expiry.
   - Clearing Redis while nodes are stopped keeps the owner's sink and local L2 cache clean ([After a restore](../guide/extensions/cocache#after-a-restore)).
   - **Right after the keys are deleted, clear the local L2 cache on every running reader node**, for every type cleared above, published or reader-only. Deleting keys in Redis does not reach those copies, so readers would go on serving the lost state during steps 4–6. Restart each running reader node, or call `DELETE /actuator/cocache/wow.<context>.<aggregate>` on it. The endpoint clears that node's local copies alone and leaves Redis untouched; it exists only where `management.endpoints.web.exposure.include` lists `cocache`, so restart the node where it does not.
   - **Do not count on the startup check to find a type you missed.** Nodes refuse to start only when a published type still holds a marker of a commit the restored log lacks. Without a marker, or with one that cannot be read, they start; reader-only types are never checked ([known limits](#when-external-read-stores-are-ahead-of-the-log)).
4. **Recreate every published stream topic of this service in Kafka before starting nodes** (whenever the restore may have lost commits and this service publishes streams to Kafka). The service's Manifest names these topics under `contexts[].published[].topic`: `*.state` by default (`wow.<context>.<aggregate>.state`), and any custom name an aggregate declares. Where `wow.kafka.topics.prefix` is set, it comes before each name.
   - *Why, even if no service reads them today:* the topics still hold the lost commits. A subscription added later that reads a topic from its beginning starts at the first offset Kafka still keeps (not always `0`), so it may handle those lost commits and then skip new commits that reuse their aggregate versions as duplicates.
   - If other services read these published stream topics, drain those downstream consumers first. Wait until each has read them to the end and has nothing parked from them: a parked entry of a deleted topic can only be skipped. A downstream handler that calls this service, or loads state from it on a cache miss, cannot finish while this service's nodes are stopped — its partition pauses (and entries may park later once their retries are used up): coordinate with the downstream owners before you delete a topic.
   - Delete **only** those published stream topics and create them again with the same number of partitions—**and no others**. Never delete the context's command or receipts topics (`wow.<context>.commands` and `wow.<context>.receipts`, with `wow.kafka.topics.prefix` in front when set): the command topic holds commands that the intake reads again, and the receipts topic holds receipts that this context's sagas may still have to handle. The reading services follow the recreated topics by themselves ([Reading other contexts' streams](./kafka#reading-other-contexts-streams), *Recreated topics and incarnations*).
   - *What stays with the owners:* tell the owners of downstream contexts that read these streams: a downstream read model that holds a lost version refuses new commits at equal or lower versions until it is rebuilt; a saga sending the same command to the same target for a reused aggregate version carries the lost commit's request id, and so does a timer's command of a schedule set again. Neither is answered as a repeat: a target that still holds the lost commit's request runs nothing, and the command parks ([below](#when-a-timers-command-parks-after-a-restore)).
   - *The cost:* while the publisher's checkpoint stays intact, nothing publishes the earlier records again, so a read model rebuilt from the topic starts after the restore.
5. **Clear external derived stores and raise their generations before starting nodes** (whenever the restore may have lost commits and snapshots, events, or warehouse tables live outside the restored primary database). Because Wow can raise a snapshot table's generation above `1` automatically, raise `snapshot.generation` or `query.snapshot.generation` **above the table record's current generation** ([Fill it again: raise its generation](./replay#fill-it-again-raise-its-generation)). **This step is required.** The checks Wow runs at startup are a safety net for a restore where it was missed, and they do not find every lost row ([known limits](#when-external-read-stores-are-ahead-of-the-log)).
   - **Elasticsearch snapshot stores and events indices:** Delete the concrete index behind each alias **and** raise its generation (`snapshot.generation`, `query.snapshot.generation`, or `sink.generation`). Raising the generation alone keeps stale rows from the lost history, and nodes refuse to start again.
   - **Separate PostgreSQL or MongoDB snapshot stores** (in a different database from the log): Delete their snapshot tables or collections **and** raise `snapshot.generation` (or `query.snapshot.generation` for a query copy) above the record's current generation. If this was missed, the safety net is: on an empty restored log, nodes refuse to start; on a non-empty one, each node runs a background `SnapshotAudit` once it starts, which moves ahead rows back to the log and parks absent ones, answering `Wow-Freshness: unknown` until the audit completes and `rebuilding` while rows are repaired.
   - **ClickHouse warehouse:** Clear its tables and raise its sink generation ([ClickHouse](./clickhouse#rebuild-the-warehouse)).
6. **Start the nodes.** Subscriptions resume from restored checkpoints, timers fire, parked aggregates remain visible in the failure ledger, and any renewed snapshot store, events index, or warehouse backfills cleanly from the restored log (`Wow-Freshness: rebuilding` for renewed snapshot stores, and `behind` or `rebuilding` for renewed events indices or warehouses, returning to `current` once caught up).
7. **Rebuild any remaining external projection read models and clear any local L2 cache step 3 missed.** Any projection view in a separate store that reflects commits absent from the restored log is ahead of the log — rebuild it per [Recover a read model](#recover-a-read-model). If a reader node, or a node of the restored service, was already running when the Redis keys were deleted and its local L2 cache was not cleared in step 3, clear it now in the same way: restart it, or call the endpoint on it ([After a restore](../guide/extensions/cocache#after-a-restore)).

> [!WARNING]
> **Cross-service impact of point-in-time loss:** Any commit after the backup point is lost even though callers received success and downstream contexts may already have consumed it from published streams. Always restore to the latest available point using continuous archiving (WAL / oplog PITR), and notify owners of downstream contexts that consume this service's streams.

### When external read stores are ahead of the log {#when-external-read-stores-are-ahead-of-the-log}

When the event log is restored to an earlier backup while an external read store still holds later or diverged commits, serving those rows would return a history the log no longer holds.

Step 5 of [Restore a database](#restore-a-database) is what prevents this. Where it was missed, Wow has a safety net at startup, at standby activation, and in the background:

- **Elasticsearch snapshot stores** (primary or query copy): Wow reads the newest snapshot of each aggregate type by `last_event_time` and verifies that the event log holds a matching stream at that version. If it does not, the node refuses to start and logs an `ERROR` naming the store, the aggregate type, the offending stream, and **both steps**: delete the concrete index behind its alias **and** raise `snapshot.generation` (or `query.snapshot.generation` for a query copy) — noting explicitly if the table record could not be read to confirm the recorded generation. If Elasticsearch is unreachable at startup, the node defers the check to the background `SnapshotAudit` (queries answer `Wow-Freshness: unknown` until it responds, and any mismatches discovered after reconnect are marked stale for repair or parking).
- **Separate PostgreSQL or MongoDB snapshot stores** (in a different database from the log): If the restored log is empty while an apart snapshot table still holds rows, startup refuses immediately. A misconfigured log URL looks the same, so the error says to verify the log store's configuration before you delete anything. If the log is non-empty, each node notes the log's newest commit time before opening the gateway, and once it runs, a background `SnapshotAudit` checks every snapshot committed after 60 seconds before that time (`committedAfter`): queries answer `Wow-Freshness: unknown` until the audit finishes, then `rebuilding` while mismatches are repaired. Ahead rows are retracted to the log's version and confirmed on a second replay (`SnapshotRebuildLoop`); rows whose aggregates no longer exist in the log are never auto-deleted — they are parked in the failure ledger for an operator retry to delete them via `retract(null)`. Single-store deployments (log and snapshots in one database) skip the audit at zero cost.
- **Nodes on standby** check nothing until they are activated, so they answer `Wow-Freshness: unknown` to queries of snapshots in a different database from the log, Elasticsearch included.
- **Elasticsearch events indices:** Wow reads the newest stream document by `commit_time` and verifies that the event log holds that stream (re-checked before the first write if Elasticsearch was unreachable at startup). If it does not, the node refuses to start (or refuses writes) naming the index, aggregate type, stream, deleting the concrete index, and raising `sink.generation`.
- **Live reads, writes, and immediate repair:** Apart-store `GET …/state` reads verify the snapshot against the log; commands, subscriptions, history reads, and apart access-only rebuilds verify every snapshot against its stream, report mismatches via `wow.snapshot.rejections`, and trigger immediate background rewrite or stale-marking without waiting for the next commit.

**Known limits:**

- **Only the first start after the restore is covered, and only if its audit finishes:** Both the Elasticsearch startup check and `SnapshotAudit` find lost rows by commit time, and the audit keeps its progress in memory alone. They catch lost rows only until new commits after the restore advance the log past the lost rows' commit times. Rows in that window are not audited again on the next start when a node accepts new commits and stops before its audit finishes. A second node that starts after new commits, while the first is still auditing, does not look for them either, and may answer `current` until the first has marked them. Snapshot queries can then keep returning such a row. An aggregate that is accessed is still verified against the log, and repaired or parked, when a command runs on it or a `GET …/state` reads it from an apart store. If a start was interrupted this way, stop the service and carry out step 5.
- **Commit times are not in log order:** A commit's time is read when its attempt begins, before it decides and appends, so a lost commit can be earlier than one that survived. `SnapshotAudit` therefore starts 60 seconds before the log's newest commit. An attempt that took longer than 60 seconds, a custom `@OccurredAt` timestamp, or clock skew between nodes can still hide a row. The Elasticsearch startup check reads the newest snapshot alone and has no such margin: a lost commit at or before the time of the newest surviving one goes undetected there.
- **Shared snapshot store across deployments:** Two independent deployments writing to the same snapshot store will treat each other's commits as absent from their own logs and repair or park each other's rows; never share a snapshot store across separate deployments.
- **State view caches in Redis (`wow-cocache`):** The startup check does not replace step 3. For each log partition of a type in `wow.cocache.publish`, the node reads the stored `commit:<partition>` marker, which names the last commit written there, and looks that commit up in the restored log:
  - **A marker whose commit the log lacks:** The node refuses to start and logs an `ERROR` naming the keys to delete.
  - **No marker** (evicted by a Redis short of memory, or none written yet): The node starts, and states or tombstones of the lost history may remain in Redis. Only when the type has no marker at all does an `INFO` line say so: `whether it holds a history the log no longer has is not known`.
  - **A marker that cannot be read** (Redis is unreachable, for example): The node logs a `WARN` naming the partitions and starts, unless another partition proves a lost history. The sink writes nothing of such a partition, and the `subscriptions` health lists it under `failing`, until its marker is read and either agrees with the log or is absent (no marker in that partition).
  - **Reader-only `StateViewCache` types:** No sink writes markers for them, so they are never checked at startup.

### When a saga's or a timer's command parks after a restore {#when-a-timers-command-parks-after-a-restore}

A saga's command names the commit the saga handled, and a timer's the commit that set the schedule. When that commit was lost with the log and another took its place, the new commit's command carries the same request id, and a target outside the restored database (another log store, or another service) may still hold the command of the lost commit. Answering the new one as a repeat would lose it unseen, so it is parked at its first attempt with both commits in the reason:

- a saga's command to its own context, or one it calls synchronously, under the saga's own subscription;
- a command a saga's `@OnRejected` or `@OnCommitted` handler derives for a receipt from another context, under `wow.receipts.<context>`;
- a timer's command, under `wow.timers.sends`;
- a saga's or a timer's command sent through a command topic, at the other service's intake (`wow.commands`).

1. Compare the two commits in the reason, and look at the target: did the lost history's command already do what this one is for?
2. Retrying the same commit or occurrence parks it again: what the target holds does not change.
3. Skip it, knowing what else the skip ends:
   - Under the saga's own subscription or `wow.receipts.<context>` it drops that commit or receipt for the saga **and every later one held back behind it for the same aggregate**. Local commands the saga sent beside the one that conflicts have already settled; commands sent to other contexts were acknowledged by the broker and may still be pending or have produced receipts, so check their target intake and receipts before acting further.
   - Under `wow.timers.sends` it cancels **every timer parked for that target**, recurring schedules included: set again those that must go on.
   - At the target context's command intake (`wow.commands`) it drops that command **and every later one held back behind it for the same aggregate**, up to the last one held. Check what is held before you skip, and send the later commands that are still valid again.
4. If the target still needs the command, send it yourself, as a new request.

Clear or restore a context's timers **together with its log**, never one without the other: a kept timer row of the same schedule and version is not replaced when the log is replayed or written again. It keeps its status, so one that already fired does not fire again, and it still names the lost commit.

> [!WARNING]
> Before 10.0.0 the stored formats change in place. A log, timers, unique-key reservations, command topics or receipts topics written by a build without this source commit are not carried over: start all five empty, together. Kept in part, the older timers are refused, and a target's older commits record no source, so a saga's or a timer's command that meets one parks. That includes a saga's commit handled again after an unclean stop, and one handled while nodes of an older build still run: an older node stores no source for a saga's command. Stop every node before you start the new build.

### When checkpoints are ahead of the log {#when-checkpoints-are-ahead-of-the-log}

If the event log is restored to an earlier point than its checkpoint store (or partition counters are reset on an emptied log), one or more subscriptions hold saved checkpoints *past* the log head. Resuming from those positions would silently skip new commits and cause command waits to time out.

Wow guards against this automatically: nodes refuse to start, log an `ERROR` naming the subscription group, each affected subscription, partition, saved checkpoint, and current log head, and exit before admitting any commands.

To recover (with **every node of the service stopped**):

1. **Prefer a consistent restore:** Restore the log and checkpoints together from one consistent database backup, then follow [Restore a database](#restore-a-database) from step 3 onward.
2. **If no matching checkpoint backup exists:** Export the checkpoints first, then delete **only** each checkpoint listed in the error ([how, and how to verify it worked](./kafka#move-or-drop-a-checkpoint-by-hand)). Each affected subscription then starts on that partition like a new subscription: projections read from the beginning, while self-log sagas and reactors continue from the end (having already handled the restored history). Deleting a listed `wow.transport-sink.<aggregate>` checkpoint causes the publisher to republish that partition from the beginning (and downstream `JOIN` sagas and reactors on a recreated topic will handle every republished record); to avoid replaying earlier history, set `wow.subscriptions.[<context>.wow.transport-sink.<aggregate>].start: end` on the restored service before starting its nodes so the deleted checkpoint starts at the restored log head (any commits in the restored log not yet published are then skipped; remove the setting once the checkpoint is saved). Substitute `<group>` with the stored group the error names, the one after `stored as`, else the group itself, without the leading `<service>/`, and run the statement against the store that holds that log group (`<context>#<store>` in the error names the store, `<context>` alone the default one):
   - **PostgreSQL:** `DELETE FROM wow_checkpoint WHERE service = '<service>' AND lease_group = '<group>' AND incarnation = '' AND subscription = '<subscription>' AND partition = <partition>`.
   - **MongoDB:** `db.wow_checkpoint.deleteMany({ service: "<service>", lease_group: "<group>", incarnation: "", subscription: "<subscription>", partition: <partition> })`.

   Then follow [Restore a database](#restore-a-database) from step 3 onward.

## Test the restore {#test-the-restore}

Verify backups periodically by running a live restore drill: restore into an isolated environment, start a service node against it, read several aggregates' states, and execute a command on each to confirm it appends cleanly at the next version.
