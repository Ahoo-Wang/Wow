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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CountResult
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.CachedQueryBindings
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** How the datasets, their catalog, gateways and bindings follow a change: listeners, recompiling, unavailable datasets, storages. */
internal class DatasetChangesTest : DatasetQueryGatewayFixtures() {
    @Test
    fun `datasets change in place, every listener validating before any applies`() {
        val datasets = QueryDatasets()
        val seen = mutableListOf<String>()
        datasets.listen(
            object : QueryDatasetListener {
                override fun validate(change: QueryDatasetChange) {
                    require(change.dataset.title != "refused") { "refused" }
                    seen += "validate ${change::class.simpleName}"
                }

                override fun apply(change: QueryDatasetChange) {
                    seen += "apply ${change::class.simpleName}"
                }
            },
        )
        datasets.add(orders)
        assertThrows<IllegalArgumentException> { datasets.add(orders) }
        datasets.replace(orders.with(title = "Orders"))
        datasets[orders.name]!!.title.assert().isEqualTo("Orders")
        assertThrows<IllegalArgumentException> { datasets.replace(orders.with(title = "refused")) }
        datasets[orders.name]!!.title.assert().isEqualTo("Orders")
        assertThrows<IllegalArgumentException> { datasets.replace(orders.with(name = OTHER)) }
        datasets.put(orders.with(title = "Put"))
        datasets[orders.name]!!.title.assert().isEqualTo("Put")
        datasets.remove(orders.name).assert().isTrue()
        datasets.remove(orders.name).assert().isFalse()
        datasets.all.assert().isEmpty()
        datasets.put(orders)
        seen.assert().containsExactly(
            "validate Added",
            "apply Added",
            "validate Replaced",
            "apply Replaced",
            "validate Replaced",
            "apply Replaced",
            "validate Removed",
            "apply Removed",
            "validate Added",
            "apply Added",
        )
        val ignoring = object : QueryDatasetListener {
            override fun apply(change: QueryDatasetChange) = Unit
        }
        ignoring.validate(QueryDatasetChange.Removed(orders))
        assertThrows<IllegalStateException> { QueryDatasets.NONE.add(orders) }
        assertThrows<IllegalStateException> { QueryDatasets.NONE.listen(ignoring) }
    }

