---
title: MongoDB
description: Run a service on MongoDB, which needs a replica set; the recommended topology, failover, production deployment and sharded clusters, the collections Wow creates, read preferences for queries, and schema management.
outline: deep
---

# MongoDB

On MongoDB, one database holds what a service stores: its log, its snapshots, its timers, and its checkpoints, leases, failure ledger and reservations. Every write goes through a majority, and so does every read of the log, so MongoDB must run as a replica set. This page connects a service and describes what it relies on.

## Connect a service

The server must be MongoDB 7.0 or later (Wow is tested against MongoDB 8.0). The query side's aggregation compiler emits `$percentile` (introduced in 7.0) beside `$top`/`$bottom`, `$setWindowFields` and `$dateTrunc`. Wow probes the server version once at startup and logs a warning if it is older than 7.0 (without refusing startup), so a percentile query against 6.0 or earlier is still admitted and fails in the server.

Put `wow-mongo` on the class path and set `spring.mongodb.uri`: the host makes a synchronous driver `MongoClient` of it and chooses MongoDB:

```yaml
spring:
  mongodb:
    uri: mongodb://mongo-1,mongo-2,mongo-3/?replicaSet=rs0
```

An application with Spring Boot's MongoDB module (`spring-boot-starter-mongodb`) gets the client Spring Boot makes of the same property instead. One that needs settings of its own defines a `MongoClient` bean, which the host keeps; Wow's benchmark server does, to add its driver command listeners:

<!-- sample: test/benchmarks/server/src/main/kotlin/me/ahoo/wow/benchmark/transfer/TransferServer.kt#mongo -->

```kotlin
/**
 * The benchmark's V10 server: the account and the transfer saga on MongoDB (the `mongo` profile) or PostgreSQL (the
 * `postgres` profile), its state stream published to Kafka (`application.yaml`). A node of a cluster takes its ports
 * and node id from the command line (test/benchmarks/README.md).
 */
@SpringBootApplication(proxyBeanMethods = false)
class TransferServer

/**
 * The `mongo` profile: the application's `MongoClient` on `spring.mongodb.uri`, which selects the MongoDB backend. A
 * bean of its own, not the one the host makes of the property, because it takes the application's
 * driver [CommandListener]s, which no property can add: none in the server, the round-trip counter in ComponentBench.
 * It is built with the stores' [MongoPoolGauge], as an application's own client is, so the stores bound their queries
 * by its pool and read their write pressure from it. The `postgres` profile needs no bean: the host makes its pool of
 * `spring.datasource.*`.
 */
@Configuration(proxyBeanMethods = false)
@Profile("mongo")
class MongoBackend {
    @Bean(destroyMethod = "close")
    fun mongoClient(
        environment: Environment,
        listeners: ObjectProvider<CommandListener>,
        gauge: MongoPoolGauge,
    ): MongoClient = MongoClients.create(
        MongoClientSettings.builder()
            .applyConnectionString(ConnectionString(environment.getRequiredProperty("spring.mongodb.uri")))
            .applyToConnectionPoolSettings(gauge::applyTo)
            .apply { listeners.orderedStream().forEach(::addCommandListener) }
            .build(),
    )
}
```

The connection string names the replica set, `mongodb://mongo-1,mongo-2,mongo-3/?replicaSet=rs0`. The data goes to the database `wow.mongo.database`: by default the database the connection string names, else `wow`; give each service a database of its own.

## Recommended topology

MongoDB is the default store of a Wow service ([Choose the Stores](./choosing-storage)). Run it so:

