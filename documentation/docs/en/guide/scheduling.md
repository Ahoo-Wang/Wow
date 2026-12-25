---
title: Scheduled Commands
description: Schedule a command from a decision or a saga, at an instant, after a delay or by cron, and run recurring jobs with @OnSchedule; how they are delivered and tested.
outline: deep
---

# Scheduled Commands

Some things should happen later: an order that cancels itself if it is not paid in time, a reminder, a nightly import. Wow schedules commands as part of a commit, so a schedule is written with the events that set it, or not at all, and it survives restarts and handovers like the log does. This page schedules a command from an aggregate, from a saga, and runs a recurring job.

## When a schedule is due

`ScheduleRule` says when:

| Rule | Is due |
| --- | --- |
| `ScheduleRule.at(instant)` | At an instant |
| `ScheduleRule.after(duration)` | After a delay counted from the commit that sets it |
| `ScheduleRule.cron(expression, timeZone, misfire)` | Each time a cron expression matches, six fields or a macro such as `@daily`, read in `timeZone` (UTC by default) |

A schedule belongs to an aggregate, under a key. Setting the key again replaces it, and cancelling it removes it.

## Schedule from a decision

A command function schedules with the `DecideScope`. When the order's last product is confirmed, it schedules its own cancellation once the payment grace period has passed:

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

- `scope.schedule(key, rule, command, target)` sends `command` to `target`, this aggregate unless another ref is given. A ref names its tenant too, so one of another tenant's aggregate sends the command into that tenant, as a saga's `targetTenant` does, but to a type of a fixed tenant, which refuses another: which tenants a schedule reaches is the domain's to decide, so build the ref from what the aggregate holds, or check one from the command first. The schedule is committed with the decision's events, as the system event `wow.schedule.ScheduleSet`; a decision that only schedules commits just that. The event holds the command until it is sent, and wherever the event is read (a trace, an events query) or published, the command is masked as a body of its command type is, with only what the node's schema of that type declares ([Where masking stops](./queries#where-masking-stops)); the command the timer sends is the one scheduled, whole. A cron rule whose expression or time zone is blank or cannot be read, or that names no time that ever comes (`0 0 0 30 2 *`), and a delay before the commit (`ScheduleRule.after` of a negative duration) fail the command (`wow.command.failed`), and nothing is committed: a rule from input is checked by the domain before it is scheduled, so that it rejects it with a code of its own.
- `scope.cancelSchedule(key)` cancels it; for a key the aggregate keeps no schedule of, it changes nothing, as `wow.schedule.CancelSchedule` does. The order cancels `payment-grace-period` when it is paid. A command already sent is not recalled: its target's state guards it.
- A decision sets and cancels a schedule only through the scope. A `wow.schedule.ScheduleSet` or `wow.schedule.ScheduleCancelled` that a command function, an after hook or a rejection returns among its events, built by hand, would skip what the scope checks: it fails the command (`wow.command.undeclared-event`), naming the scope's call, and nothing is committed.
- The function declares the scheduled commands' classes in `@OnCommand(schedules = [...])`. The compiler cannot read the calls in a function's body, and the Manifest lists them by full type name. The declaration is what the Manifest says; the kernel does not refuse a schedule it leaves out.

## Schedule from a saga

