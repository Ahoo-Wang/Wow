/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.spring.boot.query

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.http.ops.QueryIndexDrop
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.engine.ManifestStateSchemas
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.store.QueryIndexBuild
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryBindings
import me.ahoo.wow.query.store.StoreQueryIndexes
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.store.StoreTypes
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.HostQueryFixtures.ACCOUNT
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.store.MemoryStore
import me.ahoo.wow.spring.boot.store.StoreProperties
import me.ahoo.wow.spring.boot.store.storeDdlKey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.ObjectProvider
import java.time.Duration

/** The query plane's settings and the indexes and schemas it prepares for the stores before the host starts. */
class HostQueryIndexesTest {
    @Test
    fun `the properties should default to the query engine's defaults`() {
        val properties = QueryProperties()
        val policy = properties.entryPolicy()
        policy.http.maxListSize.assert().isEqualTo(QueryBudget.HTTP_DEFAULT.maxListSize)
        policy.http.countLimit.assert().isEqualTo(QueryBudget.DEFAULT_COUNT_LIMIT)
        policy.http.allowExactCount.assert().isFalse()
        policy.inProcessTimeout.assert().isEqualTo(QueryBudget.DEFAULT_TIMEOUT)
        properties.sensitivity.policy().displayComparable.assert().isFalse()
        properties.sensitivity.policy().displayAggregationFilterable.assert().isFalse()
        properties.sensitivity.displayComparable = true
        properties.sensitivity.displayAggregationFilterable = true
        properties.sensitivity.policy().assert().isEqualTo(
            me.ahoo.wow.query.schema.QuerySensitivityPolicy(
                displayComparable = true,
                displayAggregationFilterable = true,
            ),
        )
        // Unset: on wherever the store is in memory.
        properties.memory.enabled.assert().isTrue()
        properties.budgets.http.defaultListSize.assert().isEqualTo(HttpQueries.DEFAULT_LIST_SIZE)
        policy.inProcess!!.maxListSize.assert().isEqualTo(QueryBudget.IN_PROCESS_DEFAULT.maxListSize)
        policy.inProcess!!.label.assert().isEqualTo(QueryBudget.IN_PROCESS_LABEL)
        properties.budgets.inProcess.defaultListSize.assert().isEqualTo(HttpQueries.DEFAULT_LIST_SIZE)
        properties.unboundedTimeout = Duration.ZERO
        properties.entryPolicy().inProcessTimeout.assert().isNull()
    }

    @Test
    fun `an events backend should expose routes and index capability only for stores that manage them`() {
        val other = AggregateType(BANK, "other")
        EventQueryBackend.NONE.routeOf(ACCOUNT).assert().isNull()
        EventQueryBackend.NONE.storeOf(ACCOUNT).assert().isNull()
        val prepared = ArrayList<AggregateType>()
        val created = report(created = listOf("access_owner"))
        val indexed = object : StoreQueryBindings {
            override fun binding(key: AggregateType) = null
            override val indexes: StoreQueryIndexes = indexCap(
                prepare = { prepared += it },
                manage = { _, _ -> created },
            )
        }
        val unindexed = StoreQueryBindings { null }
        val backend = EventQueryBackend.routing { type ->
            when (type) {
                ACCOUNT -> StoreQueryRoute("pg", indexed, Ddl.AUTO)
                other -> StoreQueryRoute("search", unindexed, Ddl.AUTO)
                else -> null
            }
        }
        val accountRoute = checkNotNull(backend.routeOf(ACCOUNT))
        accountRoute.buildsIndexes.assert().isTrue()
        backend.storeOf(ACCOUNT).assert().isEqualTo("pg")
        val otherRoute = checkNotNull(backend.routeOf(other))
        otherRoute.buildsIndexes.assert().isFalse()
        otherRoute.queries.indexes.assert().isNull()
        backend.storeOf(other).assert().isEqualTo("search")
        val plan = QueryIndexPlan.of(runBlocking { catalogSchema() }, emptyList())
        checkNotNull(accountRoute.queries.indexes).apply {
            prepare(ACCOUNT)
            manage(ACCOUNT, plan).assert().isEqualTo(created)
        }
        prepared.assert().containsExactly(ACCOUNT)
    }

