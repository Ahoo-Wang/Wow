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

package me.ahoo.wow.query.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.query.admission.AdaptiveLimitOptions
import me.ahoo.wow.query.admission.AdaptiveQueryLimit
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.events.UnpinnedEvents
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.spi.store.WritePressureSample
import org.junit.jupiter.api.Test
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.milliseconds

/** The query bounds of a node's stores, composed in `wow-query` for every host (reviews R3.4-2, R5.C-2). */
class QueryStoresTest {
    private val main = store("main", "acme")
    private val reports = store("reports", "acme")
    private val plain = store("plain", "none")
    private val stores = mapOf("main" to main, "reports" to reports, "plain" to plain)

    private fun of(settings: QueryStoreSettings = QueryStoreSettings()) = QueryStores.of(settings, stores)

    @Test
    fun `a store's bound should come from it, else the global one, else its pool, and 0 should set none`() {
        val fixed = of(
            QueryStoreSettings(
                maxConcurrent = 3,
                stores = mapOf(
                    "reports" to QueryStoreLimits(maxConcurrent = 5, maxWait = 50.milliseconds, maxQueued = 7)
                ),
            ),
        )
        fixed.bulkheads.keys.assert().containsExactlyInAnyOrder("main", "reports")
        fixed.bulkheads.getValue("main").maxConcurrent.assert().isEqualTo(3)
        fixed.bulkheads.getValue("main").maxQueued.assert().isEqualTo(3 * QueryBulkhead.DEFAULT_QUEUE_FACTOR)
        with(fixed.bulkheads.getValue("reports")) {
            maxConcurrent.assert().isEqualTo(5)
            maxWait.assert().isEqualTo(50.milliseconds)
            maxQueued.assert().isEqualTo(7)
        }
        // A fixed bound does not adapt.
        fixed.limits.assert().isEmpty()
        of(QueryStoreSettings(maxConcurrent = 0)).bulkheads.assert().isEmpty()
    }

    @Test
    fun `a bound no setting fixes should start at the pool's and adapt up to the ceiling`() {
        val derived = of(
            QueryStoreSettings(
                adaptive = AdaptiveLimitOptions(floor = 2),
                stores = mapOf("reports" to QueryStoreLimits(floor = 3, ceiling = 4)),
            ),
        )
        with(derived.bulkheads.getValue("main")) {
            maxConcurrent.assert().isEqualTo(6)
            ceiling.assert().isEqualTo(12)
        }
        with(derived.bulkheads.getValue("reports")) {
            maxConcurrent.assert().isEqualTo(4)
            ceiling.assert().isEqualTo(4)
        }
        derived.limits.map { it.bulkhead.store }.assert().containsExactlyInAnyOrder("main", "reports")
    }

    @Test
    fun `a bound below zero or a ceiling below one should be refused with its key`() {
        val negative = runCatching {
            of(QueryStoreSettings(stores = mapOf("main" to QueryStoreLimits(maxConcurrent = -1))))
        }.exceptionOrNull() as WowConfigurationException
        negative.key.assert().isEqualTo("wow.stores.main.query.max-concurrent")
        negative.value.assert().isEqualTo(-1)
        // The datasets' bound as the stores' (#6853): 0 sets none, below it is refused, not no bound.
        val dataset = runCatching { of(QueryStoreSettings(datasets = DatasetQueryLimits(-1))) }.exceptionOrNull()
            as WowConfigurationException
        dataset.key.assert().isEqualTo("wow.query.dataset.max-concurrent")
        dataset.value.assert().isEqualTo(-1)
        // The message Operate › Upgrades quotes.
        dataset.message.assert()
            .isEqualTo("wow.query.dataset.max-concurrent is -1, below 0. Set 0 for no bound, or more.")
        val ceiling = runCatching { of(QueryStoreSettings(adaptiveCeiling = 0)) }.exceptionOrNull()
            as WowConfigurationException
        // The global setting is named when the store takes it, the store's own when it sets one.
        ceiling.key.assert().isEqualTo("wow.query.adaptive.ceiling")
        val own = runCatching { of(QueryStoreSettings(stores = mapOf("main" to QueryStoreLimits(ceiling = 0)))) }
            .exceptionOrNull() as WowConfigurationException
        own.key.assert().isEqualTo("wow.stores.main.query.adaptive.ceiling")
        val global = runCatching { of(QueryStoreSettings(maxConcurrent = -1)) }.exceptionOrNull()
            as WowConfigurationException
        global.key.assert().isEqualTo("wow.query.max-concurrent")
    }

    @Test
    fun `a negative wait, queue or floor should be refused with the key that sets it`() {
        fun refused(settings: QueryStoreSettings): String =
            (runCatching { of(settings) }.exceptionOrNull() as WowConfigurationException).key
        refused(QueryStoreSettings(maxWait = (-1).milliseconds)).assert().isEqualTo("wow.query.max-wait")
        refused(QueryStoreSettings(stores = mapOf("main" to QueryStoreLimits(maxWait = (-1).milliseconds))))
            .assert().isEqualTo("wow.stores.main.query.max-wait")
        refused(QueryStoreSettings(maxQueued = -1)).assert().isEqualTo("wow.query.max-queued")
        refused(QueryStoreSettings(stores = mapOf("main" to QueryStoreLimits(maxQueued = -1))))
            .assert().isEqualTo("wow.stores.main.query.max-queued")
        refused(QueryStoreSettings(stores = mapOf("main" to QueryStoreLimits(floor = 0))))
            .assert().isEqualTo("wow.stores.main.query.adaptive.floor")
    }

