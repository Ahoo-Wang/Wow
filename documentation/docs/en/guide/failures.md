---
title: Failures and Retries
description: What happens when a handler fails, how to give it its own retry budget and timeout, how failures are classified, how a command is retried at each layer, and how parked aggregates are retried or skipped.
outline: deep
---

# Failures and Retries

A saga, a projection or a reactor will sometimes fail: the mail service is down, a row violates a constraint, a bug meets a value nobody expected. Wow neither skips the event nor stops the subscription. It retries the handler, and when that does not help, it parks the one aggregate the handler failed on, while the subscription goes on with every other aggregate. This page shows how to tune that for a handler. [Subscriptions, Failures and Replay](../concepts/subscriptions#failures-park-one-aggregate) explains the model.

## What happens when a handler throws

1. **Retry.** The handler is called again within its retry budget: 5 attempts in all, waiting 100 ms after the first failure and twice as long after each next one (the `multiplier`, 2), up to 5 s. An attempt runs at most 5 minutes, unless the handler sets its own `timeout` (`0` for none): a longer one is cancelled and counts as a failed attempt. It is cancelled no sooner than its timeout and no later than a tenth of it after (at least 100 ms): a 10-second timeout ends an attempt by 11 seconds. An attempt that legitimately runs longer than 1 minute shows its partition as stalled, and degrades its subscription's health, on every run until the handler's own `stalled-after` is raised: `wow.subscriptions.[<context>.<name>].stalled-after`, or a job's `wow.schedules.<job>.stalled-after` ([Troubleshooting](../operate/troubleshooting#a-subscription-is-stalled-in-a-partition)).
2. **Park.** When the budget is spent, the subscription records in the failure ledger the subscription, the aggregate, the version it stopped at and the error. The aggregate's later events wait; every other aggregate goes on.
3. **Retry later.** The parked aggregate is retried over a longer horizon: 10 times, the first 3 minutes after it parked, each next one twice as long after the previous one started, about two days in all. Each retry runs the handler again with its whole budget. A failure that no retry can change, an unrecoverable one, is not retried this way.
4. **Retry or skip.** When those retries are spent too, the aggregate waits for an operator, who retries it, reading its stream again from the version it stopped at, or skips it, moving past the events it held back without handling them.

A rejection of a command a saga derived is not a failure: it is never retried and goes to the saga's `@OnRejected` handler ([Write a Saga](./sagas#handle-a-rejection)). Without a handler for it, the rejection parks the saga's source aggregate, whatever context the command went to, where 9.x logged a failed derived command and went on: a command to another context always asks for its rejection's receipt, which parks the aggregate when it comes back. The same goes for a `CommandRejectedException` a saga's handler lets through from `context.call`: it goes to the `@OnRejected` handler of the command it called. Without one, or when it comes from a `CommandClient` the handler uses, it parks the aggregate at once, without a retry. In a projection or a reactor, a `CommandRejectedException` is a failure like any other: retried, then parked.

A rejection that comes back while its source aggregate is already parked parks it anew: a later failure time, and, when it is parked from the rejected execution's version, the rejection's reason. This holds on whichever node of the service reads the receipt, which need not be the node that retries the aggregate. A retry that is running when the rejection is read, for example one that derived the rejected command again, ends with the aggregate still parked. On another node it answers that the aggregate is parked; on the node that reads the rejection it answers that it resolved the aggregate, which parks again right after. A skip that names the earlier failure time, such as one sent from what the console showed before, is refused, because the aggregate is now parked for another failure; a retry or a skip an operator asked for the earlier parking, and that has not run yet, is cleared with it. A copy of a receipt that the node which read it reads again at the same place changes nothing, unless that node has restarted or answered more than 4,096 rejections since. A copy that another node reads after the receipts partition moved to it, or that the other context sends again after a crash of its own, moves the failure time as a new rejection would.

## Give a handler its own budget

A handler that calls a slow or flaky system needs a budget of its own. `@Retry` on a processor class applies to all its handlers; on a handler, it overrides its processor's, setting by setting:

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

| Setting | Means | Default |
| --- | --- | --- |
| `maxAttempts` | The calls in all, at least 1 | 5 |
| `initialBackoff` | The wait after the first failure | 100 ms |
| `multiplier` | How many times longer each next wait is than the one before, at least 1 | 2 |
| `maxBackoff` | The longest wait between attempts | 5 s |
| `timeout` | How long one attempt may run: a longer one is cancelled and counts as failed; `0` for none, an attempt running as long as it takes | 5 min |
| `unrecoverable` | Exception classes that park the aggregate at once, without a retry | |
| `recoverable` | Exception classes that are retried within the budget, even where the subscription would take them for an outage | |
| `systemic` | Exception classes that are an outage, not the aggregate's: a downstream the handler calls that is down. They pause the partition, as [below](#how-a-failure-is-classified) | |

Durations are written as Kotlin durations (`500ms`, `2s`, `1m 30s`) or ISO-8601 (`PT2S`). A setting left out comes from the processor's `@Retry`, else from the host's `wow.subscription.retry.*`, whose defaults the table gives. A handler's own lists of exception classes replace its processor's.

A `@Blocking` handler runs on a virtual thread, which the timeout interrupts, and so does the node's stop: a call blocked where an interrupt reaches (a sleep, a blocking queue, `Lock.lockInterruptibly`, a read or write of a socket, as a JDBC driver's or an HTTP client's) throws, and the attempt ends. The interrupt also closes a `FileChannel` the call was using: an embedded database that keeps its files open that way (H2, say) is closed for every user, so keep such a call out of a handler that may time out, or give it no timeout. A handler that swallows the interrupt, waits on a monitor (`synchronized`) or `Lock.lock`, or runs without ever blocking, runs on: its attempt ends only when it returns, and no second attempt of its aggregate starts beside it. Once any attempt has run `wow.subscription.stalled-after` (1 minute), its partition is reported stalled: `wow.subscription.stalled`, a `stalled` detail in the node's health and a WARN line ([Troubleshooting](../operate/troubleshooting#a-subscription-is-stalled-in-a-partition)). In the middle of a JDBC transaction the interrupt closes the connection's socket: the statement fails, the transaction is not committed (the database rolls it back as the connection drops), and the pool discards the connection. A commit the interrupt cuts off in flight may have committed or not, as with any reply that is lost: write so that the retry may meet a write already done, keyed by the handling (`context.invocationKey`) or by the event's version, as a projection does.

A handler that catches the cancellation of its timeout and returns normally afterwards has done its work and is still answered as timed out: its attempt ended cancelled, so it is retried. A handler runs at least once, as with any timeout.

A coroutine a handler launches on its own context (`CoroutineScope(currentCoroutineContext()).launch { … }`) is part of its attempt: the attempt ends only once it has finished, within the same timeout, and an exception it throws fails the attempt, which is retried and then parked like any other. One that ends with a `CancellationException`, its own `withTimeout` running out for instance, has not failed by Kotlin's rule: the attempt goes on without its work. Nor is what such a coroutine does the handler's own: in a suspending handler, a saga's call rejected in it may not reach the `@OnRejected` handler, and a schedule it sets after the handler returned is lost. So run concurrent work in a `coroutineScope { … }` inside the handler, and await it (`async { … }.await()`): its failures, cancellations and rejections are then thrown in the handler, and its schedules are set before the handler returns.

The default of 5 minutes stays above what Wow's own work in a handler may take before it fails in its own class. A send to Kafka (the transport sink, the command intake's receipts, a saga's commands to another context) waits up to about 3 minutes for the broker (the producer's `delivery.timeout.ms` and `max.block.ms`) before it fails as an outage, which pauses the partition; a store call fails within 30 s, a saga's call to a peer within 30 s. A handler timeout below 3 minutes would end such an attempt first, as its aggregate's own failure, which pauses nothing, and park the sink's aggregates during a broker's outage; one below 30 s ends a hung store call or peer call first in the same way. A handler that never returns now parks its aggregate after its 5 attempts, about 25 minutes, during which its entry holds the subscription's position in the partition. Set a shorter timeout for a handler you know to be quick, and a longer one, or `0`, for one that legitimately runs longer.

The host overrides the annotation per subscription, setting by setting, without a new build. A subscription's key is its context's name and its own, `<context>.<processor.function>`:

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

A key that names no subscription of the node stops it at startup, so a misspelled one does not go unnoticed. The host classifies no exception: the lists are the handler's. A job's subscription is configured under its job instead, `wow.schedules.<job>.retry.*` ([Scheduled Commands](./scheduling#run-a-recurring-job)).

## How a failure is classified

Not every failure is the aggregate's own, so each one is classified before it is counted:

| Class | Examples | What happens |
| --- | --- | --- |
| Unrecoverable | A class in the handler's `unrecoverable`; an `UnrecoverableHandlingException` the handler throws; a value a store or a broker refuses for good (a record too large, say) | The aggregate is parked at once, and its parked retries skip it: only an operator retries it |
| Recoverable | Most exceptions | Retried within the budget, then the aggregate is parked |
| Systemic | A class in the handler's `systemic`; a store, a broker or a connection that is down; a broker that refuses the node's credentials; 3 aggregates of a partition failing within 10 seconds with no success between (`wow.subscription.systemic.*`) | The whole partition pauses: one attempt at a time probes it, from 1 s apart up to 30 s, until a handling goes through, or until 1 minute passes with no failure classified systemic (below). Meanwhile no aggregate spends its budget or is parked |
| Backpressure | A command refused as busy (`wow.command.busy`), a wait that ran out, a query store's bulkhead, a 429 with `Retry-After` | The entry is retried from 100 ms up to 10 s apart, with jitter and at least the `Retry-After`, spending none of the handler's attempts. Each refusal halves the partition's concurrency and each success raises it again. After 20 refusals of one entry (`wow.subscription.backpressure.max-attempts`) the aggregate is parked |

Wow's own failures come first, whatever the lists or application classifiers name: a saga that sends a command its `@Sends` does not declare, derives what is no command request, or sends to another context from a context that reads no receipts, and a Wow API used in a way it cannot serve, park at once; a busy command executor is backpressure; an unreadable stored schedule rule stays recoverable; and an aggregate's own framework failure — an attempt past its `timeout`, an undecodable topic record, a version gap, a peer event revision or upgrade mismatch, a non-contiguous history, a hung command decision, or an undeliverable receipt — stays recoverable without pausing the partition. Several of them are `IllegalStateException`s, so a list that names that class does not turn a code mistake into retries, stop automatic retries on a gap or an undecodable record, or pause the partition. Then the handler's own `recoverable`, `unrecoverable` and `systemic` lists, which match the exception the handler threw. When a class is in several, the nearer one in its class hierarchy decides; on a tie, `recoverable`, then `systemic`. Then the classifiers read the exception and each of its causes in turn: the application's `FailureClassifier` beans, then the modules' (the PostgreSQL module's for its driver, the client's for the network), then Wow's own rules, which know its stores, brokers and queries. An application's classifier returns a class for the failures it knows and null for the rest: the exceptions of a driver or a client its handlers call directly, say. A failure nothing classifies is recoverable. A classifier that throws, an `Error` such as `TODO()`'s included, gives no opinion: the failure goes on to the next classifier, as if it had none, and the node logs a warning naming the classifier's class and what it threw, the first at once and then at most once a minute for each classifier, with how many it held back. Only a fatal error of the JVM (a `VirtualMachineError` other than a `StackOverflowError`) passes through; a cancellation the classifier throws is its own, a `withTimeout` inside it, and gives no opinion too.

The failures counted towards a pause did spend their attempts; once the partition is paused, nothing does but an aggregate's own failure (below). A pause is not a retry budget, but it rests on what its probes meet: a handler bug that several aggregates meet looks like an outage, and once only their entries are left no handling can succeed to end it. So a partition stays paused while its probes keep failing with a systemic failure, as long as the outage lasts; once 1 minute has passed with no handling succeeding and no failure classified systemic (`wow.subscription.systemic.max-inferred-pause`), the next failure ends the pause, a probe's at most `max-backoff` later. An aggregate that has spent its attempts and waits to be parked ends the pause too, as soon as the minute has passed, unless another whose last failure was systemic is still to be tried again. Each failure is then charged to its aggregate again, which is parked once its budget is spent, and no count pauses the partition until a handling succeeds. A downstream your handlers call that can be down, or hang, for longer is worth classifying systemic (its exception in the handler's `systemic`, or a `FailureClassifier`), so that its outage parks nothing however long it lasts. A store call stopped at its own time limit is recoverable: a store that hangs rather than refuses pauses the partition only on the count, and its aggregates are parked once the minute has passed. A handler's attempt past its `timeout` is its aggregate's own failure and counts toward no pause, however many aggregates time out: each spends its own budget and is parked, and the partition goes on with the rest (up to `wow.subscription.max-in-flight` entries behind the hung one; `wow.subscription.stalled` shows it). So it is while the partition is paused: a hung aggregate that gets the probe spends an attempt each time it times out, and is parked once the partition runs again. Each of those turns still holds the probe for its timeout, so a hung aggregate can keep a paused partition's probe for up to its attempts times its timeout (about 25 minutes at the defaults) before it parks. During a long outage that makes handlers hang, rather than fail in the store's own class, the aggregates that get the probe park one after another and come back through the parked retries. A command the command intake runs whose decision ran past its bound (`wow.command.decide-timeout`) is its aggregate's own failure too: the aggregate it handles hung. A command a saga sends to another aggregate that is answered so stays counted, as a target that hangs for every command the saga sends is a downstream outage. So a downstream that hangs past the handler's timeout, with no time limit shorter than it, parks the aggregates that meet it; give its client a timeout, and classify that timeout systemic, to have its outage pause the partition instead.

A command a handler sends can meet a store's refusal too: a saga's command decides events that the store can never take, a stream beyond MongoDB's 16 MiB document limit, say. When the saga's own node runs the command, the refusal is the cause of its failure, so the saga's aggregate is parked at once. When the command is forwarded to another node, its cause does not cross: the saga is only told that the command failed (`wow.command.failed`), which is recoverable, so it is retried within the budget and then parked.

The handler above marks `UnknownBuyerException` unrecoverable: the notification service does not know the buyer, and asking again will not change that, so the order is parked at once for someone to look at.

## Parked aggregates

The failure ledger lives in the service's own store, beside the checkpoints. The long-horizon retries are set by `wow.subscription.parked.*`, or per subscription by `wow.subscriptions.[<context>.<processor.function>].parked.*`:

| Setting | Means | Default |
| --- | --- | --- |
| `max-retries` | The automatic retries of a parked aggregate; 0 turns them off | 10 |
| `initial-backoff` | The wait before the first one; each next one waits twice as long after the previous one started | 3 min |
| `claim-ttl` | How long one retry holds the entry before another node may retry it, such as the partition's next owner. It cancels nothing | 2 min |

An unrecoverable failure is parked but not retried automatically: no retry would change it.

Operators see the parked aggregates of every service in the ops console, with the error ([what it records](#what-a-parked-aggregate-records)) and the version each stopped at, and retry or skip them there: [The Ops Service and Console](../operate/ops-console). A webhook can tell a team when an aggregate parks or spends its retries.

Parked timers are listed there too, under the subscription `wow.timers.sends`, one entry per target aggregate. Nothing retries them automatically. A timer whose cron rule the firing node cannot read is retried as any technical failure is and parked once its attempts are spent, its slot unsent, its reason naming the schedule's key and the part of the rule that failed ([Scheduling](./scheduling)); once it is parked, the operator's retry is the only way out. Retrying the entry makes its timers due again with fresh attempts: a timer whose rule the owner still cannot read is retried and parked again, and one it reads is sent, or coalesced as its `misfire` says; skipping the entry cancels them with the outcome `SKIPPED`. The entry is recorded before its timer is parked, so a parked timer always has one; when the ledger cannot be written, the timer is not parked but attempted again after its backoff. A node that stops between the two leaves an entry whose timer is attempted again and parked once more; an entry with no timer parked behind it is resolved by a retry or a skip, which find nothing to send.

So are the aggregates the background work on a type's histories could not read: those the access walk skipped, under `wow.access.walk`, and the snapshots a rebuild could not rewrite, under `wow.snapshot.rewrite` ([Rebuild and Replay](../operate/replay#access-attributes)). Nothing retries them automatically. Retrying an entry runs the work on that aggregate again; skipping it resolves the entry and leaves undone what the work could not do.

Before retrying, fix the cause: deploy the corrected handler, or bring the outside system back. A retried aggregate streams its entries from the version it stopped at rather than loading its whole history since the park into memory — holding at most one page (512 entries) on the log, a 512-version reorder window on a state topic, or one broker poll batch on a command or receipts topic, with at most `wow.subscription.max-in-flight` concurrent automatic or requested parked retries per subscription per partition — so its handler sees every event it missed, in order (on a state topic, an operator's retry goes on past a version the topic did not deliver: [A version a state topic did not deliver](#version-gap)); an operator's retry spends none of its automatic retries. A retry, automatic or an operator's, starts once the subscription has handled the aggregate's events before that version: one due while a backlog still holds them waits, and spends nothing. Skipping marks the entry resolved: the events it held back are never handled, and the aggregate's next events are. What a skip discards ends when the skip has settled in the subscription, not when its entry left the ledger: an event of the aggregate the subscription takes between the two is skipped with the ones held back, and every event it takes after the skip answers is handled. One skip is undone: that of a node which stalled and finished it only after another had taken the partition over ([Without the ops service](../operate/ops-console#without-the-ops-service), under "A parking resolved elsewhere").

### A version a state topic did not deliver {#version-gap}

A subscription that reads another context's state topic expects each aggregate's records at every version: the transport sink publishes every commit ([State event](../reference/protocols#state-event)). A record above the version after the last one the subscription saw of its aggregate parks the aggregate at the version missing, before the record is handled, so its handler sees nothing past the gap. The records after it wait behind the park. It parks at once, without spending the handler's attempts: retrying the record in place cannot bring the missing one about. Its reason names the code and what each action does:

```text
me.ahoo.wow.runtime.subscription.VersionGapException: 'wow.subscription.version-gap' an earlier version of the aggregate
  was not delivered wait and a late record resolves it in order or retry by hand to accept the gap and go on from the next
  version or skip to drop what it holds
```

- **Wait.** The automatic retries stream the topic again from the record that showed the gap, buffering at most 512 out-of-order versions of the aggregate ahead of a missing version: a late record within that window resolves the park, handled before the records after it. Past 512 later versions of the same aggregate, an automatic retry stops and keeps the aggregate parked at the missing version; a record that never comes leaves the aggregate parked for an operator once the retries are spent.
- **Retry by hand.** An operator's retry accepts the gap: once the scan ends or 512 later versions of the aggregate have been buffered without the missing one, it goes on from the next version present, and the node's log names the versions it passed (any copy of the missing version arriving past that window is skipped). Use it when the version is known to be gone, such as a commit the publishing service's operator skipped, or a record its broker refused for good.
- **Skip.** The entry is resolved and the records held behind it are never handled, as for any parked aggregate.

A subscription remembers the last version of the 4,096 aggregates it saw most recently in each partition, in memory. An aggregate it does not remember, first seen since its node started or since its topic was created again ([Kafka](../operate/kafka#reading-other-contexts-streams)), or forgotten since, is not checked: its record's version is where the next one is checked from. The context's own log is never checked; it has no gap to show.

### What a parked aggregate records {#what-a-parked-aggregate-records}

A parked aggregate's reason tells an operator what failed, never a value it failed on. It leaves the service: the ops routes, the console, the park webhook and the ops context all carry it. A reason is the failure's class name, then, after `: `, what is known of it, then each of at most three of its causes, `caused by` its class name and what is known of it:

```text
me.ahoo.wow.kernel.UnreadableEventException: event 'shop.order.Placed' revision 1 not readable;
  caused by tools.jackson.databind.exc.MismatchedInputException: cannot read 'quantity' as int
```

What is known of a failure is never its message, which may quote the value that failed (a card number in a field that takes a number, the key of a row a unique index refused). It is one of:

- **A description** a `FailureDescriber` gives from the failure's structured fields: where in a document it failed and the type it read as (Jackson), a write's error code and category (MongoDB), the SQL state and the constraint, table and column the server names (JDBC), the protocol's error and the topics it names (Kafka), the server's error code (ClickHouse). A describer returns a `FailureDescription`, built only from enum constants, names (letters, digits, `_`, `$`, `.` and `-`), paths, types and numbers: no part of it takes free text, so it cannot carry a message on. The modules on the classpath bring theirs; the application declares its own as `FailureDescriber` beans, for the exceptions of its own code and clients, and they are asked first. A describer that throws, an `Error` included, describes nothing: the class name is the reason, and the node logs it as it logs a classifier that throws.
- **The message of a failure written for a caller**: a `WowProblemException`, a command's rejection, a decide function's rejection, which the caller reads anyway. The reason quotes it as it is, so a rejection's message holds no sensitive value.
- **Nothing**: a failure none describes, the application's own exceptions among them, is recorded by its class name alone.

Since the application's own exceptions are recorded by their class name alone, give a failure an operator should tell apart a class of its own, named for what failed, rather than an `IllegalStateException` with a message. The eShop's payment gateway throws one when it cannot be reached, and a parked payment's reason reads `…PaymentGatewayUnreachableException`, without the payment its message names:

<!-- sample: examples/eshop/payment/payment-domain/src/main/kotlin/me/ahoo/wow/example/eshop/payment/domain/payment/PaymentGateway.kt#unreachable -->

```kotlin
/**
 * The payment gateway could not be reached: a technical failure, which a retry may get past. A parked payment's reason
 * records a failure of the application's own by its class name alone, never its message, which names the payment; so
 * the class says what failed, and the message stays in the node's log.
 */
class PaymentGatewayUnreachableException(message: String) : IllegalStateException(message)
```

When the class is not enough, declare a `FailureDescriber` for it, which describes it from its fields.

The full failure, its message and its stack trace, is in the node's log, logged when the aggregate parks with the subscription, the aggregate and the version; search for those to read it. The class name comes first, so the console's error type, and the type the ops context groups the entries by, is the text before the first `: `.

## How a command is retried

This page so far is about handlers. A command is retried at several layers too, and every layer keeps its request id: a retry is the same request, so the target decides it once.

**In the kernel**, before the caller is answered:

- **Request ids.** A command whose request id its aggregate type already committed, in the same tenant, is not decided again. It is answered with that commit: `duplicate: true`, its version, but not the first answer's results. Only the command type is compared, not the body: a retry of the same type under the same id gets the first outcome whatever its body, so send a changed command under a new id; a request id another command type committed, or one committed on another aggregate of the type, is refused, `wow.command.request-id-reused` (409), unless a `CommandTransformer` chose that type or aggregate for the same request: one of the same command type that names the same aggregate, or none, whatever target its body names ([Reject in a transformer](./rejections#reject-in-a-transformer)); on MongoDB the request key is unique within a partition, so a reuse on an aggregate of another partition is not met, and commits. A command sent without a request id takes its command id.
- **Version conflicts.** Another writer appended first: the attempt is compensated and the command decided again on the newer state, at most 3 attempts in all, a limit no setting changes. Then it fails with `wow.command.contended` (409, `Retry-After: 1`), which may be sent again with the same request id. A conflict with an append of the same request is that request's duplicate instead.
- **Cached state.** A command refused on a cached state, or one that changed nothing, is checked against the log. When the log has moved past the cache, the command is decided again on the newer state, without spending an attempt.
- **Unknown outcomes.** When an append's answer is lost, the kernel reads the version the append would have taken. Its own commit is a success, another commit of the same request a duplicate, another request's commit a conflict. When it still cannot tell, it answers `wow.command.unknown` (503, `Retry-After: 1`): the command may have committed. A command forwarded to its partition's owner that gets no reply within `wow.cluster.forward-timeout` and the 2 seconds after it is answered the same, and is not run where it arrived, which could decide it twice. One the owner surely never received is run where it arrived.

**By source**, once the kernel has answered:

| Source | Who retries | How |
| --- | --- | --- |
| An HTTP caller | The caller | The server never retries a request. A 409 `wow.command.contended`, a 503 or a 429 is sent again with the same `Wow-Request-Id` ([Retry safely](./http#retry-safely)), and so is any other 5xx a gateway answers without a Wow problem, whose command's outcome is unknown. Wow's Kotlin client sends the first three again itself, and leaves a gateway's other 5xx to its caller: 5 attempts, 200 ms apart and doubling, waiting a `Retry-After` up to 5 s (`wow.peer.retry.*`); one that asks for longer is not waited for, and the call fails. It moves to another node of the peer, spending no attempt, when it cannot connect to one or the node answers that it is closing, starting or on standby. |
| A saga | Its subscription | A derived command's request id comes from the commit, its target, its command type and its count among those, or the request's own `requestId`, so handling the commit again sends the same requests. Each derived command is settled on its own: a rejection goes to `@OnRejected` and stops none of the others. Any other failure fails the handling, which is retried within its budget and then parks the commit's aggregate, as [above](#what-happens-when-a-handler-throws). A busy target is backpressure. |
| A timer | The timer | A fired command's request id is the timer's and its slot's. A rejection settles the timer: it is not retried, and no `@OnRejected` sees it. A failure leaves the timer pending, tried again from 1 s, doubling up to 5 min, 10 times in all (`wow.timers.max-attempts`), then parked under `wow.timers.sends`. A busy target is tried again a second later, spending no attempt, up to 20 times in a row; the next refusal spends one, so a target that stays busy parks the timer in the end. |
| The Kafka command intake | Its subscription | A command delivered again is a duplicate. A rejection is neither retried nor parked: it goes back to the sender as a receipt when the sender asked for one. A failure is retried within the subscription's budget and then parks the target aggregate at the command's offset, holding its later commands. A busy target is backpressure. |

**When a store is down**, a saga's failure is systemic, and so is the Kafka command intake's: the subscription pauses the partition and probes until a command or an event goes through again, and no aggregate spends its budget or parks ([How a failure is classified](#how-a-failure-is-classified)). The node's health reports the `subscriptions` component degraded while a partition is paused, and, with `wow-observability`, `wow.subscription.paused.partitions` counts them.

**An aggregate that parks** is retried later and then waits for an operator, as [Parked aggregates](#parked-aggregates) describes.

## Test it

A test fails a handler through its fake port. `expectRetried()` checks that the runtime retries the handling after its first attempt, and `expectParked(attempt)` that it parks it after that attempt; both return what the handler threw. They classify it as the subscription does: by Wow's own failures first, then the handler's `@Retry`, then the modules' classifiers and the built-in SPI rules. An application's own `FailureClassifier` beans are the runtime's, so a host test checks them. Handling the same commit again, `whenRedelivered()`, is how a test shows that a retry is safe:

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

The waits and the parked retries are the runtime's: the test DSL calls the handler once per `whenEvent` or `whenRedelivered`, and tells what the runtime would do next without doing it.
