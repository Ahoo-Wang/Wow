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

package me.ahoo.wow.postgres.query

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.postgres.PostgresFormat
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.query.store.StoreQueryOptions
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * What the snapshot and the `events` queries of a PostgreSQL store answer when the `DataSource` its
 * `query-data-source` names does not see their table (#10345): where the store's own holds it, that is another
 * database, another schema or a replica behind, so the query is refused, naming the option; where the store has no
 * such table either, nothing was written, and the answer is empty.
 */
class PostgresUnseenTableTest {
    private val type = AggregateType("it_" + UUID.randomUUID().toString().replace("-", "").take(12), "order")
    private val opened = mutableListOf<HikariDataSource>()

    /** Reads another schema than the store writes: it holds none of the store's tables. */
    private val elsewhere: DataSource by lazy { PostgresFixture.isolated("reads").also { opened += it } }

    @AfterEach
    fun close() = opened.forEach(HikariDataSource::close)

    @ParameterizedTest(name = "{0} under {1}")
    @MethodSource("models")
    fun `a table the store holds and its query-data-source does not see should be refused by the option's name`(
        model: Model,
        ddl: Ddl,
    ): Unit = runBlocking {
        write()
        // The store's own DataSource answers the same queries.
        queries(store(ddl), model).forEach { (name, query) ->
            query().assert().describedAs(name).isEqualTo(1L)
        }
        queries(store(ddl, elsewhere), model).forEach { (name, query) ->
            val refused = runCatching { query() }
            refused.exceptionOrNull().assert().describedAs("$name: $refused")
                .isInstanceOf(QueryDatasetUnavailableException::class.java)
            refused.exceptionOrNull()!!.message.assert().contains("[$type]").contains("query-data-source")
                .doesNotContain("removed from their store")
        }
    }

    @ParameterizedTest(name = "{0} under {1}")
    @MethodSource("models")
    fun `a table neither the store nor its query-data-source holds should be answered as empty`(
        model: Model,
        ddl: Ddl,
    ): Unit = runBlocking {
        queries(store(ddl, elsewhere), model).forEach { (name, query) ->
            query().assert().describedAs(name).isZero()
        }
        // Asking made nothing.
        listOf(tables.base, model.table(type)).forEach { table ->
            PostgresFixture.dataSource.connection.use { PostgresFormat.tableExists(it, table) }.assert().isFalse()
        }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a snapshot table removed under its record should be refused as removed, whatever the query-data-source sees`(
        ddl: Ddl,
    ): Unit = runBlocking {
        write()
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE ${tables.snapshot}") }
        }
        queries(store(ddl, elsewhere), Model.SNAPSHOT).forEach { (name, query) ->
            val refused = runCatching { query() }
            refused.exceptionOrNull().assert().describedAs("$name: $refused")
                .isInstanceOf(QueryDatasetUnavailableException::class.java)
            refused.exceptionOrNull()!!.message.assert().contains("[$type]").contains("removed from their store")
                .doesNotContain("query-data-source")
        }
    }

    @ParameterizedTest(name = "{0} under {1}")
    @MethodSource("models")
    fun `a table made while a query of it ran should be answered as empty, not refused`(
        model: Model,
        ddl: Ddl,
    ): Unit = runBlocking {
        // The query's DataSource sees what the store's does; the table is made between the query and what it asks.
        var made = false
        val own = object : DataSource by PostgresFixture.dataSource {
            override fun getConnection(): Connection {
                if (!made) {
                    made = true
                    runBlocking { write() }
                }
                return PostgresFixture.dataSource.connection
            }
        }
        val reads = object : DataSource by PostgresFixture.dataSource {}
        val store = PostgresStore(StoreConfig.of("orders", PostgresStoreProvider.TYPE, ddl = ddl), own, reads)
        queries(store, model).getValue("count")().assert().isZero()
        made.assert().isTrue()
        // The next one is answered from it.
        queries(store, model).getValue("count")().assert().isEqualTo(1L)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a store that queries its own DataSource should ask it nothing more of a log table not made yet`(
        ddl: Ddl,
    ): Unit = runBlocking {
        val borrowed = AtomicInteger()
        val counted = object : DataSource by PostgresFixture.dataSource {
            override fun getConnection(): Connection =
                PostgresFixture.dataSource.connection.also { borrowed.incrementAndGet() }
        }
        val count = queries(store(ddl, counted, own = counted), Model.EVENTS).getValue("count")
        val before = borrowed.get()
        count().assert().isZero()
        // The query's own connection, and none to look for the table where it was just missed.
        (borrowed.get() - before).assert().isEqualTo(1)
    }

    private val tables = PostgresSnapshotTables(type.context, type.name)

    private fun store(
        ddl: Ddl,
        reads: DataSource = PostgresFixture.dataSource,
        own: DataSource = PostgresFixture.dataSource,
    ) = PostgresStore(StoreConfig.of("orders", PostgresStoreProvider.TYPE, ddl = ddl), own, reads)

    /** One stream and its snapshot, their tables made and recorded as a node makes them. */
    private suspend fun write() {
        val ref = type.ref("tenant", "a")
        val stream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c-a",
            requestId = "r-a",
            commandType = "${type.context}.order.Create",
            commitTime = 1,
            events = listOf(EventRecord("${type.context}.order.Created", 1, "{}")),
            scope = Scope("u", "s"),
        )
        val log = PostgresFixture.log(1, type.context, listOf(type.name))
        log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val snapshots = store(Ddl.AUTO).snapshots(type.context)
        snapshots.rebuilds.prepare(type)
        snapshots.rebuilds.replace(type, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
        snapshots.save(QueryFixtures.snapshot(type, "a", """{"status":"NEW"}""")).written.assert().isTrue()
    }

    /** The list, the count and the groups of [model] in [store], each as how many records it answers. */
    private suspend fun queries(store: PostgresStore, model: Model): Map<String, suspend () -> Long> {
        val facet = checkNotNull(store.facet<StoreQueries>())
        val options = StoreQueryOptions.of(store.config.ddl)
        val binding = checkNotNull(
            when (model) {
                Model.SNAPSHOT -> checkNotNull(facet.snapshots(options)).binding(type)
                Model.EVENTS -> checkNotNull(facet.events(options)).binding(type)
            },
        )
        val schema = when (model) {
            Model.SNAPSHOT -> QueryFixtures.schema(type, binding.storage)
            Model.EVENTS -> QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(QueryModelRef.Events(type)), binding.storage)
                .schema()
        }
        val groups = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(QueryField(model.group), "key")),
            metrics = listOf(AggregationMetric.Count("count")),
        )
        val backend = binding.backend
        val admission = QueryAdmission.Trusted
        return mapOf(
            "list" to { backend.list(admission.list(ListQuery(), schema)).toList().size.toLong() },
            "count" to { backend.countBounded(admission.count(CountQuery(), schema)).count },
            "groups" to {
                backend.aggregate(admission.aggregate(groups, schema)).toList()
                    .sumOf { it.path("count").longValue() }
            },
        )
    }

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(type.name, state = StateManifest(Manifest.schemaRef("it.State"))),
                ),
            ),
        ),
        defs = mapOf("it.State" to mapOf("type" to "object")),
    )

    /** A model of the store's queries, a field to group it by, and its table. */
    enum class Model(val group: String, val table: (AggregateType) -> String) {
        SNAPSHOT("state.status", { PostgresSnapshotTables(it.context, it.name).base }),
        EVENTS("commandType", { PostgresQueryIndexes.logTable(it.context, it.name).trim('"') }),
    }

    private companion object {
        @JvmStatic
        fun models(): List<Arguments> =
            Model.entries.flatMap { model -> Ddl.entries.map { ddl -> Arguments.of(model, ddl) } }
    }
}
