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

package me.ahoo.wow.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryQueryBackend
import me.ahoo.wow.query.resolve.DateOperands
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.arrayFixture
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Instant

/**
 * A date field's operands as the query language reads them: a date-time with its offset or a date alone, any other
 * text refused; and every comparison at the operand's millisecond, as a range on the raw value.
 */
class DateOperandsTest {
    private val schema = boundSchemaFixture(
        objectFixture(
            "aggregateId" to scalarFixture(),
            "ownerId" to scalarFixture(),
            "spaceId" to scalarFixture(),
            "deleted" to scalarFixture(QueryValueType.BOOLEAN),
            "at" to scalarFixture(QueryValueType.STRING, Temporal.Date),
            "dates" to arrayFixture(scalarFixture(QueryValueType.STRING, Temporal.Date)),
            "count" to scalarFixture(QueryValueType.INTEGER),
        ),
    )
    private val at = QueryField("at")
    private val dates = QueryField("dates")

    private fun admitted(filter: FilterExpression): FilterExpression =
        QueryAdmission.Trusted.count(CountQuery(filter), schema).query.filter

    private fun refusal(filter: FilterExpression): QueryViolation =
        checkNotNull(assertThrows<QuerySchemaValidationException> { admitted(filter) }.violation)

    @Test
    fun `a date-time with its offset and a date alone should be read, and any other text refused`() {
        listOf(
            "2026-10-13T08:00:00Z",
            "2026-10-13t08:00:00z",
            "2026-10-13T16:00:00+08:00",
            "2026-10-13T08:00:00.123456789Z",
            "2026-10-13",
        ).forEach { text -> admitted(EqualFilter(at, text)) }
        listOf("2026-10-13T08:00:00", "1760342400000", "2026-10", "garbage", "").forEach { text ->
            refusal(EqualFilter(at, text)).assert().describedAs(text).isEqualTo(QueryViolation.ValueMismatch(at))
            refusal(GreaterThanFilter(at, text)).assert().describedAs(text).isEqualTo(QueryViolation.ValueMismatch(at))
        }
        refusal(InFilter(at, listOf("2026-10-13", "2026-10"))).assert().isEqualTo(QueryViolation.ValueMismatch(at))
        refusal(BetweenFilter(at, "2026-10-13", "soon")).assert().isEqualTo(QueryViolation.ValueMismatch(at))
        // A runtime instant is read as the text it is written as.
        admitted(EqualFilter(at, Instant.parse("2026-10-13T08:00:00Z")))
    }

    @Test
    fun `a day its month does not have should name no instant, and not the month's last day`() {
        val leapDay = Instant.parse("2024-02-29T00:00:00Z")
        listOf("2024-02-29T00:00:00Z", "2024-02-29t00:00:00z", "2024-02-29T01:00:00+01:00", "2024-02-29")
            .forEach { text ->
                DateOperands.instantOf(text).assert().describedAs(text).isEqualTo(leapDay)
                admitted(EqualFilter(at, text)).assert().describedAs(text)
                    .isEqualTo(BetweenFilter(at, "2024-02-29T00:00:00Z", "2024-02-29T00:00:00.000999999Z"))
            }
        // The end of a day the calendar has is the next day's first instant.
        DateOperands.instantOf("2024-02-29T24:00:00Z").assert().isEqualTo(Instant.parse("2024-03-01T00:00:00Z"))
        DateOperands.instantOf("2024-02-29t24:00+01:00").assert().isEqualTo(Instant.parse("2024-02-29T23:00:00Z"))
        listOf(
            "2026-02-30T00:00:00Z",
            "2026-02-30t00:00:00z",
            "2026-02-30T01:00:00+01:00",
            "2026-02-30T00:00:00",
            "2026-02-30",
            "2026-02-29T00:00:00Z",
            "2026-04-31T00:00:00Z",
            "2026-02-30T24:00:00Z",
            "2026-02-28T24:00:01Z",
        ).forEach { text ->
            DateOperands.instantOf(text).assert().describedAs(text).isNull()
            listOf(EqualFilter(at, text), GreaterThanFilter(at, text), InFilter(at, listOf("2024-02-29", text)))
                .forEach { refusal(it).assert().describedAs("$it").isEqualTo(QueryViolation.ValueMismatch(at)) }
        }
    }

