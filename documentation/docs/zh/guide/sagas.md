---
title: 编写 Saga
description: 无需手写事务外箱或幂等去重表，编写无状态、确定性、可安全重放的跨聚合与跨服务业务流程。
outline: deep
---

# 编写 Saga

跨聚合与跨服务编排通常迫使团队维护事务外箱（Outbox）表、编排状态机和手写幂等键。在 Wow 中，**Saga 天生无状态、确定性且可安全重放**：你只需根据已提交事件返回派生命令，运行时自动保障投递、生成确定性请求 ID 并去重所有重试。

本页以 eShop 的订单流程为例讲解 Saga 的编写。订阅投递与停放机制见[订阅、失败与重放](../concepts/subscriptions)。

## 从事件派生命令 {#derive-commands-from-events}

用 `@Saga` 标注编排类，用 `@OnEvent` 标注处理函数。函数接收已提交事件（按需注入 `SagaContext`），返回一个或多个 `CommandRequest`：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#derive -->

```kotlin
@OnEvent
fun onOrderSubmitted(
    event: StateTypedEvent<OrderState, OrderSubmitted>
): CommandRequest<AwaitStockValidation> = AwaitStockValidation.toCommandRequest(event.ref.id)
```

- **尽量指明具体事件类型：** 优先使用 `StateTypedEvent<S, E>`（或直接写 `E`）而非 `StateEvent<S>`。不包含 `E` 的提交会在反序列化状态之前被直接跳过，既省 CPU 又避免在链路追踪与延迟指标中产生噪音。聚合的访问属性（`@Access`）直接位于提交时刻的 `event.state` 上，无需查询可能滞后的快照。
- **支持多种返回形态：** 可返回单个 `CommandRequest`、集合（`List`、`Iterable`、`Sequence`、`Flow` 或 Reactor `Mono`/`Flux`），以及 `null` / 空列表 / `Unit`（表示不派发命令）。
- **契约声明（`@Sends`）：** 返回类型包含具体命令类（如 `CommandRequest<ReserveStock>`）时，KSP 会自动记录；若使用通配类型（`List<CommandRequest<*>>`），须用 `@Sends(derives = [...])` 显式声明，让 Manifest 与 `Wow-Wait` 知道下游目标。派发未声明的命令类会立即停放当前聚合。
- **命名与检查点：** 每个处理函数默认作为独立订阅 `<processor>.<function>` 运行（重构函数名时用 `@Name("…")` 保留原有检查点）。构造函数参数由 Spring Bean 自动注入。名称须满足 `[A-Za-z][A-Za-z0-9_-]*`（[编写聚合](./aggregates)）。

## 构造派生命令 {#build-the-commands}

导入 `me.ahoo.wow.api.client.toCommandRequest` 来构造派生命令请求：

| 写法 | 目标聚合 |
| --- | --- |
| `body.toCommandRequest(id)` | 同一租户下负责处理 `body` 的聚合 `id` |
| `body.toCommandRequest()` | 创建新聚合（由目标服务分配 ID），或指向 `body` 中 `@AggregateId` 指定的聚合 |
| `body.toCommandRequest(to = ref)` | 精确指向 `AggregateRef`（可跨类型、跨租户） |
| `body.toCommandRequest { type(type) }` | 创建指定 `type` 的新聚合 |

在配置块内还可设置 `targetTenant`、`targetScope`（`TargetScope.of(tenant, scope)`）、`requestId` 与 `expectedVersion`。命令体已含 `@AggregateId` 时无需重复传 ID。

### 确定性请求 ID 与幂等保障 {#deterministic-request-ids-idempotency}

