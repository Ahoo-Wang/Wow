---
title: 等待结果
description: 声明式等待计划如何根治事件溯源“写后读不到”的交互痛点，并让调用方跨上下文追踪多跳 Saga 流程。
---

# 等待结果

采用事件溯源和 CQRS 的团队最常遇到的痛点就是**“写后读不到”的糟糕体验**：用户点击保存，接口返回 `202 Accepted`，页面一刷新，刚才提交的记录还没出现。前端被迫写各种脆弱的 `setTimeout` 轮询，或者干脆放弃异步投影。

Wow 把“等待结果”变成了**一等的声明式协议**。每条命令都可以明确指定想等到流水线的哪一阶段——从发完即走的 `accepted`，到默认“写后即可查”的 `snapshot`，再到跨越多个限界上下文的 Saga 等待链。

## 等待阶段 {#wait-stages}

```mermaid
flowchart LR
    A[accepted<br/>通过准入] --> B[committed<br/>已追加至日志]
    B --> C[snapshot<br/>快照已落盘 · 默认]
    C --> D[queryable<br/>查询副本已更新]
    B --> E[handled&#40;sub&#41;<br/>投影 / 反应器 / Saga 已处理]
    E -. Saga 派生命令 .-> F[committed&#40;其他上下文&#41;<br/>→ snapshot&#40;其他上下文&#41;]
```

| 阶段 | 已完成什么 | 适用场景 |
| --- | --- | --- |
| `accepted` | 通过准入校验（走 Kafka 命令主题时持久化；走内存接入时，运行中的节点会在界限内重试可恢复故障并将未恢复项记入台账） | 高吞吐、发后即忘的异步接入 |
| `committed` | 事件已追加到日志（或因拒绝、无变化、重复而完结） | 服务间内部调用或高并发写入接口 |
| `snapshot` | 内置 `wow.snapshot` 订阅已更新快照（公开路由默认） | 表单保存后立即展示、测试发命令后立刻校验状态 |
| `queryable` | 承担快照查询的副本存储（如 Elasticsearch）已包含本次提交 | 由独立检索库支撑的列表刷新 |
| `handled(sub)` | 指定的投影、反应器或 Saga（本上下文或跨上下文）已处理 | 需要等待特定下游业务动作完成的流程 |

线上协议（`Wow-Wait` 请求头、JSON 中的 `hop.stage` 以及 TypeScript 的 `WaitPlan`）一律使用小写阶段名（`accepted`、`committed`、`snapshot`、`queryable`、`handled(...)`）。在 Kotlin 中通过 `Hop.accepted()`、`Hop.committed()`、`Hop.snapshot()`、`Hop.queryable()` 和 `Hop.handled(subscription)` 构建。

## 默认等待快照 {#the-default-is-the-snapshot}

