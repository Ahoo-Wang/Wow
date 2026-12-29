---
title: Deciding and Evolving
description: How separating business decisions from state evolution eliminates ORM boilerplate, makes unit tests instant, and keeps domain models clean for years.
---

# Deciding and Evolving

In typical layered services, business rules are tangled with ORM entities, repository mocks, transactions, and HTTP controllers. Testing one withdrawal rule means spinning up a mock database or Spring context—and every refactor risks breaking hidden side effects.

Wow strips a domain model down to plain Kotlin classes and functions. You write business rules once; the compiler binds them at build time with zero reflection and zero infrastructure imports.

## Five Kinds of Function

Every piece of domain logic in Wow fits one of five clear roles:

| Function | Inputs | Returns | May do I/O | On failure |
| --- | --- | --- | --- | --- |
| **Decide** | Current state + command | Events, no change, or rejection | Yes (via bound domain services) | Command fails or rejects; nothing is written except events carried by a rejection |
| **Evolve** | State + one event | Nothing (mutates state) or new state | **No** | Model bug—fails fast |
| **Project** | Committed event stream + new state | Nothing | Yes (idempotent writes) | Parks only this aggregate for this projection |
| **React** | Committed event stream + new state | Nothing | Yes (idempotent effects) | Parks only this aggregate for this reactor |
| **Saga** | Committed event stream + new state | Commands to send | Yes | Parks this aggregate unless the rejection is handled |

**Decide** and **Evolve** live on an aggregate. **Project**, **React**, and **Saga** live on processors that subscribe to the event log ([Subscriptions, Failures and Replay](./subscriptions)).

## Decide, Then Evolve {#decide-then-evolve}

Wow separates **Decide** from **Evolve** because they answer two fundamentally different questions:

```mermaid
flowchart LR
    CMD[Command] --> DECIDE[Decide<br/>Check rules · May do I/O]
    STATE[(Current State)] --> DECIDE
    DECIDE -->|Rejected| REJ[Structured Rejection<br/>HTTP Problem + Error Code]
    DECIDE -->|No Change| NOOP[Accepted · No Append]
    DECIDE -->|Events| EVOLVE[Evolve<br/>Pure · No I/O]
    STATE --> EVOLVE
    EVOLVE --> NEW[(New State)]
    DECIDE -->|Events| LOG[(Append to Event Log)]
```

- **Decide** answers *"Given what is true now, what should happen?"* Every business rule lives here. A decision returns one of three values—**events**, **no change**, or a **rejection** (with an `@ErrorCode` declared in the Manifest and mapped automatically to an HTTP status).
- **Evolve** answers *"Given that this event happened, what is the new state?"* Because historical events are replayed forever to rebuild state, Evolve is strictly pure: no I/O, no clocks, no external services.

Here is the complete payoff from the quickstart bank account—a decision function and its pure evolution:

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt#withdraw -->

```kotlin
fun onCommand(command: Withdraw): Withdrawn {
    if (command.amount > state.balance) {
        reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
    }
    return Withdrawn(command.amount)
}
```

```kotlin
fun onSourcing(event: Withdrawn) {
    balance -= event.amount
}
```

Because Decide and Evolve are pure domain terms, testing needs no database, no mocks, and no server—just events, commands, and assertions:

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt#withdraw -->

```kotlin
@Test
fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
    given(AccountOpened("Alice"), Deposited(100))
    whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
    whenCommand(Withdraw(30)) {
        expectEvents(Withdrawn(30))
        expectState { balance.assert().isEqualTo(70) }
    }
}
```

There is no exception-swallowing error handler on an aggregate: a business refusal is an explicit rejection branch in Decide, while compensating actions after downstream failures belong in a [Saga](../guide/sagas).

## What Decide Can Reach {#what-decide-can-reach}

Decide can interact with the outside world only through inputs the kernel controls:

