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

package me.ahoo.wow.elasticsearch.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.dsl.FilterDsl
import me.ahoo.wow.api.query.dsl.aggregationQuery
import me.ahoo.wow.api.query.dsl.filter
import me.ahoo.wow.api.query.dsl.sort
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryModelSchemaProvider
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * A snapshot's schedules against a real cluster: no key adds a field to the index, so any number of them is saved
 * (#10752), a key is queried from the first schedule set under it, by the schema a node loaded before (#10753), and
 * every filter, sort, cursor and projection of a key reads that key's entry of the `nested` array alone.
 */
class ElasticsearchScheduleStorageAndQueryTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val index = ElasticsearchFixture.names.snapshots(type.context, type.name)
    private val store by lazy { ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore }
    private val queries = node()

    /** The snapshot queries of a node of its own. */
    private fun node() = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)

    private fun provider(queries: ElasticsearchSnapshotQueries): QueryModelSchemaProvider =
        DefaultQueryModelSchemaProvider(
            QuerySchemaContext(QueryModelRef.Snapshot(type)),
            emptyList(),
            queries.binding(type).storage,
        )

    private fun snapshot(id: String, schedules: Map<String, ScheduleRule>) = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = 1,
        schemaFingerprint = "it",
        state = """{"id":"$id"}""",
        firstEventTime = 1,
        lastEventTime = 1,
        schedules = schedules,
        appendId = "append-1",
    )

    private suspend fun fieldCount(): Int =
        ElasticsearchIndexMappingResolver(ElasticsearchFixture.client).refresh(index).fieldCount

    private suspend fun records(query: ListQuery, schema: QueryModelSchema): List<ObjectNode> =
        queries.binding(type).backend.list(QueryAdmission.Trusted.list(query, schema)).toList()

    private suspend fun ids(filter: FilterExpression, schema: QueryModelSchema): List<String> =
        records(ListQuery(filter), schema).map { it.id() }

    private suspend fun sorted(sort: List<Sort>, schema: QueryModelSchema): List<String> =
        records(ListQuery(MatchAllFilter, sort = sort), schema).map { it.id() }

    private fun ObjectNode.id(): String = path("aggregateId").stringValue()

    /** Saves [SCHEDULED] and answers the schema a node then loads. */
    private suspend fun scheduled(): QueryModelSchema {
        store.saveAll(SCHEDULED.map { (id, schedules) -> snapshot(id, schedules) }).map { it.written }
            .assert().containsOnly(true)
        return provider(queries).schema()
    }

    @Test
    fun `hundreds of keys should add no field and refuse no snapshot (#10752)`(): Unit = runBlocking {
        store.prepare(type)
        fieldCount().assert().isEqualTo(FIELDS)
        val outcomes = (0 until SNAPSHOTS)
            .map { n -> snapshot("o-$n", mapOf("remind-$n" to ScheduleRule.After.of(1_000))) }
            .chunked(BATCH)
            .flatMap { store.saveAll(it) }
        outcomes.assert().hasSize(SNAPSHOTS)
        outcomes.filterNot { it.written }.assert().isEmpty()
        fieldCount().assert().isEqualTo(FIELDS)

        val schema = provider(queries).schema()
        ids(EqualFilter(QueryField("schedules.remind-399.millis"), 1_000), schema).assert().containsExactly("o-399")
        fieldCount().assert().isEqualTo(FIELDS)
    }

    @Test
    fun `a key should be queried by the schema loaded before anything was scheduled (#10753)`(): Unit = runBlocking {
        queries.indexes.prepare(type)
        val before = provider(queries)
        val loaded = before.schema()
        loaded.provisional.assert().isFalse()

        store.save(snapshot("o-1", mapOf("pay" to ScheduleRule.After.of(60_000)))).written.assert().isTrue()
        store.save(snapshot("o-2", emptyMap())).written.assert().isTrue()

        before.schema().assert().isSameAs(loaded)
        listOf(before, provider(node())).forEach { provider ->
            val schema = provider.schema()
            val delay = QueryField("schedules.pay.millis")
            ids(EqualFilter(delay, 60_000), schema).assert().containsExactly("o-1")
            ids(GreaterThanFilter(delay, 59_999), schema).assert().containsExactly("o-1")
            ids(GreaterThanFilter(delay, 60_000), schema).assert().isEmpty()
        }
    }

    @Test
    fun `a filter should read the entry of its key, and a negation match a record without it`(): Unit = runBlocking {
        val schema = scheduled()
        suspend fun matches(vararg ids: String, block: FilterDsl.() -> Unit) {
            val filter = filter(block)
            ids(filter, schema).assert().describedAs("$filter").containsExactlyInAnyOrder(*ids)
        }
        matches("pay") { PAY_DELAY between 500..2_000 }
        matches("both", "pay") { "schedules.pay.type" isIn listOf("after", "cron") }
        matches("daily") { "schedules.daily.timeZone".containsText("shanghai", StringComparison.CASE_INSENSITIVE) }
        matches("daily") { "schedules.daily.expression".startsWithText("0 0 9") }
        matches("both", "pay", "dotted") { SHIP_TIME.beforeNow() }
        // A flattened object would answer `daily`, whose cron rule is under another key.
        matches { "schedules.pay.type" eq "cron" }

        matches("both", "dotted", "daily", "none") { PAY_DELAY ne 1_000 }
        matches("dotted", "daily", "none") { PAY_DELAY notIn listOf(1_000, 60_000) }
        matches("dotted", "daily", "none") { PAY_DELAY.isNull() }
        matches("both", "pay") { PAY_DELAY.exists() }
        matches("dotted", "daily", "none") { "schedules.pay".isNull() }
        matches("dotted", "daily", "none") { "schedules.pay".notExists() }
        matches("both", "pay") { "schedules.pay".exists() }

        // Every snapshot holds its schedules, an empty map when it has none.
        matches(*SCHEDULED.keys.toTypedArray()) { "schedules".exists() }
        matches(*SCHEDULED.keys.toTypedArray()) { "schedules".isNotNull() }
        matches { "schedules".isNull() }

        // Two keys are two entries: no one entry meets both conditions.
        matches("pay") {
            PAY_DELAY gte 1_000
            SHIP_TIME gt 6_000
        }
    }

    @Test
    fun `a key that holds a dot should be stored and read back, and no path name it`(): Unit = runBlocking {
        val schema = scheduled()
        checkNotNull(store.load(type.ref("tenant", "dotted"))).schedules.assert()
            .isEqualTo(SCHEDULED.getValue("dotted"))
        val path = QueryField("schedules.pay.eu.millis")
        assertThrows<QuerySchemaValidationException> { ids(EqualFilter(path, 1_000), schema) }
            .violation.assert().isInstanceOf(QueryViolation.UnknownField::class.java)
    }

    @Test
    fun `sorts and cursors should order by each key's own entry, a record without it as missing`(): Unit = runBlocking {
        val schema = scheduled()
        sorted(
            sort {
                PAY_DELAY.asc()
                "aggregateId".asc()
            },
            schema,
        ).assert().containsExactly("daily", "dotted", "none", "pay", "both")
        sorted(
            sort {
                PAY_DELAY.desc()
                "aggregateId".asc()
            },
            schema,
        ).assert().containsExactly("both", "pay", "daily", "dotted", "none")
        sorted(
            sort {
                SHIP_TIME.desc()
                PAY_DELAY.asc()
                "aggregateId".asc()
            },
            schema,
        ).assert().containsExactly("pay", "both", "dotted", "daily", "none")

        val pages = mutableListOf<List<String>>()
        var cursor: String? = null
        do {
            val query = CursorQuery(
                sort = sort {
                    PAY_DELAY.asc()
                    SHIP_TIME.asc()
                },
                size = 2,
                cursor = cursor,
            )
            val page = queries.binding(type).backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
            pages += page.list.map { it.id() }
            cursor = page.nextCursor
        } while (cursor != null && pages.size < SCHEDULED.size)
        pages.assert().containsExactly(listOf("daily", "none"), listOf("dotted", "pay"), listOf("both"))
    }

    @Test
    fun `a projection should show the schedules as the map of their keys`(): Unit = runBlocking {
        val schema = scheduled()
        suspend fun project(id: String, vararg paths: String): String = records(
            ListQuery(AggregateIdFilter(id), Projection(include = paths.map { QueryField(it) })),
            schema,
        ).single().toString()

        project("both", PAY_DELAY).assert().isEqualTo("""{"schedules":{"pay":{"millis":60000}}}""")
        project("dotted", "schedules").assert().isEqualTo(
            """{"schedules":{"pay.eu":{"type":"after","millis":1000},"ship":{"type":"at","epochMillis":1000}}}""",
        )
        project("none", "schedules").assert().isEqualTo("""{"schedules":{}}""")
    }

    @Test
    fun `an aggregation should filter by a schedule and refuse to group, measure or order by one`(): Unit = runBlocking {
        val schema = scheduled()
        val row = queries.binding(type).backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                aggregationQuery {
                    count("all")
                    count("delayed") { PAY_DELAY gte 1_000 }
                },
                schema,
            ),
        ).toList().single()
        row.path("all").longValue().assert().isEqualTo(SCHEDULED.size.toLong())
        row.path("delayed").longValue().assert().isEqualTo(2L)

        listOf(
            aggregationQuery {
                terms("schedules.pay.type", "type")
                count("orders")
            },
            aggregationQuery { max(PAY_DELAY, "longest") },
        ).forEach { query ->
            assertThrows<QuerySchemaValidationException> { QueryAdmission.Trusted.aggregate(query, schema) }
                .violation.assert().isInstanceOf(QueryViolation.UnsupportedCapability::class.java)
        }
        val latest = QueryAdmission.Trusted.aggregate(
            aggregationQuery { last("version", "latest", orderBy = SHIP_TIME) },
            schema,
        )
        assertThrows<QuerySchemaValidationException> { queries.binding(type).backend.aggregate(latest).toList() }
            .violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
    }

    private companion object {
        const val PAY_DELAY = "schedules.pay.millis"
        const val SHIP_TIME = "schedules.ship.epochMillis"

        /** The fields of a snapshot index that maps no state and holds no access attribute. */
        const val FIELDS = 34
        const val SNAPSHOTS = 400
        const val BATCH = 20

        /** The schedules of each snapshot, by its aggregate id. */
        val SCHEDULED: Map<String, Map<String, ScheduleRule>> = linkedMapOf(
            "both" to mapOf("pay" to ScheduleRule.After.of(60_000), "ship" to ScheduleRule.At.of(5_000)),
            "pay" to mapOf("pay" to ScheduleRule.After.of(1_000), "ship" to ScheduleRule.At.of(9_000)),
            "dotted" to mapOf("pay.eu" to ScheduleRule.After.of(1_000), "ship" to ScheduleRule.At.of(1_000)),
            "daily" to mapOf("daily" to ScheduleRule.Cron.of("0 0 9 * * *", "Asia/Shanghai")),
            "none" to emptyMap(),
        )
    }
}
