---
title: Upgrade a Deployment
description: Upgrade a service with a rolling update, what may run side by side, how formats, state revisions, events and the Manifest keep an upgrade safe, and what a major version changes.
outline: deep
---

# Upgrade a Deployment

Wow is built for **zero-downtime rolling upgrades across adjacent 10.x minor versions (`10.N` → `10.N+1`)**: new nodes start beside old ones, partitions hand off smoothly, build-time Manifest compatibility gates (`checkWowManifest`) catch breaking changes before they ship, and snapshot revisions rebuild automatically in place without stopping traffic.

| What changes | Rollout pattern | Built-in guardrail |
| --- | --- | --- |
| **Wow minor (`10.N` → `10.N+1`)** | Standard rolling update, one minor at a time | Versioned `wow_format`, additive wire protocols, fail-closed peer reads |
| **Event schema** | New optional field, `@Revision` + `@Upgrade`, or new event type (readers first) | `checkWowManifest` enforces event history readability and consumer upgrade chains |
| **State structure** | Raise `@AggregateRoot(stateRevision = n)` and roll out | Background in-place rebuild; old nodes cannot overwrite rebuilt snapshots |
| **Access attributes** | Add attribute (or raise `accessRevision`) and roll out | Automatic background access walk once old nodes stop; `checkWowManifest` guards removals |
| **Breaking contract** | New major service version or new command alongside the old | `checkWowManifest` fails the build against `manifest/baseline.json` |

