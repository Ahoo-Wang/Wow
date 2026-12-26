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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.elasticsearch.ElasticsearchFixture
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode

/**
 * Unexercised Elasticsearch aggregation-group paths (#8001), compared directly against the in-memory reference:
 * - Native top-N `_key` tie direction in `precedes` (count ties with null group, ascending and descending);
 * - Native top-N `orderValue` for filtered count, distinct count, and filtered distinct count;
 * - Native top-N with `elements` (`plan.elementAggregations(inner)`);
 * - Inner groups with an expression group as an inner group (a runtime field under `missingAggregation`).
 */
class ElasticsearchAggregationGroupEdgesTest {
    private val type = AggregateType(ElasticsearchFixture.newContext(), "order")
    private val queries = ElasticsearchSnapshotQueries(ElasticsearchFixture.client, ElasticsearchFixture.names)
    private val esBackend get() = queries.binding(type).backend

    private fun order(id: String, state: String, time: Long): SnapshotRecord = SnapshotRecord.of(
        ref = type.ref("tenant", id),
        version = 1,
        schemaFingerprint = "it",
        state = state,
        scope = Scope("owner"),
        firstEventTime = T0,
        lastEventTime = time,
    )

    private val records: List<SnapshotRecord> by lazy {
        listOf(
            // Status "A": 2 orders (1 with amount > 15, distinct quantities: {1, 2})
            order(
                "o1",
                """{"name":"One","status":"A","amount":10,"quantity":1,"createdAt":$T0,""" +
                    """"lines":[{"sku":"X","price":10,"quantity":2},{"price":5,"quantity":1}]}""",
                T0,
            ),
            order(
                "o2",
                """{"name":"Two","status":"A","amount":20,"quantity":2,"createdAt":${T0 + DAY},""" +
                    """"lines":[{"sku":"Y","price":10,"quantity":2},{"sku":"X","quantity":3}]}""",
                T0 + DAY,
            ),
            // Status "B": 2 orders (2 with amount > 15, distinct quantities: {1})
            order(
                "o3",
                """{"name":"Three","status":"B","amount":25,"quantity":1,"createdAt":${T0 + 2 * DAY},""" +
                    """"lines":[{"sku":"X","price":15,"quantity":1}]}""",
                T0 + 2 * DAY,
            ),
            order(
                "o4",
                """{"name":"Four","status":"B","amount":30,"quantity":1,"createdAt":${T0 + 3 * DAY},""" +
                    """"lines":[{"sku":"Z","price":5,"quantity":2},{"quantity":1}]}""",
                T0 + 3 * DAY,
            ),
            // Status null: 2 orders (1 with amount > 15, distinct quantities: {1, 2}) — ties with "A" on count, filtered count, and distinct count!
            order(
                "o5",
                """{"name":"Five","amount":12,"quantity":1,"createdAt":${T0 + 4 * DAY},""" +
                    """"lines":[{"sku":"Y","price":10,"quantity":1}]}""",
                T0 + 4 * DAY,
            ),
            order(
                "o6",
                """{"name":"Six","amount":22,"quantity":2,"createdAt":${T0 + 5 * DAY},""" +
                    """"lines":[{"price":20,"quantity":1},{"sku":"Z","price":5,"quantity":2}]}""",
                T0 + 5 * DAY,
            ),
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
            records.forEach { store.save(it) }
            provider.schema()
        }
    }

    private val referenceBackend by lazy {
        InMemoryQueryStorage().also { storage -> records.forEach(storage::save) }.binding(type).backend
    }

    private fun verifyMatchesReference(query: AggregationQuery): List<ObjectNode> = runBlocking {
        val admitted = QueryAdmission.Trusted.aggregate(query, schema)
        val actual = esBackend.aggregate(admitted).toList()
        val expected = referenceBackend.aggregate(admitted).toList()
        actual.map { it.toString() }.assert().isEqualTo(expected.map { it.toString() })
        actual
    }

    @Test
    fun `native top-N breaks count ties with the null group in both key directions (#8001)`() {
        // Count is 2 for "A", "B", and null.
        // ASC key: null comes first -> top 2 are [null, "A"].
        val ascRows = verifyMatchesReference(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(
                    Sort(QueryField("n"), Sort.Direction.DESC),
                    Sort(QueryField("status"), Sort.Direction.ASC),
                ),
                limit = 2,
            ),
        )
        ascRows.map { it.get("status").takeUnless { n -> n.isNull }?.stringValue() }.assert()
            .containsExactly(null, "A")

