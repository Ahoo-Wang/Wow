---
title: 定时命令
description: 从决定或 Saga 中定时一条命令，可以在某个时刻、一段延迟之后或按 cron；用 @OnSchedule 运行周期性任务；它们怎样投递、怎样测试。
outline: deep
---

# 定时命令

有些事应当稍后发生：没有按时支付就自行取消的订单、一次提醒、每晚的一次导入。Wow 把定时命令作为提交的一部分，所以定时与设置它的事件一起写入，要么都写入，要么都不写，并且像日志一样挺过重启和交接。本页从聚合、从 Saga 定时一条命令，并运行一个周期性任务。

## 定时何时到期 {#when-a-schedule-is-due}

`ScheduleRule` 说明何时：

| 规则 | 何时到期 |
| --- | --- |
| `ScheduleRule.at(instant)` | 在某个时刻 |
| `ScheduleRule.after(duration)` | 从设置它的那次提交起，经过一段延迟之后 |
| `ScheduleRule.cron(expression, timeZone, misfire)` | 每次与一个 cron 表达式匹配时，六个字段或 `@daily` 这样的宏，按 `timeZone` 读取（默认 UTC） |

定时属于一个聚合，挂在一个键下。再次设置这个键会替换它，取消则删除它。

## 从决定中定时 {#schedule-from-a-decision}

命令函数用 `DecideScope` 定时。订单的最后一个商品确认后，它为自己定时：支付宽限期过后取消自己：

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#confirm-stock -->

```kotlin
/**
 * Confirms one product. A confirmation the order does not wait for changes nothing: one read again from the
 * stock stream, or one that arrives after another product's shortage cancelled the order (that reservation is
 * released when the inventory hears of the cancellation).
 */
// Decision: the last confirmation produces two events, the item's and the order's.
@OnCommand(
    produces = [OrderStockItemConfirmed::class, OrderStockConfirmed::class],
    schedules = [CancelOrder::class],
)
fun onCommand(command: ConfirmOrderStock, paymentPolicy: PaymentPolicy, scope: DecideScope): Decision {
    val waiting = state.status == OrderStatus.AWAITING_VALIDATION &&
        command.productId in state.products() &&
        command.productId !in state.confirmedProducts
    if (!waiting) {
        return Decision.NoOp
    }
    val confirmed = OrderStockItemConfirmed(command.productId)
    if (state.confirmedProducts + command.productId != state.products()) {
        return Decision.events(confirmed)
    }
    scope.schedule(
        PAYMENT_GRACE_PERIOD,
        ScheduleRule.after(paymentPolicy.gracePeriod),
        CancelOrder(PAYMENT_TIMEOUT)
    )
    return Decision.events(confirmed, OrderStockConfirmed)
}
```

