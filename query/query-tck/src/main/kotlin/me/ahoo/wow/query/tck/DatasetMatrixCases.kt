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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.ID
import me.ahoo.wow.test.matrix.KnownDifference
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * The dataset rows of the query backends' matrix (#7612), as [SnapshotMatrixCases] holds the snapshots': each row a
 * test of its own on a table of its own, each cell judged against the row's expected answer unless [KNOWN] lists it.
 * The column is the backend's [matrixColumn].
 */
@WowSpi
abstract class DatasetMatrixCases internal constructor() : DatasetDateBucketCases() {
    @Test
    fun `matrix - the known differences name its rows and this column, each an answer the rule refuses`() {
        checkColumnTable(ROWS, matrixColumn, KNOWN) { EXPECTED.getValue(it.key) }
    }

    @Test
    fun `matrix - a NUL and an unpaired surrogate in a literal match on a string column`() = blocking {
        val target = target(table("matrix_literals", DatasetColumn.Type.STRING, "aXb", "Beta"))
        val name = QueryField(VALUE)
        matrixCell(LITERALS, matrixColumn, KNOWN, EXPECTED.getValue(LITERALS.key)) {
            blocking {
                answerOf {
                    SnapshotMatrixKnown.LITERALS.flatMap { (label, text) ->
                        StringComparison.entries.flatMap { comparison ->
                            listOf(
                                "contains" to ContainsFilter(name, text, comparison),
                                "starts-with" to StartsWithFilter(name, text, comparison),
                                "ends-with" to EndsWithFilter(name, text, comparison),
                            ).map { (operator, filter) ->
                                val ids = answerOf {
                                    target.list(ListQuery(filter, limit = LIMIT)).map { it.path(ID).asString() }
                                }
                                "$operator $label $comparison ${outcome(ids)}"
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `matrix - an in of more values than a store's request holds`() = blocking {
        val target = target(table("matrix_long_list", DatasetColumn.Type.STRING, "Beta", "Delta"))
        val expected = if (SnapshotMatrixCases.LONG_LIST_REFUSED in semanticDivergences) {
            QueryAnswer.Rows(
                listOf("in", "wide in", "backslash in").map { "$it refused ${QueryErrorCodes.STORAGE_UNSUPPORTED}" },
            )
        } else {
            EXPECTED.getValue(LONG_LIST.key)
        }
        // Many short values; and a few long ones, each within a parameter's bound and the statement short, their
        // parameters past the request URI ClickHouse reads.
        val lists = listOf(
            "in" to SnapshotMatrixCases.longList("Beta"),
            "wide in" to listOf("Beta") + (1..WIDE_VALUES).map { "w$it".padEnd(WIDE_VALUE_LENGTH, 'w') },
            // One value of backslashes, each two characters once the client escapes it: past a parameter's bound.
            "backslash in" to listOf("Beta", "\\".repeat(BACKSLASHES)),
        )
        matrixCell(LONG_LIST, matrixColumn, KNOWN, expected) {
            blocking {
                answerOf {
                    lists.map { (label, values) ->
                        val ids = answerOf {
                            target.list(ListQuery(InFilter(QueryField(VALUE), values), limit = LIMIT))
                                .map { it.path(ID).asString() }
                        }
                        "$label ${outcome(ids)}"
                    }
                }
            }
        }
    }

    @Test
    fun `matrix - a histogram over a decimal column at a fractional interval`() = blocking {
        val decimals = target(
            table("matrix_decimals", DatasetColumn.Type.DECIMAL, BigDecimal("10.50"), BigDecimal("0.3")),
        )
        val integers = target(table("matrix_integers", DatasetColumn.Type.INTEGER, 7L, 1L))
        val value = QueryField(VALUE)
        matrixCell(HISTOGRAM, matrixColumn, KNOWN, EXPECTED.getValue(HISTOGRAM.key)) {
            blocking {
                answerOf {
                    // A column in decimals, an integer column too; a group over an expression in doubles.
                    val expression = AggregationExpression.Field(value)
                    val groups = listOf(
                        "0.07" to AggregationGroup.Histogram(value, "bucket", 0.07),
                        "0.1" to AggregationGroup.Histogram(value, "bucket", 0.1),
                        "integer 0.07" to AggregationGroup.Histogram(value, "bucket", 0.07),
                        "expression 0.07" to AggregationGroup.Histogram(null, "bucket", 0.07, expression),
                    )
                    groups.flatMap { (label, group) ->
                        val target = if (label.startsWith("integer")) integers else decimals
                        target.aggregate(
                            AggregationQuery(groupBy = listOf(group), metrics = listOf(AggregationMetric.Count("n"))),
                        ).map { "$label " + canonical(it) }.sorted()
                    }
                }
            }
        }
    }

    @Test
    fun `matrix - ANY, FIRST and LAST answer a tie by the dataset's identity`() = blocking {
        // Inserted out of the identity's order, every rank tied.
        val ties = DatasetTable(
            name = "matrix_ties",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT, DatasetColumn.Type.STRING),
                DatasetColumn(VALUE, DatasetColumn.Type.STRING),
                DatasetColumn(RANK, DatasetColumn.Type.INTEGER),
            ),
            rows = listOf("r3" to "A", "r1" to "M", "r4" to "Z", "r2" to "B").map { (id, value) ->
                mapOf(ID to id, TENANT to "t1", VALUE to value, RANK to 5L)
            },
        )
        val target = target(ties)
        val value = QueryField(VALUE)
        val rank = QueryField(RANK)
        matrixCell(TIES, matrixColumn, KNOWN, EXPECTED.getValue(TIES.key)) {
            blocking {
                answerOf {
                    target.aggregate(
                        AggregationQuery(
                            metrics = listOf(
                                AggregationMetric.Any(value, "any"),
                                AggregationMetric.First(value, "first", orderBy = rank),
                                AggregationMetric.Last(value, "last", orderBy = rank),
                            ),
                        ),
                    ).map(::canonical)
                }
            }
        }
    }

    @Test
    fun `matrix - a HAVING at a decimal sum a double cannot hold`() = blocking {
        val big = target(table("matrix_having", DatasetColumn.Type.DECIMAL, BigDecimal("9999999999999999.99")))
        val thirds = target(
            table("matrix_having_thirds", DatasetColumn.Type.DECIMAL, BigDecimal(90), BigDecimal(90), BigDecimal(91)),
        )
        // ClickHouse scales a sum of 1000.00 up to 75 digits and overflows to a wrong answer.
        val thousand = target(table("matrix_having_tiny", DatasetColumn.Type.DECIMAL, BigDecimal(1000)))
        val ones = target(table("matrix_having_ones", DatasetColumn.Type.INTEGER, 1L, 1L, 1L))
        matrixCell(HAVING, matrixColumn, KNOWN, EXPECTED.getValue(HAVING.key)) {
            blocking {
                answerOf {
                    // The groups each HAVING keeps: the exact sum is below 10^16, the double it rounds to.
                    listOf(ComparisonOperator.LT, ComparisonOperator.EQ).map { operator ->
                        val rows = big.aggregate(
                            AggregationQuery(
                                groupBy = listOf(AggregationGroup.Terms(QueryField(TENANT), "tenant")),
                                metrics = listOf(
                                    AggregationMetric.Numeric(
                                        AggregationFunction.SUM,
                                        AggregationExpression.Field(QueryField(VALUE)),
                                        "total",
                                    ),
                                ),
                                having = HavingExpression.Condition.of("total", operator, TEN_POW_16),
                            ),
                        )
                        "${operator.name.lowercase()} 10^16 ${rows.size}"
                    } + thirds.havingRows(thousand) + thirds.countRows() + ones.integerSumRows()
                }
            }
        }
    }

    @Test
    fun `a HAVING operand past a double meets an exact sum as the number its text spells`(): Unit = blocking {
        val past = target(table("having_operand_past", DatasetColumn.Type.INTEGER, 9007199254740993L))
        val even = target(table("having_operand_even", DatasetColumn.Type.INTEGER, 9007199254740992L))
        val operand = BigDecimal("9007199254740993")
        // The groups each HAVING keeps (#9037): a double operand is 2^53 and meets the even sum, not the past one.
        listOf(
            "past eq" to (past to HavingExpression.Condition.of("total", ComparisonOperator.EQ, operand)),
            "past gt" to (past to HavingExpression.Condition.of("total", ComparisonOperator.GT, operand)),
            "past between" to (past to HavingExpression.Between.of("total", operand, operand)),
            "past in" to (past to HavingExpression.In.of("total", listOf(operand))),
            "even eq" to (even to HavingExpression.Condition.of("total", ComparisonOperator.EQ, operand)),
            "even lt" to (even to HavingExpression.Condition.of("total", ComparisonOperator.LT, operand)),
        ).map { (label, query) ->
            val (target, having) = query
            val rows = target.aggregate(
                AggregationQuery(
                    groupBy = listOf(AggregationGroup.Terms(QueryField(TENANT), "tenant")),
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField(VALUE)),
                            "total",
                        ),
                    ),
                    having = having,
                ),
            )
            "$label ${rows.size}"
        }.assert().isEqualTo(
            if (SnapshotAggregationCases.EXACT_PLAIN_AGGREGATE in semanticDivergences) {
                // In doubles both sums and the operand are 2^53.
                listOf("past eq 1", "past gt 0", "past between 1", "past in 1", "even eq 1", "even lt 0")
            } else {
                listOf("past eq 1", "past gt 0", "past between 1", "past in 1", "even eq 0", "even lt 1")
            },
        )
    }

    /**
     * The groups two more HAVINGs keep: over 90 + 90 + 91, a derived third, a double, equal to the double 271 / 3;
     * and [tiny]'s exact sum past a tiny operand, which a store must not scale the sum up to (#7590).
     */
    private suspend fun Target.havingRows(tiny: Target): List<String> {
        val total =
            AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(QueryField(VALUE)), "total")
        val third = AggregationMetric.Derived(
            "third",
            DerivedExpression.Binary(
                AggregationExpressionOperator.DIVIDE,
                DerivedExpression.MetricRef("total"),
                DerivedExpression.Constant(3.0),
            ),
        )
        val tenant = listOf(AggregationGroup.Terms(QueryField(TENANT), "tenant"))
        val derived = aggregate(
            AggregationQuery(
                groupBy = tenant,
                metrics = listOf(total, third),
                having = HavingExpression.Condition.of("third", ComparisonOperator.EQ, 271.0 / 3),
            ),
        )
        val pastTiny = tiny.aggregate(
            AggregationQuery(
                groupBy = tenant,
                metrics = listOf(total),
                having = HavingExpression.Condition.of("total", ComparisonOperator.GT, TEN_POW_MINUS_75),
            ),
        )
        return listOf("third eq 271/3 ${derived.size}", "total gt 10^-75 ${pastTiny.size}")
    }

    /**
     * A count of 3, exact at scale 0, against operands it cannot equal: a store rounds the operand to the count's
     * scale toward the operator's side, never scales the count up, and keeps an operand past an Int256's range (2^255
     * and up, as 10^77 and 10^80 are) a double (#7590).
     */
    private suspend fun Target.countRows(): List<String> = listOf(
        "gt 2.5" to HavingExpression.Condition.of("n", ComparisonOperator.GT, 2.5),
        "gte 3.5" to HavingExpression.Condition.of("n", ComparisonOperator.GTE, 3.5),
        "eq 2.5" to HavingExpression.Condition.of("n", ComparisonOperator.EQ, 2.5),
        "ne 2.5" to HavingExpression.Condition.of("n", ComparisonOperator.NE, 2.5),
        "lt 10^77" to HavingExpression.Condition.of("n", ComparisonOperator.LT, TEN_POW_77),
        "lt 10^80" to HavingExpression.Condition.of("n", ComparisonOperator.LT, TEN_POW_80),
    ).map { (label, having) ->
        val rows = aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField(TENANT), "tenant")),
                metrics = listOf(AggregationMetric.Count("n")),
                having = having,
            ),
        )
        "count $label ${rows.size}"
    }

    /** An integer column's sum of 3, exact at scale 0, against fractional operands on either side (#7590). */
    private suspend fun Target.integerSumRows(): List<String> = listOf(
        "lte 2.5" to HavingExpression.Condition.of("total", ComparisonOperator.LTE, 2.5),
        "lt 3.5" to HavingExpression.Condition.of("total", ComparisonOperator.LT, 3.5),
        "gt 2.5" to HavingExpression.Condition.of("total", ComparisonOperator.GT, 2.5),
    ).map { (label, having) ->
        val rows = aggregate(
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(QueryField(TENANT), "tenant")),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField(VALUE)),
                        "total",
                    ),
                ),
                having = having,
            ),
        )
        "integer sum $label ${rows.size}"
    }

    @Test
    fun `matrix - the null group of a histogram and an expression group over a nullable column`() = blocking {
        val nulls = DatasetTable(
            name = "matrix_null_groups",
            columns = listOf(
                DatasetColumn(ID, DatasetColumn.Type.STRING),
                DatasetColumn(TENANT, DatasetColumn.Type.STRING),
                DatasetColumn(VALUE, DatasetColumn.Type.DECIMAL, nullable = true),
            ),
            rows = listOf(
                mapOf(ID to "r1", TENANT to "t1", VALUE to BigDecimal("12")),
                mapOf(ID to "r2", TENANT to "t1", VALUE to null),
                mapOf(ID to "r3", TENANT to "t1"),
                mapOf(ID to "r4", TENANT to "t1", VALUE to BigDecimal("4")),
            ),
        )
        val target = target(nulls)
        val value = QueryField(VALUE)
        matrixCell(NULL_GROUP, matrixColumn, KNOWN, EXPECTED.getValue(NULL_GROUP.key)) {
            blocking {
                answerOf {
                    listOf(
                        "histogram" to AggregationGroup.Histogram(value, "key", 10.0),
                        "terms" to AggregationGroup.Terms(alias = "key", expression = AggregationExpression.Field(value)),
                    ).flatMap { (label, group) ->
                        target.aggregate(
                            AggregationQuery(
                                groupBy = listOf(group),
                                metrics = listOf(AggregationMetric.Count("n")),
                                sort = listOf(Sort(QueryField("key"), Sort.Direction.ASC)),
                            ),
                        ).map { "$label " + canonical(it) }
                    }
                }
            }
        }
    }

    /** A table [name] of one [type] column, `value`, holding [values], one row each, in tenant `t1`. */
    private fun table(name: String, type: DatasetColumn.Type, vararg values: Any) = DatasetTable(
        name = name,
        columns = listOf(
            DatasetColumn(ID, DatasetColumn.Type.STRING),
            DatasetColumn(TENANT, DatasetColumn.Type.STRING),
            DatasetColumn(VALUE, type),
        ),
        rows = values.mapIndexed { index, value -> mapOf(ID to "r${index + 1}", TENANT to "t1", VALUE to value) },
    )

    internal companion object {
        private const val TENANT = "tenant_id"
        private const val VALUE = "value"
        private const val RANK = "rank"
        private const val LIMIT = 10

        /** T-F11 (#7594) on a dataset's string column. */
        val LITERALS = QueryMatrixRow("dataset-literal-nul-surrogate")

        /** T-F2 (#7586, decided exact) on a dataset's decimal column. */
        val HISTOGRAM = QueryMatrixRow("dataset-decimal-histogram")

        /** U-F3 (#7547): the NULL group of a HISTOGRAM and of an expression TERMS over a nullable column. */
        val NULL_GROUP = QueryMatrixRow("dataset-null-group")

        /** #7899 and #7933: ANY, FIRST and LAST answer a tie by the record's key, the dataset's identity first. */
        val TIES = QueryMatrixRow("dataset-ties-by-identity")

        /** #7934 and #7915: an `in` of more values than a store's request holds. */
        val LONG_LIST = QueryMatrixRow("dataset-long-list")

        /** The long values of the wide list: 9 of 120,000 characters, past 1 MiB in all. */
        private const val WIDE_VALUES = 9
        private const val WIDE_VALUE_LENGTH = 120_000

        /** The backslashes of one value: 120,000 bytes as written, 240,000 as the client sends them. */
        private const val BACKSLASHES = 40_000

        /** #7590 (decided exact): a HAVING over a decimal column's sum a double cannot hold. */
        val HAVING = QueryMatrixRow("dataset-having-exactness")
        const val TEN_POW_16 = 1.0E16
        const val TEN_POW_MINUS_75 = 1.0E-75
        const val TEN_POW_77 = 1.0E77
        const val TEN_POW_80 = 1.0E80

        val ROWS = listOf(LITERALS, HISTOGRAM, NULL_GROUP, TIES, HAVING, LONG_LIST)

        val EXPECTED: Map<String, QueryAnswer> = mapOf(
            LITERALS.key to SnapshotMatrixKnown.expected(SnapshotMatrixKnown.LITERAL_CONTROLS.key),
            HISTOGRAM.key to QueryAnswer.Rows(
                listOf(
                    "0.07 {bucket:0.28,n:1}",
                    "0.07 {bucket:10.5,n:1}",
                    "0.1 {bucket:0.3,n:1}",
                    "0.1 {bucket:10.5,n:1}",
                    "integer 0.07 {bucket:0.98,n:1}",
                    "integer 0.07 {bucket:7,n:1}",
                    "expression 0.07 {bucket:0.28,n:1}",
                    "expression 0.07 {bucket:10.430000000000001,n:1}",
                ),
            ),
            // Rows where the store takes the lists; refused before any request where it cannot (ClickHouse's statement
            // and request URI).
            LONG_LIST.key to QueryAnswer.Rows(listOf("in [r1]", "wide in [r1]", "backslash in [r1]")),
            // 9999999999999999.99 is below 10^16, and not equal to it.
            HAVING.key to QueryAnswer.Rows(
                listOf(
                    "lt 10^16 1",
                    "eq 10^16 0",
                    "third eq 271/3 1",
                    "total gt 10^-75 1",
                    "count gt 2.5 1",
                    "count gte 3.5 0",
                    "count eq 2.5 0",
                    "count ne 2.5 1",
                    "count lt 10^77 1",
                    "count lt 10^80 1",
                    "integer sum lte 2.5 0",
                    "integer sum lt 3.5 1",
                    "integer sum gt 2.5 1",
                ),
            ),
            NULL_GROUP.key to QueryAnswer.Rows(
                listOf(
                    "histogram {key:null,n:2}",
                    "histogram {key:0,n:1}",
                    "histogram {key:10,n:1}",
                    "terms {key:null,n:2}",
                    "terms {key:4,n:1}",
                    "terms {key:12,n:1}",
                ),
            ),
            // ANY and FIRST: r1's value, the least id; LAST: r4's, the greatest.
            TIES.key to QueryAnswer.Rows(listOf("{any:\"M\",first:\"M\",last:\"Z\"}")),
        )

        /** The cells that answer otherwise on `main`, each with its issue and the answer it gives there. */
        val KNOWN: List<KnownDifference<QueryAnswer>> = emptyList()
    }
}
