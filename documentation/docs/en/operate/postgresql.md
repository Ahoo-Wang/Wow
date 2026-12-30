---
title: PostgreSQL
description: "Run a service on PostgreSQL: the DataSource, the tables Wow creates, the server settings it needs, failover and synchronous replication, connection pools for appends and queries, placing aggregates on several databases, and schema management."
outline: deep
---

# PostgreSQL

On PostgreSQL, **one database holds everything a service needs**—its event log, snapshots, timers, checkpoints, leases, failure ledger, and unique-key reservations—with zero extra coordinator or outbox table. Appends commit in one autocommitted statement and automatically batch per partition under load (reaching up to **50.3k/s** on 1 node and **81.1k/s** on 3 nodes behind a round-robin load balancer on GCP C3 VMs; see [Capacity Planning](./performance)). This page covers connecting a service, schema validation, server tuning, failover, and pool sizing.

## Connect a service

The server must be PostgreSQL 15 or later (Wow is tested against PostgreSQL 15 and 17): the query side relies on SQL/JSON path functions (`jsonb_path_query_first`), time-zone `date_trunc`, window functions and `percentile_disc`, and Wow probes the server version once at startup, logging a warning without refusing startup if it is older than 15 ([Minimum supported environment](./upgrades#minimum-supported-environment)).

Put `wow-postgres` and HikariCP on the class path and set `spring.datasource.url`, with `spring.datasource.username` and `spring.datasource.password`: the host makes a pooled `DataSource` of them and chooses PostgreSQL. HikariCP's own settings go under `spring.datasource.hikari.*`, such as `maximum-pool-size`. The pool opens at the first connection. Without the URL the host connects to no database.

An application that defines a `DataSource` bean of its own keeps it, and one with Spring Boot's JDBC module (`spring-boot-starter-jdbc`) gets the one Spring Boot makes of the same properties. The eShop's services set only the properties, in their `postgres` profile:

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/application.yaml#postgres -->

```yaml
spring:
  config:
    activate:
      on-profile: postgres
  datasource:
    url: jdbc:postgresql://localhost:5432/eshop_ordering
    username: postgres
    password: postgres
```

`wow.backend: postgres` names the backend instead of leaving it to the beans the application has. Each service has a database of its own; two services never share one.

## The tables

The stores create their tables on first use. Names derive from the context and the aggregate type, so a person or a query service can read one aggregate's data directly:

| Table | Holds |
| --- | --- |
| `wow_log__<context>__<aggregate>` | The log of one aggregate type: one row per committed stream (or per void of a request, below), its facts in columns (version, command, request, scope, causation, operator, access attributes as `jsonb`, `null` when not stamped) and its events; see [Stored log format](../reference/protocols#stored-log-postgresql) for the exact DDL and row layout |
| `wow_log_partition__<context>` | One counter row per partition of the context's log |
| `wow_log_aggregate` | Which aggregate tables each context's log has |
| `wow_snapshot__<context>__<aggregate>` | One row per aggregate: its latest snapshot, state and access attributes as `jsonb`, queried in place |
| `wow_snapshot_table` | The state revision, access schema, claim epoch, and mark count each snapshot table holds, whether it caught up with the log, who fills it from the log's beginning, and the generation it was last filled at |
| `wow_timer__<context>__<aggregate>` | The scheduled commands of one aggregate type, one row per timer, each in its owner's partition |
| `wow_timer_aggregate` | Which timer tables each context has; the due read unions them in one statement |
| `wow_checkpoint`, `wow_lease`, `wow_lease_member` | Where each subscription stands, per incarnation of a topic it reads, and which node owns which partition |
| `wow_database_life` | One row that names the time since PostgreSQL last recovered from a crash. The table is `UNLOGGED`, so a crash empties it; it is there only where a context's snapshots are [covered](#covered-snapshots) |
| `wow_failure_ledger` | The parked aggregates. A row whose `parked` is false parks nothing: it only keeps the versions an operator skipped, or the receipts a retry still waits for |
| `wow_reservation__<context>__<aggregate>` | The unique keys aggregates of one type reserved: one row per (tenant, namespace, `key_digest`), whose `reservation` is a JSON text: `conf` the aggregate whose commit holds the key, `holds` the attempts that have it pending; [the key itself is not stored](../guide/unique-keys#what-is-stored-of-a-key) |
| `wow_format` | The format version of each structure |

A log table's keys are the position (`partition`, `sequence`), the version (`tenant_id`, `aggregate_id`, `version`) and the request (`tenant_id`, `request_id`): the database itself refuses a second commit of the same version or the same request.

**Checkpoints and leases.** `wow_checkpoint` keys a checkpoint by (`service`, `lease_group`, `incarnation`, `subscription`, `partition`), `wow_lease` a lease by (`service`, `lease_group`, `partition`), and `wow_lease_member` a node's record by (`service`, `membership`, `node`), its `groups` the names of the lease groups it serves. Each is a column of its own, compared for equality only. `lease_group` is a group's name within its service: `<context>` for a context's log, in every store that holds one of its log groups, `topic:<topic>` for a topic its subscriptions read, `topic-partitions:<topic>` for how many of that topic's partitions each of them has reached (the `position` of its checkpoint at partition 0), `intake:<context>` for the checkpoints of the context's command intake ([Kafka](./kafka)), `snapshot-stores:<context>` for which subscription writes which of the context's snapshot tables (in the default log store; `subscription` is `<aggregate>/<store>`, `partition` is `0` for `wow.snapshot` and `1` for `wow.snapshot:<store>`, and `position` a count, odd while it writes the table), and the names of the node's own maintenance leases, which add `#<what>` to the context's (`<context>#access-walk/<aggregate>`, `<context>#snapshot-rebuild/<store>/<aggregate>`). Each log group keeps its checkpoints in its own store, so a store's name is no part of the key: a store renamed over the same database keeps its log group's positions, but for the subscriptions named after the store, such as its snapshot subscription `wow.snapshot:<store>`, which start again under the new name. Changing which log store is the default stays unsupported ([Several databases](#several-databases)). Views and logs show a log group outside the default store as `<context>#<store>`, a name that is never stored. `service` is `''` for a group a tool owns, `migrate-data`'s. `membership` is `''` for a node's membership of its service. Two memberships narrower than a service have rows of their own under the plain `service`, `membership` naming each. `<context>#model` is a node of the context's models, its `groups` the `<aggregate>@<stateRevision>/<accessSchemaHash>` of each model the node serves and `snapshot:<aggregate>/<store>/<0|1>` for each snapshot table it writes. `#listing-keys` is the key a node encrypts the cursors of its parked entries' listings with ([Security](./security#authorize-commands)), its `node` `<node>/<key id>` and its one group the key: written when the node gives out a cursor, at most every 30 minutes, and expired an hour later. Whoever reads these rows can read the cursors, so let no one read them who may not read the parked entries. `membership` is compared for equality only, never taken apart.

**Voids.** When a command's pending reservation expires and another aggregate takes its key over, or when a server-owned creating command without an aggregate id is refused at admission, Wow voids that command's request: a row that holds the request key alone, so that an append of that request still in flight can never commit. A void has partition `-1`, the position after the table's last void's, and `NULL` in every column a stream has: it is its row alone, so a copy of the table's rows by any means carries the voids whole. No tail, read or query of Wow sees it, and it is never removed. SQL written over the log tables does see voids: filter them out with `version IS NOT NULL`. This counts them:

```sql
SELECT count(*) FROM wow_log__<context>__<aggregate> WHERE version IS NULL;
```

**A snapshot table dropped under its record** in `wow_snapshot_table` is not created again: the first statement that misses it, or the next start, records it removed, and it is served no more until its generation is raised (`snapshot.generation`, or `query.snapshot.generation` for a query copy), which creates it again and fills it from the beginning of the log ([A snapshot table removed under its record](./replay#fill-it-again-raise-its-generation)). Under `ddl: none` its queries are refused while it is missing, and nothing is written to the record, so one put back empty is answered from as it is: [fill it again in this order](./replay#fill-it-again-under-ddl-none).

**Formats.** Every structure claims its format version in `wow_format` before it is created. A structure recorded under another version, or one that exists without a record, is refused: a build of Wow never reads or writes a layout it does not know. A table whose schema holds a `wow_format` shadowed by an earlier `wow_format` on `search_path` is refused: point `currentSchema` or `search_path` at the schema holding this service's tables (do not drop `wow_format`).

## Manage the schema

`wow.ddl` decides what the stores do with their tables:

| `wow.ddl` | Does |
| --- | --- |
| `auto`, the default | Creates what is missing, then checks what it found as `validate` does |
| `validate` | Creates nothing, and refuses to start on a missing table, one of another format, one without a key of Wow's schema or a column added within its format, a missing index, or a column, a `CHECK` or an index that differs from Wow's schema, naming it |
| `none` | Creates nothing; checks the format versions `wow_format` records (at a start and when a type is first used or found in a registry), verifies that each context's partition counters cover `0..partitions-1` and probes readable log tables for surviving entries in missing or higher partitions, checks a log table's version and request unique keys before its first append or void in a process, and, where snapshots are [covered](#covered-snapshots), the table `wow_database_life` |

A deployment whose database account may not create tables runs once with an account that may, or applies the schema itself, and then runs with `validate`. `wow.stores.<name>.ddl` sets it for one store.

**The keys are checked.** A table's unique keys are what refuse a duplicate write: a log table's version key refuses a second commit of one version, its request key a second commit of one request. `CREATE TABLE IF NOT EXISTS` leaves a table that exists as it is, so under `auto` and `validate` a store checks that each table it uses has a unique index over each key's columns (any name, any column order, no predicate), and refuses to start, naming the table and the key, when one is missing. Under `none`, before a log table's first append or void in a process, the store checks its version key `(tenant_id, aggregate_id, version)` and request key `(tenant_id, request_id)` by the same rule and refuses, naming the table and each missing key, without caching the refusal so a key restored afterwards is taken without a restart; every other PostgreSQL store's writes use `ON CONFLICT (<columns>)`, which PostgreSQL refuses itself (`42P10`) when the key is missing. A schema applied by hand keeps every `PRIMARY KEY` and `UNIQUE` of Wow's statements. The other indexes are checked by name: `auto` creates a missing one, `validate` refuses it.

**So is the rest of the schema.** Under `auto` and `validate` a store also compares each table — `wow_format` included — with what Wow's statements make: each column by its type, its collation, `NOT NULL` and its default expression (literal `NULL` defaults normalize to none), each `CHECK` by its definition (under any name), and each index by its whole definition, `pg_get_indexdef`, its predicate included. It refuses to start on any difference, naming the table and the column or the index, what it found and what Wow's schema makes (`wow_log__shop__order.tenant_id is text COLLATE "default" NOT NULL, where Wow's schema makes text COLLATE "C" NOT NULL`). The keys compare by code point, so a key column of another collation would order a cursor's pages, and compare its keys, otherwise than Wow reads them; writes also rely on declared column defaults such as the ledger's `revision` and the snapshot registry's `removed` and `generation`. Extra columns and extra `CHECK` constraints beyond what Wow's statements declare pass, so rolling upgrades within a format and operator-added auxiliary columns do not refuse startup. The comparison runs Wow's statements again on temporary tables of the same names, in a transaction it rolls back, so the store's account needs the `TEMPORARY` privilege on the database, which PostgreSQL grants to every role by default; without it the start is refused, naming the grant. It also needs a writable session: on a read-only one, such as a standby's, PostgreSQL refuses the temporary tables, and no store of Wow's opens on one.

**When the tables are checked.** As a store starts under `auto` or `validate`, it checks that no timer table of its context exists without a row in `wow_timer_aggregate` (refusing the start, naming every unrecorded table, so its timers are never silently dropped) and makes sure of each timer table `wow_timer_aggregate` lists for its context and, of the types its node serves, each log table `wow_log_aggregate` lists, as their first use would: a missing key, index or column refuses the start, naming it, whether or not the query engine is on. A table the registries do not list yet, a type that has not appended or scheduled, is made sure of at its first append or timer: created under `auto`, refused there under `validate`. A running timer store also keeps any timer table it already has in hand when a `due` or `parked` read reloads the registry. The reservation tables `wow_format` lists in the schema are checked at the start too, a dropped one left alone; the store cannot tell whose they are, so services that share a schema check each other's.

**The registries are data.** The tails find a context's log tables only in `wow_log_aggregate`, and the timer loop its timer tables only in `wow_timer_aggregate`. Under every `wow.ddl`, a store reads its registry at startup and writes a missing row at a table's first use, so the account needs `SELECT` and `INSERT` on both. A schema applied by hand, such as a schema-only copy of a database, has the registries' tables but not their rows. `validate` and `none` refuse a table whose row they cannot write, naming the registry: grant the account `INSERT` there, and the store writes the row itself at the next use. Do not insert it by hand. A tail that waits at a sequence its counter has passed, an entry no registered table holds, warns after 30 seconds, naming the partition and the sequence; after a minute of waiting, the node's `subscriptions` health also reports the subscription `DEGRADED`, naming the partition under `waiting` ([Health](./observability#health)).

**Access walks and stamps need `UPDATE`.** A log store claims and advances each aggregate type's access walk in `wow_log_aggregate`, so a node's account needs `UPDATE` on `wow_log_aggregate` (or on its `access_walk` column). Every stamp of the streams, the walk's and the subscription `wow.access`'s, updates the log table of its type (`wow_log__<context>__<aggregate>`), so the account needs `UPDATE` on the log tables (or on their `access`, `access_version`, and `access_as_of_epoch` columns) as well, whereas appends themselves need `INSERT` and `SELECT` on the log tables together with `SELECT` and `UPDATE` on the context's partition counter table (`wow_log_partition__<context>`). The node checks both each time it starts under every `wow.ddl` (on standby too), reading `has_column_privilege` on `wow_log_aggregate` and on each existing log table of the types it walks — writing nothing, taking no table lock and creating no table, so a type whose log table does not exist yet is left to its first use. It refuses to start without them, naming the table, the `UPDATE` grant and its context's types: without them a walk could never complete, and the older streams would keep the access attributes they were written with ([Rebuild and Replay](./replay#access-attributes)). A tool's log, such as `migrate-data`'s, is not checked. A grant taken away under a running node fails the claims, advances and stamps (`42501`), naming the table, the grant and the type, and the node's next start refuses.

**Minimal privileges under `validate`.** An account running the event log under `wow.ddl: validate` needs:

- `USAGE` on the schema, `TEMPORARY` on the database (for `validate`'s temporary-table schema check), and `SELECT` on `wow_format`;
- `SELECT` and `INSERT` on both registries (`wow_log_aggregate` and `wow_timer_aggregate`), plus `UPDATE` on `wow_log_aggregate` (or on its `access_walk` column) for access walks;
- `SELECT` and `UPDATE` on `wow_log_partition__<context>` (startup verifies that the partition counters cover `0..partitions-1` and probes log tables of the context for surviving entries in missing or higher partitions — when all `0..partitions-1` counters exist, a log table lacking `SELECT` logs a warning and is skipped so per-type append-time grant refusals still hold, whereas missing or empty counters refuse an unreadable table naming `SELECT`; tails read its counters, and every append bumps the partition sequence counter);
- `INSERT` and `SELECT` on each log table (`wow_log__<context>__<aggregate>`), plus `UPDATE` (or column-level `UPDATE (access, access_version, access_as_of_epoch)`) for access stamping.

The other stores (`wow_snapshot__…`, `wow_snapshot_table`, `wow_timer__…`, `wow_checkpoint`, `wow_lease`, `wow_lease_member`, `wow_failure_ledger`, `wow_reservation__…`) need `SELECT`, `INSERT`, `UPDATE`, and `DELETE` on their respective tables as used by the service. `wow_database_life` needs `SELECT` and `INSERT`.

Where `wow.stores` names several stores, each start asks every PostgreSQL store a type's log is not on whether it holds the type's commits ([Several databases](#several-databases)), one that keeps snapshots alone too. So where such a store's search path has a `wow_log_aggregate`, a snapshots store beside the log say, its account needs `SELECT` there, and on the log table of each type the service serves that the registry lists. An account without one of them is refused at the start under every `wow.ddl`, naming the grant.

The query indexes an aggregate declares (`@QueryIndex`) come from one start under `auto`: it builds each with `CREATE INDEX CONCURRENTLY` under a name that carries the fingerprint of its planned definition, a readable stem of 42 characters at most (the declared name whole, cut only when it alone is longer, after as much of the table's name as the rest allows), then `__wq_` and 16 hexadecimal digits. A changed definition is another index under another name: it is built beside the one it replaces, which keeps serving and is left in place: a start drops no index, since a node of the earlier version may still use it. A valid index under a planned name is the planned definition, so a build that finished is never built again, even one whose node stopped before it ended; one that ended before it finished is dropped and built again. One session builds a table's indexes at a time, under a lock of its own that no other step of the table waits for, so a build, however long, holds back no other node's start or first write; it runs with no lock or statement timeout, waiting for the transactions before it however long they last. The builds are off the start path: the node starts at once, and one worker of the node's builds what its plan lacks, asking again with a backoff while a build that another node or session runs goes on, until every planned index stands, then ends. Until then the node is not ready: its readiness' `queryIndexes` part is `DOWN`, naming what is missing, invalid or building, the session that builds it and how far, read from `pg_stat_progress_create_index`, which shows another role's sessions only to members of `pg_read_all_stats`, so run every node of a service under one role. A build a store fails is logged once, kept in that detail, and asked again. A rollout whose new pods build a large table's index waits for it: the new pods are not ready until their indexes stand while the old ones keep serving, and a deployment's progress deadline or `helm --wait` may run out before the build ends. A superseded index stays until the operator drops it ([Ops console](./ops-console#query-indexes)). `validate` checks that each planned name holds a valid index, so an index built by hand under another name, or one of an earlier definition, is refused. The suffix `__wq_` and 16 hexadecimal digits is Wow's: name an index of your own on a Wow table otherwise. A release that changes how an index is planned builds the declared indexes once more, under their new names.

## Server settings {#server-settings}

**TCP keepalives.** A node that dies without closing its connections leaves their backends open, and an open transaction among them holds its locks. Set the server's keepalives so that it notices within about a minute and ends them:

```sql
ALTER SYSTEM SET tcp_keepalives_idle = 30;
ALTER SYSTEM SET tcp_keepalives_interval = 10;
ALTER SYSTEM SET tcp_keepalives_count = 3;
SELECT pg_reload_conf();
```

The defaults follow the operating system, often two hours of silence before the first probe. On the client side, the host's built-in `DataSource` automatically enables pgjdbc's `tcpKeepAlive=true` on `jdbc:postgresql:` URLs unless you set `tcpKeepAlive` explicitly in the URL or under `spring.datasource.hikari.data-source-properties`.

**WAL and checkpoints.** Event-sourced services append continuously and update snapshots in place, which generates steady WAL volume. PostgreSQL's default `max_wal_size = 1GB` and `checkpoint_timeout = 5min` trigger frequent checkpoints under sustained write load, adding full-page write I/O spikes and p99 append latency jitter. For production write workloads, raise the WAL budget and compress full-page images:

```sql
ALTER SYSTEM SET max_wal_size = '8GB';
ALTER SYSTEM SET checkpoint_timeout = '15min';
ALTER SYSTEM SET wal_compression = 'lz4';
SELECT pg_reload_conf();
```

Size `max_wal_size` to hold at least one full `checkpoint_timeout` window of peak WAL (typically 8 GB to 16 GB on high-throughput services), with `checkpoint_completion_target = 0.9` (PostgreSQL's default since 14) so dirty buffers flush smoothly across the interval. `wal_compression = lz4` requires a PostgreSQL build with LZ4 support (use `pglz` if LZ4 is not built in).

**Wow's bounds inside its transactions.** Each transaction a store opens starts with one batch of `SET LOCAL`, sent with its first statement in the same round trip (a first statement that batches rows sends it on its own first), and derived from the connection's timeout (`wow.postgres.operation-timeout`, 30 seconds by default), with no setting of its own:

| Setting | Value | So that |
| --- | --- | --- |
| `statement_timeout`, `lock_timeout` | The timeout less 1 second, at least 1 second: 29 seconds by default | The server cancels a statement (`57014`) before the client gives up, and the connection survives |
| `idle_in_transaction_session_timeout` | Twice the timeout: 60 seconds by default | The server ends a transaction its node left open, a crashed node's among them |

A query's transaction gives its own budget instead and opens read-only. `SET LOCAL` ends with its transaction, so nothing stays on the application's pool.

**The appends' bound.** `wow.postgres.append-timeout` (5 seconds by default, a store's `append-timeout`, `wow.stores.<name>.append-timeout`, overrides it) bounds an append: its statement and the locks it waits for, from the call's start. The wait for a connection counts against it, but only the pool ends that wait: `spring.datasource.hikari.connection-timeout` (30 seconds by default) should not exceed `append-timeout`. The bound is below the default wait timeout, so a command appending while the database is stalled is answered before its wait ends. An append, one autocommitted statement, is sent with `statement_timeout` and `lock_timeout` of what is left of the bound less 1 second, in whole seconds and at least 1 second, set local to its transaction in the same message (`set_config(…, true)`), so they end with the statement and the server logs no warning for them. A statement the server cancels at the bound (`57014`, `55P03`) committed nothing: the command is answered `wow.storage.unavailable`, sent again with the same request id. An append that got its connection only after the bound is not sent and is answered the same. Only an append whose server stopped answering is answered `wow.command.unknown`, as is a commit that waits longer for its WAL flush or a synchronous standby, which no `statement_timeout` ends. A deployment whose appends wait on long locks, such as a migration's, raises the bound for that time rather than let the commands fail.

**The schema step.** The stores read the catalog before they create anything, so a current schema takes no table lock. A statement that must run waits at most 5 seconds for a lock and is tried up to 5 times in all, backing off from half a second; then the start fails, naming the table and the sessions that hold it. Nodes that start together run one table's steps one at a time.

**Snapshot saves and `fillfactor`.** A snapshot save rewrites its aggregate's row. PostgreSQL keeps that update out of the indexes (a HOT update) only when no indexed column changes and the row's page has room for the new version.

- **A declared index on a `state` field** (`@QueryIndex`) indexes `state`, which every save changes, so every save of that aggregate is a full update, at any `fillfactor`.
- **Without one,** a table whose states fit a page several times keeps room on each page for a new version with:

  ```sql
  ALTER TABLE wow_snapshot__<context>__<aggregate> SET (fillfactor = 80);
  ```

  A page then keeps a fifth of its 8 kB, so 80 suits states up to about 1.6 kB.

Measured on 20,000 snapshots of about 1.2 kB with 100,000 saves:

| `fillfactor` | HOT saves | Heap |
| --- | --- | --- |
| 100 (the default) | 75% | 24 MB at load, 46 MB after the saves |
| 80 | 100% | 37% larger at load, unchanged by the saves |

The setting applies to pages written after it; `VACUUM FULL` rewrites the existing ones, under an exclusive lock. Wow sets no `fillfactor` of its own.

**Access walks and `VACUUM`.** An access walk updates every row it stamps in an aggregate's log table (`wow_log__<context>__<aggregate>`). Because PostgreSQL's MVCC writes a new tuple for every updated row and leaves the superseded tuple behind until vacuumed, a walk over a large log table leaves substantial dead tuples and heap/index bloat; autovacuum reclaims them eventually, though it may lag behind on large tables. Run `VACUUM ANALYZE wow_log__<context>__<aggregate>;` after a walk completes to reclaim reusable space and refresh planner statistics (reserve `VACUUM FULL` for a maintenance window, since it takes an exclusive table lock).

## Failover {#failover}

On one PostgreSQL server, a row is visible only once its transaction commits, and the log's appends commit with their WAL flushed (`synchronous_commit` at its default, `on`). The subscriptions read committed rows, so a crash of the server loses nothing a subscription acted on.

A failover to a standby keeps that guarantee only with synchronous replication. PostgreSQL replicates asynchronously by default, and a promoted asynchronous standby lacks the commits it had not yet received. The old primary had acknowledged those commits, and the subscriptions may already have acted on them. Wow cannot see the replication from its connections: this is the deployment's to decide.

**What an asynchronous failover can leave behind.** The new primary holds an earlier, consistent point of the database: its log, checkpoints and counters stop at the same place. What the subscriptions did with the lost commits stays where it went:

- a saga's derived command, committed in another context;
- a message on Kafka, read by other contexts;
- a projection's write to another system, such as a view or an index;
- a snapshot kept in another store;
- a state in the shared cache of a type listed in `wow.cocache.publish`, which the running nodes do not check again.

The log then gives the lost positions and versions to new commits, so one aggregate version can appear twice outside the service, with different events.

**Finding them.** The checkpoints in the database went back with the log, so they show no gap. Compare the log's head with what is kept outside it:

- a subscription whose checkpoints are in another store stands past its partition's head (`GET /wow/ops/subscriptions` shows each partition's position and head, [The Ops Service and Console](./ops-console#without-the-ops-service));
- the service's Kafka topics, and the read models and systems the subscriptions write, hold commits the log no longer has.

**Stop every node before promoting an asynchronous standby,** then follow [Restore a database](./backup#restore-a-database) from step 3 onward (the step after the restore) and tell the owners of the contexts that read the service's streams. A failover tool that promotes a standby by itself requires a synchronous standby.

**If an asynchronous standby was promoted while nodes were still running,** a running node can keep its higher position in memory and silently pass over new commits that take the lost sequences—and may even save that higher checkpoint onto the new primary as it stops (a restart then refuses while the log head is below that checkpoint, and passes over those sequences once the head reaches it). Stop every node at once, follow [Restore a database](./backup#restore-a-database) from step 3 onward (and [When checkpoints are ahead of the log](./backup#when-checkpoints-are-ahead-of-the-log) if a node saved a checkpoint past the new head), and rebuild every read model—including snapshots and read models in this database too ([Rebuild and Replay](./replay)). Whatever sagas, reactors, and published streams passed over before the nodes stopped stays passed over.

**Closing it.** Make the failover target a synchronous standby. On the primary's `postgresql.conf`:

```ini
synchronous_standby_names = 'ANY 1 (standby_a, standby_b)'
synchronous_commit = on
```

- **`synchronous_standby_names`** lists the standbys, by their `application_name`, that a commit waits for:
  - `FIRST n (…)` waits for the `n` connected ones listed first;
  - `ANY n (…)` waits for any `n` of them.

  It is set only in the configuration file or on the server's command line.
- **`synchronous_commit = on`**, the default, makes a commit wait until those standbys have flushed it to durable storage. `remote_apply` waits too until they have replayed it, so it is visible to queries there, at a larger delay.
  - `remote_write` waits only for the standby's operating system to have the data, which a crash of that operating system loses.
  - `local` and `off` wait for no standby.
- **Set for Wow's account.** `synchronous_commit` can also be set per role, database or connection, and a value there replaces the server's for Wow's commits. Wow itself lowers it only for the [covered snapshot saves](#covered-snapshots).
  - `local` there gives up the standbys' guarantee. Wow does not refuse it.
  - `off` there loses committed events even without a failover: PostgreSQL then answers a commit before it is on its own disk. Outside development, a store that holds more than snapshots refuses it, and so does `migrate-data`. Wow asks each new connection once, before its first write, ends one that is `off`, and names in the failure what set it: the server, the database, the role or the connection. In development the store warns once.
  - A change by `ALTER ROLE` or `ALTER DATABASE` reaches only new connections, so Wow meets it. A reloaded configuration file, or a `SET` by other code that shares the pool, also reaches open connections, which Wow does not ask again. HikariCP replaces each within its `maxLifetime`, 30 minutes by default (except the lease store's dedicated connection, which stays open while healthy).
  - A store that holds only snapshots is not asked. Keep it `on` there too: after a crash a snapshot can stay old until its aggregate's next command.
- **What the tails read.** While a commit waits for its standbys, PostgreSQL keeps it invisible to other sessions, so a tail reads nothing a synchronous standby lacks. A waiting commit becomes visible on the primary alone only when its wait is cancelled, or when the primary restarts during it: cancel no backend that waits for replication.
- **Promote a synchronous standby.** With `ANY`, promote the one furthest ahead.

**What it costs a commit.** Each commit waits at least one round trip to its synchronous standbys, longer with `remote_apply`, and holds its locks meanwhile. Keep the standbys close to the primary. A commit waits for as long as its standbys are missing, so with one standby named, a stopped standby stops every commit. Name one more than a commit waits for (`ANY 1` of two, or `FIRST 1` of two). The node's calls wait at most `wow.postgres.operation-timeout`, then fail ([Size the pools](#size-the-pools)).

**On a managed service.**

- Amazon RDS's Multi-AZ DB instance replicates synchronously to its standby, and a Multi-AZ DB cluster commits once at least one reader acknowledges. An RDS read replica is asynchronous.
- Amazon Aurora writes the cluster volume, shared by the writer and its replicas, synchronously to six storage nodes across Availability Zones. A global database replicates to its other Regions asynchronously.

A failover to an asynchronous replica is the case above.

## The covered snapshots {#covered-snapshots}

A context's log, its snapshot subscription's checkpoints and its snapshots are on one store by default, and its snapshot saves then commit with `synchronous_commit = off`: they wait for neither the local flush nor a standby. A snapshot lost this way is written again from the log, since the checkpoint that covers it is never saved without it. A context with one type's log, snapshots or query copy on another store has no covered snapshots, for any of its types: each snapshot save then waits as every other commit does.

**When a standby takes over.** The checkpoint that covers the snapshots commits after them and waits for the standbys, and the WAL reaches a standby in order, so a standby that has the checkpoint has the snapshots. A snapshot it lacks is past its last checkpoint, and the subscription writes it again from the log.

**When PostgreSQL crashes.** It loses the snapshots whose WAL it had not flushed, all of them past the last checkpoint. A node that starts afterwards reads on from that checkpoint, and writes them again. A node that ran all along does the same without a restart and without a new command: the subscriptions of its partitions stop, and start again from their stored checkpoints, with the line `The store recovered from a crash since partitions […]` in its log. It goes on taking commands. As after a restart of the node, each subscription handles the entries past its stored checkpoint again. Until the snapshots are written, the snapshot queries answer from the versions before. A cached count may lag for longer: one taken in between is served until its `wow.query.count-cache.ttl` is over, 30 seconds by default.

**How a node sees the crash.** `wow_database_life` holds one row. PostgreSQL empties an `UNLOGGED` table whenever it recovers from a crash: after the server or its machine was killed, and after a single backend was, which leaves the server's start time as it was. A standby never has the row, so it is gone after a failover too; a clean restart keeps it. A node saves a checkpoint that covers snapshots only while the row is the one it read when the partition started.

So the table is checked under every `wow.ddl`, `none` included. A node whose snapshots are covered refuses to start when the table is missing, when it is not `UNLOGGED`, or when its account may not `SELECT` and `INSERT` there, and names the statement or the setting that mends it. Keep the table `UNLOGGED`: the row of a logged one outlives a crash, and the lost snapshots would pass unseen.

## Size the pools

Each node holds a few connections for its appends, its subscriptions, its timers and its leases, and more for its queries. The appends wait whenever the pool is exhausted, so give the queries a pool of their own:

- Define a second `DataSource` bean and name it as the store's `query-data-source`: snapshot and `events` queries then draw from it, and never hold a connection an append waits for. It may point at a read replica. A replica may lag the primary without a bound, and no command wait covers it ([Reading Your Own Writes](../concepts/read-models#reading-your-own-writes)). It must see the store's tables: a query of a table that the store's own `DataSource` sees and this one does not (another database, a `currentSchema` without it, a replica that has not caught up) is refused with `wow.query.dataset-unavailable` (409), which names `query-data-source`. A table neither sees was not made yet, and is answered as empty.
- Without one, the queries share the appends' pool, and the node bounds them to a quarter of it, at least 2. It lowers the bound while appends slow down or wait for connections, and raises it as they recover, up to half of the pool ([Configuration Keys](../reference/configuration#wow-query-adaptive)).

Count the connections per database before raising each node's pool size:

```text
nodes * pool + rolling + admin <= max_connections
```

- `nodes * pool` is the steady-state footprint of the service's nodes (`spring.datasource.hikari.maximum-pool-size` times the replica count). HikariCP's default of `10` suits development and light services; for high-throughput production deployments, **`maximum-pool-size: 32`** is the benchmark-validated starting point per node, giving appends headroom while allowing PostgreSQL's pool-adaptive snapshot catch-up (`min(8, max(pool / 4, 2))`) to scale from 2 up to 8 concurrent batches.
- `rolling` is at least one extra node's pool (`pool`, or `maxSurge * pool`) to cover rolling upgrades and a replacement pod while a crashed node's backends wait for TCP keepalives to close them.
- `admin` reserves connections for migrations, monitoring, backups, and operator sessions (typically 10–20).

For example, a 4-node service with `maximum-pool-size: 32` and a 1-node rolling surge needs at least `4 * 32 + 32 + 20 = 180` connections, so set PostgreSQL's `max_connections` to `200` or higher.

Each connection a store borrows — and the queries' schema reads — waits at most `wow.postgres.operation-timeout` for a reply (30 seconds by default, a store's `operation-timeout`, `wow.stores.<name>.operation-timeout`, overrides it), the background snapshot-shape freshness check at most 2 minutes (115 seconds server `statement_timeout`), and the schema's DDL statements at most 5 minutes: a reply lost on the way, in a failover or behind a proxy, fails the call as a transient error and its connection is replaced, instead of blocking it. Queries keep their own budget (`statement_timeout`) on the query data source (or the store's when none is set), and their reads interrupt their socket at the budget or when the caller leaves, closing and replacing the connection and cancelling the statement on the server in the background instead of waiting on a lost reply. A pool whose driver already has a shorter `socketTimeout` keeps it. The server bounds each of Wow's transactions from the same timeout ([Server settings](#server-settings)). A timeout of zero or below, or past about 24.8 days (a JDBC network timeout is an `int` of milliseconds), refuses the start, naming the key.

## What an idle node reads {#what-an-idle-node-reads}

A node reads its partitions even when nothing is sent to it, for the entries other nodes appended there, which its own commits do not bring its tails (this node's own commits reach them at once):

- **Every half `wow.log.max-poll-interval`** (0.5 s by default), one statement reads the counter rows of all the partitions the node owns, per log group (`WHERE partition = ANY(?)`). A partition whose counter is past its tail is read, its head and then its entries, once the tail has been idle half that interval.
- **Every 10 s** (or `max-poll-interval` when longer), the same heads in one statement: the backstop, which on PostgreSQL finds nothing the counters did not, since a counter row moves with every append.
- **Every `wow.node.sample-interval`** (10 s), the node's sampler reads the same heads in one statement, for the lag it reports; its health check sends a separate head lookup of partition 0 only when the sample did not read that log (a standby node, one owning no partitions, or an unread group).

These are one node's reads, per log group: each node reads the partitions it owns, so the service's reads grow with its nodes. With the defaults, a node makes about two statements a second over the counter rows and two more every 10 s for the batched heads (one for the backstop, one for the sampler); three nodes make three times that.

So an entry another node appends is read within `max-poll-interval` of a pause in its tail. Leases, membership and the timer loop read on their own schedules beside these.

## Several databases

A service whose aggregate types keep their data in different databases names its store instances and places each type on one:

```yaml
wow:
  stores:
    orders:
      type: postgres
      data-source: ordersDataSource
    archive:
      type: postgres
      data-source: archiveDataSource
  log:
    store: orders
  snapshot:
    store: orders
  aggregates:
    "[shop.invoice]":
      log:
        store: archive
      snapshot:
        store: archive
```

Each store runs on the `DataSource` bean it names, and two log stores may not share one database. An aggregate type whose `log.store` names another store keeps its log, its subscriptions' checkpoints, its failure ledger, its timers and its reservations there; the leases stay on the default log store. Its snapshots do not follow the log: without a `snapshot.store` of its own they stay on the default snapshot store.

**One aggregate type's log stays in one database.** A log is placed whole: Wow does not spread the partitions of one type over several PostgreSQL databases. When [one database is not enough](./performance#scaleout-ceiling):

- place other aggregate types, their logs and their snapshots, on databases of other servers, since the databases of one PostgreSQL server share its CPU and its WAL. A context split so has no [covered snapshots](#covered-snapshots) any more;
- give a type that still fills its server a faster one, or move its snapshots to a store on another server ([how](./replay#a-new-snapshot-store));
- place a type that needs more than one server on a sharded MongoDB cluster, which spreads its log [by partition](./mongodb#sharded-clusters). Measure that cluster at your own rate first: Wow has measured no sharded one, and on the same kind of store VM one MongoDB carried about half of what one PostgreSQL did (<!-- perf:gcp-snapshot/sweep.mongo.3.e1-sweep:sustainable.value -->30,773.8/s<!-- /perf --> against <!-- perf:gcp-snapshot/sweep.postgres.3.e1-sweep:sustainable.value -->57,856.7/s<!-- /perf -->, [three nodes](./performance#round-robin-yield)).

**Choose a type's log store before its first commit.** Changing `log.store`, the type's own or the default, once there are commits is not supported, and the start is refused, on standby too. Before it takes a command, a node asks every other store of `wow.stores` that holds logs whether it has a commit of each type the node serves; the refusal names the type, both stores and the key that places the log. It compares the tables, not the names, so a store may be renamed, or opened over another `DataSource` bean of the same database and schema. Each of those stores must answer, so its account needs the grants of [Manage the schema](#manage-the-schema).

**A type without a commit may still move, once every node is stopped.** The stores and the placement [must match across nodes](./configuration#what-must-match-across-nodes): in a rolling update a node of the old configuration may append the type's first commits to the old store while a node of the new one appends to the new store, and nothing says so until the next start, which is refused because both stores hold commits.

**The start cannot see a store you removed.** One taken out of `wow.stores` in the same change is not asked, nor is one of a backend from outside Wow, and a store whose rows of `wow_log_aggregate` were lost is not seen to hold commits, since the check reads that registry first. The node then reads the new, empty log, every existing aggregate loads as absent, a command sent again is carried out again, and new commits begin a second history. So stop every node, change `log.store` alone, start a node, and take the old store out only after that start.

Wow has no tool that moves a 10.x log to another store ([#8673](https://github.com/Ahoo-Wang/Wow/issues/8673) asks for one), so a type that already has a log is left with a faster or less shared server, or with its snapshots on another server. A log moved by other means leaves its commits behind, and the start stays refused until they are removed there or the old store is taken out of `wow.stores`.

## Backups

The log is the only fact: snapshots, read models and the warehouse are rebuilt from it. Back up the log tables with the checkpoints, leases, ledger, reservations and timers, as one consistent database backup.