        // DESC key: null comes last -> top 2 are ["B", "A"], top 3 are ["B", "A", null].
        val descTop2 = verifyMatchesReference(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(
                    Sort(QueryField("n"), Sort.Direction.DESC),
                    Sort(QueryField("status"), Sort.Direction.DESC),
                ),
                limit = 2,
            ),
        )
        descTop2.map { it.get("status").stringValue() }.assert().containsExactly("B", "A")

        val descTop3 = verifyMatchesReference(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(
                    Sort(QueryField("n"), Sort.Direction.DESC),
                    Sort(QueryField("status"), Sort.Direction.DESC),
                ),
                limit = 3,
            ),
        )
        descTop3.map { it.get("status").takeUnless { n -> n.isNull }?.stringValue() }.assert()
            .containsExactly("B", "A", null)
    }

    @Test
    fun `native top-N ranks null group by filtered count, distinct count, and filtered distinct count (#8001)`() {
        // Filtered count (amount > 15): B=2, null=1, A=1 -> ASC tie gives [B, null], DESC tie gives [B, A].
        val filteredCountAsc = verifyMatchesReference(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    AggregationMetric.Count("high", GreaterThanFilter(QueryField("state.amount"), 15)),
                ),
                sort = listOf(
                    Sort(QueryField("high"), Sort.Direction.DESC),
                    Sort(QueryField("status"), Sort.Direction.ASC),
                ),
                limit = 2,
            ),
        )
        filteredCountAsc.map { it.get("status").takeUnless { n -> n.isNull }?.stringValue() }.assert()
            .containsExactly("B", null)

        // Unfiltered distinct count of quantity: null=2, A=2, B=1 -> ASC tie gives [null, A], DESC tie gives [A, null].
        val distinctAsc = verifyMatchesReference(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    AggregationMetric.DistinctCount(AggregationExpression.Field(QueryField("state.quantity")), "qty"),
                ),
                sort = listOf(
                    Sort(QueryField("qty"), Sort.Direction.DESC),
                    Sort(QueryField("status"), Sort.Direction.ASC),
                ),
                limit = 2,
            ),
        )
        distinctAsc.map { it.get("status").takeUnless { n -> n.isNull }?.stringValue() }.assert()
            .containsExactly(null, "A")

        // Filtered distinct count (amount > 15): B=1, null=1, A=1 -> ASC tie gives [null, A].
        val filteredDistinct = verifyMatchesReference(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                metrics = listOf(
                    AggregationMetric.DistinctCount(
                        AggregationExpression.Field(QueryField("state.quantity")),
                        "highQty",
                        GreaterThanFilter(QueryField("state.amount"), 15),
                    ),
                ),
                sort = listOf(
                    Sort(QueryField("highQty"), Sort.Direction.DESC),
                    Sort(QueryField("status"), Sort.Direction.ASC),
                ),
                limit = 2,
            ),
        )
        filteredDistinct.map { it.get("status").takeUnless { n -> n.isNull }?.stringValue() }.assert()
            .containsExactly(null, "A")
    }

    @Test
    fun `native top-N inside elements includes and ranks the null group (#8001)`() {
        // Lines skus: X=3, null=3 (o1, o4, o6), Y=2, Z=2.
        // ASC tie on count=3: [null, X]. DESC tie on count=3: [X, null].
        val ascRows = verifyMatchesReference(
            AggregationQuery(
                elements = listOf(AggregationElement(QueryField("state.lines"))),
                groupBy = listOf(AggregationGroup.Terms(QueryField("sku"), "sku")),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(
                    Sort(QueryField("n"), Sort.Direction.DESC),
                    Sort(QueryField("sku"), Sort.Direction.ASC),
                ),
                limit = 2,
            ),
        )
        ascRows.map { it.get("sku").takeUnless { n -> n.isNull }?.stringValue() }.assert()
            .containsExactly(null, "X")

        // Filtered count inside elements (quantity == 2): X=1, Y=1, Z=2, null=0 -> top 3 [Z, X, Y].
        verifyMatchesReference(
            AggregationQuery(
                elements = listOf(AggregationElement(QueryField("state.lines"))),
                groupBy = listOf(AggregationGroup.Terms(QueryField("sku"), "sku")),
                metrics = listOf(AggregationMetric.Count("two", EqualFilter(QueryField("quantity"), 2))),
                sort = listOf(
                    Sort(QueryField("two"), Sort.Direction.DESC),
                    Sort(QueryField("sku"), Sort.Direction.ASC),
                ),
                limit = 3,
            ),
        )
    }

    @Test
    fun `inner expression group under a root group keeps missing runtime-field values in the null group (#8001)`() {
        val lineTotal = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(QueryField("price")),
            AggregationExpression.Field(QueryField("quantity")),
        )
        // o2 has a line missing `price`, and o4 has a line missing `price` -> runtime field emits nothing -> null group!
        val termsRows = verifyMatchesReference(
            AggregationQuery(
                elements = listOf(AggregationElement(QueryField("state.lines"))),
                groupBy = listOf(
                    AggregationGroup.Terms(QueryField("state.status"), "status", scope = AggregationGroupScope.ROOT),
                    AggregationGroup.Terms(alias = "total", expression = lineTotal),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        termsRows.any { it.path("status").stringValue() == "A" && it.path("total").isNull }.assert().isTrue()
        termsRows.any { it.path("status").stringValue() == "B" && it.path("total").isNull }.assert().isTrue()

        // Also test an expression Histogram as an inner group under a root group.
        val histogramRows = verifyMatchesReference(
            AggregationQuery(
                elements = listOf(AggregationElement(QueryField("state.lines"))),
                groupBy = listOf(
                    AggregationGroup.Terms(QueryField("state.status"), "status", scope = AggregationGroupScope.ROOT),
                    AggregationGroup.Histogram(alias = "band", interval = 10.0, expression = lineTotal),
                ),
                metrics = listOf(AggregationMetric.Count("n")),
            ),
        )
        histogramRows.any { it.path("status").stringValue() == "A" && it.path("band").isNull }.assert().isTrue()
        histogramRows.any { it.path("status").stringValue() == "B" && it.path("band").isNull }.assert().isTrue()
    }

    private companion object {
        const val T0 = 1_700_000_000_000L
        const val DAY = 86_400_000L
    }
}
