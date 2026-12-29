---
title: Test DSL Reference
description: Complete API reference for wow-test, wow-test-query, and wow-test-spring-boot specifications, steps, expectations, runtime invariants, and contract inspection helpers.
outline: deep
---

# Test DSL Reference

This reference documents every step, expectation, runtime invariant, and contract-inspection helper provided by `me.ahoo.wow:wow-test`, `me.ahoo.wow:wow-test-query`, and `me.ahoo.wow:wow-test-spring-boot`.

For task-oriented recipes and examples, see [Test Domain Code](../guide/testing) and [Test a Service](../guide/testing-services).

## Artifacts and entry points

| Artifact | Entry points | Purpose |
| --- | --- | --- |
| `me.ahoo.wow:wow-test` | `aggregateSpec` / `aggregateSpecTests`, `sagaSpec` / `sagaSpecTests`, `projectionSpec` / `projectionSpecTests`, `reactorSpec` / `reactorSpecTests`, `scheduleSpec` / `scheduleSpecTests`, `accessPolicySpec`, `routeCall`, `answeringCommandClient`, filter & Manifest helpers | Pure-Kotlin in-memory domain testing against the real kernel and compiler-generated bindings |
| `me.ahoo.wow:wow-test-query` | `memoryQueries`, `givenSnapshots`, `givenDataset`, `dynamicDatasets`, `serviceManifest`, `aggregateOf`, `peerContracts`, `peerContractOf`, `snapshotFieldsOf`, `snapshotFieldOf` | Real in-memory query engine (matching PostgreSQL/MongoDB capabilities) + Manifest/query-field contract assertions |
| `me.ahoo.wow:wow-test-spring-boot` | `wowServer<App>`, `wowInMemoryServer<App>`, `@WowTestInMemory`, `wowLocal` / `runWowLocal`, `fakePeer`, `publishStateEvent`, `eventually`, `assertRejected`, `serviceOpenApi`, `serviceOpenApiTree`, `openApiTreeOf` | In-process Spring Boot test server, multi-service harness, peer stubs, and OpenAPI 3.1 contract inspection without starting Spring |

- Spec functions return `Unit` (for `@Test`); their `*Tests` twins return `Stream<DynamicNode>` (for JUnit 5 `@TestFactory`).
- **Generated factory naming:** `<root>Model(context, services…, configure)` names each service parameter after its type (with `@DependencyName("express")` appended as `paymentPolicyExpress`). `<processor>Handlers(services…)` names services after the processor's constructor parameters.
- **Clock & IDs:** specs freeze time at `start` (`2026-01-01T00:00:00Z` by default) until `advanceTime` moves it. `scope.ids` yields sequential IDs (`id-1`, `id-2`, …).

## `aggregateSpec` / `aggregateSpecTests` {#aggregatespec-aggregatespectests}

