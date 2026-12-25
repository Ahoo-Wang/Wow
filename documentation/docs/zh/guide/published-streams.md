---
title: 发布与消费事件流
description: 配置聚合向其他上下文发布的内容，并在 Saga、投影或反应器中使用对端的事件类与状态视图消费发布的事件流。
outline: deep
---

# 发布与消费事件流

跨限界上下文共享领域事实，无需手写消息 DTO、序列化胶水或 Kafka 消费循环。每个聚合默认发布受契约守护的 Kafka 事件流，对端的 Saga、投影或反应器可以像消费本地事件一样直接订阅——使用上游强类型事件类和生成的 `<State>View`，自动具备检查点管理、按聚合停放与 `@Sensitive` 脱敏能力。本页以发布 eShop 订单流并在支付上下文中消费为例进行说明。（与其他跨上下文通信方式的对比见[上下文之间](../concepts/cross-context)。）

## 上下文发布什么 {#what-a-context-publishes}

每个聚合默认发布状态事件：每次提交向主题 `wow.<context>.<aggregate>.state` 写入一条 Kafka 记录，包含本次事件与提交后的状态，并在 Manifest 的 `published` 中列出。可通过 `@AggregateRoot` 按聚合定制：

| 设置 | 效果 |
| --- | --- |
| `published = false` | 不发布该聚合 |
| `publishState = false` | 仅发布事件而不携带状态体（适用于超大状态；服务自己的[数仓](../operate/clickhouse)仍保存完整状态） |
| `topic = "…"` | 自定义 Kafka 主题名 |

订单上下文按默认配置将订单流发布到 `wow.eshop-ordering.order.state`。发布的事件流属于上下文的公开契约——删除或更改已发布事件或状态的字段类型会被 Manifest 兼容检查判定为破坏性变更（[兼容性规则](../reference/compatibility-rules)）。发布事件流依赖 Kafka（[Kafka](../operate/kafka)）。

## 读取另一个上下文的事件流 {#read-another-context-s-stream}

处理函数直接接收上游 `*-api` 模块中的事件类和生成的视图类。服务根据上游契约自动匹配所属聚合（若上游有两个聚合共用同一事件类，用 `@OnEvent(aggregates = [<Context>Contract.<Aggregate>.QUALIFIED_NAME])` 显式指明）：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-stream -->

```kotlin
@OnEvent
fun onOrderStockConfirmed(
    event: StateTypedEvent<OrderStateView, OrderStockConfirmed>
): CommandRequest<RequestPayment> =
    RequestPayment(event.ref.id, event.state.totalAmount).toCommandRequest(event.ref.id)
```

- **事件类：** `OrderStockConfirmed` 来自订单的 `*-api` 模块。支付的领域模块通过 `implementation(wow.contract(project(":eshop-ordering-api")))` 引入契约以获得生成的 `OrderStateView`；支付服务会自动发现 `META-INF/wow/contract.json`，无需额外配置。
- **生成的状态视图（`<State>View`）：** 上游 `*-api` 模块为每个发布状态的聚合生成视图类。允许 `null` 或上游既未要求必填又未声明默认值的字段为可空；`writeOnly` 属性不进入视图（所有属性均为 `writeOnly` 的类会生成无字段且彼此相等的空类，见[Manifest](./manifest)）。API 类型（`OrderItem`、`OrderStatus`）直接引用，领域内部类型复制为嵌套类，自由结构 JSON 映射为 `ObjectNode`/`JsonNode`。视图自动忽略未知多余字段，因此上游新增字段不会破坏下游。当 `publishState = false` 时不生成视图，处理函数必须将状态声明为可空（非空状态会导致启动失败）。状态不支持升级函数——若上游新主版本新增了必填字段，旧记录会在读取 `event.state` 的强类型处理函数处永久停放；如需兼容历史原始 JSON，请改用 `StateEvent<*>`。
- **访问属性：** 每条发布记录的 `access` 携带提交后的聚合访问属性（含所有者与空间，未盖章时为 `null`），无论是否发布状态均有携带。处理函数的 `StateEvent` 参数不暴露该字段。
- **聚合与处理器类型：** `aggregates` 中的条目必须属于同一上下文（`context.aggregate`）。Saga、投影和反应器以完全相同的方式消费发布流。

## 订阅方没有类的事件 {#events-the-subscriber-has-no-class-for}

处理函数如何面对未知事件类型或修订号不匹配，取决于参数签名：

