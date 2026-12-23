# Backend Operations and Troubleshooting

## Startup and shared store checks

- Every Wow service refuses startup on an unknown `wow.*` key (or `WOW_*` env var under a Wow group, including accidental Kubernetes Service links — set `enableServiceLinks: false` on pods if a Service name collides with `WOW_*`), an empty YAML group (`wow.cluster:`), missing durable store outside dev profiles, mismatched `wow_format`, or Manifest/model disagreement.
- All nodes of one service must share the same `wow.service`, `wow.log.partitions`, and store layout.

## PostgreSQL (`wow-postgres`)

- **Schema & DDL:** `wow.ddl` controls DDL (`auto`, `validate`, `none`). Under `auto`, additive columns use `ADD COLUMN IF NOT EXISTS` and new non-unique indexes are created `CONCURRENTLY`. Under `validate`/`none`, apply DDL beforehand; `POST /wow/ops/query-indexes/drop-unplanned` is disabled.
- **Managed query indexes:** Named with suffix `__wq_<16-hex>`. List them with:
  ```sql
  SELECT tablename, indexname FROM pg_indexes
  WHERE schemaname = current_schema() AND indexname ~ '__wq_[0-9a-f]{16}$';
  ```
  Drop unplanned ones via `POST /wow/ops/query-indexes/drop-unplanned` only after all nodes run the same version.
- **Connection pools & query isolation:** If queries share the append pool, Wow's adaptive query bulkhead reserves capacity for appends (quarter to half of pool size, halving under write pressure). For heavy read workloads, give the snapshot and `events` queries a pool of their own: name a second `DataSource` bean in `wow.stores.<name>.query-data-source`. Long log replays (>512 commits) stay on the append pool, under the same query bound, which now starts at the whole size of the query pool, no longer at a quarter of the append pool: set `wow.stores.<name>.query.adaptive.ceiling` below the append pool's size, so that replays cannot take every append connection. That `DataSource` may point at a read replica, but its answers may lag the primary, and no wait of a command covers it, neither the default `snapshot` nor `queryable`. To see a write, read the state with the version the command returned, `GET /<context>/<aggregate>/{id}/state?minVersion=<version>`, which does not use the replica. No query takes such a version, so do not use a replica where a list must show a write at once.
- **Failover & lease store:** If `ownership` health reports `leaseStore` down and logs `holds back its lease acquisitions`, check primary availability, network reachability, and pool exhaustion. Leases expire after `wow.cluster.lease-ttl` (10 s) and partitions reassign once the primary answers a probe.
- **Access walk registry:** Inspect progress directly with `SELECT context, aggregate, access_walk FROM wow_log_aggregate;`.

## MongoDB (`wow-mongo`)

- **Replica set required (no arbiters):** Wow requires a replica set with majority write concern for logs, leases and claims. **Avoid arbiters**: if a replica set with an arbiter loses one data-bearing member, majority writes block and leases cannot renew (startup warns `connects to a replica set with an arbiter`).
- **Sharded clusters:**
  - Log collections (`wow_log__<context>__<aggregate>`) shard by `{partition: 1}` (`wow.mongo.sharding: auto` or `none`). A partition chunk cannot split, so move hot partitions explicitly (`moveChunk` with `forceJumbo`) when adding shards; with default 64 partitions across `S` shards, each shard holds ~`64 / S`.
  - **Scatter-gather warning on ID-less creations:** A creation command without an aggregate ID checks `(tenant_id, request_id)` across every partition (`findByRequestId`), causing a scatter-gather query to every shard even with partition-targeting UUIDv7. For high-throughput creations on sharded clusters, supply the aggregate ID explicitly on the command (for example client-generated UUIDv7 or a deterministic ID from the request ID) so admission routes to one shard.
- **Removed snapshot collection detection:** MongoDB detects a dropped snapshot collection via its `owner_ix` index on the next maintenance round (`wow.snapshot.maintenance-interval`). Dropping `owner_ix` alone also marks the collection removed (`409 wow.query.dataset-unavailable`); recover by raising `snapshot.generation`.
- **Read preference & allocator:** Commands, state reads and every other read of Wow's stores go to the primary, whatever `readPreference` the connection string sets. Only the snapshot and `events` queries can go to a secondary: `wow.mongo.query-read-preference` (or `wow.stores.<name>.query-read-preference`), such as `secondaryPreferred`. A secondary may lag the primary, and no wait of a command covers it, as with a read replica of PostgreSQL above. Watch MongoDB 8.0 allocator memory behavior and `access-walk` impact on median write latency (lower `wow.access.walk-share` if write latency doubles during a walk).

## Kafka (`wow-kafka`)

