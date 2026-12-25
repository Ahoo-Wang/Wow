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
- **Connection pools & query isolation:** If queries share the append pool, Wow's adaptive query bulkhead reserves capacity for appends (quarter to half of pool size, halving under write pressure). For heavy read workloads, configure a dedicated query pool or read replica so queries and long log replays (>512 commits) never contend with appends.
- **Failover & lease store:** If `ownership` health reports `leaseStore` down and logs `holds back its lease acquisitions`, check primary availability, network reachability, and pool exhaustion. Leases expire after `wow.cluster.lease-ttl` (10 s) and partitions reassign once the primary answers a probe.
- **Access walk registry:** Inspect progress directly with `SELECT context, aggregate, access_walk FROM wow_log_aggregate;`.

## MongoDB (`wow-mongo`)

- **Replica set required (no arbiters):** Wow requires a replica set with majority write concern for logs, leases and claims. **Avoid arbiters**: if a replica set with an arbiter loses one data-bearing member, majority writes block and leases cannot renew (startup warns `connects to a replica set with an arbiter`).
- **Sharded clusters:**
  - Log collections (`wow_log__<context>__<aggregate>`) shard by `{partition: 1}` (`wow.mongo.sharding: auto` or `none`). A partition chunk cannot split, so move hot partitions explicitly (`moveChunk` with `forceJumbo`) when adding shards; with default 64 partitions across `S` shards, each shard holds ~`64 / S`.
  - **Scatter-gather warning on ID-less creations:** A creation command without an aggregate ID checks `(tenant_id, request_id)` across every partition (`findByRequestId`), causing a scatter-gather query to every shard even with partition-targeting UUIDv7. For high-throughput creations on sharded clusters, supply the aggregate ID explicitly on the command (for example client-generated UUIDv7 or a deterministic ID from the request ID) so admission routes to one shard.
- **Removed snapshot collection detection:** MongoDB detects a dropped snapshot collection via its `owner_ix` index on the next maintenance round (`wow.snapshot.maintenance-interval`). Dropping `owner_ix` alone also marks the collection removed (`409 wow.query.dataset-unavailable`); recover by raising `snapshot.generation`. Under `ddl: none` no round looks: each snapshot query does, and is refused while a recorded collection lacks `owner_ix`; raising the generation alone creates neither, so follow the `none` order in `upgrades-and-rebuilds.md`.
- **Read preference & allocator:** Operational reads against replica sets use primary read preference where linearizability is required; watch MongoDB 8.0 allocator memory behavior and `access-walk` impact on median write latency (lower `wow.access.walk-share` if write latency doubles during a walk).

## Kafka (`wow-kafka`)

