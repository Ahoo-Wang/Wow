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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StorePool
import me.ahoo.wow.spi.store.facet
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The values and defaults of the store query SPI (review R3.3-1), and the bounds a store's pool gives its queries. */
class StoreQueriesTest {
    private val type = AggregateType("shop", "order")

    private fun pool(queries: Int?, shared: Boolean) = object : StorePool {
        override val queryConnections: Int? = queries
        override val sharedWithAppends: Boolean = shared
        override fun waitingForConnection(): Int? = null
    }

    @Test
    fun `a store's queries query nothing unless they say so, and a store has no facet unless it says so`() {
        val queries = object : StoreQueries {}
        queries.snapshots(StoreQueryOptions.DEFAULT).assert().isNull()
        queries.events(StoreQueryOptions.DEFAULT).assert().isNull()
        val store = object : Store(StoreConfig.of("a", "acme")) {
            override val location: Any = Any()
            override val durable: Boolean = true

            override suspend fun probe() = Unit

            override fun openCheckpoints() = error("unused")

            override fun openLeases() = error("unused")

            override fun openLedger() = error("unused")

            override fun openReservations() = error("unused")

            override fun openLog(context: String, partitions: Int) = error("unused")

            override fun openSnapshots(context: String) = error("unused")

            override fun openTimers(context: String, partitions: Int) = error("unused")
        }
        store.facet<StoreQueries>().assert().isNull()
        store.facet<StorePool>().assert().isNull()
    }

    @Test
    fun `a pool the appends share should give the queries a quarter, at least two, and the ceiling half`() {
        StoreQueryBounds.maxConcurrent(pool(10, shared = true)).assert().isEqualTo(2)
        StoreQueryBounds.maxConcurrent(pool(4, shared = true)).assert().isEqualTo(2)
        StoreQueryBounds.maxConcurrent(pool(40, shared = true)).assert().isEqualTo(10)
        StoreQueryBounds.ceiling(pool(10, shared = true)).assert().isEqualTo(5)
        StoreQueryBounds.ceiling(pool(4, shared = true)).assert().isEqualTo(2)
    }

    @Test
    fun `a pool of the queries' own should be theirs whole, and an unknown pool the default`() {
        StoreQueryBounds.maxConcurrent(pool(6, shared = false)).assert().isEqualTo(6)
        StoreQueryBounds.ceiling(pool(6, shared = false)).assert().isEqualTo(6)
        StoreQueryBounds.maxConcurrent(pool(null, shared = true)).assert()
            .isEqualTo(StoreQueryBounds.DEFAULT_MAX_CONCURRENT)
        StoreQueryBounds.ceiling(pool(null, shared = false)).assert().isEqualTo(StoreQueryBounds.DEFAULT_MAX_CONCURRENT)
        StoreQueryBounds.maxConcurrent(null).assert().isEqualTo(StoreQueryBounds.DEFAULT_MAX_CONCURRENT)
        StoreQueryBounds.ceiling(null).assert().isEqualTo(StoreQueryBounds.DEFAULT_MAX_CONCURRENT)
    }

    @Test
    fun `snapshot queries manage no index unless they say so`() {
        val storage = InMemoryQueryStorage()
        val queries: IndexedStoreQueries = object : SnapshotStoreQueries {
            override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend> = storage.binding(key)
        }
        val plan = emptyPlan()
        queries.managesIndexes.assert().isFalse()
        queries.prepare(type)
        queries.manageIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queries.inspectIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queries.dropUnplannedIndexes(type, plan).assert().isEmpty()
        queries.binding(type)?.backend?.aggregateType.assert().isEqualTo(type)
    }

    @Test
    fun `events queries manage no index unless they say so`() {
        val queries: IndexedStoreQueries = object : EventStoreQueries {
            override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? = null
        }
        val plan = emptyPlan()
        queries.managesIndexes.assert().isFalse()
        queries.prepare(type)
        queries.manageIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queries.inspectIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queries.dropUnplannedIndexes(type, plan).assert().isEmpty()
    }

    @Test
    fun `indexed queries declaring managesIndexes must implement the index methods`() {
        val queries: IndexedStoreQueries = object : SnapshotStoreQueries {
            override fun binding(key: AggregateType): QueryBackendBinding<QueryBackend>? = null

            override val managesIndexes: Boolean get() = true
        }
        val plan = emptyPlan()
        assertThrows<UnsupportedOperationException> { queries.manageIndexes(type, plan) }
        assertThrows<UnsupportedOperationException> { queries.inspectIndexes(type, plan) }
        assertThrows<UnsupportedOperationException> { queries.dropUnplannedIndexes(type, plan) }
    }

    private fun emptyPlan(): QueryIndexPlan =
        QueryIndexPlan(LogicalQuerySchema(QueryValueSchema(kind = QueryValueKind.OBJECT)), emptyList())

    @Test
    fun `an index report, a build and the options are values`() {
        val build = QueryIndexBuild("b", "pid 7", "building index", 3, 10)
        val report = QueryIndexReport(listOf("a"), listOf("a"), listOf("c"), listOf(build), listOf("d"))
        report.assert().isEqualTo(
            QueryIndexReport(
                listOf("a"),
                listOf("a"),
                listOf("c"),
                listOf(QueryIndexBuild("b", "pid 7", "building index", 3, 10)),
                listOf("d")
            )
        ).isNotEqualTo(QueryIndexReport.NONE)
        report.hashCode().assert().isEqualTo(
            QueryIndexReport(listOf("a"), listOf("a"), listOf("c"), listOf(build), listOf("d")).hashCode()
        )
        report.toString().assert().isEqualTo(
            "QueryIndexReport(created=[a], missing=[a], invalid=[c], building=[QueryIndexBuild(name=b, builder=pid 7, " +
                "phase=building index, done=3, total=10)], unplanned=[d])"
        )
        build.assert().isNotEqualTo(QueryIndexBuild("b", null, null, null, null))
        build.hashCode().assert().isEqualTo(QueryIndexBuild("b", "pid 7", "building index", 3, 10).hashCode())
        val options = StoreQueryOptions.of(Ddl.VALIDATE)
        options.indexDdl.assert().isEqualTo(Ddl.VALIDATE)
        options.assert().isEqualTo(StoreQueryOptions.of(Ddl.VALIDATE)).isNotEqualTo(StoreQueryOptions.DEFAULT)
        options.hashCode().assert().isEqualTo(StoreQueryOptions.of(Ddl.VALIDATE).hashCode())
        options.toString().assert().isEqualTo("StoreQueryOptions(indexDdl=VALIDATE)")
        StoreQueryOptions.DEFAULT.indexDdl.assert().isEqualTo(Ddl.AUTO)
    }
}
