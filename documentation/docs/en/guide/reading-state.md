---
title: Read State
description: Read an aggregate's state over HTTP or in Kotlin, at a version or an instant, trace its history, cache it with ETags, and read your own writes.
outline: deep
---

# Read State

Read any aggregate's current state, time-travel to an earlier version or timestamp, inspect its full commit trace, cache responses with ETags, and guarantee read-your-own-write consistency—all automatically exposed over HTTP and Kotlin `QueryApi` with zero repository boilerplate. (To search across aggregates by field values, see [Query Snapshots](./queries).)

## Over HTTP

| Request | Answers |
| --- | --- |
| `GET /<context>/<aggregate>/{id}/state` | Latest state |
| `GET /<context>/<aggregate>/state` | Caller's own aggregate state (for owner-id aggregates) |
| `GET …/state?version=n` | State at exact version `n` |
| `GET …/state?at=<instant>` | State after the last commit at or before an ISO-8601 instant (encode `+` as `%2B`) |
| `GET …/state?minVersion=n` | Latest state at version `n` or later (read-your-own-write) |
| `GET …/state/trace?from=&to=&limit=` | Commits from version `from` (default `1`) to `to` (latest), up to `limit`, each with its events and resulting state |

- **Owner-id aggregates:** Every read—including `?version=`, `?at=`, `?minVersion=`, and `/state/trace`—also works without `{id}` using the caller's scope owner as the aggregate id. A caller with no owner must supply `{id}` (otherwise `400 wow.query.malformed`), and unauthenticated requests return `401 wow.auth.unauthenticated` ([One aggregate per owner](./ownership#one-aggregate-per-owner)).
- **State response shape:** Matches a snapshot query record: `tenantId`, `aggregateId`, `version`, `ownerId`/`spaceId` (`null` if absent), `deleted`, declared `access` attributes evaluated for the read ([below](#who-sees-a-state); snapshot queries hold them once an in-progress access walk catches up), `firstEventTime`, `lastEventTime`, `operator`, `firstOperator`, `schedules`, and `state` ([Query Language](../reference/query-language#field-paths)).
- **Trace response shape:** Returns `{"ref", "commits", "next"}`. Each commit matches an events query record (`aggregateId`, `tenantId`, `version`, `commitTime`, `commandId`, `requestId`, `commandType`, `ownerId`, `spaceId`, `operator`, `access` with commit-time built-in `owner`/`space`, and `events`) plus post-commit `deleted` and `state`; `next` holds the next page's `from` version or `null` at the end (`head` or `to`). For a visible aggregate, requesting `from` past the head returns `200` with `commits: []` and `next: null`, distinguishing end-of-history from a missing or hidden aggregate (`404 wow.aggregate.not-found`).
- **Snapshot vs. log replay:** Latest state reads the snapshot—or replays the log before the first snapshot, when snapshots are disabled, or when an older node wrote the snapshot omitting an event field this node understands ([What an older node does with a new field](./event-evolution#what-an-older-node-does-with-a-new-field)), triggering a background snapshot rewrite. When a type's snapshot store is separate from its event log, latest state first verifies the snapshot against the log, so it fails while the log is down; a snapshot that diverges from the log or is ahead of it, as after restoring one of the two, or that cannot be decoded, is replayed from the log instead, triggering a background refresh. Deleted aggregates remain readable with `deleted: true`.

## Who sees a state

Every state read is evaluated strictly from the caller's perspective:

- **Tenant & scope:** Uses the caller's tenant (or `Wow-Scope` for cross-scope callers). Out-of-scope states or those denied by an access policy return `404 wow.aggregate.not-found` without disclosing content (only audit logs record the reason). Note that this `404` is a no-content-disclosure rule, not side-channel resistance: response latency (e.g., `?minVersion=` answers hidden aggregates immediately while missing ones wait for `wow.query.state.min-version-wait`, and catch-up duration varies with lag) or capacity/replay/history errors (`429 wow.query.busy`, `400 wow.query.invalid` with `replay-too-long`, or `500 wow.aggregate.history-incomplete` when an aggregate has no snapshot and its log lost a version or holds one twice) can still distinguish hidden from missing aggregates. Standard scoping checks owner+space for `Ownership.OWNER` and space alone for tenant-owned aggregates ([Who reads it](./ownership#who-reads-it)); an access policy replaces it ([Where a policy applies](./ownership#where-a-policy-applies)). A read authorizer rejecting the caller outright (e.g., role check) returns `403 wow.auth.forbidden`.
- **History reads check current head:** `?version=`, `?at=`, and `/state/trace` always authorize against the aggregate *as it is now*—catching up the latest state with the log once (without waiting). Callers allowed today see the entire history; callers denied today see none of it. Commits past that head are never returned. If catching up would exceed `wow.query.state.max-replay`, the node checks the stored snapshot instead: hidden callers get `404 wow.aggregate.not-found`, visible callers get `400 wow.query.invalid` (`replay-too-long` on no parameter) until caught up or rebuilt (reads hitting a mismatched state schema trigger a background rebuild, except on older nodes unaware of newer event fields). Snapshotless aggregates longer than the replay bound return that `400` to every caller before access checks.
- **Live access-attribute derivation:** Access policies evaluate attributes derived live from the latest state (matching commands), so policy-derivation changes take effect immediately on state reads while snapshot queries follow as the access walk restamps history ([Rebuild and Replay](../operate/replay#access-attributes)). For a type that declares access attributes, three kinds of snapshot are never judged by the attributes they stored: latest and already-caught-up `?minVersion=` reads replay the log instead, within `wow.query.state.max-replay`: (1) a snapshot of another state revision (until rebuilt or retried from park), (2) a same-revision snapshot with a different schema during a rolling upgrade (until the next commit, rebuild, or replay on a node knowing all fields), and (3) an undecodable snapshot (the replay counts it in [`wow.snapshot.rejections`](../reference/observability#metrics) and triggers a background rewrite; if the replayed state cannot be decoded either, the row is left as it is and not tried again until it changes). A derivation throwing on a state fails the read with `500`. History reads always replay to head and derive live, closing narrowed access immediately upon revision bumps.
- **Masking & log integrity:** Every state and trace event applies the same `@Sensitive` masking as snapshot queries ([Masking and Visibility](../reference/masking-and-visibility)). A state or trace encountering a missing or duplicate commit in the event log always fails with `500 wow.aggregate.history-incomplete` naming the aggregate and the version—never `404` or an empty trace ([Troubleshooting](../operate/troubleshooting#queries-are-refused-or-slow)).

## Cache with ETags

State responses include `ETag: "<version>-<digest>"`, where `<digest>` hashes the exact body visible to that caller. Sending `If-None-Match` with a matching tag returns `304 Not Modified`. The tag changes whenever visible output changes—even at the same version—such as after a snapshot rebuild, schema upgrade, or masking change.

## Read your own write

Pass the version returned by a command into `GET …/state?minVersion=7` to wait until the latest state reaches at least version `7` (catching up lagging snapshots from the log). Authorization runs in this exact order:

1. **Check latest state first:** If the caller may see it and it already reached `minVersion`, return it immediately.
2. **Hidden behind `minVersion`:** If the latest state hides the aggregate and is a lagging snapshot, catch up once without waiting and re-check (so a transfer granting access becomes visible right away). If still hidden—or already at `minVersion`, snapshotless, or beyond `wow.query.state.max-replay`—return `404 wow.aggregate.not-found` immediately without waiting or disclosing log length.
3. **Visible behind `minVersion`:** Wait up to `wow.query.state.min-version-wait`, then re-check the resulting state. If still below `minVersion`, return `409 wow.query.min-version-not-reached` with the current `version` and `Retry-After` (or `404` if the caller lost visibility). Missing aggregates with zero commits wait for every caller, which is why timing can distinguish missing from hidden aggregates ([above](#who-sees-a-state)).

Commands using the default `snapshot` wait already finish after snapshot update ([Waiting for Outcomes](../concepts/waits)). For peer commands returning at `committed` ([How far a wait goes](./calling-services#how-far-a-wait-goes)), use `minVersion` for point reads; list queries reflect the write once the peer writes its snapshot.

## Replaying is bounded

Because only the latest state is stored in snapshots, reading older versions, timestamps, traces, or un-snapshotted/lagging latest states replays from the log under the log store's query bulkhead (`429 wow.query.busy` when full), capped at `wow.query.state.max-replay` commits (default `10,000`). Requests exceeding that bound fail with `400 wow.query.invalid` (`replay-too-long` on the offending parameter). Traces return `100` commits per page by default (max `1,000`). Caller checks always run before extra replay.

- **Why bounded:** Prevents a single historical read on a long-lived aggregate from replaying hundreds of thousands of commits on a serving node.
- **When to raise it:** Raise `wow.query.state.max-replay` for audit workloads that legitimately inspect deep historical states, understanding the per-read replay cost.
- **What is not bounded:** Paginated event queries ([Query Event Streams](./event-queries)) read arbitrarily long event histories without replaying state.

## In Kotlin

Inject the host's `QueryApi` bean, scope it with `of(caller)`, and read states directly:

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

- **Typed vs. dynamic reads:** Use `snapshots<ProductState>()` for local aggregates, `snapshots<OrderStateView>()` for peer aggregates (generated `<State>View`; free-shape fields as `ObjectNode`), or `snapshots(type)` for untyped JSON. Queries with field projections must use `dynamic<ObjectNode>()` (or `Map`/projection DTO) because omitted fields would break full-view deserialization.
- **Visibility & `minVersion`:** `state(id)` returns `null` for both missing and hidden aggregates. `state(id, minVersion)` follows `?minVersion=` semantics ([above](#read-your-own-write)): `null` on `404` and `MinVersionNotReachedException` on `409`.
- **Trusted & handler contexts:** `NodeQueryApi.trusted()` (only on the host bean, never on remote `QueryApi` clients) bypasses tenant, scope, and caller policies—reserve strictly for system jobs, never caller requests. Inside sagas, projections, and reactors, `context.queries` reads the entire tenant of the handled commit without owner/space/role restrictions.
- **Peers:** Peers listed under `wow.peers` are read transparently over HTTP with the same API ([Configure a peer over HTTP](./calling-services#configure-a-peer-over-http)).

The same `QueryApi` powers full snapshot queries: see [Query Snapshots](./queries).
