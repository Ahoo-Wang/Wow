---
title: Rejections and Error Codes
description: Refuse a command with a declared error code, give it an HTTP status and structured data, and read it as a caller, a peer, a saga or a test.
outline: deep
---

# Rejections and Error Codes

Stop mixing expected business refusals with 500 server crashes. In Wow, an aggregate rejection is a first-class, typed domain outcome: declare `@ErrorCode` constants once, and Wow publishes them in the Manifest, returns structured RFC 9457 HTTP responses, generates compile-safe peer constants, routes `@OnRejected` receipts to sagas, and keeps rejections cleanly separated from retries and failure parking.

## Reject, or fail

A decide function refuses a command cleanly without writing anything (unless the rejection explicitly carries events, [below](#reject-with-events)). Any compensation registered via `onAppendFailure` runs, the caller receives the error code and message, and the rejection is never retried or parked regardless of how the command arrived. Re-sending a pure rejection with the same request id re-decides it (rejecting again while state is unchanged); a rejection carrying events answers with the recorded outcome. *(For commands arriving via a Kafka command topic, intake holds the aggregate's next topic command until its checkpoint passes the rejection so a crash replay sees the same state, though commits arriving via ports, in-process sagas/timers, or forwards are not held: [Durable command intake](../operate/kafka#durable-command-intake).)* Write rejection messages for humans—they are shown directly to callers.

| The decide function | The caller gets |
| --- | --- |
| Returns `Decision.reject(code, message)` | The declared code with its HTTP status (default `422`) |
| Calls `reject(code, message)` (`me.ahoo.wow.api.decide` or scope) or throws `RejectedException(Rejection.of(code, message))` | Same as returning `Decision.reject` |
| Calls `require` / `requireNotNull`, or throws exact `IllegalArgumentException` from domain code | `wow.command.invalid` (`400`) |
| Calls `check`, `checkNotNull`, `error` (`IllegalStateException`), or throws anything else | Command **fails** with `wow.command.failed` (`500`): nothing written, cause logged without leaking its message, retries fail alike |

- **Exact `IllegalArgumentException` from domain packages only:** Only an exact `IllegalArgumentException` thrown directly from your application's domain or API packages becomes `wow.command.invalid` (`400`). Subclasses (`NumberFormatException`, API-misuse checks), `IllegalStateException` (`check`/`checkNotNull`/`error`), cancellations, and exceptions thrown by the JDK or third-party libraries always fail the command with `wow.command.failed` (`500`) without leaking internal messages.
- **Never swallow rejections:** Avoid wrapping `reject` or `require` in a broad `catch (e: Exception)`—it suppresses the refusal. When calling another system from a decide function, explicitly catch expected external errors and reject with an aggregate code; application problem mappers ([HTTP API](../reference/http#mapped-failures)) never intercept command failures.
- **Shape checks vs. state rejections:** Keep input-shape rules (positive quantities, non-blank strings, non-empty lists) as Jakarta Bean Validation constraints on the command class so admission rejects them before loading the aggregate ([Write an Aggregate](./aggregates#check-its-shape)). Reserve `@ErrorCode` rejections for rules requiring aggregate state or caller context (`require` suits simple message-only guards).

| The rule needs | Where it goes | The caller gets |
| --- | --- | --- |
| The command alone | Jakarta constraints on the command (`@field:Positive`, `@field:NotBlank`, `@field:NotEmpty`; `@field:Valid` for a single nested object, `List<@Valid OrderItem>` with `-Xemit-jvm-type-annotations` for collection elements: [Check its shape](./aggregates#check-its-shape)) | `wow.command.invalid` (`400`) with field `violations` |
| Aggregate state or caller | `Decision.reject` / `reject` with an `@ErrorCode` | The declared code with its status (default `422`) |

## Declare the codes

Declare each error code as a `const val: String` annotated with `@ErrorCode` inside an `object` nested in the aggregate root:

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

- **Local vs. full names:** A dot-free local name is automatically qualified as `<context>.<aggregate>.<code>` (e.g., `eshop-ordering.order.wrong-status`) across callers, receipts, HTTP responses, and the Manifest. A name containing a dot is used verbatim for context-wide codes shared across aggregates (e.g., `eshop-ordering.closed`).
- **HTTP status:** `status` accepts `400`–`599` (default `422`). Use `409` for state conflicts, `404` when a referenced sub-entity is absent, and `403` for caller permission refusals.
- **Description:** Published alongside the code in the Manifest.
- **Naming constraints:** Must be a string literal of dot-separated segments matching `[A-Za-z0-9][A-Za-z0-9_-]*` (unique per module; never starting with `wow.`). Passing a `wow.` code to `Decision.reject` or `Rejection.of` is refused; bypassing them fails the command with `wow.command.failed` (`500`), preserving the message and recording the attempted code in the `rejectedCode` extension.

## Reject with a code

Return or throw a rejection with the code's local name and a clear human-readable message:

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

Include helpful context (amounts, ids, current state), but **never put sensitive values in rejection messages**: parked-aggregate reasons quote them verbatim across ops routes, the console, and park webhooks ([What a parked aggregate records](./failures#what-a-parked-aggregate-records)).

To pass machine-readable details without forcing clients to parse strings, supply `extensions`: `Decision.reject(code, message, extensions = …)`. Extensions travel in the command error and appear as top-level members of the HTTP RFC 9457 problem.

## Reject with events

When a refusal itself changes domain state—such as recording a failed unlock attempt toward a lockout or logging an under-reserve bid—attach events directly to the rejection:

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

- **First-class aggregate events:** Sourced and committed atomically with the rejection at the next aggregate version so state, projections, and sagas observe them. Declare them in `@OnCommand(produces = [...])` alongside any return-type events—undeclared events or lifecycle events (e.g., `AggregateDeleted`) fail the command with `wow.command.undeclared-event` without writing anything (missing sourcing functions fail the command as well). Historical logs already containing such events still replay cleanly.
- **Caller response & version:** The caller still receives the rejection with its code and status, and `version` reflects the version reached by the rejection's events (a pure rejection reports the version seen by the decision).
- **Side-effect rollback:** Schedules set during the refused decision are discarded, reservations are released, and `onAppendFailure` compensations run just as on a pure rejection.
- **Idempotent retries:** Re-sending with the same request id returns the recorded rejection as a duplicate at the same version.
- **Wait termination:** Waits end at `committed` with the rejection (either from the executing node or a waited subscription handling those events). Sagas triggered by the rejection's events still execute, but the caller's wait does not follow them.
- **Not allowed on creations:** Creating commands have no existing aggregate, so events attached to a creation rejection are dropped (logged once per command type; tests fail naming the command). Always reject creations without events.

## Reject in a transformer

A `CommandTransformer` can refuse incoming requests before any aggregate runs by calling `reject(code, message)`:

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

- **Code qualification:** Local names qualify against the target/mounted aggregate (e.g., `eshop-payment.payment.unknown-payment`). Declare them with `@ErrorCode` on that aggregate root so the Manifest carries their HTTP status (undeclared codes answer `422`).
- **Response & side effects:** Admission returns the rejection (`code`, `message`, `extensions`, and HTTP status) just like a decide-function rejection. Because no aggregate executed, any events attached to the rejection are discarded with a one-time warning. Any other exception thrown by a transformer fails the request with an opaque `500`.
- **Retries of committed requests stay idempotent:** Even though the transformer re-runs on every attempt, retrying an already-committed command of the same type (naming the same aggregate, or none) under the same `Wow-Request-Id` returns the original commit as a duplicate while the caller can still reach that aggregate. Always assign each distinct request its own `Wow-Request-Id`, and resolve targets from immutable command identifiers rather than mutable lookups; see [Retry and Idempotency](../reference/retry-and-idempotency) for cross-type and MongoDB partition boundaries.

## What the caller receives

- **Over HTTP:** Returns the code's HTTP status and `application/problem+json` with `type: "urn:wow:error:<code>"`, `code` (full code), and `version` (the version reached by rejection events, or the decision version; omitted on creation rejections). See [Wire Protocols](../reference/protocols).
- **In Kotlin (`CommandClient`):** Throws `CommandRejectedException` carrying full `code`, `error`, and field `violations` for both aggregate and admission refusals—and also when a downstream handler or saga-derived command was refused ([check the result to tell them apart](./calling-services#when-what-failed-came-after-the-command)):

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#rejected -->

```kotlin
// An order of no items breaks SubmitOrder's constraints: the ordering refuses it at admission, typed.
val rejected = assertRejected {
    basket.bean<CommandClient>().of(alice).wait(SubmitOrder(emptyList()), "client-alice-2")
}
rejected.code.assert().isEqualTo("wow.command.invalid")
rejected.violations.single().path.assert().isEqualTo("items")
```

- **Peers:** Compare against compile-safe constants in the upstream API's generated contract (`EshopOrderingContract.Order.Errors.WRONG_STATUS`) instead of raw strings.
- **Sagas:** Handle rejections in `@OnRejected` to compensate cleanly ([Handle a rejection](./sagas#handle-a-rejection)).
- **Tests:** Assert with `expectRejected(code)` (local or full name) and verify any rejection events/state via standard checks ([Test Domain Code](./testing#expect)). Note that `aggregateSpec` bypasses admission, so test Jakarta command constraints against the server (`400 wow.command.invalid`).

## Where a command's failure is recorded

Rejections are normal answers—never retried or parked. Technical failures are handled by the caller/trigger:

| Command origin | When a technical failure occurs |
| --- | --- |
| Saga (derived command) | Parks the saga's subscription on its aggregate until retried or skipped |
| Kafka command intake | Parks the target aggregate under the intake at the command's offset |
| Timer | Parks the aggregate under `wow.timers.sends` after timer retries exhaust |
| HTTP request or synchronous call (`Wow-Call`) | Returned to the caller as an RFC 9457 problem (metrics, logs, and traces record it, not the failure ledger); when the caller waited only for `accepted` without a Kafka command topic, the node retries non-unrecoverable failures within a bound and parks unrecovered ones as `skipOnly` under `wow.commands.accepted` |

Rejections are tracked separately from failures via `wow.command.rejections` (by code) and logged at `INFO` with aggregate, command type, code, and request id ([Observability](../operate/observability)).

## Remote calls in a decide function

Because a decide function re-runs on version conflicts and on caller retries of uncommitted commands, every remote call inside it must either be **idempotent** or be **undone** in `onAppendFailure` ([Undo an outside act](./aggregates#undo-an-outside-act)). Prefer gathering external facts *before* deciding—via a `CommandTransformer` or a saga—whenever possible.

- **Automatic deterministic request ids (Wow clients):** Wow clients automatically derive outgoing `requestId`s from the deciding command's aggregate type, tenant, `requestId`, and sequential call index so retries deduplicate automatically. Keep outgoing calls in a stable sequential order (or pass an explicit `CommandRequest.requestId` if targets, bodies, concurrency, or coroutine dispatchers vary across attempts). For calls undone in `onAppendFailure`, pass `scope.attemptKey()` instead so retries do not hit the voided call's cached response. See [Retry and Idempotency](../reference/retry-and-idempotency#derived-request-ids-in-decide-functions-and-service-routes) for the full derivation model.
- **Error mapping:** What a failed remote call does to the deciding command depends on whether the call may have taken effect:
  - **Nothing committed:** A `CommandRejectedException` from a Wow client call propagates as a rejection only when it proves that no attempt of the called command committed (the called command itself refused at `COMMITTED`, or `wow.command.request-voided` at `ACCEPTED`) and its code is a domain code, `wow.command.invalid`, or `wow.command.refused`. Any other framework code that proves it becomes `wow.command.failed` (`500`, carrying the target's code in `rejectedCode`).
  - **May have committed:** Any other refusal at `ACCEPTED`, a rejection past the called command's commit (at `HANDLED`, or of a command a saga derived from it), and a Wow client call that timed out or ended with an unknown outcome answer `wow.command.unknown` (`503`, `retry: same-request`), so that a retry with the same request ID does not carry the call out twice.
  - **Not a Wow call:** I/O errors of other clients and third-party exceptions fail the deciding command with `wow.command.failed` (`500`).

## Codes the framework rejects with

Admission rejects malformed, unauthorized, missing-aggregate, or version-mismatched commands before they reach your decide function using `wow.*` codes. Commands failing Jakarta Bean Validation constraints (when a provider is on the class path) return `wow.command.invalid` (`400`) with per-field `violations` (property path, constraint, and message). See [Error Codes](../reference/error-codes) for the complete list and HTTP statuses.
