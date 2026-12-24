---
title: Rejections and Error Codes
description: Refuse a command with a declared error code, give it an HTTP status and structured data, and read it as a caller, a peer, a saga or a test.
outline: deep
---

# Rejections and Error Codes

A command the aggregate refuses is a business outcome, not an error of the program. The aggregate returns a rejection with a stable code, nothing is written unless the rejection carries events, and the caller is told why. This page declares the codes and shows what each kind of caller receives.

## Reject, or fail

A decide function refuses a command in one of three ways, and each is answered the same: nothing is written (a rejection may carry events, [below](#reject-with-events)), a compensation registered with `onAppendFailure` runs, the caller gets the code with its message, and sending the command again with the same request id decides it again, so it is rejected again while the state is unchanged; a rejection that carries events is answered as recorded. A command another context sent on the command topic may also be read again by its intake after a crash. The aggregate's next command on the topic waits until the intake's checkpoint has passed the rejection, so no command of the topic commits in between and the command read again is decided on the state it was rejected on. A commit that reaches the aggregate another way is not held (a request at the port for a type not routed through the topic, a command a saga or a timer derives in process, a forward from another node): a command read again after one is decided on the state it finds, as one sent again is ([Durable command intake](../operate/kafka#durable-command-intake)). A rejection is never retried and never parks anything, whatever sent the command. The message is shown to the caller, so write it for them.

| The decide function | The caller gets |
| --- | --- |
| returns `Decision.reject(code, message)` | the code, with its status (422 by default) |
| calls `reject(code, message)` (`me.ahoo.wow.api.decide`, or its scope's), or throws `RejectedException(Rejection.of(code, message))` | the same as returning it |
| calls `require` / `requireNotNull`, or throws `IllegalArgumentException` directly, from the aggregate's own code | `wow.command.invalid` (400) |
| calls `check`, `checkNotNull`, `error` (`IllegalStateException`), or throws anything else | the command **fails** with `wow.command.failed` (500): nothing is written, the cause is logged without relaying its message, and a retry fails alike |

Only an exact `IllegalArgumentException` raised from the application's domain code (the decide function's, after hook's, state's, or command's package and subpackages, their shared service or `.domain`/`.api` layer root, or the organization's shared value-object root) is a refusal. A subclass — such as `NumberFormatException` or a library's own exception class — is a failure, and so are `IllegalStateException` (`check`, `checkNotNull`, `error`) and a cancellation. A failure is a defect of the program or its services, never an answer to the caller's request. Wow's own checks of its API's use throw such a subclass, so a function that runs into one fails its command: a null among the events it returns, an empty `Decision.events()`, a rejection with a blank code or one of the framework's, or a schedule value Wow refuses (a blank key or command type, a cron without an expression or a time zone, a delay before the commit).

Both the class and the throwing origin count: an `IllegalArgumentException` raised outside the domain's package roots — by the JDK (`URI.create`, `UUID.fromString`), the Kotlin standard library (`Duration.parse`), the framework, or a third-party library — fails the command with `wow.command.failed` (500), logs it, and never leaks the library's message to the caller, receipt, waiters, or parked reason. Likewise, `check`, `checkNotNull`, and `error` all compile to `IllegalStateException` and always fail the command, so an unreachable branch (`error("unreachable")`) or a broken internal invariant is never mistaken for a business refusal. When an aggregate's state refuses a command, reject explicitly with `Decision.reject` or `reject` and a declared `@ErrorCode`. Do not catch exceptions around `reject` or `require` with a `catch (e: Exception)`: that swallows the refusal, and the command goes on.

A decide function that calls another system decides what that call's failure means for the command: catch the failure and reject with a code of the aggregate. The application's problem mappers ([HTTP API](../reference/http#mapped-failures)) never answer a command's failure: it is the command's result.

Reject when the request cannot be granted in the aggregate's current state, or by its caller: a basket checked out empty, an unpaid order that is shipped, a short stock, a buyer who does not own the basket. Prefer a declared code (`Decision.reject` or `reject`) when a caller acts on the reason or when the aggregate's state refuses the command; `require` suits simple input guards whose message is enough.

A rule about the command's own shape, such as a quantity that is not positive, a blank name or an order of no items, is no rejection: it is a Jakarta constraint on the command class, and the gateway refuses the command with `wow.command.invalid` (400) before the aggregate decides ([Write an Aggregate](./aggregates#check-its-shape)). The aggregate then declares codes only for what needs its state.

| The rule needs | Where it goes | The caller gets |
| --- | --- | --- |
| The command alone | A Jakarta constraint on the command (`@field:Positive`, `@field:NotBlank`, `@field:NotEmpty`, `@field:Valid`) | `wow.command.invalid` (400) with its `violations` |
| The aggregate's state or the caller | `Decision.reject` with an `@ErrorCode` | The code, with its status (422 by default) |

## Declare the codes

A code is a `const val` of type `String` annotated `@ErrorCode`, in an `object` nested in the root class:

<!-- sample: examples/eshop/ordering/ordering-domain/src/main/kotlin/me/ahoo/wow/example/eshop/ordering/domain/order/Order.kt#rejections -->

```kotlin
/**
 * The codes the aggregate rejects a command with, by their local names: the compiler and the kernel name them
 * `<context>.order.<code>`, as its peers read them from the api's generated contract.
 */
object Rejections {
    @ErrorCode(description = "The order's status does not allow the command.", status = 409)
    const val WRONG_STATUS = "wrong-status"

    @ErrorCode(description = "A payment pays the order's total amount.")
    const val WRONG_AMOUNT = "wrong-amount"

    @ErrorCode(description = "The order's total quantity exceeds the maximum supported count.")
    const val QUANTITY_OVERFLOW = "quantity-overflow"
}
```

- **The name.** A code without a dot is a local name. The compiler and the kernel qualify it with the context and the aggregate, so callers, receipts, HTTP answers and the Manifest only ever see the full code: `eshop-ordering.order.wrong-status`. A code with a dot is full as written, for a code the context's aggregates share, such as `eshop-ordering.closed`.
- **The status.** `status` is the HTTP status a rejection with the code is answered with, from 400 to 599; 422 by default. Use 409 when the request conflicts with the aggregate's state, 404 when it names something the aggregate does not hold, and 403 when the caller may not ask it.
- **The description.** `description` says what the code means. The Manifest publishes it with the code.
- **The rules.** The initializer is a string literal. A code is segments joined by dots, each a letter or a digit followed by letters, digits, `_` and `-` (`[A-Za-z0-9][A-Za-z0-9_-]*`), and a local name is one segment: `wrong-status`, `eshop-ordering.closed`, `shop.404`. The compiler refuses any other at the property, such as one that ends in a dot or has an empty segment, since the generated contracts name a constant after each segment. A code may not start with `wow.`, which belongs to the framework, and a module declares each code once. `Decision.reject` and `Rejection.of` refuse a `wow.` code too, and a command rejected with one anyway, through a model that builds its rejection by other means, fails with `wow.command.failed` (500): its message stays, and the code it chose is the `rejectedCode` extension.

## Reject with a code

A command function returns the rejection with the code's local name and a message for people:

<!-- sample: examples/eshop/inventory/inventory-domain/src/main/kotlin/me/ahoo/wow/example/eshop/inventory/domain/stock/Stock.kt#reserve -->

```kotlin
fun onCommand(command: ReserveStock, scope: DecideScope): StockReserved? = when {
    command.orderId in state.reservations -> null
    command.quantity > state.available -> reject(
        Rejections.INSUFFICIENT,
        "Only ${state.available} of ${scope.command.ref.id} are available, not ${command.quantity}.",
    )

    else -> StockReserved(command.orderId, command.quantity)
}
```

The message may say anything that helps a person: amounts, ids, the state the aggregate is in. Callers decide on the code, never on the message. Put no sensitive value in it: a parked aggregate's reason quotes it as it is, and the ops routes, the console and the park webhook carry that reason ([What a parked aggregate records](./failures#what-a-parked-aggregate-records)).

`Decision.reject(code, message, extensions = …)` adds structured data a client reads instead of parsing the message: a map of names to JSON values, such as the ids of what blocks the command. The command's result carries them in its error, and an HTTP answer writes each one as a member of its problem.

## Reject with events

A rejection may record what the refusal changed: a failed attempt that counts towards a lockout, a bid below the reserve that is kept for the auction's history. Pass the events with the rejection, returned or thrown alike:

<!-- sample: fragment -->

```kotlin
@OnCommand(produces = [AttemptFailed::class])
fun onCommand(command: Unlock): Unlocked =
    if (command.code == state.code) {
        Unlocked(command.code)
    } else {
        reject(Rejections.WRONG_CODE, "Wrong code.", events = listOf(AttemptFailed(command.code)))
    }
```

- **They are the aggregate's events.** The aggregate sources them with its sourcing functions, and they are committed with the rejection in one stream, at the next version, as any decision's events: projections, sagas and the state read them. An event the aggregate has no sourcing function for fails the command, and nothing is written. They are declared in the function's `@OnCommand(produces)`, as a decision's are; beside a return type that names its own events (`Unlocked`), `produces` lists the others, such as `AttemptFailed`. The Manifest then lists them among what the command can commit, and an event a rejection carries that the function does not declare fails the command (`wow.command.undeclared-event`), in a node and in a test alike. A log that already holds such an event replays as before: events are sourced, never decided again. A lifecycle event is never one of them: a rejection that carries `AggregateDeleted`, or any other, fails the command (`wow.command.undeclared-event`) and writes nothing, since only a decision of events changes the aggregate's lifecycle.
- **The caller still gets the rejection**, with its code and status. The result's `version` is the one the events reached. A rejection without events writes nothing, and its `version` is the one the decision saw.
- **What the refused decision set up is undone.** Its schedules are not committed, and its reservations are released, with the other compensations registered by `onAppendFailure`, as for a rejection without events.
- **A retry is answered with the same rejection.** Sending the command again with the same request id answers the rejection the stream recorded, as a duplicate, at the same version.
- **A wait ends at the rejection.** A caller that waits for a snapshot, a projection or a saga is answered once the rejection is committed, with the rejection at `committed` (an event stream's `committed` event), whichever reaches its wait first: the node that ran the command, or a subscription the wait names that handled the rejection's events, which answers the same rejection. Its saga's commands derived from those events still run; the wait does not follow them.
- **A creation cannot carry events.** Its aggregate does not exist, so a creation rejected with events writes nothing and has no version; the node warns once per command type, and a test of it fails, naming the command. Reject a creation without events.

## Reject in a transformer

A `CommandTransformer` refuses the command it takes the same way, before any aggregate decides: it calls `reject(code, message)`. A callback that names no payment, for one:

<!-- sample: fragment -->

```kotlin
override suspend fun transform(input: CommandInput): CommandTarget {
    val chargeback = input.body as ChargebackNotified
    if (chargeback.merchantReference.isBlank()) {
        reject(Payment.Rejections.UNKNOWN_PAYMENT, "Chargeback ${chargeback.disputeId} names no payment.")
    }
    return CommandTarget.of(recordChargeback, RecordChargeback(chargeback.disputeId, chargeback.reason), chargeback.merchantReference)
}
```

- **The code is the aggregate's.** A local name is qualified with the aggregate the request was sent to, the one a mounted command is mounted under: `eshop-payment.payment.unknown-payment`. Declare it with `@ErrorCode` in that aggregate's root, as any of its codes, so the Manifest lists it with its status; a code its context does not list is answered 422.
- **The caller gets the rejection.** Admission refuses the command with the code, its message and its extensions, as it answers a decide function's rejection, over HTTP with the code's status.
- **Nothing is written.** No aggregate decided, so the events a rejection carries are dropped, warned about once per command type.
- **A request that committed is not rejected when it is sent again.** The transformer runs for every attempt, and what it reads may have changed since the first: the name it looks up now belongs to another aggregate, or to none. A retry under the same request id is still answered by its commit, as a duplicate, whether the transformer now rejects it, finds nothing, or finds another aggregate or command, provided its sender may still reach the aggregate it committed on. A retry is a request of the same command type that names the same aggregate, or none; its body is not compared. So two requests that name no aggregate, and different targets in their bodies, are one request under one request id: the second is answered `SUCCEEDED`, `duplicate: true`, with the first's commit, not `409 wow.command.request-id-reused`, and changes nothing. Give each its own request id. Two retries are not recognized: one whose transformer now chooses an aggregate of another type; and, on MongoDB, whose request key is unique within a partition, one whose transformer now chooses an aggregate of another partition while the first attempt has not committed yet. Such a retry may commit a second time, so let a transformer find its aggregate by something the command itself does not change.

Anything else a transformer throws fails the request: a 500 that says nothing of its cause, which the node logs.

## What the caller receives

**Over HTTP**, a rejection is answered with the code's status and an `application/problem+json` body whose `type` is `urn:wow:error:<code>` and whose `code` member is the full code. Its `version` member is the aggregate's version the rejection answered: the one its events reached, else the one the decision saw; a creation's rejection has none. [Wire Protocols](../reference/protocols) describes the whole shape.

**In Kotlin**, the command client throws a `CommandRejectedException` whose `code` is the full code, `error` the whole error and `violations` the fields the command broke, for a rejection by the aggregate as for one at admission. It throws the same when a handler of the commit, or a command a saga derived from it, was refused; [the result tells them apart](./calling-services#when-what-failed-came-after-the-command), and the command itself has then committed:

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#rejected -->

```kotlin
// An order of no items breaks SubmitOrder's constraints: the ordering refuses it at admission, typed.
val rejected = assertRejected {
    basket.bean<CommandClient>().of(alice).wait(SubmitOrder(emptyList()), "client-alice-2")
}
rejected.code.assert().isEqualTo("wow.command.invalid")
rejected.violations.single().path.assert().isEqualTo("items")
```

**A peer** compares the code with a constant instead of a string. The api module's generated contract holds every code of its context by its full name, `EshopOrderingContract.Order.Errors.WRONG_STATUS`, so a peer that depends on the ordering's api reads the same value the ordering rejects with.

**A saga** that sent the command gets the rejection in its `@OnRejected` handler and decides how to compensate: [Write a Saga](./sagas#handle-a-rejection).

**A test** expects it with `expectRejected(code)`, by the local or the full name, and checks a rejection's events and the state they left with the usual checks: [Test Domain Code](./testing#expect). `aggregateSpec` runs the kernel without admission, so a command's constraints are tested against the server: a request that breaks them answers 400 `wow.command.invalid` with the violation's path and constraint.

## Where a command's failure is recorded

A rejection is an answer, never a failure: it is not retried or parked, whichever way the command came. A failure is recorded by what sent the command:

| The command came from | A failure |
| --- | --- |
| A saga (a derived command) | parks the saga's subscription on its aggregate, until it is retried or skipped |
| The Kafka command intake | parks the target aggregate under the intake, at the command's offset |
| A timer | parks the aggregate under `wow.timers.sends`, after its own retries |
| An HTTP request, or a synchronous call (`Wow-Call`) | goes back to the caller as the problem; metrics, logs and traces record it, the failure ledger does not |

Rejections are counted apart from failures, by `wow.command.rejections` with their code, and logged at INFO with the aggregate, the command type, the code and the request id: [Observability](../operate/observability).

## Remote calls in a decide function

A decide function runs again after a version conflict, and for a caller's retry of a command that did not commit, so a remote call in it either stands, the same call in every attempt, or is undone ([Undo an outside act](./aggregates#undo-an-outside-act)). A call that stands is idempotent: Wow's clients derive the request id of a command they send from the deciding command's aggregate type and tenant, its request id and the call's order, so a repeated call is the same request as long as the calls keep their order, even when admission gave a creation that names no aggregate another id for the retry. Within one execution (across its version conflicts), a call decided again that asks something else (another target, command type or body) fails the command; on a caller's retry, the target compares the command type alone and answers with the first call's commit, so a call whose target or body may change needs a `CommandRequest.requestId` of its own. The request id, not the command id, keys it: a caller's retry keeps the request id and arrives with a new command id. A call undone in `onAppendFailure` takes `scope.attemptKey()` as its `CommandRequest.requestId`, so that the next attempt, or the caller's retry after a rejection, is not answered with the call it undid; `CommandRequest.requestId` gives any call a key of its own. Commands sent concurrently from one decision take their indices in no stable order, so send them one after another, or pass `CommandRequest.requestId` when a resend must be deduplicated; a third-party call needs a key of its own, `attemptKey()` when it is undone in `onAppendFailure`. A decide function that returns a `Mono` or a `Flux` derives the same for a client it calls inside the `mono { … }` or `flux { … }` it returns or awaits, and a `@Blocking` one for a client it calls inside `runBlocking { … }` on its own thread; a call from a coroutine started on another scope, or from a dispatcher `runBlocking` switches to, derives nothing, so pass the id explicitly there. Bringing the remote facts in before the decision is usually better: enrich the command with a `CommandTransformer`, or let a saga call and send the result. A `CommandRejectedException` of a Wow client call is answered as a rejection of this command with the target's code when that is a domain code, `wow.command.invalid` or `wow.command.refused`; the target's other framework codes are answered `wow.command.failed` (500), with the target's code in the `rejectedCode` extension; the target failing, timing out or answering an unknown outcome is a failure, as are I/O errors, timeouts, and any `IllegalStateException` or `IllegalArgumentException` thrown by a third-party client.

## Codes the framework rejects with

Some commands never reach the aggregate's function: the command is malformed, the caller may not send it, the aggregate does not exist, or the expected version does not match. Those are rejected with the framework's own codes, all of them under `wow.`. A command whose body breaks a Bean Validation constraint is rejected with `wow.command.invalid` (400), and the problem lists each violation with its property path, its constraint and its message; the host checks the constraints when the application has a Bean Validation provider on its class path.

[Error Codes](../reference/error-codes) lists every framework code with its status.