    /**
     * A metric's own filter compares a date at its millisecond as the query's does (#10166), each operand as an
     * instant every backend reads, whatever form it was sent in (#10151).
     */
    @Test
    fun `an operand of a metric's filter in a form some backend does not read should reach a backend as its instant`() {
        fun metric(filter: FilterExpression): FilterExpression {
            val query = AggregationQuery(metrics = listOf(AggregationMetric.Count("n", filter)))
            return QueryAdmission.Trusted.aggregate(query, schema).query.metrics.single().filter
        }
        val day = "2026-10-13T00:00:00Z"
        val last = "2026-10-13T01:02:03.400Z"
        val forms =
            listOf(
                "2026-10-13T00:00Z",
                "2026-10-13t00:00:00z",
                "2026-10-13t08:00:00+08:00",
                "2026-10-13T08:00:00+08",
                "2026-10-12T24:00:00Z",
                "2026-10-13",
                "2026-10-13T08:00+08:00",
            )
        forms.forEach { form ->
            listOf<(String) -> FilterExpression>(
                { EqualFilter(at, it) },
                { NotEqualFilter(at, it) },
                { GreaterThanFilter(at, it) },
                { GreaterThanOrEqualFilter(at, it) },
                { LessThanFilter(at, it) },
                { LessThanOrEqualFilter(at, it) },
                { InFilter(at, listOf(it, last)) },
                { NotInFilter(at, listOf(it, last)) },
                { BetweenFilter(at, it, last) },
                { AndFilter(listOf(GreaterThanFilter(at, it), EqualFilter(QueryField("count"), 1))) },
            ).forEach { of -> metric(of(form)).assert().describedAs(form).isEqualTo(metric(of(day))) }
        }
        // As the query's filter: the operand's millisecond, from its first instant to its last.
        metric(EqualFilter(at, day)).assert()
            .isEqualTo(BetweenFilter(at, day, "2026-10-13T00:00:00.000999999Z"))
        metric(GreaterThanFilter(at, day)).assert().isEqualTo(GreaterThanOrEqualFilter(at, "2026-10-13T00:00:00.001Z"))
    }

