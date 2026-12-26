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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.query.AfterNowFilter
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.query.DefaultQueryGateway
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.schema.FixedQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.EXACT_PLAIN_AGGREGATE
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test

/**
 * The snapshot rows of the query backends' matrix (#7612): the verified findings of the reader notes S, R and T, each a
 * query every snapshot backend answers alike, or refuses alike at admission where its store may not answer it, never
 * with a store failure. Each row is a test of its own, on its own records; the cell asserts the row's expected answer,
 * the one its issue decided, unless [SnapshotMatrixKnown] lists the cell, which must then still answer as listed until
 * its issue is fixed. The column is the backend's [matrixColumn].
 */
@WowSpi
abstract class SnapshotMatrixCases internal constructor() : SnapshotHavingOperandCases() {
    private fun cell(
        row: QueryMatrixRow,
        expected: QueryAnswer = SnapshotMatrixKnown.expected(row.key),
        outOfContract: String? = null,
        answer: suspend () -> List<String>,
    ) = matrixCell(row, matrixColumn, SnapshotMatrixKnown.ENTRIES, expected, outOfContract) {
        blocking { answerOf(answer) }
    }

    @Test
    fun `matrix - the known differences name its rows and this column, each an answer the rule refuses`() {
        checkColumnTable(SnapshotMatrixKnown.ROWS, matrixColumn, SnapshotMatrixKnown.ENTRIES) { row ->
            SnapshotMatrixKnown.expected(row.key)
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

    /** Records with and without a status, and lines with and without a sku or a price. */
    private suspend fun nullGroupFixture() = given(
        listOf(
            snapshot("n1", """{"name":"N1","lines":[{"sku":"A","price":12},{"price":3}]}"""),
            snapshot("n2", """{"name":"N2","status":null,"lines":[{"sku":"A"},{"sku":"B","price":4}]}"""),
            snapshot("n3", """{"name":"N3","lines":[{"price":25}]}"""),
            snapshot("n4", """{"name":"N4","status":"NEW","lines":[]}"""),
            snapshot("n5", """{"name":"N5","status":"NEW","lines":[{"sku":"B","price":7}]}"""),
            snapshot("n6", """{"name":"N6","status":"PAID"}"""),
        ),
    )

    @Test
    fun `matrix - the null group of a top-N by count and of element groups under a root group`() = blocking {
        val fixture = nullGroupFixture()
        val count = AggregationMetric.Count("n")
        val n = QueryField("n")
        cell(SnapshotMatrixKnown.NULL_GROUP) {
            // A top-N by count: the storage's native one where it has it (Elasticsearch on one primary shard).
            val top = listOf(Sort.Direction.DESC, Sort.Direction.ASC).flatMap { direction ->
                fixture.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                        metrics = listOf(count),
                        sort = listOf(Sort(n, direction)),
                        limit = 2,
                    ),
                ).map { "top ${direction.name.lowercase()} " + canonical(it) }
            }
            // Element groups under a root group, in the order of their keys.
            val root = AggregationGroup.Terms(STATUS, "status", scope = AggregationGroupScope.ROOT)
            val lines = listOf(AggregationElement(QueryField("state.lines")))
            val inner = listOf(
                "terms" to AggregationGroup.Terms(QueryField("sku"), "sku"),
                "histogram" to AggregationGroup.Histogram(QueryField("price"), "bucket", 10.0),
            ).flatMap { (label, group) ->
                fixture.aggregate(
                    AggregationQuery(
                        elements = lines,
                        groupBy = listOf(root, group),
                        metrics = listOf(count),
                        sort = listOf(
                            Sort(QueryField("status"), Sort.Direction.ASC),
                            Sort(QueryField(group.alias), Sort.Direction.ASC)
                        ),
                    ),
                ).map { "inner $label " + canonical(it) }
            }
            top + inner
        }
    }