公开 HTTP 路由上，不带等待头的命令默认等待 **`snapshot`**。HTTP 响应返回时，聚合快照已经包含最新提交，紧随其后的列表或详情查询直接就能看到自己刚写的数据，完全不需要前端轮询——查询走只读副本或命中计数缓存时除外（见[写后即可查](./read-models#reading-your-own-writes)）。

- **清晰可控的权衡**：等待 `snapshot` 只在日志追加后多等一次极快的本地订阅处理。若快照订阅积压导致超时，响应会返回 `wow.wait.timeout` **并明确告知已到达 `committed`**，调用方确知事实已落盘。如果聚合关闭了快照，默认自动退回 `committed`。
- **独立查询副本**：若快照查询走的是 Elasticsearch 副本而非主快照库，改等 `queryable` 即可确保列表立即可见（在 Elasticsearch 上还需配置 `refresh: wait-for`，因为默认的 `refresh: none` 会延迟到下一次索引刷新，见[Elasticsearch](../operate/elasticsearch#reading-your-own-write)）。
- **跨服务调用边界**：服务间通过命令主题或内部端口（service 模式）发送的命令默认在 `committed` 返回且不跨出提交阶段；若紧接着需要读最新状态，只需把返回的版本号作为最小版本传给状态查询即可（见[写后即可查](./read-models#reading-your-own-writes)）。

## 等待一条链 {#waiting-for-a-chain}

**等待计划（Wait Plan）** 可以沿着 Saga 和跨上下文链路串联多跳。通过 HTTP 只需一个请求头：

```http
Wow-Wait: committed > handled(payment/PaymentSaga.onOrderSubmitted) > committed(inventory)
Wow-Wait-Timeout: 10s
```

在 Kotlin 中无需手写订阅名字符串。编译器已在每个上下文的 API 模块中生成类型安全的 `<Context>Contract.Wait` 常量：

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#wait-plan -->

```kotlin
/** A submission's plan to its chain's end: the order-process saga set the order awaiting its validation. */
val TO_VALIDATION: WaitPlan = WaitPlan.of(
    EshopOrderingContract.Wait.ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED,
    EshopOrderingContract.Wait.SNAPSHOT,
)
```

五条规则确保多跳等待链清晰可靠：

1. **只有 Saga 跳后面才能接后续跳点**：后续跳作用于该 Saga 派生的命令；投影和反应器跳是链路终点。
2. **等待全部派生命令完成**：Saga 派生的每一条命令都到达下一跳后，该跳才算完成。
3. **提前终止如实报告**：如果 Saga 处理完事件后因业务分支没有派生新命令（例如支付被拒），等待会立刻停在当前跳，标记 `chainEnded: true`，未到达的跳列为 `pending`，绝不伪报成功。
4. **任意环节失败立即熔断**：任何一跳发生业务拒绝或聚合停放，等待立即返回具体错误，不必苦等超时。
5. **准入与到达分级校验**：已知上下文在命令执行前即对照 Manifest 校验；未知上下文的跳点在链路到达目标节点时校验（也可配 `wow.wait.unknown-contexts: refuse` 在入口直接拒绝）。

若调用方请求 `Accept: text/event-stream`，网关会按每跳到达的节奏实时推送 SSE 进度；普通请求则返回最后一跳结果或首个失败。

## 超时与重复请求 {#timeouts-and-duplicates}

默认等待超时为 10 秒（服务默认设上限 1 分钟）。**超时绝不代表命令失败**，只说明等待方停止了等待，响应会明确报告已完成的最后一跳（例如 `committed`）。

对于重复请求（`Request-Id` 早已提交），若计划在 `committed` 后仅剩同一上下文内的单个订阅跳，节点会直接核对检查点与停放记录并立即给出结论；更长的跨上下文链则停在 `committed` 并标记为重复，由调用方决定后续动作。

## 等待怎样实现 {#how-a-wait-works}

等待纯属**旁路观察机制**——即便等待信号丢失，也绝不影响事实数据的持久性与一致性。信号追求低延迟、尽力投递，从不落盘存储。

```mermaid
sequenceDiagram
    autonumber
    participant Caller as 调用方
    participant A as 上下文 A（发起节点）
    participant B as 上下文 B（订阅或命令）
    Caller->>A: 命令 + 等待计划：committed(A) > handled(B/…)
    A->>A: 派发前先登记等待（ID、服务与节点、剩余跳、截止时间）
    A-->>B: 发布的事件流或命令主题携带等待上下文
    B->>A: 经内部端口直接向发起节点发送信号
    A-->>Caller: 等待链完成（或按跳推送 SSE 流）
```

- **先登记再派发**：下游极快返回的信号若早于前序跳到达，发起节点会先暂存并按链序重放。
- **一步直达发起节点**：等待上下文只携带 `(service, nodeId)` 而非原始 IP。下游节点通过集群成员信息直接解析地址并回发到发起节点的内部端口，绕过负载均衡与多余中转。
- **不拖慢订阅处理**：信号在订阅处理完记录后异步发出，完全独立于检查点推进与失败重试预算。
- **严格隔离在集群内部**：信号端点仅监听内部端口，外部调用方无法伪造命令结果（见[内部端口](./identity#the-internal-port)）。

## 延伸阅读 {#go-deeper}

- 在 TypeScript 客户端中使用等待计划：[发送命令](../typescript/commands)
- 了解 HTTP `Wow-Wait` 请求头与 SSE 流式响应：[提供和调用 HTTP API](../guide/http)
- 了解跨服务调用的等待边界：[调用其他服务](../guide/calling-services)
- 查阅 `Wow-Wait` 语法、跳数上限与 SSE 帧协议规范：[HTTP API（`Wow-Wait`）](../reference/http#wow-wait)、[重试与幂等](../reference/retry-and-idempotency)