- **Domain services** declared as parameters of the command function. The compiler wires them once at model creation—zero per-command reflection or DI lookup.
- **The decide scope**, which lets a decision reserve a [unique key](../guide/unique-keys), register a rollback compensation if the append fails, [schedule a future command](../guide/scheduling), or return extra results to the caller.
- **The command** itself—either the plain payload or the admitted command carrying the aggregate reference, caller scope, and request facts.

Tenant, owner, space, and operator never come from the command body—admission establishes them (along with the target aggregate ID, from the route, an `@AggregateId` property, or generation) before Decide runs ([Identity, Tenancy and Access](./identity)).

### After Hooks {#after-hooks}

An after hook runs immediately after the command function on the same state and may append additional events to the same atomic commit. If an after hook fails, the entire command fails and nothing is written. Use it for cross-cutting domain events shared by a group of commands.

### Lifecycle Commands {#lifecycle-commands}

Every aggregate handles up to four built-in lifecycle commands without extra code (`@AggregateRoot(lifecycle)`): **delete**, **restore**, **transfer owner** (omitted when the owner is fixed, such as `TENANT` ownership or `idSource = OWNER`), and **transfer space**—plus system commands for snapshot rebuilds and saga-driven schedule management. Their decisions and metadata evolutions are supplied by the kernel and reflected in snapshots.

## Safe Mutable or Immutable State

You can write Evolve by mutating fields in place (the default, avoiding allocation overhead) or by returning a new immutable state object. Mutable state is completely safe because the kernel enforces three invariants:

1. **No half-mutated state on failure**: The kernel checks out a state instance per attempt and returns it to cache only after the append commits; failed attempts discard the instance.
2. **Single-threaded per aggregate**: Each aggregate executes commands one at a time on its own lane.
3. **Immutable version views**: On commit, the kernel serializes the state once; snapshots and subscriptions read that snapshot view, never the live mutable instance.

Never mutate state inside Decide or an after hook—the test DSL detects and fails any test that violates this rule.

## Compile-Time Binding and Call Shapes

Service domains are written with Kotlin annotations. At build time, the KSP compiler validates the model, generates zero-reflection binding code (`ModelProvider`), and emits the [Manifest](./contract). *(For kernel embedding and standalone unit tests, `wow-kernel` also offers the Kotlin Decider DSL, `aggregate(...)`.)*

To keep pure decisions as fast as a local method call, the compiler selects the exact call shape at build time from each function's signature:

| Shape | Signature | Runtime execution |
| --- | --- | --- |
| **Plain** | Regular function | Called inline on the aggregate lane—zero coroutine suspension or thread hop |
| **Suspending** | `suspend` | Runs in the current coroutine; suspends only on real I/O |
| **Reactor** | Returns `Mono` / `Flux` / `Publisher` | Bridged via the Reactor adapter module |

Mark blocking plain functions (such as JDBC projections) with `@Blocking` so the runtime dispatches them onto virtual threads instead of stalling other aggregates.

## Events Change Over Time {#events-change-over-time}

Because the event log is permanent while code evolves, Wow treats event evolution as a first-class compile-time contract:

- **Stable names**: Events are stored by logical name (`context.aggregate.EventName`), not Kotlin package or class name. Moving packages never breaks history; renaming a class stays safe with `@Name`, and legacy names stay readable via `@Alias`.
- **Revisions & upcasters**: When an event's shape changes, increment its revision and provide an upgrade function from the previous revision. The compiler verifies an unbroken chain from revision 1 to current.
- **Retirement**: Obsolete event types can be declared retired on the aggregate so replay and subscriptions skip them cleanly.

## Go Deeper

- Build your first aggregate: [Write an Aggregate](../guide/aggregates)
- Declare structured error codes: [Rejections and Error Codes](../guide/rejections)
- Evolve schemas safely: [Evolve Events](../guide/event-evolution)
- Test domain rules without infrastructure: [Test Domain Code](../guide/testing)
- Look up every domain annotation and payload serialization rule: [Annotations](../reference/annotations), [Schema and Serialization](../reference/schema-and-serialization)
