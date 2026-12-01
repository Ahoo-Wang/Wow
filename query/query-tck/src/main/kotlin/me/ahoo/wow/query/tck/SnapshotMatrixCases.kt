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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AfterNowFilter
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.Sort.Direction.ASC
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TodayFilter
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.DAY
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.T0
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.EXACT_PLAIN_AGGREGATE
import me.ahoo.wow.spi.StorageRefusedException
import org.junit.jupiter.api.Test

/**
 * The snapshot rows of the query backends' matrix (#7612): the verified findings of the reader notes S, R and T, each a
 * query every snapshot backend answers alike, or refuses alike at admission where its store may not answer it, never
 * with a store failure. Each row is a test of its own, on its own records; the cell asserts the row's expected answer,
 * the one its issue decided, unless [SnapshotMatrixKnown] lists the cell, which must then still answer as listed until
 * its issue is fixed. The column is the backend's [matrixColumn].
 */
@WowSpi
abstract class SnapshotMatrixCases internal constructor() : SnapshotValueComparisonCases() {
    private fun cell(
        row: QueryMatrixRow,
        expected: QueryAnswer = SnapshotMatrixKnown.expected(row.key, matrixColumn),
        outOfContract: String? = null,
        answer: suspend () -> List<String>,
    ) = matrixCell(row, matrixColumn, SnapshotMatrixKnown.ENTRIES, expected, outOfContract) {
        blocking { answerOf(answer) }
    }

    @Test
    fun `matrix - the known differences name its rows and this column, each an answer the rule refuses`() {
        checkKnown(SnapshotMatrixKnown.ROWS, matrixColumn, SnapshotMatrixKnown.ENTRIES) { row ->
            SnapshotMatrixKnown.expected(row.key, matrixColumn)
        }
    }

    @Test
    fun `matrix - element expansion over a null and a scalar element`() = blocking {
        val stored = runCatching {
            given(
                listOf(
                    snapshot("a", """{"name":"A","lines":[{"sku":"A","price":1,"quantity":1}]}"""),
                    snapshot("b", """{"name":"B","lines":[null]}"""),
                    snapshot("f", """{"name":"F","lines":[7,{"sku":"F","price":2,"quantity":1}]}"""),
                ),
            )
        }
        // A store that refuses such a document at write (Elasticsearch: an object field given a scalar) never holds it.
        val refused = (stored.exceptionOrNull() as? StorageRefusedException)?.let {
            "the store refuses an array of objects holding a scalar at write"
        }
        val lines = listOf(AggregationElement(QueryField("state.lines")))
        val count = AggregationMetric.Count("n")
        cell(SnapshotMatrixKnown.ELEMENT_EXPANSION, outOfContract = refused) {
            val fixture = stored.getOrThrow()
            val terms = AggregationQuery(
                elements = lines,
                groupBy = listOf(AggregationGroup.Terms(QueryField("sku"), "sku")),
                metrics = listOf(count),
            )
            fixture.aggregate(terms).map { "terms " + canonical(it) }.sorted() +
                fixture.aggregate(AggregationQuery(elements = lines, metrics = listOf(count)))
                    .map { "count " + canonical(it) }
        }
    }

