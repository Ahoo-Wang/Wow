---
title: 从其他系统导入
description: 通过声明 `@OccurredAt` 的创建命令将非 Wow 系统的历史数据导入服务，保留原始创建时间与导入时间，保障安全重跑。
outline: deep
---

# 从其他系统导入

从旧系统迁移数据时，传统做法往往左右为难：直接写数据库会绕过领域规则，而走正常接口又会把所有历史创建时间覆盖成导入当下的时刻。Wow 允许你通过普通的创建命令导入历史记录——既能在快照、查询和数据集里原样保留每条记录的 `@OccurredAt` 原始时间，又完整经过参数校验、唯一键与访问控制，并通过确定性请求 ID 确保随时安全重跑。

三年前在旧商城下的订单，导入后依然应当是一笔三年前的订单：它的 `firstEventTime` 就是当年的下单时间而非导入时间，无需在旁边维护第二个重复的时间字段。本页以订单为例展示完整写法。

> 从 Wow 9.x 迁移不需要这种方式，其事件历史应由 `migrate-data` 直接转换（见[从 9.x 迁移](../migrate/)）。

## 编写导入命令 {#write-the-import-command}

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/OccurredAtSpecTest.kt#command -->

```kotlin
@CreateAggregate
@InternalCommand
data class ImportOrder(
    @AggregateId val legacyId: String,
    @OccurredAt val placedAt: Long,
    val importedAt: Long,
)

data class OrderImported(val importedAt: Long)
```

