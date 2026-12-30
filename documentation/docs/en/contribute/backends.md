---
title: Write a Backend
description: Add a storage backend to Wow, the ports of the SPI a store implements, how the host finds it, and the contract tests it must pass.
---

# Write a Backend

A backend is a module that implements Wow's storage ports on one technology. The built-in PostgreSQL and MongoDB backends are backends like any other: they implement the same ports, are found the same way, and pass the same contract tests. The ports are `@WowSpi`: a minor release may change them, and using them needs `@OptIn(WowSpi::class)` ([API Levels](../reference/api-levels)).

## The ports

A store holds a node's durable state. Its ports are in `:spi`:

| Port | Holds | Contract |
| --- | --- | --- |
| `EventLog` | A context's log: committed streams by partition and position, unique by version and by request; the keys a commit reserved and released, a fact every read of a stream gives back, stored as one text the log never reads into; each entry's transport data as opaque bytes, stored and given back unchanged | `EventLogSpec` |
| `SnapshotStore` | The latest snapshot of each aggregate | `SnapshotStoreSpec` |
| `CheckpointStore` | Where each subscription stands, per partition | `CheckpointStoreSpec` |
| `LeaseStore` | Which node owns which partition | `LeaseStoreSpec` |
| `FailureLedger` | The parked aggregates, each of a subscription by its context and name | `FailureLedgerSpec`, `FailureLedgerContextsSpec`, `FailureLedgerParkingSpec` |
| `ReservationStore` | The reserved unique keys: one text per key, given back exactly as it was written and replaced only while it is still the one that was read. What the text says is Wow's own, so no store decides who holds a key. A key is named by its digest: a key itself is refused | `ReservationStoreSpec`, `ReservationHoldsSpec` |
| `TimerStore` | The commands scheduled for later | `TimerStoreSpec` |

A port's abstract members are what a backend must implement; a member with a default is an optional optimization whose default is correct, such as `EventLog.appendAll`, `SnapshotStore.saveAll` and `SnapshotStore.loadAll`. Every `SnapshotStore` provides its rebuild control plane (`SnapshotStore.rebuilds`, a `SnapshotRebuildStore` for table records, pending scans, stale marks, tag-guarded `rewrite` and `retract` — moving a stale row back to a lower version while keeping its stale mark, or deleting it on `null` — key-ordered `committedAfter` scans without creating missing structures, and `newest(type)`, which returns the newest snapshot by `lastEventTime` and `version` without creating a missing structure, or `SnapshotNewest.Unsupported` when reading it would require a table scan, as on PostgreSQL and MongoDB). A wrapper that delegates a port (`SnapshotStore by store`) and changes one member changes its batched counterpart too: a member it does not override goes straight to its delegate. Two capabilities are optional and offered explicitly. First, a store that holds a context's log and its snapshots in one database and can read an aggregate's snapshot together with its tail in one round trip returns a `SnapshotTailReader` from `Store.openSnapshotTails` (the node uses it for the aggregate types whose log and own snapshots are both on that store). Without it the node reads the snapshot and the tail apart. Either way a tail is one page: at most 512 streams, limited by their number and never by a range of versions, so that a full page says there may be more and a version the log lost is still noticed. When that snapshot-tail read fails, the node falls back the same way, logs the first time and counts it (`wow.store.fallbacks`). Second, an `EventLog` may optionally implement `FilteredTailLog` beside `EventLog` (a separate interface so `EventLog by inner` wrappers do not bypass overrides) to serve `EventLog.tailFiltered` with position-only `TailSignal.Advanced` skips for unselected aggregates while preserving sequence order, never advancing past a sequence that may still commit, and never reporting a position in the unused placeholders behind the last stream (past the partition's `head`); logs that do not implement it use `EventLog.tail` via `tailFiltered`, whereas a runtime failure in `FilteredTailLog.tail` is retried as a failed read with no fallback and no `wow.store.fallbacks` count.

Every port stands on the four rules of [`Store`](https://github.com/Ahoo-Wang/Wow/blob/main/core/spi/src/main/kotlin/me/ahoo/wow/spi/store/Store.kt); a store that is not `durable`, one in memory, is exempt:

1. A write is durable when the call returns.
2. A read sees every write that returned before it.
3. The ports of one store are one database with one point of recovery.
4. A write that threw may have been written.

The comment on `Store` names the one exception each of the first two has among Wow's own backends.

A store may hold logs, snapshots or both: an Elasticsearch store holds snapshots and never a log. Beside the stores, a `Sink` copies commits somewhere else (`SinkSpec`), a topic transport carries published streams and commands between contexts (`TopicTransportSpec`), and a query backend serves a model's queries (`QueryBackendSpec`, `EventQueryBackendSpec` and `DatasetQueryBackendSpec` in `:query-tck`).

## The provider

A backend gives the host a `StoreProvider`: the `type` a configuration names (`wow.stores.<name>.type`), what it needs from the application, whether it is available from the application's resources alone (what `wow.backend: auto` chooses by), and `open`, which returns a `Store` for one configured instance. `open` touches nothing in the database: the store opens each port on its first use, one log per context. Each `open*` returns the port with what creates its schema, `Opened.of(port, port::createSchema)` (or `Opened.of(port)` for one without), and the node creates the schemas when it starts, each once, so `wow.ddl` decides whether they are created, validated or left alone. `Ddl.creates` says whether the mode creates a missing structure, and `Ddl.checks` whether it checks the ones that are there and refuses to go on without one; under `none` both are `false`, and a structure recorded in another format is refused all the same. `EnsuredOnce` makes sure of each structure once, on its first use, however many ask at once.

The node probes each store it placed (`Store.probe`: a pooled connection's validity, a `ping`, a cluster's info) for its health: a store holding a log or a type's own snapshots decides whether the node is ready, any other only shows how it is. The host closes each store it opened once (`Store.closeStore`), whatever it opened the store for, in reverse order of opening: when it stops, once the node and the queries no longer read the store, and when its start fails after the store was opened. The resources the host gave the store are their owners' to close, not the store's, and close after it: the host declares the bean that closes the stores dependent on each resource bean it gave them (a `DataSource`, a `MongoClient`), so Spring destroys that bean first, whichever of the two it created first. One level down the rule is the same: a port that holds something of its own (a connection it keeps, say) implements `AutoCloseable`, and the store closes each such port it opened once, in reverse order of opening, before `closeStore`; a store closed opens no port.

What a store offers beyond its ports it gives as facets (`Store.facet`): its query side, `StoreQueries` (`:query`), when the backend serves the snapshot or `events` queries, and its pool, `StorePool`, when the pool says its connections. The node bounds the store's queries by its pool (a quarter of one the appends share, all of one of the queries' own) and reads the store's write pressure from it. A facet is a capability, never a way around a port.

