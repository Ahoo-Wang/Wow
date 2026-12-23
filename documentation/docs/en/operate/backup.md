---
title: Backup and Recovery
description: What a Wow service must back up, what it rebuilds instead, and how to restore it, from a lost read model to a lost database.
---

# Backup and Recovery

The log is the only fact a Wow service holds. Snapshots, projections' views, the warehouse and search indexes are all derived from it and can be rebuilt; what cannot be rebuilt is the log and the small amount of state that lives beside it in the same database. A backup plan protects those, and treats everything else as a rebuild.

## What to back up

One consistent backup of each service's database, on PostgreSQL or MongoDB, taken by the database's own tools. It holds:

| Data | Why it cannot be rebuilt |
| --- | --- |
| The log: every aggregate's committed streams, and the partitions' counters | It is the history itself |
| The reservations | Which aggregate holds each unique key. The log names the keys each commit took and gave up, but it cannot rebuild them: a key imported from 9.x is in no commit, and two holders of one key may be in two partitions, whose order is not kept |
| The creation claims (MongoDB) | Which aggregate each request that created one without naming it targets, when the type's generator cannot aim at a partition, so a retry of it commits nothing more |
| The timers | The commands scheduled for later |
| The failure ledger | The aggregates a subscription has parked, waiting for an operator |
| The checkpoints and leases | Where each subscription stands in the log, and which node owns which partition |
| The format records | Which format each table or collection was created with |

Take them together: a backup of the log without its checkpoints restores subscriptions that do not know where they were, and a log restored behind its checkpoints leaves checkpoints past the log's head, which nodes refuse to start on. [PostgreSQL](./postgresql#the-tables) and [MongoDB](./mongodb#the-collections) list the tables and collections.

The snapshots live in the same database, and a database backup takes them too: restored with the log, they match it, and the records of their tables with them. They are not what the backup protects, though, and a restore never needs them to be current. A snapshot table put back alone after a node found it removed stays removed, and is not a way out on its own: while it was refused, the nodes passed the type's entries over. Raise its generation instead, which fills it again from the log ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation)).

## What not to back up

- **Projections' views** in a store of their own: their subscription writes them again from the log.
- **Snapshots** kept elsewhere, such as on [Elasticsearch](./elasticsearch): rebuilt from the log.
- **The warehouse**: the ClickHouse sink writes it again from the log ([ClickHouse](./clickhouse)).
- **State view caches** (`wow-cocache`, in Redis): derived from the owner's states; misses load from the owner and the owner's sink writes new commits, though a database restore must clear them ([Restore a database](#restore-a-database)).
- **Kafka topics** a service publishes: they carry copies of its commits for other contexts.

Rebuilding is slower than restoring, so a large read model may still deserve a backup of its own for speed. Its correctness never depends on one.

## Recover a read model

A projection's view, a snapshot table or a search index that is lost or wrong is rebuilt, not restored ([Rebuild and Replay](./replay)):

- a projection: deploy it under a new subscription name, which starts from the beginning of the log, and switch readers to its new view once it has caught up;
- snapshots: rebuild them from the log, for chosen aggregates or for a new store; a table deleted or dropped under its record is served no more until its generation is raised, which fills it again from the log's beginning ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation));
- the warehouse and the search index: empty them and raise their sink's generation, which fills them again from the beginning of the log ([ClickHouse](./clickhouse#rebuild-the-warehouse), [Elasticsearch](./elasticsearch#rebuild));
- state view caches (`wow.cocache.publish`, and any other aggregate types readers cache via `StateViewCache`): drop stale entries so readers load them again from the owner, and let the owner's sink write subsequent commits ([Drop a state from the cache](../guide/extensions/cocache#drop-a-state-from-the-cache)).

The service keeps serving commands meanwhile.

## Restore a database

When a service's database is lost:

1. **Stop every node of the service.** No node may write to a database that is being restored.
2. **Restore the latest consistent backup** of the database.
3. **Clear the service's `wow-cocache` state view caches in Redis before starting the nodes** (every aggregate type listed in `wow.cocache.publish`, and any other of its aggregate types readers cache via `StateViewCache`). Because `StateViewWriter` (`putIfNewer` / `invalidateIfNewer`) and `StateViewLoader` write each state and deletion tombstone only over an older aggregate version, an entry written by the lost history causes commits on the restored log at versions up to and including the cached version to be ignored — and a deletion tombstone from the lost history continues to hide a live aggregate — until its TTL expires or the entry and its version are dropped. Deleting the keys in Redis while the nodes are stopped prevents the service's sink from dropping new commits against stale version barriers and keeps its own local L2 tier clean ([After a restore](../guide/extensions/cocache#after-a-restore)). When this step is missed for a type listed in `wow.cocache.publish`, the nodes refuse to start and the error names the keys to delete; the other types are not checked.
4. **Start the nodes.** Subscriptions continue from the restored checkpoints, timers fire, parked aggregates wait in the ledger.
5. **Rebuild the read models kept outside the database, and clear local L2 state view caches.** A view or an index written from commits the restored log no longer has is ahead of it; rebuild it as above. Clear the local L2 tier of every reader node — and of any node of the restored service that was already running when the Redis keys were deleted — by restarting it or calling CoCache's local-clear endpoint ([After a restore](../guide/extensions/cocache#after-a-restore)).

Commits made after the backup are lost with it. Callers that sent them got a success, and other contexts may already have read them from the published streams, so a restore to an earlier point is a decision with consequences beyond the service: restore to the latest point the database offers, using its continuous archiving where it has one, and tell the owners of the contexts that read the service's streams.

### When checkpoints are ahead of the log

If the log is restored to an earlier point than its checkpoint store (or its partition counters are reset on an emptied log), one or more subscriptions hold a saved checkpoint past the log's head. Reading from that position would skip every new commit written below it and cause command waits to time out.

A node refuses to start on that state: it logs an `ERROR` naming the subscription group, each affected subscription, partition, saved checkpoint and current log head, and stops without admitting commands.

To recover, with every node of the service stopped:

1. **Prefer a consistent restore**: restore the log and its checkpoints together from one consistent backup of the database, clear the service's state view caches in Redis, then start the nodes, rebuild external read models and clear readers' local L2 caches.
2. **If no matching checkpoint backup exists**: export the checkpoints first, then delete each one the error lists, and no other ([how, and how to see that it worked](./kafka#move-or-drop-a-checkpoint-by-hand)). Its subscription then starts in that partition as a new one does: a projection reads it from the beginning, and a saga or a reactor of the service's own log goes on from its end, having handled all the restored log holds. Clear the service's state view caches in Redis, start the nodes, and rebuild derived read models (including clearing local L2 caches) that may still reflect commits the restored log no longer holds. `<group>` is the group the error names, without the service before its `/`:
   - **PostgreSQL:** `DELETE FROM wow_checkpoint WHERE service = '<service>' AND lease_group = '<group>' AND incarnation = '' AND subscription = '<subscription>' AND partition = <partition>`.
   - **MongoDB:** `db.wow_checkpoint.deleteMany({ service: "<service>", lease_group: "<group>", incarnation: "", subscription: "<subscription>", partition: <partition> })`.

## Test the restore

A backup is proven by a restore: restore into an isolated environment, start a node on it, read the state of a few aggregates, and send them a command, which must append at the next version.