    @Test
    fun `matrix - the null group under a derived metric, and of two element groups in descending order`() = blocking {
        val fixture = nullGroupFixture()
        val count = AggregationMetric.Count("n")
        val lines = listOf(AggregationElement(QueryField("state.lines")))
        cell(SnapshotMatrixKnown.NULL_GROUP_DERIVED) {
            // A derived metric under the null group: Elasticsearch needs a multi-bucket parent for its bucket_script.
            val doubled = AggregationMetric.Derived(
                "d",
                DerivedExpression.Binary(
                    AggregationExpressionOperator.MULTIPLY,
                    DerivedExpression.MetricRef("n"),
                    DerivedExpression.Constant(2.0),
                ),
            )
            val derivedTop = fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                    metrics = listOf(count, doubled),
                    sort = listOf(Sort(QueryField("n"), Sort.Direction.DESC)),
                    limit = 2,
                ),
            ).map { "top derived " + canonical(it) }
            // Two element groups under a root group, descending: the null group of each level last.
            val descending = fixture.aggregate(
                AggregationQuery(
                    elements = lines,
                    groupBy = listOf(
                        AggregationGroup.Terms(STATUS, "status", scope = AggregationGroupScope.ROOT),
                        AggregationGroup.Terms(QueryField("sku"), "sku"),
                        AggregationGroup.Histogram(QueryField("price"), "bucket", 10.0),
                    ),
                    metrics = listOf(count, doubled),
                    sort = listOf("status", "sku", "bucket").map { Sort(QueryField(it), Sort.Direction.DESC) },
                ),
            ).map { "inner desc " + canonical(it) }
            derivedTop + descending
        }
    }

    @Test
    fun `matrix - ANY, FIRST and LAST answer a tie by the record's key, the aggregate id first`() = blocking {
        // Stored out of the key's order, two aggregate ids in two tenants, every quantity tied. The least key, "0",
        // holds a null name and no status, and the greatest, "e", no status: each metric skips them.
        val fixture = given(
            listOf(
                snapshot("c", """{"name":"A","status":"S3","quantity":5}"""),
                snapshot("e", """{"name":"E","quantity":5}"""),
                snapshot("b", """{"name":"Z","status":"S2","quantity":5}"""),
                snapshot("a", """{"name":"N","status":"S1","quantity":5}""", tenantId = OTHER_TENANT),
                snapshot("a", """{"name":"M","status":"S0","quantity":5}"""),
                snapshot("d", """{"name":"A","status":"S4","quantity":5}"""),
                snapshot("d", """{"name":"A","status":"S5","quantity":5}""", tenantId = OTHER_TENANT),
                snapshot("0", """{"name":null,"quantity":5}"""),
            ),
        )
        cell(SnapshotMatrixKnown.TIES_BY_KEY) {
            fixture.aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Any(NAME, "any"),
                        AggregationMetric.First(STATUS, "first", orderBy = QUANTITY),
                        AggregationMetric.Last(STATUS, "last", orderBy = QUANTITY),
                    ),
                ),
            ).map(::canonical)
        }
    }

    @Test
    fun `matrix - ANY inside elements is the first element by the record's key`() = blocking {
        val fixture = given(
            listOf(
                snapshot("c", """{"name":"C","lines":[{"sku":"P","price":1},{"sku":"P","price":1}]}"""),
                snapshot("a", """{"name":"A","lines":[{"sku":"Q","price":1}]}"""),
            ),
        )
        // A nested document holds only its element's fields: no sort reaches the record's key (#8007).
        val unordered = "a nested document cannot sort by the record's key (#8007)"
            .takeIf { ELEMENT_RECORD_KEY_UNORDERED in semanticDivergences }
        cell(SnapshotMatrixKnown.ANY_IN_ELEMENTS, outOfContract = unordered) {
            fixture.aggregate(
                AggregationQuery(
                    elements = listOf(AggregationElement(QueryField("state.lines"))),
                    metrics = listOf(AggregationMetric.Any(QueryField("sku"), "any")),
                ),
            ).map(::canonical)
        }
    }

    @Test
    fun `matrix - FIRST and LAST inside elements answer a tie by the record's key`() = blocking {
        val fixture = given(
            listOf(
                snapshot("c", """{"name":"C","lines":[{"sku":"P","price":1}]}"""),
                snapshot("a", """{"name":"A","lines":[{"sku":"Q","price":1}]}"""),
            ),
        )
        // A nested document holds only its element's fields: no sort reaches the record's key (#8007).
        val unordered = "a nested top_hits cannot sort by the record's key (#8007)"
            .takeIf { ELEMENT_RECORD_KEY_UNORDERED in semanticDivergences }
        cell(SnapshotMatrixKnown.EDGE_TIES_IN_ELEMENTS, outOfContract = unordered) {
            val price = QueryField("price")
            fixture.aggregate(
                AggregationQuery(
                    elements = listOf(AggregationElement(QueryField("state.lines"))),
                    metrics = listOf(
                        AggregationMetric.First(QueryField("sku"), "first", orderBy = price),
                        AggregationMetric.Last(QueryField("sku"), "last", orderBy = price),
                    ),
                ),
            ).map(::canonical)
        }
    }

    @Test
    fun `matrix - a histogram over a decimal field at a fractional interval`() = blocking {
        val fixture = given(
            listOf(
                snapshot("a", """{"name":"A","amount":10.50}"""),
                snapshot("b", """{"name":"B","amount":0.3}"""),
                snapshot("c", """{"name":"C","quantity":7}"""),
                snapshot("d", """{"name":"D","quantity":1}"""),
                snapshot("e", """{"name":"E","amount":29.9999999999999999}"""),
            ),
        )
        val row = SnapshotMatrixKnown.DECIMAL_HISTOGRAM
        // Elasticsearch maps a state number as a double, so it buckets in doubles by design (#7586).
        val doubles = "a state number is a double to the store (#7586)"
            .takeIf { EXACT_PLAIN_AGGREGATE in semanticDivergences }
        val amount = QueryField("state.amount")
        suspend fun histogram(label: String, group: AggregationGroup.Histogram) = fixture.aggregate(
            AggregationQuery(groupBy = listOf(group), metrics = listOf(AggregationMetric.Count("n"))),
        ).map { "$label " + canonical(it) }.sorted()
        cell(row, outOfContract = doubles) {
            // A field in decimals, an integer field too, floored past a quotient's rounding; an expression in doubles.
            listOf(0.07, 0.1, 3.0).flatMap { interval ->
                histogram("$interval", AggregationGroup.Histogram(amount, "bucket", interval))
            } + histogram("quantity 0.07", AggregationGroup.Histogram(QueryField("state.quantity"), "bucket", 0.07)) +
                histogram(
                    "expression 0.07",
                    AggregationGroup.Histogram(
                        alias = "bucket",
                        interval = 0.07,
                        expression = AggregationExpression.Field(amount),
                    ),
                )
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
                snapshot("e", """{"name":"E","status":"TENTH","quantity":1,"amount":0.1}"""),
                snapshot("f", """{"name":"F","status":"FIFTH","quantity":1,"amount":0.2}"""),
                snapshot("g", """{"name":"G","status":"FOUR_THIRDS","quantity":1,"amount":1}"""),
                snapshot("h", """{"name":"H","status":"FOUR_THIRDS","quantity":1,"amount":1}"""),
                snapshot("i", """{"name":"I","status":"FOUR_THIRDS","quantity":1,"amount":2}"""),
            ),
        )
        val row = SnapshotMatrixKnown.HAVING_EXACTNESS
        val status = listOf(AggregationGroup.Terms(QueryField("state.status"), "status"))
        // Elasticsearch computes a plain field's sum and average in doubles, and compares them so by design (#7590).
        val doubles = "a state number is a double to the store (#7590)"
            .takeIf { EXACT_PLAIN_AGGREGATE in semanticDivergences }
        cell(row, outOfContract = doubles) {
            val pastDouble = AggregationQuery(
                groupBy = status,
                metrics = listOf(
                    AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(QUANTITY), "total"),
                ),
                having = HavingExpression.Condition.of("total", ComparisonOperator.GT, TWO_POW_53),
            )
            val third = AggregationQuery(
                groupBy = status,
                metrics = listOf(numeric(AggregationFunction.AVG, "mean")),
                having = HavingExpression.Condition.of("mean", ComparisonOperator.EQ, ONE_THIRD),
            )
            val fourThirdsEq = AggregationQuery(
                groupBy = status,
                metrics = listOf(numeric(AggregationFunction.AVG, "mean")),
                having = HavingExpression.Condition.of("mean", ComparisonOperator.EQ, FOUR_THIRDS),
            )
            val fourThirdsGt = AggregationQuery(
                groupBy = status,
                metrics = listOf(numeric(AggregationFunction.AVG, "mean")),
                having = HavingExpression.Condition.of("mean", ComparisonOperator.GT, FOUR_THIRDS),
            )
            // The groups each HAVING keeps: the comparison is the question, not how a metric is printed.
            fixture.aggregate(pastDouble).map { "past " + it.path("status").asString() }.sorted() +
                fixture.aggregate(third).map { "third " + it.path("status").asString() }.sorted() +
                fixture.aggregate(fourThirdsEq).map { "four-thirds-eq " + it.path("status").asString() }.sorted() +
                fixture.aggregate(fourThirdsGt).map { "four-thirds-gt " + it.path("status").asString() }.sorted() +
                fixture.aggregate(tripled(status)).map { "derived " + it.path("status").asString() }.sorted() +
                fixture.aggregate(windows(status)).map { group ->
                    listOf("status", "total", "running").joinToString(" ", "window ") { group.path(it).asString() }
                }.sorted()
        }
    }

    @Test
    fun `matrix - a HAVING on percentile, variance and stddev compares in doubles`() = blocking {
        val fixture = given(
            listOf(
                snapshot("a", """{"name":"A","status":"BIG","quantity":9007199254740993}"""),
                snapshot("b", """{"name":"B","status":"PAIR","quantity":9007199254740992}"""),
                snapshot("c", """{"name":"C","status":"PAIR","quantity":9007199254740993}"""),
                snapshot("d", """{"name":"D","status":"SPREAD","quantity":1}"""),
                snapshot("e", """{"name":"E","status":"SPREAD","quantity":3}"""),
            ),
        )
        val status = listOf(AggregationGroup.Terms(STATUS, "status"))
        cell(SnapshotMatrixKnown.HAVING_SPREAD_PERCENTILE_DOUBLES) {
            spreadAndPercentileQueries(status).flatMap { (label, query) ->
                fixture.aggregate(query).map { "$label " + it.path("status").asString() }.sorted()
            }
        }
    }

    @Test
    fun `matrix - ANY, FIRST and LAST over a string past Elasticsearch's keyword limit`() = blocking {
        val overlong = "x".repeat(OVERLONG_KEYWORD_LENGTH)
        val fixture = given(
            listOf(
                snapshot("a", """{"name":"$overlong","status":"OVERLONG","quantity":1}"""),
                snapshot("b", """{"name":"Short","status":"OVERLONG","quantity":2}"""),
                snapshot("c", """{"name":"$overlong","status":"OVERLONG","quantity":3}"""),
                snapshot("d", """{"name":"Normal","status":"NORMAL","quantity":1}"""),
            ),
        )
        fun label(value: String): String = if (value == overlong) "overlong(${value.length})" else value
        val overlongSkipped = OVERLONG_KEYWORD_SKIPPED in semanticDivergences
        RoundingContract.assertOverlongFlag(fixture.schema, NAME, overlongSkipped)
        val expected = if (overlongSkipped) {
            SnapshotMatrixKnown.OVERLONG_KEYWORD_SKIPPED_ANSWER
        } else {
            SnapshotMatrixKnown.expected(SnapshotMatrixKnown.OVERLONG_KEYWORD_ANY_EDGE.key)
        }
        cell(SnapshotMatrixKnown.OVERLONG_KEYWORD_ANY_EDGE, expected) {
            fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                    metrics = listOf(
                        AggregationMetric.Any(NAME, "any"),
                        AggregationMetric.First(NAME, "first", orderBy = QUANTITY),
                        AggregationMetric.Last(NAME, "last", orderBy = QUANTITY),
                    ),
                    sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
                ),
            ).map { row ->
                "${row.path("status").asString()} any ${label(row.path("any").asString())} " +
                    "first ${label(row.path("first").asString())} last ${label(row.path("last").asString())}"
            }
        }
    }

    /** THIRD's mean tripled, at least 1: a derived metric reads an exact metric as a double, as the core does. */
    private fun tripled(status: List<AggregationGroup>) = AggregationQuery(
        groupBy = status,
        metrics = listOf(
            numeric(AggregationFunction.AVG, "mean"),
            AggregationMetric.Derived(
                "d",
                DerivedExpression.Binary(
                    AggregationExpressionOperator.MULTIPLY,
                    DerivedExpression.MetricRef("mean"),
                    DerivedExpression.Constant(3.0),
                ),
            ),
        ),
        having = HavingExpression.Condition.of("d", ComparisonOperator.GTE, 1.0),
    )

    /**
     * FIFTH (0.2) then TENTH (0.1): the total of their sums and the running average of their means, in doubles; the
     * total, a double metric, meets the operand's double, never its decimal text.
     */
    private fun windows(status: List<AggregationGroup>) = AggregationQuery(
        filter = InFilter(STATUS, listOf("TENTH", "FIFTH")),
        groupBy = status,
        metrics = listOf(
            numeric(AggregationFunction.SUM, "sum"),
            numeric(AggregationFunction.AVG, "mean"),
            AggregationMetric.Derived("total", DerivedExpression.Total("sum")),
            AggregationMetric.Derived(
                "running",
                DerivedExpression.Running(
                    "mean",
                    Sort(QueryField("status"), Sort.Direction.ASC),
                    function = RunningFunction.AVG,
                ),
            ),
        ),
        having = HavingExpression.Condition.of("total", ComparisonOperator.EQ, 0.30000000000000004),
    )

    @Test
    fun `matrix - a HAVING at a sum equal to a decimal operand`() = blocking {
        val fixture = given(
            listOf(
                snapshot("e", """{"name":"E","status":"TENTH","quantity":1,"amount":0.1}"""),
                snapshot("f", """{"name":"F","status":"FIFTH","quantity":1,"amount":0.2}"""),
            ),
        )
        cell(SnapshotMatrixKnown.HAVING_DECIMAL_OPERAND) {
            listOf(ComparisonOperator.EQ, ComparisonOperator.GT).flatMap { operator ->
                fixture.aggregate(
                    AggregationQuery(
                        groupBy = listOf(AggregationGroup.Terms(QueryField("state.status"), "status")),
                        metrics = listOf(numeric(AggregationFunction.SUM, "total")),
                        having = HavingExpression.Condition.of("total", operator, 0.1),
                    ),
                ).map { "${operator.name.lowercase()} 0.1 " + it.path("status").asString() }
            }
        }
    }

    @Test
    fun `matrix - a TERMS search with a leading minus and quoted text`() = blocking {
        val fixture = given(names("Beta", "Delta", "Gamma"))
        val row = SnapshotMatrixKnown.SEARCH_TERMS
        val expected = if (fixture.schema.supports(QueryCapability.FULL_TEXT_TERMS)) {
            SnapshotMatrixKnown.expected(row.key)
        } else {
            SnapshotMatrixKnown.SEARCH_REFUSED
        }
        cell(row, expected) {
            listOf(
                "beta -delta",
                "\"delta\" beta",
                "beta-delta",
                "-\"delta\"",
                "\\\"delta\\\" \\beta",
                "- \"\"",
            ).map { text ->
                "$text " + fixture.ids(SearchFilter(text)).sorted()
            }
        }
    }

    @Test
    fun `matrix - a search under OR beside an equality`() = blocking {
        val fixture = given(names("Beta", "Delta", "Gamma"))
        val row = SnapshotMatrixKnown.SEARCH_UNDER_OR
        val expected = when {
            !fixture.schema.supports(QueryCapability.FULL_TEXT_TERMS) -> SnapshotMatrixKnown.SEARCH_REFUSED
            SEARCH_UNDER_OR_REFUSED in semanticDivergences -> SnapshotMatrixKnown.STORAGE_REFUSED
            else -> SnapshotMatrixKnown.expected(row.key)
        }
        cell(row, expected) {
            fixture.ids(OrFilter(listOf(SearchFilter("delta"), EqualFilter(NAME, "Beta")))).sorted()
        }
    }

    @Test
    fun `matrix - an in, an ids and a contains-all of more values than a store's request holds`() = blocking {
        val fixture = given(names("Beta", "Delta") + snapshot("tagged", """{"name":"Tagged","probeTags":["Beta"]}"""))
        val refused = buildSet {
            if (LONG_LIST_REFUSED in semanticDivergences) addAll(listOf("in", "ids", "tags-in"))
            if (MANY_LONG_LIST_REFUSED in semanticDivergences) addAll(listOf("tags-in", "contains-all"))
        }
        val values = longList("Beta")
        val tags = QueryField("state.probeTags")
        cell(SnapshotMatrixKnown.LONG_LISTS, SnapshotMatrixKnown.longLists(refused)) {
            listOf(
                "in" to InFilter(NAME, values),
                "ids" to IdsFilter(values.map(String::lowercase)),
                // A collection: one containment of each value on PostgreSQL, a value of its own each.
                "tags-in" to InFilter(tags, values),
                "contains-all" to ContainsAllFilter(tags, values),
            ).map { (label, filter) -> "$label ${outcome(answerOf { fixture.ids(filter).sorted() })}" }
        }
    }

    @Test
    fun `matrix - a NUL in a group's missing key`() = blocking {
        val fixture = given(names("Beta", "Delta") + snapshot("bare", """{"name":"Bare"}"""))
        val row = SnapshotMatrixKnown.NUL_MISSING_KEY
        val expected = SnapshotMatrixKnown.STORAGE_REFUSED.takeIf { NUL_TEXT_REFUSED in semanticDivergences }
        cell(row, expected ?: SnapshotMatrixKnown.expected(row.key)) {
            fixture.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(STATUS, "status", missingKey = "a\u0000b")),
                    metrics = listOf(AggregationMetric.Count("n")),
                ),
            ).map(::canonical).sorted()
        }
    }

    @Test
    fun `matrix - a NUL in the operand of an equality, a membership and a range`() = blocking {
        val fixture = given(names("a", "ab", "b"))
        val nul = "a\u0000b"
        cell(SnapshotMatrixKnown.NUL_OPERANDS) {
            listOf(
                "eq" to EqualFilter(NAME, nul),
                "ne" to NotEqualFilter(NAME, nul),
                "in" to InFilter(NAME, listOf(nul, "b")),
                "not-in" to NotInFilter(NAME, listOf(nul, "b")),
                "lt" to LessThanFilter(NAME, nul),
                "lte" to LessThanOrEqualFilter(NAME, nul),
                "gt" to GreaterThanFilter(NAME, nul),
                "gte" to GreaterThanOrEqualFilter(NAME, nul),
                "between" to BetweenFilter(NAME, nul, "b"),
            ).map { (operator, filter) -> "$operator ${outcome(answerOf { fixture.ids(filter).sorted() })}" }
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
            } while (cursor != null)
            walked
        }
    }

    @Test
    fun `matrix - an unindexed sort with unindexed-sort-expensive and no expensive operators`() = blocking {
        val fixture = given(names("Beta", "Alpha"))
        val budget = QueryBudget(QueryBudget.HTTP_LABEL, allowExpensiveOperators = false, unindexedSortExpensive = true)
        val gateway = gateway(fixture, budget)
        val row = SnapshotMatrixKnown.UNINDEXED_SORT
        val query = ListQuery(MatchAllFilter, sort = listOf(Sort(NAME, Sort.Direction.ASC)), limit = LIMIT)
        // Refused where the store's binding says no index leads the sort, as admission reads it (#7588).
        val unindexed = fixture.schema.field(NAME)?.binding(QueryCapability.SORT)?.indexed == false
        val expected =
            if (unindexed) SnapshotMatrixKnown.EXPENSIVE else SnapshotMatrixKnown.expected(row.key)
        cell(row, expected, answer = ids(gateway, query))
    }

    @Test
    fun `matrix - an eq null with no expensive operators`() = blocking {
        val fixture = given(names("Beta"))
        val gateway = gateway(fixture, QueryBudget(QueryBudget.HTTP_LABEL, allowExpensiveOperators = false))
        val row = SnapshotMatrixKnown.EQ_NULL
        cell(row, answer = ids(gateway, ListQuery(EqualFilter(QueryField("state.status"), null), limit = LIMIT)))
    }

    @Test
    fun `matrix - an after-now offset past the clock's range`() = blocking {
        val fixture = given(names("Beta"))
        val gateway = gateway(fixture, QueryBudget(QueryBudget.HTTP_LABEL))
        val row = SnapshotMatrixKnown.OFFSET_PAST_CLOCK
        val query = ListQuery(AfterNowFilter(QueryField("state.createdAt"), "P400000000000D"), limit = LIMIT)
        cell(row, answer = ids(gateway, query))
    }

    @Test
    fun `matrix - exists and not-exists of a snapshot's owner, space, access and operators`() = blocking {
        val fixture = given(
            listOf(
                snapshot("none", """{"name":"None"}""", scope = Scope.NONE),
                snapshot(
                    "all",
                    """{"name":"All"}""",
                    scope = Scope("owner-1", "space-1"),
                    access = mapOf("region" to "east"),
                    operator = Operator("user-1", QueryBackendSpec.TENANT, false),
                    firstOperator = Operator("user-0", QueryBackendSpec.TENANT, false),
                ),
            ),
        )
        val id = QueryField(SnapshotFields.AGGREGATE_ID)
        cell(SnapshotMatrixKnown.SNAPSHOT_FIELDS) {
            SnapshotMatrixKnown.SNAPSHOT_EXISTENCE_FIELDS.flatMap { name ->
                val field = QueryField(name)
                listOf(
                    "exists $name ${fixture.ids(ExistsFilter(field)).sorted()}",
                    "not-exists $name ${fixture.ids(NotExistsFilter(field)).sorted()}",
                    "nor-exists $name ${fixture.ids(NorFilter(listOf(ExistsFilter(field)))).sorted()}",
                    "or $name ${fixture.ids(OrFilter(listOf(NotExistsFilter(field), EqualFilter(id, "all")))).sorted()}",
                    "metric-exists $name ${
                        fixture.aggregate(
                            AggregationQuery(metrics = listOf(AggregationMetric.Count("c", ExistsFilter(field)))),
                        ).map(::canonical)
                    }",
                    "metric-not-exists $name ${
                        fixture.aggregate(
                            AggregationQuery(metrics = listOf(AggregationMetric.Count("c", NotExistsFilter(field)))),
                        ).map(::canonical)
                    }",
                )
            } + listOf(
                "unknown " + outcome(answerOf { fixture.ids(ExistsFilter(QueryField("nosuch"))) }),
                "in-lines " + outcome(
                    answerOf {
                        val owner = ExistsFilter(QueryField(SnapshotFields.OWNER_ID))
                        fixture.ids(ElementMatchFilter(QueryField("state.lines"), owner))
                    },
                ),
            )
        }
    }

    private fun names(vararg names: String) =
        names.map { snapshot(it.lowercase(), """{"name":"$it","status":"NEW","createdAt":${QueryBackendSpec.T0}}""") }

    /** The ids the [gateway] lists for [query] at the HTTP entry: a row's answer, run by the cell. */
    private fun ids(gateway: DefaultQueryGateway, query: ListQuery): suspend () -> List<String> =
        { gateway.list(query, HTTP).toList().map { it.id() } }

    private fun gateway(fixture: Fixture, budget: QueryBudget) = DefaultQueryGateway(
        type,
        fixture.backend,
        FixedQueryModelSchemaProvider(fixture.schema),
        entryPolicy = QueryEntryPolicy(http = budget),
    )

    companion object {
        /**
         * For [semanticDivergences]: a store whose server cannot plan a search under an OR, which it refuses before any
         * request (`storage-unsupported`; MongoDB's `$text`, #7592).
         */
        const val SEARCH_UNDER_OR_REFUSED: String = "search.under-or-refused"

        /**
         * For [semanticDivergences]: a store that refuses an `in` of [LONG_LIST] values before any request
         * (`storage-unsupported`), past what its request holds (Elasticsearch's terms query, #7915; ClickHouse's
         * statement, #7934).
         */
        const val LONG_LIST_REFUSED: String = "filter.long-list-refused"

        /**
         * For [semanticDivergences]: a store that refuses an `in` or a `contains-all` of [LONG_LIST] values on a
         * collection before any request (`storage-unsupported`), past the values one statement binds (PostgreSQL's
         * 65,535, a containment of each value).
         */
        const val MANY_LONG_LIST_REFUSED: String = "filter.collection-long-list-refused"

        /**
         * For [semanticDivergences]: a store whose text cannot hold a NUL, which refuses before any request a query it
         * would have to answer with one (`storage-unsupported`; PostgreSQL, a group's `missingKey`).
         */
        const val NUL_TEXT_REFUSED: String = "text.nul-refused"

        /**
         * For [semanticDivergences]: a store whose nested element documents do not carry the enclosing record's key, so
         * `ANY`, `FIRST` and `LAST` inside elements cannot order ties by the record's key (Elasticsearch nested
         * documents, #8007).
         */
        const val ELEMENT_RECORD_KEY_UNORDERED: String = "aggregation.element-record-key-unordered"

        /**
         * For [semanticDivergences]: a store whose keyword index caps doc values at a length limit, so longer strings
         * are skipped by doc-value-backed `ANY`, `FIRST` and `LAST` aggregations (Elasticsearch `ignore_above = 8,191`,
         * #8015).
         */
        const val OVERLONG_KEYWORD_SKIPPED: String = "aggregation.overlong-keyword-skipped"

        /** The values of a long list: past Elasticsearch's 65,536 terms and ClickHouse's 262,144-byte statement. */
        internal const val LONG_LIST = 70_000

        /** [first], then distinct values no record holds, [LONG_LIST] in all. */
        internal fun longList(first: String): List<String> = listOf(first) + (1 until LONG_LIST).map { "v$it" }

        internal val NAME = QueryField("state.name")
        internal const val OTHER_TENANT = "tenant2"
        internal val QUANTITY = QueryField("state.quantity")
        internal val STATUS = QueryField("state.status")
        internal val HTTP = QueryCaller(entry = QueryEntry.HTTP)
        internal const val LIMIT = 10
        internal const val TWO_POW_53 = 9.007199254740992E15
        internal const val ONE_THIRD = 0.3333333333333333
        internal const val FOUR_THIRDS = 1.3333333333333333
        internal const val OVERLONG_KEYWORD_LENGTH = 8_200
    }
}