- **全流处理函数（`StateEvent<S>`）：** 事件修订号与契约一致时解码为 API 类，否则作为原始 `PublishedEvent`（含 `name`、`revision` 与 JSON `body`）传入——不会升级旧修订，适合有意处理任意修订号的场景。
- **强类型处理函数（`StateTypedEvent<S, E>`）：** 仅针对匹配 `E` 的事件调用（`E` 必须是具体的 API 事件类或由 API 事件类组成的 `sealed` 类型，未密封接口/抽象类会在编译期被拒绝）。早于契约修订号的记录会先在副本上通过事件类伴生对象中的升级函数自动升级（[事件演进](./event-evolution#upgrade-the-older-records)）——注意：上游写在领域模块里的升级函数仅作用于其自身日志，不随 API 契约传递。
- **无法读取的修订号：** 若记录包含更新的修订号，或低于类升级函数可达范围的旧修订号，处理会在调用函数前失败：订阅重试后停放该聚合，并在停放条目中记录事件名、实际修订号、契约修订号与类可读取的最早修订号（[故障处理](./failures)）。其他聚合不受影响，继续推进。

上游提升事件修订号（并在事件类伴生对象提供升级函数）时的发布与回放策略：

- **先升订阅方（零停放升级）：** 先部署新契约订阅方，再部署上游。订阅方通过升级函数读取旧记录、直接读取新记录，全程无停放；若订阅方回滚至旧契约，仅新修订记录会被停放，待恢复后重试即可。
- **先升上游：** 新修订记录会在旧版订阅方安全停放，只要主题仍保留这些停放记录就不会丢失数据；若超出保留期被清理，重试会失败且条目只能跳过，因此请按订阅方可能等待的时长设置主题保留期（[读取其他上下文的事件流](../operate/kafka#reading-other-contexts-streams)）。
- **从主题开头重建：** 强类型处理函数从头读取时会按序自动升级旧记录；早于最早升级函数的记录会停放（可引入更早升级函数重试、跳过条目或改用 `StateEvent<S>`）。10.0 中传输 Sink 不提供按当前修订号重新发布历史的机制。
- **生成的非 JVM 消费者：** TypeScript 及基于 Manifest 生成的 JVM 客户端不含升级函数，仅读取当前契约修订号。
- **重命名事件（`@Alias`）：** 升级到新契约的订阅方可同时读取旧名与新名的当前修订记录，并升级可达的旧修订记录（[事件演进](./event-evolution#rename-a-command-or-an-event)）。请在上游重命名前先升级订阅方契约；仍停留在旧契约的订阅方会将新名记录视为未知事件跳过。若同一聚合的两个事件以当前名或别名认领了同一名称，或处理函数声明了契约中不存在的事件类，节点将拒绝启动。

## 从哪里开始 {#where-it-starts}

订阅其他上下文事件流且尚无检查点时，起始位点由处理器类型决定：

- **投影**默认从主题开头（`BEGINNING`）开始，以保留的历史数据补齐读模型（[Kafka](../operate/kafka#reading-other-contexts-streams)）。
- **Saga 与反应器**默认采用 `JOIN`（按分区判定）：若本服务尚无其他订阅读取过该主题，则从开头读取；若已有订阅读取过，则新增处理函数从末尾开始，避免对很久以前的历史事件重复触发副作用。后续扩容新增的分区一律从开头读取（[订阅](../concepts/subscriptions)）。

可通过 `@OnEvent(start = OnEvent.Start.BEGINNING)` / `END` 固定起点，或在运行时通过 `wow.subscriptions.[<context>.<processor.function>].start` 覆盖（支持 `beginning`、`end` 或 ISO-8601 时刻：按各分区偏移顺序从第一条写入时间不早于该时刻的记录起读，首次定位时扫描保留记录并跳过无法解码的记录）。

Wow 将偏移量保存在自身检查点存储中而非 Kafka 消费组，并持久化最后完成记录的 Broker Leader Epoch；若重启或追赶时遇到更低的 Leader Epoch，读取会被拒绝并持续重试，直到运维清理受影响的检查点（[Kafka](../operate/kafka#reading-other-contexts-streams)）。

## 从 9.x 导入的历史 {#history-imported-from-9x}

从 9.x 迁移的服务同样会发布 `migrate-data` 导入的历史，便于对端投影重建读模型。迁移切换点及之前的记录带有 `imported` 标记（[状态事件](../reference/protocols#state-event)）：Saga 与反应器自动跳过这些记录（9.x 已处理过），而投影与外部消费者照常处理。

## 回应上游 {#answer-the-upstream}

响应对端事件的 Saga 通常会向对端发回命令——例如支付网关批准后，支付服务向订单服务发送付款命令：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

```kotlin
@OnEvent
fun onPaymentSucceeded(
    event: StateTypedEvent<PaymentState, PaymentSucceeded>
): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
```

`toCommandRequest(id)` 根据订单 `*-api` 契约定位目标聚合，并将 `PayOrder` 发往 `wow.eshop-ordering.commands`。若订单拒绝付款，拒绝会以回执形式回调 Saga 的 `@OnRejected` 处理函数：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-rejected -->

```kotlin
/** An order that refuses its payment has the payment refunded. */
@OnRejected
fun onPayRejected(rejected: CommandReceipt.Rejected<PayOrder>): CommandRequest<RefundPayment> =
    RefundPayment("The order ${rejected.ref.id} refused the payment: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

派生命令、回执与拒绝处理的完整指南见[编写 Saga](./sagas)。

## 敏感值 {#sensitive-values}

上游传输 Sink 在写入 Kafka 前即对状态和事件体中的 `@Sensitive` 值完成脱敏，确保敏感数据不会泄漏到共享主题（所属服务自身的订阅读取本地事件日志，仍获取提交时的原始值）。所有 `CONFIDENTIAL` 值以及未声明揭示的 `DISPLAY` 值均会被脱敏，且仅输出符合生成 schema 的属性（封闭对象中未声明属性及 schema 不匹配的形态——如包装类的 value class、`@JsonValue` 成员或接口类型字段——会被略去并记录一次 `WARN`；经脱敏改写的记录会从解析后的 JSON 树重新写出，遵循标准十进制格式与重复键后者覆盖语义）。完整的 schema 遍历与脱敏规则见[脱敏与可见性](../reference/masking-and-visibility)与[Schema 与序列化](../reference/schema-and-serialization)。

- **读者获取的内容：** 符合 schema 描述的字段、保持不变的 schema 指纹，以及替换敏感值的脱敏字符串（注意：若契约中的值类型在构造时校验格式，可能会拒绝脱敏后的字符串）。
- **在流上揭示 `DISPLAY` 值：** 当下游确实需要原始 `DISPLAY` 值（如发短信用的手机号）时，可在聚合上标注 `@AggregateRoot(revealsDisplay = true)`；`CONFIDENTIAL` 值始终保持脱敏。Manifest 的 `published` 与对端契约都会记录此声明，因此后续关闭属于破坏性变更。若已发布状态和事件不含 `DISPLAY` 字段，构建会拒绝该声明；未发布的聚合则在编译期被拒绝。
- **与揭示读取的区别：** 决定权在上游发布方而非读方；主题的**所有**读者（含外部消费者）都会拿到原始值，安全边界依赖主题 ACL 且不记录逐次读取审计；原始值会在主题保留期内持续留存。
- **总开关与升级前记录：** 关闭 `wow.query.sensitivity.display-shared` 会强制对揭示流中的 `DISPLAY` 值脱敏（与禁止对端揭示读取一致）。升级前已写入主题的历史记录保留原字节不变（[升级部署](../operate/upgrades#sensitive-values-on-a-published-stream)）。

### 滚动升级期间 {#during-a-rolling-upgrade}

由于聚合所在分区的归属节点负责发布记录，滚动升级期间旧版本节点常会发布新版本节点提交的事件，此时旧节点按自身已知修订号的 schema 裁剪并脱敏：

- **新增属性与不匹配形态：** 新版本未提升修订号即新增的属性（含 `@Sensitive` 字段）以及不符合旧 schema JSON 种类的值，会被旧节点略去，状态与 `schemaFingerprint` 也据此计算（[状态事件](../reference/protocols#state-event)），直至最后一个旧节点下线。
- **未知修订号与新标 `@Sensitive`：** 旧节点拒绝发布未知修订号的事件，重试并停放聚合直至新节点接管——这正是 `checkWowManifest` 要求为已发布事件新增 `@Sensitive` 字段时必须提升修订号的原因（[事件演进](./event-evolution#changes-that-need-nothing)）。对旧 schema 已存在的字段新标 `@Sensitive` 属于破坏性变更，旧节点在退场前仍会按旧 schema 输出原始值。
- **定时调度的命令（`wow.schedule.ScheduleSet`）：** 命令没有修订号，各节点发布时均按自身命令 schema 裁剪 `command`（与轨迹和事件查询一致）。旧节点会略去新版本给定时命令新增的属性（无需修订号），而定时器最终仍按调度时的完整命令投递。

全链路滚动升级脱敏边界见[脱敏与可见性](../reference/masking-and-visibility)。

## 外部消费者 {#external-consumers}

非 Wow 系统直接消费同一套 Kafka 主题。每条记录均为按聚合分区的信封结构，保证单聚合内严格有序（[线上协议](../reference/protocols#kafka-envelope)）。

当调用方的等待链延续至另一上下文的订阅时，若未超时且下一跳指向其他上下文（或未指定上下文），记录会携带等待发起方的 `(service, node)`——绝不暴露内部 `host:port` 地址。平台内读者通过服务发现与 `GET /wow/internal/members` 解析内部端口，外部消费者完全看不到内部网络拓扑（[保护部署](../operate/security#published-topics)）。

## 测试 {#test-it}

在单元测试中，可使用测试 DSL 的 `stateEvent` 辅助函数结合上游 API 的事件类与状态视图向处理函数投递上游提交：见[测试领域代码](./testing#sagas)。