- **Topics & partition invariants:**
  - Command topic: `wow.<context>.commands` — **must have exact partition count equal to `wow.log.partitions`**, fixed for the cluster's lifetime.
  - Receipts topic: `wow.<context>.receipts`.
  - Published state stream: `wow.<context>.<aggregate>.state` — partition count must be a power of two dividing `4096` (and at least the log's partition count).
  - Ops topics (when Ops service runs): `wow.ops.commands`, `wow.ops.receipts`, `wow.ops.parked.state`, `wow.ops.topology.state`.
- **DDL & isolation:** Under `wow.kafka.ddl: validate`, create topics with exact partition counts before startup. Never share topic names with a 9.x deployment on the same broker — isolate with `wow.kafka.topics.prefix` (non-Wow envelopes stop topic subscriptions).
- **Topic failures:**
  - `wow.subscription.offset.gaps > 0`: broker retention evicted unread offsets; increase topic retention and verify `wow.kafka.offset-gap` policy.
  - `wow.subscription.undecodable.messages > 0`: consumer lacks the writer's event/api version or format; upgrade consumer api module.
  - Node stuck not ready on `topics` health: topic consumer is still joining its lease group; check broker health/ACLs (or set `wow.health.topics.required: false` only if topic readiness should degrade instead of blocking readiness).
  - Commands parked in `wow.commands`: check log reason — missing receipts topic or missing Kafka `Write` ACL on receipts topic; fix topic/ACL before retrying.

## ClickHouse (`wow-clickhouse`)

- **Sink semantics:** ClickHouse is a sink subscription derived from the log (commands are not written, only committed events/state). Duplicate deliveries are deduplicated so queries read once.
- **Schema drift & datasets:** If a sink table was created outside Wow's expected shape or lacks a computed column, sink writes fail naming the table. Dataset queries (`POST /wow/dataset/<context>/<dataset>/query`) answer `409 wow.query.dataset-unavailable` while being revised or unavailable; `wow.query.dataset.max-concurrent` (default 8) bounds concurrent dataset queries (`429 wow.query.busy`).
- **Rebuild the warehouse:** Required after an incompatible table shape. An **access walk** stamps `_state` itself, so no rebuild follows it. Drop the sink's tables and views of the aggregates to refill, then raise `wow.clickhouse.sink.generation` (one key for the whole sink, 2 by default, so 3 is the first raise), then rolling-restart every node. Before the restart, rename every `wow.subscriptions.[<context>.wow.clickhouse-sink@<old>.<aggregate>].*` key to the new generation: one left under the old name refuses the start. The new subscriptions, `wow.clickhouse-sink@3.<aggregate>`, write every published stream again from the beginning of the log. Setting 2 where the key was never set changes nothing: the sink goes on from its checkpoints, and under `ddl: auto` the tables come back without their history. Drop first: what the new generation wrote before the drop does not come back. Under `ddl: validate` or `none`, create the empty tables and views yourself before the restart. Never lower the key: a lower one resumes that generation's checkpoints. Queries miss commits, and no answer says so, until the new subscriptions' `wow.subscription.backlog` is 0 in every partition in several looks and none of their aggregates is parked (`POST /wow/ops/parked/list` with `{"subscription": "<context>.wow.clickhouse-sink@<n>.<aggregate>"}` is empty): a parked aggregate's commits do not count in the backlog. Retry those entries, never skip them.

## Elasticsearch (`wow-elasticsearch`)

- **Indices, aliases and mappings:** Each snapshot or events index uses an alias pointing to a concrete index (`<name>--1`). Under `ddl: validate`, add new `@Access` or searchable field mappings before deploying nodes; retyping an existing mapped field refuses startup even under `auto` until the index is recreated.
- **External index changes require restart:** Each node caches a query model's index mapping and `max_result_window` on first compile until restart. Manual mapping or setting changes in Elasticsearch only take effect in Wow after rolling-restarting the service nodes.
- **Rebuild:** Delete the concrete index (`<name>--1`, never via alias), then raise the generation that fills it, then rolling-restart every node. Delete first: what the new generation wrote before the delete does not come back. Under `ddl: validate` or `none`, create the empty index and its alias yourself before the restart. The key depends on the index:
  - **Snapshot index:** `snapshot.generation` of its aggregate (or `query.snapshot.generation` for a query copy), 1 by default, so 2 is the first raise.
  - **Events index:** `wow.stores.<store>.sink.generation`, one key for all events indices of the store, 1 by default, so 2 is the first raise. The sink then starts from the beginning of the log as `wow.elasticsearch-sink@2.<aggregate>`; a `wow.subscriptions` key under the old name, `wow.elasticsearch-sink.<aggregate>`, refuses the start, so rename it first. Without the raise it goes on from its checkpoint: under `ddl: auto` the index comes back empty, and queries miss the earlier commits without an error. Never lower the key. `events` queries miss commits until the refill is done, told as for ClickHouse above.
- **Outage behavior:** When Elasticsearch is a secondary query/search store, outages mark `secondaryStores` down/degraded without failing node readiness (`stores` stays `UP`); commands and primary reads continue unaffected.
