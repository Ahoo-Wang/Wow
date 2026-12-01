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

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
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
    fun `matrix - a histogram over a decimal column at a fractional interval`() = blocking {
        val decimals = table("matrix_decimals", DatasetColumn.Type.DECIMAL, BigDecimal("10.50"), BigDecimal("0.3"))
        val target = target(decimals)
        matrixCell(HISTOGRAM, matrixColumn, KNOWN, EXPECTED.getValue(HISTOGRAM.key)) {
            blocking {
                answerOf {
                    listOf(0.07, 0.1).flatMap { interval ->
                        target.aggregate(
                            AggregationQuery(
                                groupBy = listOf(AggregationGroup.Histogram(QueryField(VALUE), "bucket", interval)),
                                metrics = listOf(AggregationMetric.Count("n")),
                            ),
                        ).map { "$interval " + canonical(it) }.sorted()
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
        private const val LIMIT = 10

        /** T-F11 (#7594) on a dataset's string column. */
        val LITERALS = QueryMatrixRow("dataset-literal-nul-surrogate")

        /** T-F2 (#7586, decided exact) on a dataset's decimal column. */
        val HISTOGRAM = QueryMatrixRow("dataset-decimal-histogram")

        val ROWS = listOf(LITERALS, HISTOGRAM)

        val EXPECTED: Map<String, QueryAnswer> = mapOf(
            LITERALS.key to SnapshotMatrixKnown.expected(SnapshotMatrixKnown.LITERAL_CONTROLS.key, ""),
            HISTOGRAM.key to SnapshotMatrixKnown.expected(SnapshotMatrixKnown.DECIMAL_HISTOGRAM.key, ""),
        )

        /** The cells that answer otherwise on `main`, each with its issue and the answer it gives there. */
        val KNOWN: List<KnownDifference<QueryAnswer>> = listOf(
            // The reference buckets a decimal column in doubles, as it does a snapshot's decimal field.
            KnownDifference(
                HISTOGRAM.key,
                "memory",
                7586,
                SnapshotMatrixKnown.ENTRIES.single { it.row == SnapshotMatrixKnown.DECIMAL_HISTOGRAM.key }.answer,
            ),
            // ClickHouse holds Decimal(18, 2) and buckets it as toFloat64 (ClickHouseAggregationCompiler): listed under
            // #7586 until the coordinator says which issue holds it.
            KnownDifference(
                HISTOGRAM.key,
                "clickhouse",
                7586,
                SnapshotMatrixKnown.ENTRIES.single { it.row == SnapshotMatrixKnown.DECIMAL_HISTOGRAM.key }.answer,
            ),
        )
    }
}
