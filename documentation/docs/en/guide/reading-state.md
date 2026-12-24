---
title: Read State
description: Read an aggregate's state over HTTP or in Kotlin, at a version or an instant, trace its history, cache it with ETags, and read your own writes.
outline: deep
---

# Read State

Every aggregate's state can be read by its id, with nothing to configure: the latest state, the state at any earlier version or instant, and the history of commits that led to it. This page reads states over HTTP and in Kotlin. To find aggregates by their fields instead, query the snapshots: [Query Snapshots](./queries).

## Over HTTP

| Request | Answers |
| --- | --- |
| `GET /<context>/<aggregate>/{id}/state` | The latest state |
| `GET /<context>/<aggregate>/state` | The latest state of the caller's own aggregate, of one whose id is its owner's |
| `GET …/state?version=n` | The state at version `n` |
| `GET …/state?at=<instant>` | The state after the last commit at or before an ISO-8601 instant (write `+` as `%2B`) |
| `GET …/state?minVersion=n` | The latest state at version `n` or later: read your own write |
| `GET …/state/trace?from=&to=&limit=` | The commits from version `from` (1) to `to` (the last), at most `limit` of them, each with its events and the state after it |

Every read of an aggregate whose id is its owner's, `?version=`, `?at=`, `?minVersion=` and `/state/trace` included, is also served without the id: its id is the owner of the scope the caller reads in. A caller with no owner names the id; without one it is answered `400 wow.query.malformed`, and an unauthenticated caller `401 wow.auth.unauthenticated` ([One aggregate per owner](./ownership#one-aggregate-per-owner)).