- `scope.schedule(key, rule, command, target)` 把 `command` 发往 `target`，除非给出另一个 ref，否则就是这个聚合。ref 也带着租户，所以指向别的租户的聚合的 ref 会把命令发到那个租户，和 saga 的 `targetTenant` 一样，只是固定租户的类型会拒绝别的租户：定时能到达哪些租户由领域决定，所以用聚合持有的东西构造 ref，或者先检查来自命令的 ref。定时与决定的事件一起提交，表现为系统事件 `wow.schedule.ScheduleSet`；只定时的决定就只提交这一个事件。这个事件在命令发出之前保存着它，在读取（轨迹、事件查询）或发布这个事件的地方，命令都按它的命令类型的请求体脱敏，只带节点的该类型 schema 声明的内容（[脱敏止步之处](./queries#where-masking-stops)）；定时器发出的命令是定时时的那个命令，完整无缺。表达式或时区为空或读不出来、或者永远不会到来的 cron 规则（`0 0 0 30 2 *`），以及早于提交的延迟（负时长的 `ScheduleRule.after`），都会让命令失败（`wow.command.failed`），什么都不提交：来自输入的规则由领域在定时之前检查，以便用它自己的错误码拒绝。
- `scope.cancelSchedule(key)` 取消它；聚合没有这个键的调度时，它什么也不改变，与 `wow.schedule.CancelSchedule` 一致。订单在支付后取消 `payment-grace-period`。已经发出的命令不会被撤回：由它的目标的状态来把关。
- 决定只通过 scope 设置和取消定时。命令函数、after 钩子或拒绝在它的事件里手工构造并返回的 `wow.schedule.ScheduleSet` 或 `wow.schedule.ScheduleCancelled` 会绕过 scope 所做的检查：它会让命令失败（`wow.command.undeclared-event`），并指明应当调用的 scope 方法，什么都不提交。
- 函数要在 `@OnCommand(schedules = [...])` 里声明被定时命令的类。编译器读不到函数体里的调用，而 Manifest 按完整类型名列出它们。这个声明只是 Manifest 的内容；内核不会拒绝它没有列出的定时。

## 从 Saga 中定时 {#schedule-from-a-saga}

Saga 在它的任何处理函数中把定时记录到 `SagaContext`：`context.schedule(key, rule, request)` 要求请求的目标为自己定时它的命令，`context.cancelSchedule(key, target)` 取消它。运行时在处理函数返回的命令之后，按处理函数调用的顺序发送两者，即系统命令 `wow.schedule.SetSchedule` 和 `wow.schedule.CancelSchedule`。目标必须存在；否则它会以 `wow.aggregate.not-found` 拒绝 `wow.schedule.SetSchedule` 或 `wow.schedule.CancelSchedule`，拒绝交给 Saga 处理该命令的 `@OnRejected` 处理函数（没有时停放 Saga）。在已删除的目标上，`wow.schedule.SetSchedule` 会以 `wow.aggregate.deleted` 被拒绝，而 `wow.schedule.CancelSchedule` 仍然适用：如果已删除的目标还保留着该定时就取消它，否则什么也不改变，这样滞后的 Saga 在取消已删除聚合的定时时不会停放。处理函数在 `@Sends(schedules = [...])` 里声明被定时命令的类：定时一个没有声明的类会使这次处理永久失败，聚合立即停放（[编写 Saga](./sagas#schedule-a-command)）。读不出来或永远不会到来的 cron 规则也是如此；收到这样的 `wow.schedule.SetSchedule` 的目标拒绝它（`wow.command.invalid`）。目标存储定时命令的类读取的内容，每个值都按 Wow 的 JSON 写出，而 Wow 的 JSON 不写只写值，因此定时会拒绝含有非空只写值的命令（[Manifest](./manifest#the-compatibility-check)）：Saga 的这次处理失败，收到这样的 `wow.schedule.SetSchedule` 的目标拒绝它（`wow.command.invalid`）；命令读不成其类的，目标也在设置定时时就拒绝它（`wow.command.malformed`），而不是等到触发时才失败。含有两种写出无法对应的值的命令（每次写出都由生成器给出的标识、以数组写出且其元素不是其属性的类），以及存储的命令无法被其类读回的命令（没有对应属性的构造函数参数），目标同样以无效拒绝；Saga 或决策函数定时这样的命令时，也像定时含有只写值的命令一样失败。

## 定时命令怎样投递 {#how-a-scheduled-command-is-delivered}

- 它**至少发送一次，从不提前**，可能稍有延迟：在交接或积压之后，以及在定时器的轮询间隔 `wow.timers.poll-interval`（默认 1 秒）之内。
- 它**只被决定一次**。它的请求 ID 是定时器和时间槽（`wow:timer#slot`），所以再发一次就是目标能认出的重复请求。调用方的请求 ID 都不能以 `wow:` 开头，所以没有人能抢先以定时器的请求 ID 提交。目标从 `command.schedule` 读取它是为哪个时间槽发送的。
- 目标**按它那时的状态决定它**。拒绝是正常的守卫，不是失败：订单支付之后才到达的取消会被拒绝，定时器就此结束，这个拒绝不交给任何 `@OnRejected` 处理函数。
- 发送它时出现的**技术故障**会重试 `wow.timers.max-attempts` 次（默认 10 次），然后在 `wow.timers.sends` 下停放，由运维人员重试或跳过（[停放的聚合](./failures#parked-aggregates)）。目标繁忙时一秒后再试，不计入尝试次数（[命令怎样重试](./failures#how-a-command-is-retried)）。
- **触发节点读不懂的 cron 规则**（该节点不认识的表达式或时区）会让这次尝试在时间槽发送之前失败，并像技术故障一样重试：定时器停在它的时间槽上，退避之后再次到期，只有尝试次数用尽之后才在 `wow.timers.sends` 下停放（按默认配置退避合计约八分半钟：停放时账本写入失败、或目标繁忙而再试时更长；定时器已有发送失败时更短：发送失败计入同一个尝试次数）。规则在设置时已经检查过，所以只有由比分区属主读得更多的节点存下的规则才会遇到这种情况：增加了 cron 语法的滚动升级、各节点不同的时区数据，或在那项检查出现之前存下的规则。尝试次数用尽之前，读得懂这条规则的节点拥有了该分区，就会自行触发这个定时器。条目写明定时的键和出错的部分，从不写规则的原文。停放的定时器不会自动重试：等读得懂这条规则的节点拥有该分区后重试这个条目。无论是在尝试次数之内被触发，还是从条目重试，它的时间槽都会按这些规则不可读重试之前的原到期时间对照 `wow.timers.expires-after` 判断是否过期（因此已超过 `wow.timers.expires-after` 的时间槽会直接过期并前进到下一个时间槽，而不会被发出）；`COALESCE` 规则并入的之后的时间槽则从它自己的时间算起。
- 它带着定时它的那次提交的作用域，并以那次提交作为它的因果。
- **删除聚合会取消它待执行的定时。** 定时命令不属于定时它的那条命令的等待。
- 它**按所在上下文存储的数据读取**，是宽松的：类已经没有的属性被丢弃，所以某个发布移除属性之前设置的定时仍然会触发。存储的命令不带修订号，所以之后的发布新增的属性也同样被丢弃：滚动升级期间，旧版本的节点触发新节点设置的定时时，会在没有那个值的情况下决策该命令，命令照常提交。要等滚动升级结束再定时带新属性的命令，或者在一个发布里新增属性，从下一个发布起再带着它定时（[升级部署](../operate/upgrades#your-code-the-contract)）。

## 运行周期性任务 {#run-a-recurring-job}

不针对某一个聚合的任务，例如每晚的一次导入，是 Saga 的一个 `@OnSchedule` 处理函数。它接收一个 `ScheduleTick`，需要时再接收 `SagaContext`，像 `@OnEvent` 处理函数一样返回它派生的命令。通过上下文，它也可以定时和调用。返回类型没有写出命令时，它像任何 Saga 处理函数一样在 `@Sends(derives = [...])` 里声明它们。任务的处理函数只处理它的 tick：同时又是 `@OnEvent`、`@OnRejected` 或 `@OnCommitted` 的，无论注解写在它自己上还是写在它覆盖的函数上，都会让构建失败，并写明这两个注解。每天早上，库存把供应商前一天的到货入库：

<!-- sample: examples/eshop/inventory/inventory-domain/src/main/kotlin/me/ahoo/wow/example/eshop/inventory/domain/stock/SupplierDeliverySaga.kt#job -->

```kotlin
@Blocking
@OnSchedule(name = "receive-deliveries", cron = "0 0 6 * * *")
fun onSchedule(tick: ScheduleTick): List<CommandRequest<ReceiveStock>> {
    val today = Instant.ofEpochMilli(tick.due).atZone(ZoneOffset.UTC).toLocalDate()
    val days = (tick.skipped + 1 downTo 1).map { today.minusDays(it) }
    return days.flatMap { day -> deliveries.deliveredOn(tick.tenantId, day) }.map { delivery ->
        // The stock of the product, in the job instance's tenant: ReceiveStock names its aggregate type. Keyed by
        // the delivery, so two deliveries of one product stay two requests in whatever order the feed lists them.
        ReceiveStock(delivery.quantity).toCommandRequest(delivery.productId) { requestId(delivery.id) }
    }
}
```

- **触发。** `tenantId` 是实例的租户，`job` 是任务的名字。`slot` 是到期的时间槽，从实例上次启用或改期时起从 1 开始计数，`due` 是到期的时间，单位是纪元毫秒。`skipped` 统计在它之前、因没有节点运行这个任务而错过的时间槽。`partition` 是实例的日志分区，只有 `SHARDED` 任务才有。
- **命令。** 任务的命令发往它的实例的租户，就像 Saga 的命令发往它的提交的租户：`body.toCommandRequest(id)` 指的是这个租户中、决定这个命令体的类型的聚合 `id`，如样例所示；块里的 `targetTenant` 把命令发往另一个租户。它们的 ID 来自这次触发的执行，所以再处理一次这次触发会发出相同的请求。
- **实例。** 每个任务由上下文内置的聚合 `<context>.schedule` 保存：`SYSTEM` 或 `TENANT` 实例的 ID 就是任务的名字，`SHARDED` 任务每个分区一个实例。规则每次到期时它提交一次触发，任务的订阅 `<processor>.<function>`（或函数的 `@Name`）把触发交给处理函数，像任何订阅一样重试和停放。新版本移除了处理函数的任务（包括上下文的最后一个任务），会在它的实例下一次触发时被禁用，其定时随之取消。

`@OnSchedule` 设置任务：

| 设置 | 含义 |
| --- | --- |
| `name` | 任务的名字，在它的上下文中唯一：字母、数字、`_` 和 `-` |
| `cron` | 六个字段，按 Spring 的 `CronExpression` 读取：`0 0 6 * * *` 是每天 06:00。也接受 `@daily` 这样的宏。星期字段中从 `*` 开始的步长从星期一算起：`*/2` 是星期一、三、五和日（早先的 10.0 候选版本中是星期日、二、四、六）。与 Spring 的不同之处：`SUN-SUN` 只是星期日，Spring 读作每天。滚动升级期间，带这种步长的任务可能在两种读法的日子都运行，升级前设好的定时器会在原来的日子再运行一次 |
| `timeZone` | 读取 `cron` 所用的时区，默认 UTC。在实行夏令时的时区里，夏令时结束时重复出现的本地时间只运行一次，在它第一次出现时。所以一天内多次运行的规则（`0 */5 * * * *`、`0 0 * * * *`）每年有一次会在重复的那个小时停下，`skipped` 也不计这次停顿：这样的规则用 UTC |
| `scope` | `SYSTEM`（默认）：一个实例，在默认租户中，由拥有其分区的节点启用。`TENANT`：每个租户一个实例，由该租户中的系统命令 `wow.schedule.EnableJob` 创建；宿主从不启动它，每个租户都可以覆盖规则、时区和 misfire。`SHARDED`：每个日志分区一个实例，在默认租户中，由分区的属主启用，并为它自己分区的聚合运行，每个时间槽各触发一次，并设置 `tick.partition` |
| `misfire` | `COALESCE`（默认）：在没有节点运行任务期间错过的时间槽，只运行最近的一个，`skipped` 统计其余的。它的 `due` 是该时间槽自己的时间，是表达式指定的时间；首次尝试（以及规则不可读重试后）时 `wow.timers.expires-after` 从这个时间判断它是否迟到，而发送失败后重试的时间槽则从重试到期的时间判断；错过超过 100,000 个时间槽时，`skipped` 是估算值。`CATCH_UP`：每个错过的时间槽都运行 |

宿主在 `wow.schedules.<name>` 下配置任务，而且只在这里配置，不需要重新构建：

```yaml
wow:
  schedules:
    receive-deliveries:
      cron: "0 30 5 * * *"
      retry:
        max-attempts: 3
```

- `cron`、`time-zone` 和 `misfire` 覆盖注解的规则。
- `enabled: false` 在每次有节点获得 `SYSTEM` 或 `SHARDED` 任务实例的分区时（节点启动也是其中之一）停用这些实例。改回之后，下一次获得分区时会重新启用由它停用的实例，但不会启用运维人员停用的实例。在它为 false 期间，运维人员的 `enable-job` 只持续到实例下一次被宿主对齐，也就是下一次有节点获得它的分区时。如果叫这个名字的只有 `TENANT` 任务，它会使节点在启动时停止：租户的实例由该租户自己启用和停用，要关掉这样的任务，就向它在每个租户中的实例发送 `disable-job`。
- `retry.*` 和 `parked.*` 是任务订阅的重试，覆盖处理函数的 `@Retry` 和 `wow.subscription.*`（[失败与重试](./failures#give-a-handler-its-own-budget)）。任务的一次运行是一次尝试，超过 `retry.timeout`（默认 5 分钟）即被取消，运行满 `wow.subscription.stalled-after`（1 分钟）时它的分区被报告为停滞。确实需要运行更久的批处理任务把两者都调高：`wow.schedules.<name>.retry.timeout`（或 `@Retry(timeout)`；`0` 表示不限）与 `wow.schedules.<name>.stalled-after`，这样它的每次运行既不会超时，也不会让节点的健康状态降级。任务的订阅改写在 `wow.subscriptions` 下，或者为没有处理函数运行的任务写设置，都会使节点在启动时停止。

实例自己的规则优先于宿主的规则：`TENANT` 任务中租户的规则，或者运维人员用 `reschedule-job` 设的规则。它由实例保存，所以重启后依然有效。运维人员的停用也是如此：`disable-job` 会保持（held）实例的停用（它的 `JobDisabled` 带 `held`），直到运维人员执行 `enable-job`；获得它的分区或 `enabled: true` 都不会再启用它。不保持的停用来自宿主：配置的停用，或者新版本移除某个任务时的停用。任务自己的处理函数停用实例时，与宿主的停用相同，不保持，因为它派生的命令沿用 tick 的操作者。

任务的实例由获得其分区的节点、按该节点对任务的定义对齐：新版本新增的任务，在该版本的节点获得其实例的分区时启用，变更后的默认规则也在那时生效。滚动升级期间，旧版本的节点获得分区时按它自己的定义对齐实例，并记录它改变了什么；滚动结束后，以最后的属主的定义为准。

任务也接收 HTTP 命令：`POST /<context>/schedule/{id}/wow.schedule.<command>`，命令为 `enable-job`、`reschedule-job`、`disable-job`，路径中的 id 始终是任务声明的名字（从不使用分区号或按分区派生的 ID）。对于 `SHARDED` 任务，宿主会把任务名映射到每个分区的实例，启用、改期或停用会同时作用于所有分区实例；`wow.schedule.EnableJob` 请求体只包含 `job` 和可选的 `rule`，不包含 `partition`。当只有部分分区实例接受了这条命令而其余没有接受（或结果未知）时，宿主回答 `503` `wow.command.unknown` 而非拒绝，在 problem 的扩展成员里给出 `taken` 与 `total` 两个计数，并在 `detail` 中写明其余实例的原因：用同一个请求 ID 重试会对已接受的实例去重，但拒绝了该命令的实例在原因解决之前仍会给出同样的拒绝。它们是 Wow 的系统命令，公开端口默认从不放行：服务拒绝它们（403 `wow.auth.forbidden`），除非有授权器决定它们（`CommandAuthorizer.operational { … }` 或 CoSec 的），这时由它决定。在 CoSec 下，动作是 `schedule/<job>` 上的 `<context>:wow.schedule.EnableJob`（以及其他任务命令），由策略授予运维人员（[动作名称](../operate/security#action-names)）。发给 `SYSTEM` 或 `SHARDED` 任务的命令还要求调用方可以跨作用域行事，因为它为所有租户停止、启动或改期该任务（[涉及所有租户的动作](../operate/security#whole-service-actions)）。任务自己的命令、Saga 发出的命令以及 ops 在内部端口发送的命令不受影响。

## 按需立即运行任务或定时器 {#run-on-demand}

用于历史补跑、人工立即推进或对已部署服务执行接口验证时，开启 `wow.http.ops.enabled: true` 后，`/wow/ops/schedules` 下会与 `/wow/ops/parked`、`/wow/ops/subscriptions` 一同提供两个通用运维端点：

- **`POST /wow/ops/schedules/run-job`**：通过绑定到该 `@OnSchedule` 任务的每个处理函数立即运行一次，并同步返回生效的 `now` 以及每条派生命令的结算结果（`committed`、`unchanged`、`duplicate`、`rejected`、`failed` 或 `sent`），或已发送到期时段的 tick（`dispatched`，见下文），或未执行的原因（`no-work`、`disabled`、`in-progress`、`failed`）：

  ```json
  {
    "context": "eshop-inventory",
    "job": "receive-deliveries",
    "tenantId": "(0)",
    "aggregateIds": ["mug", "cap"],
    "now": "2026-10-20T06:00:00Z"
  }
  ```

  - `tenantId`（可选）对 `TENANT` 任务选定该租户的任务实例（默认使用调用方租户），对 `SYSTEM`/`SHARDED` 任务则只保留目标为该租户的派生命令（默认使用默认租户，不过滤）；`aggregateIds`（可选）只发出目标聚合 ID 匹配的派生命令，并在 `filteredOut` 中回报被过滤掉的数量；`partition`（可选，仅 `SHARDED` 任务）限定单个日志分区。
  - `now`（可选 ISO-8601 时间戳）**仅对本次调用生效**：设置 `tick.due` 并透传到本次派生的每条命令的 `scope.now`（包括跨集群节点转发的命令），不会修改节点全局时钟。
  - 手动运行通过节点级任务实例互斥门与共享定时器存储上的原子认领与常规周期触发协同。无论在哪个节点上运行，运行期间都会认领任务实例的 tick 定时器，并每隔 `wow.timers.claim-ttl` 的三分之一续期一次，因此在此期间常规 tick 不会发送该时段。常规循环或 `fire-timer` 持有期间过期的认领不会被接管，因为其时段可能仍在发送中：运行回答 `in-progress`，由实例所在分区的属主以该时段自身的 ID 重新发送，或在时段尚未到期时放回。同样，当 tick 定时器记录了其当前时段的一次失败发送（其结果可能未知，例如 `fire-timer` 的转发未及时收到回复，因此该 tick 仍可能提交）时，运行回答 `in-progress`，直到循环对该时段的重发提交、定时器推进到下一时段，或定时器被停放。按默认重试设置（`wow.timers.*`），已到期的时段约 511 秒的退避，另加每次发送本身的时间，目标以繁忙拒绝或失败账本无法记录停放时更长；尚未到期的时段要等到它的时间。在到达目标之前就被拒绝的发送同样会让运行等待，因为定时器无法将其区分开来。在实例的 tick 定时器上调用 `fire-timer` 会立即以该时段自身的 ID 重新发送。
  - 在认领之下，要调用处理函数的运行会先等待它之前的 tick：直到绑定到该任务的每个订阅（无论由哪个节点运行）都处理完任务实例最后一次已提交的 tick 之前，运行回答 `in-progress`，不运行任何处理函数。这适用于每一次调用处理函数的运行，无论是否带 `now` 或过滤条件。仍在处理或重试中的 tick 会让运行等到它结束；在任务某个处理函数下被停放的 tick 会让运行一直等到运维人员在 `/wow/ops/parked` 下重试或跳过该停放条目，此时 `reason` 会指明该处理函数；一次运行多个实例时，`reason` 只列出被占住的实例，单独运行其中一个时才指明处理函数。在不运行该订阅分区的节点上，最近一个检查点间隔（`wow.subscription.checkpoint-interval`，默认一秒）内处理完的 tick 尚不可见。因此，除非某个节点在未停止的情况下失去其租约或认领（暂停，或无法访问租约存储），手动运行与常规 tick 不会同时在同一实例上运行任务的处理函数。找不到可认领的 tick 定时器（已停放、已触发或已取消）的运行同样会做这项检查，但不持有任何认领，因此期间被重试的定时器可能在它旁边发送 tick。
  - 调用处理函数的运行，其命令使用自己的 ID，而不是 tick 的 ID，因此之后运行同一时段的常规 tick 不会与它们去重。处理函数不能把同一工作做两次的任务，应让处理函数按其目标的状态幂等（第二次的命令会被目标拒绝或不改变目标），或按 tick 的 `slot` 与 `due` 划分其工作窗口。对已到期的时段，不带 `now` 也不带过滤条件的运行，或在实例的 tick 定时器（`aggregate` 为 `schedule`，`tenantId` 与 `id` 取任务实例的值，`key` 为 `tick`）上调用 `fire-timer`，会像常规 tick 一样运行它：经由每个处理函数的订阅，一个 tick 接一个 tick，使用 tick 的 ID。
  - 带 `now` 或过滤条件（`aggregateIds`，或 `SYSTEM`/`SHARDED` 任务的 `tenantId`）的运行，以及对尚未到期时段的运行，会按注册顺序将绑定到该任务的每个处理函数各运行一次，其中一个失败不会阻止其他处理函数（回答 `failed`，任务有多个处理函数时指明失败的那个），且不移动时段，留给常规 tick 运行。
  - 无法运行的实例，例如事件日志已不再完整保存其历史的实例，不会阻止任务的其他实例。运行回答 `failed`，带上已运行实例的命令，`reason` 说明多少个实例中有多少个失败、是哪些（前十个的 id），以及第一个的原因；运行时抛出异常的实例，其异常都在节点日志里。存储不可用会结束这次运行。此前已有实例运行过，或自己失败过时，同样回答 `failed`，带上已发出的命令，并在 `reason` 中列出没有运行的实例；此前的实例都已停用或回答 `in-progress`，或此前没有实例时，回答 `503`。`SHARDED` 任务的实例 id 是 `<job>~<partition>~<n>`：用 `partition` 单独运行仍然缺少的那些，因为再次运行整个任务会用新的 ID 把先前的命令再发一遍。被 tick 占住的实例，它的工作可能已由那个 tick 完成。
  - 对已到期时段、不带 `now` 也不带过滤条件的运行，无论任务有几个处理函数，自己都不调用处理函数：它以 tick 的请求 ID 提交该时段自身的 tick，将任务推进到下一时段，并回答 `dispatched`，命令即这个 tick（运行多个分片时会说明发送了 tick 与在进程内运行的实例各有多少）。绑定到该任务的每个处理函数随后经由自己的订阅运行这个 tick，各有重试与停放；同一时段的常规 tick 会被去重。
  - 运行可能在已发出命令之后回答 `failed`。调用处理函数的运行发现自己的认领被其他节点持有时（运行它的节点暂停或时钟偏差超过认领时长的三分之二），会就地停止并回答 `failed`：列出的命令均已执行，但在结束前被停止的运行可能已发出未列出的其他命令，随后常规 tick 可能运行该时段。

- **`POST /wow/ops/schedules/fire-timer`**：立即原子认领、触发并结算聚合的待执行定时器，并同步回报结果（`executed`、`not-found` 及 `timerStatus` 如 `cancelled` / `fired`、`in-progress`、`parked` 或 `failed`）：

  ```json
  {
    "context": "eshop-ordering",
    "aggregate": "order",
    "tenantId": "(0)",
    "id": "order-1",
    "key": "payment-grace-period",
    "now": "2026-10-20T10:30:00Z"
  }
  ```

  - 例如，对未支付订单立即触发 `payment-grace-period` 会直接取消订单而无需等待宽限期，并原子结算该定时器，确保常规 `TimerLoop` 不会再次触发；对已支付订单触发则返回 `status: "not-found"`、`timerStatus: "cancelled"`，不做任何变更。
  - 指定 `now` 时，仅对该定时器触发命令的 `scope.now` 生效，不影响其他并发请求。

两个路由均要求身份认证与运维授权（`schedule/<job>` 上的 `wow.schedule.RunJob` 与 `<aggregate>/<id>` 上的 `wow.schedule.FireTimer`）：缺少决定运维命令的授权器（`CommandAuthorizer.operational` 或 CoSec）时返回 `403 wow.auth.forbidden`。只限于一个租户的调用方请求涉及所有租户的动作时也是如此：不带 `tenantId` 运行 `SYSTEM` 或 `SHARDED` 任务，以及触发这类任务实例的定时器（[涉及所有租户的动作](../operate/security#whole-service-actions)）。两者都只从请求体的 `tenantId` 读取租户：任务命令（例如 `enable-job`）用 `Wow-Scope` 指明租户，而这两个路由以 400 拒绝它；请求体里路由不接收的成员（例如 `aggregateID`）也以 400 拒绝，什么也不会运行。普通公开命令路由永远不接受外部传入的自定义时间。

## 测试 {#test-it}

测试一个会定时的决定，就随聚合的事件一起期望这个定时（[测试领域代码](./testing#scheduled-commands)）。任务用 `scheduleSpec` 针对真实的任务聚合测试：启用实例，拨动时钟，用 Saga 测试的期望检查它的处理函数派生的命令：

<!-- sample: examples/eshop/inventory/inventory-domain/src/test/kotlin/me/ahoo/wow/example/eshop/inventory/domain/stock/SupplierDeliverySagaTest.kt#test -->

```kotlin
@Test
fun `the morning job should receive yesterday's deliveries`() = scheduleSpec(
    handlers,
    start = Instant.parse("2026-10-20T00:00:00Z"),
) {
    enable("receive-deliveries")
    advanceTime(6.hours) {
        expectCommands(
            stock.ref(TENANT, "mug") to ReceiveStock(40),
            stock.ref(TENANT, "cap") to ReceiveStock(12),
        )
    }
    asked.assert().containsExactly(LocalDate.parse("2026-10-19"))
}
```

- `advanceTime` 拨动时钟并交出到期的触发；给了期望块时，一个都没有到期它就失败，所以写错的规则不会悄悄通过。没有期望块时，只有处理函数或任务命令抛出异常才会失败。`ticks` 列出已交出的触发。
- `reschedule` 和 `disable` 发送任务的其他命令；`enable`、`reschedule` 和 `disable` 可传 `tenantId` 或 `rule` 用于 `TENANT` 任务，按任务名作用于 `SHARDED` 任务的所有分区实例，也可传可选的 `partition` 操作或检查（`instanceOf`）单个分区。
- `whenTick` 不经过任务聚合，把测试自己的触发交给处理函数：时钟要拨很久才到的时间槽，或者设了 `skipped` 的触发。
