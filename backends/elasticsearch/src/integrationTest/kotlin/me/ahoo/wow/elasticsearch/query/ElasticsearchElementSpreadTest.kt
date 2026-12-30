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

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient
import co.elastic.clients.elasticsearch.core.SearchRequest
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.awaitElasticsearch
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.spec.MetricSpec
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import tools.jackson.databind.node.ObjectNode
import kotlin.math.sqrt

/**
 * VARIANCE and STDDEV of groups of elements, each a scripted metric that keeps a state per bucket, on an index of one
 * segment: in every page of a composite, in a native top-N with its null group, and under a root group. The prices are
 * a few apart and far from zero, so a value counted in another group's state, or left out, shows.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ElasticsearchElementSpreadTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val index = ElasticsearchFixture.names.snapshots(type.context, type.name)
    private val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)

    /** A line of the order [order]; [price] is what it costs above [BASE_PRICE]. */
    private class Line(val order: Int, val sku: String?, val price: Int?) {
        val status: String = if (order % 2 == 0) PAID else SHIPPED
    }

    /** What the row of a group of [lines] is to answer. */
    private class Group(val status: String?, val sku: String?, lines: List<Line>) {
        val n: Long = lines.size.toLong()
        val variance: Double? = lines.mapNotNull { it.price }.takeIf { it.isNotEmpty() }?.let { prices ->
            val mean = prices.average()
            prices.sumOf { (it - mean) * (it - mean) } / prices.size
        }
    }

    /** `S00` has one line, `S01` two and so on, each in an order of its own; the last group's name no SKU. */
    private val lines: List<Line> = (0 until SKUS).flatMap { sku ->
        (0..sku).map { i ->
            Line(
                order = (sku + i) % ORDERS,
                sku = "S${sku.toString().padStart(2, '0')}".takeIf { sku < SKUS - 1 },
                price = (1 + i % 5).takeIf { sku != UNPRICED },
            )
        }
    }

    private fun order(order: Int): SnapshotRecord {
        val held = lines.filter { it.order == order }.joinToString(",") { line ->
            val sku = line.sku?.let { "\"$it\"" }
            val price = line.price?.let { BASE_PRICE + it }
            """{"sku":$sku,"price":$price,"quantity":1}"""
        }
        val status = if (order % 2 == 0) PAID else SHIPPED
        return SnapshotRecord.of(
            ref = type.ref("tenant", "o$order"),
            version = 1,
            schemaFingerprint = "it",
            state = """{"name":"o$order","status":"$status","createdAt":$T0,"lines":[$held]}""",
            scope = Scope("owner"),
            firstEventTime = T0,
            lastEventTime = T0 + order,
        )
    }

    private val schema: QueryModelSchema by lazy {
        runBlocking {
            val store = ElasticsearchFixture.store().snapshots(type.context) as ElasticsearchSnapshotStore
            store.createIndex(type.name)
            val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
            val provider = DefaultQueryModelSchemaProvider(
                context,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, QueryBackendSpec.DECLARATION)))),
                queries.binding(type).storage,
            )
            provider.schema()
            for (orderNumber in 0 until ORDERS) {
                store.save(order(orderNumber))
            }
            val indices = ElasticsearchFixture.client.indices()
            indices.forcemerge { it.index(index).maxNumSegments(1L) }.awaitElasticsearch()
            indices.refresh { it.index(index) }.awaitElasticsearch()
            provider.schema()
        }
    }

    private fun backend(
        client: ElasticsearchAsyncClient,
        batchSize: Int = DEFAULT_SEARCH_BATCH_SIZE,
    ) = ElasticsearchQueryBackend(QueryModelRef.Snapshot(type), client, index, SnapshotDocuments, batchSize)

    /** The spread of the lines of each SKU, of the orders in [status] or of all, under [root] when it is given. */
    private fun spread(
        status: String?,
        sort: List<Sort>,
        limit: Int,
        root: AggregationGroup? = null,
    ) = AggregationQuery(
        filter = status?.let { EqualFilter(STATUS, it) } ?: MatchAllFilter,
        elements = listOf(AggregationElement(QueryField("state.lines"))),
        groupBy = listOfNotNull(root, AggregationGroup.Terms(QueryField("sku"), "sku")),
        metrics = listOf(
            AggregationMetric.Count("n"),
            AggregationMetric.Numeric(AggregationFunction.STDDEV, PRICE, "stddev"),
            AggregationMetric.Numeric(AggregationFunction.VARIANCE, PRICE, "variance"),
        ),
        sort = sort,
        limit = limit,
    )

    private fun rows(backend: QueryBackend, query: AggregationQuery): List<ObjectNode> = runBlocking {
        backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList()
    }

    /** The groups by SKU of the lines of the orders in [status], or of all, in no order. */
    private fun groups(status: String?): List<Group> = lines.filter { status == null || it.status == status }
        .groupBy { it.sku }
        .map { (sku, held) -> Group(null, sku, held) }

    private fun ObjectNode.text(name: String): String? =
        path(name).takeUnless { it.isNull || it.isMissingNode }?.stringValue()

    private fun List<ObjectNode>.assertAnswers(expected: List<Group>) {
        map { Triple(it.text("status"), it.text("sku"), it.path("n").longValue()) }.assert()
            .isEqualTo(expected.map { Triple(it.status, it.sku, it.n) })
        zip(expected) { row, group ->
            row.assertMetric("variance", group, group.variance)
            row.assertMetric("stddev", group, group.variance?.let(::sqrt))
        }
    }

    private fun ObjectNode.assertMetric(name: String, group: Group, expected: Double?) {
        val metric = path(name)
        val description = "$name of ${group.sku} in ${group.status}: $metric, not $expected"
        if (expected == null) {
            metric.isNull.assert().describedAs(description).isTrue()
        } else {
            (metric.doubleValue() - expected).assert().describedAs(description).isBetween(-TOLERANCE, TOLERANCE)
        }
    }

    @Test
    fun `each page of a composite answers the spread of its own groups`() {
        listOf(null, PAID).forEach { status ->
            val client = spyk(ElasticsearchFixture.client)
            rows(backend(client, batchSize = 6), spread(status, listOf(BY_SKU), limit = SKUS))
                .assertAnswers(groups(status).sortedBy { it.sku })
            // Pages of 6, 6, 6 and 2 groups.
            verify(exactly = 4) { client.search(any<SearchRequest>(), Map::class.java) }
        }
    }

    @Test
    fun `a native top-N answers the spread of the groups it ranks first`() {
        schema.storage.aggregation.termsTopN.assert().contains(MetricSpec.COUNT)
        listOf(null, PAID).forEach { status ->
            val query = spread(status, listOf(Sort(QueryField("n"), Sort.Direction.DESC), BY_SKU), limit = 3)
            // Of the paid lines, the null group ties with S18 on the count, and S16 with S17 for the last place.
            val first = groups(status).sortedWith(compareByDescending<Group> { it.n }.thenBy { it.sku }).take(3)
            rows(queries.binding(type).backend, query).assertAnswers(first)

            // The storage ranks them itself, in one search: these rows come before the core orders or cuts any.
            val client = spyk(ElasticsearchFixture.client)
            val admitted = QueryAdmission.Trusted.aggregate(query, schema)
            runBlocking { backend(client).aggregate(admitted, GroupWindow.First(3)).toList() }.assertAnswers(first)
            verify(exactly = 1) { client.search(any<SearchRequest>(), Map::class.java) }
        }
    }

    @Test
    fun `the groups under a root group answer the spread of their own lines`() {
        val status = AggregationGroup.Terms(STATUS, "status", scope = AggregationGroupScope.ROOT)
        val sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC), BY_SKU)
        val expected = lines.groupBy { it.status to it.sku }
            .map { (key, held) -> Group(key.first, key.second, held) }
            .sortedWith(compareBy<Group> { it.status }.thenBy { it.sku })
        rows(queries.binding(type).backend, spread(null, sort, limit = 40, root = status)).assertAnswers(expected)
    }

    private companion object {
        const val ORDERS = 30

        /** The groups by SKU, that of the lines without one among them. */
        const val SKUS = 20

        /** The SKU whose lines have no price. */
        const val UNPRICED = 3
        const val BASE_PRICE = 1_000_000_000L
        const val PAID = "PAID"
        const val SHIPPED = "SHIPPED"
        const val TOLERANCE = 1.0E-5
        const val T0 = 1_700_000_000_000L
        val STATUS = QueryField("state.status")
        val PRICE = AggregationExpression.Field(QueryField("price"))
        val BY_SKU = Sort(QueryField("sku"), Sort.Direction.ASC)
        val SnapshotDocuments = object : ElasticsearchQueryDocuments {
            override val payload: String = ElasticsearchSnapshotDocuments.STATE
            override fun record(source: ObjectNode): ObjectNode = ElasticsearchSnapshotDocuments.record(source)
        }
    }
}