A state answers the record a snapshot query returns for the aggregate: `tenantId`, `aggregateId` and `version`; `ownerId` and `spaceId`, `null` when it has none; its `deleted` mark and its declared `access` attributes, those the read was admitted on ([below](#who-sees-a-state)), which a snapshot query's record holds only once an access walk under way has reached it; `firstEventTime` and `lastEventTime`; `operator` and `firstOperator`, who sent its last command and its first; `schedules`, the schedules it keeps by key, each with its rule; and the `state` itself. [Query Language](../reference/query-language#field-paths) describes each field. A trace answers `{"ref", "commits", "next"}`: each commit has the record an events query returns (`aggregateId`, `tenantId`, `version`, `commitTime`, `commandId`, `requestId`, `commandType`, `ownerId`, `spaceId`, `operator`, `access` with its built-in `owner` and `space` as of that commit, and `events`) plus the aggregate's `deleted` mark and `state` after it, and `next`, the next page's `from` version or `null` at the end of the trace (the aggregate's head, or `to` when earlier). For a visible aggregate, a `from` past its head answers `200` with `commits: []` and `next: null`, so the end of a history is distinct from a missing or hidden aggregate (`404 wow.aggregate.not-found`).

The latest state is the snapshot, or, before the aggregate's first snapshot or with its snapshots off, its log replayed. So it is while an older node wrote the snapshot without a field of its events that this node reads ([What an older node does with a new field](./event-evolution#what-an-older-node-does-with-a-new-field)). That read has the snapshot written again in the background, so a later one answers from it. A deleted aggregate's state reads like any other, with `deleted` set.

## Who sees a state

A state is read as its caller sees it:

- The tenant is the caller's, or the one `Wow-Scope` names for a caller allowed to act across scopes.
- A state outside the caller's scope, or one its aggregate's access policy hides from the caller, answers `404 wow.aggregate.not-found` and discloses nothing of the state's content; only the audit learns why. This `404` is a no-content-disclosure rule, not timing or capacity side-channel resistance: a caller may still tell a hidden aggregate from a missing one by response time (for example, `?minVersion=` answers a hidden aggregate at once while a missing aggregate waits for `wow.query.state.min-version-wait`, and a bounded catch-up's duration varies with lag) or by capacity and replay statuses (`429 wow.query.busy` when the log store's query bulkhead is full, or `400 wow.query.invalid` with `replay-too-long` when an aggregate has no snapshot and its log runs past `wow.query.state.max-replay`). The scope is the caller's owner and space for an aggregate of `Ownership.OWNER`, and its space alone for one that belongs to its tenant ([Who reads it](./ownership#who-reads-it)); a policy decides in its place ([Where a policy applies](./ownership#where-a-policy-applies)). A read authorizer that refuses the caller outright, such as a role check, answers `403 wow.auth.forbidden` instead.
- A state at an older version or an instant, and a trace, are read as the aggregate is now: the caller is checked on the aggregate at its log's head, its latest state caught up with the log once, without waiting, whatever a lagging snapshot shows. So a caller who may read the aggregate reads its whole history, versions recorded before it could included, and one who may not reads none of it, not even the versions it once could. No commit after that head is answered: a trace ends there, a later version is not found, and a later instant is answered the head. A catch-up that would replay more than `wow.query.state.max-replay` commits, from a snapshot that lags its log by more or from version 1 past one that no longer fits the model, reaches no head: the caller is checked on the latest state as stored, the one state the node can read. One it hides is answered `404 wow.aggregate.not-found`; one it shows `400 wow.query.invalid` with `replay-too-long` on no parameter, until the snapshot catches up or is rebuilt. A read refused past a snapshot of another state schema has it rebuilt in the background itself, so a later one is answered; not on an older node that does not know a field of the events, which leaves a newer node's snapshot as it is ([What an older node does with a new field](./event-evolution#what-an-older-node-does-with-a-new-field)). An aggregate with no snapshot whose log is longer than that bound cannot be read within the bound: every caller is answered that `400` before any is checked, as for its latest state.
- An access policy is checked on the attributes the latest state derives now, as a command is, whatever its snapshot stored: after a changed derivation, a state read follows it at once, while the queries follow it as the access walk restamps the history ([Rebuild and Replay](../operate/replay#access-attributes)). The node derives them from a snapshot it reads back as its state, as it does to run a command. Three cases keep the attributes the snapshot stored, as the snapshot queries do. A snapshot of another state revision keeps them until the revision's rebuild rewrites it (a parked one until its entry is retried), so a release that both raises the state revision and narrows access is closed by the rebuild, not at once. A snapshot of another state schema at the same revision (a property added since, or one a newer release removed, during a rolling upgrade) keeps them until it is written again: by the aggregate's next commit, by a rebuild, or after a load or a read of its history that had to replay the log, on a node that knows every field of its events. So does a snapshot whose state does not decode, but no load has that one written again: every load past the cache replays the log. A derivation that throws on a snapshot's state fails the read (`500`): who may see the state cannot be decided. The three cases are a read of the latest state's, and of `?minVersion=` while the snapshot has reached the version. A read of the history is checked on the state at the log's head, which the node replays and derives now in every case: a release that raises the state revision and narrows access closes it at once; a snapshot that does not fit the model is caught up from version 1, so the history is refused past `wow.query.state.max-replay` until the snapshot is rebuilt; and a derivation that throws on that state fails the read (`500`) too.
- Every state, and every event of a trace, is masked as the snapshot queries mask it.
- A state or a trace that needs a commit missing from the middle of the event log fails with `500`; it is never answered as not found or as an empty trace ([Troubleshooting](../operate/troubleshooting#queries-are-refused-or-slow)).

## Cache with ETags

A state answers `ETag: "<version>-<digest>"`, the digest a hash of the body as the caller reads it. A request with `If-None-Match` naming that tag answers `304 Not Modified`. The tag changes whenever what the caller reads changes, even at the same version: after a snapshot rebuild, an upgrade or a change of masks.

## Read your own write

A client that sent a command and wants to see its effect reads with the version the command's result gave it: `GET …/state?minVersion=7`. The node answers the latest state once it reaches that version, catching a lagging snapshot up with the log. Who may see it is decided in this order:

- The caller is checked on the latest state first, as for every state read. A state it may see that has reached the version is the answer.
- A latest state that hides the aggregate from the caller and is a snapshot behind the version is caught up with the log once, without waiting, and the caller is checked on the state reached: a write that lets the caller see the aggregate, such as a transfer of it to the caller, is seen at once. A caller that state still hides, one hidden on a latest state that has reached the version or that is the log already (no snapshot), and one whose catch-up would replay more than `wow.query.state.max-replay` are answered `404 wow.aggregate.not-found` at once: they never wait, and are never told how far the log runs.
- A caller who may see a state behind the version waits for it, and is checked on the state the wait ends at. A version not committed within `wow.query.state.min-version-wait` answers `409 wow.query.min-version-not-reached`, with that state's `version` and `Retry-After`, or `404` when that state hides the aggregate from the caller. An aggregate with no commit yet is waited for by every caller, so response time can distinguish a missing aggregate from a hidden one ([above](#who-sees-a-state)).

A command that waits for its snapshot, the default wait, already returns after the snapshot holds its commit, so a read right after it sees it ([Waiting for Outcomes](../concepts/waits)). A command that goes to another service through its command topic or to its internal port returns at its commit ([How far a wait goes](./calling-services#how-far-a-wait-goes)): read its state with `minVersion`, and expect a list to hold it only once its snapshot is written.

## Replaying is bounded

Only the latest state is kept, in the snapshot. A read of an older version, an instant or a trace rebuilds the state it answers from the log, from version 1, since the snapshot is past it. Such reads, and a latest state read from the log (before the first snapshot or with snapshots off, over a snapshot that lacks a field, or catching a lagging one up for `?minVersion=` or for a read of the history), run under the query bulkhead of the aggregate's log store (`429 wow.query.busy` when it is full), and replay at most `wow.query.state.max-replay` commits, 10,000 by default: a state further away answers `400 wow.query.invalid` with the violation `replay-too-long` on the parameter that asks for it. A trace returns 100 commits per page by default, and at most 1,000. The caller is checked before anything else is replayed. A read of the latest state, `?minVersion=` included, checks it on the latest state: before the first snapshot or with snapshots off, that latest state is itself the log replayed, and a caller it hides makes the node read no more, but for the one bounded catch-up of a `?minVersion=` read [above](#read-your-own-write). A read of the history checks it on that state caught up with the log once ([above](#who-sees-a-state)), which is all a caller it hides makes the node read.

- **Why the bound.** One read of an old state of a long-lived aggregate would otherwise replay its whole history on the node that serves it.
- **When to raise it.** A deployment that reads states far back in long histories, an audit view of an aggregate's ten-thousandth version say, raises `wow.query.state.max-replay`; each such read then costs up to that many commits.
- **What it does not bound.** The events: an aggregate's event history, however long, is read page by page through the events query ([Query Event Streams](./event-queries)). Only a read that replays the log is bounded: a state at an older version or an instant, a trace, which carries the state after each commit, and a latest state read from the log.

## In Kotlin

The host provides a `QueryApi` bean. Choose the caller with `of(caller)`, then read a state by its id:

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#read -->

```kotlin
// The ordering api's generated view of the order's state: the read finds the aggregate from it.
val orders = basket.bean<QueryApi>().of(alice).snapshots<OrderStateView>()
val state = checkNotNull(orders.state("client-alice-1"))
state.scope.ownerId.assert().isEqualTo("alice")
state.state.items.single().productId.assert().isEqualTo("mug")
state.state.totalAmount.assert().isEqualByComparingTo("17.00")
// The ordering on the memory backend serves its snapshot queries too: alice lists her one order. The submission
// was answered at its commit, so the list holds the order once its snapshot is written: the test polls for it.
eventually("alice's order listed") { orders.list(ListQuery.of(MatchAllFilter)).toList().size == 1 }
// A projection leaves out fields the view requires: it reads the rows as JSON.
val statuses = listQuery { projection { include(EshopOrderingContract.Order.STATE__STATUS) } }
val projected = orders.dynamic<ObjectNode>().list(statuses).toList().single()["state"]
projected.propertyNames().asSequence().toList().assert().containsExactly("status")
// Bob, another buyer, sees none of it.
val bob = Caller.of(scope = Scope("bob"), subject = "bob")
basket.bean<QueryApi>().of(bob).snapshots<OrderStateView>().state("client-alice-1").assert().isNull()
```

- `snapshots<OrderStateView>()` reads another context's aggregate, its state decoded as the view its api generates (`<State>View`, the state's fields; free-shape content an `ObjectNode`); `snapshots<ProductState>()` reads a type of this service, its state decoded as the class. `snapshots(type)` reads a type by its name, its state as JSON.
- A typed read reads whole states. A query that projects fields reads its rows through `dynamic<ObjectNode>()` (or a `Map`, or a class of the projected fields): a projection leaves out fields the view requires.
- `state(id)` answers `null` for a state the caller may not see, alike to a missing one. `state(id, minVersion)` reads your own write by the same rule as `?minVersion=` ([above](#read-your-own-write)): `null` where the route answers 404, and `MinVersionNotReachedException` where it answers 409.
- `trusted()`, on the node's `NodeQueryApi` (the type of the host's bean; a client's `QueryApi` has none), reads as trusted code: no tenant, owner or space restricts it, and no policy that reads the caller, such as a role check, applies. Use it for system jobs, never for a request that has a caller.
- A peer listed under `wow.peers` is read over HTTP with the same calls ([Call Other Services](./calling-services#configure-a-peer-over-http)).
- In a saga, a projection or a reactor, `context.queries` reads the whole tenant of the commit being handled: no owner, space, attribute or role restricts it.

The same `QueryApi` runs the snapshot queries: [Query Snapshots](./queries).
