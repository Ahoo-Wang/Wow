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
            SourceColumn("n256", "Nullable(Int256)"),
            SourceColumn("u256", "UInt256"),
            SourceColumn("d", "Decimal(18, 2)"),
            SourceColumn("nd", "Nullable(Decimal(18, 4))"),
            SourceColumn("big", "Decimal(76, 38)"),
            SourceColumn("f", "Float64"),
            SourceColumn("f32", "Float32"),
            SourceColumn("nf", "Nullable(Float64)"),
            SourceColumn("s", "String"),
            SourceColumn("flag", "Bool"),
            SourceColumn("day", "Date"),
            SourceColumn("at", "DateTime64(3, 'UTC')"),
            SourceColumn("any", "Dynamic"),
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
    fun `a flag should be no integer of its own, and one bit of the arithmetic that takes it`() {
        val scope = bound(counted).scope
        val table = listOf(
            "c.flag" to null,
            "if(c.i8 = 1, c.flag, false)" to null,
            "(c.i8 = 1) * c.i64 * c.u64" to 129,
            "(c.i8 in (1)) + 10" to 5,
            "c.flag - c.flag" to 2,
            "-(c.s = 'x')" to 2,
            "true * c.i32" to 33,
            "like(c.s, 'x%') * c.i8" to 9,
            "coalesce(c.flag, 0) * c.i64" to 65,
            "c.flag * c.d" to null,
            "c.flag * c.s" to null,
        )
        table.forEach { (text, bits) ->
            DatasetSums.integerBits(DatasetExpression.parse(text), scope).assert().describedAs(text).isEqualTo(bits)
        }
    }

    /**
     * What each kind of value is beside each kind: an integer of up to 64 bits (`I`) or more (`W`), a decimal, a double
     * (`F`), a flag (`L`), a time, a null, a value whose type its row tells (`Y`), or what nothing computes with (`O`).
     */
    @Test
    fun `every pair of kinds should have one type under every operator and in a choice`() {
        val types = ExprTypes(bound(counted).scope)
        val kinds = listOf("c.i32", "c.i128", "c.flag", "c.d", "c.big", "c.f", "c.day", "c.at", "null", "c.any", "c.s")
        val double = "FFFFFFOONYO"
        val none = "OOOOOOOONYO"
        val last = listOf("NNNNNNNNNNN", "YYYYYYYYNYY", none)
        val numbers = listOf("IWIDFFOONYO", "WWWDFFOONYO", "IWIDFFOONYO", "DDDDFFOONYO", double, double)
        val moved = listOf("IWIDFFTTNYO", "WWWDFFTTNYO", "IWIDFFTTNYO", "DDDDFFOONYO", double, double)
        val quotient = "FFFDFFOONYO"
        // ClickHouse's `intDiv` gives an integer, of decimals too, and beside one of more than 64 bits one as wide.
        val whole = listOf("IWIIIIOONYO", "WWWWIIOONYO", "IWIIIIOONYO", "IWIIIIOONYO", "IIIIIIOONYO", "IIIIIIOONYO")
        val tables = mapOf(
            "(%s) + (%s)" to moved + listOf("TTTOOOOONYO", "TTTOOOOONYO") + last,
            "(%s) - (%s)" to numbers + listOf("TTTOOOIDNYO", "TTTOOODDNYO") + last,
            "(%s) * (%s)" to numbers + listOf(none, none) + last,
            "(%s) / (%s)" to
                listOf(quotient, quotient, quotient, "DDDDFFOONYO", double, double, none, none) + last,
            "(%s) %% (%s)" to numbers + listOf("IIIOFFOONYO", none) + last,
            "intDiv(%s, %s)" to whole + listOf(none, none) + last,
            "if(c.i8 = 1, %s, %s)" to listOf(
                "IWIDFFOOIYO", "WWWDFFOOWYO", "IWLDFFOOLYO", "DDDDFFOODYO", "FFFFFFOOFYO", "FFFFFFOOFYO",
                "OOOOOOTTTYO", "OOOOOOTTTYO", "IWLDFFTTNYO", "YYYYYYYYYYY", "OOOOOOOOOYO",
            ),
        )
        tables.forEach { (form, rows) ->
            rows.assert().describedAs(form).hasSameSizeAs(kinds)
            kinds.zip(rows).forEach { (left, row) ->
                val letters = kinds.joinToString("") { right ->
                    letterOf(types.taken(DatasetExpression.parse(form.format(left, right))))
                }
                letters.assert().describedAs("$form of $left and each of $kinds").isEqualTo(row)
            }
        }
    }

    private fun letterOf(type: ExprType): String = when (type) {
        is ExprType.Whole -> if (type.wide) "W" else "I"
        is ExprType.Decimal -> "D"
        ExprType.Float -> "F"
        ExprType.Flag -> "L"
        is ExprType.Temporal -> "T"
        ExprType.Null -> "N"
        ExprType.Dynamic -> "Y"
        ExprType.Other -> "O"
    }

    @Test
    fun `a value should have the type ClickHouse computes with it as`() {
        listOf(
            "UInt32" to ExprType.Whole(32, signed = false),
            "LowCardinality(Nullable(Int8))" to ExprType.Whole(8, signed = true),
            "SimpleAggregateFunction(sum, Int64)" to ExprType.Whole(64, signed = true),
            "Decimal(9, 2)" to ExprType.Decimal(2),
            "Nullable(Decimal(38, 4))" to ExprType.Decimal(4, bits = 128),
            "Decimal(76, 38)" to ExprType.Decimal(38, bits = 256),
            "Decimal32(3)" to ExprType.Decimal(3),
            "Decimal256(5)" to ExprType.Decimal(5, bits = 256),
            "Nullable(Float32)" to ExprType.Float,
            "Nullable(Bool)" to ExprType.Flag,
            "Date" to ExprType.Temporal(),
            "SimpleAggregateFunction(max, Date32)" to ExprType.Temporal(),
            "DateTime('UTC')" to ExprType.Temporal(),
            "Nullable(DateTime)" to ExprType.Temporal(),
            "DateTime64(6)" to ExprType.Temporal(6),
            "Nullable(DateTime64(9, 'UTC'))" to ExprType.Temporal(9),
            "Dynamic(max_types=16)" to ExprType.Dynamic,
            "JSON(a Int64)" to ExprType.Dynamic,
            "Array(Int64)" to ExprType.Other,
            "Nullable(String)" to ExprType.Other,
        ).forEach { (type, expected) ->
            DatasetValueTypes.exprTypeOf(type).assert().describedAs(type).isEqualTo(expected)
        }
        val types = ExprTypes(bound(counted).scope)
        listOf(
            "c.d * c.nd" to ExprType.Decimal(6),
            "c.d / c.nd" to ExprType.Decimal(4),
            "c.d * c.i128" to ExprType.Decimal(2, bits = 256),
            "intDiv(c.d, 2)" to ExprType.Whole(64, signed = true),
            "intDiv(c.d * c.i128, 2)" to ExprType.Whole(256, signed = true),
            // Every digit of the integer beside the fraction digits of the decimal: more than 18.
            "if(c.i8 = 1, c.d, c.i64)" to ExprType.Decimal(2, bits = 128),
            "if(c.i8 = 1, c.nd, c.i128)" to ExprType.Decimal(4, bits = 256),
            "toDecimal64(c.s, 3)" to ExprType.Decimal(3),
            "toDecimal64(c.s, 1 + 2)" to ExprType.Decimal(18),
            "c.at - c.at" to ExprType.Decimal(3),
            "toDateTime64(c.s, 6) - c.at" to ExprType.Decimal(6),
            "now() - c.at" to ExprType.Decimal(3),
            "c.day - toDate(c.at)" to ExprType.Whole(32, signed = true),
            "addDays(c.at, 1)" to ExprType.Temporal(3),
            "addDays(c.s, 1)" to ExprType.Temporal(3),
            "toStartOfDay(c.at)" to ExprType.Temporal(),
            "toStartOfDay(c.any)" to ExprType.Dynamic,
            "abs(c.i64)" to ExprType.Whole(64, signed = false),
            "round(c.flag)" to ExprType.Whole(1, signed = false),
            // Neither gives what comes after the first that is never null.
            "coalesce(c.i64, c.any)" to ExprType.Whole(64, signed = true),
            "ifNull(c.i64, c.f)" to ExprType.Whole(64, signed = true),
            "coalesce(c.n64, c.f)" to ExprType.Float,
            // A literal past 64 bits is a double beside another one or a decimal, and an integer beside one.
            "c.d + 18446744073709551616" to ExprType.Float,
            "c.i64 + 18446744073709551616" to ExprType.Whole(66, signed = true),
        ).forEach { (text, expected) ->
            types.of(DatasetExpression.parse(text)).assert().describedAs(text).isEqualTo(expected)
        }
    }

    @Test
    fun `integer arithmetic that may need more than 64 bits should compute in 256, and never as doubles`() {
        val i64 = "toInt256(`c`.`i64`)"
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
            "c.i64 * c.i64 * 9223372036854775807" to "(($i64 * $i64) * toInt256(9223372036854775807))",
            "c.i64 * c.i64 * c.i64" to "(($i64 * $i64) * $i64)",
            // What has 256 bits already is not converted again; without a sign, it is.
            "c.i256 + 1" to "(`c`.`i256` + toInt256(1))",
            "c.n256 - c.i64" to "(`c`.`n256` - $i64)",
            "-c.i256" to "-(`c`.`i256`)",
            "c.i256 * c.i128" to "(`c`.`i256` * toInt256(`c`.`i128`))",
            "c.u256 + 1" to "(toInt256(`c`.`u256`) + toInt256(1))",
            // ClickHouse reads a literal past 64 bits as a double, and its text as it is.
            "c.i64 + 18446744073709551616" to "($i64 + toInt256('18446744073709551616'))",
            "18446744073709551617 % c.i64" to "(toInt256('18446744073709551617') % `c`.`i64`)",
            "intDiv(18446744073709551617, 2)" to "intDiv(toInt256('18446744073709551617'), 2)",
            "abs(18446744073709551617)" to "abs(toInt256('18446744073709551617'))",
            "18446744073709551617 / c.i64" to "(18446744073709551617 / `c`.`i64`)",
            // The days between two dates are an integer, and so is what is left of a date's own.
            "(c.day - c.day) * c.i64" to "(toInt256((`c`.`day` - `c`.`day`)) * $i64)",
            "c.day % 7 * c.i64" to "(toInt256((`c`.`day` % 7)) * $i64)",
            "coalesce(c.i64, c.any) * c.i64" to "(toInt256(coalesce(`c`.`i64`, `c`.`any`)) * $i64)",
            // An operand that is no sum itself is converted as a whole, with what it holds as wide as that needs.
            "c.i64 % 10 + 1" to "(toInt256((`c`.`i64` % 10)) + toInt256(1))",
            "(c.i64 + 1) % 10" to "(($i64 + toInt256(1)) % 10)",
            "intDiv(c.i64 + 1, 2)" to "intDiv(($i64 + toInt256(1)), 2)",
            "abs(c.i64) * 2" to "(toInt256(abs(`c`.`i64`)) * toInt256(2))",
            "if(c.i32 > 0, c.i64, 0) + 1" to "(toInt256(if((`c`.`i32` > 0), `c`.`i64`, 0)) + toInt256(1))",
            "coalesce(c.n64, 0) + c.i32" to "(toInt256(coalesce(`c`.`n64`, 0)) + toInt256(`c`.`i32`))",
            "nullIf(c.i64, 0) + 1" to "(toInt256(nullIf(`c`.`i64`, 0)) + toInt256(1))",
            "c.i64 / 2" to "(`c`.`i64` / 2)",
            "(c.i64 + 1) / 2" to "(($i64 + toInt256(1)) / 2)",
        )
        filtersAs(table.map { (value, sql) -> "$value = 0" to "($sql = 0)" })
    }

    /** ClickHouse 25.3 refuses `+`, `-` and `*` of a double and an `Int128` or `Int256` (`Code: 43`). */
    @Test
    fun `an integer of more than 64 bits should compute as a double beside one`() {
        val next = "(toInt256(`c`.`i64`) + toInt256(1))"
        val table = listOf(
            "c.f * (c.i64 + 1)" to "(`c`.`f` * toFloat64($next))",
            "(c.i64 + 1) * 1.5" to "(toFloat64($next) * 1.5)",
            "c.i128 + 1e3" to "(toFloat64(`c`.`i128`) + 1e3)",
            "c.f + c.i128" to "(`c`.`f` + toFloat64(`c`.`i128`))",
            "c.i256 - c.f32" to "(toFloat64(`c`.`i256`) - `c`.`f32`)",
            "c.nf * -c.i64" to "(`c`.`nf` * toFloat64(-(toInt256(`c`.`i64`))))",
            // A decimal of more than 38 digits is read as a double.
            "c.big * (c.i64 - c.i32)" to
                "(JSONExtractFloat(concat(toString(`c`.`big`), 'e0')) * " +
                "toFloat64((toInt256(`c`.`i64`) - toInt256(`c`.`i32`))))",
            // Whatever gives a double is one.
            "c.i64 / 2 + c.i128" to "((`c`.`i64` / 2) + toFloat64(`c`.`i128`))",
            "toFloat64(c.d) * c.i128" to "(toFloat64(`c`.`d`) * toFloat64(`c`.`i128`))",
            "-c.f * c.i128" to "(-(`c`.`f`) * toFloat64(`c`.`i128`))",
            "abs(c.f) * c.i128" to "(abs(`c`.`f`) * toFloat64(`c`.`i128`))",
            "nullIf(c.f, 0) * c.i128" to "(nullIf(`c`.`f`, 0) * toFloat64(`c`.`i128`))",
            "if(c.i8 = 1, c.f, 0) * c.i128" to "(if((`c`.`i8` = 1), `c`.`f`, 0) * toFloat64(`c`.`i128`))",
            "c.d * 1.5 * c.i128" to "((`c`.`d` * 1.5) * toFloat64(`c`.`i128`))",
            // 64 bits a double takes as they are, a literal past them ClickHouse reads as a double, and `/` and `%` take all.
            "c.f * c.i64" to "(`c`.`f` * `c`.`i64`)",
            "c.i64 * 1.5" to "(`c`.`i64` * 1.5)",
            "c.f * 18446744073709551616" to "(`c`.`f` * 18446744073709551616)",
            "c.f / c.i128" to "(`c`.`f` / `c`.`i128`)",
            "c.f % (c.i64 + 1)" to "(`c`.`f` % $next)",
            // `intDiv` gives an integer of the bits of what it divides, which another double would not take.
            "intDiv(c.f, c.i64 + 1)" to "intDiv(`c`.`f`, toFloat64($next))",
            "intDiv(c.i128, c.f) * c.f" to "(intDiv(toFloat64(`c`.`i128`), `c`.`f`) * `c`.`f`)",
        )
        filtersAs(table.map { (value, sql) -> "$value = 0" to "($sql = 0)" })
    }

    /**
     * ClickHouse 25.3 computes a decimal and an `Int256` in the bits of the decimal, and cuts the integer to them with
     * no error: `toDecimal64('2.5', 2) * (toInt256(9223372036854775807) * 2)` is -5. In 256 bits it is exact.
     */
    @Test
    fun `a decimal should have 256 bits beside an integer of more than 64`() {
        val i64 = "toInt256(`c`.`i64`)"
        val next = "($i64 + toInt256(1))"
        val exact = "toDecimal256(`c`.`d`, 2)"
        val table = listOf(
            "c.d * (c.i64 + 1)" to "($exact * $next)",
            "c.d + c.i128" to "($exact + `c`.`i128`)",
            "c.i128 - c.d" to "(`c`.`i128` - $exact)",
            "c.i128 / c.nd" to "(`c`.`i128` / toDecimal256(`c`.`nd`, 4))",
            "c.d % (c.i64 + 1)" to "($exact % $next)",
            "c.d / 2 * c.i128" to "(toDecimal256((`c`.`d` / 2), 2) * `c`.`i128`)",
            "round(c.d, 1) * c.i128" to "(toDecimal256(round(`c`.`d`, 1), 2) * `c`.`i128`)",
            "coalesce(c.nd, 0) * c.i128" to "(toDecimal256(coalesce(`c`.`nd`, 0), 4) * `c`.`i128`)",
            // What a flag or a time makes is a decimal too.
            "(c.s = 'PAID') * c.d * (c.i64 * c.i64)" to
                "(toDecimal256(((`c`.`s` = 'PAID') * `c`.`d`), 2) * ($i64 * $i64))",
            "(c.at - c.at) * c.i128" to "(toDecimal256((`c`.`at` - `c`.`at`), 3) * `c`.`i128`)",
            // Converted once more it is the same.
            "c.d * c.i128 * c.i128" to "(toDecimal256(($exact * `c`.`i128`), 2) * `c`.`i128`)",
            // `intDiv` gives an integer as wide as the decimal it has, and not a decimal.
            "intDiv(c.d, c.i128)" to "intDiv($exact, `c`.`i128`)",
            "intDiv(c.i64 + 1, c.d)" to "intDiv($next, $exact)",
            "intDiv(c.d, c.i128) * c.f" to "(toFloat64(intDiv($exact, `c`.`i128`)) * `c`.`f`)",
            "intDiv(c.d * c.i128, 2) * c.f" to "(toFloat64(intDiv(($exact * `c`.`i128`), 2)) * `c`.`f`)",
            "intDiv(c.d, 2) * c.i64" to "(toInt256(intDiv(`c`.`d`, 2)) * $i64)",
            // 64 bits it takes as they are, with an error where the result needs more; a literal past them is a double.
            "c.d * c.i64" to "(`c`.`d` * `c`.`i64`)",
            "intDiv(c.d, 2) * c.f" to "(intDiv(`c`.`d`, 2) * `c`.`f`)",
            "c.d + 18446744073709551616" to "(`c`.`d` + 18446744073709551616)",
        )
        filtersAs(table.map { (value, sql) -> "$value = 0" to "($sql = 0)" })
    }

    /** The row of a `Dynamic` may hold a double, which ClickHouse adds to no `Int256`. */
    @Test
    fun `an integer beside a value whose type only its row tells should compute as the definition writes it`() {
        val next = "(toInt256(`c`.`i64`) + toInt256(1))"
        val table = listOf(
            "c.any + c.i64 * 2" to "(`c`.`any` + (`c`.`i64` * 2))",
            "-c.i64 * c.any" to "(-(`c`.`i64`) * `c`.`any`)",
            "c.any * c.i128" to "(`c`.`any` * `c`.`i128`)",
            "abs(intDiv(c.i64 * 2, 3)) * c.any" to "(abs(intDiv((`c`.`i64` * 2), 3)) * `c`.`any`)",
            // What it is chosen by has nothing to do with that value, and a quotient of decimals would be cut.
            "c.any * if(c.f * c.i128 > 1, c.i128, 0)" to
                "(`c`.`any` * if(((`c`.`f` * toFloat64(`c`.`i128`)) > 1), `c`.`i128`, 0))",
            "c.any * intDiv(c.d, c.i128)" to "(`c`.`any` * intDiv(toDecimal256(`c`.`d`, 2), `c`.`i128`))",
            // These take an integer of any width beside a double.
            "c.any / (c.i64 + 1)" to "(`c`.`any` / $next)",
            "intDiv(c.any, c.i64 + 1)" to "intDiv(`c`.`any`, $next)",
            // `greatest` compares it with what the row holds, and `if` only gives it.
            "greatest(c.any, c.i64 + 1)" to "greatest(`c`.`any`, (`c`.`i64` + 1))",
            "if(c.i8 = 1, c.any, c.i64 + 1)" to "if((`c`.`i8` = 1), `c`.`any`, $next)",
        )
        filtersAs(table.map { (value, sql) -> "$value = 0" to "($sql = 0)" })
    }

    /** ClickHouse 25.3 takes an `Int64` for a condition and no `Int256`, and an `if` a `UInt8` alone. */
    @Test
    fun `a condition that is an integer of more than 64 bits should ask whether it is other than 0`() {
        val twice = "notEquals((toInt256(`c`.`i64`) * toInt256(2)), 0)"
        filtersAs(
            listOf(
                "c.i64 * 2" to twice,
                "c.i64 * 2 and c.flag" to "($twice AND `c`.`flag`)",
                "c.flag or c.i64 * 2" to "(`c`.`flag` OR $twice)",
                "not (c.i64 * 2)" to "(NOT ifNull($twice, 0))",
                "if((c.u64 * 2) % 2, 1, 0) = 1" to
                    "(if(notEquals(((toInt256(`c`.`u64`) * toInt256(2)) % 2), 0), 1, 0) = 1)",
                "multiIf(c.i64 * 2 and c.flag, 1, 0) = 1" to "(multiIf(($twice AND `c`.`flag`), 1, 0) = 1)",
                // 64 bits it takes as they are.
                "c.i64" to "`c`.`i64`",
                "c.i64 and c.flag" to "(`c`.`i64` AND `c`.`flag`)",
            ),
        )
        val filtered = rolledUp(listOf(DatasetRollupMetric("total", SUM, from = "r.i64")))
        selectOf(filtered.copy(rollups = filtered.rollups.map { it.copy(filters = listOf("r.i64 * 2", "r.flag")) }))
            .assert().contains(" WHERE (notEquals((toInt256(`r`.`i64`) * toInt256(2)), 0)) AND (`r`.`flag`) GROUP BY ")
    }

    /** A flag is 0 or 1 to ClickHouse's arithmetic, which wraps around with one among its operands as without. */
    @Test
    fun `integer arithmetic that takes a flag should compute in 256 where it may need more than 64 bits`() {
        val i64 = "toInt256(`c`.`i64`)"
        val flags = listOf(
            "c.flag" to "`c`.`flag`",
            "true" to "true",
            "(c.s = 'x')" to "(`c`.`s` = 'x')",
            "(c.i8 != 1)" to "(`c`.`i8` != 1)",
            "(c.i8 >= 1)" to "(`c`.`i8` >= 1)",
            "(c.n64 is null)" to "`c`.`n64` IS NULL",
            "(c.i8 in (1, 2))" to "`c`.`i8` IN (1, 2)",
            "(c.i8 between 1 and 2)" to "(`c`.`i8` BETWEEN 1 AND 2)",
            "(not c.flag)" to "(NOT ifNull(`c`.`flag`, 0))",
            "(c.i8 = 1 and c.flag)" to "((`c`.`i8` = 1) AND `c`.`flag`)",
            "(c.i8 = 1 or c.flag)" to "((`c`.`i8` = 1) OR `c`.`flag`)",
            "startsWith(c.s, 'x')" to "startsWith(`c`.`s`, 'x')",
            "coalesce(c.flag, false)" to "coalesce(`c`.`flag`, false)",
        )
        filtersAs(
            flags.map { (flag, sql) -> "$flag * c.i64 * c.i64 = 0" to "(((toInt256($sql) * $i64) * $i64) = 0)" },
        )
        filtersAs(
            listOf(
                "c.i64 * c.i64 * (c.i8 = 1) = 0" to "((($i64 * $i64) * toInt256((`c`.`i8` = 1))) = 0)",
                // What a condition of a flag computes is as wide as it needs too.
                "(c.i64 * c.i64 > 5) * c.i64 * c.i64 = 0" to
                    "(((toInt256((($i64 * $i64) > 5)) * $i64) * $i64) = 0)",
                "c.flag * c.i64 * c.i64 * c.f = 0" to
                    "((toFloat64(((toInt256(`c`.`flag`) * $i64) * $i64)) * `c`.`f`) = 0)",
                "c.flag + toInt32(c.i128 * 1.5) = 0" to
                    "((`c`.`flag` + toInt32((toFloat64(`c`.`i128`) * 1.5))) = 0)",
                // 64 bits hold it.
                "(c.i8 in (1)) + 10 = 0" to "(((`c`.`i8` IN (1)) + 10) = 0)",
                "(c.i8 = 1) * c.i32 = 0" to "(((`c`.`i8` = 1) * `c`.`i32`) = 0)",
                "c.flag * c.d = 0" to "((`c`.`flag` * `c`.`d`) = 0)",
            ),
        )
    }

    /** ClickHouse 25.3 has no common type of an `Int128` or `Int256` and a double or a decimal (`Code: 386`). */
    @Test
    fun `a choice should give its integers of more than 64 bits the type of its doubles or its decimals`() {
        val first = "(`c`.`i8` = 1)"
        val next = "(toInt256(`c`.`i64`) + toInt256(1))"
        val table = listOf(
            "if(c.i8 = 1, c.f, c.i128)" to "if($first, `c`.`f`, toFloat64(`c`.`i128`))",
            "if(c.i8 = 1, c.i64 + 1, 1.5)" to "if($first, toFloat64($next), 1.5)",
            "if(c.i8 = 1, c.big, c.i128)" to
                "if($first, JSONExtractFloat(concat(toString(`c`.`big`), 'e0')), toFloat64(`c`.`i128`))",
            "if(c.i8 = 1, c.f, if(c.i8 = 2, c.i128, 0))" to
                "if($first, `c`.`f`, toFloat64(if((`c`.`i8` = 2), `c`.`i128`, 0)))",
            "coalesce(c.nf, c.i128, 0)" to "coalesce(`c`.`nf`, toFloat64(`c`.`i128`), 0)",
            "greatest(c.f, c.i128)" to "greatest(`c`.`f`, toFloat64(`c`.`i128`))",
            "if(c.i8 = 1, c.d, c.i64 + 1)" to "if($first, `c`.`d`, toDecimal256($next, 2))",
            "if(c.i8 = 1, c.d, c.i128)" to "if($first, `c`.`d`, toDecimal256(`c`.`i128`, 2))",
            "ifNull(c.nd, c.i256)" to "ifNull(`c`.`nd`, toDecimal256(`c`.`i256`, 4))",
            "ifNull(c.nd, 18446744073709551616)" to "ifNull(`c`.`nd`, toDecimal256('18446744073709551616', 4))",
            "least(c.d, c.i128)" to "least(`c`.`d`, toDecimal256(`c`.`i128`, 2))",
            // The most fraction digits of its decimals, as many as each computes.
            "multiIf(c.i8 = 1, c.d, c.i8 = 2, c.nd, c.i8 = 3, null, c.i128)" to
                "multiIf($first, `c`.`d`, (`c`.`i8` = 2), `c`.`nd`, (`c`.`i8` = 3), NULL, toDecimal256(`c`.`i128`, 4))",
            "if(c.i8 = 1, c.d * c.nd, c.i128)" to "if($first, (`c`.`d` * `c`.`nd`), toDecimal256(`c`.`i128`, 6))",
            "if(c.i8 = 1, c.nd - c.d, c.i128)" to "if($first, (`c`.`nd` - `c`.`d`), toDecimal256(`c`.`i128`, 4))",
            "if(c.i8 = 1, -c.d, c.i128)" to "if($first, -(`c`.`d`), toDecimal256(`c`.`i128`, 2))",
            "if(c.i8 = 1, round(c.d, 1), c.i128)" to "if($first, round(`c`.`d`, 1), toDecimal256(`c`.`i128`, 2))",
            "if(c.i8 = 1, toDecimal64(c.s, 3), c.i128)" to
                "if($first, toDecimal64(`c`.`s`, 3), toDecimal256(`c`.`i128`, 3))",
            // 64 bits have a common type with a decimal, integers with each other, and `nullIf` only compares its second.
            "if(c.i8 = 1, c.d, c.i64)" to "if($first, `c`.`d`, `c`.`i64`)",
            "if(c.i8 = 1, c.i128, c.i64)" to "if($first, `c`.`i128`, `c`.`i64`)",
            "nullIf(c.d, c.i128)" to "nullIf(`c`.`d`, `c`.`i128`)",
            // A literal past 64 bits is an integer among integers, not a double.
            "if(c.i8 = 1, c.i64, 18446744073709551617)" to "if($first, `c`.`i64`, toInt256('18446744073709551617'))",
            // It gives none after the first that is never null.
            "coalesce(c.i128, c.f)" to "coalesce(`c`.`i128`, `c`.`f`)",
            // No integer type holds a `UInt256` and an `Int256`: what the definition writes without a sign stays so.
            "if(c.i8 = 1, c.u256, c.u64 + 1)" to
                "if($first, `c`.`u256`, toUInt256((toInt256(`c`.`u64`) + toInt256(1))))",
            "greatest(c.u64, abs(c.i64 - 1))" to
                "greatest(`c`.`u64`, toUInt256(abs((toInt256(`c`.`i64`) - toInt256(1)))))",
            "if(c.i8 = 1, c.u64 + 1, 0)" to "if($first, (toInt256(`c`.`u64`) + toInt256(1)), 0)",
            "if(c.i8 = 1, c.u64 + 1, c.i64)" to "if($first, (toInt256(`c`.`u64`) + toInt256(1)), `c`.`i64`)",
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
                // ClickHouse adds no integer of more than 64 bits to a time, and takes none for a number of days.
                // What it takes is computed as wide as it needs before that, so it does not wrap around on the way.
                "c.at + c.i64 * 1 > c.at" to
                    "((`c`.`at` + toInt64((toInt256(`c`.`i64`) * toInt256(1)))) > `c`.`at`)",
                "c.at - c.i128 > c.at" to "((`c`.`at` - toInt64(`c`.`i128`)) > `c`.`at`)",
                "c.i128 + toDate(c.at) > c.day" to "((toInt64(`c`.`i128`) + toDate(`c`.`at`)) > `c`.`day`)",
                "c.day + 1 + c.i128 > c.day" to "(((`c`.`day` + 1) + toInt64(`c`.`i128`)) > `c`.`day`)",
                "if(c.i8 = 1, c.day, null) + c.i128 > c.day" to
                    "((if((`c`.`i8` = 1), `c`.`day`, NULL) + toInt64(`c`.`i128`)) > `c`.`day`)",
                "c.day + c.i64 > c.day" to "((`c`.`day` + `c`.`i64`) > `c`.`day`)",
                "addDays(c.at, c.i64 + 1) > c.at" to "(addDays(`c`.`at`, toInt64($next)) > `c`.`at`)",
                "toDateTime(intDiv(c.i64 * 100, 1000000000) - 62135596800) > c.at" to
                    "(toDateTime(toInt64((toInt256(intDiv((toInt256(`c`.`i64`) * toInt256(100)), 1000000000)) - " +
                    "toInt256(62135596800)))) > `c`.`at`)",
                // A result of 64 bits or fewer is taken as it is, whatever it is computed or chosen by.
                "addDays(c.day, toInt32(c.i128 * 1.5)) > c.day" to
                    "(addDays(`c`.`day`, toInt32((toFloat64(`c`.`i128`) * 1.5))) > `c`.`day`)",
                "addDays(c.day, if(c.f * c.i128 > 100, 30, 0)) > c.day" to
                    "(addDays(`c`.`day`, if(((`c`.`f` * toFloat64(`c`.`i128`)) > 100), 30, 0)) > `c`.`day`)",
                "c.day + if(c.f * c.i128 > 100, 30, 0) > c.day" to
                    "((`c`.`day` + if(((`c`.`f` * toFloat64(`c`.`i128`)) > 100), 30, 0)) > `c`.`day`)",
                "addDays(c.at, c.i128) > c.at" to "(addDays(`c`.`at`, toInt64(`c`.`i128`)) > `c`.`at`)",
                "addDays(c.at, c.i64) > c.at" to "(addDays(`c`.`at`, `c`.`i64`) > `c`.`at`)",
                "toDate(addDays(c.at, c.i64 + 1)) > c.at" to
                    "(toDate(addDays(`c`.`at`, toInt64($next))) > `c`.`at`)",
                "substring(c.s, c.i128) = 'x'" to "(substring(`c`.`s`, toInt64(`c`.`i128`)) = 'x')",
                // The days between two times are a number, and no total is cut to 64 bits beside one, nor beside a flag.
                "c.day - c.day + c.i128 = 0" to
                    "((toInt256((`c`.`day` - `c`.`day`)) + toInt256(`c`.`i128`)) = 0)",
                "c.flag + c.i128 = 0" to "((toInt256(`c`.`flag`) + toInt256(`c`.`i128`)) = 0)",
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
            Total(SUM, "r.i64 * r.i64 * r.i64", "sum((($i64 * $i64) * $i64))", "Nullable(Int256)"),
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
                "sum(abs((($i64 * $i64) * $i64)))",
                "Nullable(Int256)",
            ),
            Total(SUM, "r.i256 + 1", "sum((`r`.`i256` + toInt256(1)))", "Nullable(Int256)"),
            Total(MAX, "r.i256 + 1", "max((`r`.`i256` + toInt256(1)))", "Nullable(Int256)"),
            Total(SUM, "r.f * r.i64", "sum((`r`.`f` * `r`.`i64`))", DatasetPathTypes.CH_FLOAT64),
            // The quotient of a decimal is an integer too.
            Total(SUM, "intDiv(r.d, 2)", "sum(toInt128(intDiv(`r`.`d`, 2)))", "Nullable(Int128)"),
            Total(MIN, "r.i64", "min(`r`.`i64`)", "Int64"),
            Total(MAX, "r.i32 + 1", "max((`r`.`i32` + 1))", "Nullable(Int64)"),
            Total(MAX, "r.i64 + 1", "max(($i64 + toInt256(1)))", "Nullable(Int128)"),
            Total(MAX, "r.i64 * r.i64 * 3", "max((($i64 * $i64) * toInt256(3)))", "Nullable(Int256)"),
            Total(MAX, "(r.i32 = 1) * r.i64", "max((toInt256((`r`.`i32` = 1)) * $i64))", "Nullable(Int128)"),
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

    @Test
    fun `a total should compute with what stands beside it as a column of its type does`() {
        val definition = rolledUp(
            listOf(
                DatasetRollupMetric("total", SUM, from = "r.i64"),
                DatasetRollupMetric("huge", SUM, from = "r.i256"),
                DatasetRollupMetric("money", SUM, expression = "r.d * r.i32"),
                DatasetRollupMetric("weight", SUM, expression = "r.f * 2"),
                DatasetRollupMetric("rest", MAX, expression = "r.i256 % 10"),
                DatasetRollupMetric("first", MIN, expression = "toDate(r.at)"),
                DatasetRollupMetric("any_paid", MAX, expression = "r.s = 'PAID'"),
                DatasetRollupMetric("any_flag", MAX, from = "r.flag"),
            ),
        )
        listOf(
            "r.total * c.i64" to "(toInt256(`r`.`total`) * toInt256(`c`.`i64`))",
            "r.total * r.total" to "(toInt256(`r`.`total`) * toInt256(`r`.`total`))",
            "r.huge + 1" to "(`r`.`huge` + toInt256(1))",
            "r.total * c.f" to "(toFloat64(`r`.`total`) * `c`.`f`)",
            "c.d * r.total" to "(toDecimal256(`c`.`d`, 2) * `r`.`total`)",
            "(c.at - c.at) * r.total" to "(toDecimal256((`c`.`at` - `c`.`at`), 3) * `r`.`total`)",
            "if(c.i8 = 1, c.f, r.total)" to "if((`c`.`i8` = 1), `c`.`f`, toFloat64(`r`.`total`))",
            "if(c.i8 = 1, c.d, r.total)" to "if((`c`.`i8` = 1), `c`.`d`, toDecimal256(`r`.`total`, 2))",
            "addDays(c.at, r.total)" to "addDays(`c`.`at`, toInt64(`r`.`total`))",
            "addDays(c.day, toInt32(r.total * 1.5))" to
                "addDays(`c`.`day`, toInt32((toFloat64(`r`.`total`) * 1.5)))",
            "addDays(c.day, if(c.f * r.total > 100, 30, 0))" to
                "addDays(`c`.`day`, if(((`c`.`f` * toFloat64(`r`.`total`)) > 100), 30, 0))",
            // A total of a flag is one, whether its column's or an expression's.
            "r.any_paid * c.i64 * c.i64" to
                "((toInt256(`r`.`any_paid`) * toInt256(`c`.`i64`)) * toInt256(`c`.`i64`))",
            "r.any_flag * c.i64 * c.i64" to
                "((toInt256(`r`.`any_flag`) * toInt256(`c`.`i64`)) * toInt256(`c`.`i64`))",
            "c.day + r.total" to "(`c`.`day` + toInt64(`r`.`total`))",
            // A total of an expression is a decimal, a double or a time as the expression is.
            "r.money * r.total" to "(toDecimal256(`r`.`money`, 2) * `r`.`total`)",
            // A decimal of more than 18 digits, as a total of one is, has a quotient of more than 64 bits.
            "intDiv(r.money, 2) * c.f" to "(toFloat64(intDiv(`r`.`money`, 2)) * `c`.`f`)",
            // Only ClickHouse knows the type of a total of what an expression leaves of an `Int256`.
            "r.rest * r.rest" to "(toInt256(`r`.`rest`) * toInt256(`r`.`rest`))",
            "if(c.i8 = 1, r.money, r.total)" to "if((`c`.`i8` = 1), `r`.`money`, toDecimal256(`r`.`total`, 2))",
            "r.weight * r.total" to "(`r`.`weight` * toFloat64(`r`.`total`))",
            "r.first + r.total" to "(`r`.`first` + toInt64(`r`.`total`))",
        ).forEach { (value, sql) ->
            selectOf(definition.copy(columns = listOf(DatasetColumn("v", expression = value)))).assert()
                .describedAs(value).contains("$sql AS `v`")
        }
    }
}