每条派生命令都会由 `(订阅名, 源聚合, 源版本, 事件存储位置, 目标聚合, 命令稳定线上名, 业务键)` 确定性地生成 `wow:` 前缀请求 ID——其中稳定线上名优先取首个 `@Alias`，否则取当前名或系统名（绝不使用 JVM 类名，因此移动包路径或带 `@Alias` 重命名均保持同一 ID），按事件触发的处理器使用事件在本次提交中的 0 基存储位置（计入其前已退役事件；测试中用 `ExecutionSagaContext.derivedId(…, eventIndex = position)`）。无论重试或重放多少次，目标聚合都只执行一次（详见[重试与幂等参考](../reference/retry-and-idempotency)）。

- **自动继承调用范围：** 派生命令携带原提交的操作者、所有者与空间（例如购物篮结账生成的订单自动归属该买家）。派生命令受信任、不经目标的范围守卫拦截，请在 `sagaSpec` 中验证目标归属。
- **禁止附带等待参数：** 为派生请求设置 `wait` 或 `timeout` 会导致处理失败。
- **禁止将随机生成的 ID 作为目标聚合 ID：** 在同一处理中将 `context.ids.next()` 用作目标聚合 ID，会导致重试时生成不同请求 ID。Wow 会直接拒绝（抛出 `IllegalArgumentException`）并停放源聚合。请改用源聚合 ID、事件业务键或 `context.ids.deterministic(type, key, …)`（`Ids.deterministic(...)`）构造目标 ID；或者创建时不指定 ID，在 `@OnCommitted` 回执中拿目标分配的 ID 推进下一步。

### 向同一目标派发多条同类命令 {#several-commands-to-one-target}

当一次处理向*同一个*目标聚合派发多条同类型命令时，必须用 `requestId(...)` 为每条命令指定稳定的业务键（否则处理会失败并停放，避免集合顺序变化引起非确定性）：

<!-- sample: fragment -->

```kotlin
@OnEvent
fun onOrderPlaced(event: StateTypedEvent<OrderState, OrderPlaced>): List<CommandRequest<Reserve>> =
    event.event.lines.map { line ->
        Reserve(line.sku, line.quantity).toCommandRequest("warehouse-1") { requestId(line.sku) }
    }
```

## 命令发往何处 {#where-the-commands-go}

| 目标上下文 | 投递方式 | Saga 该跳何时完成 |
| --- | --- | --- |
| 本上下文 | 在节点内直接执行 | 命令提交落库后 |
| 其他上下文 | 写入目标命令主题 `wow.<context>.commands`（Kafka） | Kafka Broker 确认收到后 |

接收跨上下文命令的服务须启用 `wow.kafka.command-intake.enabled: true`；发送跨上下文命令的节点在生产环境必须配置 Kafka（`wow.kafka.bootstrap-servers`）（[Kafka](../operate/kafka)）。

## 处理函数之间的顺序 {#order-between-handlers}

默认情况下，每个 `@OnEvent` 函数拥有独立的订阅与检查点。单个函数内对同一聚合的提交严格按版本顺序执行，但**两个独立函数之间没有先后保证**。积压追赶或重试期间，`onOrderCancelled` 发出的 `ReleaseReservation` 可能早于 `onOrderAwaitingValidation` 的 `ReserveStock` 到达库存：

<!-- sample: fragment -->

```kotlin
@OnEvent
fun onOrderAwaitingValidation(
    event: StateTypedEvent<OrderState, OrderAwaitingValidation>
): List<CommandRequest<ReserveStock>> = event.state.quantities().map { (productId, quantity) ->
    ReserveStock(event.ref.id, quantity).toCommandRequest(productId)
}

@OnEvent
fun onOrderCancelled(
    event: StateTypedEvent<OrderState, OrderCancelled>
): List<CommandRequest<ReleaseReservation>> = event.state.products().map { productId ->
    ReleaseReservation(event.ref.id).toCommandRequest(productId)
}
```

### 共享同一个有序订阅 {#share-one-ordered-subscription}

当同一个 `@Saga` 里的多个事件处理函数读取同一源聚合，且派发命令必须严格按提交顺序到达时，用 `@OnEvent(subscription = "…")` 将它们合入同一个共享订阅：