Each query side hands out its bindings, a query backend and its storage's facts, through one shape, `QueryBindings` (`:query`): `binding(key)` for an aggregate type's snapshots or events or for a dataset, null for a key it does not serve. `CachedQueryBindings` creates each key's binding once, again when a dataset is redeclared, and drops it on `forget(key)`.

A binding's storage facts come from its `QueryStorageAdapter`. For each path of the model's `LogicalQuerySchema` its storage serves, the adapter reports the capabilities its native structures execute and where each is stored (`QueryValueBindings`), with the storage's model-wide `StorageSupport`; `QueryValueSchema.storageFamilies(capability)` says which storage families a value needs for a capability. It reports nothing it cannot run correctly: a capability it leaves out is refused at admission. The third-party store of `test/spi-consumer` reports its facts on the public vocabulary alone:

<!-- sample: test/spi-consumer/src/main/kotlin/me/ahoo/wow/consumer/AcmeQueries.kt#facts -->

```kotlin
override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts = QueryStorageFacts.build {
    logicalSchema.values.filterKeys { it.segments.isNotEmpty() }.forEach { (path, value) ->
        val stored = QueryFieldBindingTemplate.of(path, storageTypes = null)
        binding(path, QueryValueBindings.of(capabilitiesOf(value).associateWith { stored }, path, path))
    }
    storage(
        StorageSupport.of(
            aggregation = AggregationSupport.of(
                having = SupportMode.RESIDUAL,
                topN = SupportMode.RESIDUAL,
                denseFill = SupportMode.RESIDUAL,
            ),
            omitsComputedOverflow = true,
        ),
    )
}
```