/** Percentile, variance and stddev HAVING queries that distinguish double evaluation from arbitrary-precision numeric. */
private fun spreadAndPercentileQueries(status: List<AggregationGroup>): List<Pair<String, AggregationQuery>> {
    val quantity = AggregationExpression.Field(SnapshotMatrixCases.QUANTITY)
    return listOf(
        "percentile-gt" to AggregationQuery(
            groupBy = status,
            metrics = listOf(AggregationMetric.Percentile(quantity, 50.0, "p")),
            having = HavingExpression.Condition.of("p", ComparisonOperator.GT, SnapshotMatrixCases.TWO_POW_53),
        ),
        "percentile-eq" to AggregationQuery(
            groupBy = status,
            metrics = listOf(AggregationMetric.Percentile(quantity, 50.0, "p")),
            having = HavingExpression.Condition.of("p", ComparisonOperator.EQ, SnapshotMatrixCases.TWO_POW_53),
        ),
        "variance-gt" to AggregationQuery(
            groupBy = status,
            metrics = listOf(AggregationMetric.Numeric(AggregationFunction.VARIANCE, quantity, "v")),
            having = HavingExpression.Condition.of("v", ComparisonOperator.GT, 0.0),
        ),
        "stddev-gt" to AggregationQuery(
            groupBy = status,
            metrics = listOf(AggregationMetric.Numeric(AggregationFunction.STDDEV, quantity, "sd")),
            having = HavingExpression.Condition.of("sd", ComparisonOperator.GT, 0.0),
        ),
    )
}