- **A replica set of three data-bearing members**, in three failure domains, without an arbiter ([In production](#in-production)). Outside development, a log on a standalone `mongod` refuses to start: the log writes with majority, which a standalone server cannot keep.
- **Write concern `majority`, throughout.** Wow writes every collection with majority, the log and the snapshots, timers, reservations, checkpoints, leases and ledger alike, whatever the client's default ([A replica set is required](#a-replica-set-is-required)): a failover loses no acknowledged write.
- **Queries on a secondary if they compete with the appends**: `wow.mongo.query-read-preference: secondaryPreferred` ([Queries and read preferences](#queries-and-read-preferences)). Commands, state reads and every other read of Wow's stores (the log, checkpoints, leases, timers, reservations, the ledger) always read the primary, whatever `readPreference` the connection string sets.
- **A sharded cluster** once one replica set cannot carry the writes or the data: the log and the timers are sharded by partition, the snapshots and the reservations by tenant and a hashed key ([Sharded clusters](#sharded-clusters)).

## A replica set is required

- **Majority.** Every write is acknowledged by a majority (`w: majority`): the appends, and the snapshots, timers, reservations, checkpoints, leases and ledger entries too, whatever the client's default write concern. The log's reads, the subscriptions' tails and the `events` queries among them, read what a majority has committed (`readConcern: majority`); the other stores, and the snapshot queries, read with the client's read concern. A subscription therefore never acts on a commit a failover later rolls back, and an `events` query never shows one. A snapshot is folded from committed entries, so the worst a failover shows of one is an older state. The cost is about one replication round trip before an entry reaches the tails. A replica set whose majority cannot commit, such as one with an arbiter and a member down, stalls the tails until it can. A standalone server has no majority: outside development a log on one refuses to start, so even a single node runs as a single-member replica set.
- **Appends.** An append is one insert, without a transaction. A node takes a block of 256 sequences of a partition from its counter and gives them to its appends in turn; the unique keys refuse a version or a request that is already taken. A sequence a node took and did not write gets a placeholder, which the tails step over, so a partition's sequences increase with gaps. Appends to one partition do not contend; under load, the node gathers a partition's appends into one insert per collection.
- **Hand-offs.** A partition's tail does not step over a missing sequence: an append may still land there. A node that hands a partition off closes the rest of its block with one placeholder, and a command that runs without the partition's lease while the partition moves takes exactly the sequences it writes, so the new owner's tail reads on without waiting. A node that stops without handing off, a crash or a lost lease, leaves its block open: the tails wait 1 second at its first missing sequence, then seal the block with placeholders, one collection after another. Until the seal has reached every collection the block may be written to, no tail steps over its placeholders: a stream the stopped node's late insert lands meanwhile in a collection not sealed yet is still read. Expect that pause once per open block after a crash, not after a rolling restart.

`wow.mongo.append-timeout` (5 seconds by default) bounds an append, all its round trips together: the reservation of a block, the read of the aggregate's previous stream, the insert, the lookups after a refusal and the placeholders. It is below the default wait timeout, so a command appending during an outage is answered before its wait ends. Every other call of a store is bounded by `wow.mongo.operation-timeout` (30 seconds by default, a store's `operation-timeout`, `wow.stores.<name>.operation-timeout`, overrides it), and the schema's commands (format records, indexes, sharding) by 5 minutes: a reply lost on the way, in a failover or behind a proxy, fails the call as a transient error instead of blocking it. Queries keep their own budget.

The host builds the `MongoClient` it makes, or Spring Boot's, with a `MongoPoolGauge`: the queries of the stores over it are bounded by the client's pool (a quarter of it, 25 for the driver's default 100 connections, rising to half of it as the writes allow), the snapshot subscription's writes while it is behind hold at most a quarter of it too (16 for the driver's default pool, its two writes otherwise), and the check-outs waiting for a connection count in the stores' write pressure. An application that builds its own client adds the gauge to it (`MongoClientSettings.builder().applyToConnectionPoolSettings(gauge::applyTo)`) and declares it as a bean; a store's `pool-gauge` names it when there are several. A store without one says so at startup, its queries take the default bound of 16, and its snapshot subscription writes with up to 16 connections while behind.

## Failover

When the primary steps down or fails, the replica set elects another within seconds (about 2 s on the test cluster for a step-down; up to `electionTimeoutMillis`, 10 s by default, for a member that stops answering).

A failover loses nothing Wow acted on. The subscriptions read only what a majority has committed, and a majority's commit survives any failover the set survives. So no saga's derived command, Kafka message, projection's write or snapshot comes from a commit the new primary lacks. On PostgreSQL, synchronous replication gives this guarantee ([Failover](./postgresql#failover)); here the store gives it.

What a failover does to the appends in flight:

- An append acknowledged as committed is never lost: a majority has it, and the new primary has it too. So is any other write Wow made: a reservation, a timer, a checkpoint.
- An append whose acknowledgement the failover interrupted is unknown: it may have landed, and it may be rolled back with the old primary. The node writes a placeholder at its sequence once it can. When the placeholder meets the stream, the node takes the sequence as written only once a majority read finds the stream there: a stream the failover rolls back leaves the sequence empty, and the tail fills it after its grace. The command is answered as unknown, and a retry with the same request ID finds the stream or commits it once.
- An append the server refused before writing is answered as a retryable `wow.storage.unavailable`; it wrote nothing.
- The driver retries a write once after a failover (retryable writes, on by default); most appends of the election's seconds wait for it and commit.
- Leases and checkpoints survive: an owner renews its leases on the new primary, and no other node takes them while they are valid.

The backend's integration tests run on a replica set of three every night: appends from eight writers while the primary steps down, and while it is killed and restarted, then the partition's tail read to its end (`test/mongo-cluster/cluster.sh test rs`).

### A tail that waits at a sequence no block holds {#a-tail-that-waits-at-a-sequence-no-block-holds}

A missing sequence that no open block holds can occur if a log collection holding the stream is not listed in `wow_log_aggregate`, or if a log entry was lost in a damaged or incomplete restore. Every tail of the partition stops before such a sequence. No open block holds it, so no append can land there any more, and a tail never steps over a missing sequence. The node warns after about ten seconds of waiting, and once a minute after that, naming the partition, the sequence and the placeholder that repairs it:

```text
The tail of partition 3 of shop has waited at sequence 1041, which no open block holds, for 10 graces: …
```

To repair it, first check that no log collection of the context holds a stream at that position. Under `ddl: none` the warning names a log collection that exists with its unique keys (or, when none does, says so), since an insert into one that does not exist would create it without them. Insert the placeholder the warning names into that collection, with a majority write concern:

```js
db.getCollection("wow_log__shop__order").insertOne(
  { _id: NumberLong("6755399441056785"), partition: 3, sequence: NumberLong("1041"), gap: "recovered", gap_node: "operator" },
  { writeConcern: { w: "majority" } }
)
```

`_id` is the position: the partition times 2<sup>51</sup>, plus the sequence. The tails go on at their next read. Nothing repairs such a sequence on its own.

## In production

- **Three data-bearing members, no arbiter.** Majority writes and reads need two of three members up; an arbiter counts for elections but holds no data, so with one data member down the majority cannot commit and the tails stall. Put the members in three failure domains (zones or racks).

  A node outside development warns at start, once per store, when its client connects to a replica set that lists an arbiter (a primary, a secondary and an arbiter, say):

  ```text
  The client of wow.mongo connects to a replica set with an arbiter (mongo-3:27017): while one of its data-bearing members is down, MongoDB cannot acknowledge a majority write, so the log's appends and the lease writes wait until they time out, the nodes stop their partitions, and the subscriptions' tails stall. Replace the arbiter with a third data-bearing member, or bring a member that goes down back at once.
  ```

  It is a warning, not a refusal: such a set works while both data-bearing members are up. Through a `mongos` the shards' members are not visible, so a sharded cluster is not warned: check that no shard has an arbiter.
- **Latency.** Each append waits for a majority, one replication round trip; keep the members within a few milliseconds of each other. A distant member for disaster recovery takes `priority: 0` and `votes: 0` so it neither becomes primary nor slows the majority.
- **Disk and cache.** The log is append-mostly; give the members local SSDs with `fsync` that does not stall, and size WiredTiger's cache (half the RAM less 1 GB by default) to hold the snapshot collections' working set and the log's recent entries.
- **Oplog.** Size it for the longest maintenance a secondary may be away (hours to a day): a secondary that falls off the oplog needs a full resync.
- **One database per service.** It holds that service's log and stores; several services may share a replica set or a cluster.

## MongoDB 8.0's allocator {#mongodb-8-0-s-allocator}

The official `mongo:8.0` image starts `mongod` with `GLIBC_TUNABLES=glibc.pthread.rseq=0`, so that its TCMalloc can use per-CPU caches. Under high write concurrency, both on native Linux x86_64 and on an Apple M5 Max Linux VM, the shipped `mongo:8.0.38` image (`rseq=0`) nearly halves Wow's write ceiling, while setting `GLIBC_TUNABLES=glibc.pthread.rseq=1` restores full throughput at or above `mongo:7.0.45` ([#8681](https://github.com/Ahoo-Wang/Wow/issues/8681)).

**Native Linux x86_64 (GCP C3):** measured on dedicated GCP VMs (`c3-standard-8-lssd`, `Intel(R) Xeon(R) Platinum 8481C`, Linux `7.0.0-1021-gcp`, Wow `fdbd9dd709`, 1-node `mongo:8.0.38`, uniform E1 over 100,000 primed accounts, [gcp-snapshot](https://github.com/Ahoo-Wang/Wow/blob/main/test/benchmarks/results/reports/gcp-snapshot.md)):

| Workload | `mongo:8.0.38` as shipped (`rseq=0`) | `mongo:8.0.38` with `rseq=1` | Impact of `rseq=0` |
| --- | --- | --- | --- |
| E1 closed-loop peak | `9,772.0/s` (at 128 clients) | `17,973.2/s` mean (`18,203.6/s` r1) | **-45.6%** burst peak |
| E1 at 4,096 clients | `6,104.8/s` | `18,203.6/s` | **2.9×** throughput collapse |
| E1 open-loop at 2,500/s | `p50 2.86 ms`, MongoDB CPU `157.1%` | `p50 2.14 ms`, MongoDB CPU `135.9%` | **+33.6%** p50 (`rseq=1` cuts p50 **-25%** and CPU **-13.5%**) |

**Earlier workstation comparison (Apple M5 Max under OrbStack):** on a 16-CPU Linux VM (transparent huge pages `enabled=madvise`, `defrag=madvise`, which `mongod`'s startup warning reports as `enabled` `never`), Wow at `d64fb61ad0`, one node, E1 with uniform keys over 100,000 primed accounts, closed-loop steps of 30 s, the shipped `8.0.38` image spent three to four times MongoDB's CPU per commit at 1,024 clients and more (`0.65` core-seconds per 1,000 commits against `0.17` with `rseq=1` and `0.19` on `7.0.45`). Two sweeps each:

| Version | Clients | Throughput (two sweeps) | p99 ms (two sweeps) | Core-s per 1,000 commits (two sweeps) |
| --- | --- | --- | --- | --- |
| 7.0.45 | 256 | 16,134.7 / 16,738.8/s | 30.2 / 28.3 | 0.134 / 0.128 |
| 7.0.45 | 1,024 | 26,068.7 / 26,005.8/s | 74.8 / 71.2 | 0.194 / 0.196 |
| 7.0.45 | 4,096 | 27,420.5 / 27,526.6/s | 288.8 / 311.3 | 0.181 / 0.180 |
| 8.0.38 as shipped (`rseq=0`) | 256 | 15,131.0 / 14,924.1/s | 32.3 / 31.9 | 0.173 / 0.182 |
| 8.0.38 as shipped (`rseq=0`) | 1,024 | 11,367.6 / 11,370.1/s | 307.2 / 342.0 | 0.653 / 0.647 |
| 8.0.38 as shipped (`rseq=0`) | 4,096 | 12,680.5 / 12,761.9/s | 610.3 / 630.8 | 0.575 / 0.559 |
| 8.0.38 with `rseq=1` | 256 | 17,630.3 / 17,649.1/s | 27.9 / 28.2 | 0.118 / 0.129 |
| 8.0.38 with `rseq=1` | 1,024 | 29,109.7 / 29,359.9/s | 67.6 / 68.6 | 0.174 / 0.172 |
| 8.0.38 with `rseq=1` | 4,096 | 30,605.2 / 30,202.8/s | 319.5 / 270.3 | 0.165 / 0.169 |

With the variable unset, the snapshot subscription's writes also fell behind above 256 clients and reloaded each entry's snapshot from the store, which doubled the store's reads ([#8687](https://github.com/Ahoo-Wang/Wow/issues/8687)). Transparent huge pages set as MongoDB asks did not substitute for the variable on that VM: in the same A B B A (`d64fb61ad0` server, harness `5617e69f50`, 256, 1,024 and 4,096 clients) with `enabled=always` alone and with all three values the startup warnings ask for (`enabled=always`, `defrag=defer+madvise`, `khugepaged/max_ptes_none=0`), 1,024-client `rseq=0` stayed at 10,823.0 / 11,709.8/s and 11,256.0 / 12,830.1/s against `rseq=1` at 29,406.0 / 29,955.4/s and 29,906.7 / 30,222.9/s. On an earlier 4-vCPU GitHub Actions runner ([48340244243](https://github.com/Ahoo-Wang/Wow/actions/runs/48340244243)), both settings saturated near 4,000/s — far below the load where the allocator bottleneck dominates.

What to do:

- Read `mongod`'s startup warnings (`db.adminCommand({getLog: "startupWarnings"})`): on 8.0 they name the transparent huge page files and the values the allocator wants.
- Run `mongod` with `GLIBC_TUNABLES=glibc.pthread.rseq=1`: that is what restored the ceiling on both native Linux x86_64 and the OrbStack VM, and the deployment manifest (`deploy/mongodb/statefulset.yaml`) and the benchmark's store set it. MongoDB's own guidance for this allocator is transparent huge pages set as its startup warnings ask; with all three values set, the shipped image still ran at about 0.4 of the variable's rate.
- The symptom: MongoDB's CPU per commit rises with the number of connections, and `find` commands appear on the snapshot collections (`wow_snapshot__…`) at about one per command, where a node that keeps up sends almost none.

## What an idle node reads {#what-an-idle-node-reads}

A node reads its partitions even when nothing is sent to it, for the entries other nodes appended there, which its own commits do not bring its tails (this node's own commits reach them at once):

- **Every half `wow.log.max-poll-interval`** (0.5 s by default), one `find` of the counters of all the partitions the node owns, per log group. A partition whose counter lists another node's block, or single-sequence reservation, that the previous `find` did not is read: its head, then its entries, once its tail has been idle half that interval. A node's first `find` after a tail opens reports each partition with another node's block past the tail once.
- **Every 10 s** (or `max-poll-interval` when longer), the heads of those partitions in one aggregation, a `$unionWith` per aggregate collection and partition: the backstop for what the counters cannot show, an entry appended into a block already seen, by a node that went on writing after the partition moved. A tail it finds behind reads it and logs a warning.
- **Every `wow.node.sample-interval`** (10 s), the node's sampler reads the same heads in one aggregation, for the lag it reports, and its health check reads one partition's head of each log, to see the store answer.

These are one node's reads, per log group: each node reads the partitions it owns, so the service's reads grow with its nodes. With the defaults, a node makes about two counter `find`s a second and three aggregations every 10 s, and three nodes make three times that.

So an entry another node appends through a block or reservation the node has not seen is read within `max-poll-interval` of a pause in its tail, and one appended into a block already seen within the backstop's 10 s. Leases, membership and the timer loop read on their own schedules beside these.

## Sharded clusters

On a sharded cluster the service connects to the mongos routers (`mongodb://mongos-1,mongos-2/`), and the stores shard their large collections when they create them:

| Collection | Shard key | Why |
| --- | --- | --- |
| `wow_log__<context>__<aggregate>` | `{partition: 1}` | A partition's entries are one range; the version and request keys lead with the partition, so they stay unique, and a read by aggregate or a tail reads one shard |
| `wow_snapshot__<context>__<aggregate>` | `{tenant_id: 1, aggregate_id: "hashed"}` | A snapshot's `_id` is its key; new aggregates spread over the shards, a load reads one, a query of one tenant reads that tenant's chunks |
| `wow_timer__<context>__<aggregate>` | `{partition: 1}` | A timer is in its owner's partition; the key `(partition, owner, key)` leads with it, so it stays unique, a read or write by owner reaches one shard, and a node's due read the shards of its partitions. A resume's read of a target's parked timers reads every shard |
| `wow_reservation__<context>__<aggregate>` | `{tenant_id: 1, key_digest: "hashed"}` | A key's `_id` is `{t: tenant, n: namespace, k: key_digest}`; keys spread over the shards, and a reserve, a confirmation or a lookup of a key reads one |
| `wow_claim__<context>__<aggregate>` | `{tenant_id: 1, request_id: "hashed"}` | A claim's `_id` is `{t: tenant, r: request id}`; claims spread over the shards, and a claim reads and writes one, where its `_id` keeps one claim per request |

- A new log or timer collection is split at each partition and its chunks spread over the shards in turn, while it is empty; a new snapshot collection starts with one chunk, and the balancer spreads it by data size.
- The counters, the registries, the checkpoints, leases and ledger are small and stay unsharded on the database's primary shard.
- The connection's user needs to shard (in addition to `readWrite` on the service's database): the `clusterManager` role, or a custom role granting `enableSharding` (which authorizes `shardCollection`), `splitChunk` and `moveChunk` on the service's database, `find` on the `config` database (`config.collections` and `config.chunks`), and `listShards` on the cluster.
- `wow.mongo.sharding: none` (or a store's `sharding: none`) leaves the collections unsharded, for operators who shard them; so do `wow.ddl: validate` and `none`. Under `auto` and `validate`, a `shard_key` index that already exists is compared with Wow's definition (keys, direction or `hashed`, and options) and refused when it differs, while an unsharded collection without one passes.
- **A partition is the unit that moves.** Its chunk cannot split, so a partition grows past the chunk size and the balancer leaves it where it is. When adding shards, move partitions with `moveChunk` (with `forceJumbo`), or set the balancer's `attemptToBalanceJumboChunks`. With the default 64 partitions, each of S shards takes about 64 / S; a hot partition is a hot shard.
- **Creations without an aggregate id scatter across every shard.** When a creation command names no aggregate id, admission checks whether the request already committed by looking up `(tenant_id, request_id)` across every partition (`findByRequestId`) before assigning or claiming an id. Because the log is sharded by `{partition: 1}` and the partition is not yet known, that lookup is a scatter-gather query to every shard holding `wow_log__<context>__<aggregate>` (an index seek per partition on each shard), even when the type's id generator can aim at the request's partition ([#8929](https://github.com/Ahoo-Wang/Wow/issues/8929)). For high-throughput creations on a sharded cluster, supply the aggregate id on the creation command (for example a client-generated UUIDv7, or an id derived deterministically from the caller's request id) so admission routes directly to one partition on a single shard.
- To give services their own shards, set each database's primary shard (`enableSharding` with `primaryShard`) before the service starts.

The backend's integration tests and TCK also run every night on a sharded cluster of two shards of three (`test/mongo-cluster/cluster.sh test sharded`).

## The collections

The stores create their collections and indexes on first use, named as on PostgreSQL:

| Collection | Holds |
| --- | --- |
| `wow_log__<context>__<aggregate>` | The log of one aggregate type, one document per committed stream, the placeholders of sequences no stream took, and the voids of requests (below) |
| `wow_log_partition__<context>` | One counter document per partition of the context's log: the sequences given out, and the blocks still open |
| `wow_log_aggregate` | Which aggregate collections each context's log has |
| `wow_claim__<context>__<aggregate>` | The claims of the creations of one aggregate type that name no aggregate id, when the type's generator cannot aim at a partition: one document per (tenant, request id), the id every attempt of the request takes |
| `wow_snapshot__<context>__<aggregate>` | One document per aggregate: its latest snapshot, whose `_id` is `{t: tenant, a: aggregate id}` |
| `wow_snapshot_table` | The state revision each snapshot collection holds, whether it caught up with the log, who fills it from the log's beginning, and the generation it was last filled at |
| `wow_timer__<context>__<aggregate>` | The scheduled commands of one aggregate type, one document per timer, each in its owner's partition |
| `wow_timer_aggregate` | Which timer collections each context has; the due read unions them in one aggregation |
| `wow_checkpoint`, `wow_topic_incarnation`, `wow_lease`, `wow_lease_member` | Where each subscription stands, the incarnations of each topic its subscriptions have read, and which node owns which partition |
| `wow_reservation__<context>__<aggregate>` | The unique keys aggregates of one type reserved, one document per (tenant, namespace, `key_digest`), with its owner; [the key itself is not stored](../guide/unique-keys#what-is-stored-of-a-key) |
| `wow_failure_ledger` | The parked aggregates |
| `wow_format` | The format version of each structure |

**Checkpoints and leases.** `wow_checkpoint` keys a checkpoint by (`service`, `lease_group`, `incarnation`, `subscription`, `partition`), `wow_topic_incarnation` a topic's incarnation by (`service`, `lease_group`, `incarnation`), `wow_lease` a lease by (`service`, `lease_group`, `partition`), and `wow_lease_member` a node's record by (`service`, `membership`, `node`), its `groups` the names of the lease groups it serves. Each is a field of its own, compared for equality only, and each key a unique index: `checkpoint_key`, `topic_incarnation_key`, `lease_key` and `member_key`. `lease_group` is a group's name within its service: `<context>` for a context's log, `<context>#<store>` for its log in another store, `topic:<topic>` for a topic its subscriptions read, `intake:<context>` for the checkpoints of the context's command intake ([Kafka](./kafka)), and the names of the node's own maintenance leases, which add `#<what>` to the context's (`<context>#access-walk/<aggregate>`, `<context>#snapshot-rebuild/<store>/<aggregate>`). `service` is `''` for a group a tool owns, `migrate-data`'s. `membership` is `''` for a node's membership of its service. Two memberships narrower than a service have rows of their own under the plain `service`, `membership` naming them: `<context>#access` (a node of the context's access walks) and `<context>#snapshot/<aggregate>@<revision>` (a node of a state revision). Their `groups` are the access schemas the node serves, none for a revision; `membership` is compared for equality only, never taken apart.

**Voids.** When a command's pending reservation expires and another aggregate takes its key over, Wow voids the first command's request: a document of the request key alone (`partition`, `tenant_id`, `request_id`) and `void: true`, in the partition of the aggregate whose append it is to meet, so that an append of that request still in flight can never commit. A void takes no sequence and has no aggregate or version: no tail, read or query of Wow sees it, and it is never removed. A query written by hand over the log collections does see voids: filter them out with `{version: {$exists: true}}`. This counts them:

```js
db.getCollection("wow_log__<context>__<aggregate>").countDocuments({ void: true })
```

A log collection keeps an index for each access attribute an `events` query under an access policy reads, named `access_<name>` and the fingerprint every query index's name ends with (below). Every access attribute on the log — the built-in `owner` and `space` and user-declared attributes alike — is indexed through a tenant-scoped derived key in the store's own `access_key` field (for a string, the tenant's length, a colon, the tenant, then the value; integers and booleans carry an `L` or `B` type tag before the tenant length; a multiple attribute stores an array of keys), with a sparse single-field index `access_<name>` on `access_key.<name>`. A stream whose attribute has no value (`null`, or an empty array `[]` for a multiple attribute) omits that key from `access_key` and adds no index entry. Equality, `$in`, `startsWith`, and membership (`contains` / `containsAny`) read the tenant's entries alone, inside an `anyOf` as well. Negation, `isNull`, and `isEmpty` use no access index of their own, as on PostgreSQL. A query of every tenant (`Wow-Scope: tenant=*`) has no tenant to scope a key with, so its equality, prefix, and membership filters on access attributes scan the collection. `access_key` is the store's own: no record and no SPI reads it. In the `access` sub-document itself, an empty `owner` or `space` is left out, whereas a declared attribute without a value stays written as an explicit `null` or empty array `[]`, since a policy's `isNull()` and `isEmpty()` are answered from it ([Write an access policy](../guide/ownership#write-an-access-policy)). On a snapshot collection, a declared attribute's index (`{tenant_id: 1, access.<name>: 1, _id: 1}`) still holds one entry per non-deleted snapshot, empty or not: size those snapshot indexes by the snapshots of the type, and the log's sparse access indexes by the streams with non-empty values. A completed access walk for an unchanged access schema is never re-run (and no ops route resets it), so pre-GA log streams written without `access_key.<name>` are not re-stamped in place: moving from a 10.0.0 pre-release requires starting on empty stores as documented in [Upgrades](./upgrades#from-a-10-0-0-pre-release).

A snapshot collection of an aggregate type that declares access attributes also stores `access_null` on each snapshot that holds one or more declared attributes as an explicit `null` (a sorted array of their names, unset when none is null) and keeps one partial multikey index, `access_null_marker` with its fingerprint (`{tenant_id: 1, access_null: 1, _id: 1}`, partial on `{deleted: false, access_null: {$exists: true}}`). A policy's `isNull()` of a declared attribute compiles to `{access_null: "<name>"}` so counts answer index-only (`COUNT_SCAN`, 0 documents read) regardless of missing keys.

**Creation ids.** The log's request key leads with the partition, so a request is unique within a partition only. A creation that names no aggregate id takes its id at admission, so two attempts of one request (a retry sent while the first attempt is still deciding) could take ids in two partitions and both commit. Such a creation therefore takes an id in its request's partition, a function of the aggregate type, the tenant and the request id alone: every attempt of the request meets the others at the request key, and the request commits once. A request committed before (a retry after the first attempt committed, a log imported by `migrate-data`) is found first, since admission looks the request up in the log before it takes an id — on a sharded cluster, that lookup scatters across every shard ([Sharded clusters](#sharded-clusters)).

- **A generator that aims**: Wow's default UUIDv7 one (no `wow.aggregates.[…].id-generator` names another for the type, and neither the `GlobalIdGenerator` bean nor the `wowAggregateIdGenerator` bean is replaced), or an application's own that implements `AggregateIdGenerator.nextIn`: admission asks it for an id in the request's partition, and nothing is written. Wow's chooses the id's last four hexadecimal digits so that it falls there, with nothing allocated but the id (drawing a new prefix only in the rare case none of the 65,536 candidates lands there); the id is a UUIDv7 still, with 58 random bits of its 74. It costs no round trip, on PostgreSQL as on MongoDB.
- **A generator that cannot aim** (one an `id-generator` names, such as CosId's, or a replaced generator bean that does not implement `nextIn`): admission claims the id for the request before it routes the command. The first attempt's claim holds, and every later attempt of the request takes that id, so they meet in one aggregate. A claim is written by a majority within the append timeout, as an append is: a claim a failover rolled back would let a retry draw again. Wow removes no claim, since nothing bounds how long an attempt may decide; each is about 120 bytes. A request committed without a claim is still found by the lookup before it. PostgreSQL keys a request per table, and keeps no claims.

Since the aggregates of id-less creations land in their requests' partitions, they spread as the request ids do. Wow's own request ids are UUIDv7 ones, and the partition hash finishes 64-bit FNV-1a with MurmurHash3's `fmix64`, so a caller's own request ids spread across the partitions regardless of which bits differ, as aggregate ids do.

**A request id reused on another aggregate.** A request id committed on one aggregate and sent with a command for another aggregate of the type is answered `wow.command.request-id-reused` (409) where the log's request key meets it: within the first aggregate's partition. An aggregate of another partition does not meet it, so that command commits. PostgreSQL and the in-memory log key a request across the type, and answer it reused wherever the other aggregate lies. A MongoDB log can therefore hold one tenant's request id twice within a type, and a copy of its rows into PostgreSQL fails on the request key at the second. Give each command its own request id.

**Claims grow** by one document for each request whose creation claimed an id. Each holds `claimed_at`, the node's time of the request's first claim, a BSON date that no later attempt changes, so an operator may trim old claims: by a `deleteMany({claimed_at: {$lt: <cutoff>}})`, or by a TTL index of their own on `claimed_at`. A request that committed is found by the log's lookup, which admission runs before it claims, so removing its claim changes nothing for it. A request that has not committed is kept to one aggregate by its claim alone, so a cutoff is safe only past the longest that any attempt of a request may still be sent or decided, every client's retries and every queue that may hold its command included: within it, a removed claim lets a later attempt take another id, and two aggregates of one request may commit.

During a rolling upgrade from 10.0.0-beta.12 or earlier, a node of the old version claims every creation's id (or, before beta.12, draws it without a claim), while a node of the new version aims a default generator's ids at the request's partition without reading the claims: two attempts of one request that reach nodes of the two versions may still commit two aggregates, until every node runs the new version. The same holds while a rolling restart changes the generator a type's `id-generator` names. The ids of a generator that cannot aim are claimed by both.

A new aggregate type's collection is created the first time the log touches it; it needs no restart. Decimals are stored as `Decimal128`, exactly; an append whose payload holds a number MongoDB cannot store exactly is refused.

**At most about 990 aggregate types in one context.** A tail's window, its look past the window, `head`, `heads` and the read of a partition's frontier each read a context's log in one aggregation, with one `$unionWith` for each of the context's log collections, and MongoDB refuses a pipeline of more than 1,000 stages. So once one context has about 997 aggregate types, those reads fail, and with them the context's tails and every read of its heads and frontiers: a subscription's first start from the end, the access walks, the snapshot maintenance, the hand-off probe and the lag readings ([#6763](https://github.com/Ahoo-Wang/Wow/issues/6763)).

A snapshot collection's owner index, `owner_ix`, is also the store's mark of the collection: the store creates it with the collection before `wow_snapshot_table` records the table, so a recorded collection without it was removed, whether the collection was dropped or only the index. Each maintenance round looks for it, once per snapshot collection, and one found missing is recorded removed, its documents kept but no longer served, until its generation is raised, which makes the collection's indexes again and fills it from the log ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation)). Do not drop `owner_ix` by hand. Under `ddl: none` the store does not look.

`wow.ddl` decides whether the stores create their collections and indexes (`auto`, the default), only check them (`validate`), or neither (`none`), as on PostgreSQL ([PostgreSQL](./postgresql#manage-the-schema)).

The query indexes come from a start under `auto`, as on PostgreSQL: those an aggregate declares (`@QueryIndex`), a snapshot collection's `access_null_marker` and a log collection's access indexes. Each is named after its definition: the declared name cut to 42 characters, then `__wq_` and 16 hexadecimal digits of a fingerprint of the declared name, the collection, the keys and the partial filter or sparseness. A changed definition is another index under another name. It is built beside the one it replaces, which keeps serving and is left in place. MongoDB keeps one index of one specification, so an index exactly as planned under another name (one an earlier version built under the declared name, say) is the planned index whatever its name: it is not built again, nothing drops it, and a start's report names it as it stands. A declared rename of an unchanged definition changes nothing. An index MongoDB counts as the same but with another option (hidden, an expiry, a storage engine's) refuses the build, naming it: under `auto` the node stays not ready with that refusal in its readiness' detail, and the build is asked again until the index is dropped or made exactly as planned; under `validate` the start refuses. As on PostgreSQL, the builds are off the start path and a superseded index stays until the operator drops it ([Ops console](./ops-console#query-indexes)). A collection builds one query index at a time. A build takes the collection's exclusive lock as it starts, and a write that comes meanwhile queues behind it; behind an open transaction that holds the collection, the build would wait as long as the transaction lasts. Wow opens no multi-document transaction on MongoDB: such a transaction is an operator's own. On a replica set, a build still waiting for that lock after a second is ended, with nothing of it done, and the node's worker asks again: each attempt holds the collection's writes back for at most that second. If the lock is granted just as the build is ended, the build that had just begun is aborted, and built on the next attempt. A build that has started is not ended: its commit waits for transactions without holding writes back. A node whose build meets another node's build of the same index answers it as building rather than waiting for it. A drop waits at most a second for the lock as well, and is given up and asked again past it, on every topology. MongoDB keeps no index whose build ended before it finished: an index stands, is building or is missing. A start reads a build in progress from `listIndexes` with `includeIndexBuildInfo`, and ends its own build that waits for the lock with `killOp`, which `readWrite` allows. A build's progress comes from `$currentOp`, which shows the server's build to a user who may see every user's operations (`inprog`, which `clusterMonitor` grants); without that grant a build is answered without its progress. On a sharded cluster a build is not ended: through mongos, `$currentOp` shows a shard's operations, and `killOp` ends them, only to a user granted `inprog` and `killop` on the cluster, which the node's user is not asked for. So there a build that meets an operator's transaction holding the collection on a shard waits, and writes to that shard queue behind it, until the transaction ends: at most its lifetime, `transactionLifetimeLimitSeconds` (60 seconds by default). Reads are never held back. A build that meets another node's build of the same index waits for it there too. An index is asserted there, never inferred from the list mongos gives, which is one shard's: every start under `auto` sends each planned index to every shard, which answers at once where it stands and builds it on a shard that lacks it, whatever left it lacking. A start under `validate`, and an inspection, read that one shard's list, so an index that stands on that shard but not on another reads as standing; Wow leaves such a hole only under `auto`, whose next start closes it. Progress through mongos is shown only to a user granted `inprog`; without it a build is answered with its phase alone. `owner_ix` and `space_ix` are the snapshot store's own: it creates them with the collection and checks them under `validate`.

**Under `auto` and `validate`, a start checks the collections the registries list.** As a store starts, it checks that no timer collection of its context exists without a document in `wow_timer_aggregate` (using database-level `listCollections`, which the built-in `read` and `readWrite` roles grant; refusing the start, naming every unrecorded collection, so its timers are never silently dropped) and makes sure of each timer collection `wow_timer_aggregate` lists for its context and, of the types its node serves, each log collection `wow_log_aggregate` lists, as their first use would: an index of Wow's name that differs (a `version_key` or `timer_key` made again by hand without `unique`, say) refuses the start, naming the difference, whether or not the query engine is on. A collection the registries do not list yet, a type that has not appended or scheduled, is made sure of at its first append or timer: created under `auto`, refused there under `validate`. A running timer store also keeps any timer collection it already has in hand when a `due` or `parked` read reloads the registry.

**Under `none`, a missing key still fails the first write.** Nothing is created or checked as a store starts, nor by a read, but a structure that is missing fails at its first write, as a missing table does on PostgreSQL. MongoDB creates a collection that does not exist on its first insert with the `_id` index alone, so the write would stand on none of the unique keys that refuse a duplicate: the log's `version_key` and `request_key`, the timers' `timer_key`, the leases' `lease_key` and the members' `member_key`, the checkpoints' `checkpoint_key`, the topic incarnations' `topic_incarnation_key` and the failure ledger's `ledger_key`. So before the first write of a process that may insert into such a collection (an append, a timer put, a lease acquisition, a heartbeat, a checkpoint save, an incarnation record, a park), a store lists the collection's indexes once, and refuses that write, naming the collection, when it does not exist, and, naming the key, when its index of that name is missing or is not the one `auto` creates (its keys in order, `unique`, `sparse`, its partial filter, no collation), or holds the key under another name, since the store reads a key by its name. A refused write records nothing in the registries, and no later write sends that command. A node's start, the log's reads, and a timer's find, cancels and settles check nothing: a type that never wrote needs no timer collection. So under `none` every type's log collection exists with its keys before a node that knows the type starts. A node's start records every type's collection, and a block names every recorded one, so a missing one does not only refuse its type's first append: a seal of the partition's open block (after a node stops without handing off) writes into every collection the block names, and waits instead, with an error naming the collection, and with it every tail of that partition, until the collection exists with its keys. A block's closing, the placeholder over the sequences its node never gave out, goes into the collection the block was reserved for, which that node's append checked first, so it creates none. A refusal is not remembered: once the key exists, the next write goes on, without a restart. The store's other indexes (the timers' due and parked indexes, the ledger's due and tenant indexes, the snapshots' and the query indexes) are not looked for. Create each key as the refusal writes it: `ddl: auto` started on such a database refuses its structures, since `none` wrote them without their format records. The listing runs within the store's operation timeout, a lease call's within what is left of its TTL; the store's account needs `listIndexes` on those collections (the built-in `read` and `readWrite` roles grant it), and one without it is refused at that write, naming the grant. On a sharded cluster the mongos answers, and MongoDB itself refuses a unique index that does not begin with the collection's shard key, so a collection whose shard key is not a prefix of a key cannot hold that key, and is refused.

**Do not drop a live collection under a running node.** Dropping any Wow collection (`drop()`) while a node is running is unsupported under any `wow.ddl` (`auto`, `validate` or `none`). Each store ensures or verifies a collection, its unique keys and its sharding once per process lifetime (`auto` and `validate` at start or first use; `none` before the first write) and remembers that check. On an event log (`wow_log__<context>__<aggregate>`: `version_key` and `request_key`), appends do not carry an index hint ([#8171](https://github.com/Ahoo-Wang/Wow/issues/8171)): once a live log collection is dropped, MongoDB implicitly recreates it on the next insert with the `_id` index alone, without those unique keys, and writes then go on without duplicate protection (unlike PostgreSQL, where a dropped table fails the write immediately), so concurrent writers at the same version or retried requests can both commit. By contrast, conditional-upsert stores—checkpoints and topic incarnations (`wow_checkpoint`: `checkpoint_key`; `wow_topic_incarnation`: `topic_incarnation_key`), timers (`wow_timer__<context>__<aggregate>`: `timer_key`), leases and lease members (`wow_lease`: `lease_key`; `wow_lease_member`: `member_key`), and the failure ledger (`wow_failure_ledger`: `ledger_key`)—pass their unique key as an explicit index hint on every write that may insert: if such a collection is dropped or its key is removed under a running node, MongoDB refuses the write immediately instead of recreating the collection unindexed or inserting duplicate documents, the store logs an error naming the missing key, and the next write checks the collection again under every `wow.ddl` (`auto` recreates its indexes, though prior data and any sharding configuration are still gone; `validate` and `none` keep refusing until the keys exist again). Dropping a snapshot (`wow_snapshot__<context>__<aggregate>`), reservation (`wow_reservation__<context>__<aggregate>`) or creation-claim (`wow_claim__<context>__<aggregate>`) collection while nodes are running is likewise unsafe: although `_id` remains unique, the implicitly recreated collection loses its sharding configuration and store-managed indexes (`owner_ix`, `space_ix` and query indexes on snapshots, causing snapshot maintenance under `auto` or `validate` to mark the table removed or leaving queries unindexed under `none`) and discards active reservations or pending creation claims. Always stop every node using the database before dropping or recreating any collection; under `validate` or `none`, recreate every dropped collection together with its required unique keys, indexes and sharding before restarting (`auto` recreates them on start or first use). If a collection was dropped by mistake while nodes were running, stop every node immediately, inspect and remove any duplicate documents on an event log (or rebuild a dropped snapshot collection by raising its generation), restore any missing unique keys, indexes and sharding under `validate` or `none`, and restart the nodes so each process re-validates or recreates its unique keys and sharding.

The registries `wow_log_aggregate` and `wow_timer_aggregate` are data, not schema. A store records each log and timer collection there under every `ddl`, the first time it uses it: a tail, `head` and the due read read the collections a registry lists. A log store also records its partition count in `wow_log_aggregate` the first time the log starts. Each record is read first and written only when it is missing, so a store's account needs `find` on a registry, and `insert` to write a record that is missing: under `validate` and `none` too, for a collection that has no record yet. One recorded already (by `ddl: auto`, another node, or by hand) is only read. A store that may not write a missing record refuses that use, naming the document to insert; once an operator inserts it as written, the same account goes on. A log store claims and advances each aggregate type's access walk in its record of `wow_log_aggregate`, so a node's account needs `update` there too. Every stamp of the streams, the walk's and the subscription `wow.access`'s, updates the log collection of its type (`wow_log__<context>__<aggregate>`), so the account needs `update` on the log collections as well, where appends alone need only `insert` and `find`. The start does not check `insert`. A log collection the account may not insert into refuses its type's appends, and each such command is answered unknown, never failed: the driver tries a failed insert again and reports only the last attempt's refusal, which may hide an earlier attempt that was applied, so nothing is compensated. The node reads the stream's version, which holds nothing, so the command's answer is `UNKNOWN` (retrying it with the same request id is safe), one majority read more than a failed command costs, and the keys it reserved expire after the reservation TTL (30 seconds by default), as a hold no appended entry carries does. The node warns at most once a minute a collection, naming the collection and code 13, which tells a missing grant from a failover. Once the grant is given, the next append commits. The append leaves the placeholder of the sequence it took to the tail, which writes it into another log collection of the context, which the tails read as well, so the partition's tails read on: only where no stream can still land, the append's timeout having passed since and the collection holding no document at that sequence. So does a block's closing, whose sequences were never given out. Only the appending node's own tail moves such a placeholder: another node's tail that waits at the sequence seals the appending node's block after its grace, which comes first, and that seal waits, as below, so where several nodes tail a partition its tails go on only once the grant is given. A seal of an open block that names it must reach every collection the block names, so the seal waits, and with it every tail of the partition, until the grant is given. Each refusal is a warning naming the collection and the grant, at most once a minute a collection and kind of refusal. The node checks both each time it starts, on standby too: one update of `wow_log_aggregate`, then one of the log collection of each type it walks, each matching no document, writing nothing and creating no collection, so a type before its first append is checked too. It refuses to start without them, naming the collection, the grant and its context's types: without them a walk could never complete, and the older streams would keep the access attributes they had ([Rebuild and Replay](./replay#access-attributes)). A tool's log, such as `migrate-data`'s, is not checked. A grant taken away under a running node stops the walks it is due: each run logs an error naming the registry, the grant and the type, `wow.access.walk.pending` stays 1 for the type, and the node's next start refuses. A collection without its record (a database restored without the registries' documents, or collections made by hand) is recorded by the first node that uses its aggregate type. Until then, a tail that meets an open block naming it waits there rather than seal the block, and warns, naming the document.

The failure ledger reads what is due by its key index, and creates no index on the partition and the next attempt.

## Queries and read preferences

Snapshot and `events` queries read the primary by default, beside the appends. A free filter over a large collection can scan; send such queries to a secondary with a read preference:

| Key | Applies to |
| --- | --- |
| `wow.mongo.query-read-preference` | Every snapshot and `events` query of the MongoDB stores, such as `secondaryPreferred` |
| `wow.stores.<name>.query-read-preference` | One store's snapshot and `events` queries |

A secondary may lag the primary; a read that must see a write asks for its version instead ([Configuration Keys](../reference/configuration#wow-query)).

## Several databases

Named store instances place aggregate types on different databases or clusters, as on PostgreSQL: `wow.stores.<name>.type: mongo`, with the `client` bean and the `database` each uses ([PostgreSQL](./postgresql#several-databases)). Two log stores may not share one database.

## Backups

The log is the only fact; snapshots, read models and the warehouse are rebuilt from it. Back up the log collections with the creation claims, checkpoints, leases, ledger, reservations and timers, as one consistent backup of the database.