<!-- sample: fragment -->

```kotlin
@OnEvent(subscription = "stock")
fun onOrderAwaitingValidation(
    event: StateTypedEvent<OrderState, OrderAwaitingValidation>
): List<CommandRequest<ReserveStock>> = event.state.quantities().map { (productId, quantity) ->
    ReserveStock(event.ref.id, quantity).toCommandRequest(productId)
}

@OnEvent(subscription = "stock")
fun onOrderCancelled(
    event: StateTypedEvent<OrderState, OrderCancelled>
): List<CommandRequest<ReleaseReservation>> = event.state.products().map { productId ->
    ReleaseReservation(event.ref.id).toCommandRequest(productId)
}
```

- **声明规则：** 仅限 `@Saga`，至少包含两个显式事件类型的函数（`StateTypedEvent<S, E>` 或 `E`，不支持 `StateEvent<S>`），且源聚合、状态类型、`start` 与 `@Retry` 预算一致。合并后的订阅名为 `<processor>.<subscription>`（如 `OrderProcessSaga.stock`），各成员仍保留各自的 `@Name`、确定性执行 ID、回执路由与 `handled` 等待跳。
- **分发与停放：** 同一提交内的事件按序触发匹配成员，全部完成后统一派发命令；不匹配的提交仍在读状态前跳过。整个组共用一份重试预算与异常台账条目（`OrderProcessSaga.stock`）。
- **其他保序方式：** 也可在单个函数中监听共同的密封事件父类型、改为由前置命令的已提交事件或 `@OnCommitted` 回执触发下一步，或对“前置条件尚未就绪”的拒绝不调用 `accept` 让停放重试在前置落库后自动成功。

<details>
<summary>共享订阅的滚动升级与迁移规则</summary>

- **新建共享订阅（兼容变更）：** 将已有的独立处理函数合入基线中尚不存在的共享订阅，`checkWowManifest` 视为兼容变更。新订阅在无自身检查点（且未配置 `start` 覆盖）时，会自动从各成员原有检查点的最低位置起步，并在分区启动与停放扫描（`wow.subscription.parked.scan-interval`）时接管成员原名下的停放条目；重跑区间由确定性请求 ID 自动去重。
- **合入已运行的共享订阅（破坏性变更）：** 目标共享订阅会从其自身检查点继续前进，导致两检查点之间的提交被跳过（可通过 `GET /wow/ops/subscriptions` 查看位置）。需等追平并停掉旧版本节点后发布，并通过主版本或 `-Pwow.manifest.allowBreaking` 记录。
- **从共享订阅移出成员（破坏性变更）：** 滚动升级期间，旧版本节点会把独立成员的停放条目接管进共享订阅，切回新节点后又不含该成员导致丢失处理。需先停掉旧版本节点再上线，并显式记录破坏性变更。

</details>

## 感知命令成功 {#learn-that-a-command-succeeded}

派生命令默认不向 Saga 返回结果。按业务场景选择以下模式：

1. **订阅目标聚合的事件（推荐）：** 直接监听目标提交的业务事件（本上下文日志或对端发布的事件流，见[发布与消费事件流](./published-streams)）：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

```kotlin
@OnEvent
fun onPaymentSucceeded(
    event: StateTypedEvent<PaymentState, PaymentSucceeded>
): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
```

2. **设置补偿超时：** 若目标结果可能迟迟不来，通过定时命令预约补偿并在成功时取消——放在同一个处理函数（或共享订阅）中，防止取消跑在预约之前：

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.api.client.toCommandRequest
import me.ahoo.wow.api.subscribe.schedule

private const val STOCK_DEADLINE = "stock-deadline"

