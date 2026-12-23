---
title: 等待结果
description: 发出命令后调用方可以等待什么、为什么默认等待快照，以及等待怎样跟随一串跨上下文的命令。
---

# 等待结果

发出一条命令，和知道它带来了什么，是两回事。一条命令可以被准入、被提交，然后被任意多个订阅处理，其中一些还在别的上下文里。本页说明调用方可以等待什么、默认等待什么，以及等待是怎样实现的。

## 三个阶段 {#three-stages}

| 阶段 | 已经发生了什么 |
| --- | --- |
| `accepted` | 命令通过了准入。只有写进了 Kafka 命令主题，它才是持久的。 |
| `committed` | 命令的事件已追加到日志，或者命令没有追加就有了结论：拒绝、无变化或重复。 |
| `handled(subscription)` | 某个指定的订阅已处理了这次提交。这个订阅可以在另一个上下文里。 |

`snapshot` 是 `handled(wow.snapshot)` 的简写：内置的快照订阅 `wow.snapshot` 已经把这次提交写入聚合自己的快照存储。`queryable` 是 `handled(wow.queryable)` 的简写：聚合的快照查询所读的存储已经包含这次提交；查询读另一个存储时是它的副本（[Elasticsearch](../operate/elasticsearch#reading-your-own-write)），否则是它自己的存储，与 `snapshot` 同时到达。`handled(snapshot)` 指的是名为 `snapshot` 的应用订阅。订阅的种类（投影、Saga 或反应器）来自 Manifest，所以不需要各自的阶段。

阶段在线上一律写成小写，和 Wow 放到线上的所有取值一样：`Wow-Wait` 请求头里、结果的 `hop.stage` 里、TypeScript 客户端的 `WaitPlan` 里都是如此。Kotlin 里它们是 `Stage.ACCEPTED`、`Stage.COMMITTED` 和 `Stage.HANDLED`，用 `Hop.accepted()`、`Hop.committed()`、`Hop.handled(subscription)`、`Hop.snapshot()` 和 `Hop.queryable()` 构建跳。请求头里的关键字不区分大小写；JSON 里的阶段只按小写读取，新版本写入方加的阶段读作未知，而不是拒绝。

## 默认等待快照 {#the-default-is-the-snapshot}

没有指定等待的命令，等待 `snapshot`；发往[其他服务](#to-another-service)的，等待 `committed`。等待 `snapshot` 的命令返回时，快照里已经是这次提交的版本，所以调用方接下来发的查询能看到自己写的东西。这正是多数调用方想要的：表单保存后展示刚保存的记录，测试发出命令后读取状态。提交在报告时已经持久。在 PostgreSQL 上，上下文的日志和全部快照都在同一个存储时，它的快照立即可见，但要等下一次等待刷盘的提交才持久，最多几百毫秒：PostgreSQL 恰在那时崩溃，会丢掉最后一个持久的检查点之后的快照，快照订阅随后把它们重新写入。分在多个存储上的上下文，每个快照都持久地写入。

默认值有一点代价：回答在快照订阅处理完这次提交之后才到，而不是紧接着追加。快照订阅落后时，默认的等待会超时；这时结果会说明命令已达到 `committed`，调用方因此知道事实已经提交。快照订阅停放了这个聚合时，等待立即以 `wow.subscription.parked` 失败。关闭了快照的聚合没有快照阶段，它的默认等待是 `committed`。只有默认值会这样退回：对这样的聚合显式要求 `snapshot`，会在准入时被拒绝。

快照查询读另一个存储上的副本的聚合，`snapshot` 到不了副本：调用方紧接着重新加载的列表可能还不包含这次提交。这样的调用方等待 `queryable`，它在副本包含这次提交后结束，比 `snapshot` 晚。唯一的快照存储是 Elasticsearch 的聚合，`snapshot` 与 `queryable` 是同一个等待，在索引包含这次提交时结束：这时按 ID 读取已有它，列表则只有在那个存储设 `refresh: wait-for` 时才有（[Elasticsearch](../operate/elasticsearch#only-snapshot-store)）。

需要得少的调用方可以等待 `committed` 或 `accepted`；需要得多的可以指定更后面的阶段，或者一条等待链。

### 发往其他服务 {#to-another-service}

一个服务经命令主题、或向内部端口（命令客户端的 service 模式，即默认模式）发往另一个服务的命令，只跟到它的提交为止。没有指定等待的，在 `committed` 返回，所以调用方接下来发的查询可能还看不到这次写入：按结果返回的版本读聚合的状态（[写后即可查](./read-models#reading-your-own-writes)）。计划越过提交的，即含有 `handled` 跳（`snapshot` 与 `queryable` 也是）或另一个上下文的跳，在发送之前就以 `wow.wait.invalid` 拒绝。公开路由，即客户端调用的、以及服务在 user 模式下调用的，每种计划都跟到底（[调用其他服务](../guide/calling-services#how-far-a-wait-goes)）。

## 等待一条链 {#waiting-for-a-chain}

等待计划是由跳组成的链。每一跳是一个阶段，带一个上下文，`handled` 还要带一个订阅。例如：订单已提交，然后支付上下文的 Saga 已处理它，再然后那个 Saga 发出的命令已在库存上下文里提交。

在 HTTP 上，等待链是一个请求头：`Wow-Wait: committed > handled(payment/PaymentSaga.onOrderSubmitted) > committed(inventory)`，配合 `Wow-Wait-Timeout: 10s`。不带上下文的跳在命令自己的上下文里；`handled(context/subscription)` 用 `/` 隔开上下文，因为订阅名（`Processor.function`）里有点号。链上的命令通过根命令的 ID 关联起来，所以每一跳都能认出属于这次等待的命令。

在 Kotlin 里，等待计划串起上下文的 `<Context>Contract.Wait` 里的跳点，它生成在上下文的 api 模块中：上下文的每个阶段一个，契约列出的每个处理提交的订阅一个（Saga 只处理拒绝的 `@OnRejected` 处理器没有：它处理的拒绝已结束了等待），所以不必手写任何订阅的名字（[api 模块的契约代码](../guide/generated-code#the-contract-code-of-the-api-module)）。订单服务的测试这样等它的 Saga 和快照：

<!-- sample: examples/eshop/ordering/ordering-server/src/test/kotlin/me/ahoo/wow/example/eshop/ordering/server/OrderingServerTest.kt#wait-plan -->

```kotlin
/** A submission's plan to its chain's end: the order-process saga set the order awaiting its validation. */
val TO_VALIDATION: WaitPlan = WaitPlan.of(
    EshopOrderingContract.Wait.ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED,
    EshopOrderingContract.Wait.SNAPSHOT,
)
```

Saga 跳点之后的快照，是 Saga 的命令所去往的上下文的快照，因为其后的跳点作用于那些命令，而跳点的上下文是写明的，不是推断的：`OrderProcessSaga.onOrderSubmitted` 把 `AwaitStockValidation` 发给订单自己，所以它后面跟 `EshopOrderingContract.Wait.SNAPSHOT`；`OrderProcessSaga.onOrderAwaitingValidation` 把 `ReserveStock` 发给库存，所以它的计划是 `WaitPlan.of(EshopOrderingContract.Wait.ORDER_PROCESS_SAGA__ON_ORDER_AWAITING_VALIDATION, EshopInventoryContract.Wait.SNAPSHOT)`。上下文写错的快照跳点会在准入时被拒绝（见下）。

等待链的规则：

- **只有 Saga 那一跳后面才能接别的跳。** 它后面的跳适用于这个 Saga 为这次提交发出的命令。投影或反应器那一跳是链的终点。
- **Saga 那一跳在它发出的每条命令都达到下一跳时完成。** Saga 的信号列出它派生的命令；它一条都没发时，这一跳立即完成。
- **提前结束的链会明说。** 如果 Saga 处理了这次提交却什么也没发（例如支付被拒），而计划在它后面还有跳，等待就在这里结束。最终结果停在实际到达的最后一跳，带着它真实的状态，标记 `chainEnded`，并把没有到达的跳列为 `pending`。它不会被报告成计划终点的成功。
- **任何地方失败都立即结束等待。** 任意一跳被拒绝或停放时，等待者立刻得到失败及其原因，而不是等到超时。上下文的命令主题送来的命令，如果被挡在命令入口停放的同一聚合的更早命令之后，也是如此：它在 `committed` 跳被回答为 `wow.subscription.parked`，说明它没有执行，会在被停放的命令重试或跳过后执行；以同一请求 ID 再次发送是安全的。
- **等待链在准入时检查。** 计划对照节点已知的 Manifest 检查：据此无效的计划在命令运行之前就被拒绝，而不是到超时才发现。节点不知道其 Manifest 的上下文里的跳，默认放行（`wow.wait.unknown-contexts: allow`），在链到达的地方检查；那里没有时，等待会超时。一个计划默认最多 16 跳。

调用方接受 `text/event-stream` 时，边缘每到达一跳就发送这一跳的结果，最后一跳之后关闭流。否则它返回最后一跳的结果，或者第一个失败。

## 超时 {#timeouts}

除非请求指定了别的超时，等待在 10 秒后超时。服务给每个超时设上限，默认一分钟。

超时只说明等待者不再等了，不表示命令失败。结果报告 `wow.wait.timeout`，以及已到达的最后一跳，所以调用方知道链停在了哪里：在 `committed` 之后超时的命令，已经提交了。截止时间随命令沿链传递，过了截止时间，任何一跳都不再发信号。

## 重复 {#duplicates}

重复的请求早已提交，它后面的阶段可能早就发生过，信号也早已发出。计划在 `committed` 之后只剩一跳、且是同一上下文里的订阅时，节点检查它的检查点和停放的聚合：检查点已越过这次提交、又没有停放这个聚合的订阅，就是已经处理过。更长的链，或另一个上下文里的跳，没法这样检查；这时结果停在 `committed` 并标记为重复，由调用方决定怎么办。

## 等待怎样实现 {#how-a-wait-works}

等待是一种观察，不是让系统正确的一部分：信号丢了，等待者超时，事实不受影响。所以信号是尽力而为的：低延迟发送，只在暂时失败时于等待期限内重发，从不存储。计划中指名的成功的 HANDLED 跳带着命令的决策函数放入的结果，而这些结果只随提交一起到达。这一跳的信号先到时，它会为等提交被暂留，最多一秒，且不超过截止时间。失败或被拒的 HANDLED 跳不会被暂留——它会立即结束等待——因此只在提交先于结算到达时携带提交结果。提交的信号可能丢失：发送方在队列已满、持续失败或源节点拒收时会丢弃它；拥有者无法得知自己追加的结果时也不会发送。这时，一秒一到，这一跳就按已到达回答，不带这些结果。

```mermaid
sequenceDiagram
    autonumber
    participant Caller as 调用方
    participant A as 上下文 A，发起节点
    participant B as 上下文 B，订阅或命令
    Caller->>A: 命令，等待计划：committed(A) > handled(B/…)
    A->>A: 登记等待：ID、本服务与节点 ID、剩余的跳、截止时间
    A-->>B: 发布的事件流或命令主题，带着等待上下文
    B->>A: 信号，直接发往发起节点
    A-->>Caller: 链已完成
```

- **等待在命令发出之前登记。** 后面一跳的信号可能比前面一跳的先到，例如派生命令先提交了，Saga 自己那一跳才报告。发起节点保留提前到达的信号，按链的顺序重放。
- **等待上下文随消息传递。** 它是传输段。命令主题上的命令在等待止于 `committed` 时也带着它；日志条目和发布的事件流的信封只在等待越过 `committed` 时才带。领域代码永远看不到它。
- **信号直接发往发起节点。** 等待上下文只写明那个节点的服务名和节点 ID，从不携带内部地址。发信号的节点在自己这一侧把 `(service, node)` 解析为内部 `host:port`（同一服务内从活着的租约成员解析，跨服务经对端发现与 `GET /wow/internal/members` 解析），所以任何服务里的一跳都能一步到达发起节点，不经负载均衡，也不经转发。只是暂时失败的请求（节点启动或被替换时拒绝连接或回答 503），连接失败时会失效缓存地址，并在等待期限内以短暂退避重发；节点收到同一信号两次只会采纳一次。节点已经不在了或无法解析时，调用方的连接也随之断开，信号就丢弃。
- **信号不拖慢处理函数。** 订阅在处理完一个条目之后发信号，不在它的检查点和失败处理之内。
- **信号留在内部。** 信号端点只在内部端口上，绝不在公开端口上：如果信号能从外部到达，任何人都能伪造任意命令的结果。只让平台自己的 Pod 访问内部端口的网络策略是它的边界，它接受系统里任何声明了自己（`Wow-Service`）的服务发来的信号。见[身份、租户与访问](./identity#the-internal-port)。
