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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction.MAX
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction.MIN
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction.SUM
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import org.junit.jupiter.api.Test

/** No whole number a dataset computes wraps around ([DatasetSums]). */
class DatasetSumsTest {
    private val counts = DatasetFixtures.analyst(
        "counts",
        listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("i8", "Int8"),
            SourceColumn("u16", "UInt16"),
            SourceColumn("i32", "Int32"),
            SourceColumn("i64", "Int64"),
            SourceColumn("u64", "UInt64"),
            SourceColumn("n64", "Nullable(Int64)"),
            SourceColumn("lc", "LowCardinality(UInt64)"),
            SourceColumn("i128", "Int128"),
            SourceColumn("i256", "Int256"),
            SourceColumn("d", "Decimal(18, 2)"),
            SourceColumn("f", "Float64"),
            SourceColumn("s", "String"),
            SourceColumn("at", "DateTime64(3, 'UTC')"),
        ),
        tenant = "tenant",
    )

    private fun bound(definition: DatasetDefinition): BoundDataset {
        val result = DatasetBinder.bind(definition, mapOf("counts" to counts))
        result.assert().describedAs(result.toString()).isInstanceOf(DatasetBinder.Result.Bound::class.java)
        return (result as DatasetBinder.Result.Bound).dataset
    }

    private fun selectOf(definition: DatasetDefinition): String =
        DatasetCompiler.compile(bound(definition), "shop", "counts", 1).select

    private val counted = DatasetDefinition(
        sources = listOf(DatasetSource("c", "counts")),
        subject = "c",
        columns = listOf(DatasetColumn("tenant", from = "c.tenant")),
    )

    private fun rolledUp(metrics: List<DatasetRollupMetric>) = counted.copy(
        rollups = listOf(
            DatasetRollup(
                alias = "r",
                sourceId = "counts",
                groupBy = listOf(DatasetRollupKey("tenant", "r.tenant")),
                metrics = metrics,
            ),
        ),
        joins = listOf(DatasetJoin("r", on = listOf(DatasetJoinKey("c.tenant", "r.tenant")))),
    )

    private fun filtersAs(table: List<Pair<String, String>>) = table.forEach { (filter, sql) ->
        selectOf(counted.copy(filters = listOf(filter))).assert().describedAs(filter).endsWith("WHERE ($sql)")
    }

    @Test
    fun `an integer should need the bits of its type, its literal or what computes it, and no other value any`() {
        val scope = bound(counted).scope
        val table = listOf(
            "c.i8" to 8,
            "c.u16" to 16,
            "c.i32" to 32,
            "c.i64" to 64,
            "c.u64" to 64,
            "c.n64" to 64,
            "c.lc" to 64,
            "c.i128" to 128,
            "c.i256" to 256,
            "0" to 1,
            "255" to 8,
            "-1" to 2,
            "c.i8 + c.u16" to 17,
            "c.i64 - 1" to 65,
            "c.i64 * c.u16" to 80,
            "-c.i32" to 33,
            "c.i64 % 10" to 64,
            "abs(c.i32)" to 32,
            "round(c.i32, 2)" to 32,
            "intDiv(c.i64, 2)" to 64,
            "if(c.i8 = 1, c.i32, null)" to 32,
            "coalesce(c.n64, 0)" to 64,
            "greatest(c.i8, c.u16)" to 16,
            "nullIf(c.i32, 0)" to 32,
            "toInt32(c.s)" to 32,
            "length(c.s)" to 64,
            "toYear(c.at)" to 16,
            "c.i64 / 2" to null,
            "c.d" to null,
            "c.f" to null,
            "c.s" to null,
            "c.at" to null,
            "1.5" to null,
            "'1'" to null,
            "true" to null,
            "null" to null,
            "c.i64 + c.d" to null,
            "-c.f" to null,
            "not (c.i8 = 1)" to null,
            "c.i64 = 1" to null,
            "c.i64 in (1)" to null,
            "c.i64 is null" to null,
            "c.i64 between 1 and 2" to null,
            "if(c.i8 = 1, c.i32, 1.5)" to null,
            "if(c.i8 = 1, null, null)" to null,
            "concat(c.s, 'x')" to null,
        )
        table.forEach { (text, bits) ->
            DatasetSums.integerBits(DatasetExpression.parse(text), scope).assert().describedAs(text).isEqualTo(bits)
        }
    }

    @Test
    fun `integer arithmetic that may need more than 64 bits should compute in 256, or as doubles past 191`() {
        val i64 = "toInt256(`c`.`i64`)"
        val double = "toFloat64(`c`.`i64`)"
        val table = listOf(
            // 64 bits hold it: the text of a definition that needs none stays.
            "c.i32 + c.i32" to "(`c`.`i32` + `c`.`i32`)",
            "c.i32 * c.i32" to "(`c`.`i32` * `c`.`i32`)",
            "toInt32(c.i64) * 2" to "(toInt32(`c`.`i64`) * 2)",
            "-c.i32" to "-(`c`.`i32`)",
            "c.i64 % 10" to "(`c`.`i64` % 10)",
            "intDiv(c.i64, 2)" to "intDiv(`c`.`i64`, 2)",
            "abs(c.i256)" to "abs(`c`.`i256`)",
            "c.i64 + 1" to "($i64 + toInt256(1))",
            "c.i64 - c.u64" to "($i64 - toInt256(`c`.`u64`))",
            "c.i64 * c.i64" to "($i64 * $i64)",
            "-c.i64" to "-($i64)",
            "c.i128 + 1" to "(toInt256(`c`.`i128`) + toInt256(1))",
            // The whole tree computes in one type, so nothing on the way wraps around either.
            "c.i32 * c.i32 + 1" to "((toInt256(`c`.`i32`) * toInt256(`c`.`i32`)) + toInt256(1))",
            // 64 + 64 + 63 bits, and one bit more.
            "c.i64 * c.i64 * 9223372036854775807" to "(($i64 * $i64) * toInt256(9223372036854775807))",
            "c.i64 * c.i64 * c.i64" to "(($double * $double) * $double)",
            "c.i256 + 1" to "(toFloat64(`c`.`i256`) + toFloat64(1))",
            // ClickHouse reads a literal past 64 bits as a double, and its text as it is.
            "c.i64 + 18446744073709551616" to "($i64 + toInt256('18446744073709551616'))",
            // An operand that is no sum itself is converted as a whole, with what it holds as wide as that needs.
            "c.i64 % 10 + 1" to "(toInt256((`c`.`i64` % 10)) + toInt256(1))",
            "(c.i64 + 1) % 10" to "(($i64 + toInt256(1)) % 10)",
            "intDiv(c.i64 + 1, 2)" to "intDiv(($i64 + toInt256(1)), 2)",
            "abs(c.i64) * 2" to "(toInt256(abs(`c`.`i64`)) * toInt256(2))",
            "if(c.i32 > 0, c.i64, 0) + 1" to "(toInt256(if((`c`.`i32` > 0), `c`.`i64`, 0)) + toInt256(1))",
            "coalesce(c.n64, 0) + c.i32" to "(toInt256(coalesce(`c`.`n64`, 0)) + toInt256(`c`.`i32`))",
            "nullIf(c.i64, 0) + 1" to "(toInt256(nullIf(`c`.`i64`, 0)) + toInt256(1))",
            // A double or a decimal computes as before, beside an integer that does not.
            "c.i64 / 2" to "(`c`.`i64` / 2)",
            "(c.i64 + 1) / 2" to "(($i64 + toInt256(1)) / 2)",
            "c.f * c.i64" to "(`c`.`f` * `c`.`i64`)",
            "c.f * (c.i64 + 1)" to "(`c`.`f` * ($i64 + toInt256(1)))",
            "c.i64 * 1.5" to "(`c`.`i64` * 1.5)",
        )
        filtersAs(table.map { (value, sql) -> "$value = 0" to "($sql = 0)" })
    }

    @Test
    fun `integers should be as wide as they need in every place of a definition, and no wider where a time takes them`() {
        val next = "(toInt256(`c`.`i64`) + toInt256(1))"
        filtersAs(
            listOf(
                "c.i64 + 1 in (c.i32, c.i64 + 1)" to "$next IN (`c`.`i32`, $next)",
                "(c.i64 + 1) is null" to "$next IS NULL",
                "c.i64 + 1 between 0 and c.i64 + 1" to "($next BETWEEN 0 AND $next)",
                "not (c.i64 + 1 = 0)" to "(NOT ifNull(($next = 0), 0))",
                "if(c.i64 + 1 > 0, 1, 0) = 1" to "(if(($next > 0), 1, 0) = 1)",
                // ClickHouse adds no 256-bit integer to a time, and takes none for a number of days.
                "c.at + c.i64 * 1 > c.at" to "((`c`.`at` + (`c`.`i64` * 1)) > `c`.`at`)",
                "addDays(c.at, c.i64 + 1) > c.at" to "(addDays(`c`.`at`, (`c`.`i64` + 1)) > `c`.`at`)",
                "toDate(addDays(c.at, c.i64 + 1)) > c.at" to
                    "(toDate(addDays(`c`.`at`, (`c`.`i64` + 1))) > `c`.`at`)",
            ),
        )
        selectOf(counted.copy(columns = listOf(DatasetColumn("next", expression = "c.i64 + 1")))).assert()
            .contains("$next AS `next`")
    }

    private data class Total(
        val function: DatasetRollupFunction,
        val value: String,
        val sql: String,
        val type: String,
    ) {
        /** The metric [name] of this value: a column's, or an expression's. */
        fun metric(name: String): DatasetRollupMetric = if (COLUMN.matches(value)) {
            DatasetRollupMetric(name, function, from = value)
        } else {
            DatasetRollupMetric(name, function, expression = value)
        }

        private companion object {
            val COLUMN = Regex("""r\.\w+""")
        }
    }

    @Test
    fun `a rollup should add up its integers in a type their total cannot outgrow, and say so to what reads it`() {
        val double = "toFloat64(`r`.`i64`)"
        val i64 = "toInt256(`r`.`i64`)"
        val totals = listOf(
            Total(SUM, "r.i8", "sum(toInt128(`r`.`i8`))", "Int128"),
            Total(SUM, "r.i64", "sum(toInt128(`r`.`i64`))", "Int128"),
            Total(SUM, "r.u64", "sum(toInt128(`r`.`u64`))", "Int128"),
            Total(SUM, "r.n64", "sum(toInt128(`r`.`n64`))", "Nullable(Int128)"),
            Total(SUM, "r.lc", "sum(toInt128(`r`.`lc`))", "Int128"),
            Total(SUM, "r.i128", "sum(toInt256(`r`.`i128`))", "Int256"),
            Total(SUM, "r.i256", "sum(`r`.`i256`)", "Int256"),
            Total(SUM, "r.d", "sum(`r`.`d`)", "Decimal(18, 2)"),
            Total(SUM, "r.f", "sum(`r`.`f`)", "Float64"),
            Total(SUM, "r.i32 * r.i32", "sum(toInt128((`r`.`i32` * `r`.`i32`)))", "Nullable(Int128)"),
            Total(SUM, "r.i64 * r.i32", "sum(toInt256(($i64 * toInt256(`r`.`i32`))))", "Nullable(Int256)"),
            Total(SUM, "r.i64 * r.i64 * r.i64", "sum((($double * $double) * $double))", "Nullable(Float64)"),
            Total(SUM, "-r.i64", "sum(toInt256(-($i64)))", "Int256"),
            Total(SUM, "-r.n64", "sum(toInt256(-(toInt256(`r`.`n64`))))", "Nullable(Int256)"),
            Total(
                SUM,
                "if(r.i32 = 1, r.i64, 0)",
                "sum(toInt128(if((`r`.`i32` = 1), `r`.`i64`, 0)))",
                "Nullable(Int128)",
            ),
            Total(SUM, "abs(r.i256)", "sum(abs(`r`.`i256`))", "Nullable(Int256)"),
            Total(
                SUM,
                "abs(r.i64 * r.i64 * r.i64)",
                "sum(abs((($double * $double) * $double)))",
                "Nullable(Float64)",
            ),
            Total(SUM, "r.f * r.i64", "sum((`r`.`f` * `r`.`i64`))", DatasetPathTypes.CH_FLOAT64),
            Total(MIN, "r.i64", "min(`r`.`i64`)", "Int64"),
            Total(MAX, "r.i32 + 1", "max((`r`.`i32` + 1))", "Nullable(Int64)"),
            Total(MAX, "r.i64 + 1", "max(($i64 + toInt256(1)))", "Nullable(Int128)"),
            Total(MAX, "r.i64 * r.i64 * 3", "max((($i64 * $i64) * toInt256(3)))", "Nullable(Int256)"),
        )
        val definition = rolledUp(totals.mapIndexed { index, total -> total.metric("m$index") })
        val select = selectOf(definition)
        val scope = bound(definition).scope
        totals.forEachIndexed { index, total ->
            select.assert().describedAs(total.toString()).contains("${total.sql} AS `m$index`")
            scope[DatasetExpression.Ref("r", "m$index")].type.assert().describedAs(total.toString())
                .isEqualTo(total.type)
        }
    }

    @Test
    fun `what computes with a total should be as wide as the total's type needs`() {
        val definition = rolledUp(listOf(DatasetRollupMetric("total", SUM, from = "r.i64")))
        selectOf(
            definition.copy(columns = listOf(DatasetColumn("twice", expression = "r.total + r.total"))),
        ).assert().contains("(toInt256(`r`.`total`) + toInt256(`r`.`total`)) AS `twice`")
    }
}
