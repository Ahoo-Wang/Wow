---
title: 发布与消费事件流
description: 选择聚合向其他上下文发布什么，并在 Saga、投影或反应器中用对端自己的事件类读取另一个上下文发布的事件流。
outline: deep
---

# 发布与消费事件流

上下文通过发布它的聚合的事件流，分享它内部发生的事情。其他上下文像读自己的事件流一样读它们：处理函数指明聚合，接收对端的事件类，并在自己的检查点里记录位置。本页发布 ordering 的订单，并在 payment 上下文中读取它。它与上下文之间其他通信方式的比较，见[上下文之间](../concepts/cross-context)。

## 上下文发布什么 {#what-a-context-publishes}

每个聚合默认发布它的状态事件：每次提交一条记录，带着这次提交的事件和提交之后的状态。Manifest 把它们列为上下文的 `published` 事件流，上下文的 Kafka Sink 把它们写入主题 `wow.<context>.<aggregate>.state`。`@AggregateRoot` 可以按聚合改变这一点：

| 设置 | 效果 |
| --- | --- |
| `published = false` | 不发布这个聚合 |
| `publishState = false` | 发布它的事件，但不带状态，用于状态太大不便发送的情况。服务自己的[数仓](../operate/clickhouse)里仍有状态 |
| `topic = "…"` | 另一个主题名 |

ordering 原样发布它的订单，主题是 `wow.eshop-ordering.order.state`。发布的事件流是上下文契约的一部分：它的事件和状态的字段就是对端读取的东西，Manifest 的兼容检查把删除字段或改变字段类型视为破坏性变更。

发布需要 Kafka：主题和信封见 [Kafka](../operate/kafka)。

## 读取另一个上下文的事件流 {#read-another-context-s-stream}

处理函数接收那个上下文 api 模块里的事件类和状态视图。服务的 Manifest 根据那个上下文的契约找出所属聚合；两个聚合共有的事件用 `@OnEvent(aggregates = [<Context>Contract.<Aggregate>.QUALIFIED_NAME])` 指明：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-stream -->

```kotlin
@OnEvent
fun onOrderStockConfirmed(
    event: StateTypedEvent<OrderStateView, OrderStockConfirmed>
): CommandRequest<RequestPayment> =
    RequestPayment(event.ref.id, event.state.totalAmount).toCommandRequest(event.ref.id)
```

- **事件类。** `OrderStockConfirmed` 是 ordering api 中的类。payment 的领域模块为生成的 `OrderStateView` 索取 ordering api 的契约，`implementation(wow.contract(project(":eshop-ordering-api")))`；payment 的服务无需写一行就能找到 ordering 的契约（`META-INF/wow/contract.json`）。
- **状态。** `OrderStateView` 由 ordering api 根据契约生成：事件流带状态的每个聚合一个视图，名字是状态类名加 `View`。它包含状态的字段：类型接受 `null`，或 ordering 既不要求、也没有声明默认值的字段可空，其余不可空。只写属性（schema 中的 `writeOnly`，状态的 schema 只在声明的 schema 标记它时才有，见 [Manifest 指南](./manifest)）不是视图的字段，也不是视图所复制的类的字段，因为任何读取都不会答出它，任何事件流也不携带它。所有属性都是只写属性的类生成为没有字段的普通类，它的所有实例彼此相等；只有只写属性的状态也保留视图，就是这样一个普通类。api 里的类（`OrderItem`、`OrderStatus`）直接引用；ordering 领域内部的类型复制成视图里的嵌套类；自由结构的内容是 `ObjectNode`（任意值是 `JsonNode`）。视图里没有的字段会被忽略，所以 ordering 增加字段不会破坏读者。上游发布时不带状态（`publishState = false`）时，api 不为它生成视图，处理函数把状态声明为可空：对没有状态的事件流使用不可空的状态，节点启动时会失败。状态不像事件那样有升级函数：记录带着发布时的样子。上游后来的主版本要求了新字段之后，新视图读不了此前的记录，读取它们的 `event.state` 的处理函数会一直停放；`StateEvent<*>` 读得了它们，它的状态是记录里的 JSON。
- **访问属性。** 每条发布记录的 `access` 是提交之后聚合的访问属性（属主与空间也在其中），即上游随事件流发布的访问属性，带不带状态都有；事件流未盖章时为 `null`。处理函数拿到的 `StateEvent` 不带它。
- **聚合。** `aggregates` 中的所有聚合属于同一个上下文，写作 `context.aggregate`。
- **种类。** Saga、投影和反应器以同样的方式读取发布的事件流。

## 订阅方没有类的事件 {#events-the-subscriber-has-no-class-for}