    @Test
    fun `the catalog recompiles a dataset that changes and refuses one that takes an aggregate's name`() = runTest {
        val datasets = QueryDatasets(listOf(orders))
        val otherAggregate = AggregateType(OTHER.context, OTHER.name)
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(
                datasetBindings = { QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(it.name)), ADAPTER) },
                datasets = datasets
            ),
            compiler = QueryModelCompiler.of(datasets = datasets),
            aggregates = listOf(otherAggregate),
            datasets = datasets,
        )
        catalog.schema(QueryModelRef.Dataset(orders.name)).field(QueryField("city")).assert().isNotNull()
        val renamed = QueryDataset.of(orders.name) {
            tenant("tenant_id")
            field("tenant_id") {
                types(QueryValueType.STRING)
                nullable(false)
            }
            field("region") {
                types(QueryValueType.STRING)
                nullable(false)
            }
        }
        datasets.replace(renamed)
        val schema = catalog.schema(QueryModelRef.Dataset(orders.name))
        schema.field(QueryField("region")).assert().isNotNull()
        schema.field(QueryField("city")).assert().isNull()
        catalog.schema(QueryModelRef.Dataset(orders.name)).assert().isSameAs(schema)
        assertThrows<IllegalArgumentException> { datasets.add(orders.with(name = OTHER)) }
            .message.assert().contains("aggregate")
        datasets[OTHER].assert().isNull()
        datasets.remove(orders.name)
        assertThrows<QuerySchemaUnavailableException> { catalog.schema(QueryModelRef.Dataset(orders.name)) }
    }

    @Test
    fun `a dataset never takes the name of an aggregate of its context`() {
        assertThrows<IllegalArgumentException> {
            QuerySchemaCatalog(
                aggregates = listOf(AggregateType(orders.name.context, orders.name.name)),
                datasets = QueryDatasets(listOf(orders)),
            )
        }
    }

    @Test
    fun `gateways follow the datasets, and cached bindings rebind a changed dataset`() = runTest {
        val datasets = QueryDatasets()
        val created = mutableListOf<QueryDataset>()
        val factory = object : CachedQueryBindings<QueryDataset>(QueryDataset::name) {
            override fun createBinding(key: QueryDataset): QueryBackendBinding<RecordingBackend>? {
                if (key.title == "unservable") return null
                created += key
                return QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(key.name)), ADAPTER)
            }
        }
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = factory, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(datasets, catalog, factory)
        datasets.add(orders)
        val first = gateways[orders.name]!!
        datasets.replace(orders.with(title = "Orders"))
        gateways[orders.name].assert().isNotSameAs(first)
        gateways[orders.name]!!.dataset.title.assert().isEqualTo("Orders")
        factory.binding(orders.with(title = "Orders"))
        created.size.assert().isEqualTo(2)
        factory.forget(orders.with(title = "Orders"))
        factory.binding(orders.with(title = "Orders"))
        created.size.assert().isEqualTo(3)
        assertThrows<IllegalArgumentException> {
            datasets.add(orders.with(name = OTHER, title = "unservable"))
        }
        gateways[OTHER].assert().isNull()
        datasets.remove(orders.name)
        gateways.all.assert().isEmpty()
        DatasetQueryGateways.of(QueryDatasets.NONE, catalog, factory).all.assert().isEmpty()
        DatasetQueryGateways.NONE.all.assert().isEmpty()
        assertThrows<IllegalArgumentException> { DatasetQueryGateways(listOf(gateway(), gateway())) }
    }

    @Test
    fun `failed gateway replacement evicts the previous gateway instead of leaving stale policies serving (#9821)`() {
        val datasets = QueryDatasets(listOf(orders))
        val factory = QueryBindings<QueryDataset> { dataset ->
            QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(dataset.name)), ADAPTER)
        }
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = factory, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        var failBuild: (() -> Throwable)? = null
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            factory,
            bulkhead = {
                failBuild?.let { throw it() }
                null
            },
        )
        gateways[orders.name].assert().isNotNull()

        failBuild = { IllegalStateException("gateway build failed") }
        datasets.replace(orders.with(title = "broken"))
        // Even though QueryDatasets logs and absorbs commit-phase errors, the stale gateway must be evicted.
        gateways[orders.name].assert().isNull()

        failBuild = null
        datasets.replace(orders.with(title = "recovered"))
        gateways[orders.name]!!.dataset.title.assert().isEqualTo("recovered")

        // Non-fatal Errors isolated by commitPrepared must also evict the stale gateway (#9821).
        failBuild = { NotImplementedError("gateway build error") }
        datasets.replace(orders.with(title = "broken-error"))
        gateways[orders.name].assert().isNull()

        failBuild = null
        datasets.replace(orders.with(title = "recovered-again"))
        gateways[orders.name]!!.dataset.title.assert().isEqualTo("recovered-again")
    }

    @Test
    fun `an unavailable dataset is served with its reason, and every query of it answered so`() = runTest {
        val datasets = QueryDatasets(listOf(orders.withUnavailable("needs revision")))
        val factory = QueryBindings<QueryDataset> { dataset ->
            QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(dataset.name)), ADAPTER)
        }
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = factory, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(datasets, catalog, factory)
        val gateway = gateways[orders.name]!!
        gateway.dataset.unavailable.assert().isEqualTo("needs revision")
        gateway.ref.assert().isEqualTo(QueryModelRef.Dataset(orders.name))
        gateway.entryPolicy.assert().isEqualTo(QueryEntryPolicy.DEFAULT)
        val caller = QueryCaller(Caller(tenantId = "t1"), entry = QueryEntry.HTTP)
        val failures = listOf<suspend () -> Any?>(
            { gateway.single(SingleQuery(MatchAllFilter), caller) },
            { gateway.list(ListQuery(MatchAllFilter), caller).toList() },
            { gateway.stream(ListQuery(MatchAllFilter), caller).toList() },
            { gateway.paged(PagedQuery(MatchAllFilter), caller) },
            { gateway.cursor(CursorQuery(MatchAllFilter), caller) },
            { gateway.count(CountQuery(MatchAllFilter), caller) },
            { gateway.aggregate(AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))), caller).toList() },
            { gateway.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS) },
        )
        failures.forEach { query ->
            val failure = assertThrows<QueryDatasetUnavailableException> { query() }
            failure.errorCode.assert().isEqualTo(QueryErrors.DATASET_UNAVAILABLE)
            failure.message.assert().isEqualTo("Dataset [${orders.name}] cannot be queried now: needs revision.")
            failure.reason.assert().isEqualTo("needs revision")
            failure.ref.assert().isEqualTo(QueryModelRef.Dataset(orders.name))
        }
        // Available again: an ordinary gateway.
        datasets.put(orders)
        gateways[orders.name].assert().isNotInstanceOf(UnavailableDatasetQueryGateway::class.java)
        datasets.put(orders.withUnavailable("needs revision"))
        gateways[orders.name].assert().isInstanceOf(UnavailableDatasetQueryGateway::class.java)
        assertThrows<IllegalArgumentException> { orders.withUnavailable(" ") }
    }

    @Test
    fun `gateways over bindings and a catalog serve each dataset and refuse one the bindings do not serve`() = runTest {
        val datasets = QueryDatasets(listOf(orders))
        val factory = QueryBindings<QueryDataset> { dataset ->
            QueryBackendBinding(
                RecordingBackend(QueryModelRef.Dataset(dataset.name)),
                ADAPTER
            ).takeIf { dataset.title != "unbound" }
        }
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = factory, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            factory,
            policies = listOf(
                ScopeQueryPolicy(ownerships = QueryOwnership.OWNERS, restrictions = OwnerRestrictions.BY_OWNERSHIP)
            )
        )
        gateways[orders.name]!!.count(
            CountQuery(MatchAllFilter),
            QueryCaller(Caller(tenantId = "t1", tenantLevel = true), entry = QueryEntry.HTTP)
        )
            .assert().isEqualTo(CountResult(1, exact = true))
        assertThrows<IllegalArgumentException> { datasets.add(orders.with(name = OTHER, title = "unbound")) }
        gateways[OTHER].assert().isNull()
    }

    @Test
    fun `storages locate a dataset's backend by name`() {
        val factory = QueryBindings<QueryDataset> {
            QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(it.name)), ADAPTER)
        }
        val storages = QueryBackendStorages(datasetBindings = factory, datasets = QueryDatasets(listOf(orders)))
        val ordersRef = QueryModelRef.Dataset(orders.name)
        storages.storage(ordersRef).assert().isSameAs(ADAPTER)
        storages.storage(QueryModelRef.Dataset(QueryDatasetTest.OTHER)).assert().isNull()
        storages.storage(QueryModelRef.Snapshot(AggregateType(orders.name.context, orders.name.name))).assert().isNull()
        QueryBackendStorages(datasets = QueryDatasets(listOf(orders)))
            .storage(ordersRef).assert().isNull()
    }

    @Test
    fun `cached bindings create each dataset's binding once and ask again for one they do not serve`() {
        var created = 0
        val factory = object : CachedQueryBindings<QueryDataset>(QueryDataset::name) {
            override fun createBinding(key: QueryDataset): QueryBackendBinding<RecordingBackend>? {
                created++
                return QueryBackendBinding(
                    RecordingBackend(QueryModelRef.Dataset(key.name)),
                    ADAPTER
                ).takeIf { key.title != "unbound" }
            }
        }
        factory.binding(orders).assert().isSameAs(factory.binding(orders))
        created.assert().isEqualTo(1)
        val unbound = orders.with(name = OTHER, title = "unbound")
        factory.binding(unbound).assert().isNull()
        factory.binding(unbound).assert().isNull()
        created.assert().isEqualTo(3)
    }

    @Test
    fun `bindings that hold nothing forget nothing`() {
        val bindings = QueryBindings<QueryDataset> {
            QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(it.name)), ADAPTER)
        }
        bindings.forget(orders)
        bindings.binding(orders)?.storage.assert().isSameAs(ADAPTER)
    }

    @Test
    fun `concurrent add, replace, and remove during gateway build stay consistent with registry and schema`() = runTest {
        listOf("add", "replace", "remove").forEach { op ->
            val initial = renamedDataset(orders.name, "city", "Initial")
            val datasets = QueryDatasets(listOf(initial))
            val factory = QueryBindings<QueryDataset> { dataset ->
                QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(dataset.name)), ADAPTER)
            }
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = factory, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            val builderThread = Thread.currentThread()
            var mutatorError: Throwable? = null
            var mutator: Thread? = null
            val started = java.util.concurrent.atomic.AtomicBoolean(false)
            val gateways = DatasetQueryGateways.of(
                datasets,
                catalog,
                factory,
                bulkhead = {
                    if (started.compareAndSet(false, true)) {
                        val thread = Thread({
                            try {
                                applyMutation(datasets, op)
                            } catch (t: Throwable) {
                                mutatorError = t
                            }
                        }, "dataset-mutator-$op").apply { start() }
                        mutator = thread
                        waitUntilDoneOrBlockedOn(thread, builderThread)
                    }
                    null
                },
            )
            val joined = checkNotNull(mutator)
            joined.join(10_000)
            joined.isAlive.assert().describedAs("$op mutator must finish").isFalse()
            mutatorError.assert().describedAs("$op mutator error").isNull()
            assertConsistentState(op, datasets, catalog, gateways)
        }
    }

    @Test
    fun `in-flight add, replace, and remove during gateway build stay consistent with registry and schema`() = runTest {
        listOf("add", "replace", "remove").forEach { op ->
            val initial = renamedDataset(orders.name, "city", "Initial")
            val datasets = QueryDatasets(listOf(initial))
            val factory = QueryBindings<QueryDataset> { dataset ->
                QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(dataset.name)), ADAPTER)
            }
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = factory, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            val mutatorThread = Thread.currentThread()
            var builderError: Throwable? = null
            var builtGateways: DatasetQueryGateways? = null
            var builder: Thread? = null
            val started = java.util.concurrent.atomic.AtomicBoolean(false)
            datasets.listen(
                object : QueryDatasetListener {
                    override fun apply(change: QueryDatasetChange) = Unit
                    override fun prepare(change: QueryDatasetChange): () -> Unit {
                        if (started.compareAndSet(false, true)) {
                            val thread = Thread({
                                try {
                                    builtGateways = DatasetQueryGateways.of(datasets, catalog, factory)
                                } catch (t: Throwable) {
                                    builderError = t
                                }
                            }, "dataset-gateway-builder-$op").apply { start() }
                            builder = thread
                            waitUntilDoneOrBlockedOn(thread, mutatorThread)
                        }
                        return {}
                    }
                },
            )
            applyMutation(datasets, op)
            val joined = checkNotNull(builder)
            joined.join(10_000)
            joined.isAlive.assert().describedAs("in-flight $op builder must finish").isFalse()
            builderError.assert().describedAs("in-flight $op builder error").isNull()
            assertConsistentState(op, datasets, catalog, checkNotNull(builtGateways))
        }
    }

    private val recording = QueryBindings<QueryDataset> { dataset ->
        QueryBackendBinding(RecordingBackend(QueryModelRef.Dataset(dataset.name)), ADAPTER)
    }

    private fun catalogOf(datasets: QueryDatasets) = QuerySchemaCatalog(
        storages = QueryBackendStorages(datasetBindings = recording, datasets = datasets),
        compiler = QueryModelCompiler.of(datasets = datasets),
        datasets = datasets,
    )

    private suspend fun DatasetQueryGateways.fieldsOf(name: DatasetName): List<String> =
        get(name)!!.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS).fields.map { it.path }

    @Test
    fun `a bulkhead that replaces its own dataset is asked again, and the replacement served`() = runTest {
        val datasets = QueryDatasets(listOf(renamedDataset(orders.name, "city", "Initial")))
        val catalog = catalogOf(datasets)
        val replacement = renamedDataset(orders.name, "region", "Replaced")
        val asked = mutableListOf<DatasetName>()
        val gateways = DatasetQueryGateways.of(datasets, catalog, recording, bulkhead = { name ->
            asked += name
            if (asked.size == 1) datasets.replace(replacement)
            null
        })
        gateways[orders.name]!!.dataset.assert().isSameAs(replacement)
        gateways.fieldsOf(orders.name).assert().contains("region").doesNotContain("city")
        asked.assert().containsExactly(orders.name, orders.name)
        assertConsistentState("replace", datasets, catalog, gateways)
    }

    @Test
    fun `a dataset that leaves and is back while the gateways are built is served over its own schema`() = runTest {
        val returning = renamedDataset(orders.name, "city", "Returning")
        val staying = renamedDataset(OTHER, "region", "Staying")
        val datasets = QueryDatasets(listOf(returning, staying))
        val catalog = catalogOf(datasets)
        val asked = mutableListOf<DatasetName>()
        val gateways = DatasetQueryGateways.of(datasets, catalog, recording, bulkhead = { name ->
            asked += name
            when (asked.size) {
                // Its gateway is given the schema of a dataset that is not there.
                1 -> datasets.remove(returning.name)
                // The same instance, so nothing but the change tells that its gateway is of before.
                2 -> datasets.add(returning)
            }
            null
        })
        asked.assert().containsExactly(returning.name, staying.name, returning.name)
        datasets[returning.name].assert().isSameAs(returning)
        gateways[returning.name]!!.dataset.assert().isSameAs(returning)
        gateways[returning.name]!!.count(CountQuery(MatchAllFilter), QueryCaller.IN_PROCESS).assert()
            .isEqualTo(CountResult(1, exact = true))
        gateways.fieldsOf(returning.name).assert().contains("city")
        gateways.fieldsOf(staying.name).assert().contains("region")
        catalog.schema(QueryModelRef.Dataset(returning.name)).field(QueryField("city")).assert().isNotNull()
        // They follow the datasets from there on.
        datasets.remove(returning.name)
        gateways.all.map { it.dataset }.assert().containsExactly(staying)
    }

    @Test
    fun `a bulkhead that waits for another thread's change of the datasets never waits for the gateways`() = runTest {
        listOf("add", "replace", "remove").forEach { op ->
            val datasets = QueryDatasets(listOf(renamedDataset(orders.name, "city", "Initial")))
            val catalog = catalogOf(datasets)
            var mutator: Thread? = null
            val gateways = DatasetQueryGateways.of(datasets, catalog, recording, bulkhead = {
                if (mutator == null) {
                    mutator = Thread({ applyMutation(datasets, op) }, "dataset-mutator-$op").apply {
                        start()
                        join(10_000)
                        isAlive.assert().describedAs("$op must end while its waiter builds a gateway").isFalse()
                    }
                }
                null
            })
            assertConsistentState(op, datasets, catalog, gateways)
        }
    }

    @Test
    fun `gateways built while a replacement is half committed read the replacement's schema`() = runTest {
        val datasets = QueryDatasets(listOf(renamedDataset(orders.name, "city", "Initial")))
        var catalog: QuerySchemaCatalog? = null
        var built: Result<DatasetQueryGateways>? = null
        val builder = Thread(
            { built = runCatching { DatasetQueryGateways.of(datasets, catalog!!, recording) } },
            "dataset-gateway-builder",
        )
        // Before the catalog: its commit runs while the datasets show the replacement and the catalog the last schema.
        val halfway = datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    builder.start()
                    waitUntilDoneOrBlockedOn(builder, Thread.currentThread())
                }
            },
        )
        catalog = catalogOf(datasets)
        catalog.schema(QueryModelRef.Dataset(orders.name)).field(QueryField("city")).assert().isNotNull()
        datasets.replace(renamedDataset(orders.name, "region", "Replaced"))
        halfway.close()
        builder.join(10_000)
        datasets.commitFailures.assert().isZero()
        val gateways = built!!.getOrThrow()
        gateways.fieldsOf(orders.name).assert().contains("region").doesNotContain("city")
        assertConsistentState("replace", datasets, catalog, gateways)
    }

    private fun waitUntilDoneOrBlockedOn(waiter: Thread, owner: Thread) {
        val threadBean = java.lang.management.ManagementFactory.getThreadMXBean()
        val ownerId = owner.threadId()
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10)
        while (waiter.isAlive && System.nanoTime() < deadline) {
            val info = threadBean.getThreadInfo(waiter.threadId())
            if (info != null && info.threadState == Thread.State.BLOCKED && info.lockOwnerId == ownerId) {
                return
            }
            Thread.onSpinWait()
        }
        if (waiter.isAlive) {
            error("Timed out waiting for ${waiter.name} to finish or block on ${owner.name}")
        }
    }

    private fun renamedDataset(name: DatasetName, fieldName: String, title: String) = QueryDataset.of(name) {
        tenant("tenant_id")
        title(title)
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field(fieldName) {
            types(QueryValueType.STRING)
            nullable(false)
        }
    }

    private fun applyMutation(datasets: QueryDatasets, op: String) {
        when (op) {
            "add" -> datasets.add(renamedDataset(OTHER, "added_col", "Added"))
            "replace" -> datasets.replace(renamedDataset(orders.name, "region", "Replaced"))
            "remove" -> datasets.remove(orders.name)
        }
    }

    private suspend fun assertConsistentState(
        op: String,
        datasets: QueryDatasets,
        catalog: QuerySchemaCatalog,
        gateways: DatasetQueryGateways,
    ) {
        when (op) {
            "add" -> {
                gateways[OTHER]?.dataset.assert().describedAs("gateway must have added dataset")
                    .isEqualTo(datasets[OTHER])
                catalog.schema(QueryModelRef.Dataset(OTHER)).field(QueryField("added_col")).assert().isNotNull()
                datasets.replace(renamedDataset(OTHER, "after_add", "AfterAdd"))
                gateways[OTHER]!!.dataset.title.assert().isEqualTo("AfterAdd")
            }
            "replace" -> {
                gateways[orders.name]?.dataset.assert().describedAs("gateway must reflect replaced dataset")
                    .isEqualTo(datasets[orders.name])
                catalog.schema(QueryModelRef.Dataset(orders.name)).field(QueryField("region")).assert().isNotNull()
                datasets.replace(renamedDataset(orders.name, "after_replace", "AfterReplace"))
                gateways[orders.name]!!.dataset.title.assert().isEqualTo("AfterReplace")
            }
            "remove" -> {
                gateways[orders.name].assert().describedAs("gateway must remove withdrawn dataset").isNull()
                assertThrows<QuerySchemaUnavailableException> {
                    catalog.schema(QueryModelRef.Dataset(orders.name))
                }
            }
        }
    }
}

/** This dataset under [name] and with [title]; the dataset's other properties unchanged. */
private fun QueryDataset.with(name: DatasetName = this.name, title: String? = this.title): QueryDataset =
    QueryDataset(name, scope, declaration, identity, eventTime, title, storage, unavailable)