A saga records the schedule in its `SagaContext`, from any of its handlers: `context.schedule(key, rule, request)` asks the request's target to schedule its command for itself, and `context.cancelSchedule(key, target)` cancels it. The runtime sends both after the commands the handler returns, in the order the handler called them, as the system commands `wow.schedule.SetSchedule` and `wow.schedule.CancelSchedule`. The target must exist; otherwise it rejects `wow.schedule.SetSchedule` or `wow.schedule.CancelSchedule` with `wow.aggregate.not-found`, which the saga's `@OnRejected` handler of that command gets (or parks the saga without one). On a deleted target, `wow.schedule.SetSchedule` is rejected with `wow.aggregate.deleted`, whereas `wow.schedule.CancelSchedule` still applies: it cancels the schedule if the deleted target keeps one and changes nothing otherwise, so a lagging saga cancelling a deleted aggregate's schedule does not park. The handler declares the scheduled commands' classes in `@Sends(schedules = [...])`: scheduling a class it does not declare fails the handling for good, and the aggregate parks at once ([Write a Saga](./sagas#schedule-a-command)). So does a cron rule that cannot be read or names no time that ever comes; a target that receives such a `wow.schedule.SetSchedule` rejects it (`wow.command.invalid`). A target stores what a schedule's command's class reads, each value as Wow's JSON writes it, which leaves a write-only value out, so a schedule refuses a command that holds one that is not null ([The Manifest](./manifest#the-compatibility-check)): the saga's handling fails, and a target that receives such a `wow.schedule.SetSchedule` rejects it (`wow.command.invalid`), as it rejects one whose command does not read as its class (`wow.command.malformed`) when the schedule is set, where it would fail only when it fired. It rejects as invalid, too, a command holding a value the two writings do not pair (an identity a generator gives at each writing, a class written as an array whose items are not its properties), and one whose stored command its class does not read back (a constructor parameter with no property), and a saga's or a decide function's schedule of such a command fails as one of a write-only value does.

## How a scheduled command is delivered

- It is sent **at least once, never early**, possibly a little late: after a handover or a backlog, and within the timers' poll interval, `wow.timers.poll-interval` (1 second by default).
- It is **decided once**. Its request id is the timer and the slot (`wow:timer#slot`), so sending it again is a duplicate the target recognizes. No caller's request id starts with `wow:`, so none can be committed first under a timer's. The target reads which slot it was sent for from `command.schedule`.
- The target **decides it on its state then**. A rejection is a normal guard, not a failure: a cancellation that arrives after the order was paid is rejected, the timer is done, and the rejection goes to no `@OnRejected` handler.
- A **technical failure** to send it is retried, `wow.timers.max-attempts` times (10 by default), then parked under `wow.timers.sends`, where an operator retries or skips it ([Parked aggregates](./failures#parked-aggregates)). A busy target is tried again a second later without spending an attempt ([How a command is retried](./failures#how-a-command-is-retried)).
- **A cron rule the firing node cannot read** (an expression or a time zone that node does not know) fails the attempt before its slot is sent, and is retried as a technical failure is: the timer stays at its slot, due again after the backoff, and is parked under `wow.timers.sends` only once its attempts are spent (about eight and a half minutes of backoff with the defaults: more when the ledger write at the park fails or a busy target is tried again, less when the timer has already failed sends, which count toward the same attempts). A rule is checked where it is set, so this happens to a rule stored by a node that reads more than the owner of the partition: a rolling upgrade that adds cron syntax, time-zone data that differs between nodes, or a rule stored before that check existed. A node that reads the rule and owns the partition before the attempts are spent fires the timer on its own. The entry names the schedule's key and the part that failed, never the rule's text. Nothing retries a parked timer automatically: retry the entry once a node that reads the rule owns the partition. Whether the timer is fired within its attempts or retried from the entry, its slot is judged against `wow.timers.expires-after` from when it was due before those unreadable-rule retries (so a slot already past `wow.timers.expires-after` expires and moves on to the next slot instead of being sent); a later slot a `COALESCE` rule coalesces into is judged from its own time.
- It carries the scope of the commit that scheduled it, and that commit as its causation.
- **Deleting an aggregate cancels its pending schedules.** A scheduled command is not part of the wait of the command that scheduled it.
- It is **read as its context's stored data**, leniently: a property its class no longer has is dropped, so a schedule set before a release removed one still fires. A stored command carries no revision, so a property a later release added is dropped alike: during a rollout, a node of the earlier release that fires a schedule a newer node set decides the command without that value, and it commits. Finish the rollout before scheduling a command with a new property, or add the property in one release and schedule with it from the next ([Upgrades](../operate/upgrades#your-code-the-contract)).

## Run a recurring job

A job that is not about one aggregate, such as a nightly import, is an `@OnSchedule` handler of a saga. It takes a `ScheduleTick` and, if it needs it, the `SagaContext`, and returns the commands it derives, as an `@OnEvent` handler does. Through the context it may also schedule and call. When its return type does not name the commands, it declares them in `@Sends(derives = [...])`, as any saga handler does. A job's handler is a handler of its ticks only: one that is also `@OnEvent`, `@OnRejected` or `@OnCommitted`, written on it or on the function it overrides, fails the build, naming both annotations. Every morning, the inventory receives the suppliers' deliveries of the day before into stock:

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

- **The tick.** `tenantId` is the instance's tenant and `job` the job's name. `slot` is the time that was due, counted from 1 since the instance was last enabled or rescheduled, and `due` when, in epoch milliseconds. `skipped` counts the slots before it that were missed while no node ran the job. `partition` is the instance's log partition, for a `SHARDED` job only.
- **The commands.** A job's commands go to its instance's tenant, as a saga's go to the tenant of its commit: `body.toCommandRequest(id)` names the aggregate `id` of the type that decides the body, in that tenant, as in the sample, and `targetTenant` in its block sends one to another tenant. Their ids come from the tick's execution, so handling the tick again sends the same requests.
- **The instance.** Each job is kept by the context's built-in aggregate `<context>.schedule`: a `SYSTEM` or `TENANT` instance's id is the job's name, and a `SHARDED` job has one instance per partition. Each time the rule is due it commits a tick, and the job's subscription, `<processor>.<function>` (or the function's `@Name`), hands it to the handler, retried and parked as any subscription is. A job whose handler a new version removes, the last of its context's included, is disabled at its instances' next tick, and their schedule cancelled.

`@OnSchedule` sets the job:

| Setting | Means |
| --- | --- |
| `name` | The job's name, unique in its context: letters, digits, `_` and `-` |
| `cron` | Six fields, as Spring's `CronExpression` reads them: `0 0 6 * * *` is 06:00 every day. A macro such as `@daily` is read too. A day-of-week step from `*` counts from Monday: `*/2` is Monday, Wednesday, Friday and Sunday (in earlier 10.0 release candidates, Sunday, Tuesday, Thursday and Saturday). A difference from Spring: `SUN-SUN` is Sunday alone, where Spring reads every day. During a rolling upgrade a job with such a step may run on the days of both readings, and a timer set before the upgrade runs once more on its earlier day |
| `timeZone` | The time zone `cron` is read in, UTC by default. In a zone with daylight saving, a local time that the end of it repeats runs once, the first time it comes. So a rule that repeats within the day (`0 */5 * * * *`, `0 0 * * * *`) pauses for the repeated hour, once a year, and `skipped` does not count the pause: leave such a rule in UTC |
| `scope` | `SYSTEM`, the default: one instance, in the default tenant, enabled by the node that owns its partition. `TENANT`: one instance per tenant, created by the system command `wow.schedule.EnableJob` in that tenant; the host never starts one, and each tenant may override the rule, its time zone and its misfire. `SHARDED`: one instance per log partition, in the default tenant, enabled and run by the partition's owner for its own partition's aggregates, each ticked once per slot with `tick.partition` set |
| `misfire` | `COALESCE`, the default: of the slots missed while no node ran the job, only the latest runs, and `skipped` counts the others. Its `due` is that slot's own time, a time the expression names; on its first attempt (and after unreadable-rule retries) `wow.timers.expires-after` judges it late from that time, while a slot retried after a failed send is judged from when the retry was due. Beyond 100,000 missed slots `skipped` is an estimate. `CATCH_UP`: each missed slot runs |

The host configures a job under `wow.schedules.<name>`, and only there, without a new build:

```yaml
wow:
  schedules:
    receive-deliveries:
      cron: "0 30 5 * * *"
      retry:
        max-attempts: 3
```

- `cron`, `time-zone` and `misfire` override the annotation's rule.
- `enabled: false` disables a `SYSTEM` or `SHARDED` job's instances, each time a node acquires their partition, a node's start among them. Set back, the next acquisition enables the instances it disabled, but not one an operator disabled. While it is false, an operator's `enable-job` lasts until the instance is next brought in line, when a node next acquires its partition. For a name only `TENANT` jobs have, it stops the node at startup, since each tenant enables and disables its own instance: to turn such a job off, send `disable-job` to its instance in each tenant.
- `retry.*` and `parked.*` are the retries of the job's subscription, over its handler's `@Retry` and `wow.subscription.*` ([Failures and Retries](./failures#give-a-handler-its-own-budget)). A run of the job is one attempt, cancelled after `retry.timeout`, 5 minutes by default, and its partition is reported stalled once it has run `wow.subscription.stalled-after` (1 minute). A batch job that legitimately runs longer raises both: `wow.schedules.<name>.retry.timeout` (or `@Retry(timeout)`; `0` for none) and `wow.schedules.<name>.stalled-after`, so that each of its runs neither times out nor turns the node's health degraded. A job's subscription configured under `wow.subscriptions` instead, or settings for a job no handler runs, stop the node at startup.

An instance's own rule comes before the host's: a tenant's of a `TENANT` job, or one an operator set with `reschedule-job`. It is kept by the instance, so it outlives a restart. So does an operator's disable: `disable-job` holds the instance (its `JobDisabled` is `held`) until an operator's `enable-job`, and no acquisition of its partition, nor `enabled: true`, enables it again. A disable that is not held is the host's: the configuration's, or that of a job a new version removed. A job's own handler that disables an instance disables it as the host does, not held, since the commands it derives keep the tick's operator.

A job's instances are brought in line by the node that acquires their partition, by that node's definition of the job: a job a new release adds is enabled once a node of that release acquires its instance's partition, and a changed default applies then. During a rolling upgrade, a node of the earlier release that acquires the partition brings the instance in line by its own definition, and logs what it changed; once the roll is over, the last owner's definition applies.

Jobs also take commands over HTTP, `POST /<context>/schedule/{id}/wow.schedule.<command>`: `enable-job`, `reschedule-job`, `disable-job`, always addressed by the job's declared name (never by a partition or a shard-derived id). For a `SHARDED` job, the host maps the job name to every partition's instance so enabling, rescheduling, or disabling acts on all of them together, and `wow.schedule.EnableJob` takes only `job` and an optional `rule` — never a `partition`. When only some of those instances take the command and others do not (or their outcome is unknown), the host answers `503` `wow.command.unknown`, never a rejection, with `taken` and `total` counts in the problem's extensions and the other instances' reasons in `detail`: retrying with the same request id deduplicates the instances that already took it, though an instance that refused it answers the same until its reason is dealt with. They are Wow's system commands, so the public port never allows them by default: a service refuses them (403 `wow.auth.forbidden`) unless an authorizer decides them, `CommandAuthorizer.operational { … }` or CoSec's, and then it decides. Under CoSec the action is `<context>:wow.schedule.EnableJob` (and the other job commands) on `schedule/<job>`, which a policy grants to the operators ([Action names](../operate/security#action-names)). A command to a `SYSTEM` or `SHARDED` job also takes a caller that may act across scopes, since it stops, starts or moves the job for every tenant ([Actions that concern every tenant](../operate/security#whole-service-actions)). The jobs' own commands, the sagas' and the commands ops sends on the internal port are not refused.

## Run a job or timer on demand {#run-on-demand}

For historical backfills, manual immediate advancement, or API verification against a deployed service, `wow.http.ops.enabled: true` serves two operational endpoints under `/wow/ops/schedules` alongside `/wow/ops/parked` and `/wow/ops/subscriptions`:

- **`POST /wow/ops/schedules/run-job`** runs an `@OnSchedule` job once through every handler bound to it and synchronously reports the effective `now` and every derived command's outcome (`committed`, `unchanged`, `duplicate`, `rejected`, `failed`, or `sent`), that it sent a due slot's tick (`dispatched`, below), or why nothing ran (`no-work`, `disabled`, `in-progress`, `failed`):

  ```json
  {
    "context": "eshop-inventory",
    "job": "receive-deliveries",
    "tenantId": "(0)",
    "aggregateIds": ["mug", "cap"],
    "now": "2026-10-20T06:00:00Z"
  }
  ```

  - `tenantId` (optional) selects the tenant's instance of a `TENANT` job (defaulting to the caller's tenant) and, for a `SYSTEM` or `SHARDED` job, keeps only derived commands targeting that tenant (defaulting to the default tenant, unfiltered); `aggregateIds` (optional) keeps only derived commands targeting those aggregate ids while counting skipped commands in `filteredOut`; `partition` (optional, `SHARDED` jobs only) targets a single log partition.
  - `now` (optional ISO-8601 instant) applies **to that call alone**: it sets `tick.due` and propagates to `scope.now` of every derived command (including commands forwarded across cluster nodes) without modifying the node's clock.
  - A manual run coordinates with regular ticks via both the node's per-job-instance execution gate and atomic timer claims in the shared timer store. The run claims the job instance's tick timer and renews the claim every third of `wow.timers.claim-ttl` for as long as it runs, whichever node it runs on, so the regular tick does not send that slot meanwhile. A claim that lapsed while the regular loop or a `fire-timer` held it is never taken over, since its slot may still be being sent: the run answers `in-progress`, and the owner of the instance's partition sends the slot again under its own id, or puts it back when it is not due. Likewise, while the tick timer records a failed send of its current slot (one whose outcome may be unknown, such as a `fire-timer` whose forward got no reply in time, so that tick may still commit), the run answers `in-progress` until the loop's resend of the slot commits and the timer moves on to the next slot, or the timer is parked. With the default retries (`wow.timers.*`) that is about 511 s of backoff for a due slot, plus the time of each send, more while its target refuses as busy or while the ledger cannot record the park; a slot not due yet waits for its time. A send refused before it reached the target holds the run the same way, since the timer cannot tell it apart. `fire-timer` on the instance's tick timer sends the slot again at once, under its own id.
  - Under its claim, a run that would call the handlers first waits for the ticks before it: until every subscription bound to the job, on whichever node runs it, has handled the job instance's last committed tick, the run answers `in-progress` and runs nothing. This holds for every run that calls the handlers, with `now` or a filter or not. A tick still being handled or retried holds the run until it ends. A tick parked under one of the job's handlers holds it until an operator retries or skips that parked entry under `/wow/ops/parked`, and the `reason` names the handler; that of a run of several instances names those that were held, and the handler when such an instance is run alone. On a node that does not run the subscription's partition, a tick handled within the last checkpoint interval (`wow.subscription.checkpoint-interval`, a second by default) is not seen yet. So a manual run and a regular tick do not run a job's handlers on the same instance at the same time, unless a node loses its lease or its claim without stopping (a pause, or its lease store out of reach). A run that finds no tick timer to claim (parked, fired or cancelled) is checked the same way but holds nothing, so a timer retried meanwhile can send a tick beside it.
  - The commands of a run that calls the handlers carry ids of their own, never the tick's, so the regular tick that later runs the same slot is not deduplicated against them. A job whose handler must not do the same work twice makes the handler idempotent by its target's state (a command its target refuses or leaves unchanged the second time), or windows its work by the tick's `slot` and `due`. For the due slot, a run with no `now` and no filter, or `fire-timer` on the instance's tick timer (`aggregate` `schedule`, the instance's `tenantId` and `id`, `key` `tick`), runs it as the regular tick does: through each handler's subscription, one tick after another, under the tick's ids.
  - A run with `now` or a filter (`aggregateIds`, or `tenantId` for a `SYSTEM` or `SHARDED` job), or of a slot not due yet, runs every handler bound to the job once, in the order they were registered, a handler that fails not stopping the others (the answer is `failed` and, for a job of several handlers, names it), and leaves the slot where it is for the regular tick.
  - An instance that cannot be run, such as one whose history the event log no longer holds whole, does not stop the job's other instances. The run answers `failed` with the commands of those that ran, and its `reason` says how many of how many instances failed and which (the ids of the first ten), with the first one's reason; the node's log has the failure of each whose run threw one. A store that is unavailable ends the run. Once an instance before it has run, or failed by itself, the answer is `failed` too, with the commands already sent and, in the `reason`, the instances not run; it is `503` when each instance before it was disabled or `in-progress`, or there was none. A `SHARDED` job's instance ids are `<job>~<partition>~<n>`: run what is still missing with `partition`, since a run of the whole job sends the earlier commands again, under new ids. An instance that a tick held may have its work done by that tick.
  - A run of a due slot with no `now` and no filter calls no handler itself, however many the job has: it commits the slot's own tick under the tick's request id, moves the job on to its next slot, and answers `dispatched` with the tick as its command (a run of several shards says how many dispatched their tick and how many ran in-process). Every handler bound to the job then runs the tick through its own subscription, with its retries and parking, and a regular tick of the same slot is a duplicate.
  - A run can answer `failed` after it has sent commands. When a run that calls the handlers finds its claim held by another node (it ran on a node that paused, or whose clock was off, for longer than two thirds of the claim), it stops where it stands and answers `failed`: the commands it lists were executed, but a run stopped before its end may have sent others that it does not list, and the regular tick may then run the slot.

- **`POST /wow/ops/schedules/fire-timer`** immediately claims, fires, and settles an aggregate's pending schedule and reports its outcome (`executed`, `not-found` with `timerStatus` such as `cancelled` or `fired`, `in-progress`, `parked`, or `failed`):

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

  - For example, firing `payment-grace-period` on an unpaid order cancels it immediately without waiting for the grace period, and settles the timer atomically so the regular timer loop will never fire it again; firing it on an already-paid order returns `status: "not-found"` with `timerStatus: "cancelled"` and changes nothing.
  - When `now` is given, it applies to `scope.now` of the fired command alone without affecting other concurrent requests.

Both routes require authentication and operational authorization (`wow.schedule.RunJob` on `schedule/<job>` and `wow.schedule.FireTimer` on `<aggregate>/<id>`): without an authorizer that decides operational commands (`CommandAuthorizer.operational` or CoSec), they answer `403 wow.auth.forbidden`. So do they to a caller confined to one tenant for what concerns every tenant: a run of a `SYSTEM` or `SHARDED` job without `tenantId`, and the timer of such a job's instance ([Actions that concern every tenant](../operate/security#whole-service-actions)). Both take the tenant from the body's `tenantId` alone: a `Wow-Scope`, by which a job command such as `enable-job` names its tenant, is refused with 400, and so is a member of the body the route does not take, such as `aggregateID`, with nothing run. Regular public command routes never accept a caller-supplied decision time.

## Test it

A test of a decision that schedules expects the schedule with the aggregate's events ([Test Domain Code](./testing#scheduled-commands)). A job is tested with `scheduleSpec`, against the real job aggregate: enable the instance, move the clock, and check the commands its handler derived, with the expectations of a saga's test:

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

- `advanceTime` moves the clock and hands over the ticks that fell due; given an expectation block, it fails when none did, so a wrong rule does not pass quietly. Without one, it fails only when a handler or a job command throws. `ticks` lists the ticks handed over.
- `reschedule` and `disable` send the job's other commands; `enable`, `reschedule` and `disable` take `tenantId` or `rule` for `TENANT` jobs, act on every partition of a `SHARDED` job by name, and optionally take `partition` to act on or inspect (`instanceOf`) a single partition.
- `whenTick` hands the handler a tick of the test's own, without the job aggregate: a slot the clock would take long to reach, or a tick with `skipped` set.
