---
title: 定时命令
description: 将持久化定时器与领域事件原子提交——在聚合与 Saga 中按时间点、延迟或 Cron 预约命令，运行 @OnSchedule 周期任务，并用虚拟时钟测试。
outline: deep
---

# 定时命令

外部定时脚本与内存调度器极易与业务状态脱节：订单刚支付就被 Cron 误取消，或节点重启后丢失待触发提醒。在 Wow 中，**定时预约与产生它的领域事件在同一事务中原子提交**，随事件日志一起经受重启与租约切换，并携带确定性请求 ID，确保每个时间槽至多执行一次。

## 调度规则 {#schedule-rules}

使用 `ScheduleRule` 指定触发时机：

| 规则 | 触发时机 |
| --- | --- |
| `ScheduleRule.at(instant)` | 在精确时间点 `Instant` 触发一次 |
| `ScheduleRule.after(duration)` | 自本次提交起延迟 `duration` 后触发一次 |
| `ScheduleRule.cron(expression, timeZone, misfire)` | 按六段 Cron 表达式或宏（如 `@daily`）周期触发，默认 `UTC` 时区 |

每条定时计划归属于聚合下的一个字符串 `key`：对同一 `key` 再次设置会覆盖旧计划，取消则移除它。

## 在聚合决定中预约定时 {#schedule-from-a-decision}

在 `@OnCommand` 函数中调用 `scope.schedule(key, rule, command, target)`（省略 `target` 默认发给当前聚合）。下方示例在订单最后一件商品确认库存时，原子预约支付超时取消：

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

- **与事件原子提交：** 定时计划通过系统事件 `wow.schedule.ScheduleSet` 随业务事件一同落库（切勿手动构造 `ScheduleSet`/`ScheduleCancelled`，务必通过 `scope`）。非法 Cron、空时区、永不出现的日期（`0 0 0 30 2 *`）或负延迟会在提交前直接失败（`wow.command.failed`）；若规则来自用户输入，应先在领域中校验并返回业务拒绝。
- **安全取消：** `scope.cancelSchedule(key)` 取消未触发计划（若不存在则安全无操作）。若定时器刚好在支付前发出，目标聚合的状态守卫会正常拒绝 `CancelOrder`。
- **脱敏与契约：** 在 `@OnCommand(schedules = [...])` 中声明定时命令类以写入 Manifest。存储在事件里的命令在链路追踪、事件查询或事件流中会自动脱敏（[脱敏与可见性参考](../reference/masking-and-visibility)），而定时器实际投递的仍是完整命令。

## 在 Saga 中预约定时 {#schedule-from-a-saga}

