# The model: aggregates, commands, events, state

The job: put a business rule where it holds. An aggregate decides each command from the command and its current state; the events it decides are the only thing written; the state is evolved from them. Verify every annotation and signature below in the target's version (`me.ahoo.wow.api.*`), and the generated code in its `build/generated/ksp`.

## One aggregate, whole

The quickstart's account: a state evolved by `onSourcing`, a root whose `onCommand` functions decide, and the rejection codes it answers with. A deposit's positive amount is no rejection: it is `@field:Positive` on the `Deposit` class, checked at admission.

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt -->

```kotlin
package me.ahoo.wow.example.quickstart

import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.ErrorCode
import me.ahoo.wow.api.decide.reject

class AccountState {
    var owner: String = ""
        private set
    var balance: Long = 0
        private set

    fun onSourcing(event: AccountOpened) {
        owner = event.owner
    }

    fun onSourcing(event: Deposited) {
        balance += event.amount
    }

    fun onSourcing(event: Withdrawn) {
        balance -= event.amount
    }
}

@AggregateRoot
class Account(private val state: AccountState) {
    fun onCommand(command: OpenAccount): AccountOpened = AccountOpened(command.owner)

    fun onCommand(command: Deposit): Deposited = Deposited(command.amount)

    fun onCommand(command: Withdraw): Withdrawn {
        if (command.amount > state.balance) {
            reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
        }
        return Withdrawn(command.amount)
    }

    /** The codes it rejects with, by local name: the Manifest and its answers say `bank.account.insufficient-balance`. */
    object Rejections {
        @ErrorCode(description = "The balance does not cover the withdrawal.", status = 409)
        const val INSUFFICIENT_BALANCE = "insufficient-balance"
    }
}
```

## Names

- Context: `@BoundedContext(name, description)` on an object of the domain module; names match `[a-z][a-z0-9]*(?:-[a-z0-9]+)*` (each hyphen between two letters or digits; no dot: it separates type names). The compiler fails on a name that breaks it. KSP option `wow.context` names the context when a module has no single `@BoundedContext`.
- Aggregate: `@Name` or the root's simple name in `snake_case`. Types: `<context>.<aggregate>.<Name>`. Subscriptions: `<processor>.<function>`.

## Commands and decisions

