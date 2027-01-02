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
package me.ahoo.wow.query.memory

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.orderOf
import me.ahoo.wow.query.backend.valueKey
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigInteger
import java.time.Instant

/**
 * The reference backend compares stored values by what they are, not by how JSON spells them: a number by its exact
 * value whatever its width, a date string by its instant, an epoch by its exact instant.
 */
class InMemoryExactValuesTest {
    private val nodes = JsonNodeFactory.instance
    private val storage = InMemoryDatasetStorage()

    private fun row(id: String, build: ObjectNode.() -> Unit): ObjectNode =
        nodes.objectNode().put("id", id).put("tenant", "t").apply(build)

    private suspend fun target(rows: List<ObjectNode>): Pair<QueryModelSchema, InMemoryQueryBackend> {
        val dataset = QueryDataset.of(DatasetName.of("memory", "exact")) {
            tenant("tenant")
            identity("id")
            storage(storage.put("exact", rows))
            field("id") { types(QueryValueType.STRING) }
            field("tenant") { types(QueryValueType.STRING) }
            field("qty") {
                types(QueryValueType.INTEGER)
                nullable(true)
            }
            field("at") {
                types(QueryValueType.STRING)
                semantic(Temporal.Date)
                nullable(true)
            }
            field("epoch") {
                types(QueryValueType.INTEGER)
                temporalEpoch()
                nullable(true)
            }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        return catalog.schema(QueryModelRef.Dataset(dataset.name)) to
            checkNotNull(storage.binding(dataset)).backend as InMemoryQueryBackend
    }

    @Test
    fun `a date string orders by its instant, not by its text`() {
        val earlier = nodes.stringNode("2026-01-01T00:00:00Z")
        val sameInstant = nodes.stringNode("2026-01-01T01:00:00+01:00")
        val later = nodes.stringNode("2026-01-01T00:00:00.001Z")
        val sub = nodes.stringNode("2026-01-01T00:00:00.000000100Z")
        orderOf(earlier, later, Temporal.Date).assert().isNegative()
        orderOf(earlier, sameInstant, Temporal.Date).assert().isZero()
        orderOf(earlier, sub, Temporal.Date).assert().isNegative()
        orderOf(sub, later, Temporal.Date).assert().isNegative()
        // Without the date semantic the text decides.
        orderOf(earlier, later, null).assert().isPositive()
        // A string that is no date sorts after every date.
        orderOf(nodes.stringNode("soon"), later, Temporal.Date).assert().isPositive()
        val values = listOf<JsonNode>(nodes.arrayNode().add("2026-01-01T00:00:00.001Z").add("2026-01-01T00:00:00Z"))
        values.sortKey(ascending = true, temporal = Temporal.Date)!!.stringValue().assert()
            .isEqualTo("2026-01-01T00:00:00Z")
        values.sortKey(ascending = false, temporal = Temporal.Date)!!.stringValue().assert()
            .isEqualTo("2026-01-01T00:00:00.001Z")
    }

    @Test
    fun `a date sort and a date cursor follow time`(): Unit = runBlocking {
        val (schema, backend) = target(
            listOf(
                row("later") { put("at", "2026-01-01T00:00:00.001Z") },
                row("earlier") { put("at", "2026-01-01T00:00:00Z") },
                row("offset") { put("at", "2026-01-01T01:00:00+01:00") },
            ),
        )
        val ascending = listOf(Sort(QueryField("at"), Sort.Direction.ASC))
        backend.stream(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, sort = ascending), schema)).toList()
            .map { it.path("id").stringValue() }.assert().containsExactly("earlier", "offset", "later")
        val cursor = QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = ascending, size = 1), schema)
        val seen = mutableListOf<String>()
        var after: me.ahoo.wow.query.backend.CursorPosition? = null
        repeat(4) {
            val page = backend.page(cursor, PageWindow.Keyset(after, 1))
            if (page.rows.isEmpty()) return@repeat
            seen += page.rows.single().path("id").stringValue()
            val position = page.positions!!.single()
            val cursorKeys = listOf(
                me.ahoo.wow.query.backend.CursorKey(setOf(QueryValueType.STRING), Temporal.Date, mayHoldNull = true),
                me.ahoo.wow.query.backend.CursorKey(setOf(QueryValueType.STRING), null, mayHoldNull = true),
                me.ahoo.wow.query.backend.CursorKey(setOf(QueryValueType.STRING), null, mayHoldNull = true),
            ).take(position.values.size)
            after = backend.cursorPositions.decode(backend.cursorPositions.encode(position), cursorKeys)
        }
        seen.assert().containsExactly("earlier", "offset", "later")
        // Unreadable date text, wrong scalar type, or mismatched arity in a Temporal.Date cursor position is refused.
        val badDate = me.ahoo.wow.query.backend.CursorPosition(
            listOf("not-a-date") + List(cursor.query.sort.size - 1) { "t1" },
        )
        val numericDate = me.ahoo.wow.query.backend.CursorPosition(
            listOf(123L) + List(cursor.query.sort.size - 1) { "t1" },
        )
        listOf(badDate, numericDate, me.ahoo.wow.query.backend.CursorPosition(emptyList())).forEach { bad ->
            org.junit.jupiter.api.assertThrows<me.ahoo.wow.query.error.QueryRequestException> {
                backend.page(cursor, PageWindow.Keyset(bad, 1))
            }.violation.assert().isEqualTo(me.ahoo.wow.query.schema.QueryViolation.InvalidCursor)
        }
        // A null position on a nullable Temporal.Date column still resumes cleanly.
        val nullDate = me.ahoo.wow.query.backend.CursorPosition(
            listOf(null) + List(cursor.query.sort.size - 1) { "t1" },
        )
        backend.page(cursor, PageWindow.Keyset(nullDate, 1)).rows.assert().hasSize(1)

        // A stored unreadable date text fails on cursor issue instead of issuing an un-resumable token.
        val (badSchema, badBackend) = target(listOf(row("bad") { put("at", "soon") }))
        val badQuery = CursorQuery(MatchAllFilter, sort = ascending, size = 1)
        val badCursor = QueryAdmission.Trusted.cursor(badQuery, badSchema)
        org.junit.jupiter.api.assertThrows<me.ahoo.wow.query.error.QueryExecutionException> {
            badBackend.page(badCursor, PageWindow.Keyset(null, 1))
        }.message.assert().contains("at")
    }

    @Test
    fun `FIRST and LAST by a date order by time`(): Unit = runBlocking {
        val (schema, backend) = target(
            listOf(
                row("later") { put("at", "2026-01-01T00:00:00.001Z").put("qty", 2) },
                row("earlier") { put("at", "2026-01-01T00:00:00Z").put("qty", 1) },
            ),
        )
        val at = QueryField("at")
        val row = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.First(QueryField("qty"), "first", at),
                        AggregationMetric.Last(QueryField("qty"), "last", at),
                    ),
                ),
                schema,
            ),
        ).toList().single()
        (row.path("first").longValue() to row.path("last").longValue()).assert().isEqualTo(1L to 2L)
    }

    @Test
    fun `terms group numbers by value, whatever their JSON width`(): Unit = runBlocking {
        val (schema, backend) = target(
            listOf(
                row("int") { put("qty", 1) },
                row("long") { put("qty", 1L) },
                row("big") { put("qty", BigInteger.ONE) },
                row("two") { put("qty", 2) },
            ),
        )
        val rows = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField("qty"), "qty")),
                    metrics = listOf(AggregationMetric.Count("n")),
                    sort = listOf(Sort(QueryField("qty"), Sort.Direction.ASC)),
                ),
                schema,
            ),
        ).toList()
        rows.map { it.path("qty").longValue() to it.path("n").longValue() }.assert().containsExactly(1L to 3L, 2L to 1L)
    }

    @Test
    fun `an epoch past the nanoseconds a long holds keeps its year`(): Unit = runBlocking {
        val future = Instant.parse("2500-05-06T12:34:56Z")
        val (schema, backend) = target(listOf(row("future") { put("epoch", future.toEpochMilli()) }))
        val rows = backend.aggregate(
            QueryAdmission.Trusted.aggregate(
                AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(QueryField("epoch"), "year", AggregationDateUnit.YEAR),
                    ),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
                schema,
            ),
        ).toList()
        rows.single().path("year").longValue().assert().isEqualTo(Instant.parse("2500-01-01T00:00:00Z").toEpochMilli())
    }

    @Test
    fun `cursor and stream reject duplicate positions whose date instants match in different spellings`(): Unit =
        runBlocking {
            val (schema, backend) = target(
                listOf(
                    row("dup") { put("at", "2026-01-01T00:00:00Z") },
                    row("dup") { put("at", "2026-01-01T01:00:00+01:00") },
                ),
            )
            val sort = listOf(Sort(QueryField("at"), Sort.Direction.ASC))
            val cursor = QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = sort, size = 1), schema)
            val error = org.junit.jupiter.api.assertThrows<me.ahoo.wow.query.error.QueryExecutionException> {
                backend.cursor(cursor)
            }
            error.message.assert().contains("share one cursor position")
        }

    @Test
    fun `a date in lower case is the instant its upper case is, in an order, a position and an identity`(): Unit =
        runBlocking {
            val spellings = listOf("2026-01-01t00:00:00z", "2026-01-01T00:00:00Z", "2026-01-01T01:00:00+01:00")
            val texts = spellings.map(nodes::stringNode)
            texts.forEach { left -> texts.forEach { orderOf(left, it, Temporal.Date).assert().isZero() } }
            texts.map { it.valueKey(Temporal.Date) }.distinct().assert().hasSize(1)

            // Three records of one instant: one position each, told apart by their identity alone.
            val byDate = listOf(Sort(QueryField("at"), Sort.Direction.ASC))
            val sameInstant = spellings.mapIndexed { index, at -> row("r$index") { put("at", at) } }
            val later = row("later") { put("at", "2026-01-02t00:00:00z") }
            val (schema, backend) = target(listOf(later) + sameInstant)
            val whole = QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byDate, size = 10), schema)
            backend.page(whole, PageWindow.Keyset(null, 10)).positions!!.map { it.values.first() }.assert()
                .containsExactly(
                    "2026-01-01T00:00:00Z",
                    "2026-01-01T00:00:00Z",
                    "2026-01-01T00:00:00Z",
                    "2026-01-02T00:00:00Z",
                )
            val seen = mutableListOf<String>()
            var after: String? = null
            do {
                val query = CursorQuery(MatchAllFilter, sort = byDate, size = 1, cursor = after)
                val page = backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
                seen += page.list.map { it.path("id").stringValue() }
                after = page.nextCursor
            } while (after != null && seen.size < 10)
            seen.assert().containsExactly("r0", "r1", "r2", "later")

            // Two of one identity are one position twice, however each is written.
            listOf(spellings[1], spellings[2]).forEach { other ->
                val rows = listOf(spellings[0], other).map { at -> row("dup") { put("at", at) } }
                val (dupSchema, dupBackend) = target(rows)
                val repeated = QueryAdmission.Trusted
                    .cursor(CursorQuery(MatchAllFilter, sort = byDate, size = 1), dupSchema)
                org.junit.jupiter.api.assertThrows<me.ahoo.wow.query.error.QueryExecutionException>(other) {
                    dupBackend.cursor(repeated)
                }.message.assert().contains("share one cursor position")
            }
        }

    @Test
    fun `date-typed dataset identity tie-breaks by instant consistently across list, cursor, and aggregation`(): Unit =
        runBlocking {
            val rows = listOf(
                nodes.objectNode()
                    .put("id", "2026-01-01T02:00:00+02:00")
                    .put("tenant", "t")
                    .put("grp", "g")
                    .put("v", "early"),
                nodes.objectNode()
                    .put("id", "2026-01-01T01:00:00Z")
                    .put("tenant", "t")
                    .put("grp", "g")
                    .put("v", "late"),
            )
            val dataset = QueryDataset.of(DatasetName.of("memory", "date_id")) {
                tenant("tenant")
                identity("id")
                storage(storage.put("date_id", rows))
                field("id") {
                    types(QueryValueType.STRING)
                    semantic(Temporal.Date)
                }
                field("tenant") { types(QueryValueType.STRING) }
                field("grp") { types(QueryValueType.STRING) }
                field("v") { types(QueryValueType.STRING) }
            }
            val datasets = QueryDatasets(listOf(dataset))
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            val schema = catalog.schema(QueryModelRef.Dataset(dataset.name))
            val backend = checkNotNull(storage.binding(dataset)).backend as InMemoryQueryBackend
            val byGrp = listOf(Sort(QueryField("grp"), Sort.Direction.ASC))
            val listed = backend.stream(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, sort = byGrp), schema))
                .toList().map { it.path("v").stringValue() }
            val cursored = backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = byGrp, size = 10), schema),
            ).list.map { it.path("v").stringValue() }
            listed.assert().containsExactly("early", "late")
            cursored.assert().containsExactly("early", "late")
            val agg = backend.aggregate(
                QueryAdmission.Trusted.aggregate(
                    AggregationQuery(
                        metrics = listOf(AggregationMetric.AnyValue(QueryField("v"), "picked")),
                    ),
                    schema,
                ),
            ).toList().single()
            agg.path("picked").stringValue().assert().isEqualTo("early")
        }
}
