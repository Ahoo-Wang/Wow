---
title: Upgrade a Deployment
description: Upgrade a service with a rolling update, what may run side by side, how formats, state revisions, events and the Manifest keep an upgrade safe, and what a major version changes.
outline: deep
---

# Upgrade a Deployment

A service is upgraded by a rolling update: new nodes start beside the old ones, the partitions move to them, and the old ones stop. For a while, two versions run at once, against the same database and the same topics. This page explains what makes that safe, for an upgrade of Wow and for an upgrade of your own code. A move from a 10.0.0 pre-release is no rolling update: its nodes stop, and this version's start on empty stores ([From a 10.0.0 pre-release](#from-a-10-0-0-pre-release)).

## Two versions side by side

Within one major version, nodes of adjacent minor versions (`10.N` and `10.N+1`) of one service run side by side during a rolling update, and services of adjacent minors call each other; patch versions of one minor interoperate. The node-to-node wire stays internal (`@InternalWowApi`, not a public API) and evolves additively, alongside the stored formats:

- **Stored formats** are versioned per structure, not per row: each log, snapshot and timer table records its format in `wow_format` (and each Elasticsearch index in `_meta.wow_index` / `_meta.wow_format`). Even under `ddl: none`, every store still checks `wow_format` on existing structures and refuses any format version it cannot read. Within a format, readers ignore unknown fields, new columns or fields are nullable or defaulted (never writing `null` to a non-null primitive, and keeping `access` attributes to `String`, `Long`, `Boolean` and arrays of them), and any field added to a sub-document that older nodes rewrite (`holds`, `retry_spec`, timers, snapshots) tolerates being overwritten until the rollout finishes. A column or a field added within a format is added in place where a store does that today: PostgreSQL additive columns (`ADD COLUMN IF NOT EXISTS`), ClickHouse's `_state` ([When the state schema changes](./clickhouse#when-the-state-schema-changes)) and the Elasticsearch mappings ([A field mapped later](./elasticsearch#field-mapped-later)). Any breaking layout change (dropping, renaming or narrowing a column, tightening constraints, or changing stored semantics) increments `wow_format` and rolls out in two minors: first a minor that reads both formats while still writing the old one, and only after every node runs it a minor that writes the new format.
- **Wire forms** (the internal port's forward, signals, members and standby routes, the Kafka envelope, commands, receipts, wait signals and `Wow-Call`) carry their format too and evolve additively: a new member is optional (older readers ignore it, newer readers define its behaviour when absent), a defaulted member is never written as `null`, a removal or a change of meaning takes two minors (readers first, writers in the next), a forward refusal always means "not run", and internal routes and `Wow-` header names are only added within 10.x (the internal port and call routes ignore unknown `Wow-` headers).
- **A new value of an enumeration**, such as a result's status, a hop's stage or a Manifest's `creation`, follows the same order: readers first, then writers. Closed stored enumerations (`Recoverable`, `SnapshotFill`) never gain values within 10.x. A reader older than its writer reads an open enumeration leniently: Wow's clients and nodes read an unknown status, stage or function kind as `UNKNOWN` (on a node, an unknown result status is never treated as success or a terminal rejection: each runtime source retries it as `wow.command.unknown` under the same request id, and HTTP/in-process answers report a non-retryable 502; an unknown wait hop stage is dropped so a wait on a new stage times out until every node knows it, never giving a wrong answer), an older node keeps an unrecognized `LedgerRequest` untouched and skips automatic scheduling or retries until an upgraded owner handles it, and a Manifest reader leaves out what an unknown value belongs to (a command of an unknown `creation`, an aggregate of an unknown `ownership`, a subscription of an unknown kind or start, an error entry of an unknown `retry`) and logs it. The TypeScript generator leaves such an error code out too: it has no constant until the client is generated again with a newer `@ahoo-wang/wow-generator`. A server still refuses an unknown value in a request.
- **Peer reads fail closed.** A peer read carrying a query member, query parameter or `Wow-Reveal` value the target node does not know is refused with 400, never answered with the member ignored; a new query feature needs both sides upgraded.
- **A schedule's rule and a timer's status are not read leniently.** A schedule rule's kind, a cron rule's `misfire` and a timer's status are read before they are written: older nodes isolate and skip unrecognized schedule rules (falling back to log replay on snapshots and deferring timers) rather than failing the whole batch or partition, so writing a new rule or status before every node is upgraded would leave affected schedules inactive while older nodes own their partitions. So a new one comes in two minors, the first letting every node read it and the next letting an application write it. Adjacent minors side by side, and a rollback one minor down, read what either writes ([Protocols](../reference/protocols#format-versions)).
- **A cron rule only the newer nodes read** (cron syntax a minor adds, or time-zone data a newer JDK carries) fails its timer's attempt on an older node that owns the partition, before the slot is sent, and the timer is retried after its backoff: a newer node that owns the partition before the attempts are spent (`wow.timers.max-attempts`, about eight and a half minutes of backoff with the defaults: more when the ledger write at the park fails or a busy target is tried again, less when the timer has already failed sends, which count toward the same attempts) fires it on its own. A timer whose attempts run out first is parked under `wow.timers.sends`, and nothing retries it automatically: once the rollout has finished, retry the entry. Whether the timer is fired within its attempts or retried from the entry, its slot is sent, or coalesced into a later slot as its `misfire` says, even when the slot is older than `wow.timers.expires-after`: expiry is judged from when the retry was due, not from the slot's own time. A later slot it is coalesced into is judged from its own time, and expires when that time is older than `wow.timers.expires-after`.
- **A Manifest that changes what a part of it means** lists a marker in `requires`. A reader that does not understand one refuses the Manifest instead of misreading it.
- **An incompatible change** waits for the next major version, whose migration handles it.

### Shared stores during a rolling update {#shared-stores-during-a-rolling-update}

When nodes of `10.N` and `10.N+1` share a backend during a rolling update, each store follows these rules:

- **PostgreSQL**: additive columns within the same format are nullable or defaulted (`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`); existing column types, collations, `NOT NULL`/`CHECK` constraints and `PRIMARY KEY`/`UNIQUE` keys never change within a format. New non-unique indexes use fresh names (created `CONCURRENTLY` on live tables) without renaming, altering or dropping indexes older nodes validate at startup.
- **MongoDB**: new indexes use fresh names without changing the keys, options or partial filter of any existing named index, and the log's partition-counter block protocol (`counters.blocks`) and unique-key layout stay fixed within a format. **Never run `POST /wow/ops/query-indexes/drop-unplanned` on an older-minor node while newer-minor nodes are running**: wait until every node runs the new version so an older node does not drop indexes planned by the newer minor.
- **Kafka**: every Wow record carries the `wow-format` and `wow-kind` headers and a valid `AggregateRef` key so older nodes park undecodable or newer-format records per aggregate instead of stalling a partition. Adding a property to an existing command requires upgrading receiving nodes before senders write it ([The order of a rollout that adds a property to a command](#your-code-the-contract)), and new command or receipt metadata must tolerate omission by older relays. State-topic partition counts stay a power of two dividing `4096` (at least the log's partition count); command-topic partition counts match the log's and never change over the cluster's lifetime.
- **Elasticsearch**: mappings evolve only by appending top-level properties and `dynamic_templates` entries (keeping existing templates in order); existing field types, analyzers, `ignore_above`, `_meta.wow_index` and alias write-index semantics stay unchanged within a format. Older nodes' document replacements or access-stamping scripts do not preserve unrecognized top-level fields.
- **CoCache (shared state views)**: `wow.<context>.<aggregate>` caches store raw masked state JSON and project locally on each reader, so additive optional state fields are preserved across mixed minors without truncation. Domain enumerations that may gain constants in a later minor need `@JsonEnumDefaultValue` (or a nullable fallback); otherwise—and when adding a `@JsonSubTypes` subtype—upgrade readers before the owner writes the new value. Adding `@Sensitive` masking to an existing field changes the state's `schemaFingerprint` (older sinks evict rather than write unmasked values); clear stale pre-upgrade cache entries after rolling out the new mask.

So upgrade one minor version at a time, and let each rollout finish before the next. The rule holds from 10.0.0 on: a pre-release does not run beside this version ([From a 10.0.0 pre-release](#from-a-10-0-0-pre-release)).

## Your code: events

An event's class may change between two versions of your service, and both versions read the log during the rollout:

- A new optional field with a default needs nothing. Until the rollout finishes, an older node computes states without it, and a newer node does not go on from the snapshots it writes ([What an older node does with a new field](../guide/event-evolution#what-an-older-node-does-with-a-new-field)).
- Any other change raises the event's revision, with an upgrade function from the old one ([Evolve Events](../guide/event-evolution)). Deploy the reading side first: once every node can read revision `n + 1`, deploy the code that writes it. Otherwise an old node may read a record it has no upgrade for.
- A new event type is deployed the same way, the reading side first. A node that has to read an event it does not know fails: the commands on that aggregate fail there, and its subscriptions park the aggregate. So first deploy a release whose aggregate has the event's class and sourcing function, then the one that commits it.
- Retiring an event takes two releases: first deploy a release that stops producing the event (keeping its class and sourcing function), then list it in `@AggregateRoot(retiredEvents = [...])` in a later release once the rollout has finished ([Retire an event](../guide/event-evolution#retire-an-event)). If a release retires an event the earlier release still produces, a new node leaves any event committed by an earlier node during the rollout out of the published stream and skips it when loading the aggregate's state, with no failure or log.
- Until its api is upgraded, a consumer in another service reads the new revision as a `PublishedEvent` in a handler of the whole stream, while a handler of the event's class fails on it and parks the aggregate ([Publish and Consume Streams](../guide/published-streams#events-the-subscriber-has-no-class-for)). So upgrade the consumers first: a typed handler on the new api reads the earlier revision too, through the upgrade written on the event's class, and nothing parks while your nodes roll out. Write the upgrade there, in the event's companion object, for it to reach them ([An upgrade that travels](../guide/event-evolution#an-upgrade-that-travels)).

### Move an upgrade to the event's class {#move-an-upgrade-to-the-event-s-class}

An upgrade written in the domain module upgrades the service's own log alone; its consumers park at the records of the earlier revision, unless they were deployed after the service. To let them read those records, move each upgrade of a published event into the event's companion object, in the api module, as one cut and paste: the function's code does not change, and leaving it in both places fails the build. A chain may move in part: the consumers then read from the earliest revision after which every upgrade is on the class. Check each moved upgrade against the published records with `expectUpgradesReadPublishedRecords`, release the api, and have the consumers take it before the next revision is raised. For an event whose class is in the api module, `checkWowManifest` keeps the earliest revision the consumers read from rising, whether or not its upgrades were moved: a revision whose upgrade is not on the class, or an upgrade moved back, fails within the line ([The compatibility check](../guide/manifest#the-compatibility-check)).

## Your code: state

A change of the state's structure raises `@AggregateRoot(stateRevision = n)`. During the rollout, the new nodes claim the snapshot table at the new revision and rebuild it in place, while the old nodes keep writing at the old one; the store keeps an old node from overwriting a rebuilt snapshot and marks that snapshot stale. Before advancing its snapshot subscription checkpoint after such a refusal, the old node marks the table rebuilding at the claimed revision, so even if the old node crashes right after the refusal, either the rebuild mark is already durable or the next owner replays the uncheckpointed entry. A rollback lowers the claim again only once no node of the higher revision is left ([Rebuild and Replay](./replay#snapshots-raise-the-state-revision)).

The warehouse's flat view follows the same rule: a writer replaces it only with a newer definition, so an old node that restarts does not undo a new one's view ([ClickHouse](./clickhouse#schema-management)).

## Your code: access attributes

For the stores, adding or removing an access attribute needs no manual migration: the nodes walk the history once the last node of the version before has stopped. For the service contract, adding an attribute is additive, while removing, renaming or retyping one is reported as breaking by the Manifest compatibility gate (since policies or callers naming it break), so a removal waits for the next compatibility line or an explicit breaking baseline update ([The Manifest and Compatibility](../guide/manifest#the-compatibility-check)). On Elasticsearch under `ddl: validate`, map a new attribute on each snapshot index first: a node refuses to start while one lacks it. Under `auto` too, a retyped attribute that a snapshot index maps with its earlier kind refuses the start until the index is recreated ([Elasticsearch](./elasticsearch#field-mapped-later)). An attribute derived another way, its name, type and multiplicity unchanged, raises `@AggregateRoot(accessRevision = n)`, which walks the history the same way; a rollback walks it again ([Rebuild and Replay](./replay#access-attributes)). Wow cannot see a changed derivation: without a new revision the history keeps the earlier values until each aggregate commits again.

## Your code: the contract

The commands, events, state and errors a service exposes are its contract with its clients and peers. The Gradle plugin compares each build's Manifest with the committed baseline and fails a change that breaks a client: a removed command or event, a new required field, a field removed or retyped. Record an intended change with `updateWowManifestBaseline` and review it with the code ([Test a Service](../guide/testing-services#check-the-contract)). Within the baseline's compatibility line, the service's major version, the update refuses a breaking change: it needs the service's next major version, which records the break and the new line, or a new command beside the old one.

**A Java record command's aggregate id.** When `@JsonProperty` or `@JsonNaming` renames a record's `@AggregateId` component, the Manifest's `idProperty` is now that name, the field Jackson reads, where it was the component's name. A client generated from the Manifest names the id by `idProperty`: generate it again. A baseline recorded before names the component, so the check that compares `idProperty` reads the id as moved to another field, which is breaking.

**What the check reads differently from this version.** A command whose aggregate id moves to another field of its body, or leaves it (`idProperty`), fails the check, as a removed field does: a client names the aggregate by that field. Like any break, it needs the service's next major version or a new command beside the old one. The check no longer reports as breaking a command or event renamed with its old name kept as an alias, simple or full (additive), an alias rewritten between its simple and its full name (no change), or a polymorphic field made optional (additive). An `anyOf` or `oneOf` whose alternatives overlap, left as it was, is no change, where one of its alternatives was reported added or breaking. A baseline that a Wow pre-release recorded, a Java record command's id under its component's name among the rest (the paragraph above: this version names it as Jackson writes it), is recorded anew ([The Manifest and the build](#the-manifest-and-the-build)), and its diff shows the new `idProperty`.

**An aggregate named as a member of its contract.** An aggregate whose name, in Pascal case, is `NAME`, `Errors` or `Wait` is `<Name>Aggregate` in its context's generated contract, in Kotlin and in TypeScript alike: an aggregate `errors` is `ErrorsAggregate`, and `wait` is `WaitAggregate`. A TypeScript client of an aggregate `wait` reads `<Context>Contract.WaitAggregate` where it read `<Context>Contract.Wait`, and a Kotlin peer of an aggregate `errors` in a context with no shared error codes reads `<Context>Contract.ErrorsAggregate` where it read `<Context>Contract.Errors`: generate the client again, or rebuild the api module, and rename what the compiler reports.

**The order of a rollout that adds a property to a command.** A service refuses a body that gives a property its command does not have (`unknown-property`) wherever the command arrives from outside it: its ports, a peer's call, its command topic and a forward between its own nodes alike. So its nodes are upgraded before anything sends the new property, and a service that calls another, or writes to its command topic, is upgraded after the one it calls. Within one service too, a node of the version before refuses a newer node's forward, or a command from the topic, that gives the property: `wow.command.malformed` with the `unknown-property` violation, answered to the command's wait and to its saga's `@OnRejected` handler, and never committed without the property. A release that adds a property and sends it from the same service, a saga deriving the command, therefore sends it only from the release after, once every node reads it. A schedule is the scheduling context's stored data: one for the context's own command runs without a property a later release removed from it, as its stored events read; one for another context's command is sent there when it falls due and is refused by that context's intake, as `wow.command.malformed`, if the context no longer declares one of its properties.

**A schedule a newer node set, fired by an earlier one.** A schedule's command for its own context is read back leniently, as its stored events are, and a stored command carries no revision: the node that fires it cannot tell a property a later release added from one its own class dropped since the schedule was set. So during a rollout a node of the earlier release that fires a schedule a newer node stored decides the command without the value the newer class added, and the command commits. This is the one path on which a property a node does not know is not refused: the same command forwarded, read from the command topic or relayed by a peer is refused (`unknown-property`, above). Nothing parks and nothing is logged, so finish the rollout before anything schedules a command with a new property, or add the property in one release and schedule with it from the next. The other way round, a newer node that fires a schedule an earlier node stored reads the command without the property: a nullable one, or one with a default, takes its default, and a required one, or a primitive a Java creator takes, fails the read, so the timer is retried, then parked ([A primitive a Java creator takes](#a-primitive-a-java-creator-takes)).

## Subscriptions during a rollout

A partition moves to a new node with its checkpoints, and the new node's subscriptions go on from there. A handler added in the new version starts by its kind ([Subscriptions](../concepts/subscriptions#replay-and-backfill)): a projection at the beginning; a reactor or a saga of its own context's log at the end; a reactor's or a saga's handler of another context's stream where its service joins it, at the beginning when no other subscription of the service has read it, else at the end. `@OnEvent(start = ...)` or `wow.subscriptions.[<context>.<processor.function>].start` overrides it.

A subscription's name is its identity, so check the renames before the rollout:

- **A renamed processor or handler is a new subscription.** It starts by the same rule, as if new: a saga or a reactor at the end, skipping whatever its old name had not handled yet, a projection at the beginning, which rebuilds its read model. Its old name's checkpoint and parked entries stay behind, unread.
- **To keep its position, pin the old name** with `@Name` on the renamed class or function.
- **The new nodes warn** at their first start of the checkpoints under names no subscription has any more; `GET /wow/ops/subscriptions` lists them ([The Ops Service and Console](./ops-console#rename-and-rewind)).
- **A new name is the only rewind**: no checkpoint is ever set back. Deploying a handler under a new name with an earlier `start` is how a stream is read again.

## Calls while a node goes

A node that a rollout stops goes with notice. It hands its partitions off and drains while its internal port still answers, then closes its connections. A saga's call that reaches it meanwhile is answered, and one that comes after fails to connect and goes to the service's next node within the same attempt, at a cost of at most the connect timeout (`wow.peer.connect-timeout`, 2 seconds).

A node lost without notice, such as a pod deleted by force or a machine gone, costs more. A call sent on a connection to it gets no answer and ends at its wait and a grace after it, 12 seconds by default, then its subscription retries it. The node's address stays among the service's nodes until their list is read again, at most 30 seconds later, so a call that lands on another connection to it pays the same.

## A fixed tenant across services

A type's fixed tenant (`wow.aggregates.[<context>.<aggregate>].tenant`) is its own service's configuration. A command that goes to another service, a saga's, a timer's or a caller's relayed through the command topic, says the tenant its sender acted for (`actingTenant`, [Commands on a topic](../reference/protocols#commands-on-a-topic)), and the target's service decides its own type's tenant from it ([A fixed tenant](../guide/ownership#a-fixed-tenant)). 10.0.0-beta.12 and earlier sent none, and their intakes applied no fixed tenant.

**The ref of ACCEPTED and of COMMITTED.** A command relayed through the command topic is answered `ACCEPTED` by the node that sent it, with the ref its sender gave, in the sender's tenant. Its `COMMITTED`, which the target's intake signals, names the tenant the target decided. A client that waits only for `ACCEPTED` of a command to another service's fixed type reads the sender's tenant in it; wait for `COMMITTED` to read where the command landed.

## Sensitive values on a published stream {#sensitive-values-on-a-published-stream}

10.0.0-beta.14 and earlier publish every value as committed, `@Sensitive` ones included. A later release masks them as it writes, every `DISPLAY` value too unless the owner declares the stream revealing ([Sensitive values](../guide/published-streams#sensitive-values)).

- **Records published before** keep every value as it was written. They are on the pre-release's topics, which this version does not keep ([From a 10.0.0 pre-release](#from-a-10-0-0-pre-release)): they go when those topics are deleted, or when their retention removes them.
- **A consumer that needs `DISPLAY` values raw** receives them masked once the owner upgrades, unless the owner declares the stream revealing. Declare it in the owner's release that masks them, so its consumers never see the masks.

## Longer aggregate ids {#longer-aggregate-ids}

10.0.0-beta.16 and earlier refuse an aggregate id longer than 256 characters percent-encoded, which is 28 characters of Chinese, Japanese or Korean. A later release takes up to 512 bytes in UTF-8, which is 170 of them ([Aggregate ids](../reference/http#aggregate-ids)). Three things go with it:

- **The gateway first.** CoSec 8.0.0-beta.5 and earlier refuse a path segment longer than 256 characters as received, encoded, with 400 before the service sees the request. Upgrade the gateway to CoSec 8.0.0-beta.6 or later, which counts a segment decoded, before the services.
- **Routes.** The build refuses a Manifest whose route by id takes more than 512 characters besides the id, or has a segment of more than 256 characters, naming the route and the name to shorten.
- **Elasticsearch.** A document's id is the tenant and the aggregate id while it is at most 512 bytes in UTF-8; a longer one, a long id behind a long tenant, is its prefix and the SHA-256 of the whole.

## Cross-context saga rejections {#cross-context-saga-rejections}

A rejection receipt from another context that no `@OnRejected` handler takes, or whose code the handler does not accept (`rejected.accept(...)`), now parks the source aggregate under the deriving handler's subscription at that execution's version rather than under `wow.receipts.<context>`. Its automatic retry runs the deriving handler again (and any later commits of that aggregate, with the same ids), matching rejections within the saga's own context ([Order between handlers](../guide/sagas#order-between-handlers)). The rejections that still park under `wow.receipts.<context>` — a compensation's, and one whose deriving handler is gone, no longer takes the source aggregate or reads a source that cannot be re-read by version — are now marked `UNRECOVERABLE`, so no automatic retries run on them: an operator's skip or a release ends them. Alerts, dashboards or runbooks watching `wow.receipts.<context>` for unhandled cross-context rejections should watch the deriving saga subscriptions instead.

## Settings that must not change

`wow.log.partitions` is fixed once the log is created, and the nodes of one service share their store layout ([Configure a Service](./configuration#what-must-match-across-nodes)).

## Jackson {#jackson}

Wow's JSON runs on Jackson 3.1 and 3.2, the two minors its tests run on. 3.1 is the one Spring Boot 4.2 manages, which a Maven build under Boot's parent and a Gradle build with Spring's dependency-management plugin resolve. 3.2 is the one a Gradle build that imports Boot's BOM with `platform(...)` would otherwise resolve where springdoc is on the class path, since swagger-core 3 asks for it.

In a Gradle build that applies `me.ahoo.wow` or `me.ahoo.wow.service`, the plugin keeps Jackson 3 aligned to the version managed by the module's Spring Boot BOM automatically, in a non-published dependency scope (`wowJacksonPlatform`), across every JVM compile and runtime class path (`wow { alignJackson = true }`, the default). Published POMs and Gradle Module Metadata carry no enforced platform, and upgrading Spring Boot moves Jackson with it. The plugin steps aside when `io.spring.dependency-management` is applied, when the module declares `tools.jackson:jackson-bom` or a versioned `tools.jackson.core:jackson-databind` directly, or when `wow { alignJackson = false }` is set (for example, to let springdoc lift the module to Jackson 3.2).

On another Jackson, Wow says what to change before the first read:

- **At build time.** `checkWowJackson`, part of `check`, fails when `jackson-core`, `jackson-databind` or `jackson-module-kotlin` resolve at a minor Wow's JSON was not verified on, or at two minors, naming the versions, what asked for them and the change to make. It checks a domain module's test class path (`me.ahoo.wow`) and a service's runtime and test class paths (`me.ahoo.wow.service`).
- **At start.** The Spring Boot host does not start on such a Jackson, and names the versions it found and the change to make. This covers a Maven build and a build without Wow's Gradle plugin. The host reads each module's version from the Maven metadata its jar carries (`META-INF/maven/.../pom.properties`), so a jar repackaged without it, a shaded or stripped jar, is not seen: such a build relies on the build-time check, or on its own.

A Jackson module only the application uses, a data format or a datatype, is the application's to keep in line: Wow checks the modules its own JSON runs on.

In a Gradle 9 build that does not apply Wow's Gradle plugin, keep one Jackson — Spring Boot's — on every class path by putting Jackson's BOM in a dependency scope that every resolvable configuration extends, at the version Boot's BOM gives, read from it rather than copied:

```kotlin
// One Jackson, Spring Boot's, on every class path this build resolves. A dependency scope: nothing is published.
val bootBom = "org.springframework.boot:spring-boot-dependencies:4.2.1"
val jacksonPlatform = configurations.dependencyScope("jacksonPlatform") {
    withDependencies {
        val databind = "tools.jackson.core:jackson-databind"
        val bootJackson = project.configurations
            .detachedConfiguration(project.dependencies.platform(bootBom), project.dependencies.create(databind))
            .incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
            .single { "${it.group}:${it.name}" == databind }.version
        add(project.dependencies.enforcedPlatform("tools.jackson:jackson-bom:$bootJackson"))
    }
}
configurations.matching { it.isCanBeResolved && !it.isCanBeConsumed && it.name != jacksonPlatform.name }
    .configureEach { extendsFrom(jacksonPlatform.get()) }
```

A dependency scope is never published, so the module's POM and Gradle metadata name no enforced platform. The version moves with `bootBom`, so the update that moves Spring Boot moves Jackson with it. Declared on `implementation` instead, the enforced platform would be published, and Gradle refuses to write a publication's metadata that holds one; declared on `testRuntimeClasspath`, it is refused at once, since no dependency is declared on a resolvable configuration.

### A primitive a Java creator takes {#a-primitive-a-java-creator-takes}

Wow's JSON refuses a body that leaves out a primitive (`int`, `long`, `boolean`, …) that a Java record's component or a `@JsonCreator` parameter takes, as it refuses one that gives it `null`, on Jackson 3.1 and 3.2 alike, at any depth: in a nested value, in a list's element. The schema has always said such a primitive is required, and 3.1 always refused it; 3.2 read it as `0` or `false` until this version. An application whose build resolves 3.2 (a Gradle build with springdoc on the class path) now sees what one on 3.1 sees:

- **A request's body** that leaves it out is answered 400 `wow.command.malformed`, its violation naming the property (`wrong-kind`, "A value is required, given none."), where the command was decided with `0`. So is a command forwarded from another node or read from the command topic. On 3.1 a caller gets the same problem as before. Jackson's exception there is now `InvalidNullException`, a `MismatchedInputException`, so the one thing that changes is the exception a parked entry's reason names for a stored record that lacks the value.
- **An event stored before its record took the primitive**, at the same revision, stops its aggregate loading (`UnreadableEventException`), as on 3.1.
- **A timer's command stored before its class took the primitive** fails as it fires: the timer is retried `wow.timers.max-attempts` times, then parked under `wow.timers.sends`, its outcome naming the exception and the property (`tools.jackson.databind.exc.InvalidNullException: cannot read 'quantity' as int`), as on 3.1.
- **A snapshot of a state** that took a primitive since it was written is not used; the log is replayed, as before, on either.

To tell before upgrading, run `checkWowManifest`: it reports a primitive added to a Java creator as a required field added, which breaks an event's or the state's schema, records the service reads back, and a command's, whose earlier callers and stored schedules leave it out. To keep reading what was stored, give the event a new revision with an upgrade that writes the value ([Evolve Events](../guide/event-evolution#raise-the-revision)), or declare the property boxed (`Integer`) or nullable, in an event or a command. A timer parked meanwhile waits for an operator: skip it, or deploy the class that reads its stored command and retry it ([Parked aggregates](../guide/failures#parked-aggregates)).

## A major version

A new major version may change formats and protocols. Its nodes do not run beside the previous major's: it comes with a migration, run before or during a cut-over, as V10 does from 9.x ([Migrating from 9.x](../migrate/)).

## From a 10.0.0 pre-release

A 10.0.0 pre-release (`alpha`, `beta`, `rc`) makes no compatibility promise for what it stores, what it sends or its API. Two rules apply to any deployment moving from a 10.0.0 pre-release to 10.0.0 GA:

- **Nothing a pre-release stored is kept, on any backend, and none of its topics.** Pre-releases recorded stores at format 1 as GA does, so the format check does not refuse them, while partition hashing, index and constraint names, and stored document layouts changed during pre-release development. Start every service (including the ops service and the analytics catalog) on empty stores across PostgreSQL, MongoDB, Elasticsearch and ClickHouse, empty any custom projection read models filled by the pre-release, and recreate every Kafka topic ([Topics](./kafka#topics)). Nothing converts pre-release data; a service whose history came from 9.x imports it again from its 9.x stores into empty GA stores ([Migrate the Data](../migrate/data)).
- **Pre-release nodes and 10.0.0 nodes do not run side by side**, within one service or across services that call each other. Stop every pre-release node before starting 10.0.0 nodes (do not use a rolling update from a pre-release; with the `wow-service` Helm chart, stop the pre-release pods before starting GA pods). From 10.0.0 on, nodes of adjacent minors run side by side and upgrade one minor at a time ([Two versions side by side](#two-versions-side-by-side)).

For per-pre-release API, wire and configuration changelogs across `alpha`, `beta` and `rc` builds, see the GitHub release notes for each tag. A service coming from 9.x follows [Migrating from 9.x](../migrate/).

### Stores and formats {#stores-and-formats}

Start every backend empty and let 10.0.0 create or validate its schemas cleanly:

- **Schema validation is strict.** Under `ddl: auto` and `validate`, PostgreSQL, MongoDB, Elasticsearch and ClickHouse verify table keys, column definitions, index definitions and mappings against the 10.0.0 schema and refuse mismatches at startup. On Elasticsearch, delete pre-release indices before starting so alias names do not collide ([PostgreSQL](./postgresql#manage-the-schema), [MongoDB](./mongodb#the-collections), [Elasticsearch](./elasticsearch#indices-and-aliases), [ClickHouse](./clickhouse#schema-management)).
- **Reserved keys are stored as digests.** Reservations in which a pre-release stored a [reserved key](../guide/unique-keys#what-is-stored-of-a-key) as text are refused: PostgreSQL by the table's columns, MongoDB when an aggregate type first reserves, confirms or looks up a key, since none of its keys would be found by its digest.
- **Query indexes build in the background.** Under `wow.ddl: auto`, a node starts immediately and builds query indexes in the background while staying not ready until they exist; indexes an upgrade no longer plans are dropped explicitly by an operator through `POST /wow/ops/query-indexes/drop-unplanned` once no older node remains ([The Ops Service and Console](./ops-console#query-indexes)).
- **Kafka topics are recreated.** Delete pre-release state, command and receipts topics before the first GA start and recreate them with the log's partition count ([Creating topics](./kafka#creating-topics)).

### The Manifest and the build {#the-manifest-and-the-build}

Rebuild every module against 10.0.0 and refresh all generated contract artifacts:

- **Re-record `manifest/baseline.json`.** Run `updateWowManifestBaseline` after upgrading to 10.0.0 so the baseline matches the GA generator revision, schema shapes and `idProperty` rules, then review the diff ([The Manifest and Compatibility](../guide/manifest#the-compatibility-check)).
- **Regenerate clients and OpenAPI.** Regenerate every TypeScript client with the matching `@ahoo-wang/wow-generator` and rebuild peer api modules so contract changes (such as reserved aggregate names or result wrapper shapes) are caught at compile time.
- **Follow compiler and test feedback.** Resolve any Kotlin or test DSL (`wow-test`) compile errors against the 10.0.0 reference pages ([Annotations](../reference/annotations), [API Levels](../reference/api-levels), [TypeScript Reference](../reference/typescript/)).

### The analytics catalog {#the-analytics-catalog}

10.0.0 holds a dataset to the protection its sources ask for now, which can end what a pre-release served ([When a source changes](../data/datasets#when-a-source-changes)). Look before the upgrade:

- **Tables an access policy governs.** `SELECT database, table, writer, argMax(access, written_at) AS says FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default'` finds the tables no analyst's source may describe. An empty `says` is a node without a query engine: run one on every node whose sink feeds the catalog ([wow_catalog](./clickhouse#wow-catalog)).
- **Datasets that need revision.** One whose published version protects less than its definition would today, or whose definition this release refuses, is answered 409 `wow.query.dataset-unavailable` from the next change of a source it reads, where a pre-release went on serving it. Revise and publish those the console lists under _Needs revision_.
- **Sensitive tenant, owner and space columns.** A dataset whose subject's source marks its tenant, owner or space column sensitive serves that column masked ([Protection](../data/datasets#define-a-dataset)) from its next version on. From then on no query filters, sorts or groups by that column, and while it is the tenant's the dataset is read without cursors and its streams do not resume. The next change of a source it reads publishes that version by itself; when the column is not text in the warehouse, that change marks the dataset as needing revision instead, and its queries are answered 409 until it is published. Publish the dataset (`PublishDataset`) after the upgrade to choose the moment; a dataset that joins on its sensitive tenant takes an approver, as each publication of it does.
- **Pinned versions.** A channel or an application pinned to an earlier version moves to the version the dataset serves when the earlier one protects less, or its definition reads its sources otherwise in this release. To pin the earlier definition again, switch the dataset back to it (`RollbackDataset`) and pin the version that gives.
- **Roles where CoSec decides.** The catalog's console offers a control only to a caller whose token names the role [documented for it](./analytics-catalog-console), also where CoSec's policies decide the commands; a pre-release offered every control there. Grant the role in the token beside the policy, and `view-store.shared-writer` and `view-store.system-writer` for shared and system views. Without it the console shows the control disabled, while the API still answers as the policy decides.

### Clients, configuration and deployment {#clients-configuration-and-deployment}

- **Upgrade clients with their services.** Upgrade Kotlin (`wow-client`), TypeScript (`@ahoo-wang/wow-client`) and peer callers together with the services they call so HTTP problem formats, headers and query responses match ([HTTP API](../reference/http), [Security](./security)).
- **Validate configuration keys.** Unknown `wow.*` keys fail startup fast; align `application.yaml`, Helm chart values and environment variables with [Configuration Keys](../reference/configuration) and [Kubernetes](./kubernetes).
- **Align CoSec and gateway versions.** Ensure CoSec and any API gateway in front of Wow match the 10.0.0 requirements ([Secure a Deployment](./security), [Longer aggregate ids](#longer-aggregate-ids)).