- `@AggregateRoot class Root(private val state: State)` (or a root that is its own state). Attributes: `lifecycle` (default all four lifecycle commands, delete, restore and the two transfers; `TransferOwner` left out where the owner is fixed), `published`, `publishState`, `topic`, `revealsDisplay`, `retiredEvents`, `ownership` (`OWNER`, or `TENANT` for one of the tenant's), `idSource` (`ASSIGNED`, or `OWNER`: its id is its owner's), `snapshot`, `stateRevision`, and `accessRevision`.
- Command functions: public or internal, `@OnCommand` or named `onCommand`; a private one annotated `@OnCommand` and a Kotlin `protected` one are compile errors, and a private one only named `onCommand` is ignored. First parameter the body `X` or `Command<X>` (`ref`, `scope`, `headers`, `causation`); then services (factory parameters bound once from beans; `@DependencyName("…")` takes the bean of that name) and `DecideScope`.
- Return the event type, in this order of preference: the event (`Withdrawn`), `E?` when the command may change nothing (null is a no-op), a sealed type of the events, or a list of one event type; reject by throwing (`reject(code, message)`). Return `Decision` only when the type cannot name the events (two kinds without a common sealed type, a domain event and a lifecycle event), with `@OnCommand(produces = [...])` listing them; `produces` is forbidden when the return type names them. A comment on such a function says why it is a `Decision`.
- Never return an interface or abstract class that is not sealed (nor a list of one, nor a sealed type with such a subtype): the compiler refuses it, since the type does not list the events. Make it sealed, return the event classes, or return `Decision` with `produces`.
- The kernel holds each function to the events its return type or `produces` names: another event fails the command, `wow.command.undeclared-event` (500), a bug in the model.
- A function returning `Decision` (or `Any`, a type parameter) without `produces` compiles with a warning: its events are not in the Manifest and the kernel checks none of them. Add `produces`; a function that only rejects or does nothing takes `@Suppress("UnlistedEvents")` instead.
- Creation: `@CreateAggregate` on the command (the aggregate must not exist, else `wow.aggregate.exists`), `@AllowCreate` (either), neither (it must exist, else `wow.aggregate.not-found`).
- `@Unaddressed`: a command whose request may name no aggregate because a `CommandTransformer` of the service finds it (a derived id).
- `@InternalCommand`: a command only the platform sends (the service's sagas, timers and in-process `CommandClient`, other services on the internal port as `wow.callers.<service>.commands` permits), such as a gateway's answer a saga records. The public port serves no route of it (`404`, as an unknown path), and the OpenAPI document and generated TypeScript clients leave it out. Use it rather than an authorization policy alone for a command no client may send; making a public command internal breaks the Manifest's compatibility check.
- **No tenant, owner or version in command bodies**: they come from the caller and `If-Match`. The aggregate's id comes from the route or the saga's ref, unless the body names it:
  - `@AggregateId` (`me.ahoo.wow.api.annotation`) on one `String` property of the command (or of an interface it implements), stored or computed (`val stockId: String get() = "$warehouseId-$sku"`), public or internal, written by Wow's JSON (not `@JsonIgnore`d). A command that may create its aggregate may declare `String?`: null leaves the id to the server.
  - The command's route is then `POST /<ctx>/<agg>/<command>` alone; a saga sends `CommandRequest.of(body)`, and a command of another context goes to its topic keyed by the aggregate. A blank id, or a request naming another aggregate beside the body, is `wow.command.malformed` (400); the same one is accepted.
  - The compiler refuses it on an `@Unaddressed` or mounted command and on an aggregate whose id is its owner's; a `CommandTransformer` taking such a command stops the service at start. Use it instead of a transformer when the id is in the command's own fields; keep `@Unaddressed` and a transformer for an id found elsewhere (a lookup, the caller).
- **A command's shape is a Jakarta constraint on its class**, not a check in decide: `@field:Positive`, `@field:PositiveOrZero`, `@field:NotBlank`, `@field:NotEmpty`, `@field:Valid` for a single nested object, and `List<@Valid OrderItem>` for the elements of a collection, with `-Xemit-jvm-type-annotations` enabled on that Kotlin module (without the flag the annotation is not in the class file and no element is checked; `@field:Valid` on the collection itself is deprecated and logs `HV000271`) (`jakarta.validation:jakarta.validation-api` in the api module, a provider such as `spring-boot-starter-validation` in the service). The gateway checks every command it takes (HTTP, `CommandClient`, sagas, other contexts) and answers `wow.command.invalid` (400) with `violations` (path, the constraint's name in lower kebab case, `not-blank` for `NotBlank`, message). Decide keeps the rules that need the state or the caller.
- **A decide function that blocks its thread** (JDBC, a blocking client) is marked `@Blocking`, so it runs on a virtual thread instead of the shared worker; otherwise make it `suspend` or return a Reactor type (`wow-reactor`). `@Blocking` is a compile error on evolve, `@Upgrade` and `@Access` members, which do no I/O.
- **A decide function that queries** takes the node's read API as a service, `QueryApi` or `NodeQueryApi` (`me.ahoo.wow.api.read`, in `wow-api`); the host gives the model the node's own. Prefer the fact in the command (a `CommandTransformer`, the sending saga): a read reruns on every retry after a version conflict.
  - As the command's caller: `queries.of(scope.command.recordedCaller)` reads within the command's tenant and the caller's acting scope — or the command's scope when no caller is attached (preserving an owner-level caller's owner on `Ownership.TENANT` aggregates and a tenant-level caller's statement on `AggregateIdSource.OWNER` aggregates; an operator id the framework reserves, `service:` or `system:`, is left out, so a timer's, a job's or a service's command reads too). With no owner in that scope, it reads the whole tenant only when the caller reaches the whole tenant or when no caller is attached and a commit derived the command, and only what records no owner otherwise. It has no roles or other claims, so an access policy that compares them grants nothing, and a read authorizer that checks a role refuses the read.
  - For a read no policy should restrict: a `NodeQueryApi` and `trusted()`. **It reads every tenant**: filter by `tenantId(scope.command.ref.tenantId)` yourself in a service of several tenants.
  - A read that fails, one the read side refuses, or one the code gets wrong (a state class no aggregate has) fails the command, `wow.command.failed` (500), not `wow.command.invalid`. In an aggregate spec, pass `memoryQueries { snapshots(...) }` (`wow-test-query`) to the model factory as the `QueryApi`.
- **Decide never mutates state**; the test DSL fails a spec that does. A decide function is deterministic given the command, the state and its services' answers.
- `@AfterCommand(include, exclude)` or `afterCommand`: returns extra events in the same stream; it may reject the command as a command function does (`scope.reject`), and then none of the command's events is written.

## Rejections and error codes

- Reject with `reject(code, message)` (`me.ahoo.wow.api.decide`; it throws a `RejectedException`, which the kernel answers as the rejection), or `Decision.reject(code, message)` from a function returning `Decision`. A domain-originated `require` / `requireNotNull` (exact `IllegalArgumentException`, not a subclass and not from JDK/stdlib/libraries) answers `wow.command.invalid` (400). `check`, `checkNotNull`, `error` (`IllegalStateException`), and any other exception thrown by decide are failures (`wow.command.failed`), answered as 500, the read API's errors included.
- Codes: `@ErrorCode(description, status = 422)` on a `const val String` in an `object` nested in the `@AggregateRoot` class, by local name (`const val EMPTY = "empty"`); the compiler and the kernel name it `<context>.<aggregate>.empty`. A code with a dot is full (`<context>.<code>` for a context-wide one). Never the `wow.` prefix; each code once per module. Peers compare with the api's generated `<Context>Contract.<Aggregate>.Errors.<NAME>`.
- A code is for a rule that needs the state or the caller (not the owner, not found, empty, insufficient); a rule about the command alone is a constraint on its class, with no code.
- Choose the status for the caller: 422 (the default) for a rule the request breaks, 409 for a conflict with the current state. The framework's own codes are in `FrameworkCodes` (`me.ahoo.wow.api.result`); a domain does not reject with them.

## DecideScope

`DecideScope` is the decide function's view of the request: `command`, `now` (epoch ms on the node's clock, normally the commit time of its events — compute a deadline from it, never from the system clock; the test DSL's time drives it; under manual `run-job`/`fire-timer` with `now`, `scope.now` reads the simulated instant while the stream still commits at the node's clock, so put the decision time on the event if state needs it), `ids` (deterministic ids), `reject(code, message, …)`, `putResult`, `reserve(namespace, key[, tenancy])` (`suspend`) and `release(...)` for unique keys, `onAppendFailure` (an act it undoes is keyed with `attemptKey()`, an id no other attempt or retry takes, never with the command's request id, which a Wow call takes by default and repeats in every attempt), `attemptKey()`, `afterAppend`, `schedule(key, rule, command, target)` and `cancelSchedule(key)`.

- **Unique keys** (a user name, an order number): `reserve` in decide; the reservation commits with the events and is given up when they were surely not written. The key is unique among the aggregates of this type: `tenancy` is `TENANT` (the default: within the tenant) or `SYSTEM` (across the type's tenants). Every unique key includes the tenant unless it is meant to be global. An aggregate of another type may hold the same key, so a key that several types share (an e-mail address of users and organizations) becomes an aggregate of its own that holds the key and that the others claim through its commands; its id is unique within its tenant, so for a key shared across tenants also fix that type's tenant (`wow.aggregates.[<context>.<aggregate>].tenant`). Wow stores a digest of a reserved key, never its text; an aggregate id is stored and logged as its text, so hash a personal value before making it an id, and keep it out of that aggregate's events.
- **Scheduled commands**: `schedule` / `cancelSchedule` in decide (`@OnCommand(schedules = [Command::class])` declares them); at least once, never early; a rejection when due is the normal guard.

## State and evolution

- Evolve: on the state, `@OnSourcing` or `onSourcing`, one per produced event, even a no-op; takes `(event)` or `(event, commit: EventStream)`. Mutable in place by default, or returning the state type for an immutable state. No services, no I/O, no clock. Keep each mutable object in one state member and its identifier in any other: snapshots store JSON without object identity.
- Every property initialized: the state is serialized as it is, and its `state.fingerprint` is recorded in the Manifest. Any change to an aggregate's `*State` class that alters `state.fingerprint` — including adding a nullable property with a `null` default — leaves untouched snapshots with the old `schema_fingerprint`, causing the startup and hourly snapshot-shape check to report `Wow-Freshness: behind` until every older-shape snapshot is rewritten; when `state.fingerprint` moves at an unchanged `stateRevision` and no field-level notice already names a revision, `checkWowManifest` and `updateWowManifestBaseline` warn of this and name the next `stateRevision` without refusing the baseline update. Raise `@AggregateRoot(stateRevision)` (one bump per release is enough when batching several PRs; refresh the Manifest baseline via `updateWowManifestBaseline`) whenever existing snapshots should be rebuilt upfront to restore `Wow-Freshness: current` (always required for renamed fields, types narrowed from `null`, or new non-null/computed fields that queries filter on).
  - **Elasticsearch trap:** Under `ddl: auto`, adding a state field triggers a mapping update and a background rewrite, which only re-indexes existing `_source` page by page against the new field mapping — it does **not** replay events and does **not** update `schema_fingerprint`. Even after that rewrite finishes cleanly, untouched snapshots keep the old `schema_fingerprint` and snapshot queries stay `Wow-Freshness: behind` until every older-shape snapshot is rewritten (raising `stateRevision` rebuilds them upfront and re-checks immediately once the rebuild settles).
- Owner and space: the caller's scope places a new aggregate; the lifecycle commands move it (`TransferOwner`, `TransferSpace`). They are the two built-in **access attributes** every aggregate has; by default (no access policy) a caller reads and changes the aggregates of its own owner and space, and the kernel answers a command outside them `404 wow.aggregate.not-found` (`403 wow.aggregate.forbidden` for a creating one).
- Further access attributes: `@Access` (`me.ahoo.wow.api.annotation`) on a member of the state, a fact that decides who may read and change the aggregate (a department, the users it is shared with, the application it was saved in):
  - a property, stored or computed, or a function without parameters, inherited ones included, neither private nor an extension; a pure, cheap function of the state, derived on every commit: no I/O, no clock, no random number, not `suspend`, not `@Blocking`;
  - its value a `String`, `Int`, `Long`, `Boolean` or enum (published as Jackson's name), nullable for none, or a value class wrapping one; or a `List`, `Set` or `Collection` of them, nothing nullable, for several values. No decimals, maps, arrays or nested collections;
  - its name `@Access("name")` or the member's: lower camel case, at most 40 characters, unique in the aggregate ignoring case, never `owner` or `space`;
  - the compiler writes each into the Manifest's `access` section and generates `<State>Access` beside the state, a typed reference to each in upper snake case (`ViewStateAccess.APP_ID` for `appId`) and to `OWNER` and `SPACE`. Removing, renaming or retyping one, or changing whether it holds several values, breaks the contract; adding one does not;
  - it changes only as the state does: a grant is a domain command and event of the aggregate's own (`ShareDocument` → `DocumentShared`); no lifecycle command sets one;
  - a state that declares any needs the service's access policy, or the node does not start: nothing is granted by omission (`reads.md`, "Who reads and changes which aggregates"). Under a policy the kernel evaluates its `write` before deciding (404 when its `read` hides the aggregate too, 403 when the caller may read it, 403 for a creating command) and again after a creation or a change of the declared attributes, refusing (403, nothing appended) a result the caller could not change; a transfer is checked before deciding only.

## Changing events after release

Events are permanent. Change one only so that every stored version still reads:

- `@Revision(n)` on the event class, and `@Upgrade(event = X::class, from = n)` on a top-level or `object` function taking and returning `JsonNode`/`ObjectNode`, a complete chain 1..n-1. A stored event is read at its revision and upgraded on load. For a published event, write the upgrades in the event class's companion object (public, in the api module): they travel with the class, and a consumer's typed handler reads earlier revisions of the stream through them. Such an upgrade reads no `@Sensitive` or write-only value (the published record has them masked or left out); check it with `expectUpgradesReadPublishedRecords(record)` in the aggregate's spec. For an aggregate that publishes a stream and an event whose class is in its api module, `checkWowManifest` refuses within the line a revision raised with its upgrade not on the class, or an upgrade taken off it (the baseline's `eventUpgrades`).
- What an event reads is fixed at its revision: every other change to it fails `checkWowManifest` on every version, and no flag records it. At one revision a stored field stops being read in two ways only: the class gives it up by name (`@JsonIgnoreProperties("note")`, with `allowGetters = true` when it is computed now; `ignoreUnknown = true` names nothing), or one new property of the same type takes it over (`@JsonAlias("note")`). A name given up is not used again, and an alias is neither dropped nor moved. An optional field is added only to a class Jackson reads plainly: not one with a `@JsonUnwrapped` member, `@JsonIncludeProperties`, `@JsonAppend`, an any-setter, or a reader or converter of its own, nor one held by a property that names fields in `@JsonIgnoreProperties`. For anything else raise the revision, if need be with an upgrade that returns the record unchanged.
- What a command that is or was scheduled reads is fixed the same way, for good, since timers store its body and it has no revision: give a dropped field up by name or rename it whole, as above; for anything else add a new command for the new shape. A field added to a command currently scheduled by this service's Manifest is not refused; the build prints a rollout notice in its report and on the console (finish the rollout before anything schedules it with the new value).
- A state, an event or a command holds no flattened member (`@JsonUnwrapped`: nest it, or write its fields out), no open object (`@JsonAnyGetter`, `@JsonAnySetter`, `@JsonAppend`: a `Map` property) and no reference wrapper (`Optional` and its number forms, `AtomicReference`: `T?`), at any depth; the build refuses them, and only a service route's payload may hold them. A schema declared of the class that holds one (`schemaOverrides`) excuses it. Taking one out of a stored event needs a new `@Revision` with an `@Upgrade`, out of a state a raised `stateRevision`.
- A `null` inside a nested container of a constructor parameter (`List<List<String?>>`, `Map<String, List<Int?>>`) or of a generic one (`Page<String?>`) is written and never read back, so the build refuses the type: make the nested type non-null, or hold the inner container in a class of its own.
- `@JsonInclude(CUSTOM)` filters and single-pass/non-collection iterable or stream types (raw `Iterable`, `Sequence`, `Iterator`, `Stream`) are refused at build time on states, events, and commands (use a standard `@JsonInclude` mode and `Collection`/`List`/`Set`; `schemaOverrides` excuses declared single-pass overrides with custom codecs, not `@JsonInclude(CUSTOM)`, and service routes remain exempt). `StateJson`, `CommandBodyJson`, and `EventCodec` also fail fast on `@JsonInclude(CUSTOM)` and single-pass iterables at serialization time.
- Under a declared schema, an event's or decided command's `@JsonAnySetter` accepts only `String`/`Any?` keys and `JsonNode`/`TreeNode` (or nullable `Any?` when values are already plain JSON primitives/lists/maps, never domain objects) with no custom deserializer, type id, or key filter: because the Manifest writes `additionalProperties: true`, any typed entry (`Pack`, `String`, `Int`, `List`, `Map`, value class, etc.) is refused at build so no dropped field or narrowing can go unseen. Read entries as `JsonNode` (same JSON, no new revision) or use an ordinary `Map<String, V>` property whose value schema `checkWowManifest` compares.
- `@Alias` for a renamed event or command: it keeps the service's own log readable. A renamed command keeps its senders, though its routes follow the new name; sagas and service-route retries derive request ids from a command's **first** `@Alias` (or its current name when it has none), so across chained renames always append newer former names at the end — never reorder, prepend, or remove the first alias (`checkWowManifest` fails if it changes). A renamed event still breaks its readers (the published stream's subscribers, the events query's clients), so `checkWowManifest` fails it within the line. To rename an event's class alone, keep its name with `@Name("OldName")`.
- `@AggregateRoot(retiredEvents = [...])` for an event no longer produced: stored ones are skipped on load, their streams still a version.
- The service module's `check` (`checkWowManifest`) compares the Manifest with its baseline and fails a break, and any change the baseline does not record yet (an event's schema changed without a revision, a removed event without retiring it). Update the baseline only for an intended, reviewed change.

## Language

Write the domain, its tests and the code that calls it in Kotlin; a domain written in Java is not supported. A command, an event or a state may hold a library's Java type, which needs public getters or record components for Wow's JSON to write it.