接收 `StateTypedEvent<S, E>` 的处理函数，只会为是 `E` 的事件被调用。接收整个 `StateEvent<S>` 的处理函数，在事件的修订号就是 api 契约声明的那个修订号时，拿到的是 api 的类；否则拿到的是一个 `PublishedEvent`：它的 `name`（`eshop-ordering.order.OrderShipped`）、`revision` 和 JSON `body`。所以接收整个事件流的处理函数能读到上游发布的每个修订号，对 api 没有类的事件体，由它自行决定怎样处理。

接收 `StateTypedEvent<S, E>` 的处理函数不会越过它读不了的 `E`。记录里该事件的修订号早于 api 契约声明的修订号时，按事件的类自己在伴生对象里带着的升级函数读取（[事件演进](./event-evolution#upgrade-the-older-records)）：编译器为处理函数接收的每个类绑定它们，密封的 `E` 的每个具体子类也在内；处理函数被调用之前，记录的一份副本先被升级，与上游读自己的日志相同。升级函数从它们不间断能到达的最早修订号起随类而来：上游写在领域模块里的升级函数只升级它自己的日志，低于它的记录不被读取。`E` 必须是事件的类，或由 api 事件类组成的密封类型：未密封的接口或抽象类在构建时就被拒绝。

记录里有该处理函数接收的事件、而其修订号是它读不了的修订号（更新的，或类的升级函数到达不了的较早修订号）时，处理失败：订阅先重试，然后把聚合挂起，挂起的条目写明这个事件、记录里的修订号、契约的修订号以及该类能读的最早修订号（[故障](./failures)）。这在每次提交、调用处理函数之前判定，所以一次提交要么整个处理，要么都不处理。被挂起的聚合会让它之后的提交在这个订阅里都等着，直到重试或跳过；其他聚合照常进行。所以上游提高某个事件的修订号、并把升级函数写在事件的类上时：

- **先部署换上新契约的订阅方**，再部署上游。订阅方按类的升级函数读取较早修订号的记录，新修订号的记录直接按类读取：什么都不挂起。回滚到较早契约的订阅方会在新修订号的记录处挂起，等它重新拿到新契约、重试这些条目时再处理。
- **先部署上游**，再部署换上其新契约的订阅方，然后重试挂起的条目：新修订号的记录会一直挂起，直到订阅方拿到新契约。只要主题仍保留着挂起的记录，就不会丢失什么；一旦保留策略把它们删除，重试就会失败，条目只能跳过，所以要按订阅方可能等待的时间规划主题保留期（[读取其他上下文的事件流](../operate/kafka#reading-other-contexts-streams)）。在此期间订阅一直等待。
- **在新契约上从主题开头读取的类型化处理函数**（新的订阅方，或重建的投影）按顺序把每条较早的记录经升级函数读取。低于类的升级函数能到达的最早修订号的记录会挂起：换上其类带着从那个修订号起的升级函数的契约并重试；或者跳过这个条目，订阅就不带那次提交继续；或者用接收整个事件流的处理函数读取这个事件。10.0 中没有什么会把事件流的历史按当前修订号重新发布：传输 Sink 没有代数，这与 ClickHouse 和 Elasticsearch 的 Sink 不同。
- **接收整个事件流的处理函数**能接收每个修订号，旧的以 `PublishedEvent` 到来，不经升级：这是有意读取任意修订号的方式。

由 Manifest 生成的消费者（TypeScript 客户端或生成的 JVM 客户端）没有类，也没有升级函数：它只读当前修订号。只有依赖上游 api 模块的 JVM 消费者能读较早的修订号。

上游用 `@Alias` 改名的事件，以旧名字出现在它自己聚合的事件流上时，按同样的方式读取。主题里留着旧名字下的记录：改名之前发布的，以及上游较早代码的节点在升级之前发布的。这样的记录在修订号就是契约的修订号时是 api 的类。修订号不同时，它与修订号不同的当前名字的记录一样：对接收整个事件流的处理函数，它是旧名字的 `PublishedEvent`；对事件类的处理函数，类的升级函数能到达的较早修订号会被升级后按类读取，否则聚合会被挂起。所以要在上游给事件改名之前换上上游的新契约。这样事件类的处理函数会收到它在契约修订号下的每条记录，无论用的是哪个名字（[事件演进](./event-evolution#rename-a-command-or-an-event)）。仍在较早契约上的订阅方不认识新名字，会把这些记录当作它没有类的事件而越过。一个聚合的两个事件以名字或旧名字认领同一个名字时，无论在类路径上的契约里还是在服务自己的 Manifest 里，节点都不会启动，并指出这两个事件。

处理函数接收的事件类，若类路径上的契约没有声明，节点不会启动。

## 从哪里开始 {#where-it-starts}

订阅另一个上下文事件流、还没有检查点的订阅，按它的种类开始：

- **投影**从主题的开头开始，用之前发布的内容填满它的读模型，能追到主题仍保留的最早一条（[Kafka](../operate/kafka#reading-other-contexts-streams)）。
- **Saga 或反应器的处理函数**从它的服务加入这条流的地方开始。服务里还没有别的订阅读过这个主题时，就是开头，所以之后才加入的服务仍能拿到之前发布的内容。已经有订阅读过时，就是末尾，所以给已在读这条流的服务后来新增的处理函数，不会再对它的历史采取行动：新的 Saga 处理函数不会为服务很久以前读过的事件发送命令。这是按分区判断的；主题后来增加的分区，不论起点是什么，都从它的开头读起（[订阅](../concepts/subscriptions)）。Manifest 把这种起点写作 `JOIN`。

`@OnEvent(start = OnEvent.Start.BEGINNING)` 或 `END` 固定它，宿主的 `wow.subscriptions.[<context>.<processor.function>].start` 覆盖两者，取值为 `beginning`、`end` 或一个时刻。时刻让订阅从每个分区中按偏移量顺序第一个写入时间不早于它的记录开始，此后的每条记录都会处理，无论其写入时间；没有这样的记录时从末尾开始。它在分区上的首次启动会从保留的第一条记录起读取来找到这条记录，跳过无法解码的记录。有了第一个检查点之后，它就从那里继续。

服务读取主题时不使用 Kafka 消费组：偏移量保存在它自己的检查点存储里，与它其他订阅的位置放在一起。每个主题检查点还会记录最后一条已完成记录的 broker leader epoch；如果重启或追赶时遇到 leader epoch 低于已持久化 epoch 的记录，读取会被拒绝并持续重试，直到运维清除受影响的检查点（[Kafka](../operate/kafka#reading-other-contexts-streams)）。

## 从 9.x 导入的历史 {#history-imported-from-9x}

从 9.x 迁移过来的服务也会发布 `migrate-data` 导入到它日志里的历史，让对端的投影能用它构建读模型。导入记下的切换点及之前的每条记录都标为导入的（[状态事件](../reference/protocols#state-event)里的 `imported`）。Saga 或反应器像跳过它不处理的事件一样跳过这样的记录，因为 9.x 已经对它采取过行动；投影以及任何读取这个主题的系统都会处理它。从未迁移过的服务不会发布带这个标记的记录。

## 回应上游 {#answer-the-upstream}

对对端事件作出反应的 Saga，常常用一条发往那个对端的命令来回应：支付网关批准付款后，payment 为订单付款。

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

```kotlin
@OnEvent
fun onPaymentSucceeded(
    event: StateTypedEvent<PaymentState, PaymentSucceeded>
): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
```

`body.toCommandRequest(id)` 从 ordering api 的契约找到 ordering 的订单，命令发往 ordering 的命令主题 `wow.eshop-ordering.commands`。拒绝以回执的形式返回到 Saga 的 `@OnRejected` 处理函数：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-rejected -->

```kotlin
/** An order that refuses its payment has the payment refunded. */
@OnRejected
fun onPayRejected(rejected: CommandReceipt.Rejected<PayOrder>): CommandRequest<RefundPayment> =
    RefundPayment("The order ${rejected.ref.id} refused the payment: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

派生命令、回执和拒绝的完整说明，见[编写 Saga](./sagas)。

## 敏感值 {#sensitive-values}

发布的记录里，状态和各事件体中的 [`@Sensitive`](./queries#where-masking-stops) 值都按读取时的方式脱敏：每个 `CONFIDENTIAL` 值，以及每个 `DISPLAY` 值，除非订单声明这个事件流揭示它们。订单的 transport sink 在写记录时脱敏。所以订单状态里的密码哈希或手机号既不会到达支付的处理函数，也不会到达主题的任何其他读者，主题里也不保存它。订单自己的订阅读它的日志，拿到的是提交时的值。

记录只带 schema 描述的内容，与读取的应答一样：封闭对象里 schema 没有声明的属性，以及 JSON 种类不是 schema 所允许的值，都会被略去（[脱敏止步之处](./queries#where-masking-stops)）。所以 Wow 的 JSON 写法与生成的 schema 不符的值，比如包着类的值类、`@JsonValue` 成员、以接口持有的值，无论里面是什么，任何节点都不会发布；节点对每个这样的路径记一行 WARN 日志，只记一次。没有任何内容被略去、其 schema 也不遮盖任何值的记录，按编解码器的文本逐字节发出。被掩码改动的记录，或其 schema 遮盖某个值的记录，从解析后的树写出：值不变，数字写成十进制数的记号（`1.0E20` 写成 `1.0E+20`，`1.2345678E7` 写成 `12345678`，`-0.0` 写成 `0.0`），写了两次的键取最后一个值。

- **读者拿到什么：** schema 描述的字段和不变的 schema 指纹，每个敏感值换成了掩码。掩码仍是字符串，但契约里在构造时校验内容的值类型可能拒绝它。
- **揭示 `DISPLAY` 值的事件流：** 对端需要原值时，比如支付要给这个手机号发短信，订单在聚合上声明 `@AggregateRoot(revealsDisplay = true)`。它的 `CONFIDENTIAL` 值仍然脱敏。Manifest 的 `published` 和对端契约都带着这个声明，消费者由此知道它拿到的是什么；以后关掉它是契约的破坏性变更。发布的状态和事件里没有 `DISPLAY` 值的聚合，构建会拒绝这个声明；没有发布的聚合，编译器会拒绝。
- **它与揭示读取的不同：**
  - 说出这个词的是订单，不是读方；
  - 主题的每个读者都拿到原值，外部消费者也一样：边界是主题的 ACL，对它的读取没有审计；
  - 这些值在主题的保留期内一直留在主题里。
- **订单的开关：** 关掉 `wow.query.sensitivity.display-shared` 时，声明为揭示的事件流照样遮盖它的 `DISPLAY` 值，就像它拒绝对端的揭示读取一样。
- **升级之前发布的记录：** 保留写入时的每个值（[升级部署](../operate/upgrades#sensitive-values-on-a-published-stream)）。

### 滚动升级期间 {#during-a-rolling-upgrade}

聚合所在分区的属主节点写它的记录，新版本滚动发布期间，这个节点同样常常是旧代码的节点。它在它所知的修订号下发布新节点的事件，与它自己的读取应答一样：只带它自己的 schema 描述的内容，在它自己的 schema 标记的地方脱敏。所以新版本不升修订号给事件增加的每个属性，包括 `@Sensitive` 的属性，以及新版本按旧 schema 不允许的 JSON 种类写出的每个值，旧节点都会略去；在最后一个旧节点停下之前，消费者只能从新节点的记录里拿到它们。这种记录里的状态也是略过它们算出的，它的 `schemaFingerprint` 写明是哪些（[状态事件](../reference/protocols#state-event)）。旧节点不发布它不认识的修订号的事件：它会重试这个条目并停泊这个聚合，直到新节点接管，所以 `checkWowManifest` 要求给发布的事件流中的事件增加 `@Sensitive` 值时升修订号（[事件演进](./event-evolution#changes-that-need-nothing)）。新版本新标记为 `@Sensitive`、而旧 schema 已经声明的字段，旧节点按它们的 schema 发布，schema 什么都没说就是原值：这是这项检查的破坏性改变，基线记录它只是为了接受这一点，直到最后一个旧节点停下。

定时的命令也这样裁剪。`wow.schedule.ScheduleSet` 的 `command` 由下达定时的节点序列化，而命令没有修订号。所以每个节点发布它时，只带自己的该命令类型的 schema 描述的内容，与轨迹和事件查询的应答一样。新版本给定时的命令增加的每个属性，包括 `@Sensitive` 的属性，旧节点都会略去，这不需要修订号。定时器发出的命令仍是定时时的样子。

## 外部消费者 {#external-consumers}

不是 Wow 服务的系统读取同样的主题。每条记录都是一个以聚合为键的信封，所以一个聚合的记录保持顺序：见[线上协议](../reference/protocols#kafka-envelope)。

调用方的等待在另一个上下文的订阅处继续时，记录会携带它，好让那个订阅在读这个事件流时应答它：等待只指明它开始时的服务名和节点 ID，从不携带内部 `host:port` 地址。发布方节点在等待没有过截止时间、并且下一跳是另一个上下文的订阅或者没有指明上下文时，让记录携带它；它不读那个上下文的契约去判断那个订阅读不读这个事件流。平台内的读者通过服务发现与 `GET /wow/internal/members` 把 `(service, node)` 解析到发起节点的内部端口，因此外部读者永远看不到内部地址（[保护部署](../operate/security#published-topics)）。

## 测试 {#test-it}

测试用测试 DSL 的 `stateEvent`，以 api 的事件类和状态视图构建一次上游聚合的提交，交给处理函数：见[测试领域代码](./testing#sagas)。