`StorageSupport.of` states every capability a storage declares, each native by default but a dataset's access: its paging and aggregation (`PagingSupport.of`, `AggregationSupport.of`), a sort by two independent arrays (`parallelArraySort`), how presence operators see a stored `null` and an empty array (`absentValues`), exact array equality (`arrayEquality`), the access restriction of a dataset bound to an aggregate (`datasetAccess`, `NONE` until the storage declares it `NATIVE`), the restrictions of a dataset's governed sources by their inlined access columns (`datasetSources`, as `datasetAccess` unless the storage declares it: one that reads an aggregate's access record alone declares it `NONE`) and a sort by an array that may hold a `null` element (`nullElementSort`: a storage that indexes no `null` element declares `NONE`, and admission refuses such a sort rather than have it ordered otherwise). Wow's own backends declare theirs with it too.

An aggregate's `x-wow-index` indexes reach the snapshot queries as a `QueryIndexPlan`: the core plans the declarations once against the model's schema, refusing a key the model does not know or the storage neither matches, ranges nor sorts, and gives each key's physical field, storage types and cardinality. A store that manages indexes exposes them as `StoreQueryBindings.indexes` (`StoreQueryIndexes`, `null` when the store manages none), applies its own rules on top, such as PostgreSQL's single-valued keys or MongoDB's one multi-valued key, and keeps one contract for its indexes, which `QueryIndexManagementSpec` of the query TCK holds: each planned index has a managed name (`QueryIndexNames.managed`: a readable stem that keeps the declared name whole, then `__wq_` and the fingerprint of its definition), so a changed definition is another index built beside the one it replaces, and where a store holds one index of one specification, as MongoDB does, an index exactly as planned is the planned one whatever its name; `manage` builds what is missing or invalid, never one that is valid or whose build another session runs (that one it answers as `building`, with who builds it and how far, rather than waiting for it), and drops nothing; `inspect` answers what stands, changing nothing: what is `missing`, `invalid` or `building`, and the managed indexes the plan no longer names (`unplanned`); `dropUnplanned` drops those once the plan is valid. A store answers facts about its indexes only; `ddl` decides what it does:

<!-- sample: test/spi-consumer/src/main/kotlin/me/ahoo/wow/consumer/AcmeQueries.kt#indexes -->

```kotlin
override fun snapshots(options: StoreQueryOptions): StoreQueryBindings = object : StoreQueryBindings {
    override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> =
        QueryBackendBinding.of(storage.binding(key).backend, AcmeStorageAdapter)

    override val indexes: StoreQueryIndexes = AcmeIndexes(options.indexDdl)
}

private inner class AcmeIndexes(private val ddl: Ddl) : StoreQueryIndexes {
    override fun prepare(type: AggregateType) = Unit

    override fun manage(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        // Builds what the plan names and the store lacks, at once, under `auto`; drops nothing.
        if (!ddl.creates) return inspect(type, plan)
        val planned = namesOf(plan)
        val missing = planned - held[type].orEmpty()
        held.merge(type, planned) { current, _ -> current + planned }
        return report(type, planned, missing.toList(), missing.toList())
    }

    override fun inspect(type: AggregateType, plan: QueryIndexPlan): QueryIndexReport {
        if (!ddl.checks) return QueryIndexReport.NONE
        val planned = namesOf(plan)
        return report(type, planned, emptyList(), (planned - held[type].orEmpty()).toList())
    }

    override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan): List<String> {
        // Nothing goes while a planned index is not there: a replacement first, then what it replaces.
        if (!ddl.creates) return emptyList()
        val found = inspect(type, plan)
        if (found.missing.isNotEmpty()) return emptyList()
        held.computeIfPresent(type) { _, current -> current - found.unplanned.toSet() }
        return found.unplanned
    }

    /** What Acme holds against [planned]: Acme builds an index at once, so none is invalid or building. */
    private fun report(type: AggregateType, planned: Set<String>, created: List<String>, missing: List<String>) =
        QueryIndexReport(
            created = created,
            missing = missing,
            invalid = emptyList(),
            building = emptyList(),
            unplanned = (held[type].orEmpty() - planned).filter(QueryIndexNames::isManaged),
        )

    /** Each planned index's managed name: its fingerprint is of its keys, Acme's whole definition of an index. */
    private fun namesOf(plan: QueryIndexPlan): Set<String> = plan.indexes.mapTo(LinkedHashSet()) { index ->
        // Acme's rule on top of the plan's: an index keys one value per record.
        index.keys.forEach { key ->
            require(key.cardinality == QueryCardinality.SINGLE) {
                "Index [${index.name}] has the key [${key.field}], which holds many values."
            }
        }
        QueryIndexNames.managed("", index.name, index.keys.joinToString { it.field.path }, index.name)
    }
}
```

A provider declares every option its stores read (`StoreProvider.options`, each a `ProviderOption` built with `ProviderOption.string`, `duration`, `int`, `boolean`, `enumeration` or `map`) and reads each through it (`StoreConfig.settings.option(option)`, the `ProviderSettings` every provider's config holds), so the host binds and checks exactly those. An `enumeration` takes the constants of an enum written in lower kebab case (`wait-for`), and the configuration metadata offers them as hints. A store's own settings sit beside the host's (`wow.stores.<name>.<key>`), so no option may be named `type`, `ddl` or `query`: a provider that declares one fails at registration. An option declared with a default (a `ProviderOption.Defaulted`) reads as a value that is always there; one without may be missing, so it reads as nullable. An option of the type scope is set for every store of the type under `wow.<type>.<key>`, and each store may set it over that under `wow.stores.<name>.<key>`; one marked `perInstance()` (`ProviderOption.Scope.INSTANCE`), such as the name of a resource bean, only on a store, never under `wow.<type>`. A store setting its provider does not declare fails the start, naming the declared ones, and so does a `wow.<type>.*` key: the host learns the declared keys from the providers at startup. `StoreTck` checks that a store reads no option its provider does not declare. Wow's own backends list their keys in the host's configuration metadata; a third party may ship its own `META-INF/spring-configuration-metadata.json` so that IDEs complete them.

The host finds providers through Java's `ServiceLoader`, from the module's `META-INF/services/me.ahoo.wow.spi.store.StoreProvider`, and among the application's beans; a bean takes the place of a provider of the same type on the class path. A provider is stateless: each store instance gets its own `Store`, over the resources its configuration finds, a `DataSource` or a driver's client.

## Transport and Sink providers

A topic transport and a Sink are found the same way as stores. A `TransportProvider` (`:spi`, `me.ahoo.wow.spi.transport`) opens the broker that carries published streams, commands to other contexts and their receipts: its `open` returns a `TopicTransport`, the `TopicProducer`, `PartitionedSource` and `TopicAdmin` the node takes, and may warn about the node's owned topics (command, receipts, and published state topics) once it is ready. `TopicProducer.send` writes each message to exactly the partition it names (`TopicMessage.partition`, which Wow computes from its log), never to one the broker's client picks from the key, and fails with `TransportUnavailableException`, writing nothing, when the topic lacks that partition. `PartitionedSource.read(topic, partition, from: ReadPosition, until: Long? = null)` streams `SourceSignal` values (`SourceMessage`, `AdvancedTo`, `SourceGap`) and ends with a `SourceGapException` (`OffsetGapException`, `TruncatedPartitionException`, `RecreatedTopicException`) when continuity cannot be preserved (`OffsetGapPolicy` governs retention gaps on `ReadPosition.Resume`). A `SinkProvider` (`me.ahoo.wow.spi.sink`) opens the Sinks of one destination: `open` returns a `StreamSinks`, one `Sink` per published stream, whose subscriptions are named `<processor>.<aggregate>`. Every `Sink` a `SinkProvider` opens receives raw committed `StateEventRecord`s — `@Sensitive` and write-only values unmasked — because a Sink is treated as a store of the owner's (unlike the node's transport sink for published streams); a third-party `Sink` that writes to an outside destination publishes raw values unless it masks or strips them itself ([Where masking stops](../guide/queries#where-masking-stops)). The host finds them through `ServiceLoader`, from `META-INF/services/me.ahoo.wow.spi.transport.TransportProvider` and `META-INF/services/me.ahoo.wow.spi.sink.SinkProvider`, and among the application's beans; it builds nothing of a broker's or a warehouse's own. Wow's Kafka transport (`kafka`) and ClickHouse Sink (`clickhouse`) are providers like any other.

A provider of type `<type>` declares the options it reads (`options`, as a store provider does), and the host hands it the keys under `wow.<type>` that it declares, relative to that prefix (`bootstrap-servers`, `properties.linger.ms`); a key no provider declares fails the start. Its `available` says whether they configure it. A topic transport declares only its own options: the settings every topic transport has (`TopicTransportOptions`: `topics.prefix`, `command-intake.enabled`, `ddl`, `topics.partition-refresh-interval`) are joined to them. A node runs at most one transport and every Sink that is configured. A setting a provider refuses with an `IllegalArgumentException` fails the startup naming the key. `TopicTransportSpec` and `SinkSpec` check that a provider reads only the options it declares.

A peer discovery (`PeerDiscovery`, `me.ahoo.wow.spi.peer`), which finds the internal ports of a peer service's nodes, follows the same rule under `wow.peer.<type>`: declared options only, each read through the config (`PeerDiscoveryConfig.settings.option(option)`). Wow's `dns` discovery declares `name-template`, `namespace` and the map `namespaces`.

## The contract tests

A backend's correctness is the contract, not its own tests. The TCK holds at least one abstract spec per port, and a backend proves itself by running the specs of the ports it implements against a fresh, empty store of its own. Wow's backends are held to this before they merge, and a backend outside the repository is held to the same specs.

### Run the TCK on your backend {#run-the-tck}

1. **Add the TCK to the tests.** The three artifacts are published and versioned by the BOM: `wow-tck` holds the store, Sink and transport specs and needs no Docker; `wow-query-tck` holds the query backends' specs; `wow-tck-containers` starts the shared containers with pinned images, for a backend whose tests need one of them.

   <!-- sample: fragment -->

   ```kotlin
   dependencies {
       testImplementation(platform("me.ahoo.wow:wow-bom:<version>"))
       testImplementation("me.ahoo.wow:wow-tck")
       testImplementation("me.ahoo.wow:wow-query-tck") // when it serves queries
       testImplementation("me.ahoo.wow:wow-tck-containers") // when it runs on one of Wow's containers
       testRuntimeOnly("org.junit.platform:junit-platform-launcher")
   }

   tasks.test {
       useJUnitPlatform()
   }
   ```

   The kits bring JUnit's API, not its engine: the build runs the specs on the JUnit Platform, as above, and `./gradlew test` (or the source set that holds them) runs them.

2. **Run the whole store through `StoreTck`.** Give it the configuration of a store, and the kit opens it through your `StoreProvider` (found by `ServiceLoader` from its type, as the host finds it) and runs every port's spec against what the store opens: `EventLogSpec` when the store holds logs, `SnapshotStoreSpec` when it holds snapshots, and the control plane (timers, checkpoints, leases, the failure ledger, reservations) wherever it holds logs. A store that holds no log must refuse the log and the control plane with an `UnsupportedOperationException` that names it, and the kit checks that it does. A port the provider forgets to open, or opens wrong, fails here, where the per-port specs, fed the backend's own classes, cannot see it. Of a `durable` store the kit also holds what no one instance shows: whatever each port wrote is read back by a second store while the first is still open, and by a third once both are closed; and a structure recorded in a later format is refused, by its name, under every `ddl`, by the start or by each use of it. The kit reads the time through the store (`StoreConfig.clock`), so pass `config.clock` to every port that reads the current time. The report names the backend's class and the port, `PostgresStoreTck > EventLog > ...`.

   <!-- sample: fragment -->

   ```kotlin
   class PostgresStoreTck : StoreTck() {
       override fun config(): StoreConfig = StoreConfig.of(
           name = "tck",
           type = PostgresStoreProvider.TYPE,
           resources = StoreResources.of(mapOf("dataSource" to PostgresFixture.dataSource)),
       )

       /** It serves queries and says its pool. */
       override val facets: List<Class<*>> = listOf(StoreQueries::class.java, StorePool::class.java)

       /** PostgreSQL's jsonb refuses a NUL character. */
       override fun refused(stream: EventStreamRecord): EventStreamRecord =
           stream.withEvents(listOf(EventRecord.of("x.aggregate.Named", 1, """{"name":"a\u0000b"}""")))

       /** The table's record in `wow_format`; a partition's head and frontier read no log table. */
       override fun laterFormat(port: StorePort, type: AggregateType): LaterFormat {
           val table = tableOf(port, type)
           PostgresFixture.bumpFormat(table)
           return LaterFormat.of(table, positionsApart = port == StorePort.LOG) {
               PostgresFixture.bumpFormat(table, by = -1)
           }
       }
   }
   ```

   `facets` lists the optional facets the store must offer (`Store.facet`): its query side, `StoreQueries`, when the backend serves queries, its `StorePool` when the pool reports its connections; the kit asserts that each is there rather than skipping. Override `provider(type)` for a provider the class path does not list, and `requestKeySpansType` with `false` for a log whose request key is narrower than the aggregate type. `refused(stream)` is the log's spec's. `laterFormat(port, type)` records the structure that holds the port's data of the type in a later format, as a newer version would leave it, and answers its name and how to put it back; `null` for a store that records no format.

   The smallest complete example is `test/spi-consumer` in the Wow repository: a store written as a backend outside Wow writes one, its main code on `:spi` and `:query` alone and opting in to nothing, its provider listed in `META-INF/services/me.ahoo.wow.spi.store.StoreProvider`. It holds snapshots only (`holdsLogs = false`), so its whole store test is a configuration, a facet and two hooks it has nothing for, and the kit skips the log's specs by design:

   <!-- sample: fragment -->

   ```kotlin
   class AcmeSnapshotsStoreTck : StoreTck() {
       override fun config(): StoreConfig = StoreConfig.of(name = "tck", type = AcmeSnapshotsProvider.TYPE)

       override val facets: List<Class<*>> = listOf(StoreQueries::class.java)

       /** It holds no log, so no stream to refuse. */
       override fun refused(stream: EventStreamRecord): EventStreamRecord? = null

       /** It keeps its snapshots in the instance, so it records no format. */
       override fun laterFormat(port: StorePort, type: AggregateType): LaterFormat? = null
   }
   ```

3. **Extend the per-port specs.** Each spec is an abstract JUnit 5 class: implement its abstract members, which hand the spec a fresh store, and nothing else. Its tests are final, so a backend cannot change or switch off one of them. The specs are `@WowSpi` like the ports: a minor release may add a hook to one. The ports are `@WowSpi`, an opt-in the compiler warns about, so the test class opts in with `@OptIn(WowSpi::class)` (or the test source set does) to keep the build free of warnings. The PostgreSQL log's test is the whole of what a log needs. Every hook of `EventLogSpec` that can skip a case is abstract, so a backend answers each, `null` or `false` where it has none, and a skipped case names the hook in its reason: whether a second `createLog` of one context opens the same store as another node does (`false` skips the cases that need two nodes and runs those that spread their writers over the nodes with one), another node's log whose writes call a hook it holds them at (`holdingLog`, for the case of a writer held in flight while others commit), a stream it refuses, a type it cannot write, a log whose read after a write fails once, one whose next write lands and loses its answer (`losingAnswer`, which calls the `lost` it is given as it does), one whose next write is cut off while it runs (`disconnectingWrite`, which calls the `disconnected` it is given as it severs the connection), the removal of a committed entry from the store behind the log's back (`removeEntry`, `false` for a store the kit cannot delete from), whether a request id is found across the aggregate type or only in a partition of it, and the snapshot store its tails are read with. Its one-round-trip read of the snapshot and the tail stays optional, and so do the two waits: `tailTimeout`, how long a case waits for a tail to give what was appended (30 seconds), and `holeStallWait`, how long a missing-entry case watches a tail stay stopped at the hole (4 seconds). A backend whose tail takes longer to resolve a missing sequence raises `holeStallWait` past that time, or the case ends before the tail could have stepped over the entry:

   <!-- sample: fragment -->

   ```kotlin
   class PostgresEventLogTest : EventLogSpec() {
       override fun createLog(context: String, partitions: Int): EventLog = PostgresFixture.log(partitions, context)

       override val opensOneStorePerContext: Boolean = true

       /** The request key is `(tenant_id, request_id)` of each type table, across its partitions. */
       override val requestKeySpansType: Boolean = true

       /** Another node's log, its append statements held before they run: PostgreSQL takes the sequence in them. */
       override fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog =
           PostgresEventLog(holdingWrites(PostgresFixture.dataSource, hold), context, partitions)
               .also { it.createSchema() }

       /** Its refusal of a type is held by its own suites. */
       override fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog? = null

       // failingReadAfterWrite: a connection proxy that fails the first query after a group's statement, once.

       /** Another node's log, whose first insert commits and then fails as a cut connection does. */
       override fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog =
           PostgresEventLog(losingFirstAnswer(PostgresFixture.dataSource, lost), context, partitions)
               .also { it.createSchema() }

       /** Another node's log, whose connection is cut while its first insert runs. */
       override fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog =
           PostgresEventLog(disconnectingFirstWrite(PostgresFixture.dataSource, disconnected), context, partitions)
               .also { it.createSchema() }

       /** Deletes the entry's row, as an incomplete restore would have left it out. */
       override suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean =
           deletePostgresEntry(PostgresFixture.dataSource, entry)

       override fun createSnapshots(context: String): SnapshotStore =
           PostgresSnapshotStore(PostgresFixture.dataSource, context)

       override fun snapshotTailsOf(log: EventLog, snapshots: SnapshotStore): SnapshotTailReader =
           (log as PostgresEventLog).snapshotTailsWith(snapshots as PostgresSnapshotStore)

       /** A `\u0000` in a payload string: PostgreSQL's `jsonb` does not take it. */
       override fun refused(stream: EventStreamRecord): EventStreamRecord =
           stream.withEvents(listOf(EventRecord.of("x.aggregate.Named", 1, """{"name":"a\u0000b"}""")))
   }
   ```

4. **Give each test its own storage, or keep them apart.** The log and snapshot specs pass each test a context of its own, so a backend that keeps a table or a collection per context isolates them; the checkpoint spec uses a group per test. The timer spec calls `createStore()` more than once in one test and expects each call to give a store over the same storage: return one store, or one per call over the same database.

5. **Run them in CI.** Wow's backends run the specs in the `integrationTest` source set against `WowContainers` (`postgres`, `mongo`, `kafka`, `clickHouse`, `elasticsearch`, each started once and shared; `newPostgres()` and the others give an unstarted one). A backend with containers of its own runs them the same way.

| Spec | Artifact | Implement | Optional |
| --- | --- | --- | --- |
| `StoreTck` | `wow-tck` | `config()`: a store of the backend's type; `refused(stream)` and `laterFormat(port, type)`: `null` where the backend has none | `provider(type)`, `facets`, `requestKeySpansType` |
| `EventLogSpec` | `wow-tck` | `createLog(context, partitions)`, `opensOneStorePerContext`, `holdingLog(context, partitions, hold)`, `refused(stream)`, `unwritableType(context, partitions, unwritable)`, `failingReadAfterWrite(context, partitions)`, `losingAnswer(context, partitions, lost)`, `disconnectingWrite(context, partitions, disconnected)`, `removeEntry(log, entry)`, `requestKeySpansType`, `createSnapshots(context)`: `null` or `false` where the backend has none | `snapshotTailsOf(log, snapshots)`, `tailTimeout`, `holeStallWait` |
| `SnapshotStoreSpec` | `wow-tck` | `createStore(context)` | `removeTable(aggregate)`, `createGatedStore(context, beforeRecordWrite)`, `refusedTypeStore(context, made)`, `writeRecordField(aggregate, field, value)` with `recordField(aggregate, field)` |
| `CheckpointStoreSpec` | `wow-tck` | `createStore()` | |
| `LeaseStoreSpec` | `wow-tck` | `createStore(clock)`: the spec moves the clock | |
| `FailureLedgerSpec` | `wow-tck` | `createLedger()` | `losingAnswer(lost)` |
| `FailureLedgerContextsSpec` | `wow-tck` | `createLedger()` | |
| `FailureLedgerParkingSpec` | `wow-tck` | `createLedger()` | |
| `ReservationStoreSpec` | `wow-tck` | `createStore()` | `losingAnswer(lost)` |
| `ReservationHoldsSpec` | `wow-tck` | `createStore()`, `createLog(context, partitions)` | |
| `TimerStoreSpec` | `wow-tck` | `createStore()` | `context`, `logPartitions`, `losingAnswer(lost)` |
| `SinkSpec` | `wow-tck` | `createSink()`, `written(ref)`: the versions the destination holds | `aggregateType`, `record(ref, version)`, `visibleWithin`, `provided()` |
| `TopicTransportSpec` | `wow-tck` | `producer`, `source`, `newTopic(partitions)` | `readTimeout`, `provided()` |
| `QueryBackendSpec` | `wow-query-tck` | `store(snapshots)`, `binding(type)` | `semanticDivergences`, `matrixColumn` |
| `EventQueryBackendSpec` | `wow-query-tck` | `store(streams)`, `binding(type)` | |
| `DatasetQueryBackendSpec` | `wow-query-tck` | `createDatasetBindings()`, `createTable(table)` | `semanticDivergences`, `matrixColumn`, `storesInfiniteTimes`, `storesNonFiniteDecimals` |
| `AccessFilterSpec` | `wow-query-tck` | `store(type, records)`, `binding(type)` | `keepsUnstamped` |
| `DatasetAccessSpec` | `wow-query-tck` | `createDatasetBindings()`, `createTable(table)`, `storeAccess(…)` | |
| `DatasetAccessSourcesSpec` | `wow-query-tck` | `createDatasetBindings()`, `createTable(table)` | |
| `QueryIndexManagementSpec` | `wow-query-tck` | `queries(ddl)`, `holdBuild()`, `holdWrites()`, `interrupt(name)`, `operatorIndex()`, `indexNames()`, `identity(name)` | `sameSpecification(name)`, `heldWritesBound` |
| `RemovedSnapshotTableSpec` | `wow-query-tck` | `open(ddl)`, `openUnused()`, `structures(unused)`, `recordLater(unused)`, `remove(type)`, `record(type)`: the table's record as stored | `refusing` |

The three query specs end with the rows of the backend matrix: each a query every backend answers alike. A cell gives the row's expected answer, the same for every backend, or read from the backend's own binding or `semanticDivergences` where the answer depends on what the store says (for example, a sort no index leads is refused where the field's `SORT` binding says `indexed == false`, and a store that cannot plan a search under OR declares `SnapshotMatrixCases.SEARCH_UNDER_OR_REFUSED`). `matrixColumn` identifies Wow's own backends in `QueryBackendSpec` and `DatasetQueryBackendSpec` when checking compiled rounding declarations against the query-language reference table; a backend of yours keeps its class name as default, so those repository-only reference-table checks are skipped while every matrix row runs and must pass.

Run `StoreTck` for every store type the backend provides, and the per-port specs for what only they reach: a hook of the backend's own. Of the other specs, run those of the ports the backend implements, not all of them. Among Wow's own, the in-memory backend runs `StoreTck`, the seven store specs with `FailureLedgerContextsSpec`, `FailureLedgerParkingSpec` and `ReservationHoldsSpec`, `TopicTransportSpec` and the five query specs; PostgreSQL and MongoDB run `StoreTck`, the seven store specs with `FailureLedgerContextsSpec`, `FailureLedgerParkingSpec` and `ReservationHoldsSpec`, `QueryBackendSpec`, `EventQueryBackendSpec`, `AccessFilterSpec`, `SnapshotQueryIndexManagementSpec`, `EventQueryIndexManagementSpec` and `RemovedSnapshotTableSpec` (PostgreSQL also runs `DatasetQueryBackendSpec`); Elasticsearch runs `StoreTck`, `SnapshotStoreSpec`, `SinkSpec`, the two query specs, `AccessFilterSpec` and `RemovedSnapshotTableSpec`; Kafka runs `TopicTransportSpec`; ClickHouse runs `SinkSpec`, `DatasetQueryBackendSpec`, `DatasetAccessSpec` and `DatasetAccessSourcesSpec`.

### Capabilities and skipped tests {#capabilities}

A backend declares what it can do on the ports themselves, and the spec skips, through a JUnit assumption that names the reason, the tests of what it does not:

- **What a store holds.** `Store.holdsLogs` and `Store.holdsSnapshots`, both `true` by default, say which ports it opens. `StoreTck` skips the log's specs and the control plane of a store without logs (`Skipped: the <type> store holds no log, so no control plane either.`) and the snapshot spec of one without snapshots, and checks instead that such a store refuses what it does not hold. The `facets` the test lists are asserted, never skipped. A start refuses a type whose log store was changed after its first commit (`placeOf`) or whose fixed tenant hides commits in other tenants (`outside`), and reports recorded types the service's model does not know (`types`), by asking the stores through the facet `HeldLogs`, whose `outside` and `types` `StoreTck` checks; in 10.0 it is `@InternalWowApi`, a capability of Wow's own stores (in memory, MongoDB's and PostgreSQL's), so a store written outside Wow is not asked.
- **A store's optional capabilities.** The snapshot-tail tests read the snapshots `createSnapshots` returns with the log's tails: through `snapshotTailsOf` in `EventLogSpec`, or the store's `openSnapshotTails` under `StoreTck`, the one-round-trip read the node uses; without one, the spec reads the snapshot and the tail apart, as the node then does, and where `createSnapshots` answers `null` it skips them. `EventLog.appendsAcrossPartitions` runs the test of one `appendAll` across partitions. A log that exposes a non-null `EventLog.accessWalks` (`AccessWalks`, which extends `AccessStamps` and scopes claimed reads through `ClaimedLog`) runs the stamp, paged-aggregate and walk-claim tests. In 10.0 `EventLog.accessWalks`, `AccessWalks`, and `AccessStamps` are `@InternalWowApi`, capabilities of Wow's own logs (the in-memory log, MongoDB's and PostgreSQL's; Elasticsearch's events sink implements `AccessStamps` too), and these cases run for Wow's backends: a standalone log written outside Wow leaves `accessWalks` at its default `null`, while a Kotlin delegating wrapper (`EventLog by inner`) over one of Wow's logs forwards `inner.accessWalks` (so any wrapper that transforms or intercepts `read` or `positionOf` must implement `EventLog` explicitly rather than delegating with `by`). An events query decides by these attributes, so a node refuses to start when a type's events model is served by a store that cannot keep them current, naming the type, the store and the capability: from the type's log, a log whose `accessWalks` is `null`; from another store (an events index a Sink writes), a Sink that is not an `AccessStamps`, or a log whose `accessWalks` is `null`, since the walk pages the log. A type that declares access attributes (`@Access`) needs a log whose `accessWalks` is not `null` whatever serves its events model: without one a raised `accessRevision`, or an attribute declared later, would leave the streams written before as they are, so the node refuses to start, naming the type and the store. Only a type that declares none and whose events model no such store serves starts on another log, and its history's owner and space are then not kept current: nothing reads them. `SnapshotStore.rebuilds` (`SnapshotRebuildStore`) runs the rebuild and renewal tests for every snapshot store. `SnapshotStoreSpec`'s `removeTable` removes a table's structure under its record, as an operator would, which runs the tests of a removed table; `createGatedStore` gives a store each of whose writes to its tables' records calls a hook first, held at the driver (a command listener, a transport, a connection proxy), which runs the tests that hold two nodes' interleaving there; `writeRecordField` writes a field into a table's record as a later version would, and `recordField` reads it back, which runs the test that every write of the record keeps it.
- **A provider.** `provided()` in `SinkSpec` and `TopicTransportSpec` opens the Sink or the transport through its provider, from the options it declares, and runs the test that the provider reads only those; without it that test is skipped (`No provider opens this sink.`).
- **What a store refuses.** `refused` returns a stream the backend's storage cannot hold, such as a NUL in a PostgreSQL `jsonb` string, and the spec expects its append to be rejected (`AppendOutcome.Rejected`), its cause a `StorageRefusedException` rather than the driver's own exception, and, in an `appendAll`, to fail alone; without it the spec skips that test.
- **A type the store cannot take.** Where the store, as it now stands, cannot take an aggregate type (its table or collection missing where the schema is not made, a grant missing, keys or a format that do not match), and that is known before anything of a stream is written, each stream of that type is answered `AppendOutcome.Unwritable`, carrying the refusal, by `append` and by `appendAll`, which goes on with the other types. That holds whether the store finds it while making sure of the type or at the write itself, such as PostgreSQL refusing the statement for a privilege. A refusal that may hide a write that landed, such as a retried MongoDB insert answered `Unauthorized`, stays `AppendOutcome.Unknown`. The SPI's default `appendAll` keeps this too, so a backend that answers it from `append` need not override `appendAll`: it does so to save round trips.
- **A throw tells nothing.** An `append` or `appendAll` that throws may have written: the kernel reads it as `AppendOutcome.Unknown`, looks at the version the stream would have taken and, when that is still empty, answers `wow.command.unknown` and keeps the unique keys the command reserved. So a log says what it knows as a value: where nothing was sent, `AppendOutcome.Unwritable` with the failure, a `StorageUnavailableException` for a store it could not reach, which a caller sees as `wow.storage.unavailable`. Only a stream of another context and a broken chain, the caller's own mistakes, are thrown as `IllegalArgumentException`. `losingAnswer` gives the spec a log whose write lands and whose answer is lost: the stream must stand, and the call throw or answer `Committed` or `Unknown`. Call `lost` where the answer is lost: a log that never does fails the test. Without the hook the spec skips it.
- **A query backend's storage.** The binding's storage facts (`StorageSupport`) say which features the storage serves natively, partly or not at all, and the spec skips the tests of a feature it declares `NONE`, naming the fact and its value: `Skipped: the storage declares storage.paging.keyset = NONE (keyset pages).` The facts the specs read are keyset pages, unbounded streams, `having`, groups at the record's root over expanded elements, and distinct counts.
- **A query backend's fields.** A field's bindings say what the storage can do with it (`QueryCapability`), and the spec skips a test of a capability the field is not bound to: `Skipped: the storage binds no AGGREGATE_TEMPORAL to state.createdAt (…)`. For a sort or a `terms` group the spec does not skip: it expects admission to refuse the query with `unsupported-capability`, the answer a caller gets.
- **A known divergence.** A divergence from the filter semantics or a date bucket's rule is listed by its case id in `semanticDivergences`. Its case still runs: while it diverges, it is reported skipped with `Known divergence from the canonical semantics: <id>.` (or `the bucket rule`) rather than hidden, and once it meets the standard, it fails with `[<id>] is declared as a divergence, but it meets the standard: remove it from the list.`, so no list keeps a stale entry. One id says how a backend computes a plain field's aggregation, `decimal.plain-aggregate`: a backend that lists it computes it in doubles and is held to the doubles' answer, one that does not to the decimals'. A computed value has no id: it is a double on every backend. The query language reference says which backend lists it ([Search and expressions](../reference/query-language#search-and-expressions)), and a test holds the page to the lists.

### From the 9.x TCK {#from-9x}

9.x had message buses and dispatchers with specs of their own. V10 has no buses: subscriptions read the log, and traffic between contexts goes through the topic transport and the Sinks. A backend ported from 9.x runs these instead:

| 9.x spec | V10 |
| --- | --- |
| `MessageBusSpec`, `CommandBusSpec` | `TopicTransportSpec`, for the transport between contexts. Commands inside a service go over the cluster channel, which is not a port and has no spec |
| `DomainEventBusSpec`, `StateEventBusSpec` | Removed: subscriptions read the log, which `EventLogSpec` and `CheckpointStoreSpec` cover; between contexts, `SinkSpec` and `TopicTransportSpec` |
| `CommandGatewaySpec`, `CommandDispatcherSpec`, `ProjectionDispatcherSpec` | Removed: the gateway and the dispatchers are inside the runtime, not ports; their stores are covered by the specs above |
| `EventStoreSpec` | `EventLogSpec` |
| `SnapshotStoreSpec` | `SnapshotStoreSpec` (`createStore(context)`) |
| `PrepareKeySpec` | `ReservationStoreSpec` |
| `SnapshotQueryBackendSpec`, `EventStreamQueryBackendSpec`, `DatasetQueryBackendSpec` | `QueryBackendSpec`, `EventQueryBackendSpec`, `DatasetQueryBackendSpec` |
| `StateAggregateRepositorySpec`, `StateAggregateFactorySpec`, `SnapshotStrategySpec`, `DomainEventStreamSpec` | Removed: kernel internals, not ports |
| The Testcontainers fixtures | `wow-tck-containers` (`WowContainers`), without Redis |

`CheckpointStoreSpec`, `LeaseStoreSpec`, `FailureLedgerSpec`, `TimerStoreSpec`, `SinkSpec` and `StoreTck` are new in V10: a 9.x backend implemented none of these ports. Of 9.x's helpers, the filter semantics cases moved to `wow-query-tck`; the mock aggregates, the wire samples and the no-op query backends went with the 9.x code.

## The rules

- A backend depends on `:spi`, and on `:query` when it serves queries; it never depends on another backend or on the runtime. `:architecture` holds this, and the new module joins `ALLOWED_PROJECT_DEPENDENCIES`.
- It records the format of every structure it creates and refuses one of another format, so a node never writes a layout it does not understand. A structure it comes to read only later, such as the table of a type another node registered, is checked before its first read, under every `ddl`. It decides what a `ddl` mode does through `Ddl.creates` and `Ddl.checks`, so each mode means the same in every store; `:architecture` holds that its code names no mode otherwise.
- It is a published module: it keeps an ABI dump, a README that links to the site, and a page under Operate for its operators.
- It reports its failures as the SPI's typed exceptions, which the runtime classifies itself; a backend registers no classifier for its own stores' failures. (PostgreSQL's `JdbcFailureClassifier` classifies only the raw JDBC connection failures an application's own handlers meet.) A store or a broker it cannot reach is a `StorageUnavailableException` or a `TransportUnavailableException`, systemic: a subscription pauses and retries, and parks nothing. A value it refuses for good is a `StorageRefusedException` or a `TransportRefusedException`, on which the aggregate parks at once. A statement it stops at the caller's timeout is a `StorageTimeoutException`, which the query core answers as `wow.query.timeout`. Any other failure stays the driver's own exception.

The PostgreSQL backend, `backends/postgres`, is the reference to read alongside its tests.
