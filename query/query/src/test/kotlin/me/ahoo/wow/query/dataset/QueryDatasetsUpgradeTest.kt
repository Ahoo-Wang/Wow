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

@file:OptIn(InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.query.dataset

import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class QueryDatasetsUpgradeTest {
    private fun dataset(name: String, backend: String? = null, table: String = "db.$name"): QueryDataset =
        QueryDataset.of(DatasetName.of("shop", name)) {
            tenant("tenant_id")
            field("tenant_id") {}
            storage(
                WowJson.mapper.createObjectNode().apply {
                    backend?.let { put(QueryDataset.STORAGE_BACKEND, it) }
                    put("table", table)
                },
            )
        }

    @Test
    fun `resolveLineage should be one-shot and resolve outside the lock without blocking mutations or listeners`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        val insideResolve = CountDownLatch(1)
        val releaseResolve = CountDownLatch(1)
        val concurrentReadOk = AtomicBoolean(false)

        val resolverThread = Thread {
            datasets.resolveLineage { ds ->
                insideResolve.countDown()
                // Prove monitor is NOT held while lineage resolves: another thread can acquire synchronized(datasets).
                releaseResolve.await(5, TimeUnit.SECONDS)
                ds
            }
        }
        resolverThread.start()
        insideResolve.await(5, TimeUnit.SECONDS).assert().isTrue()
        synchronized(datasets) {
            concurrentReadOk.set(datasets.all.size == 1)
        }
        releaseResolve.countDown()
        resolverThread.join(5_000)
        concurrentReadOk.get().assert().isTrue()

        // Second call is refused (one-shot).
        assertThrows<IllegalStateException> {
            datasets.resolveLineage { it }
        }.message.assert().contains("already")
    }

    @Test
    fun `prepare-commit should reject failed prepare atomically without mutating state or prior listeners and support AutoCloseable unregistration`() {
        val datasets = QueryDatasets()
        val applied = mutableListOf<String>()
        var failSecond = true
        val handle1 = datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    applied += "l1:${change.dataset.name}"
                }

                override fun apply(change: QueryDatasetChange) {
                    applied += "apply-unused"
                }
            },
        )
        val handle2 = datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit {
                    if (failSecond) error("listener2 rejected in prepare")
                    return { applied += "l2:${change.dataset.name}" }
                }

                override fun apply(change: QueryDatasetChange) = Unit
            },
        )

        assertThrows<IllegalStateException> {
            datasets.add(dataset("orders"))
        }.message.assert().contains("listener2 rejected in prepare")
        // Nothing mutated, neither listener committed.
        datasets[DatasetName.of("shop", "orders")].assert().isNull()
        applied.assert().isEmpty()

        // Allow prepare to succeed: both listeners commit.
        failSecond = false
        datasets.add(dataset("orders"))
        datasets[DatasetName.of("shop", "orders")].assert().isNotNull()
        applied.assert().containsExactly("l1:shop.orders", "l2:shop.orders")

        // Closing handle1 unregisters listener 1 idempotently.
        handle1.close()
        handle1.close()
        datasets.put(dataset("invoices"))
        applied.assert().containsExactly("l1:shop.orders", "l2:shop.orders", "l2:shop.invoices")
        handle2.close()
    }

    @Test
    fun `RoutingDatasetBindings should route single and multi-provider backends, strip reserved backend key, delegate sources and close owned providers`() {
        val chSeen = mutableListOf<QueryDataset>()
        val pgSeen = mutableListOf<QueryDataset>()
        val forgotten = mutableListOf<String>()
        val closed = AtomicInteger()
        val chBinding = QueryBackendBinding.of(mockk<QueryBackend>(), mockk())
        val pgBinding = QueryBackendBinding.of(mockk<QueryBackend>(), mockk())

        val chBindings = object : QueryBindings<QueryDataset>, QueryDatasetSources {
            override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
                chSeen += key
                return chBinding
            }

            override fun forget(key: QueryDataset) {
                forgotten += "clickhouse:${key.name}"
            }

            override fun sourceOf(dataset: QueryDataset): QueryDatasetSource =
                QueryDatasetSource.of("ch:${dataset.name}")
        }
        val pgBindings = object : QueryBindings<QueryDataset>, AutoCloseable {
            override fun binding(key: QueryDataset): QueryBackendBinding<QueryBackend> {
                pgSeen += key
                return pgBinding
            }

            override fun forget(key: QueryDataset) {
                forgotten += "postgres:${key.name}"
            }

            override fun close() {
                closed.incrementAndGet()
            }
        }

        // Single provider: zero-config when backend omitted, strips backend when matching, rejects unknown.
        val single = RoutingDatasetBindings.of(mapOf("clickhouse" to chBindings))
        single.assert().isNotInstanceOf(AutoCloseable::class.java)
        single.binding(dataset("orders")).assert().isSameAs(chBinding)
        single.binding(dataset("sales", backend = "clickhouse")).assert().isSameAs(chBinding)
        chSeen.last().storage.has(QueryDataset.STORAGE_BACKEND).assert().isFalse()
        assertThrows<IllegalArgumentException> {
            single.binding(dataset("bad", backend = "postgres"))
        }.message.assert().contains("unknown dataset backend [postgres]", "clickhouse")
        (single as QueryDatasetSources).sourceOf(dataset("sales", backend = "clickhouse"))!!
            .description.assert().isEqualTo("ch:shop.sales")

        // Multiple providers: routes by storage.backend, refuses missing or unknown backend, closes AutoCloseable providers.
        val multi = RoutingDatasetBindings.of(mapOf("clickhouse" to chBindings, "postgres" to pgBindings))
        multi.assert().isInstanceOf(AutoCloseable::class.java)
        multi.binding(dataset("ch_ds", backend = "clickhouse")).assert().isSameAs(chBinding)
        multi.binding(dataset("pg_ds", backend = "postgres")).assert().isSameAs(pgBinding)
        pgSeen.single().storage.has(QueryDataset.STORAGE_BACKEND).assert().isFalse()
        assertThrows<IllegalArgumentException> {
            multi.binding(dataset("ambiguous"))
        }.message.assert().contains("storage.backend", "clickhouse", "postgres")
        assertThrows<IllegalArgumentException> {
            multi.binding(dataset("unknown", backend = "trino"))
        }.message.assert().contains("trino")

        multi.forget(dataset("pg_ds", backend = "postgres"))
        forgotten.assert().containsExactly("postgres:shop.pg_ds")
        multi.forget(dataset("unknown_forget", backend = "trino"))
        multi.provider("clickhouse").assert().isSameAs(chBindings)
        multi.provider("missing").assert().isNull()
        multi.sourceOf(dataset("pg_ds", backend = "postgres")).assert().isNull()
        assertThrows<IllegalArgumentException> { multi.sourceOf(dataset("ambiguous_src")) }
        assertThrows<IllegalArgumentException> { RoutingDatasetBindings.of(emptyMap()) }
        (multi as AutoCloseable).close()
        closed.get().assert().isEqualTo(1)
    }

    @Test
    fun `QueryDataset should reject non-string or blank storage backend`() {
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(DatasetName.of("shop", "bad")) {
                tenant("tenant_id")
                field("tenant_id") {}
                storage(WowJson.mapper.createObjectNode().put(QueryDataset.STORAGE_BACKEND, "   "))
            }
        }.message.assert().contains("backend")
        assertThrows<IllegalArgumentException> {
            QueryDataset.of(DatasetName.of("shop", "bad2")) {
                tenant("tenant_id")
                field("tenant_id") {}
                storage(WowJson.mapper.createObjectNode().put(QueryDataset.STORAGE_BACKEND, 42))
            }
        }.message.assert().contains("backend")
    }

    @Test
    fun `resolveLineage should reset on failure and commitPrepared should isolate failing listener commits`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        assertThrows<IllegalStateException> {
            datasets.resolveLineage { error("temporary lineage failure") }
        }
        // Failed resolveLineage resets one-shot guard so a subsequent resolution succeeds.
        datasets.resolveLineage { it }

        val secondCommitted = AtomicBoolean(false)
        var failCommit = true
        val failingHandle = datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    if (failCommit) error("commit failure")
                }

                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        val secondFailingHandle = datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    if (failCommit) throw NotImplementedError("non-fatal error in commit")
                }

                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = { secondCommitted.set(true) }
                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        datasets.commitFailures.assert().isZero()
        datasets.failedCommits.assert().isEmpty()

        val itemsName = DatasetName.of("shop", "items")
        datasets.add(dataset("items"))
        datasets[itemsName].assert().isNotNull()
        secondCommitted.get().assert().isTrue()
        datasets.commitFailures.assert().isEqualTo(2)
        datasets.failedCommits.assert().isEqualTo(mapOf(itemsName to IllegalStateException::class.java.name))

        // A subsequent clean commit for the same dataset clears failedCommits while preserving the monotonic counter.
        failCommit = false
        datasets.replace(dataset("items", table = "db.items_v2"))
        datasets.failedCommits.assert().isEmpty()
        datasets.commitFailures.assert().isEqualTo(2)

        // A wrapped fatal error during commit propagates instead of being swallowed.
        failingHandle.close()
        secondFailingHandle.close()
        val fatal = OutOfMemoryError("commit-oom")
        datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    throw IllegalStateException("wrapped fatal", fatal)
                }

                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        assertThrows<OutOfMemoryError> {
            datasets.replace(dataset("items", table = "db.items_v3"))
        }.assert().isSameAs(fatal)
        datasets.commitFailures.assert().isEqualTo(2)
    }

    @Test
    fun `dynamically added and replaced datasets should resolve live schema provider after QueryDatasets swap`(): Unit =
        runBlocking {
            val storage = InMemoryDatasetStorage()
            storage.put("orders_v1", listOf(WowJson.mapper.createObjectNode().put("tenant_id", "t1").put("total", 10)))
            storage.put("orders_v2", listOf(WowJson.mapper.createObjectNode().put("tenant_id", "t1").put("amount", 25)))
            val datasets = QueryDatasets()
            val engine = QueryEngine.Builder(Manifest())
                .datasets(datasets, RoutingDatasetBindings.of(mapOf("memory" to storage)))
                .build()

            val v1 = QueryDataset.of(DatasetName.of("shop", "orders")) {
                tenant("tenant_id")
                field("tenant_id") {}
                field("total") {}
                storage(WowJson.mapper.createObjectNode().put("table", "orders_v1"))
                lineage(QueryDatasetLineage.DECLARED)
            }
            datasets.put(v1)
            val v1Rows = checkNotNull(engine.datasets[v1.name])
                .list(listQuery {}, QueryCaller.IN_PROCESS).toList()
            v1Rows.map { it["total"].asInt() }.assert().containsExactly(10)

            val v2 = QueryDataset.of(DatasetName.of("shop", "orders")) {
                tenant("tenant_id")
                field("tenant_id") {}
                field("amount") {}
                storage(WowJson.mapper.createObjectNode().put("table", "orders_v2"))
                lineage(QueryDatasetLineage.DECLARED)
            }
            datasets.put(v2)
            val v2Rows = checkNotNull(engine.datasets[v2.name])
                .list(listQuery {}, QueryCaller.IN_PROCESS).toList()
            v2Rows.map { it["amount"].asInt() }.assert().containsExactly(25)
        }

    @Test
    fun `QueryDatasetAccessSource should normalize blank service to null and include service in value semantics`() {
        val blankSvc = QueryDatasetAccessSource.of(
            alias = "c",
            aggregate = AggregateType("crm", "customer"),
            accessColumnPrefix = "__access_c_",
            rawAccessColumn = "__access_c__raw",
            service = "  ",
        )
        blankSvc.service.assert().isNull()
        val withSvc = QueryDatasetAccessSource.of(
            alias = "c",
            aggregate = AggregateType("crm", "customer"),
            accessColumnPrefix = "__access_c_",
            rawAccessColumn = "__access_c__raw",
            service = "crm-service",
        )
        withSvc.service.assert().isEqualTo("crm-service")
        withSvc.toString().assert().contains("crm-service")
        withSvc.assert().isNotEqualTo(blankSvc)
    }

    @Test
    fun `a removal a listener failed to commit should be followed again`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        var failRemove = true
        val removed = AtomicInteger(0)
        datasets.listen(
            object : QueryDatasetListener {
                override fun prepare(change: QueryDatasetChange): () -> Unit = {
                    if (change is QueryDatasetChange.Removed) {
                        if (failRemove) error("remove commit failure")
                        removed.incrementAndGet()
                    }
                }

                override fun apply(change: QueryDatasetChange) = Unit
            },
        )
        val orders = DatasetName.of("shop", "orders")
        datasets.remove(orders).assert().isTrue()
        datasets[orders].assert().isNull()
        datasets.failedCommits.keys.assert().containsExactly(orders)

        failRemove = false
        datasets.remove(orders).assert().isTrue()
        datasets.failedCommits.assert().isEmpty()
        removed.get().assert().isEqualTo(1)
        datasets.remove(orders).assert().isFalse()
    }

    @Test
    fun `a listener cannot refuse a removal in prepare and remaining listeners still commit while failure is tracked for retry`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        var refusePrepare = true
        val firstRemoved = AtomicInteger(0)
        val secondRemoved = AtomicInteger(0)
        datasets.listen(
            object : QueryDatasetListener {
                override fun validate(change: QueryDatasetChange) {
                    if (refusePrepare && change is QueryDatasetChange.Removed) {
                        error("refuse removal in prepare")
                    }
                }

                override fun apply(change: QueryDatasetChange) {
                    if (change is QueryDatasetChange.Removed) firstRemoved.incrementAndGet()
                }
            },
        )
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (change is QueryDatasetChange.Removed) secondRemoved.incrementAndGet()
                }
            },
        )

        val orders = DatasetName.of("shop", "orders")
        datasets.remove(orders).assert().isTrue()
        datasets[orders].assert().isNull()
        firstRemoved.get().assert().isEqualTo(0)
        secondRemoved.get().assert().isEqualTo(1)
        datasets.commitFailures.assert().isEqualTo(1L)
        datasets.failedCommits.assert().isEqualTo(mapOf(orders to IllegalStateException::class.java.name))

        refusePrepare = false
        datasets.remove(orders).assert().isTrue()
        firstRemoved.get().assert().isEqualTo(1)
        secondRemoved.get().assert().isEqualTo(2)
        datasets.failedCommits.assert().isEmpty()
        datasets.remove(orders).assert().isFalse()
    }

    /** Throws what [thrown] gives of a change, before it is made, and keeps the changes it followed. */
    private class Throwing(var thrown: (QueryDatasetChange) -> Throwable? = { null }) : QueryDatasetListener {
        val followed = mutableListOf<String>()

        override fun validate(change: QueryDatasetChange) {
            thrown(change)?.let { throw it }
        }

        override fun apply(change: QueryDatasetChange) {
            followed += change::class.simpleName!!
        }
    }

    @Test
    fun `a non-fatal error refuses no removal either, and each refusal is counted`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        val orders = DatasetName.of("shop", "orders")
        datasets.listen(Throwing { NotImplementedError("first") })
        datasets.listen(Throwing { IllegalStateException("second") })
        val last = Throwing().also(datasets::listen)

        datasets.remove(orders).assert().isTrue()
        datasets[orders].assert().isNull()
        last.followed.assert().containsExactly("Removed")
        datasets.commitFailures.assert().isEqualTo(2L)
        datasets.failedCommits.assert().isEqualTo(mapOf(orders to NotImplementedError::class.java.name))
    }

    @Test
    fun `a cancellation or a fatal error while a removal is prepared is thrown, and nothing changed`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        val orders = DatasetName.of("shop", "orders")
        val first = Throwing().also(datasets::listen)
        val second = Throwing().also(datasets::listen)
        val cancelled = CancellationException("cancelled")
        val fatal = OutOfMemoryError("fatal")

        second.thrown = { cancelled }
        assertThrows<CancellationException> { datasets.remove(orders) }.assert().isSameAs(cancelled)
        second.thrown = { IllegalStateException("wrapped", fatal) }
        assertThrows<OutOfMemoryError> { datasets.remove(orders) }.assert().isSameAs(fatal)
        datasets[orders].assert().isNotNull()
        first.followed.assert().isEmpty()
        datasets.commitFailures.assert().isZero()
        datasets.failedCommits.assert().isEmpty()

        // Nothing of either is owed: the removal is made once, and is then none.
        second.thrown = { null }
        datasets.remove(orders).assert().isTrue()
        datasets.remove(orders).assert().isFalse()
        first.followed.assert().containsExactly("Removed")
    }

    @Test
    fun `a removal is owed while a refused put does not replace it, and no more once a put is accepted`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        val orders = DatasetName.of("shop", "orders")
        val listener = Throwing { change ->
            IllegalStateException("removal").takeIf { change is QueryDatasetChange.Removed }
        }
        datasets.listen(listener)
        datasets.remove(orders).assert().isTrue()

        listener.thrown = { IllegalArgumentException("put") }
        assertThrows<IllegalArgumentException> { datasets.put(dataset("orders")) }
        datasets[orders].assert().isNull()
        datasets.failedCommits.assert().isEqualTo(mapOf(orders to IllegalStateException::class.java.name))
        listener.thrown = { null }
        datasets.remove(orders).assert().isTrue()
        listener.followed.assert().containsExactly("Removed")

        datasets.put(dataset("orders"))
        listener.thrown = { change -> IllegalStateException("removal").takeIf { change is QueryDatasetChange.Removed } }
        datasets.remove(orders).assert().isTrue()
        listener.thrown = { null }
        datasets.put(dataset("orders"))
        datasets.failedCommits.assert().isEmpty()
        datasets[orders].assert().isNotNull()
        // The removal the put replaced is owed no more: this one is of the dataset put, and the only one.
        datasets.remove(orders).assert().isTrue()
        datasets.remove(orders).assert().isFalse()
        listener.followed.assert().containsExactly("Removed", "Added", "Added", "Removed")
    }

    @Test
    fun `a fatal error part-way through the commits of a removal leaves it to be made again`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        val orders = DatasetName.of("shop", "orders")
        val fatal = OutOfMemoryError("fatal")
        var failing = true
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (failing) throw fatal
                }
            },
        )
        val last = Throwing().also(datasets::listen)

        assertThrows<OutOfMemoryError> { datasets.remove(orders) }.assert().isSameAs(fatal)
        datasets[orders].assert().isNull()
        last.followed.assert().isEmpty()
        datasets.commitFailures.assert().isZero()
        datasets.stateOf(orders).assert().isEqualTo(null to OutOfMemoryError::class.java.name)
        datasets.failedCommits.assert().isEqualTo(mapOf(orders to OutOfMemoryError::class.java.name))

        failing = false
        datasets.remove(orders).assert().isTrue()
        last.followed.assert().containsExactly("Removed")
        datasets.failedCommits.assert().isEmpty()
        datasets.remove(orders).assert().isFalse()
    }

    @Test
    fun `a reentrant listener removing the same dataset during its removal callback does not recurse`() {
        val datasets = QueryDatasets(listOf(dataset("orders")))
        val orders = DatasetName.of("shop", "orders")
        val calls = AtomicInteger(0)
        val reentrantResult = AtomicBoolean(true)
        datasets.listen(
            object : QueryDatasetListener {
                override fun apply(change: QueryDatasetChange) {
                    if (change is QueryDatasetChange.Removed) {
                        calls.incrementAndGet()
                        reentrantResult.set(datasets.remove(change.dataset.name))
                    }
                }
            },
        )

        datasets.remove(orders).assert().isTrue()
        calls.get().assert().isEqualTo(1)
        reentrantResult.get().assert().isFalse()
        datasets[orders].assert().isNull()
        datasets.failedCommits.assert().isEmpty()
    }

    /** Throws what [thrown] gives once a change is made, and keeps the changes it followed. */
    private class Failing(var thrown: Throwable?) : QueryDatasetListener {
        val followed = mutableListOf<String>()

        override fun apply(change: QueryDatasetChange) {
            thrown?.let { throw it }
            followed += change::class.simpleName!!
        }
    }

    @Test
    fun `a cancellation while a change is committed is a failed commit, which is counted and made again`() {
        val datasets = QueryDatasets()
        val orders = DatasetName.of("shop", "orders")
        val cancelled = CancellationException("commit cancelled")
        val failure = mapOf(orders to CancellationException::class.java.name)
        val first = Failing(cancelled).also(datasets::listen)
        val second = Failing(null).also(datasets::listen)

        datasets.put(dataset("orders"))
        datasets[orders].assert().isNotNull()
        second.followed.assert().containsExactly("Added")
        datasets.commitFailures.assert().isEqualTo(1L)
        datasets.failedCommits.assert().isEqualTo(failure)
        first.thrown = null
        datasets.put(dataset("orders"))
        first.followed.assert().containsExactly("Replaced")
        datasets.failedCommits.assert().isEmpty()

        first.thrown = cancelled
        datasets.remove(orders).assert().isTrue()
        datasets[orders].assert().isNull()
        datasets.commitFailures.assert().isEqualTo(2L)
        datasets.failedCommits.assert().isEqualTo(failure)
        first.thrown = null
        datasets.remove(orders).assert().isTrue()
        first.followed.assert().containsExactly("Replaced", "Removed")
        second.followed.assert().containsExactly("Added", "Replaced", "Removed", "Removed")
        datasets.failedCommits.assert().isEmpty()
        datasets.remove(orders).assert().isFalse()
    }

    @Test
    fun `a fatal error a cancellation holds is thrown, whether a removal is prepared or a change is committed`() {
        val orders = DatasetName.of("shop", "orders")
        val fatal = OutOfMemoryError("fatal")
        val cancelled = CancellationException("cancelled").apply { addSuppressed(fatal) }

        val preparing = QueryDatasets(listOf(dataset("orders")))
        preparing.listen(Throwing { cancelled })
        assertThrows<OutOfMemoryError> { preparing.remove(orders) }.assert().isSameAs(fatal)
        preparing[orders].assert().isNotNull()

        // Direct add, replace, and put must also unwrap a fatal error suppressed on a prepare cancellation.
        val directAdd = QueryDatasets()
        directAdd.listen(Throwing { cancelled })
        assertThrows<OutOfMemoryError> { directAdd.add(dataset("orders")) }.assert().isSameAs(fatal)
        directAdd[orders].assert().isNull()

        assertThrows<OutOfMemoryError> { preparing.replace(dataset("orders", table = "db.orders_v2")) }
            .assert().isSameAs(fatal)
        assertThrows<OutOfMemoryError> { preparing.put(dataset("orders", table = "db.orders_v2")) }
            .assert().isSameAs(fatal)
        preparing[orders]!!.storage["table"].asString().assert().isEqualTo("db.orders")

        val put = { datasets: QueryDatasets -> datasets.put(dataset("orders")) }
        val remove = { datasets: QueryDatasets ->
            datasets.remove(orders)
            Unit
        }
        listOf(put, remove).forEach { change ->
            val committing = QueryDatasets(listOf(dataset("orders")))
            committing.listen(Failing(cancelled))
            assertThrows<OutOfMemoryError> { change(committing) }.assert().isSameAs(fatal)
            committing.commitFailures.assert().isZero()
        }
    }

    @Test
    fun `a dataset is asked for as it was put, whatever its lineage has served`() {
        val datasets = QueryDatasets()
        val orders = DatasetName.of("shop", "orders")
        datasets.resolveLineage { it.withUnavailable("resolved") }
        datasets.declaredOf(orders).assert().isNull()

        val put = dataset("orders")
        datasets.put(put)
        datasets[orders]!!.unavailable.assert().isEqualTo("resolved")
        datasets.declaredOf(orders).assert().isSameAs(put)
        datasets.remove(orders)
        datasets.declaredOf(orders).assert().isNull()
    }
}
