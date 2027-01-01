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

import co.elastic.clients.elasticsearch._types.SortOrder
import co.elastic.clients.elasticsearch._types.mapping.DynamicMapping
import co.elastic.clients.elasticsearch._types.mapping.Property
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.json.JsonpUtils
import co.elastic.clients.json.jackson.JacksonJsonpMapper
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.dsl.FilterDsl
import me.ahoo.wow.api.query.dsl.aggregationQuery
import me.ahoo.wow.api.query.dsl.filter
import me.ahoo.wow.api.query.dsl.sort
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.elasticsearch.query.aggregation.ElasticsearchAggregationCompiler
import me.ahoo.wow.elasticsearch.query.schema.ElasticsearchQuerySchemaAdapter
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotDocuments
import me.ahoo.wow.elasticsearch.snapshot.ElasticsearchSnapshotIndex
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/**
 * A snapshot's schedules are one `nested` array of `{key, rule}` (#10752): nine fields whatever the keys, bound of the
 * mapping an index starts with and never of the keys it has seen (#10753), and read through the entry of the key a
 * query names.
 */
class ElasticsearchScheduleBindingsTest {
    private val order = AggregateType("shop", "order")
    private val provider = provider(ElasticsearchIndexMapping.from("orders", ElasticsearchSnapshotIndex.typeMapping()))
    private val schema: QueryModelSchema = runBlocking { provider.schema() }