    @Test
    fun `a floor above the ceiling should be refused with the key that sets it, as the bound would never adapt`() {
        val own = runCatching {
            of(QueryStoreSettings(stores = mapOf("reports" to QueryStoreLimits(floor = 5, ceiling = 4))))
        }.exceptionOrNull() as WowConfigurationException
        own.key.assert().isEqualTo("wow.stores.reports.query.adaptive.floor")
        own.value.assert().isEqualTo(5)
        own.fix.assert().contains("4 or less", "wow.stores.reports.query.adaptive.ceiling")
        // The global floor, above a ceiling the store's pool derives (12 for main).
        val global = runCatching { of(QueryStoreSettings(adaptive = AdaptiveLimitOptions(floor = 13))) }
            .exceptionOrNull() as WowConfigurationException
        global.key.assert().isEqualTo("wow.query.adaptive.floor")
        global.reason.assert().contains("store main", "12")
        // A floor at the ceiling holds; a fixed bound has neither, whatever the floor.
        of(QueryStoreSettings(stores = mapOf("reports" to QueryStoreLimits(floor = 4, ceiling = 4)))).limits
            .first { it.bulkhead.store == "reports" }.floor.assert().isEqualTo(4)
        of(QueryStoreSettings(maxConcurrent = 2, adaptive = AdaptiveLimitOptions(floor = 13))).limits.assert()
            .isEmpty()
    }

    @Test
    fun `the dataset queries should run under their own bound`() {
        with(of().datasets!!) {
            store.assert().isEqualTo(QueryStores.DATASETS)
            maxConcurrent.assert().isEqualTo(DatasetQueryLimits.DEFAULT_MAX_CONCURRENT)
        }
        of(
            QueryStoreSettings(maxQueued = 9, datasets = DatasetQueryLimits(2))
        ).datasets!!.maxQueued.assert().isEqualTo(9)
        of(QueryStoreSettings(datasets = DatasetQueryLimits(0))).datasets.assert().isNull()
        of().all.map { it.store }.assert().containsExactlyInAnyOrder("main", "reports", QueryStores.DATASETS)
    }

    @Test
    fun `a replay should run under its log store's bulkhead, at once without one`() = runTest {
        val bounded = QueryStores(mapOf("main" to QueryBulkhead("main", 1)))
        bounded.replay("main") { 1 }.assert().isEqualTo(1)
        bounded.replay("other") { 2 }.assert().isEqualTo(2)
        bounded.replay(null) { 3 }.assert().isEqualTo(3)
        bounded.toString().assert().contains("main")
        QueryStores().all.assert().isEmpty()
        val type = AggregateType("shop", "order")
        QueryStores().unpinned(type).assert().isEqualTo(UnpinnedEvents.ALLOW)
        QueryStores(unpinned = { UnpinnedEvents.REFUSE }).unpinned(type).assert().isEqualTo(UnpinnedEvents.REFUSE)
    }

    private class ReadPoint(val marker: String) : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<ReadPoint>
    }

    @Test
    fun `a replay should preserve caller coroutine context elements across its bulkhead`() = runTest {
        val bounded = QueryStores(mapOf("main" to QueryBulkhead("main", maxConcurrent = 1)))
        // Uncontended path: context element survives directly.
        withContext(ReadPoint("direct")) {
            bounded.replay("main") { coroutineContext[ReadPoint.Key]?.marker }
        }.assert().isEqualTo("direct")

        // Queued path: waiter suspended on the bulkhead semaphore still wakes with its own element.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = async {
            bounded.replay("main") {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val waiter = async {
            withContext(ReadPoint("queued")) {
                bounded.replay("main") { coroutineContext[ReadPoint.Key]?.marker }
            }
        }
        release.complete(Unit)
        holder.await()
        waiter.await().assert().isEqualTo("queued")
    }

    @Test
    fun `a store's writes should press when its adaptive bound's last period pressed`() {
        val bulkhead = QueryBulkhead("main", 2)
        var waiting = 1
        val limit = AdaptiveQueryLimit(bulkhead, { WritePressureSample(10, null, null, waiting) })
        val bounded = QueryStores(mapOf("main" to bulkhead, "reports" to QueryBulkhead("reports", 1)), listOf(limit))
        bounded.pressed("main").assert().isFalse()
        limit.evaluate()
        bounded.pressed("main").assert().isTrue()
        // A store whose bound does not adapt, another, or none: nothing presses.
        bounded.pressed("reports").assert().isFalse()
        bounded.pressed("other").assert().isFalse()
        bounded.pressed(null).assert().isFalse()
        waiting = 0
        limit.evaluate()
        bounded.pressed("main").assert().isFalse()
    }

    /** A store; an `acme` one is queried, over a pool of 24 connections its appends share: 6 at once, up to 12. */
    private fun store(name: String, type: String): Store = object : Store(StoreConfig.of(name, type)) {
        private val queries = object : StoreQueries {
            override suspend fun readsReplica(): Boolean = false
        }
        private val pool = object : StorePool {
            override val queryConnections: Int = 24
            override val sharedWithAppends: Boolean = true
            override fun waitingForConnection(): Int? = null
        }

        override val location: Any = Any()
        override val durable: Boolean = true

        override suspend fun probe() = Unit

        override fun <F : Any> facet(type: Class<F>): F? = when {
            this.type != "acme" -> null
            type == StoreQueries::class.java -> type.cast(queries)
            type == StorePool::class.java -> type.cast(pool)
            else -> null
        }

        override fun openCheckpoints() = error("unused")

        override fun openLeases() = error("unused")

        override fun openLedger() = error("unused")

        override fun openReservations() = error("unused")

        override fun openLog(context: String, partitions: Int) = error("unused")

        override fun openSnapshots(context: String) = error("unused")

        override fun openTimers(context: String, partitions: Int) = error("unused")
    }
}