- **Topics & partition invariants:**
  - Command topic: `wow.<context>.commands` — **must have exact partition count equal to `wow.log.partitions`**, fixed for the cluster's lifetime.
  - Receipts topic: `wow.<context>.receipts`.
  - Published state stream: `wow.<context>.<aggregate>.state` — partition count must be a power of two dividing `4096` (and at least the log's partition count).
  - Ops topics (when Ops service runs): `wow.ops.commands`, `wow.ops.receipts`, `wow.ops.parked.state`, `wow.ops.topology.state`.
- **DDL & isolation:** Under `wow.kafka.ddl: validate`, create command, receipts, and published state topics beforehand with exact partition counts and at least replication factor 3 and `min.insync.replicas=2` (and grant `DESCRIBE_CONFIGS` on all three so startup verifies durability). Never share topic names with a 9.x deployment on the same broker — isolate with `wow.kafka.topics.prefix` (non-Wow envelopes stop topic subscriptions).
- **Topic failures:**
  - `wow.subscription.offset.gaps > 0`: broker retention evicted unread offsets; increase topic retention and verify `wow.kafka.offset-gap` policy. `wow.subscription.trimmed.starts > 0` is no gap: a new reader started at the first record retained, and re-checks after waiting to catch up so it needs no `offset-gap: earliest` (only a restart or hand-over while waiting under short retention still sees the saved checkpoint and stops at a gap, which needs `earliest` and a restart). On a `*.commands` or `*.receipts` topic, look for what the senders still wait for: the deleted commands never ran, the deleted receipts never arrived.
  - `wow.subscription.undecodable.messages > 0`: consumer lacks the writer's event/api version or format; upgrade consumer api module.
  - Node stuck not ready on `topics` health: topic consumer is still joining its lease group; check broker health/ACLs (or set `wow.health.topics.required: false` only if topic readiness should degrade instead of blocking readiness).
  - Commands parked in `wow.commands`: check log reason — missing receipts topic or missing Kafka `Write` ACL on receipts topic; fix topic/ACL before retrying.

## ClickHouse (`wow-clickhouse`)

- **Sink semantics:** ClickHouse is a sink subscription derived from the log (commands are not written, only committed events/state). Duplicate deliveries are deduplicated so queries read once.
- **Schema drift & datasets:** If a sink table was created outside Wow's expected shape or lacks a computed column, sink writes fail naming the table. Dataset queries (`POST /wow/dataset/<context>/<dataset>/query`) answer `409 wow.query.dataset-unavailable` while being revised or unavailable; `wow.query.dataset.max-concurrent` (default 8) bounds concurrent dataset queries (`429 wow.query.busy`).
- **Degraded `sinks` health (`/actuator/health/wow`):**
  - *Unwritten `wow_catalog` rows*: sink writes continue while background retry backs off; if `wow_catalog` lacks columns under `validate`/`none`, apply the `ALTER TABLE` statements from the warning log and retry picks them up without a commit.
  - *Superseded `_state_flat` view after a rollback or restored schema*: when a newer writer replaced `_state_flat` without a removed property or access attribute, `sinks` reports `DEGRADED` with `view` and `missingColumns` (readiness stays `UP`). Once no node of the other version is running, run the `CREATE OR REPLACE VIEW` statement logged by the warning (add `ON CLUSTER '{cluster}'` on a cluster; do not drop the view). Health clears to `UP` on the next check (at restart or with a write, at most every 15 minutes).
- **Rebuild the warehouse:** Required after an incompatible table shape. An **access walk** stamps `_state` itself, so no rebuild follows it. Once `wow.access.walk.pending` reads `1` for none of the types the sink writes, drop the sink's tables and raise the sink's generation so fresh sink subscriptions refill them from the log. After a rebuild that changes a column's type, create the views of your own over the table again with their decimals converted, then publish the analytics catalog's datasets that read the table or such a view ([Rebuild the warehouse](https://wow.ahoo.me/operate/clickhouse#rebuild-the-warehouse)).

## Elasticsearch (`wow-elasticsearch`)

- **Indices, aliases and mappings:** Each snapshot or events index uses an alias pointing to a concrete index (`<name>--1`). Under `ddl: validate`, add new `@Access` or searchable field mappings before deploying nodes; retyping an existing mapped field refuses startup under `validate`, and under `auto` starts the node with readiness `DOWN` until the index is recreated.
- **Start refused, "The destinations of these sinks refuse the start":** The failure lists every events index that is missing under `ddl: validate`, differs in mapping, settings or alias, or records another layout (the last under `none` too). Mend each as its line says; a changed one is deleted and rebuilt with a raised `wow.stores.<name>.sink.generation` (under `ddl: validate`, create the replacement `<name>--1` index and write alias `<name>` before rolling nodes, since the new generation starts at checkpoint 0). An unreachable cluster or a `403` only warns ("could not be checked") and shows as `DEGRADED` in `sinks`: restore access, no restart needed. An index deleted under a sink checkpoint above 0 does not refuse the start; the sink pauses until its generation is raised.
- **External index changes require restart:** Each node caches a query model's index mapping and `max_result_window` on first compile until restart. Manual mapping or setting changes in Elasticsearch only take effect in Wow after rolling-restarting the service nodes.
- **Rebuild:** Delete the concrete index (`<name>--1`, never via alias) and raise `snapshot.generation` (or `query.snapshot.generation` for a query copy) and rolling-restart nodes.
- **Outage behavior:** When Elasticsearch is a secondary query/search store, outages mark `secondaryStores` down/degraded without failing node readiness (`stores` stays `UP`); commands and primary reads continue unaffected.
