---
title: 编写 Saga
description: 从已提交的事件派生命令，处理它们的成功与拒绝，同步调用另一个上下文，以及定时命令，所有请求都是确定的。
outline: deep
---

# 编写 Saga

Saga 把一个聚合的决定变成发往其他聚合的命令：等待校验的订单预留库存，预留确认后确认订单，预留被拒则取消订单。Saga 自己不持有状态。它读取已提交的事件、返回命令，由运行时发送这些命令。本页编写 eShop 的订单流程。Saga 怎样收到它的事件，见[订阅、失败与重放](../concepts/subscriptions)。

## 从事件派生命令 {#derive-commands-from-events}

Saga 是一个标注了 `@Saga` 的类。每个处理函数标注 `@OnEvent`，接收一个已提交的事件，需要时再接收 `SagaContext`，以 `CommandRequest` 的形式返回它派生的命令：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#derive -->

```kotlin
@OnEvent
fun onOrderSubmitted(
    event: StateTypedEvent<OrderState, OrderSubmitted>
): CommandRequest<AwaitStockValidation> = AwaitStockValidation.toCommandRequest(event.ref.id)
```

- **它接收什么。** `StateTypedEvent<S, E>` 对已提交流中的每个事件 `E` 调用一次处理函数，`event` 是那个事件，`state` 是整次提交之后聚合的状态。`StateEvent<S>` 每条流调用一次，带着它全部的 `events`。状态类型 `S` 选出模块所在上下文中以它为状态的聚合。聚合的访问属性是它状态的成员（`@Access`），所以 Saga 从 `state` 读取提交时的访问属性，不必去读可能滞后于提交的快照。
- **它的代价。** 接收 `StateEvent<S>` 的处理函数接收其聚合的每一次提交：每次提交都先解码、读取状态，再交给处理函数。写明事件的处理函数（`E`，需要状态时用 `StateTypedEvent<S, E>`）在提交不含该事件时被跳过，省去这些工作：它的位置照常前进，在它这一跳上的等待立即得到回答。所以处理函数只针对某个事件时，就写明这个事件。运维看到的是：处理函数不接收的提交，没有 `handle <subscription>` span，也没有 `wow.subscription.lag` 样本。
- **它返回什么。** 一个 `CommandRequest`、多个（`List`、任意 `Iterable`、`Sequence`、`Flow`，或 Reactor 的 `Mono`、`Flux`），或者 `null`、空列表或 `Unit` 表示没有命令。运行时把每个请求转成一条确定的命令（见下文）。
- **哪些命令。** 返回类型指明了命令类时（`CommandRequest<ReserveStock>`、它们的列表、一个密封类型），编译器就知道它们。没有指明时，例如 `List<CommandRequest<*>>`，要在 `@Sends(derives = [...])` 里声明它们，这样 Manifest 才会列出它们，等待也才能跟随 Saga 进入它们的上下文；两者都没有的处理函数无法编译。运行时要求处理函数遵守它们：发送一个没有声明的类会使这次处理永久失败，聚合立即停放。
- **它的名字。** 每个处理函数都是一个独立的订阅，名为 `<processor>.<function>`，有自己的检查点，与 Saga 的其他处理函数之间没有任何顺序（[处理函数之间的顺序](#order-between-handlers)）：`OrderProcessSaga.onOrderAwaitingValidation`。函数上的 `@Name("…")` 改用它命名，所以给改名后的函数加上 `@Name("<原来的名字>")`，订阅、它的检查点和执行都保持不变。要把同一个 Saga 里的多个强类型处理函数排进同一条有序订阅而不必合并成一个函数，给它们声明相同的 `@OnEvent(subscription = "…")`（[共享一条有序订阅](#share-one-ordered-subscription)）；`@Name` 仍为各成员自身的名字。处理器的名字、各处理函数的名字以及共享订阅名各自须合乎[每个名字共守的规则](./aggregates)（`[A-Za-z][A-Za-z0-9_-]*`）。
- **它的依赖。** Saga 的构造函数参数，从应用的 Bean 绑定。

## 构建命令 {#build-the-commands}

| 请求 | 派生 |
| --- | --- |
| `body.toCommandRequest(id)` | 一条发往聚合 `id` 的命令，聚合类型是决定 `body` 类的那个类型，在这次提交的租户中 |
| `body.toCommandRequest()` | 一条发往该类型新聚合的创建命令，由目标为它分配 ID；命令体指明了聚合的命令（`@AggregateId`）则发往那个聚合 |
| `body.toCommandRequest(to = ref)` | 一条发往 `ref` 所指聚合的命令，可以是任何类型和租户 |
| `body.toCommandRequest { type(type) }` | 一条发往 `type` 类型新聚合的创建命令，由目标为它分配 ID |

`toCommandRequest` 是每个命令都有的函数，从客户端的包导入：`import me.ahoo.wow.api.client.toCommandRequest`。它的块按 `CommandRequest.Builder` 的名字设置请求的其他字段：`to(ref)`、`type`、`targetTenant`、`targetScope`、`requestId`、`expectedVersion`。`CommandRequest.of`、`CommandRequest.to` 与 builder 造出的是同一个请求。

命令体指明了聚合的命令（[在命令体中指明聚合](./aggregates#name-the-aggregate-in-the-body)）不需要 ID，无论发往本上下文还是另一个上下文：在命令体之外又给出 ID 的请求必须指明同一个聚合，指明另一个聚合，或命令体里的 ID 为空白时，处理函数失败。没有类型的请求从各上下文声明的命令中找出目标的类型：本服务自己的 Manifest，以及每个对端 api jar 携带的契约。类路径上没有任何上下文决定这个类，或者有多个聚合决定它时，处理函数失败；这时给请求指定类型。`targetScope`（`TargetScope.of(tenant, scope)`）或只写 `targetTenant`，把命令发往另一个租户或作用域：不写作用域则保留提交的作用域，ref 的租户（`to(ref)`）也是如此。`expectedVersion` 要求目标处于那个版本。

每条派生命令都是确定的：

- 它的 ID 和请求 ID 来自这次执行（`subscription:ref@version`）和它请求的内容，并以 `wow:` 开头（调用方的请求 ID 都不能以它开头）：它的目标、命令的稳定线上名字（声明了 `@Alias` 时取第一个别名，否则取当前名，或系统名——不用 JVM 类名，所以换包或带着 `@Alias` 改名后 ID 不变）和它的业务键。只向一个目标发一条某类型命令的处理函数不需要键；向同一目标发多条同类型命令的处理函数要给每条一个自己的 `requestId`，即它所涉及的业务键，例如它预留的商品（[见下文](#several-commands-to-one-target)），这样再次处理这次提交时，无论处理函数以什么顺序构建命令，哪怕某次读取的结果顺序变了，都会派生出相同的请求，每个目标对每个请求只决定一次。没有键时处理函数以不可恢复的失败结束并停放，消息会指出处理函数、命令类型与目标。按事件类型逐个处理的处理函数（只接收一个事件的 `@OnEvent`）以事件在原提交中存下的位置区分各次调用（在本上下文日志里计入前面已退役的事件），所以一次调用只向一个目标发一条命令时不需要键，无论流里有多少个这样的事件；键区分的是一次调用里的命令：两次调用用同一个值作键，发出的是两个请求（测试用 `ExecutionSagaContext.derivedId(…, eventIndex = position)` 算出这样的 ID）。类型、目标与命令体都相同的两条命令，用两个键就是两个请求；同一个键再次处理时带了另一个命令体，仍是同一个请求，目标以第一次的提交回答它，与任何重复的请求一样。命令自己的请求 ID 就是这个派生出的 ID，从来不是请求给出的 `requestId`，而且派生 ID 包含正在处理的那次提交：在那里设置的业务键只用来区分同一次处理里的各个请求（对按事件逐个处理的处理函数，是同一次调用里的），不会让两次提交的命令互相去重。
- 它带着派生它的那次提交的操作人、所有者和空间。它创建的聚合属于同一个所有者：购物车结账创建的订单属于购物车的买家。派生命令是受信任的，所以目标的作用域守卫不检查它们：目标错了也不会被拒绝。请在 `sagaSpec` 中测试目标。
- 订阅发送它，不等待任何结果：带 `wait` 或 `timeout` 的请求会让处理函数失败。
- `context.ids.next()` 与 `context.ids.next(type)` 每次处理都生成新的 ID，和节点的生成器一样。派生命令的请求 ID 取自它的目标，包括目标的 ID，所以用生成的 ID 指定目标的命令，每处理一次提交就会是另一个请求、发往另一个聚合。Wow 拒绝这种命令：处理函数返回、调度、取消或调用的命令，若目标的 ID 是它在同一次处理里通过 `context.ids.next` 取出的，处理函数以不可恢复的失败（`IllegalArgumentException`）结束，聚合停放，消息写明该怎么做。用从所处理的内容算出的 ID 指定目标——源聚合的 ID、事件里的业务键，或 `context.ids.deterministic(type, key, …)`（也可静态调用 `Ids.deterministic(type, key, …)`，由带长度前缀的聚合类型与业务键各部分算出稳定的 UUID，在重试、重放、各节点与 `sagaSpec` 中均可作为目标 ID 使用）——或者发出不带 ID 的创建请求（它的请求 ID 每次处理都相同，目标的准入会把第一次尝试创建的聚合交给它），再在它的回执的 `@OnCommitted` 处理函数里发出创建之后的命令，回执会给出创建的聚合。命令体里取来的 ID 不拦。`sagaSpec` 在第一次处理时就同样拒绝。

### 向同一目标发多条命令 {#several-commands-to-one-target}

订单的各行在同一个仓库预留库存时，每一行向同一个聚合发一条预留命令，所以每条以它预留的商品为键：

<!-- sample: fragment -->

```kotlin
@OnEvent
fun onOrderPlaced(event: StateTypedEvent<OrderState, OrderPlaced>): List<CommandRequest<Reserve>> =
    event.event.lines.map { line ->
        Reserve(line.sku, line.quantity).toCommandRequest("warehouse-1") { requestId(line.sku) }
    }
```

某条预留失败之后再次处理这次提交，每个商品只预留一次，无论各行以什么顺序出现。eShop 的到货任务以同样的方式，用送货单号作为每条入库命令的键（[调度](./scheduling)）。

## 命令发往哪里 {#where-the-commands-go}

| 目标 | 怎样发送 | Saga 这一跳何时完成 |
| --- | --- | --- |
| 本上下文 | 节点在 Saga 的处理之内决定它 | 它被提交时 |
| 另一个上下文 | 它的命令主题 `wow.<context>.commands` | broker 收到它时 |

执行其他上下文的命令的服务要设置 `wow.kafka.command-intake.enabled: true`。Saga 发出其他上下文命令的节点需要命令传输，生产环境中是 Kafka（`wow.kafka.bootstrap-servers`），没有它就不会启动。主题见 [Kafka](../operate/kafka)。

## 处理函数之间的顺序 {#order-between-handlers}

每个处理函数都是一个独立的订阅，有自己的检查点，所以同一个 Saga 的两个处理函数之间没有任何顺序，对同一个聚合也是如此。一个处理函数按版本顺序接收一个聚合的提交，只有当它从前一次提交派生的命令完成之后（如上表所说），才接收下一次；命令主题按发送的顺序保留同一个聚合的命令（[Kafka](../operate/kafka#partitions)）。两个处理函数之间互不等待。积压之后（重启、部署、处理函数变慢、在重试或已停放该聚合），两者同时追赶，一个处理函数从较晚的事件派生的命令，可能先于另一个处理函数从较早的事件派生的命令到达目标。

两个发往同一目标的处理函数可以说明这一点，这是一个按事件各写一个处理函数的订单流程：订单等待验证时预留它的库存，订单取消时释放库存。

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

在平静的系统里，预留早在任何取消之前就已发出，命令按顺序到达。积压之后，一个在等待验证时被取消的订单，它的释放可能先到达某个库存：库存此时还没有为这个订单预留任何东西，所以释放什么也不改变，随后到来的预留则永久占住这些库存，没有拒绝，也没有停放的条目。目标在前提缺失时会拒绝的步骤则以另一种方式失败，就像库存在没有为订单预留任何东西时以 `no-reservation` 拒绝 `CommitReservation`：接受所有错误码的 `@OnRejected` 处理函数会丢掉这个步骤，唯一的痕迹是一行 INFO 日志（[处理拒绝](#handle-a-rejection)）。

### 共享一条有序订阅 {#share-one-ordered-subscription}

同一个 `@Saga` 中有多个读取同一源聚合的强类型 `@OnEvent` 处理函数、且它们派生的命令需要按提交顺序到达时，用 `@OnEvent(subscription = "…")` 把它们编入同一条共享有序订阅：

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

- **声明与校验。** 仅限 `@Saga`。同一个 `@Saga` 中声明了相同 `subscription` 的 `@OnEvent` 成员编译为一条共享订阅 `<processor>.<subscription>`（如 `OrderProcessSaga.stock`），`@Name` 仍为各成员自己的名字。每个成员都必须是按事件处理的强类型函数（`StateTypedEvent<S, E>` 或 `E`，拒绝 `StateEvent<S>`），所有成员必须具有相同的源聚合、状态类型、`start` 与 `@Retry` 预算；共享订阅名不能与该处理器中任何处理函数的名称冲突，且至少包含两个成员。
- **派发与失败。** 同一次提交内的事件按顺序派发，对每个事件按源码声明顺序调用所有匹配的成员；全部成员运行完毕后统一执行一次收集到的派生命令。订阅的事件过滤器是所有成员事件类型的并集，不含任何成员事件的提交仍会在读取状态前略过。整次提交共用一个重试预算，停放的提交会为所有成员一起挡住该源聚合后续的提交。跨上下文时，共享订阅保证发往同一目标聚合的命令按顺序到达，不保证它们业务上一定成功。
- **身份、回执与等待。** 每个成员仍保留独立的执行身份 `ExecutionId(context, "<processor>.<member>", ref, version)`，因此它派生出的每条命令 ID 和请求 ID 都与单独运行时完全一致，`@OnRejected` / `@OnCommitted` 回执也按成员名路由。失败账本、`wow.subscriptions.[<context>.<processor.subscription>].*` 配置键、指标与 span 使用共享订阅名（`OrderProcessSaga.stock`）；跨上下文未处理的拒绝回执也会把源聚合停放到所属的共享订阅下。每个成员名仍作为合法的 `handled` 跳点，由共享订阅应答。
- **无缝迁移（接管）。** 将已有独立处理函数移入基线中尚不存在的共享订阅，在 `checkWowManifest` 中判为增量变更（additive）。当共享订阅在某个分区尚无自身检查点、且运维未显式配置 `wow.subscriptions.[<context>.<processor.subscription>].start` 覆盖时，会自动读取原成员在该分区的既有检查点，取最低值作为起点。在原检查点之间重跑的提交会派生出完全相同的确定性请求 ID，目标幂等去重，既不丢命令也不重复执行。运维的 `start` 决定共享订阅从哪里开始读，此时不再读取原检查点；它不决定原成员停放的聚合如何处理。
- **原名字下停放的聚合。** 无论共享订阅的检查点或 `start` 如何，它都会把原成员旧名字下停放的条目接管到自己名下：每次启动分区时，以及每次扫描停放条目时（`wow.subscription.parked.scan-interval`）。接管后的条目以共享订阅名重试，并为所有成员挡住该聚合后续的提交。滚动升级期间，上一版本的节点仍单独运行该成员：它停放在成员名下的条目，由新版本节点下一次启动或扫描接管；它读取某个分区时，不会挡住停放在共享订阅名下的聚合。回滚到没有该共享订阅的版本时，共享订阅名下停放的条目仍留在该名下：那个版本不会重试它们，只会在首次启动时把它们报告为留在已不存在的名字下。已有该共享订阅的上一版本则会在没有被移入的处理函数的情况下重试并解决它们，见下一项。
- **移入已在运行的共享订阅。** 移入基线中已存在的共享订阅判为破坏性变更（breaking）：该订阅从自身检查点继续读，因此在每个分区中，处理函数原检查点与共享订阅检查点之间的提交不会由该处理函数处理。运行该共享订阅的上一版本节点，会在没有该处理函数的情况下重试并了结其停放的聚合，包括从该处理函数接管来的条目。`GET /wow/ops/subscriptions` 可同时查看两者的位置。应在上一版本的节点全部停止、且该处理函数在每个分区都追上或超过共享订阅之后再部署此移动；但只要仍有命令写入，部署那一刻无法确知这一点，因此在接受这部分损失后，以新的主版本或 `-Pwow.manifest.allowBreaking` 记录此移动。
- **离开共享订阅。** 将成员处理函数移出共享订阅同样判为破坏性变更（breaking）。滚动升级期间，新版本节点会把独立运行的该成员的失败与拒绝回执停放在该成员自己的名下；而上一版本节点的共享订阅仍包含该成员，会在每次分区启动与停放扫描时把这些条目接管到共享订阅的台账条目中。当对应分区随后移交给新版本节点时，新版本的共享订阅已不再包含该成员，会在没有该成员的情况下重试并了结这些被接管的条目，独立运行的处理函数永远不会看到它们。应在上一版本的所有节点全部停止后再部署此变更，或将该成员保留在共享订阅中；在已规划停机部署后，以新的主版本或 `-Pwow.manifest.allowBreaking` 记录此破坏性变更。

其他保持依赖顺序的做法：

- **单个处理函数配合密封父类型或 `StateEvent<S>`。** 它的订阅同样保持顺序：接收 `StateEvent<S>` 的函数在函数体内按事件类型分派，或者接收 `StateTypedEvent<S, E>` 并由 api 中的公共密封父类型 `E` 覆盖这些事件。当事件来自另一个上下文且对方 api 没有公共密封父类型，或需要将线上正在运行的处理函数无缝迁移而不停写时，优先使用上面的 `@OnEvent(subscription = "…")`。
- **依赖的步骤从其前提提交的事件派生**（Saga 读取目标的流时），或在 `@OnCommitted` 处理函数里从前提的回执派生（[选择接收回执](#act-on-a-command-s-success)）：这样无论哪个处理函数跑在前面，它都跟在前提之后，与一个处理函数的命令一样（[处理拒绝](#handle-a-rejection)）。
- **不接受表示“前提尚未就绪”的拒绝。** 处理函数用 `rejected.accept(code, …)` 写明它接受的错误码，并把这个错误码排除在外：源聚合会停放在派生这条命令的处理函数的订阅（或其所属的共享订阅）下（从那次执行的版本起），并被自动重试（`wow.subscription.parked.*`：首次在三分钟后，此后加倍，共十次，可用 `wow.subscriptions.[<context>.<processor.function>].parked.*` 按订阅设置）。重试会再次运行这个处理函数，它派生出同一条命令，目标会重新决定它，因为不带事件的拒绝不提交任何东西：一旦前提已提交，这条命令就会提交。这对发往另一个上下文的命令同样成立：拒绝回执会把源聚合停放在派生订阅下，而不是 `wow.receipts.<context>` 下，因此重试会再次运行派生处理函数（并按相同的 ID 重跑该聚合之后的提交）。

## 得知命令已成功 {#learn-that-a-command-succeeded}

派生的命令默认不给 Saga 任何回答：命令在自己的上下文中提交后，或者发往另一个上下文的命令被 broker 收下后，Saga 这一跳就结束了。它的成功本来就有自己的事实，即目标提交的事件，所以 Saga 得知成功的方式与得知任何事情相同：

- **跟随目标的事件流。** 像处理其他事件一样，处理成功所产生的事件。支付 Saga 请求一笔支付，在这笔支付自己的 `PaymentSucceeded` 提交后为订单付款：

  <!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/OrderPaymentSaga.kt#peer-command -->

  ```kotlin
  @OnEvent
  fun onPaymentSucceeded(
      event: StateTypedEvent<PaymentState, PaymentSucceeded>
  ): CommandRequest<PayOrder> = PayOrder(event.ref.id, event.state.amount).toCommandRequest(event.state.orderId)
  ```

  另一个上下文的目标通过它发布的事件流跟随：处理函数接收那个上下文的事件类，由其契约指明所属聚合（[发布与消费事件流](./published-streams)）。

- **设置截止时间。** 成功可能永远不会到来时，定时发出用于补偿的命令，并在成功到来时取消它。两者都是在订单上的步骤，取消依赖于定时，所以由一个处理函数通过这两个事件的密封超类型 `StockValidation`（在 api 里与它们声明在一起）接收它们：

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

  如果拆成每个事件一个处理函数，积压之后取消可能先于定时到达订单，什么也没取消，截止时间仍然留着（[处理函数之间的顺序](#order-between-handlers)）；它随后会取消一个库存已确认的订单，因为 eShop 的 `Order` 在付款之前都接受 `CancelOrder`。目标为自己定时这条命令，所以它必须能决定这条命令。到期时被目标拒绝的定时命令只会记日志，不会重试，也不会交给任何 `@OnRejected`：像上面那样在成功时取消定时，或者给目标一条它在成功之后会按状态拒绝的命令。Saga 的任何处理函数都能定时和取消定时，包括 `@OnRejected` 和 `@OnCommitted` 处理函数。

- **不写入任何东西的成功**不产生事件，所以 Saga 什么也看不到：以 `Decision.NoOp` 接受命令的目标什么也不提交。需要让别人知道时，让目标改为决定一个业务事件。

### 选择接收回执 {#act-on-a-command-s-success}

必须知道自己的命令已经提交的 Saga（因为目标的事件流没有发布给它，或者成功不产生事件），声明一个针对该命令类型的 `@OnCommitted` 处理函数。它接收 `CommandReceipt.Committed<C>`，并返回它再派生出的命令：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#committed -->

```kotlin
/** A product the inventory reserved confirms it on the order that asked for it. */
@OnCommitted
fun onReserveCommitted(
    committed: CommandReceipt.Committed<ReserveStock>
): CommandRequest<ConfirmOrderStock> =
    ConfirmOrderStock(committed.ref.id).toCommandRequest(committed.source.id)
```

`source` 是那次派生出命令的提交所属的聚合，这里是订单；`ref` 是提交了命令的聚合，这里是商品的库存。只有 `@OnCommitted` 处理函数接收的命令才会要求提交的回执，所以其他命令不需要为此付出任何代价；发往另一个上下文的每条命令都会要求拒绝的回执（[处理拒绝](#handle-a-rejection)）。`@OnRejected` 或 `@OnCommitted` 处理函数派生的命令不要求提交的回执，即使它的类由某个 `@OnCommitted` 处理函数接收：无论在 Saga 的上下文还是另一个上下文，它的提交都不交给任何处理函数。发往另一个上下文的命令随身带着这个请求，目标在命令提交后通过 `wow.<sender>.receipts` 发回回执。回执带着命令的结果，而不是目标的状态。

目标未作改变就接受的命令（`Decision.NoOp`）也会收到回执，版本不变；目标先前已经提交过的命令也会收到回执，标为重复。`@OnCommitted` 处理函数与 `@OnRejected` 处理函数一样，需要时接收 `SagaContext`：它像 `@OnEvent` 处理函数一样派生、定时和调用，并在它自己的 `@Sends` 中声明它发送的命令。

## 处理拒绝 {#handle-a-rejection}

派生的命令可能被拒绝：库存不足，订单在此期间已被取消。拒绝是业务结果，所以 Saga 在针对该命令类型的 `@OnRejected` 处理函数中处理它，处理函数接收 `CommandReceipt.Rejected<C>`，并返回用来补偿的命令。没有处理函数接收的拒绝，不会像 9.x 对待派生命令的失败那样被略过：无论命令发往哪个上下文，它都会停放 Saga 的源聚合，见下文。

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/OrderProcessSaga.kt#rejected -->

```kotlin
/** A product the inventory cannot reserve cancels the order that asked for it. */
@OnRejected
fun onReserveRejected(rejected: CommandReceipt.Rejected<ReserveStock>): CommandRequest<CancelOrder> =
    CancelOrder("${rejected.ref.id} cannot be reserved: ${rejected.error.message}")
        .toCommandRequest(rejected.source.id)
```

`CommandReceipt.Rejected` 写明了命令（`commandId`、`commandType`、`ref`）、它的 `error`（错误码、消息、violations、扩展）Saga 的 `executionId`，以及 `source`，即派生出命令的提交所属的聚合；它不带命令体。来自另一个上下文的拒绝以回执的形式返回。运行时至少一次交出每个拒绝：处理被重试时、以及重启后遇到回执的旧副本时，处理函数会再次运行。它派生的命令保留各自的 ID，因而会去重；其他任何外部效果都必须幂等。

每条派生命令各自结算：一条命令被拒绝不会阻止其他命令，每个拒绝都交给它的处理函数。发往同一个聚合的命令按 Saga 派生的顺序执行；发往不同聚合的命令并发执行，所以依赖另一条命令结果的工作不要与它一起派生：从第一条命令提交的事件中派生它。Saga 自己上下文中的命令被拒绝而 Saga 没有处理函数时，会像失败一样在 Saga 的订阅中停放这个聚合，只停放一次，并列出每条被拒绝的命令。发往另一个上下文的命令总会请求拒绝的回执，只有 `@OnCommitted` 处理函数接收它时才请求提交的回执。没有处理函数接收的拒绝，在回执返回时立即把源聚合停放在派生处理函数的订阅下（从那次执行的版本起），停放原因写明命令、错误码和消息；它的停放重试会再次运行派生处理函数，重新派生同一条命令，让目标重新决策（[停放的聚合](./failures#parked-aggregates)），该聚合之后的提交也会以相同的 ID 重跑。当派生处理函数已经移除、不再接收源聚合，或读取的是不能按版本重读的源时，回执会停放在上下文的回执订阅 `wow.receipts.<context>` 下并标记为不可恢复：不会自动重试，由运维跳过或新版本结束它。所以只要上下文的某个 Saga 可能向另一个上下文发送命令，这个上下文就需要自己的回执主题：生命周期命令和定时命令也算，因为每个聚合都决策它们（[Kafka](../operate/kafka#creating-topics)）。如果上下文没有回执主题，它的 Saga 却把本上下文聚合也决策的命令类发往另一个上下文的聚合，这条命令请求的回执就没有人读：这次处理立即失败，不可恢复，不执行任何命令，停放原因写明应为哪个命令类声明 `@OnRejected` 处理函数。不需要补偿的拒绝，通过点名它的错误码来接受：`rejected.accept(code, …)` 对它点名的错误码直接返回，处理函数不派生任何命令。其他错误码是处理函数没有预料到的，所以它不接收：Saga 的源聚合立即停放在派生处理函数的订阅下，与没有处理函数接收的拒绝一样，停放原因写明处理函数、命令和错误码，等待在 Saga 的跳点以拒绝结束。来自另一个上下文、由处理函数接收其回执的拒绝也是如此：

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

补偿一种错误码而接受另一种的处理函数返回可空的请求：`if (rejected.error.code == …) CancelOrder(…).toCommandRequest(rejected.source.id) else { rejected.accept(…); null }`，声明为 `CommandRequest<CancelOrder>?`。返回 `Unit` 而不调用 `accept` 的处理函数接受所有错误码，就像 9.x Saga 在任何派生命令失败后照常继续。它也会接受只因 Saga 的处理函数之间没有顺序才产生的拒绝，即一个步骤先于它所依赖的步骤到达了目标（[处理函数之间的顺序](#order-between-handlers)）：检查点继续前进，这个步骤就丢失了。所以要写明处理函数预期的错误码。处理函数接受、未派生任何命令的每个拒绝，都会在 Saga 所在服务里以 INFO 级别记在日志器 `wow.saga.rejection` 下，写明处理函数、命令、命令的目标和错误码（[可观测性](../operate/observability)）：被接受的拒绝绝不会被悄悄丢掉。

`CommandReceipt.Rejected<*>` 和 `CommandReceipt.Committed<*>` 接收 Saga 派生的每一条命令，`Rejected<*>` 还接收它调用的命令。

补偿不会再被补偿。`@OnRejected` 或 `@OnCommitted` 处理函数派生的命令如果又被拒绝，不会交给 `@OnRejected` 处理函数：处理函数派生的每一条命令仍然执行，它们的拒绝一并停放聚合一次，并逐条列出，与没有处理函数接收的拒绝一样。无论命令发往哪个上下文都是如此。Saga 上下文内的拒绝，在运行处理函数的订阅下停放聚合：自身上下文命令的回执由 Saga 自己的订阅处理，另一个上下文的回执由 `wow.receipts.<context>` 处理并标记为不可恢复（不自动重试）。发往另一个上下文的命令会要求拒绝的回执，回执返回时在 `wow.receipts.<context>` 下停放聚合并标记为不可恢复，停放原因说明补偿不会再被补偿。所以由一条回执派生下一条命令、而下一条命令被拒绝时还要补偿的多步交接，要从 `@OnEvent` 处理函数派生下一条命令，即由第一条命令提交的某个事件派生，这样它的拒绝才会到达它自己的 `@OnRejected` 处理函数。

## 同步调用另一个上下文 {#call-another-context-synchronously}

默认情况下，Saga 派生命令，由命令主题投递它们。当目标在线本来就是前提、Saga 又需要立即拿到结果时，处理函数改用 `context.call` 调用目标的命令网关：

<!-- sample: examples/eshop/basket/basket-domain/src/main/kotlin/me/ahoo/wow/example/eshop/basket/domain/basket/BasketCheckoutSaga.kt#call -->

```kotlin
@OnEvent
@Sends(calls = [SubmitOrder::class])
suspend fun onBasketCheckedOut(event: StateTypedEvent<BasketState, BasketCheckedOut>, context: SagaContext) {
    val checkedOut = event.event
    context.call(SubmitOrder(checkedOut.items.map { OrderItem(it.productId, it.unitPrice, it.quantity) }))
}
```

- 处理函数在 `@Sends(calls = [...])` 里声明它调用的类。Manifest 列出它们，等待会跟随这次调用，`call` 拒绝其他任何类。
- `call` 接收命令、它的 ID 和设置请求其他字段的块，与 `toCommandRequest` 相同，用 `import me.ahoo.wow.api.subscribe.call` 导入；已经造好的请求直接传入，`context.call(request)`，带着块传入请求会让这次处理失败。请求像返回的请求一样派生，在命令于目标上提交后返回它的结果：确定的请求 ID 让每次重试都是同一个请求，目标只决定一次。调用等待的是提交，所以它的请求不带 `wait` 或 `timeout`。
- 创建命令可以不带 ID，就像结账的 `SubmitOrder`：由目标给聚合分配 ID（ordering 为订单编号，`SO-261031-42`），结果里写明它。重试或重放是同一个请求，得到同一个聚合，不会再取别的 ID。
- 拒绝会抛出 `CommandRejectedException`，这是业务结果，不会重试。处理函数放过它时，它像派生命令的拒绝一样交给 Saga 处理被调用命令的 `@OnRejected` 处理函数；没有这样的处理函数时，聚合立即停放。失败或没有得到结果的调用抛出 `WowProblemException`，可以用同一个请求 ID 重试：处理函数失败并重试，之后停放这个聚合。它们就是 `CommandClient` 抛出的异常。
- 节点通过目标的内部端口访问它：按目标契约声明的服务经 DNS 找到它的节点，或者使用 `wow.peers.<context>.url`（[配置对端](./calling-services#configure-a-peer-over-http)）。处理函数调用的上下文无法到达时，节点不会启动。服务自己各上下文的命令和系统命令总是派生，从不调用：构建会拒绝这样的调用，就像拒绝调用服务的上下文与类路径上的对端契约都不决策的命令一样，并指明处理函数和命令。

## 定时命令 {#schedule-a-command}

`context.schedule(key, rule, command, id)`（`import me.ahoo.wow.api.subscribe.schedule`；块设置请求的其他字段，`context.schedule(key, rule, request)` 接收已经造好的请求）要求目标在 `key` 下为自己定时这条命令；`context.cancelSchedule(key, target)` 取消它。两者都记录到上下文中：运行时在处理函数返回的命令之后、按调用顺序发送它们。在已删除的目标上，`cancelSchedule` 会在目标仍保留该定时时取消它，否则什么也不改变，这样滞后的 Saga 不会停放；在不存在的目标上，它会以 `wow.aggregate.not-found` 被拒绝（交给处理 `CancelSchedule` 的 `@OnRejected` 处理函数，没有时停放 Saga），就像 `schedule` 在不存在或已删除的目标上被拒绝一样。Saga 的任何处理函数都可以定时，`@OnSchedule` 任务的处理函数也可以。处理函数要在 `@Sends(schedules = [...])` 里声明被定时命令的类，Manifest 按完整类型名列出它们。聚合也可以在自己的决定中用 `DecideScope` 定时命令：见[编写聚合](./aggregates#ask-the-kernel-for-more)。

## 从哪里开始 {#where-it-starts}

Saga 的订阅在某个分区还没有检查点时，从它自己上下文日志的末尾开始，所以部署它不会再对历史采取行动。读取另一个上下文事件流的订阅，从它的服务加入这条流的地方开始：服务里还没有别的订阅读过它时从开头开始，所以之后才加入的服务仍能拿到之前发布的内容；否则从末尾开始，所以后来新增的处理函数不会为服务很久以前读过的事件发送命令（Manifest 中为 `JOIN`）。`@OnEvent(start = ...)` 可以覆盖它，宿主的 `wow.subscriptions.[<context>.<processor.function>].start` 也可以。有了第一个检查点之后，订阅就从那里继续。

## 测试 {#test-it}

`sagaSpec` 把已提交的事件、回执和拒绝交给 Saga，并检查它派生的命令：见[测试领域代码](./testing#sagas)。

## 下一步 {#next}

- [发布与消费事件流](./published-streams)：在 Saga 中读取另一个上下文的事件。
