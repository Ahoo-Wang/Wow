---
title: Scheduled Commands
description: Commit durable timers atomically with domain events — schedule one-shot delays, instants, or cron rules from aggregates and sagas, run recurring @OnSchedule jobs, and test them with a virtual clock.
outline: deep
---

# Scheduled Commands

External cron jobs and in-memory schedulers drift from domain state: an order gets paid right before a cron job cancels it, or a pod crash drops pending reminders. In Wow, **schedules are committed atomically with the events that create them**, survive restarts and lease handovers like the event log, and execute with deterministic request IDs so every slot runs at most once.

## Schedule rules

Choose when a schedule fires with `ScheduleRule`:

| Rule | Fires |
| --- | --- |
| `ScheduleRule.at(instant)` | Once, at an exact `Instant` |
| `ScheduleRule.after(duration)` | Once, after a delay counted from the scheduling commit |
| `ScheduleRule.cron(expression, timeZone, misfire)` | Repeatedly on a 6-field cron expression or macro (`@daily`), in `timeZone` (`UTC` by default) |

Every schedule belongs to an aggregate under a string `key`. Setting the same key replaces it; cancelling it removes it.

## Schedule from a decision

Call `scope.schedule(key, rule, command, target)` inside an `@OnCommand` function (defaulting `target` to the current aggregate). Here, an order schedules its own payment-timeout cancellation atomically with `OrderStockConfirmed`:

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

- **Atomic commit:** Schedules are persisted alongside your events via the system event `wow.schedule.ScheduleSet` (never construct `ScheduleSet` / `ScheduleCancelled` manually; always use `scope`). Invalid cron expressions, blank zones, impossible dates (`0 0 0 30 2 *`), or negative delays fail the command cleanly before commit (`wow.command.failed`) — validate user-supplied rules first to return a domain rejection.
- **Cancel safely:** `scope.cancelSchedule(key)` removes the pending timer (a no-op if absent). If a timer already fired just before payment arrived, the aggregate's own state guard rejects `CancelOrder` cleanly.
- **Masking & contract:** Declare scheduled command classes in `@OnCommand(schedules = [...])` for the Manifest. Stored scheduled commands are masked whenever exposed in traces, event queries, or streams ([Masking and Visibility](../reference/masking-and-visibility)), while the timer fires the full command.

## Schedule from a saga

