---
title: Metrics and Spans
description: Complete 9.x-to-V10 mapping of metrics, tags, OpenTelemetry spans, and span attributes so dashboards and alerts are ready before cut-over.
---

# Metrics and Spans

V10 renames every 9.x metric and span with no compatibility aliases, so dashboards and alerts wired to 9.x names will go blank on a V10 node. Rebuild your monitoring from the tables below before the [cut-over](./cutover), and see [Metrics, Spans and Health](../reference/observability) for the full V10 catalog.

Three structural changes govern the new naming:

- **Dedicated metric names instead of one generic timer.** 9.x funneled every component through `wow.operation` with `component` and `operation` tags. V10 names each metric after what it measures (`wow.<domain>.<noun>`) in OpenTelemetry convention.
- **Unified tags and span attributes.** Metric tags match span attributes directly: `wow.context`, `wow.aggregate.name`, `wow.subscription`, `wow.outcome`, and `error.type` (carrying the problem code).
- **Module and configuration.** The observability module is `wow-observability` (9.x: `wow-opentelemetry`), configured under `wow.observability.*`.

## Metrics

| 9.x metric | 9.x tags | V10 |
| --- | --- | --- |
| `wow.operation`, `component=command_handler`, `operation=handle` | `context`, `aggregate`, `outcome`, `exception` | `wow.command.duration` (`wow.context`, `wow.aggregate.name`, `wow.outcome`); pre-kernel refusals: `wow.command.refusals` (`error.type`); aggregate rejections: `wow.command.rejections` (`error.type` = rejection code) |
| `wow.operation`, `component=event_store`, `operation=append` | `context`, `aggregate`, `outcome` | Included in `wow.command.duration`; queued appends: `wow.log.append_queue.depth` |
| `wow.operation`, `component=event_store`, `operation=last` or `single` | `context`, `aggregate` | `wow.state_cache.lookups` (`wow.outcome=miss` reads the store), `wow.log.tail.reads` |
| `wow.operation`, `component=snapshot_store`, `operation=save` or `load` | `context`, `aggregate` | Saving: `wow.subscription.lag` and `wow.subscription.backlog` for `wow.snapshot`; loading: `wow.state_cache.lookups` and `wow.snapshot.load.duration` |
| `wow.operation`, `component=snapshot_strategy` | `context`, `aggregate` | No equivalent: snapshots run as a standard subscription |
| `wow.operation`, `component=domain_event_handler`, `projection_handler`, `stateless_saga_handler`, or `snapshot_handler`, `operation=handle` | `processor`, `subscriber`, `outcome`, `exception` | `wow.subscription.lag` (`wow.subscription`); failures: `wow.subscription.parked.notices` and `wow.subscription.parked.aggregates` |
| `wow.operation`, `operation=send` or `send_if_subscribed` (the buses) | `component`, `message` | Commands: `wow.command.duration`, `wow.command.forward.failures`; events: no metric, trace via `send <topic>` span |
| `wow.operation`, `operation=receive` (the buses) | `component`, `subscriber` | `wow.subscription.lag`, `wow.subscription.backlog`, `wow.subscription.position` |
| `wow.operation.items` | same as `wow.operation` | No equivalent; queued appends: `wow.log.append_queue.depth` |
| `wow.stream.active`, `wow.stream.messages`, `wow.stream.terminations` | `component`, `subscriber` | No equivalent: subscription progress uses `wow.subscription.position`, `wow.subscription.backlog`, `wow.subscription.progress`; pauses use `wow.subscription.paused.partitions` |
| `wow.processing.outcomes` | `component`, `outcome`, `exception` | `wow.subscription.parked.notices`, `wow.command.refusals`, `wow.command.rejections` |
| `wow.batch.write`, `wow.batch.write.items`, `wow.batch.queue.wait` | `coordinator`, `lane`, `window` | No equivalent: append queuing is internal; monitor `wow.log.append_queue.depth` and `wow.command.duration` |
| `wow.batch.admission.rejected` | `coordinator`, `reason` | `wow.command.refusals` with `error.type=wow.command.busy` |
| `wow.batch.close`, `wow.batch.coordinator.failed` | `coordinator` | No equivalent: monitor node health at `/actuator/health/wow` |
| `wow.query` | `context`, `aggregate`, `outcome` | `wow.query.duration` (`wow.context`, `wow.aggregate.name`, `wow.query.type`, `wow.outcome`); dataset queries: `wow.query.dataset.duration` (`wow.context`, `wow.dataset`, `wow.query.type`, `wow.outcome`) |
| `wow.query.rows` | `context`, `aggregate` | No equivalent |
| `wow.query.schema.refresh`, `wow.query.schema.version.changes` | | No equivalent |

V10 also exposes signals 9.x lacked: wait timeouts (`wow.wait.timeouts`), executor saturation (`wow.executor.in_flight`, `wow.executor.lanes`), state-cache evictions, store fallbacks, lost reservations, backpressure, undecodable messages, timers, and query bounds. See [Metrics, Spans and Health](../reference/observability#metrics) for the complete list.

## Spans

9.x emitted spans under one instrumentation scope per component (`me.ahoo.wow-aggregate`, `me.ahoo.wow-eventStore`, …). V10 uses a single scope, `me.ahoo.wow`, and names every span `<operation> <target>`.

| 9.x span | V10 span |
| --- | --- |
| `<aggregate>.<Command>` (command handled) | `admit <context>.<aggregate>` (`INTERNAL`), with child spans `execute <context>.<aggregate>` and `decide <context>.<aggregate>` |
| `<aggregate>.<Command>.command send` | Part of admission; via topic: `send <topic>` |
| `<aggregate>.<Event>.event.append` | `append <context>.<aggregate>` |
| `<aggregate>.event.load`, `<aggregate>.event.existsRequestId` | No span: part of `execute` |
| `<aggregate>.<Event>.event send`, `<aggregate>.<Event>.state_event send` | `send <topic>` |
| `<function>` (event processor, projection, or saga) | `handle <subscription>`; from a topic: `process <topic>` |
| `<aggregate>.snapshot` | `handle wow.snapshot` |
| `<aggregate>.snapshot.save`, `.snapshot.load`, `.snapshot.version` | No span |
| `<aggregate>.<Command>.waiting` | No span: wait outcome closes the admission span (`wow.outcome`) |
| *(none)* | `fire <command type>` (timer), `query <context>.<aggregate>` |

## Span attributes

| 9.x attribute | V10 attribute |
| --- | --- |
| `wow.aggregate.context_name` | `wow.context` |
| `wow.aggregate.name` | `wow.aggregate.name` |
| `wow.aggregate.id` | `wow.aggregate.id` |
| `wow.aggregate.tenant_id` | `wow.tenant.id` |
| `wow.message.id` | `wow.command.id` on command spans |
| `wow.message.request_id` | `wow.request.id` |
| `wow.message.trace_id` | None: use the span's native trace id |