    @Test
    fun `a comparison should hold at the operand's millisecond, as a range on the raw value`() {
        val first = "2026-10-13T08:00:00Z"
        val last = "2026-10-13T08:00:00.000999999Z"
        val next = "2026-10-13T08:00:00.001Z"
        val within = BetweenFilter(at, first, last)
        admitted(EqualFilter(at, "2026-10-13T08:00:00.0005Z")).assert().isEqualTo(within)
        admitted(EqualFilter(at, "2026-10-13T16:00:00+08:00")).assert().isEqualTo(within)
        admitted(NotEqualFilter(at, first)).assert().isEqualTo(NorFilter(listOf(within)))
        admitted(InFilter(at, listOf(first))).assert().isEqualTo(within)
        admitted(InFilter(at, listOf(first, next))).assert()
            .isEqualTo(OrFilter(listOf(within, BetweenFilter(at, next, "2026-10-13T08:00:00.001999999Z"))))
        admitted(NotInFilter(at, listOf(first))).assert().isEqualTo(NorFilter(listOf(within)))
        admitted(ContainsAllFilter(dates, listOf("2026-10-13T08:00:00.0005Z"))).assert()
            .isEqualTo(BetweenFilter(dates, first, last))
        admitted(ContainsAllFilter(dates, listOf("2026-10-13t08:00:00z", "2026-10-13T16:00:00.001+08:00"))).assert()
            .isEqualTo(
                AndFilter(
                    listOf(
                        BetweenFilter(dates, first, last),
                        BetweenFilter(dates, next, "2026-10-13T08:00:00.001999999Z"),
                    ),
                ),
            )
        refusal(ContainsAllFilter(dates, listOf(first, "2026-10"))).assert()
            .isEqualTo(QueryViolation.ValueMismatch(dates))
        admitted(GreaterThanFilter(at, "2026-10-13T08:00:00.0002Z")).assert()
            .isEqualTo(GreaterThanOrEqualFilter(at, next))
        admitted(GreaterThanOrEqualFilter(at, "2026-10-13T08:00:00.0002Z")).assert()
            .isEqualTo(GreaterThanOrEqualFilter(at, first))
        admitted(LessThanFilter(at, "2026-10-13T08:00:00.0002Z")).assert().isEqualTo(LessThanFilter(at, first))
        admitted(LessThanOrEqualFilter(at, "2026-10-13T08:00:00.0002Z")).assert().isEqualTo(LessThanFilter(at, next))
        admitted(BetweenFilter(at, "2026-10-13T08:00:00.0002Z", "2026-10-13T08:00:00.0007Z")).assert()
            .isEqualTo(within)
        // A date alone is its day's first instant at UTC; equality with null asks for presence.
        admitted(EqualFilter(at, "2026-10-13")).assert()
            .isEqualTo(BetweenFilter(at, "2026-10-13T00:00:00Z", "2026-10-13T00:00:00.000999999Z"))
        admitted(EqualFilter(at, null)).assert().isEqualTo(IsNullFilter(at))
        // Whole-array EQ and NE lower every element to its canonical UTC millisecond text.
        admitted(EqualFilter(dates, listOf("2026-10-13T16:00:00+08:00", "2026-10-14"))).assert()
            .isEqualTo(EqualFilter(dates, listOf("2026-10-13T08:00:00Z", "2026-10-14T00:00:00Z")))
        admitted(NotEqualFilter(dates, listOf("2026-10-13t08:00:00.0005z", "2026-10-14T02:00:00+02:00"))).assert()
            .isEqualTo(NotEqualFilter(dates, listOf("2026-10-13T08:00:00Z", "2026-10-14T00:00:00Z")))
    }

    @Test
    fun `an integer field should take an integer, not a decimal's form`() {
        val count = QueryField("count")
        admitted(EqualFilter(count, 7)).assert().isEqualTo(EqualFilter(count, 7))
        // A decimal of any scale, from JSON's `7.0`, `7e0` or `1e2`, or in process, is no integer.
        val decimals = listOf(java.math.BigDecimal("7"), java.math.BigDecimal("7.0"), java.math.BigDecimal("1E+2"), 7.5)
        decimals.forEach { value ->
            refusal(EqualFilter(count, value)).assert().describedAs("$value")
                .isEqualTo(QueryViolation.ValueMismatch(count))
        }
    }

    @Test
    fun `an operand that names no instant should be left as it is, and a JSON string read as its text`() {
        val first = "2026-10-13T08:00:00Z"
        // Admission refuses each of these on a caller's query; lowering, which may meet one first, leaves it alone.
        // A filter itself refuses a null but for equality's, which asks for presence.
        listOf(
            EqualFilter(at, 7),
            EqualFilter(at, null),
            NotEqualFilter(at, null),
            EqualFilter(dates, emptyList<String>()),
            EqualFilter(dates, listOf(first, "soon")),
            EqualFilter(dates, listOf(first, 7)),
            NotEqualFilter(dates, listOf("2026-10")),
            NotEqualFilter(dates, listOf(7)),
            InFilter(at, listOf(first, "soon")),
            NotInFilter(at, listOf("2026-10")),
            ContainsAllFilter(dates, listOf(first, "soon")),
            GreaterThanFilter(at, "soon"),
            GreaterThanOrEqualFilter(at, 7),
            LessThanFilter(at, "soon"),
            LessThanOrEqualFilter(at, 7),
            BetweenFilter(at, "soon", first),
            BetweenFilter(at, first, "soon"),
            IsNullFilter(at),
        ).forEach { filter -> DateOperands.lower(filter).assert().describedAs("$filter").isSameAs(filter) }
        val json = JsonNodeFactory.instance
        DateOperands.lower(EqualFilter(at, json.stringNode(first))).assert()
            .isEqualTo(BetweenFilter(at, first, "2026-10-13T08:00:00.000999999Z"))
        val jsonArray = json.arrayNode().add("2026-10-13T16:00:00+08:00").addNull()
        DateOperands.lower(EqualFilter(dates, jsonArray)).assert()
            .isEqualTo(EqualFilter(dates, listOf(first, null)))
        DateOperands.accepts(Temporal.Date, listOf(null, first, json.stringNode(first))).assert().isTrue()
        DateOperands.accepts(Temporal.Date, listOf(7)).assert().isFalse()
        DateOperands.accepts(Temporal.Date, listOf(json.numberNode(7))).assert().isFalse()
        DateOperands.accepts(Temporal.Date, listOf("soon")).assert().isFalse()
        DateOperands.accepts(null, listOf(7)).assert().isTrue()
    }