    @Test
    fun `a backend without host routes should report no route and manage no indexes`() {
        SnapshotQueryBackend.NONE.routeOf(ACCOUNT).assert().isNull()
        SnapshotQueryBackend.NONE.serves(ACCOUNT).assert().isFalse()
        val applicationOwned = SnapshotQueryBackend(InMemoryQueryStorage())
        applicationOwned.routeOf(ACCOUNT).assert().isNull()
        applicationOwned.serves(ACCOUNT).assert().isTrue()
        lifecycle(applicationOwned).manages.assert().isFalse()
    }

    private val account = AggregateManifest("account", state = StateManifest("#/\$defs/Account"))
    private val manifest = Manifest(contexts = listOf(ContextManifest(BANK, aggregates = listOf(account))))
    private val catalog = QuerySchemaCatalog(QueryBackendStorages(InMemoryQueryStorage()))

    /** The rounds of the workers the lifecycles launched, which a test runs one by one. */
    private val rounds = mutableListOf<suspend () -> Boolean>()
    private val launch: (String, suspend () -> Boolean) -> Job = { loop, round ->
        loop.assert().isEqualTo("query indexes")
        rounds += round
        Job()
    }

    private fun lifecycle(backend: SnapshotQueryBackend, ddlKeyOf: (String) -> String = { "wow.ddl" }) =
        QueryIndexesLifecycle(
            manifest,
            listOf(ACCOUNT),
            backend,
            catalog,
            EventQueryBackend.NONE,
            emptyList(),
            launch,
            ddlKeyOf
        )

    @Test
    fun `an index that validate finds missing or invalid should refuse the start, naming the store's ddl`() {
        fun backend(report: QueryIndexReport) = routedSnapshots(
            indexCap(manage = { _, _ -> report }),
            store = "reads",
            ddl = Ddl.VALIDATE,
        )
        val validated = report(missing = listOf("ix_a"), invalid = listOf("ix_b"))
        val refused = assertThrows<WowConfigurationException> {
            lifecycle(backend(validated)) { "wow.stores.$it.ddl" }.start()
        }
        refused.key.assert().isEqualTo("wow.stores.reads.ddl")
        refused.message.assert().contains("ix_a", "ix_b", "$ACCOUNT")
        val unnamed = assertThrows<WowConfigurationException> { lifecycle(backend(validated)).start() }
        unnamed.key.assert().isEqualTo("wow.ddl")
        // Under validate nothing is built, dropped, or made a part of the readiness.
        lifecycle(backend(report())).apply {
            start()
            manages.assert().isFalse()
            drop(ACCOUNT).assert().isNull()
        }
        rounds.assert().isEmpty()
    }