Any saga handler can schedule or cancel timers on a target aggregate via `context.schedule(key, rule, command, id)` (or `context.schedule(key, rule, request)`) and `context.cancelSchedule(key, target)` (`import me.ahoo.wow.api.subscribe.schedule`, declaring scheduled classes in `@Sends(schedules = [...])`, [Write a Saga](./sagas#schedule-a-command)).

- Schedules execute after returned commands via `wow.schedule.SetSchedule` and `wow.schedule.CancelSchedule`.
- Scheduling on a missing or deleted aggregate rejects (`wow.aggregate.not-found` / `wow.aggregate.deleted`, routed to `@OnRejected`); cancelling on a deleted aggregate is a safe no-op so lagging sagas never park.
- Scheduled commands must round-trip cleanly through Wow's JSON (no non-null `WRITE_ONLY` fields or non-round-trippable constructors — rejected immediately as `wow.command.invalid`).

## How a scheduled command is delivered

- **At-least-once, never early, decided once:** Polled within `wow.timers.poll-interval` (`1 s` default) and sent with a deterministic request ID: `wow:` and a UUID derived from the request that set the schedule, its aggregate, key, target and command type, and, for a cron rule, the due time. Every send of one occurrence is so the same request (the occurrence is on `command.schedule`, whose `skipped` count stops at `ScheduleContext.MAX_SKIPPED` meaning at least that many slots were coalesced), inheriting the scheduling commit's caller scope and causation.
- **State-guarded rejections:** If the target rejects a fired command (e.g., an already-paid order rejecting `CancelOrder`), the timer settles cleanly with no retry and no `@OnRejected`.
- **Tied to the commit that set it:** Each send also names that commit by its `appendId`. When the target already holds the request from another commit, or with none recorded, it holds it from a history the log has lost (a restore, or a log emptied while its timers were kept): nothing runs, and the timer parks at its first attempt, with both commits in the reason. Retrying the same occurrence parks again. Skipping cancels every timer parked for that target, recurring schedules included, which must then be set again. A command to another context parks at that context's command intake (`wow.commands`) instead, where a skip drops that command and every later one held back behind it for the same aggregate, up to the last one held: check what is held before you skip, and send the later commands that are still valid again. Clear or restore a context's timers together with its log: a kept timer row of the same schedule and version is not replaced when the log is replayed or written again, so it keeps its status and still names the lost commit.
- **Retries & parking:** Technical send failures retry up to `wow.timers.max-attempts` (`10` default, exponential backoff) before parking under `wow.timers.sends` for operator action ([Parked aggregates](./failures#parked-aggregates); busy targets retry after `1 s` without spending attempts). Deleting an aggregate cancels its pending schedules automatically.
- **Rolling upgrades:** Stored scheduled commands read leniently (unknown properties dropped) both when an older node sets a timer and when it fires one (and a timer firing into another context's older node is rejected at intake); when a command scheduled by this service's Manifest gains a field, `checkWowManifest` and `updateWowManifestBaseline` print a rollout notice. Avoid scheduling commands with brand-new fields until older nodes finish rolling out ([Upgrades](../operate/upgrades#your-code-the-contract)).

## Run a recurring job {#run-a-recurring-job}

For context-wide recurring jobs not tied to a single aggregate (such as a nightly inventory feed), annotate a saga handler with `@OnSchedule` (a handler cannot combine `@OnSchedule` with `@OnEvent`/`@OnRejected`/`@OnCommitted`):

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

`ScheduleTick` provides `tenantId`, `job`, `slot` (1-based sequence), `due` (epoch ms), `skipped` (missed slots), `partition` (for `SHARDED` jobs), `origin` (`LIVE`, `REPLAYED`, or `MANUAL`), and `aggregateIds` (the ids a [manual `run-job`](#run-on-demand) is scoped to; `null` for live, replayed, and unscoped runs). Counting missed slots stops at `ScheduleTick.MAX_SKIPPED` (`ScheduleContext.MAX_SKIPPED`, `JobTicked.MAX_SKIPPED`, `100,000`): values below it are exact, while a `skipped` count equal to `MAX_SKIPPED` means **at least** that many slots were skipped (the schedule still fires at the exact latest missed slot, with no estimate). Every job is backed by the built-in `<context>.schedule` aggregate and delivers ticks through a standard subscription (with deterministic derived command IDs, retries, and parking). During rolling upgrades or rollbacks, a node that does not declare a `SHARDED` job disables its instances at their next tick (re-enabled when a node with the job acquires the partition), whereas an undeclared `SYSTEM` or `TENANT` job stays enabled with its tick timer retrying on backoff without parking and is reported (`DEGRADED`) in the `schedules` health component until a node declaring it takes over or an operator sends `disable-job` (before removing a context's last job, disable it while its HTTP routes still exist).

| `@OnSchedule` setting | Purpose |
| --- | --- |
| `name` | Unique job name within the context (`[A-Za-z0-9_-]`) |
| `cron` | 6-field Spring cron expression or macro (`@daily`); day-of-week steps (`*/2`) start on Monday |
| `timeZone` | Cron timezone (`UTC` default; prefer `UTC` for intra-day rules to avoid DST pauses) |
| `scope` | `SYSTEM` (1 instance in default tenant), `TENANT` (1 per tenant, enabled via `wow.schedule.EnableJob`), or `SHARDED` (1 per log partition, owned and run locally by each partition owner) |
| `misfire` | `COALESCE` (default: runs only the latest missed slot, reporting the rest in `tick.skipped` up to `ScheduleTick.MAX_SKIPPED`) or `CATCH_UP` (runs every missed slot) |

Override cron, timezone, misfire, enablement, or retries per job in `application.yaml` without rebuilding (for long-running batch jobs, raise `retry.timeout`, `retry.max-in-place-duration`, and `stalled-after`):

```yaml
wow:
  schedules:
    receive-deliveries:
      cron: "0 30 5 * * *"
      retry:
        max-attempts: 3
```

Operators can also enable, reschedule, or disable jobs via `POST /<context>/schedule/{job}/wow.schedule.{enable-job,reschedule-job,disable-job}` (protected by operational authorization; `disable-job` holds the job disabled across restarts until an explicit `enable-job`). For a `SHARDED` job, when only some shard instances take the command and others fail or have an unknown outcome, the host answers `503 wow.command.unknown` (never a rejection) with `taken` and `total` counts in extensions and the other instances' reasons in `detail` — retrying with the same request id deduplicates instances that already took it.

## Run a job or timer on demand {#run-on-demand}

When `wow.http.ops.enabled: true` is configured, Wow exposes two operationally authorized endpoints under `/wow/ops/schedules` for historical backfills, manual advancement, and testing (see [Ops Service and Console](../operate/ops-console) and [HTTP API Reference](../reference/http) for full request/response contracts):

- **`POST /wow/ops/schedules/run-job`** — runs an `@OnSchedule` job once (optionally scoped by `tenantId`, `aggregateIds`, `partition`, or a per-call simulated `now` that propagates to `scope.now` without touching the node clock; physical stream `commitTime`, relative `after`/cron follow-up schedules, and `@OccurredAt`'s upper bound remain on the node clock, so carry the decision time on the event if domain state needs it), coordinating with live ticks via atomic timer claims:

```json
{
  "context": "eshop-inventory",
  "job": "receive-deliveries",
  "tenantId": "(0)",
  "aggregateIds": ["mug", "cap"],
  "now": "2026-10-20T06:00:00Z"
}
```

By default, a run with `aggregateIds` drops every returned, scheduled, and in-process `@OnCommitted`/`@OnRejected` derived command whose target id is not listed (including creations without an id). A handler that derives commands for other aggregates narrows its source queries to `tick.aggregateIds` and calls `context.aggregateIdsHandled()` (on `SagaContext`) to keep them; the `tenantId` filter stays enforced on those commands. Cross-context commands are filtered by the tenant they name (a peer aggregate configured with a fixed tenant still resolves to that tenant on the peer, and asynchronous receipts from cross-context sends run later outside the manual run's scope), and synchronous `context.call` invocations are not filtered: narrow them by `tick.aggregateIds` when it is not `null`. `tick.tenantId` is the run's tenant only for a `TENANT` job or a manual run that names a `tenantId`, and otherwise the default tenant: a `SYSTEM` or `SHARDED` job that narrows by it skips every other tenant.

- **`POST /wow/ops/schedules/fire-timer`** — atomically claims, fires, and settles a specific aggregate's pending timer immediately (for example, triggering `payment-grace-period` on demand):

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

What the call can tell you when the target holds the request from another source commit depends on where the target is:

- **In the same context**, the call answers `FAILED` with both commits and leaves the timer at its slot. The slot's own firing then parks it, unless a coalescing cron rule has moved on to a later slot by then.
- **In another context**, the command goes to that context's command topic and nothing waits for the target. The call answers `EXECUTED`, with the command `SENT`, once the broker acknowledges it, and the slot is spent. The conflict shows up only in that context, where the command parks at its command intake (`wow.commands`): check there before you take the command as done.

Both routes require `CommandAuthorizer.operational` (or CoSec actions `wow.schedule.RunJob` / `wow.schedule.FireTimer`) and take tenant scope strictly from the JSON body's `tenantId` (never `Wow-Scope`). An operator's role is not enough by itself:

- **`run-job` on a `SYSTEM` or `SHARDED` job** takes a caller that may act across scopes, with a `tenantId` or without: the handlers run for every tenant, and `tenantId` only keeps the commands they return to one ([Actions that concern every tenant](../operate/security#whole-service-actions)). A `TENANT` job is run by a caller of its tenant, in the instance's space when the caller acts in one.
- **`fire-timer`** takes a caller that may change the aggregate itself, by its owner, its space and its access policy; it answers `404` when the caller may not read the aggregate (as for an aggregate that is not there) and `403` when the caller may read but not change it ([Authorize commands](../operate/security#authorize-commands)).

## Test it {#test-it}

Test decision schedules in `aggregateSpec` with `advanceTime` ([Scheduled commands](./testing#scheduled-commands)), and test `@OnSchedule` jobs with `scheduleSpec`:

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

Use `reschedule`, `disable`, `instanceOf`, and `whenTick` (to inject a specific `ScheduleTick` with `skipped` directly) for edge cases; see [Test DSL Reference](../reference/test-dsl).