| 注解或字段 | 作用 |
| --- | --- |
| `@CreateAggregate` | 只有创建聚合的命令才能声明发生时间。对同一订单重复导入会在读取时间之前直接返回 `wow.aggregate.exists` |
| `@InternalCommand` | 仅允许平台内部调用（[只在内部受理的命令](./aggregates#keep-a-command-internal)）。若在公开路由上允许声明时间，任意调用方都能伪造聚合创建时间 |
| 源主键上的 `@AggregateId` | 直接复用源系统主键作为聚合 ID，确保每次运行导入都指向同一个聚合（[在命令体中指明聚合](./aggregates#name-the-aggregate-in-the-body)） |
| `@OccurredAt` | 承载源系统创建时间的属性，单位为纪元毫秒，类型为 `Long` 或 `Long?`（为 `null` 时表示不声明） |
| `importedAt` | 记录订单进入 Wow 的时间，详见[留下导入时间](#keep-when-it-was-imported) |
| 独立事件 `OrderImported` | 让监听新订单事件（如 `OrderSubmitted`）的 Saga 或反应器不会把历史订单误当成新订单，避免给三年前的订单发确认邮件 |

编译器与 Manifest 生成器会在构建阶段校验这项声明：

- **编译器校验**：每条命令至多声明一个 `@OccurredAt` 属性，类型必须为 `Long` 或 `Long?`（不能是 `Instant`），访问级别可为公开或 internal，且只能标注在创建聚合的命令上。
- **序列化校验**：如果类加载后按 Jackson 规则，节点转发的命令体与 Wow 的 JSON 都不会写出该属性（例如访问器上有 `@JsonIgnore`，或在 `@JsonIgnoreProperties` 中被忽略），Manifest 生成会失败并指明该命令——因为转发需要携带存储或只写的时间，而计算属性会在各节点重新计算。若某存储属性仅由 Wow 的 JSON 写出但类本身无法反序列化（`@JsonIgnoreProperties(allowGetters = true)`），同样会失败：转发给分区所有者节点时命令体会丢失该属性，导致误用所有者节点的当前时钟。
- **Manifest 兼容性**：Manifest 会将其记录为命令的 `occurredAtProperty`。为命令新增 `@OccurredAt` 属于增量变更；移除它或更换承载属性则属于破坏性变更（[Manifest 与兼容](./manifest#the-compatibility-check)）。

## 声明的时间改变了什么 {#what-the-declared-time-changes}

每次提交都有两个时间：业务发生时间（即提交时间 `commitTime`）与实际写入时间。绝大多数情况下二者一致；在导入创建时，内核将声明的 `@OccurredAt` 记为提交时间，将当前时钟记为写入时间：

| 读取发生时间（声明时间） | 读取写入时间 |
| --- | --- |
| 决策函数中的 `scope.now` | `after` 相对定时，以及 cron 规则的首个触发窗口：均从写入时刻起算（[定时命令](./scheduling)） |
| 提交时间，因此包括快照的 `firstEventTime` 以及下次提交前的 `lastEventTime` | 按时间戳起跑的订阅：在该时刻之后写入的导入记录会被消费 |
| 快照查询、事件流查询以及数据集 | 订阅滞后指标 `wow.subscription.lag` |

`at` 绝对定时使用其指定的固定时刻。导入之后的后续命令提交与其他聚合一样，使用系统当前时钟。

如果声明的时间晚于节点当前时钟或早于 Unix 纪元（1970-01-01），内核会返回 `wow.command.invalid`（400）且不写入任何数据；如果值为 `null`，则视为未声明，直接使用当前时钟。

## 留下导入时间 {#keep-when-it-was-imported}

当提交时间被设为历史下单时间后，框架字段中就不再体现导入时刻。因此应在导入事件中显式记录 `importedAt`——它与源系统 ID 或状态一样，都是导入本身的业务事实：

- 由导入程序在命令体中传入，同一批次共用一次时钟读数即可。
- 决策函数将其复制到事件中，演化函数从事件读取并写入状态。
- 该字段记录的是导入程序的时钟；若需审计每次提交落盘的精确时刻，可查看事件头中的 `wow.commit.written-at`。

决策函数不要自行读取系统时钟：`scope.now` 此时就是声明的历史时间，而在决策中直接读系统时钟会导致重试结果不一致，并在不同节点间产生偏差。

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.api.annotation.AggregateRoot

@AggregateRoot
class Order(private val state: OrderState) {
    fun onCommand(command: ImportOrder): OrderImported = OrderImported(command.importedAt)
}

class OrderState {
    var importedAt: Long? = null
        private set

    fun onSourcing(event: OrderImported) {
        importedAt = event.importedAt
    }
}
```

## 发送导入命令 {#send-the-import}

导入程序读取源数据，并以自身的服务调用方身份通过命令客户端逐条发送命令（[调用其他服务](./calling-services)）。在同服务内会走进程内调用；跨服务时则调用内部端口，权限由 `wow.callers.<service>.commands` 控制（[只在内部受理的命令](./aggregates#keep-a-command-internal)）。

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.wait

val importer = commandClient.of(Caller.ofService("order-import"))
val importedAt = System.currentTimeMillis()
for (row in batch) {
    val command = ImportOrder(row.key, row.placedAt, importedAt)
    importer.wait(command) { requestId("import:legacy-shop:${row.key}") }
}
```

- **请求 ID 由源主键派生。** 若导入中途中断，直接从头重跑即可：请求 ID 已提交过的命令会直接返回 `duplicate: true` 而不重复决策，其 `importedAt` 保持首次运行的值（参见[重试与幂等](../reference/retry-and-idempotency)）。
- **绝不绕过框架直写存储。** 每次导入都完整经过网关与内核：校验约束、唯一键、访问属性、操作者记录以及下游订阅都会照常生效；直接向日志或快照表插数据会绕过所有这些保障。
- **所有者取自创建命令。** 归属所有者的聚合默认继承导入程序的作用域，除非导入程序显式在原所有者的作用域中执行（[在另一个作用域中行事](./ownership#act-in-another-scope)）。

## 测试 {#test-it}

聚合规格测试会按导入命令声明的时间执行决策：

<!-- sample: test/test-dsl/src/test/kotlin/me/ahoo/wow/test/OccurredAtSpecTest.kt#spec -->

```kotlin
aggregateSpec(model, id = "legacy-1", start = START) {
    whenCommand(ImportOrder("legacy-1", PLACED, IMPORTED)) {
        expectEventEnvelope<OrderImported> {
            body.assert().isEqualTo(OrderImported(IMPORTED))
            // The commit is at the time the order was placed; the header holds when it was written.
            commitTime.assert().isEqualTo(PLACED)
            headers[EventStreamRecord.WRITTEN_AT].assert().isEqualTo("${START.toEpochMilli()}")
        }
        expectState { importedAt.assert().isEqualTo(IMPORTED) }
    }
}
```

## 历史时间对下游的影响 {#old-times-downstream}

- **投影与数据集**：若需要展示导入的订单，除了监听常规新订单事件外，也应处理 `OrderImported`。
- **导入时设置的定时任务**：使用 `after` 相对定时时，到期时间从导入写入时刻起算，而非从历史下单时间起算。使用 `at` 绝对定时且目标时刻已过时，会立即到期；但如果超过 `wow.timers.expires-after` 阈值，则会在首次尝试时以 `EXPIRED` 取消，不再发送命令。
- **带 TTL 的数仓历史表**（`wow.aggregates.[<context>.<aggregate>].sinks.clickhouse.history.ttl`）：按提交时间计算过期。早于 TTL 的导入记录写入后很快就会从数仓历史表中清除，但事件日志本身永不过期，始终保留。

## 10.0 的限制 {#not-in-10-0}

- **仅创建命令支持声明时间。** 导入聚合之后的后续命令一律使用当前时钟提交。编译器与模型构建阶段都会拒绝在可能或必须命中已存在聚合的命令上使用 `@OccurredAt`。
- **不支持声明创建人。** 导入提交与其他命令一样记录在发送方（即导入程序）名下，因此快照的 `firstOperator` 为导入程序。如果业务需要保留源系统的原始创建人，请将其作为导入事件的业务字段记录。
