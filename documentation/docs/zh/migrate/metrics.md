---
title: 指标与 Span
description: 9.x 与 V10 指标、标签、OpenTelemetry Span 及属性的完整映射，帮助你在生产切换前完成看板与告警重建。
---

# 指标与 Span

V10 重命名了 9.x 的全部指标与 Span，且不保留兼容别名。沿用 9.x 名称的监控看板和告警在 V10 节点上会全部失灵，请在[切换](./cutover)前参照下表完成重建。V10 的完整可观测清单见[指标、Span 与健康](../reference/observability)。

新命名体系带来三项结构变化：

- **告别单一通用计时器。** 9.x 把所有组件都塞进 `wow.operation`，靠 `component` 与 `operation` 标签区分；V10 遵循 OpenTelemetry 规范，按度量对象直接命名为 `wow.<域>.<名词>`。
- **指标标签与 Span 属性统一。** 核心维度统一为 `wow.context`、`wow.aggregate.name`、`wow.subscription`、`wow.outcome`，以及承载错误码的 `error.type`。
- **模块与配置项变更。** 观测模块更名为 `wow-observability`（9.x 为 `wow-opentelemetry`），配置位于 `wow.observability.*`。

## 指标 {#metrics}

| 9.x 指标 | 9.x 标签 | V10 对应指标 |
| --- | --- | --- |
| `wow.operation`，`component=command_handler`，`operation=handle` | `context`、`aggregate`、`outcome`、`exception` | `wow.command.duration`（`wow.context`、`wow.aggregate.name`、`wow.outcome`）；准入前拒绝看 `wow.command.refusals`（`error.type`）；聚合拒绝看 `wow.command.rejections`（`error.type` 为拒绝码） |
| `wow.operation`，`component=event_store`，`operation=append` | `context`、`aggregate`、`outcome` | 已计入 `wow.command.duration`；排队等待追加看 `wow.log.append_queue.depth` |
| `wow.operation`，`component=event_store`，`operation=last` 或 `single` | `context`、`aggregate` | `wow.state_cache.lookups`（`wow.outcome=miss` 表示回源读取）、`wow.log.tail.reads` |
| `wow.operation`，`component=snapshot_store`，`operation=save` 或 `load` | `context`、`aggregate` | 写入看 `wow.snapshot` 订阅的 `wow.subscription.lag` 与 `wow.subscription.backlog`；读取看 `wow.state_cache.lookups` 与 `wow.snapshot.load.duration` |
| `wow.operation`，`component=snapshot_strategy` | `context`、`aggregate` | 无对应项：快照已作为标准订阅运行并度量 |
| `wow.operation`，`component=domain_event_handler`、`projection_handler`、`stateless_saga_handler` 或 `snapshot_handler`，`operation=handle` | `processor`、`subscriber`、`outcome`、`exception` | `wow.subscription.lag`（`wow.subscription`）；失败看 `wow.subscription.parked.notices` 与 `wow.subscription.parked.aggregates` |
| `wow.operation`，`operation=send` 或 `send_if_subscribed`（总线） | `component`、`message` | 命令看 `wow.command.duration`、`wow.command.forward.failures`；事件无单独指标，通过 `send <topic>` Span 追踪 |
| `wow.operation`，`operation=receive`（总线） | `component`、`subscriber` | `wow.subscription.lag`、`wow.subscription.backlog`、`wow.subscription.position` |
| `wow.operation.items` | 同 `wow.operation` | 无对应项；排队追加看 `wow.log.append_queue.depth` |
| `wow.stream.active`、`wow.stream.messages`、`wow.stream.terminations` | `component`、`subscriber` | 无对应项：订阅进度看 `wow.subscription.position`、`wow.subscription.backlog`、`wow.subscription.progress`；分区暂停看 `wow.subscription.paused.partitions` |
| `wow.processing.outcomes` | `component`、`outcome`、`exception` | `wow.subscription.parked.notices`、`wow.command.refusals`、`wow.command.rejections` |
| `wow.batch.write`、`wow.batch.write.items`、`wow.batch.queue.wait` | `coordinator`、`lane`、`window` | 无对应项：追加队列为内部实现，关注 `wow.log.append_queue.depth` 与 `wow.command.duration` |
| `wow.batch.admission.rejected` | `coordinator`、`reason` | `wow.command.refusals`（`error.type=wow.command.busy`） |
| `wow.batch.close`、`wow.batch.coordinator.failed` | `coordinator` | 无对应项：关注节点健康端点 `/actuator/health/wow` |
| `wow.query` | `context`、`aggregate`、`outcome` | `wow.query.duration`（`wow.context`、`wow.aggregate.name`、`wow.query.type`、`wow.outcome`）；数据集查询看 `wow.query.dataset.duration`（`wow.context`、`wow.dataset`、`wow.query.type`、`wow.outcome`） |
| `wow.query.rows` | `context`、`aggregate` | 无对应项 |
| `wow.query.schema.refresh`、`wow.query.schema.version.changes` | | 无对应项 |

V10 还补齐了 9.x 缺失的多类观测信号：等待超时（`wow.wait.timeouts`）、执行器负载（`wow.executor.in_flight`、`wow.executor.lanes`）、状态缓存逐出、存储降级、预留丢失、背压、不可解码消息、定时器及查询预算边界。完整列表见[指标、Span 与健康](../reference/observability#metrics)。

## Span {#spans}

9.x 为每个组件单独声明插桩作用域（`me.ahoo.wow-aggregate`、`me.ahoo.wow-eventStore` 等）。V10 统一使用单一作用域 `me.ahoo.wow`，并将 Span 命名为 `<操作> <目标>`。

| 9.x Span | V10 Span |
| --- | --- |
| `<aggregate>.<Command>`（命令处理） | `admit <context>.<aggregate>`（`INTERNAL`），下挂 `execute <context>.<aggregate>` 与 `decide <context>.<aggregate>` |
| `<aggregate>.<Command>.command send` | 归入准入 Span；经主题发送时为 `send <topic>` |
| `<aggregate>.<Event>.event.append` | `append <context>.<aggregate>` |
| `<aggregate>.event.load`、`<aggregate>.event.existsRequestId` | 无独立 Span：已并入 `execute` |
| `<aggregate>.<Event>.event send`、`<aggregate>.<Event>.state_event send` | `send <topic>` |
| `<function>`（事件处理器、投影或 Saga） | `handle <subscription>`；消费主题时为 `process <topic>` |
| `<aggregate>.snapshot` | `handle wow.snapshot` |
| `<aggregate>.snapshot.save`、`.snapshot.load`、`.snapshot.version` | 无独立 Span |
| `<aggregate>.<Command>.waiting` | 无独立 Span：等待结果直接结束准入 Span（记录 `wow.outcome`） |
| *（无）* | `fire <command type>`（定时器）、`query <context>.<aggregate>` |

## Span 属性 {#span-attributes}

| 9.x 属性 | V10 属性 |
| --- | --- |
| `wow.aggregate.context_name` | `wow.context` |
| `wow.aggregate.name` | `wow.aggregate.name` |
| `wow.aggregate.id` | `wow.aggregate.id` |
| `wow.aggregate.tenant_id` | `wow.tenant.id` |
| `wow.message.id` | 命令 Span 上的 `wow.command.id` |
| `wow.message.request_id` | `wow.request.id` |
| `wow.message.trace_id` | 无：直接使用 Span 原生 trace ID |
