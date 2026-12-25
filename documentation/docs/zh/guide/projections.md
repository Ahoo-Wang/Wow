---
title: 投影与反应器
description: 用投影将已提交事件物化为读模型，用反应器触发外部动作，并掌握幂等设计、起始位点与测试方法。
outline: deep
---

# 投影与反应器

编写读模型与外部通知往往意味着手写消息消费者、维护检查点表、搭建死信队列，还要提防单条“毒丸事件”卡死整个分区。Wow 将每个 `@Projection` 和 `@Reactor` 自动运行为持久、可重放的订阅，内置**单聚合停放隔离**、声明式重试预算，以及用于外部幂等的确定性调用键。

投影与反应器都会订阅聚合的已提交事件且均无返回值：**投影（Projection）**负责更新读模型（例如供页面查询的宽表），**反应器（Reactor）**负责触发外部副作用（例如发送通知或调用第三方系统）。如果需要派发领域命令，则应使用 Saga（见[编写 Saga](./sagas)）。本页为 eShop 订单分别实现一个投影与一个反应器；事件的投递机制详见[订阅、失败与重放](../concepts/subscriptions)。

## 你需要投影吗？ {#do-you-need-a-projection}

每个聚合本身都会维护最新状态快照，且快照可直接查询。只有当读模型需要不同于聚合状态的结构（如按买家维度的列表、跨聚合汇总），或需要写入其他存储（如搜索引擎、供外部系统读取的数据库表）时，才需要编写投影。

## 编写投影 {#write-a-projection}

投影是标注 `@Projection` 的类，其中的每个处理函数标注 `@OnEvent` 以接收已提交事件；所需依赖通过构造函数参数声明，由宿主从应用 Bean 中自动注入：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSummaryProjection.kt#project -->

```kotlin
@Blocking
@OnEvent
fun onEvent(event: StateEvent<OrderState>) {
    val state = event.state
    summaries.save(
        OrderSummary(
            tenantId = event.ref.tenantId,
            orderId = event.ref.id,
            buyerId = event.scope.ownerId,
            status = state.status,
            totalAmount = state.totalAmount,
            units = state.quantities().values.sum(),
            updatedAt = event.commitTime,
        ),
        version = event.version,
    )
}
```

- `StateEvent<OrderState>` 会在每个订单的每次提交时触发一次，`state` 为提交后的最新状态。如果只需监听特定事件类型，请改用 `StateTypedEvent<S, E>`，框架会针对每个 `E` 类型事件调用一次。
- 删除同样是一次提交：除非收窄了 `lifecycle`，每个聚合都支持 `DeleteAggregate`，接收 `StateEvent<S>` 的处理函数会收到该提交（`state` 保持删除前的状态，`event.events` 包含 `AggregateDeleted`）。不希望展示已删除聚合的读模型应将该行标记为已删除，而不是直接物理删除，以确保版本守卫继续生效；收到 `AggregateRestored` 时再清除标记。
- 接收 `StateEvent<S>` 的处理函数会对每次提交执行解码与状态读取；而明确指定事件类型的处理函数（`E` 或 `StateTypedEvent<S, E>`）在提交不包含目标事件时会直接跳过解码并推进位点。因此只关注特定事件时务必显式声明事件类型——运维侧也不会为无关提交产生多余的 `handle <subscription>` span 或 `wow.subscription.lag` 指标样本。
- `scope.ownerId` 是提交后聚合的所有者（此处即买家）；`commitTime` 为事件提交时间。
- `@Blocking` 会将处理函数调度到虚拟线程上运行，适合写入外部阻塞存储。处理函数也可以是 `suspend` 函数，或返回 Reactor `Mono`。
- 每个处理函数都会注册为一个独立订阅，此处名为 `OrderSummaryProjection.onEvent`。

## 保持幂等 {#keep-it-idempotent}

在失败重试、历史重放或节点间租约交接时，同一次提交可能被重复投递。因此投影写入必须以聚合版本号作为守卫，确保重复处理或乱序到达的旧版本绝不会覆盖更新的数据。订单汇总示例为每个订单只保留最新版本：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingPorts.kt#save -->

```kotlin
override fun save(summary: OrderSummary, version: Int) {
    summaries.merge(summary.tenantId to summary.orderId, Versioned(version, summary)) { saved, newer ->
        if (newer.version > saved.version) newer else saved
    }
}
```

在 SQL 中，同样的守卫是一条仅在现有版本号低于当前提交版本时才更新的 upsert 语句。

## 编写反应器 {#write-a-reactor}

反应器是标注 `@Reactor` 的类。其处理函数接收相同的事件参数，同时 `SubscriptionContext` 会为每次调用提供稳定的幂等键：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/ShipmentNotifier.kt#notifier -->

