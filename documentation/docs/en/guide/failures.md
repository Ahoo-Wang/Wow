---
title: Failures and Retries
description: Per-aggregate failure parking keeps healthy traffic flowing when a handler hits a poison pill — configure @Retry budgets, failure classification, FailureDescriber redaction, and safe testing.
outline: deep
---

# Failures and Retries

In traditional message consumers, a single poison-pill record forces a bad choice: stall the whole partition for everyone, or drop the message into a dead-letter queue and break per-entity ordering. Wow solves both with **per-aggregate parking**: when a saga, projection, or reactor exhausts its retries, **only the failing aggregate is parked in the failure ledger**, while every other aggregate in the partition keeps flowing uninterrupted.

This guide covers configuring retry budgets, classifying failures, inspecting safe failure records, and testing retry paths. For the conceptual model, see [Subscriptions, Failures and Replay](../concepts/subscriptions#failures-park-one-aggregate); for the full cross-layer retry matrix, see [Retry and Idempotency](../reference/retry-and-idempotency).

## What happens when a handler throws

1. **In-flight retry:** The runtime retries up to `5` attempts (`100 ms` initial backoff, `2×` multiplier, capped at `5 s`), bounded in total by `max-in-place-duration` (`5 min` default; `0` disables it). Each attempt is bounded by `timeout` (`5 min` default; `0` disables it) and always finishes once started, so a hanging handler parks after one timeout (~5.5 min) — and an attempt starting just before the bound finishes before parking (about 5–10 min worst case by default). Attempts running longer than `stalled-after` (`1 min` default) mark the partition stalled in health checks (`wow.subscriptions.[<context>.<name>].stalled-after`, [Troubleshooting](../operate/troubleshooting#a-subscription-is-stalled-in-a-partition)).
2. **Park one aggregate:** Once attempts are spent, Wow records the subscription, aggregate, stopped version, and redacted error in the failure ledger. Later events for *that aggregate* wait; every other aggregate proceeds normally.
3. **Automatic long-horizon retries:** Recoverable parked aggregates retry up to `10` times starting after `3 min` and doubling (~2 days total). Unrecoverable failures skip automatic retries and wait for an operator.
4. **Operator retry or skip:** From the [Ops Console](../operate/ops-console), operators fix the root cause and either **retry** (replaying from the stopped version in order) or **skip** (advancing past the held events).

::: tip Business rejections are not crashes
A proven rejection of a saga's derived command (at `COMMITTED`/`HANDLED`, or `wow.command.request-voided`, including an uncaught `CommandRejectedException` from `context.call`) is never retried — it routes straight to `@OnRejected` ([Handle a rejection](./sagas#handle-a-rejection)), or parks the source aggregate immediately if unhandled. An unproven admission refusal (such as an authorization denial, a `CommandTransformer` rejection or post-transform validation refusal, a sharded job refusal, or an unlocatable target at `ACCEPTED`) is treated as `wow.command.unknown` and retried within budget before parking so `@OnRejected` never compensates for an in-flight or committed attempt. When an admission validator refuses an **id-less creation** (no aggregate ID), Wow atomically voids its deterministic request ID (`wow.command.request-voided`) so an earlier in-flight attempt can never commit later; if such an unhandled creation parks due to a defective validator, retrying the parked event after fixing the validator will continue to see `wow.command.request-voided` — recover by **skipping** the parked event (and triggering replacement work if needed), or assign an explicit deterministic aggregate ID on the creation command whenever operator fix-and-retry after parking is required. Inside a projection or reactor, `CommandRejectedException` is treated as a normal handler failure.
:::

## Give a handler its own budget {#give-a-handler-its-own-budget}

Annotate a processor class or individual handler with `@Retry` (handler settings override class settings field by field):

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

| Setting | Purpose | Default |
| --- | --- | --- |
| `maxAttempts` | Total attempts (`≥ 1`) | `5` |
| `initialBackoff` | Delay after first failure | `100ms` |
| `multiplier` | Backoff growth factor (`≥ 1`) | `2.0` |
| `maxBackoff` | Maximum delay between attempts | `5s` |
| `timeout` | Per-attempt time limit (`0` = unlimited) | `5m` |
| `unrecoverable` | Exception classes that park immediately without retrying | Empty |
| `recoverable` | Exception classes retried within budget (even if a classifier would pause) | Empty |
| `systemic` | Downstream outage exceptions that pause the partition instead of parking aggregates | Empty |

Durations accept Kotlin (`500ms`, `1m 30s`) or ISO-8601 (`PT10S`) syntax.

**Timeout & concurrency rules to keep in mind:**
- **Make handlers idempotent with `context.invocationKey`:** A timed-out or interrupted attempt may have already completed on the remote server.
- **Keep `timeout` above transport/store timeouts** (`~3 min` for Kafka producer delivery, `30 s` for store calls, `35 s` for peer calls) unless the handler itself only calls fast downstream APIs — otherwise a broker outage looks like per-aggregate timeouts instead of a systemic pause.
- **Use structured concurrency (`coroutineScope { async { … }.await() }`):** Unstructured coroutines can lose exceptions, rejections, or schedules. For `@Blocking` handlers on virtual threads, avoid uninterruptible locks or `FileChannel`-backed embedded DBs (interrupting a `FileChannel` closes it for all callers).

Override `@Retry` at runtime without rebuilding via `application.yaml` (misspelled subscription keys fail startup fast; jobs configure under `wow.schedules.<job>.retry.*`):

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

## How a failure is classified {#how-a-failure-is-classified}

Before counting an attempt or parking an aggregate, Wow classifies every thrown exception:

| Class | Typical causes | Runtime action |
| --- | --- | --- |
| **Unrecoverable** | Listed in `@Retry(unrecoverable)`, `UnrecoverableHandlingException`, permanent broker/store rejection (e.g., payload too large), undeclared `@Sends` command | Parks immediately; skips automatic parked retries (operator action only) |
| **Recoverable** | Most application and transient exceptions, handler `timeout`, version gap, undecodable record | Retries within `@Retry` budget, then parks the aggregate |
| **Systemic** | Listed in `@Retry(systemic)`, unreachable store/broker, a store call PostgreSQL cancelled at its statement or lock timeout (a query past its own budget, or a cancellation of a handler's own JDBC statement, stays recoverable), auth rejection by broker, or 3 aggregates failing in a partition within `10 s` with no success (`wow.subscription.systemic.*`) | **Pauses the whole partition** and probes (`1 s → 30 s`) until healthy — zero aggregates spend budget or park during a real outage where nothing succeeds; an entry that keeps failing systemic while other aggregates resume the partition parks once its own attempts and capped pause share reach `max-in-place-duration` |
| **Backpressure** | `429 wow.command.busy`, wait timeout, query bulkhead limit | Retries (`100 ms → 10 s` with jitter / `Retry-After`) without spending handler attempts; halves live or parked-retry concurrency separately on refusal; parks after 20 consecutive refusals (`wow.subscription.backpressure.max-attempts`) or once waits/attempts reach `max-in-place-duration` |

**Classification precedence:** Wow's own framework invariants run first (so listing `IllegalStateException` or `IllegalArgumentException` in `@Retry` never misclassifies a missing `@Sends`, a version gap, a non-contiguous history, or a rolling-upgrade unknown-event or newer-revision decode mismatch — and an aggregate's own framework failure, including a read or command answered `wow.aggregate.history-incomplete`, stays recoverable without pausing the partition) → handler's `@Retry` lists (most specific class wins; tie breaks `recoverable` then `systemic`) → application `FailureClassifier` beans → backend/client module classifiers → built-in SPI rules → default `Recoverable`. Note that if a saga's command hits a permanent store refusal (such as exceeding MongoDB's 16 MiB document limit), running on the saga's own node surfaces the refusal directly so the aggregate parks immediately, whereas forwarding across nodes reports `wow.command.failed` (recoverable — retried within budget, then parked).

::: tip Classify long downstream outages as `systemic`
Inferred pauses (triggered by 3 failing aggregates) expire after `wow.subscription.systemic.max-inferred-pause` (`1 min`) so a handler bug affecting multiple aggregates cannot stall a partition forever. If your handler calls an external downstream that may be down longer than 1 minute, list its outage exception in `@Retry(systemic = [...])` or register a `FailureClassifier` bean so the partition stays cleanly paused until the downstream recovers.
:::

## Parked aggregates {#parked-aggregates}

The failure ledger lives in the service's own store alongside checkpoints. Configure long-horizon retries globally under `wow.subscription.parked.*` or per subscription under `wow.subscriptions.[<context>.<processor.function>].parked.*`:

| Setting | Purpose | Default |
| --- | --- | --- |
| `max-retries` | Automatic retries for recoverable parked aggregates (`0` disables) | `10` |
| `initial-backoff` | Delay before first parked retry (doubles each time) | `3 min` |
| `claim-ttl` | Lease duration for a single parked retry attempt | `2 min` |

Manage parked entries across all services in the [Ops Service and Console](../operate/ops-console) (with optional park webhooks). The same console also displays operator-only system entries that never auto-retry: parked timers (`wow.timers.sends`), skipped access walks (`wow.access.walk`), failed snapshot rewrites (`wow.snapshot.rewrite`, or `wow.snapshot.rewrite:<store>` for non-default snapshot stores), and detached `accepted` commands without a Kafka command topic that still failed after the node's bounded retries (`wow.commands.accepted`, `skipOnly` with no command body stored and holding no later command or subscription back; while the failure ledger store is unreachable, lost entries buffer in memory within a bound and mark `executor` health `DEGRADED` until written, or until restart once any entry overflows).

When an operator triggers a **retry** after fixing the cause, Wow streams events from the stopped version in bounded memory pages (512 entries on logs / 512-version reorder window on state topics) without spending automatic retries. **Skip** resolves the entry and discards held events once settled in the subscription.

### A version a state topic did not deliver {#version-gap}

Subscriptions reading another context's Kafka state topic track the last seen version of the 4,096 most recent aggregates per partition. If a record arrives *above* the expected next version, Wow parks the aggregate immediately (`wow.subscription.version-gap`) without spending handler attempts:

```text
me.ahoo.wow.runtime.subscription.VersionGapException: 'wow.subscription.version-gap' an earlier version of the aggregate
  was not delivered wait and a late record resolves it in order or retry by hand to accept the gap and go on from the next
  version or skip to drop what it holds
```

- **Wait:** Automatic retries re-scan within a 512-version reorder window; if the missing record arrives late, it processes in order and clears the park.
- **Retry by hand:** Operator retry accepts the gap if the version is permanently gone (e.g., skipped on the publisher) and continues from the next available version.
- **Skip:** Discards all held records for that aggregate.

### What a parked aggregate records {#what-a-parked-aggregate-records}

Parked failure reasons leave the service (ops routes, console, webhooks), so **Wow never copies raw exception messages that might leak PII or secrets** (like card numbers or unique keys). Instead, it records `<ClassName>: <structured description>` plus up to three causes:

```text
me.ahoo.wow.kernel.UnreadableEventException: event 'shop.order.Placed' revision 1 not readable;
  caused by tools.jackson.databind.exc.MismatchedInputException: cannot read 'quantity' as int
```

Descriptions come only from:
1. **`FailureDescriber` beans** (built-in for Jackson, JDBC, MongoDB, Kafka, ClickHouse; register your own Spring beans for custom client exceptions using structured `FailureDescription` fields — never free text).
2. **Caller-facing messages** (`WowProblemException` and domain rejections, which must never contain sensitive values).
3. **Class name alone** for all other exceptions (their messages remain in the node's private logs).

A partition's pause reason, in the ops routes and on observers, is built the same way, never from an exception's message.

**What the node's log holds:** an exception no describer knows, such as your handler's or your `@Upgrade`'s own, is logged whole, message included. One a describer knows — a driver's, a client's or a codec's, itself, as a cause, or suppressed — may quote the value that failed, so it is logged as the reason above with every class name, stack trace, cause and suppressed exception, but none of the messages, including those of exceptions wrapping it. A command's failure is judged by the built-in describers and those of the modules on the class path; your own `FailureDescriber` beans apply to subscriptions, the command intake, timers and rebuilds.

Because custom application exceptions are recorded by class name alone, create dedicated exception classes named after what failed instead of throwing generic `IllegalStateException`s:

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentGateway.kt#unreachable -->

```kotlin
/**
 * The payment gateway could not be reached: a technical failure, which a retry may get past. A parked payment's reason
 * records a failure of the application's own by its class name alone, never its message, which names the payment; so
 * the class says what failed, and the message stays in the node's log.
 */
class PaymentGatewayUnreachableException(message: String) : IllegalStateException(message)
```

## How a command is retried {#how-a-command-is-retried}

Commands are also protected by idempotent retries at every layer — HTTP callers (`Wow-Request-Id`), `CommandClient` (`wow.peer.retry.*`), kernel optimistic-concurrency conflict retries (up to 3 attempts before `409 wow.command.contended`), sagas, timers (`wow.timers.max-attempts`), and Kafka command intake. Because every retry carries the same request ID, targets execute each command at most once (for commands handled by a `CommandTransformer`, retries of the same command type naming the same aggregate — or none, regardless of body target — return as duplicates rather than `409 wow.command.request-id-reused`, see [Reject in a transformer](./rejections#reject-in-a-transformer)).

See [Retry and Idempotency](../reference/retry-and-idempotency) for the complete cross-layer retry table, unknown-outcome recovery (`503 wow.command.unknown`), and duplicate-detection rules.

## Test it {#test-it}

Use `expectRetried()`, `expectParked(attempt)`, and `whenRedelivered()` in `reactorSpec` / `projectionSpec` / `sagaSpec` to verify both classification and idempotency without waiting out real backoffs:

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