@OnEvent
@Sends(derives = [ReserveStock::class], schedules = [CancelOrder::class])
fun onStockValidation(
    event: StateTypedEvent<OrderState, StockValidation>,
    context: SagaContext,
): List<CommandRequest<ReserveStock>> = when (event.event) {
    OrderAwaitingValidation -> {
        context.schedule(STOCK_DEADLINE, ScheduleRule.after(10.minutes), CancelOrder("No stock in time."), event.ref.id)
        event.state.quantities().map { (productId, quantity) ->
            ReserveStock(event.ref.id, quantity).toCommandRequest(productId)
        }
    }
    OrderStockConfirmed -> {
        context.cancelSchedule(STOCK_DEADLINE, event.ref)
        emptyList()
    }
}
```

### 按需订阅提交回执 {#act-on-a-command-s-success}

当目标事件流未向你发布，或即便是 `Decision.NoOp` / 重复提交也需要确认时，声明接收 `CommandReceipt.Committed<C>` 的 `@OnCommitted` 函数：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#committed -->

```kotlin
/** A product the inventory reserved confirms it on the order that asked for it. */
@OnCommitted
fun onReserveCommitted(
    committed: CommandReceipt.Committed<ReserveStock>
): CommandRequest<ConfirmOrderStock> =
    ConfirmOrderStock(committed.ref.id).toCommandRequest(committed.source.id)
