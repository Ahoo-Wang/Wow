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

package me.ahoo.wow.query.schema

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetChange
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasetListener
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.AccessFixtures
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.management.ManagementFactory
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A Catalog, and the engine around it, built while its datasets change sees every one of them: before it is built, or
 * as a change it follows. One that cannot be built follows none.
 */
class QuerySchemaCatalogChangesTest {
    private val order = AggregateType("shop", "order")

    private fun dataset(name: String) = QueryDataset.of(DatasetName.of(order.context, name)) {
        tenant("tenant_id")
        field("tenant_id") { types(QueryValueType.STRING) }
    }

    /**
     * What building a Catalog on another thread comes to while the addition of the dataset [name] is under way: accepted
     * by the datasets, and not yet among them.
     */
    private fun builtWhileAdding(name: String): Result<QuerySchemaCatalog> {
        val datasets = QueryDatasets()
        var built: Result<QuerySchemaCatalog>? = null
        val builder = Thread(
            { built = runCatching { QuerySchemaCatalog(aggregates = listOf(order), datasets = datasets) } },
            "catalog-builder",
        )
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = Unit

                override fun prepare(change: QueryDatasetChange): () -> Unit {
                    builder.start()
                    awaitDoneOrBlockedBy(builder, Thread.currentThread())
                    return {}
                }
            },
        )
        datasets.add(dataset(name))
        builder.join(PATIENCE.toMillis())
        builder.isAlive.assert().isFalse()
        return checkNotNull(built)
    }

    /** Waits until [waiter] ends, or waits for a lock [owner] holds. */
    private fun awaitDoneOrBlockedBy(waiter: Thread, owner: Thread) {
        val threads = ManagementFactory.getThreadMXBean()
        val deadline = System.nanoTime() + PATIENCE.toNanos()
        while (waiter.isAlive && threads.getThreadInfo(waiter.threadId())?.lockOwnerId != owner.threadId()) {
            check(System.nanoTime() < deadline) { "${waiter.name} neither ended nor waited for ${owner.name}." }
            Thread.onSpinWait()
        }
    }

    @Test
    fun `a dataset that joins while the catalog is built does not take the name of an aggregate`() {
        builtWhileAdding(order.name).exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("must not take the name of an aggregate")
        builtWhileAdding("order_wide").isSuccess.assert().isTrue()
    }

    private val wide = DatasetName.of(order.context, "order_wide")

    /** The dataset [wide] with the column [column] beside its tenant. */
    private fun wideOf(column: String) = QueryDataset.of(wide) {
        tenant("tenant_id")
        storage(InMemoryDatasetStorage.binding(wide.name))
        listOf("tenant_id", column).forEach { field(it) { types(QueryValueType.STRING) } }
    }

    /**
     * Reads the schema of [wide], after building its gateway when [served]. The first to ask for its storage waits in
     * the host's code for another thread to replace [wide] by [after], or to remove it for null.
     */
    private suspend fun assertChangedWhileLocated(after: QueryDataset?, served: Boolean) {
        val label = "served=$served, to ${after?.let { "replace" } ?: "remove"}"
        val datasets = QueryDatasets(listOf(wideOf("city")))
        val storage = InMemoryDatasetStorage()
        var waited: Boolean? = null
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(
                datasetBindings = { dataset ->
                    if (waited == null) {
                        val changer = Thread(
                            { if (after == null) datasets.remove(wide) else datasets.replace(after) },
                            "dataset-changer",
                        )
                        changer.start()
                        changer.join(PATIENCE.toMillis())
                        waited = changer.isAlive
                    }
                    storage.binding(dataset)
                },
                datasets = datasets,
            ),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val ref = QueryModelRef.Dataset(wide)
        val gateways = if (served) DatasetQueryGateways.of(datasets, catalog, storage) else null
        val schema = runCatching { catalog.schema(ref) }

        waited.assert().describedAs("$label: the change must end while its waiter is located").isEqualTo(false)
        datasets[wide].assert().describedAs(label).isEqualTo(after)
        if (after == null) {
            schema.exceptionOrNull().assert().describedAs(label)
                .isInstanceOf(QuerySchemaUnavailableException::class.java)
        } else {
            schema.getOrThrow().field(QueryField("region")).assert().describedAs(label).isNotNull()
            schema.getOrThrow().field(QueryField("city")).assert().describedAs(label).isNull()
        }
        if (gateways != null) gateways[wide]?.dataset.assert().describedAs(label).isEqualTo(after)
        catalog.provider(ref).assert().describedAs(label).isSameAs(catalog.provider(ref))
    }

    @Test
    fun `a storage located by a host that waits for another thread's change of its dataset holds no lock`() = runTest {
        listOf(null, wideOf("region")).forEach { after ->
            assertChangedWhileLocated(after, served = false)
            assertChangedWhileLocated(after, served = true)
        }
    }

    /** [dataset], whose rows are of [aggregate]. */
    private fun bound(name: DatasetName, aggregate: String) = QueryDataset.of(name) {
        tenant("tenant_id")
        access(aggregate, "row_of")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding(name.name))
        listOf("tenant_id", "row_of").forEach { field(it) { types(QueryValueType.STRING) } }
    }

    /** An engine of a node that hosts the documents, notes and ledgers of [AccessFixtures], over [datasets]. */
    private fun engine(datasets: QueryDatasets) = QueryEngine.Builder(AccessFixtures.MANIFEST)
        .snapshots(InMemoryQueryStorage())
        .accessPolicies(listOf(AccessFixtures.documents), AccessFixtures::aggregatesOf)
        .datasets(datasets, InMemoryDatasetStorage())

    private val ofMissing = bound(DatasetName.of("docs", "missing_rows"), "docs.missing")
    private val namedNote = bound(DatasetName.of("docs", "note"), "docs.note")

    @Test
    fun `a dataset bound to an aggregate the node lacks that joins while the engine is built is refused`() {
        val datasets = QueryDatasets()
        val adding = CountDownLatch(1)
        // Started as the observers are composed: the catalog follows the datasets by then, and the check of the bound
        // aggregates does not yet.
        val adder = Thread({ datasets.add(ofMissing) }, "dataset-adder")
        val joining = object : QueryObserver {
            override val audits: Boolean
                get() {
                    if (adder.state == Thread.State.NEW) {
                        adder.start()
                        adding.await(PATIENCE.toSeconds(), TimeUnit.SECONDS)
                    }
                    return false
                }
        }
        var built: Result<QueryEngine>? = null
        val builder = Thread(
            { built = runCatching { engine(datasets).observers(listOf(joining)).build() } },
            "engine-builder",
        )
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) = Unit

                // The addition is under way, and its listeners are chosen: who listens from here on is not among them.
                override fun prepare(change: QueryDatasetChange): () -> Unit {
                    adding.countDown()
                    awaitDoneOrBlockedBy(builder, Thread.currentThread())
                    return {}
                }
            },
        )
        builder.start()
        listOf(builder, adder).forEach {
            it.join(PATIENCE.toMillis())
            it.isAlive.assert().describedAs(it.name).isFalse()
        }
        datasets[ofMissing.name].assert().isNotNull()
        checkNotNull(built).exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("is bound to the aggregate docs.missing, which is not an aggregate of this node")
    }

    @Test
    fun `an engine that fails to build leaves no listener on its datasets`() {
        // An engine that stands refuses both, one by its own check and one by its catalog's.
        val followed = QueryDatasets()
        engine(followed).build()
        listOf(ofMissing, namedNote).forEach { dataset ->
            assertThrows<IllegalArgumentException>("${dataset.name}") { followed.add(dataset) }
        }

        val datasets = QueryDatasets(listOf(bound(DatasetName.of("docs", "note_rows"), "docs.note")))
        val failure = IllegalStateException("no bulkhead")
        assertThrows<IllegalStateException> {
            engine(datasets).bulkheads { ref -> if (ref is QueryModelRef.Dataset) throw failure else null }.build()
        }.assert().isSameAs(failure)
        listOf(ofMissing, namedNote).forEach { dataset ->
            datasets.add(dataset)
            datasets[dataset.name].assert().describedAs("${dataset.name}").isNotNull()
        }
    }

    private companion object {
        val PATIENCE: Duration = Duration.ofSeconds(10)
    }
}
