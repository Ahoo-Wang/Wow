---
title: 失败与重试
description: 单聚合异常停放让健康业务流量不受毒丸消息阻塞——配置 @Retry 预算、异常分类、脱敏 FailureDescriber 与幂等重试测试。
outline: deep
---

# 失败与重试

传统消息消费者遇到一条“毒丸”消息时往往陷入两难：要么阻塞整个分区拖垮全部用户，要么丢进死信队列破坏单个实体的顺序一致性。Wow 用**单聚合停放**同时解决了两个问题：当 Saga、投影或反应器耗尽重试预算后，**仅把出错的那一个聚合停放进失败台账**，同一分区内其余所有聚合照常流动。

本页介绍如何配置重试预算、自定义异常分类、查看脱敏后的失败记录以及编写重试测试。机制原理见[订阅、失败与重放](../concepts/subscriptions#failures-park-one-aggregate)，完整的全链路分层重试矩阵见[重试与幂等参考](../reference/retry-and-idempotency)。

## 处理函数抛异常后会发生什么 {#what-happens-when-a-handler-throws}

1. **实时重试：** 运行时在重试预算内自动重试——默认共 `5` 次（首次等待 `100 ms`，`2×` 退避，上限 `5 s`），并受原地重试总时长上限 `max-in-place-duration` 约束（默认 `5 分钟`，设为 `0` 表示不限）；单次超时默认 `5 分钟`（设为 `0` 表示不限），且已开始运行的尝试始终会执行完毕，因此卡死的处理函数一次超时即停放（约 5.5 分钟），临近上限才开始的尝试也会跑完再停放（默认最坏约 5–10 分钟）。若单次执行超过 `stalled-after`（默认 `1 分钟`），节点健康检查会将该分区标为卡顿（可通过 `wow.subscriptions.[<context>.<name>].stalled-after` 调大，见[故障排查](../operate/troubleshooting#a-subscription-is-stalled-in-a-partition)）。
2. **停放单个聚合：** 重试耗尽后，Wow 将订阅名、聚合标识、停滞版本和脱敏后的原因写入失败台账。*仅该聚合*的后续事件排队等待，其余聚合不受任何影响。
3. **长周期自动重试：** 可恢复的停放聚合默认自动重试 `10` 次（首次等待 `3 分钟`，每次翻倍，总计约两天）。不可恢复的异常跳过自动重试，直接等待人工介入。
4. **人工重试或跳过：** 运维人员修复根因后，在 [Ops 控制台](../operate/ops-console)选择**重试**（从停滞版本起按序重放）或**跳过**（越过被阻塞的事件继续处理后续事件）。

::: tip 业务拒绝不是异常崩溃
Saga 派生命令的已证实拒绝（位于 `COMMITTED`/`HANDLED` 阶段，或 `wow.command.request-voided`，含 `context.call` 未捕获的 `CommandRejectedException`）绝不重试，而是直接路由到 `@OnRejected`（[处理业务拒绝](./sagas#handle-a-rejection)）；若未声明处理函数，则立即停放源聚合。停留在 `ACCEPTED` 的未证实准入拒绝（如权限拒绝、`CommandTransformer` 拒绝或转换后校验拒绝、分片作业拒绝或无法定位目标）按 `wow.command.unknown` 在预算内重试后停放，防止 `@OnRejected` 误撤销在途或已提交的尝试。当准入校验拒绝一条**无 ID 创建命令**（未指定聚合 ID）时，Wow 会原子作废其确定性请求 ID（`wow.command.request-voided`），防止更早的在途尝试在之后提交；若该命令未声明 `@OnRejected` 并因错误校验规则停放，修复校验规则后直接重试该停放事件仍会返回 `wow.command.request-voided`——恢复方式为**跳过**该停放事件（必要时另行补发），或在需要支持停放后由运维修复重放时为创建命令显式指定确定性聚合 ID。在投影或反应器中，`CommandRejectedException` 按普通处理失败重试并停放。
:::

## 为处理函数配置专属预算 {#give-a-handler-its-own-budget}

在处理器类或具体函数上使用 `@Retry`（函数上的配置按字段覆盖类上的配置）：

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

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `maxAttempts` | 总尝试次数（`≥ 1`） | `5` |
| `initialBackoff` | 首次失败后的等待时间 | `100ms` |
| `multiplier` | 退避倍数（`≥ 1`） | `2.0` |
| `maxBackoff` | 重试间隔上限 | `5s` |
| `timeout` | 单次执行超时（`0` 表示不限制） | `5m` |
| `unrecoverable` | 立即停放、不重试的异常类型 | 空 |
| `recoverable` | 按预算重试的异常类型（即使分类器可能暂停分区） | 空 |
| `systemic` | 代表下游不可用的系统性异常，触发暂停整个分区而非逐个停放聚合 | 空 |

时长支持 Kotlin 写法（`500ms`、`1m 30s`）或 ISO-8601（`PT10S`）。

**编写超时与并发处理时的关键注意点：**
- **用 `context.invocationKey` 保证副作用幂等：** 超时或中断时，远端调用可能已经成功，重试必须可安全重入。
- **确保 `timeout` 高于底层传输与存储超时**（Kafka 发送约 `3 分钟`，存储调用 `30 秒`，对端调用 `35 秒`），除非该函数只调快速外部接口——否则中间件故障会被误判为单聚合超时停放。
- **坚持结构化并发（`coroutineScope { async { … }.await() }`）：** 非结构化协程可能丢失异常、拒绝或定时操作。对于运行在虚拟线程上的 `@Blocking` 函数，避免不可中断锁或基于 `FileChannel` 的嵌入式数据库（中断会关闭所有调用方共享的通道）。

无需重新打包，可在 `application.yaml` 中按订阅覆盖 `@Retry`（拼错订阅键会在启动时立即报错；定时任务需配置在 `wow.schedules.<job>.retry.*` 下）：

```yaml
wow:
  subscription:
    retry:
      max-attempts: 5
  subscriptions:
    "[eshop-ordering.ShipmentNotifier.onOrderShipped]":
      retry:
        max-attempts: 8
        multiplier: 3
        timeout: 20s
```

## 异常如何分类 {#how-a-failure-is-classified}

每次抛出异常后，Wow 会先分类再决定是否扣减次数或停放：

| 类别 | 典型场景 | 运行时动作 |
| --- | --- | --- |
| **不可恢复（Unrecoverable）** | 列入 `@Retry(unrecoverable)`、`UnrecoverableHandlingException`、存储/Broker 永久拒绝（如消息过大）、未声明的 `@Sends` 命令 | 立即停放，跳过自动长周期重试（仅人工处理） |
| **可恢复（Recoverable）** | 大多数业务/瞬态异常、单次 `timeout`、版本缺口、记录无法反序列化 | 在 `@Retry` 预算内重试，耗尽后停放该聚合 |
| **系统性（Systemic）** | 列入 `@Retry(systemic)`、存储/Broker 宕机或鉴权失败、被 PostgreSQL 按语句超时或锁超时取消的存储调用（查询超出自身预算，或函数自己的 JDBC 语句被取消，仍属可恢复），或分区内 `10 秒`内连续 `3` 个聚合失败且无成功（`wow.subscription.systemic.*`） | **暂停整个分区**并低频探测（`1 s → 30 s`）直到恢复——没有任何聚合成功的真正公共故障期间不消耗任何聚合预算、不产生批量停放；若其他聚合不断恢复分区而某条目持续报系统性失败，其自身尝试与封顶停顿份额达到 `max-in-place-duration` 后停放 |
| **背压（Backpressure）** | `429 wow.command.busy`、等待超时、查询舱壁满载 | 按 `100 ms → 10 s`（含抖动与 `Retry-After`）重试，不扣减函数尝试次数；每次拒绝将实时处理或停放重试各自的并发减半；连续 20 次仍被拒（`wow.subscription.backpressure.max-attempts`）或累计耗时/等待达到 `max-in-place-duration` 后停放 |

**分类优先级：** 框架自身不变量优先（因此把 `IllegalStateException` 或 `IllegalArgumentException` 写入 `@Retry` 不会误判缺失 `@Sends`、版本缺口、不连续历史，或滚动升级期间的未知事件与更高修订版本解码失败；聚合自身的框架失败，包括返回 `wow.aggregate.history-incomplete` 的读取与命令，均保持可恢复且不暂停分区） → 函数 `@Retry` 列表（更具体的子类优先，平局按 `recoverable` 优先于 `systemic`） → 应用自定义 `FailureClassifier` Bean → 后端/客户端模块分类器 → 内置 SPI 规则 → 默认 `Recoverable`。此外，若 Saga 派生的命令遭遇存储永久拒绝（例如事件流超过 MongoDB 的 16 MiB 文档上限），在 Saga 所在本机执行时会直接暴露该拒绝原因并立即停放聚合；若跨节点转发，底层原因不会跨节点传递，而是返回可恢复的 `wow.command.failed`，在预算内重试后停放。

::: tip 外部长时宕机建议显式标为 `systemic`
由 3 个聚合失败推断出的分区暂停会在 `wow.subscription.systemic.max-inferred-pause`（默认 `1 分钟`）后自动结束，避免代码缺陷永久卡死整个分区。如果下游接口可能宕机超过 1 分钟，请将其超时/断连异常列入 `@Retry(systemic = [...])` 或注册 `FailureClassifier` Bean，让分区在下游恢复前始终干净暂停。
:::

## 停放的聚合 {#parked-aggregates}

失败台账保存在服务自身的存储中，与检查点紧邻。可在 `wow.subscription.parked.*` 或 `wow.subscriptions.[<context>.<processor.function>].parked.*` 下配置长周期重试：

| 配置项 | 含义 | 默认值 |
| --- | --- | --- |
| `max-retries` | 可恢复停放聚合的自动重试次数（`0` 为关闭） | `10` |
| `initial-backoff` | 首次长周期重试前的等待时间（之后逐次翻倍） | `3 min` |
| `claim-ttl` | 单次停放重试的租约持有时长 | `2 min` |

运维人员可在 [Ops 服务与控制台](../operate/ops-console)统一查看所有服务的停放条目（并可配置 Webhook 告警）。同一控制台也展示仅由人工处置的系统停放项：停放定时器（`wow.timers.sends`）、访问遍历跳过项（`wow.access.walk`）、快照重写失败项（默认存储为 `wow.snapshot.rewrite`，非默认快照存储为 `wow.snapshot.rewrite:<store>`），以及无 Kafka 命令主题、仅等待 `accepted` 在节点有界重试后仍失败的命令（`wow.commands.accepted`，`skipOnly`，不保存命令体也不阻塞后续命令或订阅；失败台账存储不可达期间在有界内存内缓存并将 `executor` 健康标为 `DEGRADED`，直到写入完成，一旦溢出则保持 `DEGRADED` 直到重启）。

修复根因后触发**重试**时，Wow 会以有界内存分页（日志 512 条/页、状态主题 512 版本重排窗口）从停滞版本按序重放，且不消耗自动重试次数；选择**跳过**则在订阅确认后丢弃被滞留的事件并继续消费后续事件。

### 状态主题漏投某个版本 {#version-gap}

消费其他上下文 Kafka 状态主题的订阅会在内存中记住每个分区最近 4,096 个聚合的最新版本。若收到的版本号*高于*期望的下一个版本，Wow 会立即停放该聚合（`wow.subscription.version-gap`），不白白消耗处理重试次数：

```text
me.ahoo.wow.runtime.subscription.VersionGapException: 'wow.subscription.version-gap' an earlier version of the aggregate
  was not delivered wait and a late record resolves it in order or retry by hand to accept the gap and go on from the next
  version or skip to drop what it holds
```

- **等待：** 自动重试会在 512 版本重排窗口内重新扫描，迟到的记录到达后会按序处理并自动解停。
- **人工重试：** 当确认缺失版本永久丢失（如发布方曾人工跳过）时，手动重试会接受缺口并从下一个可用版本继续。
- **跳过：** 丢弃当前积压的所有记录，直接继续处理新事件。

### 停放记录会保存什么 {#what-a-parked-aggregate-records}

停放原因会流出服务（经运维接口、控制台与 Webhook），因此 **Wow 绝不直接复制可能泄露隐私或密钥（如卡号、唯一键）的原始异常消息**，而是只记录 `<异常类名>: <结构化描述>` 及最多三层 cause：

```text
me.ahoo.wow.kernel.UnreadableEventException: event 'shop.order.Placed' revision 1 not readable;
  caused by tools.jackson.databind.exc.MismatchedInputException: cannot read 'quantity' as int
```

结构化描述仅来自三处：
1. **`FailureDescriber` Bean**（内置支持 Jackson、JDBC、MongoDB、Kafka、ClickHouse；你可为自定义客户端异常注册 Spring Bean，用结构化 `FailureDescription` 输出字段而非自由文本）。
2. **面向调用方的安全消息**（`WowProblemException` 与业务拒绝，不得包含敏感值）。
3. **仅类名**：其余应用异常只记录类名（其消息保留在节点本地日志中）。

分区暂停的原因（运维路由与观察者所见）按同样方式生成，绝不取自异常消息。

**节点日志里有什么：** 没有描述器认识的异常（如处理函数或 `@Upgrade` 自己抛出的异常）完整写入日志，含消息。描述器认识的异常——驱动、客户端或编解码器抛出的，无论是它本身、某层原因还是被抑制的异常——消息可能引用出错的值，因此日志只写上述原因，并保留全部类名、堆栈、原因链与被抑制的异常，但不写任何一条消息，包装它的异常的消息也不写。命令的失败由内置描述器和类路径上各模块的描述器判定；你自己注册的 `FailureDescriber` Bean 作用于订阅、命令摄入、定时器与重建。

因此，对于需要运维一眼区分的应用异常，应定义语义清晰的专用异常类，而不是直接抛出带消息的 `IllegalStateException`：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentGateway.kt#unreachable -->

```kotlin
/**
 * The payment gateway could not be reached: a technical failure, which a retry may get past. A parked payment's reason
 * records a failure of the application's own by its class name alone, never its message, which names the payment; so
 * the class says what failed, and the message stays in the node's log.
 */
class PaymentGatewayUnreachableException(message: String) : IllegalStateException(message)
```

## 命令如何重试 {#how-a-command-is-retried}

除事件处理函数外，命令本身在每一层也有幂等重试保护——HTTP 调用方（`Wow-Request-Id`）、`CommandClient`（`wow.peer.retry.*`）、内核乐观并发冲突重试（最多 3 次，随后返回 `409 wow.command.contended`）、Saga、定时器（`wow.timers.max-attempts`）与 Kafka 命令入口。由于每次重试都携带同一请求 ID，目标聚合至多执行一次（对于经 `CommandTransformer` 处理的命令，同命令类型且请求指定同一聚合或均未指定聚合时，无论请求体指向何目标，重复请求均按幂等重复返回而非 `409 wow.command.request-id-reused`，见[在转换器中拒绝](./rejections#reject-in-a-transformer)）。

完整的跨层重试表、未知结果恢复（`503 wow.command.unknown`）与重复检测规则，请参阅[重试与幂等参考](../reference/retry-and-idempotency)。

## 测试 {#test-it}

在 `reactorSpec`、`projectionSpec` 或 `sagaSpec` 中使用 `expectRetried()`、`expectParked(attempt)` 与 `whenRedelivered()`，无需真正等待退避时间即可验证异常分类与重试幂等性：

<!-- sample: examples/eshop/ordering/ordering-domain/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/ShipmentNotifierTest.kt#test -->

```kotlin
@Test
fun `a failed notification should be asked for again with the same key`() = reactorSpec(handlers) {
    val order = paid()
    failures += IllegalStateException("The mail service is down.")
    whenEvent(OrderShipped, by = ShipOrder::class) {
        // Within the notifier's own budget, the runtime asks again.
        expectRetried().assert().isInstanceOf(IllegalStateException::class.java)
    }
    // The retry hands the same commit again: the same key, so the mail service sends it once.
    whenRedelivered()
    sent.single().third.assert()
        .isEqualTo("${order.ref.type.context}.ShipmentNotifier.onOrderShipped:${order.ref}@3:0")
}
```