```

首次处理时，只有声明了 `@OnCommitted` 的命令类才会请求提交回执，对其他命令零额外开销；日志 Saga 在重试停放版本时，也会为该停放版本派生的命令请求提交回执，以便在目标提交后结清待回执的重试状态。跨上下文回执经 `wow.<sender>.receipts` 返回，携带 `source`、`ref` 与结果元数据（不含目标状态）。在 `@OnCommitted` 或 `@OnRejected` 内部派生的命令不会再请求提交回执。

## 处理业务拒绝 {#handle-a-rejection}

派生命令的已证实拒绝（`COMMITTED`/`HANDLED` 或 `wow.command.request-voided`）属于正常业务结果，不会被重试。使用接收 `CommandReceipt.Rejected<C>` 的 `@OnRejected` 函数执行补偿（停留在 `ACCEPTED` 的未证实准入拒绝，如授权拒绝或无法定位目标，按 `wow.command.unknown` 重试并停放而不触发补偿）：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#rejected -->

```kotlin
/** A product the inventory cannot reserve cancels the order that asked for it. */
@OnRejected
fun onReserveRejected(rejected: CommandReceipt.Rejected<ReserveStock>): CommandRequest<CancelOrder> =
    CancelOrder("${rejected.ref.id} cannot be reserved: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

- **至少一次投递：** 运行时至少一次将每个拒绝交由处理器处理（重试或重启后遇到旧回执副本时会再次执行）；派生命令保持确定性 ID 自动去重，其他副作用须保证幂等。
- **绝不静默丢弃：** 与 9.x 不同，任何没有 `@OnRejected` 承接的拒绝都会**立即停放源聚合**（无论是本上下文还是跨上下文通过 `wow.<sender>.receipts` 返回的拒绝）。因此凡是有 Saga 向外部上下文发命令的服务，都需要配置回执主题（[Kafka](../operate/kafka#creating-topics)）。
- **显式接受无需补偿的拒绝码：** 调用 `rejected.accept(code, …)` 确认预期内无需补偿的错误码（以 `INFO` 级别记录在 `wow.saga.rejection` 日志器下）；未列出的错误码仍会立即停放源聚合：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#release-rejected -->

```kotlin
/**
 * A release the inventory rejects for a product it has no stock of needs no compensation: that product reserved
 * nothing either, so the handler accepts that code and derives nothing. Any other code is one it does not expect:
 * the order parks at once, its reason naming the code, as without a handler.
 */
@OnRejected
fun onReleaseRejected(rejected: CommandReceipt.Rejected<ReleaseReservation>) =
    rejected.accept(FrameworkCodes.AGGREGATE_NOT_FOUND)
```

- **通配与补偿边界：** `CommandReceipt.Rejected<*>` / `Committed<*>` 可捕获所有命令。请勿在未调用 `rejected.accept(...)` 时直接返回 `Unit`，以免静默吞掉意外拒绝。补偿命令本身不再二次补偿：若 `@OnRejected` 或 `@OnCommitted` 派生的命令再次被拒，聚合会被停放（跨上下文回执标记为不可恢复）。多步补偿应由前一步补偿提交的事件在 `@OnEvent` 中驱动。

## 同步调用其他上下文 {#call-another-context-synchronously}

当对端在线是前置条件，且 Saga 需要立刻拿到提交结果（例如获取订单服务生成的订单号）时，使用 `context.call`（`import me.ahoo.wow.api.subscribe.call`）：

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSaga.kt#call -->

```kotlin
@OnEvent
@Sends(calls = [SubmitOrder::class])
suspend fun onBasketCheckedOut(event: StateTypedEvent<BasketState, BasketCheckedOut>, context: SagaContext) {
    val checkedOut = event.event
    context.call(SubmitOrder(checkedOut.items.map { OrderItem(it.productId, it.unitPrice, it.quantity) }))
}
```

- 必须在 `@Sends(calls = [...])` 中声明同步调用的命令类（本上下文命令与系统命令只能派生，不可同步调用）。
- `context.call` 通过对端内部端口调用（[配置 HTTP 对端](./calling-services#configure-a-peer-over-http)），携带确定性请求 ID 并等待提交完成，重试仍返回同一个已创建聚合。
- 已证实拒绝（`COMMITTED`/`HANDLED` 或 `wow.command.request-voided`）会抛出 `CommandRejectedException`（若函数不捕获，则交由 `@OnRejected` 处理或直接停放；注意无 ID 创建在准入拒绝时会原子作废请求 ID，若未声明 `@OnRejected` 且因错误校验停放，需跳过该停放事件恢复，如需支持停放后修复重试请为创建命令指定确定性聚合 ID）；停留在 `ACCEPTED` 的未证实准入拒绝（如授权拒绝、`CommandTransformer` `RejectedException`、转换后校验拒绝或分片作业拒绝）与网络/服务端故障抛出 `WowProblemException`，按处理函数预算自动重试（[重试与幂等参考](../reference/retry-and-idempotency)）。

## 预约定时命令 {#schedule-a-command}

使用 `context.schedule(key, rule, command, id)` 与 `context.cancelSchedule(key, target)`（`import me.ahoo.wow.api.subscribe.schedule`），并在 `@Sends(schedules = [...])` 声明目标命令类。定时操作会在函数返回的命令之后按调用顺序发送。对已删除聚合取消定时是安全的空操作；对不存在或已删除聚合设置定时则会触发拒绝并路由至 `@OnRejected`（无处理函数则停放）。聚合自身也可在 `DecideScope` 中直接预约定时（[定时命令](./scheduling)）。

## 订阅起点 {#where-a-saga-starts}

- **本上下文事件日志：** 无检查点时默认从**末尾**开始，避免上线新 Saga 时把历史事件全部重发一遍。
- **其他上下文发布的事件流：** 默认采用 `JOIN` 策略——本服务首次接入该流时从**开头**读起，已接入该流的服务新增处理函数时从**末尾**读起。
- 可通过 `@OnEvent(start = ...)` 或 `wow.subscriptions.[<context>.<processor.function>].start` 显式覆盖。

## 测试 {#test-it}

使用 `sagaSpec` 无需启动服务即可验证派生命令、确定性（`expectDeterministic()`）、拒绝、回执与同步调用（[测试领域代码](./testing#sagas)）。

## 下一步 {#next}

- [发布与消费事件流](./published-streams)——在 Saga 中消费其他限界上下文的事件。
- [失败与重试](./failures)——定制重试预算与处置停放聚合。
- [重试与幂等参考](../reference/retry-and-idempotency)——完整的请求 ID 推导与分层重试矩阵。
