---
title: Metrics, Spans and Health
description: Every metric a Wow node records, with its type and tags, every span and its attributes, and the components of the node's health.
---

# Metrics, Spans and Health

Every name a Wow node reports to its monitoring. With `wow-observability` on the class path, the metrics go to the application's Micrometer registry and the spans to its `OpenTelemetry`; health is reported through Spring Boot Actuator. [Health, Metrics and Tracing](../operate/observability) explains how to wire them and what to alert on. A test holds each name on this page to the code that reports it. [Metrics and Spans](../migrate/metrics) maps the names of 9.x to these.

## Metrics

Tags are written as `name=value`; a tag without a value takes the value its name says. Each metric carries exactly the tags its row lists, and a tag whose values the framework names lists them all, in lower case. A tag is named as the span attribute it matches (`wow.*`, or a semantic convention's name where one exists: `error.type`, `messaging.destination.name`), and its values are bounded: no metric carries an identifier such as an aggregate or request id. The partition, `wow.partition`, is on the three gauges of a subscription's position alone. A group is named by its parts, as the stores keep them: `wow.group` is its name within the service (`<context>` for a context's log, `topic:<topic>` for another context's topic, `intake:<context>` for the context's command intake; the service is the resource's `service.name`), and a subscription's metrics carry `wow.incarnation`, the id of the topic its group reads, empty for a group that reads none, as a log's.

### Commands

| Metric | Type | Tags | Measures |
| --- | --- | --- | --- |
| `wow.command.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.outcome` | A command's execution, from taking it to its outcome: `committed`, `rejected`, `duplicate` (committed before), `unchanged`, `contended`, `unknown`, `ok` (none named), `error`, `cancelled` |
| `wow.command.refusals` | Counter | `wow.context`, `wow.aggregate.name`, `error.type` | Commands that ended before the kernel took them, by their problem code |
| `wow.command.rejections` | Counter | `wow.context`, `wow.aggregate.name`, `error.type` | Commands their aggregate's decision rejected, with or without events, by the rejection's code |
| `wow.command.hook.failures` | Counter | `wow.context`, `wow.aggregate.name`, `wow.kind` | `onAppendFailure` compensations (`wow.kind=compensation`) and `afterAppend` actions (`wow.kind=after-append`) registered by decide functions that failed; each action is tried once, every failure is counted here, and a non-fatal one either joins the failure it undoes or is logged with command id, command type, aggregate and reason (the framework's own reservation hooks are not counted) |
| `wow.command.forward.failures` | Counter | `wow.context`, `wow.outcome` | Forwards to the partition's owner without its settlement: `local` (ran here, never reached the owner), `busy` (the owner had its most forwards in flight; refused busy and run nowhere, so also counted in `wow.command.refusals`), `unknown` (may have reached it) |
| `wow.command.route.lookups` | Counter | `wow.context`, `wow.outcome` | Commands whose route named no owner, by what reading the lease group's routes once more found: `owner` (an owner that acquired a moment ago; sent to it), `none` (none yet; ran here without the lease), `failed` (the read failed or timed out, or one did and the routes have not been read since; ran here without the lease). Whatever the outcome, a command whose wait ended by the time the read did was withdrawn instead, with the wait-timeout answer, and not executed |
| `wow.command.route.reads` | Counter | `wow.context` | Reads of a lease group's routes made for such commands: at most one at a time and one each 100 ms, each within 200 ms |
| `wow.command.topic.mismatches` | Counter | `messaging.destination.name` | The checks that found a running node's command topic with another partition count than its context's log: one each partition refresh until the topic is recovered |
| `wow.wait.timeouts` | Counter | `wow.context`, `wow.aggregate.name`, `wow.stage` | Waits that ran out of time, by the last stage they reached: `accepted`, `committed`, `handled`, `unknown` |
| `wow.wait.signal.drops` | Counter | `wow.reason` | Wait signals for another node dropped without being sent: `queue-full`, `closed`, `expired`, `refused`, `failed` |
| `wow.executor.in_flight` | Gauge | `wow.context` | Commands in flight in the context's executor |
| `wow.executor.lanes` | Gauge | `wow.context` | Aggregates with commands in the executor |
| `wow.log.append_queue.depth` | Gauge | `wow.context` | Commits waiting in the log's append queue |
| `wow.log.tail.reads` | Counter | `wow.context`, `wow.reason` | Tails that read the store because memory could not continue them: `start`, `gap`, `overflow`, `idle` (the node's probe named the partition: another node's block or reservation it had not seen), `scheduled` (a probe every second for about 2 s after a node acquires a partition, for commits other nodes made there before their routes named it), and `backstop` (the exact heads, read every 10 s, found a tail behind that the probe did not name; its tail logs a warning when it reads entries) |
| `wow.state_cache.lookups` | Counter | `wow.context`, `wow.outcome` | State cache lookups: `hit`, `miss` (a snapshot and a tail read) |
| `wow.state_cache.evictions` | Counter | `wow.context` | States evicted from the state cache |
| `wow.state_cache.invalidations` | Counter | `wow.context` | States dropped from the state cache as behind the log: the partition's owner read a later stream of the aggregate, which another node committed without the partition's lease |
| `wow.shared_state.rebuilds` | Counter | `wow.context`, `wow.aggregate.name`, `wow.kind`, `wow.outcome` | Rebuilds of a shared state a subscription made from the snapshot and the log, its context's views no longer holding it: `gated` when the replay was longer than a page of the log (512 streams) and met the replay gate, the log store's query bound, else `ungated`; `ran`, or `refused` by the gate, which the subscription retries as backpressure |
| `wow.shared_state.rebuild.wait` | Timer | `wow.context`, `wow.aggregate.name`, `wow.outcome` | How long a `gated` rebuild waited for the replay gate's permit, by whether it then `ran` or was `refused` |
| `wow.store.fallbacks` | Counter | `wow.context`, `wow.capability`, `wow.reason` | Times a store fell back from an optional capability and did the work the way every store can. `wow.capability`: `snapshot-tail-read` (a store's one-round-trip read of a snapshot with its log's tail), `snapshot-load` (a snapshot store's load of a snapshot, the state then replayed from the log). `wow.reason`: `failed` (the capability failed; the first failure is logged as a warning), `unsupported` (the store has no such capability), `timed-out` (a snapshot load, or the one-round-trip read, gave no answer within `wow.snapshot.load-timeout` and was given up: an outage, or, at a steady rate while the store answers, a timeout too tight for its load), `skipped` (a snapshot load not made: three of the store's loads in a row failed or timed out, or its health probe failed, so the state was replayed at once until a load or the probe answers) |
| `wow.snapshot.load.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.outcome` | How long a cache-miss snapshot load took, by `wow.outcome`: `hit`, `discarded` (a snapshot this node does not go on from: of another state revision or schema, or with a `without …` mark it does not accept, as of event fields this node reads; the log was replayed), `miss`, `timed-out` (at `wow.snapshot.load-timeout`), `skipped` (by the store's failure gate), or `failed` |
| `wow.snapshot.rejections` | Counter | `wow.context`, `wow.aggregate.name`, `wow.store`, `wow.reason` | Snapshots that do not go with their aggregate's log, so the node does not go on from them, by why: `undecodable` (the content cannot be decoded), `diverged` (the log's history up to the snapshot's version is not the one it was taken of), `ahead` (the snapshot's version is past the last one in the log). A snapshot store restored to another point in time than the log leaves such snapshots |
| `wow.snapshot.incomplete` | Gauge | `wow.context`, `wow.aggregate.name`, `wow.store` | Incomplete snapshots this node's rebuild left to a node of a newer release when it last tried, because their events hold fields this node's classes do not know. Every node that tried a table reports it, so take the largest, not the sum. Removed once the table seals. The fields are no tag: the `maintenance` health names up to 128 of them (`many` past that), the node's log up to 5. See [Incomplete snapshots keep a table rebuilding](../operate/troubleshooting#incomplete-snapshots-keep-a-table-rebuilding) |
| `wow.cluster.fence.notices` | Counter | `wow.group`, `wow.kind` | Lease groups this node fenced (`wow.kind=fenced`): its reconcile finished no step for the cluster's reconcile timeout, so it left the members and gave up its leases. And those it recovered (`wow.kind=recovered`). A fence shows here before the liveness check restarts the node: alert on it. See [Deployment Model](../operate/topology#a-node-stuck-in-its-reconcile) |
| `wow.peer.bypass.notices` | Counter | `wow.context`, `wow.kind` | Peer nodes this node's clients passed over (`wow.kind=bypassed`): a node of the context took a request and did not answer it within its bound, so the requests that follow go to its other nodes. And their returns, by why: a request answered (`wow.kind=answered`), the peer list read again with the node (`wow.kind=relisted`) or without it (`wow.kind=unlisted`), or the time a list is kept passed (`wow.kind=lapsed`). A bypass long without a return is a node lost without notice that the list still names. See [A peer node that stops answering](../operate/kubernetes#a-peer-node-that-stops-answering) |
| `wow.reservation.losses` | Counter | `wow.context` | Unique keys a commit reserved and no longer holds when the built-in reservation subscription comes to confirm them; each parks its aggregate |
| `wow.node.fatal.errors` | Counter | `wow.kind`, `error.type` | Fatal errors of the JVM (an `OutOfMemoryError`, an `InternalError`) the node's own work met, by the part of the node that met them: `subscription`, `timer`, `executor`, `ownership`, `membership`, `append-queue`, `ledger`, `node`; and by the error's class. The first makes the node fatal: its liveness and readiness are down until the process ends ([Fatal errors](../operate/observability#fatal-errors)) |
| `wow.node.step.failures` | Counter | `wow.step`, `error.type` | Steps of the node's own work that failed and that it went on without, by the step and the exception's class; the node's log names what each was about. Checks at its start that refuse nothing, which the `node` health component keeps under `failedChecks` too: `server-version`, `log-catalog`, `topic-durability`, `ledger-topic`, `fixed-tenants`, `unmodelled-log-types`. Steps of its background work and of its stop: `partition-step`, `partition-halt`, `node-stop`, `shard-spread`, `tail-seal`, `lease-cleanup`, `peer-discovery`, `peer-manifest` |

### Subscriptions

| Metric | Type | Tags | Measures |
| --- | --- | --- | --- |
| `wow.subscription.lag` | Timer | `wow.group`, `wow.incarnation`, `wow.subscription` | From a commit to a subscription handling it |
| `wow.subscription.position` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | The position in its log or topic a subscription has handled up to |
| `wow.subscription.backlog` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | The entries of the partition after that position. A sink's that grows with no partition paused, throttled or stalled may be waiting for room in its share of the heap, which more heap makes larger ([What Wow derives](../operate/configuration#what-wow-derives)) |
| `wow.subscription.progress` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | That position over the partition's head, 0 to 1: a rebuild's progress |
| `wow.subscription.stalled` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.partition` | Seconds the subscription's oldest attempt in the partition has run, once that is its stalled-after ([1 minute by default](./configuration#wow-subscription)) or longer, else 0 (an intake's or another context's topic's only while it is stalled): the partition's checkpoint waits for it |
| `wow.subscription.parked.aggregates` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | The aggregates the subscription has parked now, counted up to `wow.node.max-parked` (10,000) |
| `wow.subscription.parked.notices` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.kind` | Entries parked (`wow.kind=parked`), and entries whose automatic retries are spent (`wow.kind=exhausted`) |
| `wow.subscription.paused.partitions` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | The subscription's partitions on this node paused on a systemic failure, 0 while all run |
| `wow.subscription.paused.notices` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.kind` | Pauses (`wow.kind=paused`) and resumes (`wow.kind=resumed`) |
| `wow.subscription.failing.partitions` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | The subscription's partitions on this node that it cannot read, 0 while it reads them all (including partitions restarting after a crash-life refusal) |
| `wow.subscription.throttled.partitions` | Gauge | `wow.group`, `wow.incarnation`, `wow.subscription` | The subscription's partitions on this node whose live handlings are throttled on backpressure, 0 while live handlings run at full speed (parked retries throttle apart and log separately) |
| `wow.subscription.throttled.notices` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.kind` | Live-handling throttling (`wow.kind=throttled`) and back to full speed (`wow.kind=unthrottled`) |
| `wow.subscription.backpressure.refusals` | Counter | `wow.group`, `wow.incarnation`, `wow.subscription`, `error.type` | Handling attempts refused on backpressure, by problem code |
| `wow.subscription.undecodable.messages` | Counter | `messaging.destination.name`, `wow.outcome` | Messages of a topic this version cannot decode, parked (`wow.outcome=parked`) or skipped (`wow.outcome=skipped`) |
| `wow.timer.delay` | Timer | `wow.context` | How late a timer fires after its due time |
| `wow.timer.overdue` | Gauge | `wow.context` | How long, in seconds, the oldest due timer this node could read has waited to be sent (including retries in backoff), 0 while none is overdue and reads succeed; no series while the node runs the timers of no partition or reads fail with nothing known due (failing reads surface in `loops` as `reads of <context>`) |
| `wow.subscription.offset.gaps` | Counter | `messaging.destination.name` | Reads of a topic that were to start from an offset its partition no longer holds: messages lost to its retention |
| `wow.subscription.trimmed.starts` | Counter | `messaging.destination.name` | Partitions of a topic first read from its beginning, or from an instant, whose first records were already deleted, so read from the first one retained: no offset gap, but what was deleted, a command say, is never handled |

### Access attributes

| Metric | Type | Tags | Measures |
| --- | --- | --- | --- |
| `wow.access.stamped` | Counter | `wow.context`, `wow.aggregate.name`, `wow.reason` | Streams stamped with their aggregate's current access attributes: `change` (a commit changed them, so the streams before it take them), `walk` (the type's access walk), `catch-up` (`wow.access` read a stream without them after the walk's heads, or a retry handled what a parking of `wow.access` or a stamping Sink held back) |
| `wow.access.stamp.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.reason` | How long stamping one aggregate's history took: `change`, `walk`, `catch-up` |
| `wow.access.walked` | Counter | `wow.context`, `wow.aggregate.name` | Aggregates the type's access walk stamped on this node |
| `wow.maintenance.skipped` | Counter | `wow.context`, `wow.aggregate.name`, `wow.kind` | Aggregates of the type the background work on its histories could not read and parked for an operator, once per parking, by the work: `access-walk` or `snapshot-rewrite` ([Rebuild and Replay](../operate/replay#access-attributes)). A retry or a skip does not lower it; the parked gauge counts those still parked |
| `wow.access.walk.pending` | Gauge | `wow.context`, `wow.aggregate.name` | 1 until the type's access walk of this node's access schema completes, as its log records it, else 0, and 1 while the log records another schema's walk, which it keeps while a node of that schema is left: until then the streams the walk has not reached keep the attributes they were stamped with, if any: an events query under an access policy leaves out those stamped with none, and a rule that reads an attribute declared since grants none of the others |
| `wow.access.walk.walked` | Gauge | `wow.context`, `wow.aggregate.name` | Aggregates the type's access walk of this node's access schema has stamped, as its log records it, 0 while it records another schema's: every node of one schema reports the same, and it survives restarts |

### Queries

| Metric | Type | Tags | Measures |
| --- | --- | --- | --- |
| `wow.query.duration` | Timer | `wow.context`, `wow.aggregate.name`, `wow.query.type`, `wow.outcome` | A query of an aggregate type's snapshots or events, from its admission to its end. `wow.query.type`: `single`, `list`, `paged`, `cursor`, `count`, `aggregation`, `state`, `trace`. `wow.outcome`: `ok`, `cached` (its count or total came from the cache), `error`, `cancelled` |
| `wow.query.dataset.duration` | Timer | `wow.context`, `wow.dataset`, `wow.query.type`, `wow.outcome` | A query of a dataset, from its admission to its end; its types and outcomes as `wow.query.duration`'s: `single`, `list`, `paged`, `cursor`, `count`, `aggregation`, `state`, `trace`; `ok`, `cached`, `error`, `cancelled` |
| `wow.query.limit.current` | Gauge | `wow.store` | A store's current bound on concurrent queries |
| `wow.query.pressure` | Gauge | `wow.store` | 1 while an adaptive bound is under pressure |
| `wow.query.limit.decreases` | Counter | `wow.store` | The times an adaptive bound went down |
| `wow.query.limit.evaluation_failures` | Counter | `wow.store` | Periodic evaluations of an adaptive bound that failed: the bound stays as it is until one succeeds, and the `queries` health component is `DEGRADED` meanwhile |
| `wow.query.dataset.commit_failures` | Counter | | Commits of a dataset's change (joined, replaced or removed at runtime) that a listener, such as the dataset gateways, failed: the health component of the queries is degraded and names the dataset until a later change of it commits |

The node's gauges, the executor's, the append queue's and the subscriptions', are sampled every `wow.node.sample-interval` (10 s), and one whose subject is gone, a subscription that moved to another node say, is removed. One that a sample cannot read, a ledger's count or a log's heads failing or slower than the read timeout, keeps its last value until a sample reads it again, and the node logs a warning as the read starts failing and a line as it reads again. The query bounds' gauges, `wow.query.limit.current` and `wow.query.pressure`, are read live.

### Analytics catalog server

The analytics catalog server reports three gauges of its own (the first two in seconds) while it serves datasets.

| Metric | Type | Tags | Measures |
| --- | --- | --- | --- |
| `wow.analytics.catalog.datasets.sync.age` | Gauge | | Since the node last read the datasets' publications; NaN before its first read |
| `wow.analytics.catalog.datasets.publication.lag` | Gauge | | How long the newest publication the node applied took to be served |
| `wow.analytics.catalog.datasets.refused` | Gauge | | Published datasets this node refused to serve |

While warehouse watching is enabled (`wow.analytics.catalog.watch.enabled`), its `catalogWatch` health component reports `watching` (`true` on the node holding the `#analytics-catalog-watch` lease, with `lastSuccess` once a look succeeds; `false` on standby nodes with `lastSuccess` omitted while standing by; before the first look or while the lease store cannot be read, every node reports `watching=true`, in the latter case `DEGRADED` with every configured database in `failingDatabases`) and reports `DEGRADED` (never `DOWN`) whenever any database or table fails to sync, ClickHouse insert grants cannot be read, a configured database's `wow_catalog` is grant-hidden (`hiddenCatalogDatabases`) or fails its existence probe (`failingCatalogDatabases`), or untrusted accounts may insert into `wow_catalog`, and `UP` otherwise. Independently of `watch.enabled`, the ClickHouse insert-grants watcher (`CatalogInserterWatcher`) runs on the single node holding the `#analytics-catalog-inserters` lease, and its `catalogInserters` health component is there wherever `wow.clickhouse.endpoint` is set: `DEGRADED` (never `DOWN`) while the insert grants cannot be read (`grantsReadable`, `grantsError`), untrusted accounts may insert into a `wow_catalog` (`untrustedInserterDatabases`), or a configured database's `wow_catalog` is grant-hidden or fails its existence probe (`hiddenCatalogDatabases`, `failingCatalogDatabases`), and `UP` otherwise. While datasets are served, the `datasetPublications` health component is `DEGRADED` too while a listener has not followed a dataset's last change: `failedCommits` names each such dataset with the failure's class, `commitFailures` counts the failures.

## Spans

The tracer is named `me.ahoo.wow`, at Wow's version. A stage that starts from what arrived, a request's trace or a message's propagation fields, is the child of the span they name; any other is the child of the current span. The admission's parent is the current span when there is one, the request's server span. Every span ends with its `wow.outcome`. A failure is recorded on it by its full class name alone, as `error.type` and as the span's status description: never its message or its stack trace, and no exception event, since a message may hold a value the failure was about and a span leaves the node for the tracing backend. The message and the stack trace go where the failure is logged, in the node's log. A caller the failure is answered to gets a problem: its code, its detail and its violations, never a stack trace. A subscription is one by its group and its name, `wow.group` and `wow.subscription`: each context has its own `wow.snapshot`. A `process <topic>` span carries `wow.incarnation` when the topic tells its id.

| Span | Kind | Attributes |
| --- | --- | --- |
| `admit <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.command.name` |
| `execute <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.aggregate.id`, `wow.tenant.id`, `wow.command.name`, `wow.command.id`, `wow.request.id` |
| `decide <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.aggregate.id`, `wow.tenant.id` |
| `append <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name`, `wow.aggregate.id`, `wow.aggregate.version` |
| `handle <subscription>` | INTERNAL | `wow.group`, `wow.subscription`, `wow.context`, `wow.aggregate.id`, `wow.aggregate.version` |
| `process <topic>` | CONSUMER | `wow.group`, `wow.incarnation`, `wow.subscription`, `wow.context`, `wow.aggregate.id`, `wow.aggregate.version`, `messaging.system`, `messaging.destination.name`, `messaging.operation.name`, `messaging.operation.type` |
| `send <topic>` | PRODUCER | `messaging.system`, `messaging.destination.name`, `messaging.operation.name`, `messaging.operation.type`, `messaging.batch.message_count` |
| `fire <command type>` | INTERNAL | `wow.context`, `wow.timer.id`, `wow.aggregate.id` |
| `query <context>.<aggregate>` | INTERNAL | `wow.context`, `wow.aggregate.name` (a dataset's query: `wow.dataset`), `wow.query.type` |

`wow.command.name` is the command's full name, `<context>.<aggregate>.<Name>`, on both the admission and the execution span, so one value finds both.

A subscription's `handle` or `process` span, one per entry, ends with `wow.outcome` `ok` when the entry was handled, `error` when its handling failed (a retry is its own attempt in the same span; the aggregate is parked once the retries are spent), `cancelled` when the subscription stopped meanwhile, and `skipped` when it passed over the entry without handling it: its aggregate is parked, or a topic delivered a copy of an entry it handled. An entry passed over before its lane took it (an aggregate already parked when the entry arrived, an aggregate type the subscription does not take) has no span.

## Health

With Actuator's health support on the class path, the host contributes three health indicators: `wow`, the node's components; `wowReadiness`; and `wowLiveness`. It adds the last two to Actuator's probe groups, unless the application sets the groups itself:

| Endpoint | Reports |
| --- | --- |
| `/actuator/health/readiness` | `readinessState` and `wowReadiness` |
| `/actuator/health/liveness` | `livenessState` and `wowLiveness` |
| `/actuator/health/wow` | Every component, each `UP`, `DEGRADED` or `DOWN` |

| Component | Settings |
| --- | --- |
| `node` | Lists aggregate types recorded in the log stores and unknown to the service's model under `unmodelledLogTypes`, and the checks at the node's start that failed without refusing it under `failedChecks` (`<step>/<target>` to the exception's class name, never its message), neither changing its status |
| `stores` | `wow.health.stores.*`: `down-after`, `window` |
| `secondaryStores` | `wow.health.stores.*`: `down-after`, `window` (never part of readiness) |
| `ownership` | `wow.health.ownership.*`: `handover-grace` |
| `topics` | `wow.health.topics.*`: `required`; a command topic without exactly its log's partitions: `DEGRADED` (never `DOWN`), with `partitions`, `expectedPartitions` and `since` |
| `subscriptions` | `wow.health.subscriptions.*`: `lag-degraded-at`, `parked-degraded-at`; a stalled partition: the subscription's stalled-after ([configuration](./configuration#wow-subscription)); `catchUpWaitingPartitions`, on the component and on each subscription while there are any: the partitions waiting for their turn to catch up (the subscriptions' `max-catch-ups`), which alone degrades nothing |
| `schedules` | `DEGRADED` (never `DOWN`, never part of readiness) while this node keeps retrying ticks of an undeclared `SYSTEM` or `TENANT` job (`unknownJobs`: `<context>.<job>`) |
| `maintenance` | `DEGRADED` (never `DOWN`, never part of readiness) once this node has kept leaving a snapshot table alone for 15 minutes because its incomplete snapshots can only be rewritten by a node of a newer release (`<store>/<context>.<aggregate>` with `store`, `type`, `incomplete`, `fields`, `stuckMillis`, `waitMillis`) |
| `loops` | `wow.health.stores.*`: `down-after`, `window`; `DEGRADED` (never `DOWN`, never part of readiness) while the rounds of a background loop keep failing (`<component>/<name>/<loop>` with `failingMillis`, `failures`, `lastError`) |
| `sinks` | Present when the node runs sinks; `DEGRADED` (never `DOWN`) while a sink is not prepared, has tables whose `wow_catalog` rows could not be written, or has a superseded `_state_flat` view lacking columns expected by this version (not part of readiness) |
| `executor` | `wow.health.executor.*`: `saturation` |
| `liveness` | `wow.health.liveness.*`: `stall-timeout` |
| `queries` | Each store's query bound and its pressure; `DEGRADED` (never `DOWN`, never part of readiness) while the last evaluation of an adaptive bound failed (`lastEvaluationFailure`, counted in `evaluationFailures`) or a listener has not followed a dataset's last change (`failedDatasetCommits`, by dataset, counted in `datasetCommitFailures`), each named by the failure's class. Also lists `observerFailures` and `lastObserverFailure` (class name only) when a `QueryObserver` threw, without changing its status |
| `queryIndexes` | Part of `wowReadiness` (`/actuator/health/readiness`) when the host manages query indexes under `auto` ([configuration](./configuration#wow-query)); `DOWN` while any planned query index is missing, invalid, building in the background, or refused, and counts `unplanned` indexes without failing readiness |
| `wowDatasetCatalog` | Separate Actuator component beside `wow` (not inside `/actuator/health/wow`) when `wow-analytics-catalog-client` is enabled ([configuration](./module-configuration#wow-query-dataset-catalog)); `OUT_OF_SERVICE` while initial sync is pending, `DEGRADED` when polls fail while already synced or serving a last-known-good snapshot, `DOWN` if polls fail before initial sync with no snapshot (never part of readiness) |

`DEGRADED` never changes a group's status. [Health](../operate/observability#health) says when each component is down or degraded, and which fail readiness or liveness. A node on standby reports its lease groups and topics as `standby`, not down.