Default target: `id = "aggregate-1"` in `tenantId = "(0)"` (or `caller`'s tenant). Pass `policy = …` whenever the model declares `@Access` attributes (omitting `policy` fails the spec just as node startup refuses it); pass `fixedTenant = …` to test a fixed-tenant aggregate.

### Arrange and act steps

| Step | Behavior |
| --- | --- |
| `given(vararg events, scope, operator, commitTime = now)` | Commits events as one stream (applying `scope`, `operator`, `commitTime`). |
| `givenState(state, version, scope)` / `givenState(version, scope) { … }` | Starts at a serialized state snapshot without replaying history (must be the first step; state must serialize via JSON). |
| `givenRecords(vararg records, scope, operator, commitTime)` | Commits raw `PublishedEvent` records (testing retired events and `@Upgrade` chains). |
| `expectUpgradesReadPublishedRecords(record)` | Runs event upgrades on both stored and schema-masked published records and fails if results differ. |
| `givenReservation(namespace, key, owner, tenancy)` | Pre-reserves a unique key (`TENANT` by default, or `SYSTEM`) for another aggregate of the same type. |
| `reserve(targets)` | Registers `ReservedTargets` so commands targeting reserved scopes are refused as at gateway admission. |
| `givenCommands(vararg commands, target, headers, operator, caller)` | Runs setup commands; fails the spec if any rejects or throws. |
| `whenCommand(command, target, requestId, expectedVersion, headers, operator, caller) { … }` | Sends a command through the kernel and runs expectations. Enforces gateway caller/tenant/`crossScope`/length guards and rejects `app_id` in `headers`. |
| `whenConflicted(command, competing = emptyList(), conflicts = 1, …) { … }` | Forces `conflicts` append version conflicts (optionally committing `competing` first) to test `onAppendFailure` compensation and fresh `attemptKey()`. |
| `asCaller(caller) { … }` | Runs commands in the block as `caller` (fails if tenant mismatches). |
| `advanceTime(duration) { … }` | Advances spec clock and fires due self-targeted timers; block checks the last fired command. |
| `expectNothingDue(within)` | Advances clock and fails if any self-targeted timer falls due. |
| `ref(name)` / `fork(name, from, model) { … }` | Marks a checkpoint; forks an isolated copy (log, timers, reservations, IDs, clock), optionally swapping domain services via `model`. |
| `holds(namespace, key, tenancy)` / `ref` / `now` / `timer(key)` | Inspects active key reservation, target `AggregateRef`, current spec instant, or `ScheduledTimer` view. |

### Aggregate expectations

| Expectation | Passes when |
| --- | --- |
| `expectEvents(vararg events)` / `expectEventTypes(vararg types)` | Exact events or event classes committed in order (path-level diffs on mismatch). |
| `expectEvent<E> { … }` / `expectEventEnvelope<E> { … }` | Single event `E` committed (envelope adds `ref`, `version`, `commandId`, `requestId`, `headers`). |
| `expectEventCount(n)` / `expectUnchanged()` / `expectVersion(n)` / `expectDeleted()` | Exact event count, `Decision.NoOp`, post-command version, or aggregate deletion. |
| `expectRejected(code) { … }` | Rejected with `code` (local or full name); combine with `expectEvents` for rejections with events (creation rejections with events fail the test). |
| `expectError<T> { … }` / `expectNoError()` | Decide function threw `T`, or neither threw nor rejected (`error` holds the thrown exception). |
| `expectCompensated(times = null) { … }` / `expectContended(attempts = null)` | `onAppendFailure` ran (`times` times), or append conflicts exhausted kernel retries. |
| `expectState { … }` / `expectState(expected)` | Post-command state matches assertions or equals `expected` field-by-field. |
| `expectResult(key, value)` / `results` | Committed command added `putResult` entry (fails if nothing committed). |
| `expectScope(scope)` / `expectAccess(attributes)` | Post-commit scope or exact `@Access` attribute map matches. |
| `expectScheduled(key, command, rule)` / `expectScheduleCancelled(key)` | Command scheduled or schedule cancelled. |
| `fork(name) { … }` / `fork(name, model) { … }` | Branches from this command's outcome. |

### Automatic invariants and boundaries in `aggregateSpec`

- **State immutability in decide:** compares state before and after every command function and after-hook; fails if mutated directly.
- **Deterministic replay (no clock / random):** after every commit, waits for the JVM clock to advance (< 1 ms), replays from history/given state, and fails if the state JSON differs (catches millisecond-level clock/random reads; pair with detekt for coarse date reads).
- **Map key order (`jsonb` stored form):** keeps each event with map keys in PostgreSQL `jsonb` order ([JSON Values](./json-values)) and decides each command on the state read back from its JSON in that order (while `expectState` checks the state the command left, and the replay check above rebuilds from events alone). Sourcing that relies on insertion order, or a command that mutates one mutable object shared across two state members after an earlier command or `given(...)` added it, fails the replay check (sharing built inside `givenState`, where replay also starts from its JSON, or mutations completed within `given(...)` history are not detected); command logic that relies on insertion order decides on `jsonb`'s key order instead, so assertions on its outcome catch it.
- **Manifest schema compliance:** when the module's completed Manifest is on the test classpath, validates every committed state/event against its schema and verifies no `@Sensitive` value leaks outside marked paths.
- **`@WowTestDsl` receiver scoping:** inner blocks cannot implicitly access outer receivers (use `val` bindings or `this@whenEvent`). Inside `expectEvent<E> { }`, event fields shadow test-class properties of the same name.
- **Timer simulation:** follows node defaults (`wow.timers.max-attempts = 10`, backoff, `FIRED` for cross-context targets, skips admission validators/tenant refusals; same-context cross-aggregate timers fail by name — assert with `expectScheduled` and test the target in its own spec).
- **Callers with no owner:** a command sent without a caller, or with one that has no owner, reaches only an aggregate that records no owner, as on a node. For a member of staff, give `Caller.of(..., tenantLevel = true)`.
- **Admission & timeout boundaries:** `aggregateSpec` does **not** run Bean Validation (`@Positive`, `@NotBlank`), `\u0000` body checks, reserved `Wow-*` header checks, command JSON round-trips, anonymous-tenant defaults, or `wow.executor.decide-timeout` (use JUnit `@Timeout` for potentially hanging decides, Hibernate Validator with `ParameterMessageInterpolator` for unit constraint tests, or `wowServer` in service tests).

## `sagaSpec`, `projectionSpec`, and `reactorSpec`

Pass compiler-generated `<processor>Handlers(services…)` to `sagaSpec`, `projectionSpec`, or `reactorSpec` (and their `*Tests` twins). Each handler receives an isolated JSON-round-tripped copy of the commit's state and events with map keys in PostgreSQL `jsonb` order (failing immediately if state/events cannot serialize/deserialize).

### Processor steps

| Step | Behavior |
| --- | --- |
| `givenAggregate(model, id, vararg history, tenantId, scope)` | Seeds an aggregate by replaying `history` (one commit per event at `2026-01-01T00:00:00Z`); an `AggregateRef` overload is also provided. |
| `fixedTenant(type, tenantId)` | Registers a fixed-tenant target aggregate (also passable via `sagaSpec(handlers, fixedTenants)`). |
| `whenEvent(vararg events, on, by, headers, operator, handler) { … }` | Commits events on `on` (command type from `by`) and dispatches to matching handlers (`handler` filters to one). Fails if no handler subscribes to the aggregate at all; `expectHandledBy()` asserts all handlers skipped the event type. |
| `whenEvent(stateEvent, handler) { … }` | Dispatches a hand-built `stateEvent(ref, state, vararg events, version, …)` (e.g. peer `<State>View` or `publishedEvent(name, body, revision)`). |
| `whenCommitsInterleaved(vararg commits) { … }` | Runs every valid delivery interleaving across independent aggregates and checks order invariants (`expectSameOrderAt`, `expectSameOrderAtEachTarget`, `sequencesAt`). |
| `whenRedelivered(on, handler) { … }` | Redelivers the latest commit to test idempotency. |
| `whenDeliveredLate(version, on, handler) { … }` | Redelivers an older commit after newer ones to test version guards. |
| `whenRejected(command, code, message, handler) { … }` / `whenCommitted(command, version, aggregateId, duplicate, handler) { … }` | Delivers a rejection or commit receipt (also callable nested inside processor expectation blocks; `code` must exist in target contract or `FrameworkCodes`; use `rejectedReceipt` / `committedReceipt` Overloads for external receipts). |
| `answerCalls { … }` | Stubs `context.call` with `committedResult(cmd)`, `rejectedResult(cmd, code)`, `failedResult(cmd, code)`, or a thrown exception. |
| `givenQueries(queries)` / `givenSnapshots(…)` / `givenDataset(…)` | Supplies read side (`memoryQueries { snapshot(…); snapshots(…); dataset(…); datasetRows(…); datasetAccess(…); datasetProvisional(…); datasetUnavailable(…) }` from `wow-test-query`, passing `access = listOf(policy)` for `@Access` aggregates). Enforces PostgreSQL/MongoDB query capability rules. |
| `fork(name) { … }` | Forks an isolated copy of the spec. |

### Processor expectations

| Expectation | Passes when |
| --- | --- |
| `expectCommands(vararg bodies)` / `expectCommandTypes(vararg types)` | Exact derived commands or classes in order (note: fixed-tenant routing is applied by runtime after derivation). |
| `expectCommand(body, to)` / `expectCommand<C> { … }` / `expectCommandEnvelope<C> { … }` | Single derived command matching body/target or envelope (`ref`, IDs, scope, headers, operator). |
| `expectCommandCount(n)` / `expectNoCommand()` | Exact derived command count or zero commands. |
| `expectCalls(vararg bodies)` / `expectNoCall()` | Exact synchronous `context.call` bodies or none. |
| `expectScheduled(…)` / `expectScheduleCancelled(…)` / `expectNoSchedule()` | Exact schedule/cancel operations or none. |
| `expectHandledBy(vararg functions)` | Exact handler names invoked in order. |
| `expectDeterministic()` | *(Saga only)* Re-runs with a fresh context and verifies identical command bodies and IDs. |
| `expectError<T> { … }` / `expectNoError()` | Handler threw `T` or succeeded. |
| `expectRetried(attempt = 1)` / `expectParked(attempt)` | Runtime classifies the failure/rejection as retryable or parked at `attempt` (uses framework rules, `@Retry`, and module/built-in classifiers; real `@Retry(timeout)` applies; does not sleep or run application `FailureClassifier` beans). |

Raw collections `commands`, `calls`, `schedules`, `handled`, and `error` are available inside check blocks.

## `scheduleSpec` / `scheduleSpecTests` {#schedulespec-schedulespectests}

Tests `@OnSchedule` saga handlers against the real `<context>.schedule` job aggregate:

| Step / property | Behavior |
| --- | --- |
| `enable(job, tenantId, rule, partition)` / `reschedule(…)` / `disable(…)` | Sends `EnableJob` / `RescheduleJob` / `DisableJob` (acts on all partitions of `SHARDED` jobs unless `partition` is set). |
| `advanceTime(duration) { … }` | Advances clock, triggers due slots (coalescing missed slots unless `CATCH_UP`), and checks derived commands with saga expectations (fails if no slot was due when a block is given). |
| `whenTick(tick) { … }` | Dispatches a synthetic `ScheduleTick` directly without the job aggregate, forwarding `origin` and `aggregateIds` without applying `run-job` command filtering (test `aggregateIdsHandled()` filtering through `POST /wow/ops/schedules/run-job`). |
| `ticks` / `now` / `instanceOf(job, tenantId, partition)` | Inspects delivered ticks, spec time, and job instance state. |
| `answerCalls { … }` / `givenQueries(queries)` | Same as `sagaSpec`. |

## `routeCall` and `accessPolicySpec`

- **`routeCall(caller, target, reserved, queries, commands, requestId, platformRoles)`:** invokes `@ServiceRoute` handler functions directly. Defaults to anonymous caller and `requestId = "request-1"`. Enforces node pre-handler guardrails in order (reserved subjects / platform roles → `403`, disallowed `target` → `403`, invalid `requestId` → `400`; does not model authorizers, content negotiation, or HTTP headers). Pair with `answeringCommandClient { call -> call.committed(…) / call.rejected(…) / call.failed(…) }` (recorded in `calls`) and `memoryQueries { … }`.
- **`accessPolicySpec(model, policy)`:** evaluates `AccessPolicy<S>` identically to the kernel and query engine using `given(…)` or `givenState(state, scope)`, then `whenCaller(subject, claims, roles)` (or `whenCaller(Caller.ofService(…))`) with `expectRead()`, `expectNoRead()`, `expectWrite()`, `expectNoWrite()`. Fails if the policy references an undeclared attribute or `OWNER` on a `TENANT` aggregate.

## Contract and Manifest inspection helpers

Use these public test helpers instead of opting into `@InternalWowApi`:

| Module | Helpers | Inspects |
| --- | --- | --- |
| `wow-test` | `queryIndexesOf`, `queryIndexKeysOf`, `expectQueryIndexKeys`, `stateSchemaOf`, `statePropertiesOf`, `expectFilter`, `findFilter`, `findFilters`, `flatten` | Completed Manifest fragments on the classpath and `FilterExpression` trees |
| `wow-test-query` | `serviceManifest`, `aggregateOf`, `stateSchemaOf`, `statePropertiesOf`, `peerContracts`, `peerContractOf`, `snapshotFieldsOf`, `snapshotFieldOf` | Merged service Manifest, peer contracts, and compiled snapshot query field descriptors (`@QueryTemporal`, titles, sensitivity) |
| `wow-test-spring-boot` | `wowServer<App>`, `wowInMemoryServer<App>`, `@WowTestInMemory`, `wowLocal` / `runWowLocal`, `fakePeer` (`PeerAnswer`), `publishStateEvent`, `eventually`, `assertRejected`, `serviceOpenApi`, `serviceOpenApiTree`, `openApiTreeOf` | In-process Spring Boot servers (`WowServer` HTTP/command/query clients), peer stubs, in-memory topic injection, and OpenAPI 3.1 document rendering without starting Spring |
