---
title: 失败与重试
description: 处理函数失败时会发生什么，怎样给它自己的重试预算和超时，失败怎样分类，命令在每一层怎样重试，以及停放的聚合怎样重试或跳过。
outline: deep
---

# 失败与重试

Saga、投影或反应器有时会失败：邮件服务不可用、某一行违反了约束、一个缺陷遇到了没人预料到的值。Wow 既不跳过这个事件，也不停止订阅。它重试处理函数；重试也无济于事时，就停放处理函数失败的那一个聚合，而订阅照常处理其他每个聚合。本页说明怎样为一个处理函数调整这些行为。模型见[订阅、失败与重放](../concepts/subscriptions#failures-park-one-aggregate)。

## 处理函数抛出异常时会发生什么 {#what-happens-when-a-handler-throws}

1. **重试。** 在重试预算之内再次调用处理函数：一共 5 次，第一次失败后等待 100 毫秒，之后每次等待前一次的两倍（即 `multiplier`，2），最长 5 秒。一次尝试最多运行 5 分钟，除非处理函数设了自己的 `timeout`（`0` 表示不限）：超时的尝试会被取消，并计为一次失败的尝试。取消不早于超时，也不晚于超时之后再过它的十分之一（至少 100 毫秒）：10 秒的超时在 11 秒之内结束尝试。本就需要运行超过 1 分钟的尝试，每次运行都会使它的分区显示为停滞、使它的订阅的健康状态降级，直到调高该处理函数自己的 `stalled-after`：`wow.subscriptions.[<context>.<name>].stalled-after`，作业用 `wow.schedules.<job>.stalled-after`（[故障排查](../operate/troubleshooting#a-subscription-is-stalled-in-a-partition)）。
2. **停放。** 预算用尽时，订阅在失败台账里记下订阅、聚合、它停下时的版本和错误。这个聚合后续的事件等待；其他每个聚合照常推进。
3. **稍后重试。** 停放的聚合在更长的周期内重试：10 次，第一次在停放 3 分钟后，之后每次在前一次开始后等待前一次的两倍，总共约两天。每次重试都以完整的预算再次运行处理函数。重试无法改变的失败，即不可恢复的失败，不这样重试。
4. **重试或跳过。** 这些重试也用尽后，聚合等待运维人员处理：重试它，即从它停下的版本开始重新读取它的流；或者跳过它，即越过它扣下的那些事件，不再处理它们。

Saga 派生的命令被拒绝不是失败：它从不重试，而是交给 Saga 的 `@OnRejected` 处理函数（[编写 Saga](./sagas#handle-a-rejection)）。没有对应的处理函数时，无论命令发往哪个上下文，拒绝都会停放 Saga 的源聚合，而 9.x 只是记录派生命令的失败并继续：发往其他上下文的命令总会请求拒绝的回执，回执返回时停放这个聚合。Saga 的处理函数从 `context.call` 放过的 `CommandRejectedException` 也一样：交给它所调用命令的 `@OnRejected` 处理函数。没有这样的处理函数，或者异常来自处理函数使用的 `CommandClient` 时，立即停放这个聚合，不做重试。在投影或反应器中，`CommandRejectedException` 与其他失败一样：先重试，再停放。

源聚合已经停放时传回的拒绝会重新停放它：失败时间更晚；聚合从被拒绝的那次执行的版本停放时，理由改为这次拒绝的理由。无论服务的哪个节点读到回执都是如此，而读到回执的节点不一定是重试这个聚合的节点。读到拒绝时正在运行的重试（例如再次派生了被拒绝命令的那次重试）结束时聚合仍然停放：在其他节点上，它答复聚合已停放；在读到拒绝的节点上，它答复已解决这个聚合，随后聚合立即再次停放。指明先前失败时间的跳过（例如依据控制台先前显示的内容发出的跳过）会被拒绝，因为聚合现在为另一次失败而停放；运维人员为先前那次停放请求、尚未运行的重试或跳过随之清除。读到回执的节点在同一位置再次读到的副本不会改变什么，除非该节点此后重启过，或者又应答了 4,096 条以上的拒绝。回执分区移到另一个节点后由它读到的副本，或者另一个上下文在自身崩溃后再次发送的回执，会像新的拒绝一样推后失败时间。

## 给处理函数它自己的预算 {#give-a-handler-its-own-budget}

调用缓慢或不稳定的系统的处理函数，需要它自己的预算。写在处理器类上的 `@Retry` 适用于它所有的处理函数；写在处理函数上的，则逐项覆盖处理器的设置：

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

| 设置 | 含义 | 默认值 |
| --- | --- | --- |
| `maxAttempts` | 总调用次数，至少为 1 | 5 |
| `initialBackoff` | 第一次失败后的等待 | 100 ms |
| `multiplier` | 之后每次等待是前一次的多少倍，至少为 1 | 2 |
| `maxBackoff` | 两次尝试之间最长的等待 | 5 s |
| `timeout` | 一次尝试能运行多久：超时的尝试会被取消，并计为失败；`0` 表示不限，一次尝试运行多久都可以 | 5 分钟 |
| `unrecoverable` | 立即停放聚合、不重试的异常类 | |
| `recoverable` | 在预算内重试的异常类，即使订阅本会把它们当作故障 | |
| `systemic` | 属于故障、而不是聚合自己的异常类：处理函数调用的下游不可用。它们会暂停分区，见[下文](#how-a-failure-is-classified) | |

时长写成 Kotlin 时长（`500ms`、`2s`、`1m 30s`）或 ISO-8601（`PT2S`）。没写的设置取自处理器的 `@Retry`，再没有则取自宿主的 `wow.subscription.retry.*`，表中给出的就是它的默认值。处理函数自己的异常类列表会替换处理器的。

`@Blocking` 的处理函数在虚拟线程上运行，超时会中断这个线程，节点停止时也会：阻塞在中断能到达之处的调用（休眠、阻塞队列、`Lock.lockInterruptibly`、套接字的读写，例如 JDBC 驱动或 HTTP 客户端的）会抛出异常，尝试随之结束。中断还会关闭调用正在使用的 `FileChannel`：以这种方式打开文件的嵌入式数据库（例如 H2）会对所有使用者关闭，因此不要把这样的调用放进可能超时的处理函数，或者不给它超时。吞掉中断、在监视器（`synchronized`）或 `Lock.lock` 上等待、或者从不阻塞的处理函数会继续运行：它的尝试要等它返回才结束，它的聚合也不会在旁边开始第二次尝试。任何一次尝试运行满 `wow.subscription.stalled-after`（1 分钟）后，它的分区被报告为停滞：`wow.subscription.stalled`、节点健康中的 `stalled` 详情和一条 WARN（[故障排查](../operate/troubleshooting#a-subscription-is-stalled-in-a-partition)）。处在 JDBC 事务中间时，中断会关闭连接的套接字：语句失败，事务不会提交（连接断开时数据库将其回滚），连接池丢弃这个连接。被中断截断在途中的提交可能已经提交，也可能没有，和任何丢失的应答一样：写入要允许重试遇到已经完成的写入，按这次处理（`context.invocationKey`）或事件的版本作键，就像投影那样。

捕获了超时的取消、之后又正常返回的处理函数已经完成了它的工作，仍会被当作超时：它的尝试以取消告终，所以会被重试。和任何超时一样，处理函数至少执行一次。

处理函数在自己的上下文上启动的协程（`CoroutineScope(currentCoroutineContext()).launch { … }`）是这次尝试的一部分：它结束之后尝试才结束，受同一个超时约束；它抛出异常，这次尝试就失败，和其他失败一样重试，然后停放。以 `CancellationException` 结束的协程（例如它自己的 `withTimeout` 到时），按 Kotlin 的规则不算失败：这次尝试照常进行，只是少了它的工作。这样的协程做的事也不算处理函数自己做的：在挂起处理函数里，Saga 在其中的调用被拒绝，可能不会交给 `@OnRejected` 处理函数；处理函数返回之后它才设的定时会丢失。所以并发的工作要放在处理函数内的 `coroutineScope { … }` 里，并等待结果（`async { … }.await()`）：这样，失败、取消和拒绝都在处理函数里抛出，定时也在它返回之前设好。

5 分钟的默认值高于 Wow 自己在处理函数中的工作以它自己的类别失败之前可能花的时间。发往 Kafka 的发送（传输 Sink、命令接入的回执、Saga 发往其他上下文的命令）最多等待 broker 约 3 分钟（生产者的 `delivery.timeout.ms` 与 `max.block.ms`），然后才作为故障失败，这会暂停分区；存储调用在 30 秒内失败，Saga 对对端的调用在 30 秒内失败。低于 3 分钟的处理函数超时会先结束这样的尝试，作为它的聚合自身的失败，不会暂停分区，在 broker 故障期间停放 Sink 的聚合；低于 30 秒的超时同样会先结束挂起的存储调用或对对端的调用。永不返回的处理函数现在会在 5 次尝试之后停放它的聚合，约 25 分钟，期间它的条目卡住订阅在分区中的位置。已知很快的处理函数可以设更短的超时，确实需要更久的设更长的，或者设为 `0`。

宿主可以按订阅逐项覆盖注解，不需要重新构建。订阅的键是它所在上下文的名称加上它自己的名称，`<context>.<processor.function>`：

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

键所指的订阅不在这个节点上时，节点在启动时停止，所以拼错的键不会被忽略。宿主不对任何异常分类：这些列表属于处理函数。任务的订阅改在它的任务下配置，即 `wow.schedules.<job>.retry.*`（[定时命令](./scheduling#run-a-recurring-job)）。

## 失败怎样分类 {#how-a-failure-is-classified}

失败并不都是聚合自己的，所以每次失败在计数之前都会先分类：

| 类别 | 例子 | 会发生什么 |
| --- | --- | --- |
| 不可恢复 | 处理函数 `unrecoverable` 中的类；处理函数抛出的 `UnrecoverableHandlingException`；存储或 broker 永久拒绝的值（例如过大的记录） | 立即停放聚合，它的停放重试会跳过它：只有运维人员会重试它 |
| 可恢复 | 大多数异常 | 在预算内重试，然后停放聚合 |
| 系统性 | 处理函数 `systemic` 中的类；存储、broker 或连接不可用；broker 拒绝节点的凭据；一个分区的 3 个聚合在 10 秒内都失败、其间没有成功（`wow.subscription.systemic.*`） | 整个分区暂停：每次只用一次尝试去探测，间隔从 1 s 到 30 s，直到有一次处理通过，或直到 1 分钟内没有失败被分类为系统性（见下文）。其间没有聚合会用掉预算或被停放 |
| 背压 | 因繁忙被拒的命令（`wow.command.busy`）、超时的等待、查询存储的舱壁、带 `Retry-After` 的 429 | 这个条目以 100 ms 到 10 s 的间隔重试，加抖动，并且至少等待 `Retry-After`，不消耗处理函数的尝试次数。每次被拒都使分区的并发减半，每次成功再使它回升。一个条目被拒 20 次（`wow.subscription.backpressure.max-attempts`）后停放聚合 |

Wow 自己的失败最先分类，不管列表或应用的分类器写了什么：Saga 发送了它的 `@Sends` 没有声明的命令、派生的不是命令请求、或在不读取回执的上下文中向其他上下文发命令，以及以不能服务的方式使用了 Wow 的 API，都会立即停放；繁忙的命令执行器属于背压；无法读取的定时规则保持可恢复；而聚合自身的框架失败——超过 `timeout` 的尝试、本版本无法解码的主题记录、状态主题版本缺口、对端事件修订号或升级不匹配、不连续的聚合历史、挂起的命令决策或无法投递的回执——保持可恢复且不会暂停分区。其中几个是 `IllegalStateException`，所以列出这个类的列表不会把代码的错误变成重试、不会中止缺口或无法解码记录的自动重试，也不会暂停分区。然后是处理函数自己的 `recoverable`、`unrecoverable` 和 `systemic` 列表，它们匹配的是处理函数抛出的那个异常。一个类出现在多个列表中时，在它的类层次中更近的那个说了算；距离相同时，依次是 `recoverable`、`systemic`。之后由分类器依次读取这个异常和它的每个起因：应用的 `FailureClassifier` Bean，然后是各模块的（PostgreSQL 模块对它的驱动，客户端对网络），最后是 Wow 自己的规则，它认识自己的存储、broker 和查询。应用的分类器对它认识的失败返回一个类别，其余返回 null，例如处理函数直接调用的驱动或客户端的异常。没有被任何东西分类的失败是可恢复的。抛出异常的分类器（包括 `TODO()` 那样的 `Error`）视为没有意见：失败交给下一个分类器，如同它不存在，节点记录一条告警，指明分类器的类和它抛出的类型，第一次立即记录，之后每个分类器每分钟至多一次，并附上期间压下的次数。只有 JVM 的致命错误（`StackOverflowError` 以外的 `VirtualMachineError`）会穿过；分类器抛出的取消是它自己的（比如它内部的 `withTimeout`），同样视为没有意见。

促成暂停的那些失败已经用掉了它们的尝试；分区暂停之后，除了聚合自身的失败（见下文），任何失败都不再消耗尝试。暂停不是重试预算，但它取决于探测遇到的情况：多个聚合都碰到的同一个处理函数缺陷看起来像一次故障，而一旦只剩下它们的条目，就没有处理能成功来结束暂停。所以只要探测仍以系统性失败告终，分区就一直暂停，故障持续多久就暂停多久；一旦 1 分钟内既没有处理成功、也没有失败被分类为系统性（`wow.subscription.systemic.max-inferred-pause`），下一次失败就结束暂停，探测最多在 `max-backoff` 之后到来。用完尝试、正等待停放的聚合也会结束暂停：这 1 分钟一过就结束，除非另一个上次失败为系统性的聚合还要再试。此后每次失败重新计入它的聚合，预算用完即停放，并且在有处理成功之前，计数不会再暂停分区。处理函数调用的下游如果可能更长时间不可用或挂起，值得把它分类为系统性（把它的异常列进处理函数的 `systemic`，或用 `FailureClassifier`），这样它的故障无论持续多久都不会停放任何聚合。存储调用在它自己的时限处被停止是可恢复的：挂起而不是拒绝的存储只会因计数而暂停分区，过了这 1 分钟，它的聚合就会被停放。处理函数的一次尝试超过 `timeout` 是它的聚合自身的失败，不计入暂停，无论多少个聚合超时：每个聚合消耗自己的预算并被停放，分区继续处理其余的条目（挂起的聚合之后最多积压 `wow.subscription.max-in-flight` 个条目；`wow.subscription.stalled` 会显示它）。分区暂停时也是如此：拿到探测的挂起聚合每超时一次就消耗一次尝试，并在分区恢复运行后被停放。这些探测轮次中的每一次仍会占住探测直到超时，所以一个挂起的聚合在被停放之前，最多可以占住暂停分区的探测达它的尝试次数乘以超时（默认约 25 分钟）。在一次让处理函数挂起、而不是以存储自己的类别失败的长时间故障中，拿到探测的聚合会一个接一个地被停放，再通过停放重试回来。命令接入执行的命令，其决策运行超过上限（`wow.command.decide-timeout`）时，也是它的聚合自身的失败：它所处理的聚合挂起了。Saga 发给另一个聚合的命令得到这个应答时仍计入暂停，因为对 Saga 发出的每条命令都挂起的目标是一次下游故障。因此，一个挂起超过处理函数超时、自身又没有比它更短的时限的下游，会使遇到它的聚合被停放；给它的客户端设一个超时，并把这个超时分类为系统性，它的故障才会暂停分区。

处理函数发送的命令也可能遇到存储的拒绝：Saga 的命令决定出存储永远无法保存的事件，例如超过 MongoDB 16 MiB 文档上限的流。命令在 Saga 自己的节点上执行时，这个拒绝就是失败的起因，所以 Saga 的聚合立即停放。命令被转发到另一个节点时，起因不会跨节点传回：Saga 只知道命令失败了（`wow.command.failed`），这是可恢复的，所以先在预算内重试，然后停放。

上面的处理函数把 `UnknownBuyerException` 标为不可恢复：通知服务不认识这个买家，再问一次也不会改变，所以立即停放这个订单，等人来查看。

## 停放的聚合 {#parked-aggregates}

失败台账放在服务自己的存储里，与检查点在一起。长周期的重试由 `wow.subscription.parked.*` 设置，或者按订阅由 `wow.subscriptions.[<context>.<processor.function>].parked.*` 设置：

| 设置 | 含义 | 默认值 |
| --- | --- | --- |
| `max-retries` | 停放的聚合的自动重试次数；0 关闭自动重试 | 10 |
| `initial-backoff` | 第一次重试前的等待；之后每次在前一次开始后等待前一次的两倍 | 3 min |
| `claim-ttl` | 一次重试占住条目多久，之后另一个节点（例如分区的下一个属主）才能重试它。它不会取消任何东西 | 2 min |

不可恢复的失败会被停放，但不会自动重试：任何重试都改变不了它。

运维人员在 ops 控制台里看到每个服务停放的聚合，以及每个聚合的错误（[记录什么](#what-a-parked-aggregate-records)）和停下时的版本，并在那里重试或跳过它们：见 [ops 服务与控制台](../operate/ops-console)。聚合停放或用尽重试时，webhook 可以通知团队。

停放的定时器也列在那里，在订阅 `wow.timers.sends` 之下，每个目标聚合一个条目。它们不会自动重试。触发节点读不懂其 cron 规则的定时器像任何技术故障一样重试，尝试次数用尽后停放，时间槽未发送，理由写明定时的键和规则中出错的部分（[定时](./scheduling)）；停放之后，运维人员的重试是唯一的出路。重试这个条目会让它的定时器以新的尝试次数再次到期：分区属主仍读不懂其规则的定时器会再次重试并再次停放，读得懂的会被发送，或按它的 `misfire` 合并；跳过这个条目会以结果 `SKIPPED` 取消它们。条目在定时器停放之前写入，所以停放的定时器总有条目；账本写不进去时，定时器不停放，而是在退避之后再次尝试。节点在两次写入之间停止时，留下的条目对应的定时器会再次尝试并再次停放；背后没有停放定时器的条目，重试或跳过时找不到要发送的定时器，条目随之了结。

类型历史上的后台工作读不了的聚合也列在那里：访问遍历跳过的，在 `wow.access.walk` 之下；重建重写不了的快照，在 `wow.snapshot.rewrite` 之下（[重建与重放](../operate/replay#access-attributes)）。没有任何东西会自动重试它们。重试一个条目会对该聚合再做一次那项工作；跳过则解决条目，工作没能做的保持未做。

重试之前先修复原因：部署修正后的处理函数，或者让外部系统恢复。重试的聚合会从它停下的版本开始流式读取它的条目，而不是把停放以来的整段历史都装进内存——日志上至多持有一页（512 个条目），状态主题上至多持有 512 个版本的重排窗口，命令或回执主题上至多持有一批 broker 拉取，每个订阅在每个分区上至多同时运行 `wow.subscription.max-in-flight` 个自动或请求的停放重试——所以它的处理函数会按顺序看到它错过的每个事件（在状态主题上，运维人员的重试会越过主题没有送达的版本：[状态主题没有送达的版本](#version-gap)）；运维人员的重试不消耗它的自动重试次数。无论自动的还是运维人员的重试，都等订阅处理完这个聚合在那个版本之前的事件才开始：这些事件还在积压里时，到期的重试先等着，不消耗次数。跳过把条目标为已解决：它扣下的事件永远不会被处理，这个聚合之后的事件会照常处理。跳过所丢弃的事件截止于跳过在订阅中完成之时，而不是它的条目离开账本之时：订阅在这两者之间取到的这个聚合的事件，会与扣下的事件一起被跳过；跳过作出答复之后订阅取到的每个事件都会被处理。只有一种跳过会被撤销：节点卡住，等别的节点接手分区之后才完成的那次（见[不用 ops 服务](../operate/ops-console#without-the-ops-service)中的“在别处被解决的停放”）。

### 状态主题没有送达的版本 {#version-gap}

读取另一个上下文状态主题的订阅，期望每个聚合的记录逐个版本到达：传输 Sink 为每个提交都发布一条记录（[状态事件](../reference/protocols#state-event)）。一条记录的版本高于订阅最后见到的该聚合版本加一时，订阅在处理这条记录之前就把聚合停放在缺失的版本上，所以它的处理函数看不到缺口之后的任何东西。之后的记录排在停放之后等待。它立即停放，不消耗处理函数的尝试次数：原地重试这条记录不会让缺失的那条出现。它的原因写明码和每个操作的作用：

```text
me.ahoo.wow.runtime.subscription.VersionGapException: 'wow.subscription.version-gap' an earlier version of the aggregate
  was not delivered wait and a late record resolves it in order or retry by hand to accept the gap and go on from the next
  version or skip to drop what it holds
```

- **等待。** 自动重试从显出缺口的那条记录起流式重读主题，在缺失版本之后至多缓冲该聚合的 512 个乱序版本：落在这个窗口内的迟到记录会解决这次停放，并在它之后的记录之前被处理。超过同一聚合的 512 个后续版本后，自动重试会停下并将聚合继续停放在缺失的版本上；一直不来的记录会在自动重试用尽后让聚合停放着，留给运维人员。
- **手动重试。** 运维人员的重试接受这个缺口：扫描结束或已为缺失版本缓冲了该聚合的 512 个后续版本而仍未见到它时，重试从下一个存在的版本继续，节点日志写明它越过了哪些版本（超过这个窗口才到达的缺失版本副本会被跳过）。在确知这个版本已经不存在时使用，例如发布方服务的运维跳过的提交，或者它的 broker 永久拒绝的记录。
- **跳过。** 条目被标为已解决，排在它之后的记录永远不会被处理，与任何停放的聚合一样。

订阅在每个分区的内存里记住它最近见到的 4,096 个聚合的最后版本。它不记得的聚合（节点启动后、或主题重新创建后第一次见到（[Kafka](../operate/kafka#reading-other-contexts-streams)），或者已被忘掉）不做检查：这条记录的版本就是检查下一条的起点。上下文自己的日志从不检查，它没有缺口可显。

### 停放的聚合记录什么 {#what-a-parked-aggregate-records}

停放聚合的原因告诉运维人员什么失败了，从不包含它失败时的值。它会离开服务：运维路由、控制台、停放 Webhook 和运维上下文都携带它。原因是失败的类名，然后在 `: ` 之后是对它已知的内容，再依次是它至多三层原因，每层写作 `caused by` 加上它的类名和对它已知的内容：

```text
me.ahoo.wow.kernel.UnreadableEventException: event 'shop.order.Placed' revision 1 not readable;
  caused by tools.jackson.databind.exc.MismatchedInputException: cannot read 'quantity' as int
```

对失败已知的内容从来不是它的消息，因为消息可能引用失败的值（填在数字字段里的卡号，被唯一索引拒绝的那一行的键）。它是以下之一：

- **描述**，由 `FailureDescriber` 根据失败的结构化字段给出：在文档的哪个位置失败、按什么类型读取（Jackson），写入的错误码和类别（MongoDB），SQL 状态以及服务器指明的约束、表和列（JDBC），协议错误以及它指明的主题（Kafka），服务器的错误码（ClickHouse）。描述器返回 `FailureDescription`，它只能由枚举常量、名字（字母、数字、`_`、`$`、`.` 和 `-`）、路径、类型和数字构成：没有任何部分接受自由文本，所以它无法把消息带过去。类路径上的模块带来各自的描述器；应用把自己的描述器声明为 `FailureDescriber` Bean，用于它自己的代码和客户端的异常，并且最先被询问。抛出异常的描述器（包括 `Error`）什么也不描述：原因只有类名，节点像记录抛出异常的分类器那样记录它。
- **为调用方而写的失败消息**：`WowProblemException`、命令的拒绝、决策函数的拒绝，这些调用方本来就会读到。原因原样引用它，所以拒绝消息里不要放敏感值。
- **什么都没有**：没有描述器描述的失败，包括应用自己的异常，只记录它的类名。

应用自己的异常只按类名记录，所以运维人员需要区分的失败，应当有一个以“什么失败了”命名的类，而不是带着消息的 `IllegalStateException`。eShop 的支付网关连不上时抛出这样的异常，停放的支付的原因就是 `…PaymentGatewayUnreachableException`，不含它的消息里写的支付：

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentGateway.kt#unreachable -->

```kotlin
/**
 * The payment gateway could not be reached: a technical failure, which a retry may get past. A parked payment's reason
 * records a failure of the application's own by its class name alone, never its message, which names the payment; so
 * the class says what failed, and the message stays in the node's log.
 */
class PaymentGatewayUnreachableException(message: String) : IllegalStateException(message)
```

类名不够时，为它声明一个 `FailureDescriber`，由它的字段描述它。

完整的失败，即它的消息和堆栈，在节点日志里，停放时随订阅、聚合和版本一起记录；按这些去搜索就能读到。类名在最前面，所以控制台的错误类型，以及运维上下文用来给条目分组的类型，就是第一个 `: ` 之前的文本。

## 命令怎样重试 {#how-a-command-is-retried}

本页前面讲的是处理函数。命令同样在几层上重试，而且每一层都保持它的请求 ID：重试是同一个请求，所以目标只决定它一次。

**在内核中**，在应答调用方之前：

- **请求 ID。** 一条命令的请求 ID 如果已经在它的聚合类型、同一租户中提交过，就不会再次决定，而是用那次提交来应答：`duplicate: true` 和它的版本，但没有第一次应答的结果。服务端只比较命令类型、不比较命令体：同一命令类型沿用同一 ID 重试时，无论命令体是什么都得到第一次的结果，修改后的命令请使用新的请求 ID；请求 ID 被另一种命令类型提交过，或在同类型的另一个聚合上提交过时，命令会被拒绝，`wow.command.request-id-reused`（409），除非那个类型或聚合是 `CommandTransformer` 为同一请求选的：命令类型相同、指明的聚合相同（或都没有指明）的请求，不论命令体里写的是哪个目标（[在转换器中拒绝](./rejections#reject-in-a-transformer)）；MongoDB 的请求键只在分区内唯一，所以在另一个分区的聚合上复用遇不到它，会提交。没有带请求 ID 的命令使用它的命令 ID。
- **版本冲突。** 另一个写入者先追加了：这次尝试被补偿，命令基于更新后的状态重新决定，总共最多 3 次，这个上限没有设置可以改变。之后以 `wow.command.contended`（409，`Retry-After: 1`）失败，可以用同一个请求 ID 再次发送。与同一个请求的追加冲突时，则是这个请求的重复请求。
- **缓存的状态。** 基于缓存状态被拒绝、或者什么也没改变的命令，会与日志核对。日志已经越过缓存时，命令基于更新后的状态重新决定，不计入尝试次数。
- **未知的结果。** 追加的应答丢失时，内核读取这次追加本应占用的版本：是自己的提交即为成功，是同一请求的另一次提交即为重复，是另一个请求的提交即为冲突。仍然无法判断时，回答 `wow.command.unknown`（503，`Retry-After: 1`）：命令可能已经提交。转发给分区属主、在 `wow.cluster.forward-timeout` 及其后 2 秒内没有得到回复的命令也这样回答，并且不在它到达的节点上执行，否则它可能被决定两次。确定属主从未收到的命令，则在它到达的节点上执行。

**按来源**，在内核应答之后：

| 来源 | 谁来重试 | 怎样重试 |
| --- | --- | --- |
| HTTP 调用方 | 调用方 | 服务端从不重试请求。409 `wow.command.contended`、503 或 429 要用同一个 `Wow-Request-Id` 再次发送（[安全地重试](./http#retry-safely)），网关不带 Wow 问题正文的其他 5xx 也一样，它的命令结果未知。前三种，Wow 的 Kotlin 客户端会自己再次发送，网关的其他 5xx 则留给调用方：共 5 次，间隔从 200 ms 起倍增，`Retry-After` 不超过 5 s 时按它等待（`wow.peer.retry.*`）；要求更久时不再等待，调用失败。连不上某个节点，或节点回答它正在关闭、正在启动或处于待命时，换到对端的另一个节点，不计入尝试次数。 |
| Saga | 它的订阅 | 派生命令的请求 ID 来自提交、它的目标、它的命令类型和它在其中的序号，或者请求自己的 `requestId`，所以再次处理这次提交会发出同样的请求。每条派生命令各自结算：拒绝交给 `@OnRejected`，不会阻止其他命令。其他失败会使这次处理失败，在预算内重试，之后停放这次提交的聚合，与[上文](#what-happens-when-a-handler-throws)相同。目标繁忙属于背压。 |
| 定时器 | 定时器 | 触发的命令的请求 ID 由定时器和它的时间槽构成。拒绝使定时器结束：不再重试，也不会交给任何 `@OnRejected`。失败使定时器保持待触发，从 1 s 起倍增到 5 min 重试，共 10 次（`wow.timers.max-attempts`），之后停放在 `wow.timers.sends` 之下。目标繁忙时一秒后再试，不计入尝试次数，最多连续 20 次；再被拒绝一次就计入一次尝试，所以一直繁忙的目标最终会使定时器停放。 |
| Kafka 命令摄入 | 它的订阅 | 再次投递的命令是重复请求。拒绝既不重试也不停放：发送方要求回执时，以回执发回给它。失败在订阅的预算内重试，之后在这条命令的偏移处停放目标聚合，挡住它后面的命令。目标繁忙属于背压。 |

**存储不可用时**，Saga 的失败属于系统性的，Kafka 命令入口的失败也一样：订阅暂停这个分区并探测，直到命令或事件再次通过，任何聚合都不消耗预算、也不停放（[失败怎样分类](#how-a-failure-is-classified)）。分区暂停期间，节点健康把 `subscriptions` 组件报告为降级；有 `wow-observability` 时，`wow.subscription.paused.partitions` 计数这些分区。

**停放的聚合**稍后会被重试，之后等待运维人员，见[停放的聚合](#parked-aggregates)。

## 测试 {#test-it}

测试通过假端口让处理函数失败。`expectRetried()` 检查运行时在第一次尝试之后会重试这次处理，`expectParked(attempt)` 检查它在那次尝试之后会停放；两者都返回处理函数抛出的异常。它们像订阅一样对异常分类：先按 Wow 自己的失败，再按处理函数的 `@Retry`，再按各模块的分类器和内置 SPI 规则。应用自己的 `FailureClassifier` Bean 属于运行时，由宿主的测试检查。再处理一次同一次提交，即 `whenRedelivered()`，就能说明重试是安全的：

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

等待和停放后的重试归运行时：测试 DSL 每次 `whenEvent` 或 `whenRedelivered` 只调用处理函数一次，并说明运行时接下来会做什么，而不去做。