    private fun provider(mapping: ElasticsearchIndexMapping) = DefaultQueryModelSchemaProvider(
        QuerySchemaContext(QueryModelRef.Snapshot(order)),
        emptyList(),
        object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
                ElasticsearchQuerySchemaAdapter.facts(logicalSchema, mapping, QueryModel.SNAPSHOT)
        },
    )

    private fun snapshot(schedules: Map<String, ScheduleRule>) = SnapshotRecord(
        ref = order.ref("t", "o-1"),
        version = 1,
        schemaFingerprint = "fp",
        state = """{"id":"o-1"}""",
        firstEventTime = 10L,
        lastEventTime = 20L,
        schedules = schedules,
        appendId = "append-1",
    )

    private fun json(text: String): JsonNode = WowJson.mapper.readTree(text)

    private fun json(query: Query): JsonNode = json(JsonpUtils.toJsonString(query, JacksonJsonpMapper()))

    private fun assertCompiled(expected: String, block: FilterDsl.() -> Unit) {
        val filter: FilterExpression = filter(block)
        json(ElasticsearchFilterCompiler.compile(filter, schema)).toString().assert()
            .describedAs("$filter")
            .isEqualTo(json(expected).toString())
    }

    /** The `nested` query of [key]'s entry that also meets [predicate], if any. */
    private fun entry(key: String, predicate: String? = null): String {
        val named = """{"term":{"schedules.key":{"value":"$key"}}}"""
        val query = predicate?.let { """{"bool":{"filter":[$named,$it]}}""" } ?: named
        return """{"nested":{"path":"schedules","query":$query}}"""
    }

    private fun not(query: String): String = """{"bool":{"must_not":[$query]}}"""

    @Test
    fun `a snapshot index should map the schedules as nine fixed fields and no template (#10752)`() {
        val typeMapping = ElasticsearchSnapshotIndex.typeMapping()
        val schedules = checkNotNull(typeMapping.properties()["schedules"]).nested()
        schedules.dynamic().assert().isEqualTo(DynamicMapping.False)
        schedules.properties().keys.assert().containsExactlyInAnyOrder("key", "rule")

        val mapping = ElasticsearchIndexMapping.from("orders", typeMapping)
        mapping.fieldCount.assert().isEqualTo(34)
        mapping.fields.filterKeys { it == "schedules" || it.startsWith("schedules.") }.mapValues { it.value.kind }
            .assert().isEqualTo(
                mapOf(
                    "schedules" to Property.Kind.Nested,
                    "schedules.key" to Property.Kind.Keyword,
                    "schedules.rule" to Property.Kind.Object,
                    "schedules.rule.type" to Property.Kind.Keyword,
                    "schedules.rule.epochMillis" to Property.Kind.Long,
                    "schedules.rule.millis" to Property.Kind.Long,
                    "schedules.rule.expression" to Property.Kind.Keyword,
                    "schedules.rule.timeZone" to Property.Kind.Keyword,
                    "schedules.rule.misfire" to Property.Kind.Keyword,
                ),
            )
        ElasticsearchSnapshotIndex.MAPPINGS.assert().contains("access_strings").doesNotContain("schedule_")
    }

    @Test
    fun `a document should hold the schedules as an array in their order and read back as the map`() {
        // A key is any text: one with dots and a slash is stored as it is, though no query can name it.
        val schedules = linkedMapOf(
            "pay" to ScheduleRule.After.of(60_000),
            "ship.to/eu" to ScheduleRule.At.of(5_000),
            "daily" to ScheduleRule.Cron.of("0 0 9 * * *", "UTC"),
        )
        val document = ElasticsearchSnapshotDocuments.document(snapshot(schedules))
        document.path("schedules").toString().assert().isEqualTo(
            """[{"key":"pay","rule":{"type":"after","millis":60000}},""" +
                """{"key":"ship.to/eu","rule":{"type":"at","epochMillis":5000}},""" +
                """{"key":"daily","rule":{"type":"cron","expression":"0 0 9 * * *","timeZone":"UTC","misfire":"coalesce"}}]""",
        )
        val read = checkNotNull(ElasticsearchSnapshotDocuments.snapshot(order, document))
        read.schedules.assert().isEqualTo(schedules)
        read.schedules.keys.assert().containsExactly("pay", "ship.to/eu", "daily")
        ElasticsearchSnapshotDocuments.record(document).path("schedules").toString().assert().isEqualTo(
            """{"pay":{"type":"after","millis":60000},"ship.to/eu":{"type":"at","epochMillis":5000},""" +
                """"daily":{"type":"cron","expression":"0 0 9 * * *","timeZone":"UTC","misfire":"coalesce"}}""",
        )

        val unscheduled = ElasticsearchSnapshotDocuments.document(snapshot(emptyMap()))
        unscheduled.path("schedules").toString().assert().isEqualTo("[]")
        checkNotNull(ElasticsearchSnapshotDocuments.snapshot(order, unscheduled)).schedules.assert().isEmpty()
        ElasticsearchSnapshotDocuments.record(unscheduled).path("schedules").toString().assert().isEqualTo("{}")
    }

    @Test
    fun `every part of any key should be bound on an index that holds no document (#10753)`() {
        val comparable = setOf(
            QueryCapability.PRESENCE,
            QueryCapability.EXACT_MATCH,
            QueryCapability.RANGE,
            QueryCapability.SORT,
            QueryCapability.CURSOR_SORT,
        )
        val text = comparable + QueryCapability.LITERAL_MATCH
        mapOf(
            "schedules" to setOf(QueryCapability.PRESENCE),
            "schedules.pay" to setOf(QueryCapability.PRESENCE),
            "schedules.pay.type" to text,
            "schedules.pay.epochMillis" to comparable,
            "schedules.pay.millis" to comparable,
            "schedules.pay.expression" to text,
            "schedules.pay.timeZone" to text,
            "schedules.pay.misfire" to text,
            // Keys named as the index's own fields are keys as any other.
            "schedules.key" to setOf(QueryCapability.PRESENCE),
            "schedules.rule.millis" to comparable,
        ).forEach { (path, capabilities) ->
            val field = checkNotNull(schema.field(QueryField(path)))
            field.capabilities.assert().describedAs(path).isEqualTo(capabilities)
            field.bindings.values.map { it.physicalField.path }.distinct().assert().containsExactly(path)
            // A fact of the storage: a query names the key and needs no element scope.
            field.bindings.values.map { it.physicalScope?.path }.distinct().assert()
                .containsExactly("schedules".takeIf { path != it })
            field.elementAncestors.orEmpty().assert().isEmpty()
        }
        schema.provisional.assert().isFalse()
    }

    @Test
    fun `the mapped fields should never be read as keys`() {
        val facts = ElasticsearchQuerySchemaAdapter.facts(
            schema.definition,
            ElasticsearchIndexMapping.from("orders", ElasticsearchSnapshotIndex.typeMapping()),
        )
        val schedules = facts.bindings.keys
            .filter { it.segments.firstOrNull() == QueryPathSegment.Property("schedules") }
        // `schedules`, `schedules.{key}` and its six parts, none specialized to `schedules.key` or `schedules.rule`.
        schedules.assert().hasSize(8)
        schedules.filter { it.segments.size > 1 }.all { it.segments[1] is QueryPathSegment.Key }.assert().isTrue()
    }

    @Test
    fun `the descriptor should offer filters and sorts of any key and no aggregation`(): Unit = runBlocking {
        val backend = checkNotNull(InMemoryQueryStorage().binding(order)).backend
        val described = DefaultQueryGateway(QueryModelRef.Snapshot(order), backend, provider)
            .describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS, 20)
        val patterns = described.dynamic.filter { it.pattern.startsWith("schedules.") }.associateBy { it.pattern }
        patterns.keys.assert().containsExactlyInAnyOrder(
            "schedules.{key}",
            "schedules.{key}.type",
            "schedules.{key}.epochMillis",
            "schedules.{key}.millis",
            "schedules.{key}.expression",
            "schedules.{key}.timeZone",
            "schedules.{key}.misfire",
        )
        patterns.values.mapNotNull { it.aggregate }.assert().isEmpty()
        patterns.getValue("schedules.{key}").let {
            it.filter.operators.assert().contains(FilterOperator.EXISTS, FilterOperator.IS_NULL)
                .doesNotContain(FilterOperator.EQ)
            it.sort.paged.assert().isFalse()
        }
        patterns.getValue("schedules.{key}.millis").let {
            it.filter.operators.assert().contains(FilterOperator.EQ, FilterOperator.NOT_IN, FilterOperator.BETWEEN)
            it.sort.paged.assert().isTrue()
            it.sort.cursor.assert().isTrue()
        }
        patterns.getValue("schedules.{key}.expression").filter.operators.assert().contains(FilterOperator.CONTAINS)
    }

    @Test
    fun `an index of another layout should bind no schedule`() {
        val dynamic = TypeMapping.of {
            it.withJson(
                """
                { "properties": { "schedules": { "type": "object", "dynamic": true, "properties": {
                    "pay": { "properties": { "millis": { "type": "long" } } } } } } }
                """.trimIndent().reader(),
            )
        }
        listOf(false, true).forEach { provisional ->
            val mapping = ElasticsearchIndexMapping.from("orders", dynamic, provisional = provisional)
            ElasticsearchQuerySchemaAdapter.facts(schema.definition, mapping).bindings
                .filterKeys { it.segments.firstOrNull() == QueryPathSegment.Property("schedules") }
                .values.flatMap { it.bindings.keys }.assert().isEmpty()
        }
    }

    @Test
    fun `a condition should be asked of the entry of its key`() {
        assertCompiled(entry("pay", """{"term":{"schedules.rule.millis":{"value":60000}}}""")) {
            "schedules.pay.millis" eq 60_000
        }
        assertCompiled(entry("pay", """{"terms":{"schedules.rule.type":["at","after"]}}""")) {
            "schedules.pay.type" isIn listOf("at", "after")
        }
        assertCompiled(entry("pay", """{"range":{"schedules.rule.epochMillis":{"gt":1}}}""")) {
            "schedules.pay.epochMillis" gt 1
        }
        assertCompiled(entry("pay", """{"range":{"schedules.rule.epochMillis":{"gte":1}}}""")) {
            "schedules.pay.epochMillis" gte 1
        }
        assertCompiled(entry("pay", """{"range":{"schedules.rule.epochMillis":{"lt":1}}}""")) {
            "schedules.pay.epochMillis" lt 1
        }
        assertCompiled(entry("pay", """{"range":{"schedules.rule.epochMillis":{"lte":1}}}""")) {
            "schedules.pay.epochMillis" lte 1
        }
        assertCompiled(entry("pay", """{"range":{"schedules.rule.millis":{"gte":1,"lte":9}}}""")) {
            "schedules.pay.millis" between 1..9
        }
        assertCompiled(entry("daily", """{"wildcard":{"schedules.rule.timeZone":{"value":"*Sha*"}}}""")) {
            "schedules.daily.timeZone".containsText("Sha")
        }
        assertCompiled(entry("daily", """{"prefix":{"schedules.rule.timeZone":{"value":"Asia"}}}""")) {
            "schedules.daily.timeZone".startsWithText("Asia")
        }
        // The key `rule` is the entry of that key, never the array's own field.
        assertCompiled(entry("rule", """{"term":{"schedules.rule.millis":{"value":1}}}""")) {
            "schedules.rule.millis" eq 1
        }
    }

    @Test
    fun `presence should be the key's entry, or a value in it, and the schedules are always there`() {
        assertCompiled(entry("pay")) { "schedules.pay".exists() }
        assertCompiled(entry("pay")) { "schedules.pay".isNotNull() }
        assertCompiled(entry("pay", """{"exists":{"field":"schedules.rule.millis"}}""")) {
            "schedules.pay.millis".exists()
        }
        assertCompiled("""{"match_all":{}}""") { "schedules".exists() }
        assertCompiled("""{"match_all":{}}""") { "schedules".isNotNull() }
        assertCompiled(not("""{"match_all":{}}""")) { "schedules".isNull() }
    }

    @Test
    fun `a negation should stay outside the entry, so a record without the key meets it`() {
        assertCompiled(not(entry("pay", """{"term":{"schedules.rule.millis":{"value":60000}}}"""))) {
            "schedules.pay.millis" ne 60_000
        }
        assertCompiled(not(entry("pay", """{"terms":{"schedules.rule.type":["at"]}}"""))) {
            "schedules.pay.type" notIn listOf("at")
        }
        assertCompiled(not(entry("pay"))) { "schedules.pay".isNull() }
        assertCompiled(not(entry("pay"))) { "schedules.pay".notExists() }
        assertCompiled(not(entry("pay", """{"exists":{"field":"schedules.rule.millis"}}"""))) {
            "schedules.pay.millis".isNull()
        }
        assertCompiled(not(entry("pay", """{"exists":{"field":"schedules.rule.millis"}}"""))) {
            "schedules.pay.millis".notExists()
        }
    }

    @Test
    fun `each condition should be a nested query of its own, two keys and two parts alike`() {
        val pay = entry("pay", """{"range":{"schedules.rule.millis":{"gt":1000}}}""")
        val ship = entry("ship", """{"term":{"schedules.rule.type":{"value":"at"}}}""")
        assertCompiled("""{"bool":{"filter":[$pay,$ship]}}""") {
            and {
                "schedules.pay.millis" gt 1_000
                "schedules.ship.type" eq "at"
            }
        }
    }

    @Test
    fun `two keys should sort one field, each by its own entry`() {
        val sort = sort {
            "schedules.pay.epochMillis".asc()
            "schedules.ship.epochMillis".desc()
        }
        listOf(
            ElasticsearchSortCompiler.compile(sort, schema),
            // The cursor orders by the snapshot's unique key last.
            ElasticsearchSortCompiler.compileCursor(sort, schema).also { it.assert().hasSize(4) },
        ).forEach { options ->
            val (pay, ship) = options.map { it.field() }
            listOf(pay, ship).map { it.field() }.distinct().assert().containsExactly("schedules.rule.epochMillis")
            pay.order().assert().isEqualTo(SortOrder.Asc)
            checkNotNull(pay.missing()).stringValue().assert().isEqualTo("_first")
            ship.order().assert().isEqualTo(SortOrder.Desc)
            checkNotNull(ship.missing()).stringValue().assert().isEqualTo("_last")
            listOf(pay to "pay", ship to "ship").forEach { (field, key) ->
                val nested = checkNotNull(field.nested())
                nested.path().assert().isEqualTo("schedules")
                json(checkNotNull(nested.filter())).toString().assert()
                    .isEqualTo("""{"term":{"schedules.key":{"value":"$key"}}}""")
            }
        }
        // Any other field of the record sorts as before.
        ElasticsearchSortCompiler.compile(sort { "version".asc() }, schema).single().field().nested().assert().isNull()
    }

    @Test
    fun `a projection of a schedule should read the whole array and keep what it names`() {
        val projection = Projection(include = listOf(QueryField("version"), QueryField("schedules.pay.millis")))
        val source = ElasticsearchProjectionCompiler.compile(projection, ElasticsearchSnapshotDocuments.STATE, schema)
        checkNotNull(source).includes().assert().containsExactly("version", "schedules")

        val document = ElasticsearchSnapshotDocuments.document(
            snapshot(linkedMapOf("ship" to ScheduleRule.At.of(5_000), "pay" to ScheduleRule.After.of(60_000))),
        )
        val admitted = QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, projection), schema)
        val projected = ElasticsearchProjectionCompiler.project(
            admitted,
            ElasticsearchSnapshotDocuments.record(document),
        )
        projected.path("schedules").toString().assert().isEqualTo("""{"pay":{"millis":60000}}""")
    }

    @Test
    fun `an aggregation or an expression over a schedule should be refused before any request`() {
        fun refused(query: AggregationQuery): QueryViolation? = assertThrows<QuerySchemaValidationException> {
            ElasticsearchAggregationCompiler.compile(query, schema)
        }.violation

        listOf(
            aggregationQuery {
                terms("schedules.pay.type", "type")
                count("orders")
            },
            aggregationQuery { sum("schedules.pay.millis", "delay") },
            aggregationQuery { last("schedules.pay.type", "type") },
            aggregationQuery { distinctCount("schedules.pay.type", "types") },
        ).forEach { query ->
            refused(query).assert().describedAs("$query").isInstanceOf(QueryViolation.UnsupportedCapability::class.java)
        }
        assertThrows<QuerySchemaValidationException> {
            ElasticsearchFilterCompiler.compile(
                filter { expression { field("schedules.pay.millis") gt 1 } },
                schema,
            )
        }.violation.assert().isInstanceOf(QueryViolation.UnsupportedCapability::class.java)
        // A sort admits it, so the compiler says that no metric is ordered by it, rather than answer null.
        refused(
            aggregationQuery { last("version", "latest", orderBy = "schedules.pay.epochMillis") },
        ).assert().isEqualTo(
            QueryViolation.StorageUnsupported(
                "ordering FIRST or LAST by a schedule",
                QueryField("schedules.pay.epochMillis"),
            ),
        )
        // A metric's own filter is a filter: it is asked of the entry, as a query's is.
        ElasticsearchAggregationCompiler.compile(
            aggregationQuery { count("due") { "schedules.pay.millis" gt 1 } },
            schema,
        ).metrics.assert().hasSize(1)
    }
}