任何 Saga 处理函数都可通过 `context.schedule(key, rule, command, id)`（或 `context.schedule(key, rule, request)`）与 `context.cancelSchedule(key, target)`（`import me.ahoo.wow.api.subscribe.schedule`）在目标聚合上预约或取消定时，并在 `@Sends(schedules = [...])` 中声明目标命令类（[编写 Saga](./sagas#schedule-a-command)）。

- 定时指令会在函数返回的命令之后，以系统命令 `wow.schedule.SetSchedule` 和 `wow.schedule.CancelSchedule` 发送。
- 对不存在或已删除聚合设置定时会返回业务拒绝（`wow.aggregate.not-found` / `wow.aggregate.deleted`，交由 `@OnRejected` 处理）；对已删除聚合取消定时则是安全空操作，不会导致滞后的 Saga 停放。
- 定时命令必须能通过 Wow JSON 完整往返序列化（不能包含非空 `WRITE_ONLY` 字段或无法反序列化的构造参数，否则立即返回 `wow.command.invalid`）。

## 定时命令如何投递 {#how-a-scheduled-command-is-delivered}

- **至少一次、绝不提前、至多决定一次：** 定时器按 `wow.timers.poll-interval`（默认 `1 秒`）轮询，携带确定性请求 ID：`wow:` 加一个 UUID，由设定它的请求、所属聚合、键、目标、命令类型推导，cron 规则再加上到期时间。所以同一次到期无论发送几次都是同一个请求（是哪一次到期可在 `command.schedule` 读取，其中合并错过的槽位数 `skipped` 在 `ScheduleContext.MAX_SKIPPED` 处停止，表示至少跳过了这么多），并继承预约提交的调用范围与因果链。
- **业务拒绝属正常守卫：** 目标拒绝到期命令（如已支付订单拒绝 `CancelOrder`）时，定时器直接正常结束，不重试、不触发 `@OnRejected`。
- **认准设定它的那次提交：** 每次发送还会带上那次提交的 `appendId`。若目标已持有这个请求，却来自另一次提交，或没有记录来源，说明它来自日志已丢失的历史（恢复过备份，或清空日志却保留了定时器）：命令不会执行，定时器在第一次尝试就停放，原因中写明两次提交。重试同一次到期会再次停放；跳过则取消该目标下所有已停放的定时器，周期性的也一样，之后须重新设定。发往另一上下文的命令改为停放在该上下文的命令入口（`wow.commands`），在那里跳过会丢弃这条命令，以及同一聚合在它之后被滞留的全部命令，直到最后一条：跳过前请先查看滞留了哪些命令，其中仍然有效的须重新发送。上下文的定时器须与其日志一起清空或恢复：日志重放或重新写入时，同一定时、同一版本留下的定时器行不会被替换，它保持原有状态，写明的仍是已丢失的那次提交。
- **失败重试与停放：** 发送遇到的技术故障默认重试 `wow.timers.max-attempts`（10 次，指数退避），耗尽后停放在 `wow.timers.sends` 等待人工处理（[停放的聚合](./failures#parked-aggregates)；目标繁忙则隔 1 秒重试且不扣减尝试次数）。删除聚合会自动取消其全部待触发定时。
- **滚动升级：** 存储的定时命令按宽容模式反序列化（丢弃未知字段），旧节点在设定或触发定时器时都会略去不认识的新字段（由定时器直接发往另一上下文旧节点时则会被目标入口拒绝）；当本服务 Manifest 调度的命令体新增字段时，`checkWowManifest` 与 `updateWowManifestBaseline` 会打印一条滚动升级提醒。请等旧节点全部升级完成后再预约包含新字段的命令（[升级部署](../operate/upgrades#your-code-the-contract)）。

## 运行周期任务 {#run-a-recurring-job}

对于不隶属单个聚合的周期作业（例如每日清晨同步供应商入库单），在 Saga 方法上标注 `@OnSchedule`（不可与 `@OnEvent`/`@OnRejected`/`@OnCommitted` 同时标注在同一函数上）：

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

`ScheduleTick` 提供 `tenantId`、`job`、`slot`（从 1 计数的槽位号）、`due`（应触发毫秒时间戳）、`skipped`（错过的槽位数）、`partition`（仅 `SHARDED` 任务）、`origin`（`LIVE`、`REPLAYED` 或 `MANUAL`）与 `aggregateIds`（[手动 `run-job`](#run-on-demand) 限定的 ID；常规触发、重放与未限定的运行均为 `null`）。错过槽位的计数在 `ScheduleTick.MAX_SKIPPED`（与 `ScheduleContext.MAX_SKIPPED`、`JobTicked.MAX_SKIPPED` 相同，均为 `100,000`）处停止：低于该上限为精确计数，等于该上限表示**至少**跳过了这么多槽位（调度仍会精确落到最新到期的槽位，不做估算）。每个任务由内置的 `<context>.schedule` 聚合驱动，经标准订阅交付给处理函数，天然具备确定性派生命令 ID、重试与停放。滚动升级或回滚期间，节点未声明的 `SHARDED` 任务会在下次触发时自动停用（待声明该任务的节点接手分区后再启用），而未声明的 `SYSTEM` 或 `TENANT` 任务会保持启用、按退避重试其触发定时器而不停放，并在 `schedules` 健康组件中报告为 `DEGRADED`，直到声明该任务的节点接手或运维发送 `disable-job`（永久移除上下文的最后一个任务前，请先趁其 HTTP 路由仍在时停用它）。

| `@OnSchedule` 配置 | 含义 |
| --- | --- |
| `name` | 上下文内唯一的任务名称（`[A-Za-z0-9_-]`） |
| `cron` | 六段 Spring Cron 表达式或宏（如 `@daily`）；星期步进（`*/2`）从周一开始计数 |
| `timeZone` | Cron 时区（默认 `UTC`；日内高频规则建议使用 `UTC` 避免夏令时重复小时暂停） |
| `scope` | `SYSTEM`（默认租户单实例）、`TENANT`（每租户一实例，经 `wow.schedule.EnableJob` 启用）或 `SHARDED`（每日志分区一实例，由分区属主本地执行） |
| `misfire` | `COALESCE`（默认：仅执行最新错过槽位，其余计入 `tick.skipped`，上限为 `ScheduleTick.MAX_SKIPPED`）或 `CATCH_UP`（逐一补跑所有错过槽位） |

无需重新打包，可在 `application.yaml` 中按任务覆盖规则、启停与重试（耗时较长的批处理任务应同时调高 `retry.timeout`、`retry.max-in-place-duration` 与 `stalled-after`）：

```yaml
wow:
  schedules:
    receive-deliveries:
      cron: "0 30 5 * * *"
      retry:
        max-attempts: 3
```

运维还可通过 `POST /<context>/schedule/{job}/wow.schedule.{enable-job,reschedule-job,disable-job}` 启停或改期（需运维授权；人工 `disable-job` 会跨重启持续保持禁用，直至显式调用 `enable-job`）。对于 `SHARDED` 任务，若仅部分分片实例接受了命令而其余实例失败或结果未知，宿主返回 `503 wow.command.unknown`（绝不作为拒绝返回），在扩展字段中附带 `taken` 与 `total` 计数并在 `detail` 中列出其余实例的原因——沿用同一请求 ID 重试会自动对已接受的实例去重。

## 按需立即运行任务或触发定时器 {#run-on-demand}

开启 `wow.http.ops.enabled: true` 后，Wow 在 `/wow/ops/schedules` 下提供两个需运维授权的按需接口，用于历史补跑、人工推进或联调验证（完整请求/响应契约见 [Ops 服务与控制台](../operate/ops-console)与 [HTTP API 参考](../reference/http)）：

- **`POST /wow/ops/schedules/run-job`**——立即执行一次 `@OnSchedule` 任务（可按 `tenantId`、`aggregateIds`、`partition` 过滤，或传入仅对本次生效的模拟 `now` 传递到 `scope.now` 而绝不改动节点时钟；事件流的物理 `commitTime`、派生出的相对 `after`/cron 定时以及 `@OccurredAt` 上界仍按节点时钟计算，若状态需要模拟决策时刻请写入事件字段），并通过定时器原子占坑与常规调度互斥协调：

```json
{
  "context": "eshop-inventory",
  "job": "receive-deliveries",
  "tenantId": "(0)",
  "aggregateIds": ["mug", "cap"],
  "now": "2026-10-20T06:00:00Z"
}
```

默认情况下，指定 `aggregateIds` 的运行会丢弃处理函数及其进程内 `@OnCommitted`/`@OnRejected` 回调所返回或预约的所有目标 ID 不在其中的派生命令（包括未指定 ID 的创建命令）。需要向其他聚合派生命令的处理函数，应先用 `tick.aggregateIds` 收窄源查询，再调用（`SagaContext` 的）`context.aggregateIdsHandled()` 保留这些命令；`tenantId` 过滤对这些命令依然生效。跨上下文命令按其声明的租户过滤（对端配置为固定租户的聚合仍会在对端落到其固定租户，跨上下文发送的异步回执也在本次手动运行范围之外执行），同步 `context.call` 则完全不受过滤：`tick.aggregateIds` 不为 `null` 时，请自行据此收窄。`tick.tenantId` 仅对 `TENANT` 任务或指明了 `tenantId` 的手动运行才是本次运行的租户，其余情况均为默认租户，`SYSTEM` 或 `SHARDED` 任务若据此收窄会漏掉所有其他租户。

- **`POST /wow/ops/schedules/fire-timer`**——原子认领、触发并结清指定聚合的待触发定时器（例如立即触发 `payment-grace-period` 取消未支付订单）：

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

若目标持有的该请求来自另一个来源提交，调用能告诉你什么，取决于目标在哪里：

- **在同一上下文**：调用返回 `FAILED` 并写明两个提交，定时器留在原来的时间点。到点后由它自己的发送停放，除非合并错过槽位的 cron 规则那时已移到更晚的槽位。
- **在另一上下文**：命令发往该上下文的命令主题，这边不等待目标。broker 确认后，调用即返回 `EXECUTED`，其中命令为 `SENT`，这个槽位也就用掉了。冲突只在那个上下文里看得到，命令停放在它的命令入口（`wow.commands`）：请先到那里查看，再认定命令已完成。

两个接口均要求 `CommandAuthorizer.operational`（或 CoSec 动作 `wow.schedule.RunJob` / `wow.schedule.FireTimer`），租户严格取自请求体 `tenantId`（拒绝 `Wow-Scope`）。只有运维角色还不够：

- **对 `SYSTEM` 或 `SHARDED` 任务的 `run-job`**，无论是否指明 `tenantId`，都要求可以跨作用域行事的调用方：处理函数为所有租户运行，`tenantId` 只把它们返回的命令限于一个租户（[涉及所有租户的动作](../operate/security#whole-service-actions)）。`TENANT` 任务由该租户的调用方运行；调用方在某个空间里行事时，任务实例要在同一个空间。
- **`fire-timer`** 要求调用方自己就可以修改该聚合，按聚合的所有者、空间与访问策略判断；读不到该聚合时答 `404`（与聚合不存在一样），能读但不能改时答 `403`（[授权命令](../operate/security#authorize-commands)）。

## 测试 {#test-it}

在 `aggregateSpec` 中使用 `advanceTime` 测试决定预约（[测试定时命令](./testing#scheduled-commands)），使用 `scheduleSpec` 测试 `@OnSchedule` 周期任务：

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

更多边界场景可使用 `reschedule`、`disable`、`instanceOf` 以及直接注入带 `skipped` 计数的 `whenTick`（详见[测试 DSL 参考](../reference/test-dsl)）。