    @Test
    fun `a dotted store's ddl key is bracketed by QueryAutoConfiguration (#9184)`() {
        val dottedWow = WowProperties().apply {
            stores["main.store"] = StoreProperties().apply { ddl = Ddl.VALIDATE }
            stores["reads"] = StoreProperties().apply { ddl = Ddl.VALIDATE }
            stores["plain"] = StoreProperties()
        }
        storeDdlKey(dottedWow, "main.store").assert().isEqualTo("wow.stores.[main.store].ddl")
        storeDdlKey(dottedWow, "reads").assert().isEqualTo("wow.stores.reads.ddl")
        storeDdlKey(dottedWow, "plain").assert().isEqualTo("wow.ddl")
        storeDdlKey(dottedWow, null).assert().isEqualTo("wow.ddl")
        storeDdlKey(null, "main.store").assert().isEqualTo("wow.ddl")
        val node = mockk<ServiceNode>(relaxed = true) {
            every { contexts } returns mapOf(BANK to mockk(relaxed = true))
        }
        val wowProvider = mockk<ObjectProvider<WowProperties>> {
            every { ifAvailable } returns dottedWow
        }
        val dottedBackend = routedSnapshots(
            indexCap(manage = { _, _ -> report(missing = listOf("ix_a"), invalid = listOf("ix_b")) }),
            store = "main.store",
            ddl = Ddl.VALIDATE,
        )
        val queriedManifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    BANK,
                    aggregates = listOf(
                        AggregateManifest(
                            "account",
                            state = StateManifest("#/\$defs/Account"),
                            queries = listOf(QueryManifest(model = "snapshot")),
                        ),
                    ),
                ),
            ),
        )
        val autoConfigured = QueryAutoConfiguration.NodeQueries().wowQueryIndexesLifecycle(
            queriedManifest,
            node,
            wowProvider,
            dottedBackend,
            EventQueryBackend.NONE,
            catalog,
        )
        assertThrows<WowConfigurationException> { autoConfigured.start() }
            .key.assert().isEqualTo("wow.stores.[main.store].ddl")
    }

    @Test
    fun `under auto the start builds nothing, and one worker builds until every planned index stands`() {
        val build = QueryIndexBuild("ix_a", "pid 7", "building index", 1, 4)
        val calls = mutableListOf<String>()
        var built = 0
        val backend = routedSnapshots(
            indexCap(
                manage = { _, _ ->
                    calls += "manage"
                    when (++built) {
                        // Another node builds ix_a; ix_b, beside it, is left missing.
                        1 -> report(missing = listOf("ix_b"), building = listOf(build))
                        2 -> report(building = listOf(build))
                        else -> report(created = listOf("ix_b"), missing = listOf("ix_b"))
                    }
                },
                inspect = { _, _ -> report(missing = listOf("ix_a", "ix_b")).also { calls += "inspect" } },
            ),
        )
        lifecycle(backend).apply {
            manages.assert().isTrue()
            start()
            isRunning.assert().isTrue()
            // The start only read what stands: not ready, the worker launched.
            calls.assert().containsExactly("inspect")
            readiness().status.assert().isEqualTo(HealthStatus.DOWN)
            readiness().details["$ACCOUNT"].toString().assert().contains("ix_a", "ix_b")
            val round = rounds.single()
            runBlocking { round() }.assert().isTrue()
            readiness().details["$ACCOUNT"].toString().assert().contains("pid 7", "building index")
            runBlocking { round() }.assert().isTrue()
            // Done: the worker ends, and the node is ready as far as its indexes go.
            runBlocking { round() }.assert().isFalse()
            readiness().status.assert().isEqualTo(HealthStatus.UP)
            reports.getValue(ACCOUNT).assert().isEqualTo(report(created = listOf("ix_b"), missing = listOf("ix_b")))
        }
        calls.assert().containsExactly("inspect", "manage", "manage", "manage")
    }

    @Test
    fun `a refused build keeps the node not ready with its reason, and is asked again until it stands`() {
        var asked = 0
        val backend = routedSnapshots(
            indexCap(
                manage = { _, _ ->
                    if (++asked < 3) error("MongoDB refuses the query index ix_a: it holds ops_a; drop ops_a.")
                    report(created = listOf("ix_a"), missing = listOf("ix_a"))
                },
                inspect = { _, _ -> report(missing = listOf("ix_a")) },
            ),
        )
        lifecycle(backend).apply {
            start()
            val round = rounds.single()
            runBlocking { round() }.assert().isTrue()
            readiness().status.assert().isEqualTo(HealthStatus.DOWN)
            val detail = readiness().details["$ACCOUNT"].toString()
            detail.assert().contains("IllegalStateException")
            detail.assert().doesNotContain("drop ops_a")
            runBlocking { round() }.assert().isTrue()
            runBlocking { round() }.assert().isFalse()
            readiness().status.assert().isEqualTo(HealthStatus.UP)
            readiness().details["$ACCOUNT"].assert().isNull()
        }
    }

    @Test
    fun `a drop judges by what it reads, so a store repaired after a refused build drops before the worker asks again`() {
        var repaired = false
        val dropped = mutableListOf<String>()
        val backend = routedSnapshots(
            indexCap(
                manage = { _, _ -> error("MongoDB refuses the query index ix_a: it holds ops_a; drop ops_a.") },
                inspect = { _, _ ->
                    if (repaired) {
                        report(unplanned = listOf("ix_old").filterNot { it in dropped })
                    } else {
                        report(missing = listOf("ix_a"), unplanned = listOf("ix_old"))
                    }
                },
                drop = { _, _ -> listOf("ix_old").also { dropped += it } },
            ),
        )
        lifecycle(backend).apply {
            start()
            runBlocking { rounds.single()() }.assert().isTrue()
            val detail = readiness().details["$ACCOUNT"].toString()
            detail.assert().contains("IllegalStateException")
            detail.assert().doesNotContain("drop ops_a")
            // The operator repairs the store; the worker's next round has not run, so its refusal is still kept.
            repaired = true
            (drop(ACCOUNT) as QueryIndexDrop.Dropped).names.assert().containsExactly("ix_old")
            dropped.assert().containsExactly("ix_old")
        }
    }

    @Test
    fun `an unplanned index never makes the node not ready, and the drop takes it only once the plan stands`() {
        var stands = false
        val dropped = mutableListOf<String>()
        val backend = routedSnapshots(
            indexCap(
                manage = { _, _ -> report() },
                inspect = { _, _ ->
                    if (stands) {
                        report(unplanned = listOf("ix_old").filterNot { it in dropped })
                    } else {
                        report(missing = listOf("ix_a"), unplanned = listOf("ix_old"))
                    }
                },
                drop = { _, _ -> listOf("ix_old").also { dropped += it } },
            ),
        )
        lifecycle(backend).apply {
            start()
            // Not settled: nothing dropped, and the refusal names what is missing.
            val unsettled = drop(ACCOUNT) as QueryIndexDrop.Unsettled
            unsettled.missing.assert().containsExactly("ix_a")
            dropped.assert().isEmpty()
            stands = true
            // Standing, its unplanned index is no reason to be not ready, only counted.
            drop(AggregateType(BANK, "ledger")).assert().isNull()
            runBlocking { rounds.single()() }.assert().isFalse()
            readiness().status.assert().isEqualTo(HealthStatus.UP)
            (drop(ACCOUNT) as QueryIndexDrop.Dropped).names.assert().containsExactly("ix_old")
            readiness().details["unplanned"].assert().isEqualTo(0)
        }
    }

    @Test
    fun `the drop and the readiness part are the host's only where it builds indexes under auto`() {
        fun backend(ddl: Ddl) = routedSnapshots(indexCap(), ddl = ddl)
        val queries = QueryAutoConfiguration.NodeQueries()
        listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            queries.wowQueryIndexDrops(lifecycle(backend(ddl))).assert().describedAs("$ddl").isNull()
            queries.wowQueryIndexesReadiness(lifecycle(backend(ddl))).assert().describedAs("$ddl").isNull()
        }
        val auto = lifecycle(backend(Ddl.AUTO)).apply { start() }
        queries.wowQueryIndexDrops(auto)!!.drop(ACCOUNT).assert().isInstanceOf(QueryIndexDrop.Dropped::class.java)
        queries.wowQueryIndexesReadiness(auto)!!.health().status.assert().isEqualTo(HealthStatus.UP)
        // A store without index management builds nothing under auto either.
        val unindexed = lifecycle(routedSnapshots(indexes = null, ddl = Ddl.AUTO))
        unindexed.manages.assert().isFalse()
        queries.wowQueryIndexDrops(unindexed).assert().isNull()
        queries.wowQueryIndexesReadiness(unindexed).assert().isNull()
        // An application's own backend manages its own indexes: nothing of the host's.
        lifecycle(SnapshotQueryBackend(InMemoryQueryStorage())).manages.assert().isFalse()
    }

    @Test
    fun `a node mixing an indexed store with an unindexed store manages and drops only the indexed one`() {
        val ledger = AggregateType(BANK, "ledger")
        val mixedManifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    BANK,
                    aggregates = listOf(
                        account,
                        AggregateManifest("ledger", state = StateManifest("#/\$defs/Account")),
                    ),
                ),
            ),
        )
        val storage = InMemoryQueryStorage()
        val indexedRoute = StoreQueryRoute(
            "pg",
            object : StoreQueryBindings {
                override fun binding(key: AggregateType) = storage.binding(key)
                override val indexes: StoreQueryIndexes = indexCap()
            },
            Ddl.AUTO,
        )
        val unindexedRoute = StoreQueryRoute("memory", StoreQueryBindings { storage.binding(it) }, Ddl.AUTO)
        val backend = SnapshotQueryBackend.routing(listOf(ACCOUNT, ledger)) { type ->
            if (type == ACCOUNT) indexedRoute else unindexedRoute
        }
        val mixed = QueryIndexesLifecycle(
            mixedManifest,
            listOf(ACCOUNT, ledger),
            backend,
            catalog,
            EventQueryBackend.NONE,
            emptyList(),
            launch,
        )
        mixed.manages.assert().isTrue()
        mixed.start()
        mixed.reports.keys.assert().containsExactly(ACCOUNT)
        mixed.drop(ACCOUNT).assert().isInstanceOf(QueryIndexDrop.Dropped::class.java)
        mixed.drop(ledger).assert().isNull()
    }

    @Test
    fun `an unindexed snapshot store paired with an indexed event log still manages and drops the log's indexes`() {
        val steps = mutableListOf<String>()
        var built = false
        val dropped = mutableListOf<String>()
        val eventStorage = InMemoryEventQueryStorage.of(InMemoryEventLog(1))
        val eventBindings = object : StoreQueryBindings {
            override fun binding(key: AggregateType) = eventStorage.binding(key)

            override val indexes: StoreQueryIndexes = indexCap(
                prepare = { steps += "prepare $it" },
                manage = { type, _ ->
                    steps += "manage $type"
                    built = true
                    report(created = listOf("ix_owner"), missing = listOf("ix_owner"), unplanned = listOf("ix_old_log"))
                },
                inspect = { type, _ ->
                    steps += "inspect $type"
                    if (built) {
                        report(unplanned = listOf("ix_old_log").filterNot { it in dropped })
                    } else {
                        report(missing = listOf("ix_owner"), unplanned = listOf("ix_old_log"))
                    }
                },
                drop = { _, _ -> listOf("ix_old_log").also { dropped += it } },
            )
        }
        val eventBackend = EventQueryBackend.routing { StoreQueryRoute("pg", eventBindings, Ddl.AUTO) }
        val eventCatalog = QuerySchemaCatalog(
            QueryBackendStorages(InMemoryQueryStorage(), events = eventBackend.bindings),
        )
        val lifecycle = QueryIndexesLifecycle(
            manifest,
            listOf(ACCOUNT),
            routedSnapshots(indexes = null, store = "memory", ddl = Ddl.AUTO),
            eventCatalog,
            eventBackend,
            listOf(ACCOUNT),
            launch,
        )
        val queries = QueryAutoConfiguration.NodeQueries()
        lifecycle.manages.assert().isTrue()
        queries.wowQueryIndexDrops(lifecycle).assert().isNotNull()
        queries.wowQueryIndexesReadiness(lifecycle).assert().isNotNull()
        lifecycle.start()
        steps.assert().containsExactly("prepare $ACCOUNT", "inspect $ACCOUNT")
        lifecycle.reports.assert().isEmpty()
        lifecycle.eventReports.keys.assert().containsExactly(ACCOUNT)
        lifecycle.readiness().status.assert().isEqualTo(HealthStatus.DOWN)
        runBlocking { rounds.single()() }.assert().isFalse()
        lifecycle.readiness().status.assert().isEqualTo(HealthStatus.UP)
        (lifecycle.drop(ACCOUNT) as QueryIndexDrop.Dropped).names.assert().containsExactly("ix_old_log")
        dropped.assert().containsExactly("ix_old_log")
    }

    @Test
    fun `a node whose indexes all stand launches no worker, and a stop ends the one it launched`() {
        val backend = routedSnapshots(indexCap())
        lifecycle(backend).apply {
            start()
            readiness().status.assert().isEqualTo(HealthStatus.UP)
        }
        rounds.assert().isEmpty()
        val job = Job()
        val waiting = routedSnapshots(indexCap(inspect = { _, _ -> report(missing = listOf("ix_a")) }))
        QueryIndexesLifecycle(
            manifest,
            listOf(ACCOUNT),
            waiting,
            catalog,
            EventQueryBackend.NONE,
            emptyList(),
            { _, _ -> job }
        )
            .apply {
                start()
                stop()
                isRunning.assert().isFalse()
            }
        job.isCancelled.assert().isTrue()
    }

    @Test
    fun `a store in memory exposes no index capability`() {
        val store = MemoryStore(StoreConfig("memory", StoreTypes.MEMORY), queries = InMemoryQueryStorage())
        val queries = checkNotNull(store.facet<StoreQueries>())
        checkNotNull(queries.snapshots(StoreQueryOptions.DEFAULT)).indexes.assert().isNull()
        checkNotNull(queries.events(StoreQueryOptions.DEFAULT)).indexes.assert().isNull()
    }

    @Test
    fun `a state holding a sealed value should start, its discriminator indexed`() {
        // Each subtype as the Manifest writes it: its own properties, then its discriminator's value.
        fun subtype(name: String, extra: Map<String, Any?>) = mapOf(
            "allOf" to listOf(
                mapOf("type" to "object", "properties" to mapOf("type" to mapOf("type" to "string")) + extra),
                mapOf("type" to "object", "properties" to mapOf("type" to mapOf("const" to name))),
            ),
        )
        val holder = mapOf("oneOf" to listOf(mapOf("\$ref" to "#/\$defs/Rack"), mapOf("\$ref" to "#/\$defs/Crate")))
        val account = AggregateManifest("account", state = StateManifest("#/\$defs/Account"))
        val manifest = Manifest(
            contexts = listOf(ContextManifest(BANK, aggregates = listOf(account))),
            defs = mapOf(
                "Account" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("holder" to holder),
                    "x-wow-index" to listOf(mapOf("name" to "ix_holder_type", "keys" to listOf("state.holder.type"))),
                ),
                "Rack" to subtype("Rack", mapOf("levels" to mapOf("type" to "integer"))),
                "Crate" to subtype("Crate", mapOf("lidded" to mapOf("type" to "boolean"))),
            ),
        )
        val catalog = QuerySchemaCatalog(
            QueryBackendStorages(InMemoryQueryStorage()),
            QueryModelCompiler.of(listOf(ManifestStateSchemas(manifest))),
        )
        val plans = mutableListOf<QueryIndexPlan>()
        val backend = routedSnapshots(indexCap(inspect = { _, plan -> report().also { plans += plan } }))
        QueryIndexesLifecycle(
            manifest,
            listOf(ACCOUNT),
            backend,
            catalog,
            EventQueryBackend.NONE,
            emptyList(),
            launch
        ).apply {
            start()
            isRunning.assert().isTrue()
        }
        plans.single().indexes.single().keys.single().field.assert().isEqualTo(QueryField("state.holder.type"))
    }

    @Test
    fun `an aggregate's storage should be prepared before its indexes are managed`() {
        // Finding F16: a node's index step on a table runs after its own schema step of the table.
        val account = AggregateManifest("account", state = StateManifest("#/\$defs/Account"))
        val manifest = Manifest(contexts = listOf(ContextManifest(BANK, aggregates = listOf(account))))
        val catalog = QuerySchemaCatalog(QueryBackendStorages(InMemoryQueryStorage()))
        val steps = mutableListOf<String>()
        val backend = routedSnapshots(
            indexCap(
                prepare = { steps += "prepare $it" },
                inspect = { type, _ -> report().also { steps += "indexes $type" } },
            ),
        )
        lifecycle(backend).start()
        steps.assert().containsExactly("prepare $ACCOUNT", "indexes $ACCOUNT")
    }

    @Test
    fun `a date-string index key on a store without index management still refuses startup`() {
        val dated = AggregateManifest("account", state = StateManifest("#/\$defs/Account"))
        val datedManifest = Manifest(
            contexts = listOf(ContextManifest(BANK, aggregates = listOf(dated))),
            defs = mapOf(
                "Account" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "createdAt" to mapOf("type" to "string", "format" to "date-time"),
                    ),
                    "x-wow-index" to listOf(mapOf("name" to "ix_created", "keys" to listOf("state.createdAt"))),
                ),
            ),
        )
        val datedCatalog = QuerySchemaCatalog(
            QueryBackendStorages(InMemoryQueryStorage()),
            QueryModelCompiler.of(listOf(ManifestStateSchemas(datedManifest))),
        )
        val routed = routedSnapshots(indexes = null, store = "memory")
        assertThrows<IllegalArgumentException> {
            QueryIndexesLifecycle(
                datedManifest,
                listOf(ACCOUNT),
                routed,
                datedCatalog,
                EventQueryBackend.NONE,
                emptyList(),
                launch,
            ).start()
        }.message.assert().contains("state.createdAt")
    }

    @Test
    fun `the Manifest's state schemas should declare the aggregates that carry one, no other`() {
        fun manifest(defs: Map<String, Any?>) = Manifest(
            contexts = listOf(
                ContextManifest(
                    BANK,
                    aggregates = listOf(AggregateManifest("account", state = StateManifest("#/\$defs/Account"))),
                ),
            ),
            defs = defs,
        )
        val context = QuerySchemaContext(QueryModelRef.Snapshot(ACCOUNT))
        val declared = ManifestStateSchemas(
            manifest(
                mapOf(
                    "Account" to mapOf("type" to "object", "properties" to mapOf("owner" to mapOf("type" to "string")))
                )
            ),
        )
        declared.declares(ACCOUNT).assert().isTrue()
        runBlocking { declared.load(context) }.assert().hasSize(1)
        val undeclared = ManifestStateSchemas(manifest(emptyMap()))
        undeclared.declares(ACCOUNT).assert().isFalse()
        undeclared.declares(AggregateType(BANK, "other")).assert().isFalse()
        runBlocking { undeclared.load(context) }.assert().isEmpty()
        runBlocking { undeclared.load(context) }.assert().isEmpty()
    }

    private fun indexCap(
        prepare: (AggregateType) -> Unit = {},
        manage: (AggregateType, QueryIndexPlan) -> QueryIndexReport = { _, _ -> report() },
        inspect: (AggregateType, QueryIndexPlan) -> QueryIndexReport = { _, _ -> report() },
        drop: (AggregateType, QueryIndexPlan) -> List<String> = { _, _ -> emptyList() },
    ): StoreQueryIndexes = object : StoreQueryIndexes {
        override fun prepare(type: AggregateType) = prepare(type)

        override fun manage(type: AggregateType, plan: QueryIndexPlan) = manage(type, plan)

        override fun inspect(type: AggregateType, plan: QueryIndexPlan) = inspect(type, plan)

        override fun dropUnplanned(type: AggregateType, plan: QueryIndexPlan) = drop(type, plan)
    }

    private fun routedSnapshots(
        indexes: StoreQueryIndexes?,
        store: String = "main",
        ddl: Ddl = Ddl.AUTO,
        types: List<AggregateType> = listOf(ACCOUNT),
    ): SnapshotQueryBackend {
        val storage = InMemoryQueryStorage()
        val queries = object : StoreQueryBindings {
            override fun binding(key: AggregateType) = storage.binding(key)

            override val indexes: StoreQueryIndexes? = indexes
        }
        val route = StoreQueryRoute(store, queries, ddl)
        return SnapshotQueryBackend.routing(types) { route }
    }

    private suspend fun catalogSchema() =
        QuerySchemaCatalog(QueryBackendStorages(InMemoryQueryStorage())).schema(QueryModelRef.Snapshot(ACCOUNT))

    private fun report(
        created: List<String> = emptyList(),
        missing: List<String> = emptyList(),
        invalid: List<String> = emptyList(),
        building: List<QueryIndexBuild> = emptyList(),
        unplanned: List<String> = emptyList(),
    ) = QueryIndexReport(created, missing, invalid, building, unplanned)
}