```kotlin
/**
 * Tells the buyer of a shipped order that it is on its way. The notification service is a remote call that may be
 * slow or briefly down, so the reactor gives it its own budget: five attempts, from one second apart up to thirty, and
 * ten seconds for each, before the order is parked for the handler in the failure ledger. A buyer the service does not
 * know is a failure no retry can fix, so it parks the order at once.
 *
 * A reactor starts at the end of the log: deploying it does not notify the buyers of the orders shipped before.
 */
@Reactor
@Retry(
    maxAttempts = 5,
    initialBackoff = "1s",
    maxBackoff = "30s",
    timeout = "10s",
    unrecoverable = [UnknownBuyerException::class],
)
class ShipmentNotifier(private val notifications: BuyerNotifications) {
    @OnEvent
    suspend fun onOrderShipped(event: StateTypedEvent<OrderState, OrderShipped>, context: SubscriptionContext) {
        val buyer = event.scope.ownerId ?: return
        notifications.orderShipped(buyer, event.ref.id, key = context.invocationKey)
    }
}
```

同一处理函数每次处理同一次提交时，`context.invocationKey` 的值完全相同——将其作为幂等键传递给外部系统，即可保证重复投递只发送一次通知：

- **格式**：处理整条流时为 `executionId`（`context.subscription:ref@version`，其中订阅上下文不含点号，`ref` 格式为 `context.aggregate/tenant/id`）；处理单个事件类型时为 `executionId:position`（`position` 为该事件在本次提交中的 0 基存储位置，在本上下文日志中计入其前已退役事件，无退役事件时等同于 `eventIndex`）。
- **防冲突转义**：订阅名中的 `%`、`:`，以及租户或聚合 ID 中的 `%`、`/` 都会进行百分号转义（`%25`、`%3A`、`%2F`），确保不同执行绝不会产生相同键；不含这些字符的名称保持原样。
- **重试预算**：`@Retry` 为反应器配置专属的重试退避、超时与不可恢复异常，详见[失败与重试](./failures)与[重试与幂等](../reference/retry-and-idempotency)。

## 起始位点 {#where-they-start}

当订阅在某个分区尚未建立检查点时，默认起始位点由订阅类型决定：

| 类型 | 起始位点 | 用途 |
| --- | --- | --- |
| 投影 | 日志开头 | 部署后自动用历史事件回填读模型 |
| 跨上下文投影 | 主题开头 | 从头消费已发布历史以构建完整读模型 |
| 反应器 | 日志末尾 | 新部署时不对历史事件重复触发外部通知 |
| 跨上下文反应器 | 服务加入该流的位点：本服务尚无其他订阅消费过该流时从开头开始，否则从末尾开始（Manifest 中标记为 `JOIN`） | 后来接入的服务仍能获取历史事件，而后续新增的反应器不会重复处理过往历史 |

可以通过 `@OnEvent(start = ...)` 或宿主配置 `wow.subscriptions.[<context>.<processor.function>].start` 覆盖默认行为，支持 `beginning`、`end` 或 ISO-8601 时间戳：

- **时间戳起始语义**：订阅会从每个分区按日志顺序第一个写入时间不早于该时刻的条目开始消费，并处理其后的所有条目（不论后续条目的写入时间）——因为写入时间在日志中并非严格单调，且导入提交的写入时间是导入执行的时刻而非声明的业务时间（参见[从其他系统导入](./importing#what-the-declared-time-changes)）。若尚无符合条件的条目，则从末尾开始。
- **首次启动扫描**：为定位该条目，订阅在分区首次启动时会从头扫描分区（不处理该时刻之前的条目），日志较长时会耗时片刻；节点会在扫描开始和结束时各记录一条日志。扫描与分区的其他工作并行：期间节点照常启动、接收命令并运行其他订阅。起始时刻相同的订阅共用一次扫描，整个节点在所有日志和主题上同时至多进行 `wow.subscription.max-catch-ups` 次扫描，并使用独立的许可，避免扫描阻塞追赶。起点找到后才保存为检查点，所以在此之前停止的节点会重新扫描；在此之前订阅也不会显示为已追平：它的 `wow.subscription.backlog` 始终大于 0，`wow.subscription.progress` 始终为 0。
- **检查点优先**：起始位点配置仅在订阅尚无检查点时生效；一旦产生检查点，后续始终从检查点续跑。

## 重建读模型 {#rebuild-a-read-model}

由于投影的消费进度完全由检查点决定，读模型随时可以从事件日志重建。需要调整读模型结构时，只需以新名称部署新投影：它会自动从头回放追平，待追平后将读流量切换至新存储，再下线旧投影（如何在 Manifest 基线中记录订阅移除，参见[重建与重放](../operate/replay#a-read-model-a-new-subscription)）。更多回放与回填方案见[订阅、失败与重放](../concepts/subscriptions#replay-and-backfill)。

## 测试 {#test-them}

`projectionSpec` 和 `reactorSpec` 会向生成的处理函数投递已提交事件，测试则断言模拟端口中的结果。重复投递同一提交，即可验证投影的幂等性：

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderSummaryProjectionTest.kt#test -->

```kotlin
@Test
fun `the same commit handled again should save the same summary`() = projectionSpec(handlers) {
    submitted()
    whenEvent(OrderAwaitingValidation, by = AwaitStockValidation::class)
    // A subscription hands a commit at least once: the same commit again saves the same summary, at its version.
    whenRedelivered()
    saved.distinct().size.assert().isEqualTo(1)
}
```

规格测试的完整用法见[测试领域代码](./testing#projections-and-reactors)。