    @Test
    fun `contains-all over a date array should match sub-millisecond, offset and lower-case RFC 3339 operands`(): Unit =
        runBlocking {
            val nodes = JsonNodeFactory.instance
            val storage = InMemoryDatasetStorage()
            val one = nodes.objectNode().put("id", "one").put("tenant", "t").apply {
                putArray("dates").add("2026-01-01T00:00:00Z")
            }
            val two = nodes.objectNode().put("id", "two").put("tenant", "t").apply {
                putArray("dates").add("2026-01-01T00:00:00Z").add("2026-01-02T00:00:00Z")
            }
            val dataset = QueryDataset.of(DatasetName.of("memory", "contains-all-dates")) {
                tenant("tenant")
                identity("id")
                storage(storage.put("contains-all-dates", listOf(one, two)))
                field("id") { types(QueryValueType.STRING) }
                field("tenant") { types(QueryValueType.STRING) }
                field("dates") {
                    kind(QueryValueKind.ARRAY)
                    items {
                        types(QueryValueType.STRING)
                        semantic(Temporal.Date)
                    }
                }
            }
            val datasets = QueryDatasets(listOf(dataset))
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            val schema = catalog.schema(QueryModelRef.Dataset(dataset.name))
            val backend = checkNotNull(storage.binding(dataset)).backend as InMemoryQueryBackend
            suspend fun ids(filter: FilterExpression): List<String> =
                backend.stream(QueryAdmission.Trusted.list(ListQuery(filter), schema)).toList()
                    .map { it.path("id").stringValue() }

            ids(ContainsAllFilter(dates, listOf("2026-01-01T00:00:00Z"))).assert().containsExactly("one", "two")
            ids(ContainsAllFilter(dates, listOf("2026-01-01T00:00:00.0005Z"))).assert().containsExactly("one", "two")
            ids(ContainsAllFilter(dates, listOf("2026-01-01t00:00:00z"))).assert().containsExactly("one", "two")
            ids(ContainsAllFilter(dates, listOf("2026-01-01T08:00:00+08:00", "2026-01-02"))).assert()
                .containsExactly("two")
            // Outside the millisecond of each date: `two` has one before it and one after it, and none within (#10437).
            ids(ContainsAllFilter(dates, listOf("2026-01-01T00:00:00.001Z"))).assert().isEmpty()
            ids(ContainsAllFilter(dates, listOf("2026-01-02T00:00:00.001Z"))).assert().isEmpty()
            // Whole-array EQ and NE match offset, lower-case, sub-millisecond and date-only operands.
            ids(EqualFilter(dates, listOf("2026-01-01T08:00:00+08:00"))).assert().containsExactly("one")
            ids(EqualFilter(dates, listOf("2026-01-01t00:00:00.0005z", "2026-01-02"))).assert().containsExactly("two")
            ids(NotEqualFilter(dates, listOf("2026-01-01T08:00:00+08:00"))).assert().containsExactly("two")
        }
}