> [!NOTE]
> Moving from a **10.0.0 pre-release** (`alpha`, `beta`, `rc`) to 10.0.0 GA is not a rolling update: stop pre-release nodes and start 10.0.0 on empty stores ([From a 10.0.0 pre-release](#from-a-10-0-0-pre-release)).

## Two versions side by side {#two-versions-side-by-side}

Within one major version, nodes of adjacent minor versions (`10.N` and `10.N+1`) of one service run side by side during a rolling update, and services on adjacent minors interoperate seamlessly; patch versions of the same minor are always mutually compatible. The node-to-node wire stays internal (`@InternalWowApi`, not public API) and evolves additively alongside stored formats:

- **Stored formats (`wow_format`).** Formats are versioned per structure, not per row: each log, snapshot, and timer table records its format in `wow_format` (and each Elasticsearch index in `_meta.wow_index` / `_meta.wow_format`). Even under `ddl: none`, every store validates `wow_format` on existing structures and refuses any format it cannot read.
  - Within a format: readers ignore unknown fields; new columns/fields are nullable or defaulted (never writing `null` to a non-null primitive, keeping `access` attributes to `String`, `Long`, `Boolean`, and arrays of them); fields added to sub-documents rewritten by older nodes (`holds`, `retry_spec`, timers, snapshots) tolerate overwrite until the rollout finishes.
  - In-place additive columns/mappings happen automatically where supported: PostgreSQL (`ADD COLUMN IF NOT EXISTS`), ClickHouse `_state` ([When the state schema changes](./clickhouse#when-the-state-schema-changes)), and Elasticsearch mappings ([A field mapped later](./elasticsearch#field-mapped-later)).
  - Breaking layout changes (dropping, renaming, or narrowing columns, tightening constraints, changing stored semantics) increment `wow_format` over two minors: first a minor that reads both formats while writing the old one, then a minor that writes the new format once every node has upgraded.
- **Wire forms.** Internal port forwards, signals, members and standby routes, Kafka envelopes, commands, receipts, wait signals, and `Wow-Call` all carry format versions and evolve additively: new fields are optional, defaulted fields are never written as `null`, removals or semantic changes span two minors (readers first, writers next), a forward refusal always means "not executed", and internal routes and `Wow-` headers are additive-only within 10.x (unknown `Wow-` headers are ignored).
- **Enumerations.** New values (result statuses, wait hop stages, Manifest `creation`) roll out readers first, then writers. Closed stored enums (`Recoverable`, `SnapshotFill`) never add values in 10.x.
  - Older readers decode unknown open-enum values leniently as `UNKNOWN`: nodes never treat an unknown command status as success or terminal rejection (runtime sources retry as `wow.command.unknown` under the same request ID; HTTP, in-process callers, and clients return 503 `wow.command.unknown`); unknown wait hop stages are dropped so waits time out safely rather than return a wrong answer.
  - Older nodes leave unrecognized `LedgerRequest` entries untouched and skip automatic retries until an upgraded owner takes the partition.
  - Manifest readers omit items carrying unknown enum values (command `creation`, aggregate `ownership`, subscription kind/start, error `retry`) and log them. `@ahoo-wang/wow-generator` omits such error codes until regenerated. Older view-store front ends list new view kinds as analyses and refuse to open them, keeping stored views intact. Servers still reject unknown enum values in incoming requests.
- **Fail-closed peer reads.** A peer read carrying an unknown query member, query parameter, or `Wow-Reveal` value is rejected with `400`, never silently ignored; new query features require both sides to upgrade.
- **Strict schedule rules and timer statuses.** Schedule rule kinds, cron `misfire` modes, and timer statuses are never read leniently. Older nodes isolate and skip unrecognized schedule rules (falling back to log replay on snapshots and deferring timers) rather than failing a batch or partition, so new rules/statuses roll out over two minors: readable by every node first, writable in the next minor ([Protocols](../reference/protocols#format-versions)).
- **Newer cron syntax or JDK time-zone data.** If an older node owns a timer's partition during a rollout, attempts fail before sending the slot and back off (`wow.timers.max-attempts`, roughly 8.5 minutes of default backoff — longer if ledger writes fail or targets are busy, shorter if prior send failures already consumed attempts). Once a newer node owns the partition before attempts run out, it fires the timer automatically. If attempts exhaust first, the timer parks under `wow.timers.sends` for manual retry after the rollout. Expiry (`wow.timers.expires-after`) is judged from when the retry was due (not the original slot time), while any later coalesced slot is judged from its own time.
- **Manifest `requires` markers.** A Manifest that changes the semantics of an existing section declares a marker in `requires`; any reader that does not recognize the marker refuses the Manifest instead of misreading it.
- **Configuration keys.** Promised keys keep their name, meaning, and default value for the whole of 10.x ([Key levels](./configuration#key-levels)). Keys marked **Tuning** or **Experimental** in [Configuration Keys](../reference/configuration) and [Module Configuration Keys](../reference/module-configuration) may be renamed, removed, or given another default in a 10.x minor release, named in the release notes; a minor that drops a tuning or experimental key warns about the old name at startup instead of refusing it, so the same configuration file still starts both adjacent minor versions during a rolling upgrade.
- **Incompatible changes** wait for the next major version and ship with an explicit migration.

### Shared stores during a rolling update {#shared-stores-during-a-rolling-update}

While `10.N` and `10.N+1` nodes share a backend during a rolling update, each store maintains strict mixed-version invariants:

- **PostgreSQL:** Additive columns within a format are nullable or defaulted (`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`); existing column types, collations, `NOT NULL`/`CHECK` constraints, and `PRIMARY KEY`/`UNIQUE` keys never change within a format. New non-unique indexes use fresh names (built `CONCURRENTLY` on live tables) without altering or dropping indexes older nodes validate at startup.
- **MongoDB:** New indexes use fresh names without changing keys, options, or partial filters of existing named indexes; the log's partition-counter block protocol (`counters.blocks`) and unique-key layout stay fixed within a format. **Never run `POST /wow/ops/query-indexes/drop-unplanned` on an older-minor node while newer-minor nodes are running:** wait until every node runs the new version so an older node does not drop indexes planned by the newer minor.
- **Kafka:** Every Wow record carries `wow-format` and `wow-kind` headers plus a valid `AggregateRef` key so older nodes park undecodable or newer-format records per aggregate instead of stalling an entire partition. Adding a command property requires upgrading receivers before senders ([The order of a rollout that adds a property to a command](#your-code-the-contract)), and from 10.0.0 GA onward new command/receipt metadata must tolerate omission by older relays (commands written by an earlier 10.0.0 pre-release omit `replyTo.partition` and are not read — drain and recreate Kafka topics per [From a 10.0.0 pre-release](#from-a-10-0-0-pre-release)). State-topic partition counts remain a power of two dividing `4096` (at least the log's partition count); a receipts topic has at least the log's partitions, so add those it lacks before the upgrade; command-topic partition counts match the log's and never change over the cluster's lifetime.
- **Elasticsearch:** Mappings evolve strictly by appending top-level properties and `dynamic_templates` entries (preserving existing template order); existing field types, analyzers, `ignore_above`, `_meta.wow_index`, and alias write-index semantics stay unchanged within a format. An older node replacing a snapshot document does not preserve unknown top-level fields, whereas stamping an event document leaves them intact.
- **CoCache (shared state views):** `wow.<context>.<aggregate>` caches store raw masked state JSON and project locally on each reader, preserving additive optional fields across mixed minors without truncation. Domain enums that may gain constants in a later minor need `@JsonEnumDefaultValue` (or a nullable fallback); otherwise — and when adding a `@JsonSubTypes` subtype — upgrade readers before the owner writes the new value. Adding, removing or changing `@Sensitive` on an existing field leaves the state's `schemaFingerprint` as it is and changes its `sensitivityFingerprint`. While owner nodes of both releases write the cache, every one of them evicts states instead of writing them, so an earlier release no longer stores a newly sensitive value unmasked; each owner announces its fingerprint in the shared cache as a partition starts and as it writes, for 30 seconds each time, and looks at the others' at most every 5 seconds (one WARN line per node says so, one INFO line that it ended). A sink also evicts a state whose class declares other sensitive values than its own node's Manifest. Neither changes what is cached already: a state an earlier release wrote before the newer one started, or while no newer owner had written the type for 30 seconds, stays unmasked until its aggregate commits or `wow.cocache.ttl` ends it, and a miss an earlier owner answers is masked as that release does for the 10 seconds a fill lives. So clear the cache's entries once the last node of the earlier release stopped.

Always upgrade **one minor version at a time** and let each rollout complete before starting the next. This guarantee applies from 10.0.0 GA onward ([From a 10.0.0 pre-release](#from-a-10-0-0-pre-release)).

A node checks this as it starts, and a node on standby as it is activated: beside a live node of its service on another major version, or more than one minor version away, older or newer, it refuses and names that node and its version. A running node is never stopped by it. A pre-release or a snapshot counts as its minor version, so this does not catch a 10.0.0 pre-release beside 10.0.0. A missing or unreadable version passes with a warning. A killed node stays a live member for up to `wow.cluster.member-ttl` (10 seconds) after its last heartbeat; a start refused because of it succeeds once that expires.

**Going back two minor versions or more is no rolling update.** Stop every node of the service first, then start the older version. It still refuses any stored format it cannot read, so go back one minor at a time where you can.

## Your code: events {#your-code-events}

Because old and new nodes read the same event log concurrently during a rollout, evolve event classes using one of four safe patterns:

- **Adding an optional field with a default:** No revision bump needed (except on classes Jackson does not deserialize plainly). During the rollout, older nodes compute and publish state without the field. Newer nodes detect those snapshots and automatically rewrite them from the log during maintenance rounds or uncached loads — restoring accurate lists, counts, and aggregations (and CoCache `getAll` within 10 seconds). Queries return `Wow-Freshness: rebuilding` in the meantime (and after a full rollback until a newer node runs again or the field is listed in `@JsonIgnoreProperties`).
  - If the *state* also gains a field without raising `stateRevision`, earlier snapshots gain it only lazily on commit/load and snapshot queries report `Wow-Freshness: behind` (checked at startup and hourly) until all older-shape snapshots are rewritten (on a snapshotted aggregate, whenever `state.fingerprint` moves at an unchanged `stateRevision`, `checkWowManifest` and `updateWowManifestBaseline` name the next `stateRevision`: in a field-level rewrite notice or, when none applies, in the `Wow-Freshness: behind` shape notice); raise `stateRevision` (one bump per release is enough when batching several PRs) to rebuild them upfront and restore `current` ([Change the state's structure](../guide/event-evolution#change-the-state-s-structure)).
  - ClickHouse `_state` rows, state-topic records, and projections built from them update only on each aggregate's next commit (or via a new ClickHouse sink generation: [Rebuild the warehouse](./clickhouse#rebuild-the-warehouse)). To prevent mixed-rollout skew completely, bump the event `@Revision` with an identity `@Upgrade`; to find affected rows after a rollout by `schemaFingerprint`, see [What an older node does with a new field](../guide/event-evolution#what-an-older-node-does-with-a-new-field).
- **Any other structural change (raising `@Revision`):** Bump `@Revision(n + 1)` and write an `@Upgrade` from `n` ([Evolve Events](../guide/event-evolution)). Because `@Revision(n + 1)` both reads and writes `n + 1`, there is no read-first release: until old nodes stop, an older node encountering `n + 1` fails commands for that aggregate and parks it in subscriptions. If zero-parking during rollout is required, add a new event type instead.
- **Adding a new event type (readers first):** Nodes fail commands and park subscriptions on unknown event types. Deploy the event class and its sourcing function first; deploy the command handler that emits it in the next release.
- **Retiring an event type (two releases):** Deploy a release that stops producing the event while keeping its class and sourcing function; once rolled out, add it to `@AggregateRoot(retiredEvents = [...])` in a subsequent release ([Retire an event](../guide/event-evolution#retire-an-event)). If a release retires an event the previous release still produces, new nodes silently omit those in-flight commits from published streams and skip them when loading state.
- **Cross-service consumers:** Before upgrading its API dependency, a consumer subscribed to the whole stream receives a new revision as `PublishedEvent`, while a typed handler fails and parks the aggregate ([Publish and Consume Streams](../guide/published-streams#events-the-subscriber-has-no-class-for)). Upgrade consumers *first* with an API whose event companion object carries the `@Upgrade` so typed handlers decode both revisions seamlessly ([An upgrade that travels](../guide/event-evolution#an-upgrade-that-travels)).

### Move an upgrade to the event's class {#move-an-upgrade-to-the-event-s-class}

An `@Upgrade` defined inside a domain module upgrades only that service's own log; cross-service consumers park on earlier-revision records unless deployed after the producer. To let consumers upgrade historical published records too, cut and paste each published event's `@Upgrade` into the event's companion object in the `api` module (leaving it in both places fails the build).

- Partial moves are supported: consumers read from the earliest revision after which every subsequent upgrade lives on the event class.
- Verify moved upgrades against real published records using `expectUpgradesReadPublishedRecords`, release the `api` module, and upgrade consumers before raising the next revision.
- For events declared in `api`, `checkWowManifest` prevents the earliest consumer-readable revision from rising within a compatibility line: a missing class-level upgrade or moving an upgrade back to the domain module fails the build ([The compatibility check](../guide/manifest#the-compatibility-check)).

## Your code: state {#your-code-state}

When your aggregate state schema changes, raise `@AggregateRoot(stateRevision = n)` and deploy. During the rolling update:

- New nodes claim the snapshot table at revision `n` and rebuild snapshots in place in the background.
- Old nodes continue writing at the older revision, while the store prevents them from overwriting already-rebuilt snapshots and marks those snapshots stale.
- Before advancing its snapshot subscription checkpoint after such a refusal, an old node marks the table rebuilding at the claimed revision — so even if the old node crashes immediately afterward, either the rebuild mark is durable or the next partition owner replays the uncheckpointed entry.
- A rollback lowers the claim again only once no node at the higher revision remains ([Rebuild and Replay](./replay#snapshots-raise-the-state-revision)).

ClickHouse flat views follow the same monotonic rule: writers replace a view only with a newer definition, so a restarting old node never reverts a newer node's view ([ClickHouse](./clickhouse#schema-management)).

## Your code: access attributes {#your-code-access-attributes}

- **Stores:** Adding or removing an access attribute requires no manual migration — once the last node of the previous version stops, nodes automatically walk the log history.
- **Contract gate:** Adding an attribute is additive, whereas removing, renaming, or retyping one is flagged as breaking by `checkWowManifest` (policies or callers referencing it would break), so removals wait for the next compatibility line or an explicit breaking baseline update ([The Manifest and Compatibility](../guide/manifest#the-compatibility-check)).
- **Elasticsearch:** Under `ddl: validate`, map a new attribute on every snapshot index before deploying (nodes refuse to start if missing). Even under `ddl: auto`, changing an attribute's mapped type refuses startup until the index is recreated ([Elasticsearch](./elasticsearch#field-mapped-later)).
- **ClickHouse:** Under `ddl: validate`, add the new computed column to `_state` (and update `_state_flat`) before rolling the nodes (nodes refuse to start if missing). Even under `ddl: auto`, changing a property's or attribute's computed column type refuses startup until the tables are dropped and rebuilt ([ClickHouse](./clickhouse#when-the-state-schema-changes)).
- **Changed derivation logic:** If an attribute's name, type, and multiplicity stay unchanged but its calculation changes, raise `@AggregateRoot(accessRevision = n)` to trigger a background history walk (a rollback walks again: [Rebuild and Replay](./replay#access-attributes)). Without bumping `accessRevision`, Wow cannot detect the changed formula and history retains earlier values until each aggregate commits again.
- **An attribute derived from a new event field:** Raise `accessRevision` in the release that adds the field. Until they stop, older nodes compute such an aggregate's state without it, so they write none of its attributes: a stream they commit carries none (event queries under an access policy leave it out), they stamp nothing over its history, and a snapshot they write holds only the attributes its last stream carries, else none (snapshot queries under an access policy leave it out until a newer node rewrites it). This holds for every aggregate with such an event, also when the attribute does not depend on the field. An aggregate `wow.access` has to stamp on an older node is parked for a newer one, and an access walk waits for one ([Rebuild and Replay](./replay#access-attributes)); the walk a raised `accessRevision` starts restores every aggregate once the last older node stops.
- **An event field you remove:** Name it in `@JsonIgnoreProperties` on the event class. A field the class neither knows nor names counts as one a later release wrote, so on a type with access attributes every aggregate that has such an event would keep committing streams without attributes.

## Your code: the contract {#your-code-the-contract}

Your service's commands, events, state, and errors form its contract with clients and peers. On every build, `checkWowManifest` compares the generated Manifest against `manifest/baseline.json` and fails on breaking changes (removed commands/events, new required fields, removed or retyped fields). Record intentional changes with `updateWowManifestBaseline` and review the diff alongside your code ([Test a Service](../guide/testing-services#check-the-contract)). Within a compatibility line (service major version), breaking changes are refused — advance the service's major version or add a new command beside the old one.

**Key contract & rollout rules to watch:**

- **Java record `@AggregateId` naming:** When `@JsonProperty` or `@JsonNaming` renames a Java record's `@AggregateId` component, `idProperty` in the Manifest uses the serialized Jackson field name rather than the raw Java component name. Regenerate clients from the updated Manifest; older baselines that recorded the component name show `idProperty` moving (breaking) and must be re-recorded.
- **Manifest diff rules:** Moving or removing a command's `idProperty` is breaking. Renaming a command/event while keeping its former simple or full name as an alias is additive; switching an alias between simple and full form is a no-op; making a polymorphic field optional is additive; unchanged overlapping `anyOf`/`oneOf` alternatives are no longer falsely flagged.
- **Reserved aggregate names (`NAME`, `Errors`, `Wait`):** An aggregate whose PascalCase name collides with a generated contract member becomes `<Name>Aggregate` in both Kotlin and TypeScript (for example, `errors` → `ErrorsAggregate`, `wait` → `WaitAggregate`). Regenerate clients / rebuild `api` modules and update references flagged by the compiler.
- **Rollout order when adding a command property:** A service rejects unknown command properties (`wow.command.malformed` with violation `unknown-property`) from every external entry point — HTTP ports, peer calls, command topics, and node-to-node forwards.
  - Always upgrade **receiving** nodes before anything sends the new property (external callers, peer services, or command-topic producers).
  - Within the same service, an older node rejects a newer node's forward or topic command containing the new property (returning `wow.command.malformed` to waits and saga `@OnRejected` handlers, unless that command already committed on a topic intake retry). If a saga in the same service derives the command, add the property in release 1 and start populating it in release 2.
  - Scheduled commands targeting the *same* context are read leniently like stored events (a property a later release gave up is left out), and `checkWowManifest` refuses a release that drops one unsaid: the command's class names it in `@JsonIgnoreProperties`, one new property of its type takes it over (`@JsonAlias`), or the new shape is a new command ([The Manifest and Compatibility](../guide/manifest#the-compatibility-check)); scheduled commands targeting *another* context are validated at the target's intake and rejected as `wow.command.malformed` if the target dropped a property.
- **New-node schedule set or fired by an older node:** Because self-context scheduled commands are decoded leniently without a revision number, an older node setting or firing a schedule created by a newer node during a rolling upgrade drops the property its class does not know and commits the command silently (no park, no log; a timer firing into another context's older node is rejected at intake instead, whereas a cross-context saga `SetSchedule` still decodes leniently on the target and drops the field). When a command scheduled by this service's Manifest gains a field, `updateWowManifestBaseline` prints a rollout notice in `manifest-baseline.txt` and on the console without failing an otherwise additive update, and `checkWowManifest` prints it in `manifest-compatibility.txt` and on the console alongside the baseline-drift or breaking failure until the baseline is updated. Commands scheduled only by another service's saga receive no build notice on the target service's build. Finish the rollout before scheduling commands with newly added properties, or add the property one release before scheduling with it. Conversely, when a newer node fires an older node's schedule, nullable/defaulted properties take their defaults, while required properties or Java creator primitives fail decoding, retry, and park ([A primitive a Java creator takes](#a-primitive-a-java-creator-takes)).

## Subscriptions during a rollout {#subscriptions-during-a-rollout}

When a partition moves to a new node, its checkpoints move with it and subscriptions resume cleanly. Newly added handlers start according to their kind ([Subscriptions](../concepts/subscriptions#replay-and-backfill)): projections at the beginning; self-context reactors/sagas at the end; cross-context reactors/sagas at the beginning if no other subscription in the service has read that stream yet, otherwise at the end. Override with `@OnEvent(start = ...)` or `wow.subscriptions.[<context>.<processor.function>].start`.

Because a subscription's name is its identity, review renames before deploying:

- **Renaming a processor or handler creates a brand-new subscription.** Sagas and reactors start at the end (skipping unprocessed events); projections start at the beginning (rebuilding their read model). Old checkpoints and parked entries are left orphaned.
- **Pin the old name with `@Name`** on the renamed class or function to preserve checkpoint position.
- **Check startup warnings.** New nodes warn on first startup about orphaned checkpoints, and `GET /wow/ops/subscriptions` lists them ([The Ops Service and Console](./ops-console#rename-and-rewind)).
- **Rewinding requires a new name.** Checkpoints never move backward; deploy under a new name with an earlier `start` position to reprocess a stream.

### Cross-context saga rejections {#cross-context-saga-rejections}

When a cross-context rejection receipt has no matching `@OnRejected` handler (or the handler does not accept its error code via `rejected.accept(...)`), Wow parks the source aggregate under the **deriving handler's subscription** at that execution's version rather than under `wow.receipts.<context>`. Automatic retries re-run the deriving handler (and subsequent commits for that aggregate with the same IDs), matching intra-context rejection behavior ([Order between handlers](../guide/sagas#order-between-handlers)).

Rejections that still park under `wow.receipts.<context>` — compensation rejections, or cases where the deriving handler was removed, no longer matches the source aggregate, or reads a source that cannot be re-read by version — are marked `UNRECOVERABLE` (no automatic retries; resolved by operator skip or a code release). Update alerts, dashboards, and runbooks that previously watched `wow.receipts.<context>` to monitor the deriving saga subscriptions instead.

## Calls while a node goes {#calls-while-a-node-goes}

- **Graceful shutdown (rolling update):** The leaving node hands off partitions and drains in-flight work while its internal port continues answering, then closes connections. Calls arriving afterward fail to connect and immediately failover to the next node within the same attempt, costing at most `wow.peer.connect-timeout` (2 seconds).
- **Abrupt loss (force-deleted pod or host crash):** Calls sent over an existing connection wait until their wait timeout plus grace period (12 seconds by default) before the subscription retries. The dead node remains in the cached peer list until the next refresh (at most 30 seconds), so calls landing on another connection to it pay the same timeout.

## Settings that must not change {#settings-that-must-not-change}

`wow.log.partitions` is immutable once the event log is created, and every node of a service must share the same store layout ([Configure a Service](./configuration#what-must-match-across-nodes)).

## Jackson {#jackson}

Wow's JSON runtime is verified on **Jackson 3.1 and 3.2**. Spring Boot 4.2 manages 3.1 (resolved automatically by Maven builds using Boot's parent and Gradle builds using `io.spring.dependency-management`). Gradle builds importing Boot's BOM via `platform(...)` alongside `springdoc` otherwise resolve 3.2 because `swagger-core` 3 requests it.

In Gradle builds applying `me.ahoo.wow` or `me.ahoo.wow.service`, the plugin aligns Jackson 3 to the module's Spring Boot BOM automatically in a non-published dependency scope (`wowJacksonPlatform`, enabled by default via `wow { alignJackson = true }`). Published POMs and Gradle Module Metadata carry no enforced platform, and upgrading Spring Boot upgrades Jackson automatically. The plugin steps aside if `io.spring.dependency-management` is applied, if the module declares `tools.jackson:jackson-bom` or a versioned `tools.jackson.core:jackson-databind` explicitly, or if `wow { alignJackson = false }` is configured (for example, to allow `springdoc` to lift the module to 3.2).

On an unsupported or mixed Jackson version, Wow fails fast before the first read:

- **Build time (`checkWowJackson`):** Runs as part of `check` on domain test class paths (`me.ahoo.wow`) and service runtime/test class paths (`me.ahoo.wow.service`). Fails if `jackson-core`, `jackson-databind`, or `jackson-module-kotlin` resolve to an unverified minor or mixed minors, naming the exact versions, requesters, and fix.
- **Startup time:** The Spring Boot host refuses to start on an unsupported or mixed Jackson version, naming found versions and the fix (covering Maven builds and Gradle builds without Wow's plugin). Because the host reads versions from `META-INF/maven/.../pom.properties`, shaded or stripped jars rely on the build-time check.

Application-only Jackson modules (extra data formats or datatypes) are managed by the application; Wow checks only the core modules its JSON engine uses.

For a Gradle 9 build *without* Wow's Gradle plugin, enforce Spring Boot's Jackson version across all resolvable configurations using a non-published dependency scope:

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

A dependency scope is never published (avoiding Gradle's refusal to publish enforced platforms on `implementation`, and avoiding illegal direct declarations on resolvable configurations like `testRuntimeClasspath`), and the pinned version moves automatically with `bootBom`.

### A primitive a Java creator takes {#a-primitive-a-java-creator-takes}

On both Jackson 3.1 and 3.2, Wow rejects any JSON payload that omits — or passes `null` for — a primitive (`int`, `long`, `boolean`, …) required by a Java record component or `@JsonCreator` parameter at any nesting depth (including list elements). Previously, Jackson 3.2 silently defaulted omitted primitives to `0` or `false`; applications resolving 3.2 (such as Gradle builds with `springdoc`) now behave identically to 3.1:

- **Incoming/forwarded/topic commands:** Omitting the primitive returns `400 wow.command.malformed` (`wrong-kind`, `"A value is required, given none."`). Jackson throws `InvalidNullException` (a `MismatchedInputException` subclass), which appears as the exception name in parked-entry reasons for malformed stored records.
- **Historical events:** An event stored before a primitive was added at the same revision blocks aggregate loading (`UnreadableEventException`).
- **Stored timer commands:** Fail when firing, retry `wow.timers.max-attempts` times, and park under `wow.timers.sends` (`tools.jackson.databind.exc.InvalidNullException: cannot read 'quantity' as int`).
- **State snapshots:** Unreadable snapshots fall back to log replay automatically.

Run `checkWowManifest` before upgrading: it flags any newly added Java creator primitive as a breaking required field. To stay backward-compatible, either bump the event `@Revision` with an `@Upgrade` supplying the default ([Evolve Events](../guide/event-evolution#raise-the-revision)) or use a boxed (`Integer`) / nullable type. For already-parked timers, either skip them or deploy a compatible class and retry ([Parked aggregates](../guide/failures#parked-aggregates)).

## Minimum supported environment {#minimum-supported-environment}

Within 10.x, a minor release (`10.Y.0`) does not require upgrading your environment — covering the databases and their clients, the JDK, Kotlin, and Spring Boot — with **one exemption declared from 10.0.0**: a version whose upstream no longer publishes security fixes may be dropped in a minor release, announced in the release notes at least one minor release before.

| Component | 10.0.0 minimum | Tested against |
| --- | --- | --- |
| **PostgreSQL** | 15+ ([PostgreSQL](./postgresql#connect-a-service)) | PostgreSQL 15 and 17 |
| **MongoDB** | 7.0+ ([MongoDB](./mongodb#connect-a-service)) | MongoDB 7.0 and 8.0 |
| **Apache Kafka** | 3.4+ ([Kafka](./kafka#when-a-service-needs-kafka)) | Confluent Platform 7.4 (Apache Kafka 3.4) |
| **Elasticsearch** | 9.5+ (`9.x`; [Elasticsearch](./elasticsearch)) | Elasticsearch 9.5.6 |
| **ClickHouse** | 25.3+ (with ClickHouse `client-v2` managed by Wow; [ClickHouse](./clickhouse#connect-a-service)) | ClickHouse 25.3 |
| **JDK** | JDK 21+ to build and run; JDK 25 recommended in production ([The JDK](./kubernetes#the-jdk)) | JDK 21 and JDK 25 |
| **Kotlin** | 2.3+ | Kotlin 2.3 and 2.4 |
| **Spring Boot** | 4.2+ (and its managed backend clients) | Spring Boot 4.2 |

## A major version {#a-major-version}

A new major version may introduce incompatible stored formats and wire protocols. Nodes of different major versions do not run side by side; major upgrades ship with an explicit migration run before or during cut-over, as V10 does for 9.x ([Migrating from 9.x](../migrate/)).

## From a 10.0.0 pre-release {#from-a-10-0-0-pre-release}

10.0.0 pre-releases (`alpha`, `beta`, `rc`) carried no compatibility promise for stored data, wire formats, or APIs. Moving from any 10.0.0 pre-release to 10.0.0 GA requires a clean start rather than a rolling update:

- **Start on empty stores and fresh topics.** Pre-releases also wrote format version `1`, so `wow_format` checks will not catch layout, hash, or index-name changes introduced during pre-release development. Clear PostgreSQL, MongoDB, Elasticsearch, ClickHouse, and custom projection read models for every service (including ops and analytics catalog), and recreate every Kafka topic ([Topics](./kafka#topics)). For data originally migrated from 9.x, re-import from the 9.x stores into empty GA stores ([Migrate the Data](../migrate/data)).
- **Stop all pre-release nodes before starting 10.0.0 GA nodes.** Never run pre-release and GA nodes side by side within a service or across peer services. From 10.0.0 GA onward, adjacent minors roll cleanly side by side ([Two versions side by side](#two-versions-side-by-side)).

See the GitHub release notes per tag for detailed pre-release changelogs, or [Migrating from 9.x](../migrate/) if upgrading from 9.x.

### Stores and formats {#stores-and-formats}

- **Strict schema validation:** Under `ddl: auto` and `validate`, all four backends verify table keys, columns, indexes, and mappings against 10.0.0 GA schemas and fail startup on mismatches. Delete pre-release Elasticsearch indices before starting to prevent alias collisions ([PostgreSQL](./postgresql#manage-the-schema), [MongoDB](./mongodb#the-collections), [Elasticsearch](./elasticsearch#indices-and-aliases), [ClickHouse](./clickhouse#schema-management)).
- **Digest-based reservations:** Pre-release plain-text [reserved keys](../guide/unique-keys#what-is-stored-of-a-key) are refused (at table validation on PostgreSQL; on first reserve/confirm/lookup on MongoDB).
- **Background query index builds:** Under `wow.ddl: auto`, nodes start immediately and build query indexes in the background while staying not ready until complete. After all older nodes stop, operators drop obsolete indexes via `POST /wow/ops/query-indexes/drop-unplanned` ([The Ops Service and Console](./ops-console#query-indexes)).
- **Recreate Kafka topics:** Delete pre-release state, command, and receipts topics before first GA start and recreate them matching `wow.log.partitions` ([Creating topics](./kafka#creating-topics)).

### The Manifest and the build {#the-manifest-and-the-build}

- **Re-record `manifest/baseline.json`:** Run `updateWowManifestBaseline` after upgrading to 10.0.0 GA (generator revision is now `2`, adding Jackson class-reading metadata and map key `propertyNames` checks) and review the diff. Baselines from an earlier release that still carry legacy `eventTombstones` or `storedCommands` field shapes (`fields` / `$defs`) are refused by both `checkWowManifest` and `updateWowManifestBaseline`, listing every recorded field with migration steps: (1) leave a listed field alone where one property of the same type already takes it over via `@JsonAlias`, or otherwise name it in `@JsonIgnoreProperties` on the class that held it (with `allowGetters = true` when now computed), or raise the event's `@Revision` + `@Upgrade` ([Evolve Events](../guide/event-evolution#a-field-given-up-or-renamed), [The Manifest and Compatibility](../guide/manifest#the-compatibility-check)); for a field of a subtype the type no longer has, add it by hand in `manifest/baseline.json` under `"lostNames": { "subtypes": { "<class of the type, or <nearest enclosing class>#<path> for a property-level union>": { "<type id>": ["<name>"] } } }` (or, if the type is now a plain class, name it in `@JsonIgnoreProperties` on that class; unmatched `lostNames` entries are refused); (2) delete `eventTombstones` and any `fields` / `$defs` inside `storedCommands` by hand, keeping each `storedCommands` entry as `{}`; (3) run `updateWowManifestBaseline`, review the diff, and commit `manifest/baseline.json`. On an otherwise clean build, `updateWowManifestBaseline -Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory` automates step 2, but note that those flags also record any other breaking or unpinned unreadable changes and do not populate `lostNames.subtypes` for removed subtypes. Before recording, also check for any property of an event, or of a command that timers hold, that an earlier release stored and the class now computes, and retire its name with `allowGetters = true`.
- **Regenerate clients and peer APIs:** Regenerate TypeScript clients with the matching `@ahoo-wang/wow-generator` and rebuild peer `api` modules so contract changes fail at compile time.
- **Fix compiler/test DSL feedback:** Align any Kotlin or `wow-test` compile errors with [Annotations](../reference/annotations), [API Levels](../reference/api-levels), and [TypeScript Reference](../reference/typescript/).

### The analytics catalog {#the-analytics-catalog}

Copy existing source and dataset definitions before stopping a pre-release catalog, then start on an empty store and re-draft, review, publish, and pin them. 10.0.0 GA enforces current source protection levels and records source column types on each published dataset version ([When a source changes](../data/datasets#when-a-source-changes)):

- **Access-policy tables:** Run `SELECT database, table, writer, argMax(access, written_at) AS says FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default'` to identify tables analyst sources cannot describe (an empty `says` indicates a sink node without a query engine: [wow_catalog](./clickhouse#wow-catalog)).
- **Kept pre-release catalog store:** Any dataset published by a pre-release returns `409 wow.query.dataset-unavailable` until republished (`PublishDataset`) after warehouse tables are refilled ([Rebuild the warehouse](./clickhouse#rebuild-the-warehouse)), because pre-release versions lack source column type records. Datasets whose definitions fail GA validation must be revised first (listed under _Published_ until a source changes, then _Needs revision_).
- **Custom analyst views:** Recreate custom ClickHouse views over Wow tables (with converted decimals) after refilling tables, before republishing dependent datasets ([Rebuild the warehouse](./clickhouse#rebuild-the-warehouse)).
- **Sensitive tenant/owner/space columns:** Once republished, datasets whose subject source marks tenant, owner, or space as sensitive mask that column ([Protection](../data/datasets#define-a-dataset)): queries cannot filter, sort, or group by it, and sensitive tenant columns disable cursors and stream resumption; joining on a sensitive tenant requires an approver.
- **Pinned versions:** Channels or apps pinned to pre-release versions also return `409` and advance when the dataset is republished (to pin an earlier definition, `RollbackDataset` first, then pin the resulting version).
- **Grant `SELECT` on `wow_catalog` for every configured database:** Run `GRANT SELECT ON <db>.wow_catalog TO <catalog-account>` on every database in `wow.analytics.catalog.databases`, including databases that do not have a `wow_catalog` table. Without this grant, syncing and insert-grant auditing refuse `<db>` with `ClickHouseCatalogHiddenException` instead of treating `wow_catalog` as absent (other configured databases continue syncing).
- **Roles under CoSec:** The console now gates UI controls on the documented [catalog roles](./analytics-catalog-console) (plus `view-store.shared-writer` / `view-store.system-writer` for shared/system views) even when CoSec policies authorize commands; without the token role, controls render disabled while the API still honors CoSec policies.
- **Approvals require `If-Match` and explicit `keys`:** Every approver decision (`MarkSourceReviewed`, `ApproveSource`, `ApproveSensitivityChange`, `ApproveDatasetPublication`, `RefuseDatasetPublication`) now requires `If-Match` naming the record's version (missing or `*` returns `428 analytics.catalog.version-required`; a stale version returns `412`), and `ApproveSensitivityChange` requires a non-empty `keys` list (`400 wow.command.malformed` when omitted, `400 analytics.catalog.invalid` when empty). The catalog console already sends both; update any custom scripts or API clients that call these routes directly.
- **Paginated publication feed (upgrade catalog first):** `GET /analytics-catalog/publications` now paginates via `limit` (`1..100`) and `after` query parameters and always returns a `next` cursor field (`null` on the final page) with no unpaginated fallback. Upgrade the analytics catalog server **before** upgrading subscribing services: subscribers require `next` in every response envelope, while the upgraded catalog answers requests omitting both `limit` and `after` whole up to 100 dataset snapshots read (before target filtering) and refuses larger feeds with `400` so older subscribers never mistake page 1 for a complete reconciliation and withdraw remaining datasets. `LkgSnapshot` stays at `schemaVersion = 1`.

### Clients, configuration and deployment {#clients-configuration-and-deployment}

- **Upgrade clients together with services:** Align `wow-client`, `@ahoo-wang/wow-client`, and peer callers with 10.0.0 GA HTTP problem formats, headers, and query responses ([HTTP API](../reference/http), [Security](./security)).
- **Audit `wow.*` keys:** Unknown `wow.*` keys fail startup fast; align `application.yaml`, Helm values, and environment variables with [Configuration Keys](../reference/configuration) and [Kubernetes](./kubernetes).
- **Align CoSec and gateway versions:** Ensure CoSec and front gateways meet 10.0.0 GA requirements ([Secure a Deployment](./security), [Longer aggregate ids](#longer-aggregate-ids)).
- **Set `server.request.header.forwarded.strategy` explicitly:** From `10.0.0-rc.33` onward (previously `web-server` through `10.0.0-rc.32`), the host defaults `server.request.header.forwarded.strategy` to `none` and emits a startup `WARN` outside development when client facts are enabled and neither `server.request.header.forwarded.strategy` nor the deprecated `server.forward-headers-strategy` is set. Services behind a trusted gateway that overwrites `X-Forwarded-For` must explicitly configure `server.request.header.forwarded.strategy: web-server` (not `framework`, which CoSec refuses) so commands do not permanently record the gateway's IP as `remote_ip` in the append-only event log; directly reached services should set `server.request.header.forwarded.strategy: none` explicitly to silence the warning ([Record the client address](./security#record-the-client-address)).

### A fixed tenant across services {#a-fixed-tenant-across-services}

A type's fixed tenant (`wow.aggregates.[<context>.<aggregate>].tenant`) is configured on its owning service. Cross-service commands (from sagas, timers, or command-topic relays) carry the sender's `actingTenant` ([Commands on a topic](../reference/protocols#commands-on-a-topic)), and the target service resolves its own fixed tenant from it ([A fixed tenant](../guide/ownership#a-fixed-tenant)). *(Pre-release note: `10.0.0-beta.12` and earlier sent no `actingTenant` and applied no fixed tenant at intake.)*

**`ACCEPTED` vs. `COMMITTED` refs:** For a command relayed through the command topic to another service's fixed-tenant aggregate, `ACCEPTED` carries the sender's tenant ref, whereas `COMMITTED` (emitted by the target's intake) carries the tenant decided by the target. Wait for `COMMITTED` whenever you need the authoritative target tenant.

**Fixing the tenant of a type that has commits:** a start is refused while the type's log holds commits in other tenants, unless `wow.aggregates.[<context>.<aggregate>].allow-other-tenants: true` leaves them there on purpose, which each start warns of. During the rolling update that adds the key, nodes of the earlier configuration may still commit in their callers' tenants after a new node was checked, and the next start refuses it: stop them before the first new node starts ([A fixed tenant](../guide/ownership#a-fixed-tenant)).

### Sensitive values on a published stream {#sensitive-values-on-a-published-stream}

Wow masks `@Sensitive` values — including `DISPLAY` values unless the owner explicitly declares the stream revealing — when writing published streams ([Sensitive values](../guide/published-streams#sensitive-values)). *(Pre-release note: `10.0.0-beta.14` and earlier published raw values; clear those pre-release topics per [From a 10.0.0 pre-release](#from-a-10-0-0-pre-release), and declare revealing streams in the owner release if consumers require raw `DISPLAY` values.)*

### Longer aggregate ids {#longer-aggregate-ids}

Wow accepts aggregate IDs up to **512 UTF-8 bytes** (about 170 CJK characters; [Aggregate ids](../reference/http#aggregate-ids)). *(Pre-release note: `10.0.0-beta.16` and earlier capped IDs at 256 percent-encoded characters.)* Three operational details apply:

- **Gateway version:** Upgrade CoSec gateways to `8.0.0-beta.6` or later (which measure decoded path segments) before services; earlier gateways reject encoded segments over 256 characters with `400`.
- **Route length check:** The build rejects Manifest by-ID routes exceeding 512 characters (excluding the ID) or containing any segment longer than 256 characters.
- **Elasticsearch document IDs:** Up to 512 UTF-8 bytes use `<tenant>` + `<aggregateId>` directly; longer combinations automatically hash to a prefix plus the full SHA-256 digest.
