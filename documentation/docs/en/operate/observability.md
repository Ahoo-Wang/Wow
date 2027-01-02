---
title: Health, Metrics and Tracing
description: The node's health in Actuator's readiness and liveness groups, the metrics and spans wow-observability records, and what to alert on.
outline: deep
---

# Health, Metrics and Tracing

::: tip Zero-glue observability built for event-sourced production
- **Storage-outage-safe liveness:** `/actuator/health/liveness` fails only when a node is genuinely wedged or hits a fatal JVM error—never on a database outage—so a brief store blip never triggers a cluster-wide restart storm.
- **End-to-end causal traces across services:** Add `wow-observability` to get OpenTelemetry spans (`admit → execute → decide → append → handle / process`) and bounded-cardinality Micrometer metrics with zero sensitive payloads leaked onto spans.
- **Actionable Day-2 alerts:** Watch `wow.subscription.parked.aggregates`, `paused.partitions`, `stalled`, and `wow.command.refusals` (see [What to alert on](#what-to-alert-on)).
:::

A node tells the platform whether to send it traffic and whether to restart it, through Spring Boot Actuator's health groups. With `wow-observability`, it also records a span for each stage of its work, in the trace of the request, entry or message that started it, and metrics of commits, subscriptions, timers and queries. This page describes both and lists what to alert on.

## Health

With Spring Boot Actuator's health support on the class path, the host contributes the node's health:

| Endpoint | Reports |
| --- | --- |
| `/actuator/health/readiness` | Whether the node should receive traffic: Actuator's own readiness and the node's |
| `/actuator/health/liveness` | Whether the node is alive: Actuator's own liveness and the node's |
| `/actuator/health/wow` | Every component of the node, each `UP`, `DEGRADED` or `DOWN` |

The components:

| Component | `DOWN` (not ready) when | `DEGRADED` when |
| --- | --- | --- |
| `node` | The node is not running: starting, draining or stopped; or it met a [fatal error](#fatal-errors), from then on. Lists any aggregate types recorded in its log stores that the service's model does not know under `unmodelledLogTypes`, and any non-refusing startup checks that failed under `failedChecks` (`<step>/<target>` to exception class name), without changing its status | |
| `stores` | A log, or a store the writes need (one holding a log, a type's own snapshot store), has kept failing for `wow.health.stores.down-after` (15 s) with no success since | One of them failed within `wow.health.stores.window` (1 min) |
| `secondaryStores` | Never: each store instance off the write path (an additional snapshot store, a query or search store) is `DOWN` by the same rule as `stores`, but its outage degrades the reads it serves, not the node, so readiness leaves it out | It failed within `wow.health.stores.window` (1 min) |
| `ownership` | Its lease store is down, or the node owns none of its share of a lease group's partitions past `wow.health.ownership.handover-grace` (1 min) | It owns another set than its share for that long, the lease store failed lately, or the node stepped out of the group for good (`steppedOut`: after a fatal error, or once its lease renewals ended) and forwards the group's commands. While running and not stepped out, details list any unowned partitions of its share under `missing` (sorted partition numbers) |
| `topics` | A topic of another context it reads is still joining (unless `wow.health.topics.required: false`) | It is still joining, with `wow.health.topics.required: false`; or a command topic the node reads no longer has its log's partitions, listed with `context`, `partitions` (0: it does not exist), `expectedPartitions`, `since`, and `recreated: true` when it was deleted and created again ([Recover a grown command topic](./kafka#recover-a-grown-command-topic)) |
| `subscriptions` | Never | A subscription is `lag-degraded-at` (10,000) entries behind, has `parked-degraded-at` (100) parked entries or more than at the last sample, has paused a partition, has stalled in one (an attempt that has run `wow.subscription.stalled-after`, 1 minute, or longer, listed under `stalled` with its partition and `stalledMillis`), has waited in a log partition behind its head with nothing in flight for a minute (listed under `waiting` with its partition and `waitingMillis`; see [A tail that waits at a sequence no block holds](./mongodb#a-tail-that-waits-at-a-sequence-no-block-holds) on MongoDB and [Manage the schema](./postgresql#manage-the-schema) on PostgreSQL), or cannot read: a partition whose reads fail is listed under `failing` with `failingMillis` and the failure's class until a read succeeds (one that waits without an entry counts as that after 2 minutes), and with a `remedy` when it waits for you, and `unread` says that the head of its log or topic could not be read, so its lag is not known (`unreadPartitions` lists the partitions when only some of a topic's could not be read, and the lag is that of the others), or that its parked entries could not be counted, so `parked` is left out |
| `schedules` | Never | A non-sharded `@OnSchedule` job (`SYSTEM` or `TENANT`) whose ticks this node keeps retrying because it does not declare the job (listed under `unknownJobs` as `<context>.<job>`); clears once a node with the job takes over the partition or every enabled instance is disabled |
| `maintenance` | Never | A snapshot table keeps rebuilding because its incomplete snapshots hold event fields this node's classes do not know, and no node of a newer release has rewritten them: this node has kept leaving the table alone for at least 15 minutes without it settling. Each table is listed as `<store>/<context>.<aggregate>`, with `incomplete` (how many snapshots), `fields` (each as `<Event>:<class>.<field>`, or `many` past 128), `stuckMillis` and `waitMillis`; clears once the table seals ([Incomplete snapshots keep a table rebuilding](./troubleshooting#incomplete-snapshots-keep-a-table-rebuilding)) |
| `loops` | Never | The rounds of one of the node's background loops have kept failing for `wow.health.stores.down-after` (15 s) with none that worked in between: the timers, subscription checkpoint saves (`checkpoints`) and parked-entry scans (`parked scan`), the upkeep of its leases and memberships, the snapshot maintenance, refreshes and startup audit, the access walks, the publishing of the failure ledger, the start of its scheduled jobs, the command topic partition checks (`partition check of <topic>`: a failing check means the broker could not be read and the topic's last known state stands meanwhile), the topic subscription partition refreshes (`ownership/<group>/partition refresh of <topic>`: a failing refresh means the broker could not be read for partition count or incarnation changes while held partitions keep running), or the node's sampler. A store that answers its probe does not show this: it may refuse one write, or lack one table. Each is listed as `<component>/<name>/<loop>`, `timer/timers/writes of sales` for one, with `failingMillis`, `failures` and `lastError` (the failure's class), until a round works, the loop stops, or its partitions are handed off. A loop that tries something only when there is work for it is listed no longer than `wow.health.stores.window` (1 min) after its last failure. The node's log says more: one WARN with the trace as a loop starts failing, and one INFO line once it works again |
| `sinks` | Never | Present when the node runs sinks: a sink failed startup preparation, has tables whose `wow_catalog` rows could not be written (naming the sink, the tables, and either the missing columns or the failure's exception class; a database without `wow_catalog` stays `UP`), or has a superseded `_state_flat` view lacking columns expected by this version (naming the view and the missing columns; not part of readiness) |
| `queries` | Never | Present when the node queries stores or serves datasets: a store's last adaptive query limit evaluation failed (`evaluationFailures` and `lastEvaluationFailure`, class name only) or a `QueryDatasets` listener failed during commit (`datasetCommitFailures` and `failedDatasetCommits`, dataset name to failure class name); returns to `UP` once a subsequent evaluation or commit succeeds. When a `QueryObserver` throws, `observerFailures` and `lastObserverFailure` (class name only) are also listed in details without changing status |
| `executor` | | The executor runs at `saturation` (90 %) of its in-flight bound, or a context has failed `accepted` commands waiting to write the failure ledger (`accepted.waitingForLedger > 0`) or dropped past the pending limit (`accepted.overflow > 0`) |
| `wowDatasetCatalog` | Never fails readiness (`OUT_OF_SERVICE` while initial catalog sync is pending; `DOWN` beside `wow` if polls fail before initial sync with no LKG snapshot) | Separate Actuator component beside `wow` (not inside `/actuator/health/wow`) when `wow.query.dataset.catalog.enabled: true`: polls fail while already synced or serving a last-known-good (LKG) snapshot, or the catalog refuses the full feed due while its snapshots are rebuilding or behind, incremental polls continuing (both `degraded=catalog-unreachable`); the last catalog feed carries a publication that names no dataset (`degraded=catalog-feed-incomplete`; every poll is a full one until all publications are named); the last LKG write failed (`degraded=lkg-persist-failed`); or a dataset listener failed to commit a change (`failedCommits`) |
| `queryIndexes` | Part of readiness (`/actuator/health/readiness`) when the host manages query indexes under `ddl: auto`: any planned query index is still missing, invalid, building in the background, or refused ([Query indexes](./ops-console#query-indexes)) | (Counts `unplanned` indexes without failing readiness) |
| `liveness` | The node is stuck for `wow.health.liveness.stall-timeout` (3 min): its dispatcher does not tick, the threads of its backends' driver calls run nothing, a reconcile of its partitions finishes no step, or commands in flight do not finish while every log answers. A node that is starting fails it only when a reconcile of its partitions has finished no step for that long, a call that never returns (a store call that fails is a step, and fails the start instead), with `stalled: reconcile`, the `group` and `stalledMillis`. Or the node met a [fatal error](#fatal-errors), or one of its loops ended ([below](#a-loop-that-ends)): then until the process ends. This alone fails liveness | |

A degraded component does not change a group's status: it is there to be seen and alerted on (`sinks` included, which never fails readiness). Liveness never fails for a storage outage or while the node drains, so an outage does not restart every node at once. The node samples what a probe must not wait for (the logs' heads, the subscriptions' lag, the parked entries) every `wow.node.sample-interval` (10 s), so a probe answers at once. One sample serves the health and the gauges alike, each subscription by its group and name: every context's `snapshot` subscription is its own, with its own parked count, up to `wow.node.max-parked`.

What a response shows beyond the status follows Actuator's own settings (`management.endpoint.health.show-details`, `never` by default). The details hold counts, states, times, names and exception class names, never messages or addresses. [Kubernetes](./kubernetes#probes) shows the probes.

### Fatal errors

A fatal error of the JVM (an `OutOfMemoryError`, an `InternalError`, an `UnknownError`) that the node's own work meets is not a failure of that work: in a subscription's handler, a timer's send, a command's execution, or one of the node's loops (the reconcile and renewals of its leases, its membership, a context's append queue, the ledger's publisher). After one, the JVM's state is not to be trusted, since the heap is the whole process's, and a retry could meet the same error again, so it is neither retried nor parked in the failure ledger. The node is fatal from then on:

- `liveness` and `node` are `DOWN` until the process ends, whatever the node's state: nothing in the process brings them back. Their details hold the first fatal error under `fatal`: the part of the node that met it (`component`: `subscription`, `timer`, `executor`, `ownership`, `membership`, `append-queue`, `ledger`, `node`), what it ran (`name`: the subscription with its group, the context, the lease group), the `partition`, the error's class (`error`) and how long ago (`fatalMillis`); `liveness` adds how many it met (`fatalErrors`).
- The first is logged once at ERROR, with its trace, and each is counted in `wow.node.fatal.errors`.
- The node steps out of every lease group, as the first step of a graceful stop: it leaves the members and hands off its partitions, so the other nodes take them over from the checkpoints (an entry the stopped lane held is handled again there, at least once as always). Its other lanes go on until the hand-off drains them. A hand-off needs memory too: one that takes longer than `wow.cluster.reconcile-timeout` (1 min), or fails, leaves the node renewing no lease, so the others take the partitions once the leases expire (`wow.cluster.lease-ttl`). The gateway stays open and forwards each command it is still given to its partition's new owner. So the work moves even where nothing acts on the liveness, and the host's stop ends the rest when the process goes.

A `StackOverflowError` is not fatal. It unwinds the one thread it happened on, leaving the JVM unharmed, and it happens again on the same input: a handler that overflows its stack fails as one that throws `NotImplementedError` does, retried and then parked. Were it fatal, one such entry would make every node that took its partition over step out in turn.

Run the JVM with `-XX:+ExitOnOutOfMemoryError`, so an `OutOfMemoryError` anywhere in the process, a request's included, ends it at once and its orchestrator starts it again. The chart's default `javaOpts` and the images Wow builds set it ([Kubernetes](./kubernetes#memory)); the node's own rule is the net for a JVM run without it.

### A loop that ends {#a-loop-that-ends}

Any other error that escapes a round of one of the node's loops, one no round catches, ends that loop, and nothing restarts it. Examples are a `LinkageError` of a driver built against another version, or an `AssertionError`.

- The liveness is `DOWN` until the process ends, and `ended` names the loop: `component`, `name`, `loop`, the error's class (`error`) and how long ago (`endedMillis`). `endedLoops` counts how many loops ended.
- The node is not fatal and holds its partitions. The orchestrator restarts it, with the error in plain sight: an error of the build is the same on every node, and stepping out would stop every write at once.
- A lease group's renewals (`loop: lease renewals`) are the exception: a node that can renew none of the group's leases cannot hold its partitions. It steps out of that group as after a fatal error. It hands its partitions off within `wow.cluster.reconcile-timeout`, acquires none again, and forwards their commands to the other nodes, which take them over. Its `ownership` health shows the group `DEGRADED`, with `steppedOut`.
- So are the two loops of the node's membership on a lease store, which every group on that store shares: its heartbeat (`loop: heartbeat`) and its read of the members (`loop: read the members`). Without heartbeats the other nodes no longer count the node, and without reads it no longer sees who serves a group, so the share it would go on renewing is one no other node can reach or take. The node steps out of every group it serves on that store, as above. Its record then expires on its own, and the node joins no group there again.

## Metrics and traces

Put `wow-observability` on the class path. The spans go through the application's `OpenTelemetry` bean, such as Spring Boot's with an SDK and its exporters, else the global one, such as the Java agent's. The metrics go to the application's Micrometer `MeterRegistry`, such as Actuator's with a Prometheus or OTLP registry, else Micrometer's global registry. `wow.observability.enabled: false` turns both off.

**Spans.** Each stage of a command and of a subscription is a span, in the trace its request, log entry or Kafka message carries:

| Stage | Span |
| --- | --- |
| Admission | `admit <context>.<aggregate>`, an internal span, the child of the request's server span |
| Execution, decision, append | `execute <context>.<aggregate>`, `decide <context>.<aggregate>`, `append <context>.<aggregate>` |
| A subscription handling an entry of the log | `handle <subscription>`; none for an entry its filter passes over |
| A subscription handling a message of a topic | `process <topic>`, a consumer span |
| A timer firing | `fire <command type>` |
| A query | `query <context>.<aggregate>` (for a dataset query: `query <context>.<dataset>`) |
| A Kafka send | `send <topic>`, a producer span per send |

The spans carry the context, aggregate, tenant, command and subscription as attributes (`wow.context`, `wow.aggregate.name`, `wow.tenant.id`, `wow.command.name`, `wow.subscription`, …), so a trace follows a command through its sagas across services. A failure is on its span by its class alone; its message and stack trace stay in the node's log ([Observability](../reference/observability#spans)).

**Metrics.** The main ones, tagged with the spans' attributes (`wow.context`, `wow.aggregate.name`, `wow.subscription`, …):

| Metric | Type | Measures |
| --- | --- | --- |
| `wow.command.duration` | Timer | A command's execution, from taking it to its outcome, by outcome |
| `wow.command.refusals` | Counter | Commands that ended before the kernel took them: refusals, busy lanes or nodes, unavailable stores |
| `wow.command.rejections` | Counter | Commands their aggregate rejected, with or without events, by the rejection's code: business outcomes, not failures |
| `wow.command.hook.failures` | Counter | `onAppendFailure` compensations and `afterAppend` actions registered by decide functions that failed, by kind (`compensation`, `after-append`) |
| `wow.command.topic.mismatches` | Counter | A running node's checks that found its command topic without exactly its log's partitions, by topic ([Kafka](./kafka#recover-a-grown-command-topic)) |
| `wow.subscription.lag` | Timer | From a commit to a subscription handling it; none for a commit its filter passes over, such as one without the event a handler names |
| `wow.subscription.backlog` | Gauge | The entries of a partition, of a log or a topic, after a subscription's position; above 0 while it still looks for the instant it starts at |
| `wow.subscription.progress` | Gauge | A subscription's position over the partition's head, 0 to 1: a rebuild's progress; 0 while it still looks for the instant it starts at |
| `wow.subscription.parked.aggregates` | Gauge | The aggregates a subscription has parked |
| `wow.subscription.paused.partitions` | Gauge | The partitions a subscription has paused on a systemic failure |
| `wow.subscription.failing.partitions` | Gauge | The partitions a subscription cannot read on this node, 0 while it reads them all |
| `wow.subscription.stalled` | Gauge | How long, in seconds, a subscription's oldest attempt in a partition has run, once that is its stalled-after or longer |
| `wow.subscription.throttled.partitions` | Gauge | The partitions a subscription throttles on backpressure |
| `wow.subscription.undecodable.messages` | Counter | Messages of a topic this version cannot decode |
| `wow.snapshot.rejections` | Counter | Stored snapshots rejected as undecodable, diverged from the log, or ahead of it, by context, aggregate, store and reason |
| `wow.snapshot.incomplete` | Gauge | The incomplete snapshots this node's rebuild left to a node of a newer release, by context, aggregate and store; removed once the table seals |
| `wow.node.step.failures` | Counter | Non-fatal startup check, upkeep, or stop steps that failed, by step and exception class |
| `wow.reservation.losses` | Counter | Unique keys a commit reserved and no longer holds; each parks its aggregate under `wow.reservation` |
| `wow.timer.delay` | Timer | How late a timer fires after its due time |
| `wow.timer.overdue` | Gauge | How long, in seconds, the oldest due timer this node could read has waited to be sent (including retries in backoff), 0 while none is overdue and reads succeed |
| `wow.query.duration` | Timer | A snapshot or event query, from its admission to its end (dataset queries: `wow.query.dataset.duration`) |
| `wow.query.limit.current` | Gauge | A store's current bound on concurrent queries |
| `wow.subscription.offset.gaps` | Counter | Offset gaps on another context's topic ([Kafka](./kafka#reading-other-contexts-streams)) |
| `wow.subscription.trimmed.starts` | Counter | Partitions of a topic whose first read started past records already deleted, no offset gap ([Kafka](./kafka#reading-other-contexts-streams)) |

The sampled gauges, the parked entries and the subscriptions' positions, come from the same sample as the health, every `wow.node.sample-interval` (10 s).

**The collector.** The OpenTelemetry Collector the agents send to holds what it receives in memory until it exports it, and a rolling upgrade is its peak: every new node's series beside the old nodes' until those expire, and every node's traces. Give it a `memory_limiter` first in every pipeline, so it refuses data above its limit, which the agents send again, rather than being killed. Size it for that peak. A collector at 512 MiB without one was OOM-killed under the rolling upgrade of eight services with two instrumented nodes each, and the metrics, and the alerts that read them, were lost for about 16 minutes. With the processor below and a 1.5 GiB limit (512 MiB requested), the same collector held through a rolling upgrade of the same eight services at a peak of 994 MiB, refusing no data and leaving no gap in the metrics, and through node and store faults, scaling, a drain and a reinstall at a peak of about 1 GiB:

```yaml
processors:
  memory_limiter:
    check_interval: 1s
    limit_percentage: 80
    spike_limit_percentage: 20
service:
  pipelines:
    metrics:
      processors: [memory_limiter, batch]
```

**Rejection log.** A command its aggregate rejects, and one admission refuses, are logged in one shape under the logger `wow.command.rejection`: a rejection at INFO, since it is a business outcome, and a refusal at DEBUG, since refusing is admission's ordinary work. The message records the command, aggregate identity, code, and request ID without the domain rejection message text, and the fields are SLF4J key-values named as the spans' attributes: `wow.context`, `wow.aggregate.name`, `wow.command.name`, `error.type` (the code), `wow.request.id`, and `wow.with_events` on a rejection. A JSON encoder, such as Logback's or the Elastic Common Schema's, writes them as fields to search by. Set the logger's level to silence rejections, or to `DEBUG` to see refusals too.

A rejection a saga's `@OnRejected` handler accepts, deriving nothing, is logged once more, in the saga's service, under a logger of its own, `wow.saga.rejection`, at INFO: `OrderProcessSaga.onReleaseRejected in eshop-ordering accepted the rejection of eshop-inventory.stock.ReleaseReservation <commandId> on <ref>: wow.aggregate.not-found.` Its fields are `wow.subscription` (the handler), `wow.context` and `wow.aggregate.name` (the command's target), `wow.command.name`, `wow.command.id` and `error.type`. The target's `wow.command.rejection` line names neither the handler nor, for a command to another context, the saga's service, whose log it is not in. Set this logger's level to silence accepted rejections ([Handle a rejection](../guide/sagas#handle-a-rejection)).

## What to alert on

| Signal | Means | Look at |
| --- | --- | --- |
| Readiness down on a node for minutes | A store down, or a node that lost its partitions | `/actuator/health/wow` |
| `wow.subscription.parked.aggregates` above 0 | An aggregate waits for a fix and an operator | [The Ops Service and Console](./ops-console) |
| `wow.subscription.paused.partitions` above 0 for long | A store or service the subscription depends on fails it systemically: down, refusing, or timing out under the load, such as a sink's store slower than the traffic. A paused partition handles one probe at a time until a handling succeeds, or, once 1 minute passes with no failure classified systemic, charges and parks the aggregates that fail (`wow.subscription.systemic.max-inferred-pause`): a store's timeout is recoverable, so a store that only times out pauses on the count and is parked past that minute, while a handler's attempt past its `timeout` pauses nothing: its aggregate is parked on its own budget. A store that is only slower, its writes still succeeding, throttles instead (`wow.subscription.throttled.partitions`) | The subscription's logs, which name why it paused; the store's health; its errors and latency against the traffic; `wow.subscription.backlog`, for how far it fell behind |
| `wow.subscription.failing.partitions` above 0 for 5 minutes | A subscription cannot read some of its partitions, and stands still there | `failing` under the `subscriptions` health, with the failure's class; the log store or the broker |
| `wow.subscription.stalled` above 0 | A handler's attempt has run past `wow.subscription.stalled-after` (1 minute; a subscription's own `wow.subscriptions.[<context>.<name>].stalled-after`, a job's `wow.schedules.<job>.stalled-after`): a call that does not answer, or work that legitimately takes longer. The partition's checkpoint waits for it, and once `wow.subscription.max-in-flight` entries wait behind it, the partition stops taking more. Its timeout (5 minutes by default) ends it, and its aggregate parks once its retries are spent; a handler that swallows its interrupt, or one with no timeout, does not end | The node's log: one WARN line as it stalls names the subscription, the partition and the aggregate, one line as it clears; the handler's downstream; raise both the timeout and the stalled-after for a handler that legitimately runs longer |
| `wow.subscription.backlog` growing | A subscription falls behind. A sink's, with no partition paused, throttled or stalled, may be waiting for room in its share of the heap ([What Wow derives](./configuration#what-wow-derives)) | Its lag, its handler's latency, the node's executor; for a sink, how fast its destination takes writes, and the heap, which makes its share larger |
| `wow.snapshot.incomplete` above 0 for longer than a rolling upgrade takes | Stored snapshots lack event fields that no running node's classes know, after a rollback or an import: their table stays rebuilding, and its snapshot queries answer `Wow-Freshness: rebuilding` | `maintenance` of `/actuator/health/wow`, which names the fields (up to 128, or `many`), and the node's log, which names up to 5 of them; [what to do about them](./troubleshooting#incomplete-snapshots-keep-a-table-rebuilding) |
| `wow.timer.delay` growing | Timers fire late | The node's load, the timers' store |
| `wow.timer.overdue` growing | Timers that are due are not sent: their store refuses the claims, their targets fail or do not answer (including timers waiting in retry backoff), or they come due faster than they are sent. `wow.timer.delay` is recorded only as a timer is sent, so it does not show this. Timers past `wow.timers.expires-after` and timers waiting to finish parking (`PARKING`, whose command is not sent again; a failing ledger surfaces in `loops` as `parks of <context>`) do not count. This gauge covers timers the node could read (after a restart or hand-off, a timer whose retry backoff exceeds `wow.timers.lookahead` enters the gauge once its retry approaches that window): failing reads omit the series when nothing is known due and surface in `loops` as `reads of <context>`; a node that runs the timers of no partition has no series | `loops` of `/actuator/health/wow`, which names what keeps failing; the timers' store; the node's log |
| `wow.subscription.offset.gaps` above 0 | A subscription skipped or stopped at retained data | The topic's retention |
| `wow.command.topic.mismatches` increasing | A command topic gained partitions, or was deleted, while its nodes run: no node reads the commands sent to the added ones. Every node that reads the topic counts it at each partition refresh (30 seconds) until the topic is recovered | The nodes' ERROR log, which names the topic and both counts; [recover the topic](./kafka#recover-a-grown-command-topic) before any node restarts (a topic recreated while nodes stay up clears the count mismatch, but nodes read the new topic only after a restart) |
| `wow.reservation.losses` above 0 | A commit reserved a unique key that another aggregate now holds, or nobody does; its aggregate is parked under `wow.reservation` | The error log, which names the key's namespace and both aggregates; [how to settle it](./troubleshooting#a-commit-lost-its-reserved-key) |
| `wow.command.hook.failures` above 0 | A decide function's `onAppendFailure` compensation (`wow.kind=compensation`) or `afterAppend` action (`wow.kind=after-append`) threw; each action is tried once | The WARN log (names command id, command type, aggregate and reason) or the failed command's error log; reconcile any outside act that did not undo |
| `wow.node.fatal.errors` above 0 | A node ran out of memory, or met another fatal error of the JVM, and handed its partitions off; it waits for its restart | Its ERROR log; the heap's size ([Kubernetes](./kubernetes#memory)) |
| `wow.command.refusals` with `error.type=wow.command.busy` | Nodes refuse commands under load | The number of nodes, the store's latency |

### Triage persistent `Wow-Freshness: behind` {#triage-wow-freshness-behind}

When snapshot queries return `Wow-Freshness: behind` (see [HTTP API](../reference/http#responses)), isolate which cause holds (parked entries and refused Elasticsearch rewrites outrank `rebuilding`):

| Cause | How to confirm | Remediation |
| --- | --- | --- |
| Parked entries | Check `wow.subscription.parked.aggregates > 0` (tagged by `wow.subscription`) or `POST /wow/ops/parked/list` for the query snapshot subscription, backfill subscriptions, and `wow.snapshot.rewrite` / `wow.snapshot.rewrite:<store>` (`/actuator/health/wow`'s `subscriptions` component covers running subscriptions only, not `wow.snapshot.rewrite`) | Fix the underlying failure and retry the parked entries ([Ops Console](./ops-console)). After retrying an older-shape snapshot under `wow.snapshot.rewrite` on an already-sealed table, `behind` clears at the next hourly shape check (or on node restart) |
| Subscription lag | On the partition's owning node, confirm via `GET /wow/ops/subscriptions` that a partition's `position` has not reached the `head` observed at least 1 minute earlier (a growing `wow.subscription.backlog` is a hint, not proof); check `/actuator/health/wow` (`ownership`, `subscriptions`) for unowned, `paused`, `stalled`, `waiting`, or `failing` partitions | Restore partition ownership, clear the failing/stalled dependency, resolve any `waiting` log tail ([A subscription falls behind](./troubleshooting#a-subscription-falls-behind)), or scale capacity |
| Elasticsearch rewrite skipped refused documents | Node `ERROR` logs report refused documents skipped by a mapping rewrite and the index mapping's `_meta.wow_rewrite` stays present | Rewrite each refused aggregate with values fitting the mapping and then restart or roll one `ddl: auto` node so it loads the schema afresh, reruns the rewrite, and clears `_meta.wow_rewrite` — or rebuild the index ([A field mapped later](./elasticsearch#field-mapped-later)) |
| Older `schema_fingerprint` on stored snapshots | Parked entries are `0`, ownership and checkpoints are healthy, and any Elasticsearch mapping rewrite finished cleanly (no refused document in the node logs, `_meta.wow_rewrite` cleared; the rewrite does not update `schema_fingerprint`). First rule out a `wow.snapshot.rewrite` retry or targeted rebuild completed within the last hour (those clear at the next hourly shape check or node restart). Otherwise, either recent `*State` changes altered `state.fingerprint` in the Manifest without raising `snapshot.stateRevision` (omitted when still `1`), or a `wow.snapshot.rewrite` entry was skipped leaving an older-shape snapshot behind | If `stateRevision` was not raised, raise `@AggregateRoot(stateRevision)` and roll out so background rebuild rewrites every untouched snapshot (a table-level rebuild sealing wakes the shape check immediately: `rebuilding` → `unknown` briefly → `current`; [Change the state's structure](../guide/event-evolution#change-the-state-s-structure)). If a rewrite entry was skipped: for a replay or store-write failure, fix the defect and rebuild that aggregate via `POST /<context>/<aggregate>/wow.snapshot.rebuild-snapshot` (clears at the next hourly shape check or node restart; [Snapshots: rebuild some on request](./replay#snapshots-rebuild-some-on-request)); if it was parked because `The log holds no stream of it.`, a rebuild request leaves that snapshot as it is — confirm the log is complete, then raise `stateRevision` so the rebuild parks it again and retry the entry to delete the orphan snapshot (or delete the table and raise its generation) |