    @Test
    fun `matrix - a histogram over a decimal field at a fractional interval`() = blocking {
        val fixture = given(
            listOf(snapshot("a", """{"name":"A","amount":10.50}"""), snapshot("b", """{"name":"B","amount":0.3}""")),
        )
        val row = SnapshotMatrixKnown.DECIMAL_HISTOGRAM
        // Elasticsearch maps a state number as a double, so it buckets in doubles by design (#7586).
        val doubles = "a state number is a double to the store (#7586)"
            .takeIf { EXACT_PLAIN_AGGREGATE in semanticDivergences }
        cell(row, outOfContract = doubles) {
            listOf(0.07, 0.1).flatMap { interval ->
                fixture.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Histogram(QueryField("state.amount"), "bucket", interval)),
                        metrics = listOf(AggregationMetric.Count("n")),
                    ),
                ).map { "$interval " + canonical(it) }.sorted()
            }
        }
    }

    @Test
    fun `matrix - a HAVING at a sum past 2^53 and at a decimal boundary`() = blocking {
        val fixture = given(
            listOf(
                snapshot("a", """{"name":"A","status":"BIG","quantity":9007199254740993,"amount":1}"""),
                snapshot("b", """{"name":"B","status":"THIRD","quantity":1,"amount":1}"""),
                snapshot("c", """{"name":"C","status":"THIRD","quantity":1,"amount":0}"""),
                snapshot("d", """{"name":"D","status":"THIRD","quantity":1,"amount":0}"""),
            ),
        )
        val row = SnapshotMatrixKnown.HAVING_EXACTNESS
        val status = listOf(AggregationGroup.Terms(QueryField("state.status"), "status"))
        cell(row) {
            val pastDouble = AggregationQuery(
                groupBy = status,
                metrics = listOf(
                    AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(QUANTITY), "total"),
                ),
                having = HavingExpression.Condition("total", ComparisonOperator.GT, TWO_POW_53),
            )
            val third = AggregationQuery(
                groupBy = status,
                metrics = listOf(numeric(AggregationFunction.AVG, "mean")),
                having = HavingExpression.Condition("mean", ComparisonOperator.EQ, ONE_THIRD),
            )
            // The groups each HAVING keeps: the comparison is the question, not how a metric is printed.
            fixture.aggregate(pastDouble).map { "past " + it.path("status").asString() }.sorted() +
                fixture.aggregate(third).map { "third " + it.path("status").asString() }.sorted()
        }
    }

    @Test
    fun `matrix - a TERMS search with a leading minus and quoted text`() = blocking {
        val fixture = given(names("Beta", "Delta", "Gamma"))
        val row = SnapshotMatrixKnown.SEARCH_TERMS
        val expected = if (fixture.schema.supports(QueryCapability.FULL_TEXT_TERMS)) {
            SnapshotMatrixKnown.expected(row.key, matrixColumn)
        } else {
            SnapshotMatrixKnown.SEARCH_REFUSED
        }
        cell(row, expected) {
            listOf("beta -delta", "\"delta\" beta").map { text -> "$text " + fixture.ids(SearchFilter(text)).sorted() }
        }
    }

    @Test
    fun `matrix - a search under OR beside an equality`() = blocking {
        val fixture = given(names("Beta", "Delta", "Gamma"))
        val row = SnapshotMatrixKnown.SEARCH_UNDER_OR
        val expected = if (fixture.schema.supports(QueryCapability.FULL_TEXT_TERMS)) {
            SnapshotMatrixKnown.expected(row.key, matrixColumn)
        } else {
            SnapshotMatrixKnown.SEARCH_REFUSED
        }
        cell(row, expected) {
            fixture.ids(OrFilter(listOf(SearchFilter("delta"), EqualFilter(NAME, "Beta")))).sorted()
        }
    }

    @Test
    fun `matrix - a NUL and an unpaired surrogate in a literal match`() = blocking {
        val fixture = given(names("aXb", "Beta"))
        val row = SnapshotMatrixKnown.LITERAL_CONTROLS
        cell(row) {
            // Each query on its own: one input refused does not hide what another answers.
            SnapshotMatrixKnown.LITERALS.flatMap { (label, text) ->
                StringComparison.entries.flatMap { comparison ->
                    listOf(
                        "contains" to ContainsFilter(NAME, text, comparison),
                        "starts-with" to StartsWithFilter(NAME, text, comparison),
                        "ends-with" to EndsWithFilter(NAME, text, comparison),
                    ).map { (operator, filter) ->
                        "$operator $label $comparison ${outcome(answerOf { fixture.ids(filter) })}"
                    }
                }
            }
        }
    }

    @Test
    fun `matrix - a keyset walk on a nullable key descending`() = blocking {
        val fixture = given(
            listOf(
                snapshot("k1", """{"name":"K1","amount":3}"""),
                snapshot("k2", """{"name":"K2"}"""),
                snapshot("k3", """{"name":"K3","amount":2}"""),
                snapshot("k4", """{"name":"K4"}"""),
                snapshot("k5", """{"name":"K5","amount":1}"""),
            ),
        )
        val row = SnapshotMatrixKnown.KEYSET_NULLS
        cell(row) {
            val walked = mutableListOf<String>()
            var cursor: String? = null
            do {
                val sort = listOf(Sort(AMOUNT, Sort.Direction.DESC))
                val query = CursorQuery(MatchAllFilter, sort = sort, size = 2, cursor = cursor)
                val page = fixture.backend.cursor(QueryAdmission.Trusted.cursor(query, fixture.schema))
                walked += page.list.map { it.id() }
                cursor = page.nextCursor
            } while (cursor != null && walked.size < MAX_LIST)
            walked
        }
    }

    @Test
    fun `matrix - an unindexed sort with unindexed-sort-expensive and no expensive operators`() = blocking {
        val fixture = given(names("Beta", "Alpha"))
        val budget = QueryBudget(QueryBudget.HTTP_LABEL, allowExpensiveOperators = false, unindexedSortExpensive = true)
        val gateway = gateway(fixture, budget)
        val row = SnapshotMatrixKnown.UNINDEXED_SORT
        cell(row) {
            val query = ListQuery(MatchAllFilter, sort = listOf(Sort(NAME, Sort.Direction.ASC)), limit = LIMIT)
            gateway.list(query, HTTP).toList().map { it.id() }
        }
    }

    @Test
    fun `matrix - an eq null with no expensive operators`() = blocking {
        val fixture = given(names("Beta"))
        val gateway = gateway(fixture, QueryBudget(QueryBudget.HTTP_LABEL, allowExpensiveOperators = false))
        val row = SnapshotMatrixKnown.EQ_NULL
        cell(row) {
            val query = ListQuery(EqualFilter(QueryField("state.status"), null), limit = LIMIT)
            gateway.list(query, HTTP).toList().map { it.id() }
        }
    }

    @Test
    fun `matrix - an after-now offset past the clock's range`() = blocking {
        val fixture = given(names("Beta"))
        val gateway = gateway(fixture, QueryBudget(QueryBudget.HTTP_LABEL))
        val row = SnapshotMatrixKnown.OFFSET_PAST_CLOCK
        cell(row) {
            val query = ListQuery(AfterNowFilter(QueryField("state.createdAt"), "P400000000000D"), limit = LIMIT)
            gateway.list(query, HTTP).toList().map { it.id() }
        }
    }

    @Test
    fun `matrix - an array of epochs grouped by date`() = blocking {
        val declaration = querySchema {
            field("state.remindAt") {
                items {
                    types(QueryValueType.INTEGER)
                    temporalEpoch()
                }
            }
        }
        val fixture = given(
            listOf(
                snapshot("r1", """{"remindAt":[$T0,${T0 + DAY}]}"""),
                snapshot("r2", """{"remindAt":[$T0]}"""),
            ),
            declared(declaration),
        )
        val remindAt = QueryField("state.remindAt")
        cell(SnapshotMatrixKnown.EPOCH_ARRAY) {
            listOf(
                "date-histogram" to AggregationGroup.DateHistogram(remindAt, "day", AggregationDateUnit.DAY),
                "date-part" to AggregationGroup.DatePart(remindAt, "weekday", AggregationDatePart.DAY_OF_WEEK),
            ).map { (label, group) ->
                val query = AggregationQuery(groupBy = listOf(group), metrics = listOf(AggregationMetric.Count("n")))
                "$label ${outcome(answerOf { fixture.aggregate(query).map { canonical(it) }.sorted() })}"
            }
        }
    }

    @Test
    fun `matrix - a pattern not written from the year down ranged, sorted and by relative time`() = blocking {
        val declaration = querySchema {
            field("state.issuedOn") {
                types(QueryValueType.STRING)
                temporalFormatted("dd/MM/yyyy")
            }
        }
        val fixture = given(
            listOf(snapshot("p1", """{"issuedOn":"02/01/2026"}"""), snapshot("p2", """{"issuedOn":"01/02/2026"}""")),
            declared(declaration),
        )
        val issuedOn = QueryField("state.issuedOn")
        cell(SnapshotMatrixKnown.PATTERN_TEXT) {
            unordered(fixture, listOf(issuedOn), "01/01/2026", "02/01/2026") +
                "today ${outcome(answerOf { fixture.ids(TodayFilter(issuedOn)) })}"
        }
    }

    @Test
    fun `matrix - a duration, a period and an offset time ranged and sorted`() = blocking {
        val properties = mapOf(
            "handlingTime" to mapOf("type" to "string", "format" to "duration"),
            "warranty" to mapOf("type" to "string", "format" to "duration", CLASS_KEYWORD to "java.time.Period"),
            "opensAt" to mapOf("type" to "string", "format" to "time"),
        )
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    type.context,
                    aggregates = listOf(
                        AggregateManifest(type.name, state = StateManifest(Manifest.schemaRef("State"))),
                    ),
                ),
            ),
            defs = mapOf("State" to mapOf("type" to "object", "properties" to properties)),
        )
        val fixture = given(
            listOf(
                snapshot("t1", """{"handlingTime":"PT10M","warranty":"P1Y","opensAt":"09:00+08:00"}"""),
                snapshot("t2", """{"handlingTime":"PT5M","warranty":"P2M","opensAt":"10:00Z"}"""),
            ),
            listOf(ManifestQuerySchemaSource(manifest)),
        )
        cell(SnapshotMatrixKnown.TIME_AMOUNTS) {
            val values = listOf("handlingTime" to "PT10M", "warranty" to "P1Y", "opensAt" to "09:00+08:00")
            values.flatMap { (name, value) -> unordered(fixture, listOf(QueryField("state.$name")), value, value) }
        }
    }

    /**
     * What a range, a sort and an equality on each of [fields] answer, each query on its own: a field whose text does
     * not order as its values is compared by equality only.
     */
    private suspend fun unordered(fixture: Fixture, fields: List<QueryField<*>>, bound: Any, equal: Any) =
        fields.flatMap { field ->
            listOf(
                "gt ${field.path} ${outcome(answerOf { fixture.ids(GreaterThanFilter(field, bound)) })}",
                "sort ${field.path} ${outcome(answerOf { fixture.ids(MatchAllFilter, listOf(Sort(field, ASC))) })}",
                "eq ${field.path} ${outcome(answerOf { fixture.ids(EqualFilter(field, equal)).sorted() })}",
            )
        }

    private fun names(vararg names: String) =
        names.map { snapshot(it.lowercase(), """{"name":"$it","status":"NEW","createdAt":$T0}""") }

    private fun gateway(fixture: Fixture, budget: QueryBudget) = DefaultQueryGateway(
        type,
        fixture.backend,
        FixedQueryModelSchemaProvider(fixture.schema),
        entryPolicy = QueryEntryPolicy(http = budget),
    )

    internal companion object {
        val NAME = QueryField("state.name")
        val QUANTITY = QueryField("state.quantity")
        val HTTP = QueryCaller(entry = QueryEntry.HTTP)
        const val LIMIT = 10
        const val TWO_POW_53 = 9.007199254740992E15
        const val ONE_THIRD = 0.3333333333333333
    }
}
