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

/**
 * The type ClickHouse holds an integer in ([HeldTypes]), what [DatasetSums] makes of it where that has another sign
 * than the definition writes, and what [ExprTypes] and [DatasetNullTypes] say of each function a definition may call.
 */
class HeldTypesTest {
    private val kinds = DatasetFixtures.analyst(
        "kinds",
        listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("i8", "Int8"),
            SourceColumn("u32", "UInt32"),
            SourceColumn("i64", "Int64"),
            SourceColumn("n64", "Nullable(Int64)"),
            SourceColumn("u64", "UInt64"),
            SourceColumn("i128", "Int128"),
            SourceColumn("u128", "UInt128"),
            SourceColumn("i256", "Int256"),
            SourceColumn("n256", "Nullable(Int256)"),
            SourceColumn("u256", "UInt256"),
            SourceColumn("flag", "Bool"),
            SourceColumn("tag", "String"),
            SourceColumn("n_tag", "Nullable(String)"),
            SourceColumn("day", "Date"),
            SourceColumn("due", "Date"),
            SourceColumn("at", "DateTime64(3, 'UTC')"),
            SourceColumn("n_at", "Nullable(DateTime64(3, 'UTC'))"),
        ),
        tenant = "tenant",
    )

    private val read = DatasetDefinition(
        sources = listOf(DatasetSource("k", "kinds")),
        subject = "k",
        columns = listOf(DatasetColumn("tenant", from = "k.tenant")),
    )

    private fun bound(definition: DatasetDefinition): BoundDataset {
        val result = DatasetBinder.bind(definition, mapOf("kinds" to kinds))
        result.assert().describedAs(result.toString()).isInstanceOf(DatasetBinder.Result.Bound::class.java)
        return (result as DatasetBinder.Result.Bound).dataset
    }

    private fun selectOf(definition: DatasetDefinition): String =
        DatasetCompiler.compile(bound(definition), "shop", "kinds", 1).select

    /** The kinds with their totals `r` by tenant: `m0` the first of [totals], each a function and what it takes. */
    private fun rolledUp(totals: List<Pair<DatasetRollupFunction, String>>) = read.copy(
        rollups = listOf(
            DatasetRollup(
                alias = "r",
                sourceId = "kinds",
                groupBy = listOf(DatasetRollupKey("tenant", "r.tenant")),
                metrics = totals.mapIndexed { index, (function, value) ->
                    if (COLUMN.matches(value)) {
                        DatasetRollupMetric("m$index", function, from = value)
                    } else {
                        DatasetRollupMetric("m$index", function, expression = value)
                    }
                },
            ),
        ),
        joins = listOf(DatasetJoin("r", on = listOf(DatasetJoinKey("k.tenant", "r.tenant")))),
    )

    /** `toTypeName` of ClickHouse 25.3 for each, which the integration test asks for. */
    @Test
    fun `an integer should be held in the type ClickHouse computes it in, however many bits its value may need`() {
        val held = HeldTypes(bound(read).scope, written = true)
        listOf(
            "k.i64 + 1" to "Int64",
            "k.u64 * 2" to "UInt64",
            "k.u64 - 1" to "Int64",
            "k.flag + 1" to "UInt16",
            "k.u64 % (k.i64 + 1)" to "UInt64",
            "k.i64 % k.u64" to "Int64",
            "k.i128 % 10" to "Int16",
            "k.u256 % k.u64" to "UInt64",
            "intDiv(k.i64, k.i256)" to "Int64",
            "intDiv(k.u256, k.i64)" to "Int256",
            "-(k.u64)" to "Int64",
            "-(k.u128)" to "Int128",
            "abs(k.i128)" to "UInt128",
            "abs(k.i256)" to "UInt256",
            "round(k.u64)" to "UInt64",
            "if(k.flag, k.u128, k.i64)" to "Int256",
            "if(k.flag, k.u64, k.i128)" to "Int128",
            "greatest(k.i64, k.u64)" to "UInt64",
            "least(k.i64, k.u64)" to "Int64",
            "greatest(k.u128, k.i256)" to "Int256",
            "k.due - k.day" to "Int32",
            "length(k.tag)" to "UInt64",
        ).forEach { (text, type) ->
            held.of(DatasetExpression.parse(text))?.sql.assert().describedAs(text).isEqualTo(type)
        }
        listOf("k.tag", "k.i64 / 2", "k.at", "null", "if(k.flag, k.i64, 0.5)", "round(k.i64 / 2)").forEach { text ->
            held.of(DatasetExpression.parse(text)).assert().describedAs(text).isNull()
        }
    }

    @Test
    fun `a rollup's total should be held as ClickHouse adds it up as written, and as it is compiled`() {
        val table = listOf(
            Triple(SUM to "r.u32", "UInt64", "UInt128"),
            Triple(SUM to "r.i8", "Int64", "Int128"),
            Triple(SUM to "r.u64 * r.u64", "UInt64", "UInt256"),
            Triple(SUM to "r.i64 * r.i64", "Int64", "Int256"),
            Triple(MAX to "r.i64 + 1", "Int64", "Int256"),
            Triple(MIN to "r.u32", "UInt32", "UInt32"),
            Triple(MAX to "r.i8", "Int8", "Int8"),
        )
        val scope = bound(rolledUp(table.map { it.first })).scope
        table.forEachIndexed { index, (total, written, compiled) ->
            val ref = DatasetExpression.Ref("r", "m$index")
            HeldTypes(scope, written = true).of(ref)?.sql.assert().describedAs("$total").isEqualTo(written)
            HeldTypes(scope, written = false).of(ref)?.sql.assert().describedAs("$total").isEqualTo(compiled)
        }
    }

    /** ClickHouse has no common type of an `Int256` and a `UInt256` (`Code: 386`). */
    @Test
    fun `what a definition chooses among should have the sign it has as written, however wide it is computed`() {
        val i64 = "toInt256(`k`.`i64`)"
        val next = "($i64 + toInt256(1))"
        val magnitude = "abs(($i64 - toInt256(1)))"
        val twice = "(toInt256(`k`.`u64`) * toInt256(2))"
        val first = "(`k`.`i8` = 1)"
        listOf(
            "if(k.i8 = 1, abs(k.i64 - 1), k.i256)" to "if($first, toInt256($magnitude), `k`.`i256`)",
            "ifNull(k.n256, abs(k.i64 - 1))" to "ifNull(`k`.`n256`, toInt256($magnitude))",
            "if(k.i8 = 1, abs(k.i64 - 1), k.u256)" to "if($first, $magnitude, `k`.`u256`)",
            "if(k.i8 = 1, greatest(k.i64 + 1, k.u64), k.u256)" to
                "if($first, toUInt256(greatest($next, `k`.`u64`)), `k`.`u256`)",
            // A rest has the sign of what is divided, and a quotient its bits.
            "k.u64 % (k.i64 + 1)" to "(`k`.`u64` % abs($next))",
            "k.i64 % (k.i64 + 1)" to "(`k`.`i64` % $next)",
            "intDiv(k.u64, k.u64 * 2)" to "intDiv(`k`.`u64`, toUInt256($twice))",
            "intDiv(k.u64, k.i64 + 1)" to "intDiv(`k`.`u64`, $next)",
        ).forEach { (value, sql) ->
            selectOf(read.copy(filters = listOf("$value = 0"))).assert().describedAs(value)
                .endsWith("WHERE (($sql = 0))")
        }
    }

    @Test
    fun `a total of what has no sign should have none`() {
        val u64 = "toInt256(`r`.`u64`)"
        val table = listOf(
            Triple(SUM to "r.u64 * r.u64", "sum(toUInt256(($u64 * $u64)))", "Nullable(UInt256)"),
            Triple(SUM to "if(r.flag, 1, 0)", "sum(toUInt128(if(`r`.`flag`, 1, 0)))", "Nullable(UInt128)"),
            Triple(SUM to "intDiv(r.i64, r.i256)", "sum(toInt256(intDiv(`r`.`i64`, `r`.`i256`)))", "Nullable(Int256)"),
            Triple(SUM to "r.u32 * r.u32", "sum(toUInt128((`r`.`u32` * `r`.`u32`)))", "Nullable(UInt128)"),
            Triple(MAX to "intDiv(r.u64, 2)", "max(intDiv(`r`.`u64`, 2))", "Nullable(UInt64)"),
        )
        val definition = rolledUp(table.map { it.first })
        val select = selectOf(definition)
        val scope = bound(definition).scope
        table.forEachIndexed { index, (total, sql, type) ->
            select.assert().describedAs("$total").contains("$sql AS `m$index`")
            scope[DatasetExpression.Ref("r", "m$index")].type.assert().describedAs("$total").isEqualTo(type)
        }
    }

    /** A function added to a definition's is added here, with what its rules are to say of it. */
    @Test
    fun `each function a definition may call should have a type, and be known to give a null or none`() {
        val calls = CALLS.mapKeys { (text, _) -> text.substringBefore('(') }
        calls.keys.assert().isEqualTo(DatasetExpression.FUNCTIONS)
        calls.assert().hasSize(CALLS.size)
        val scope = bound(read).scope
        CALLS.forEach { (text, type) ->
            val call = DatasetExpression.parse(text)
            ExprTypes(scope).taken(call).assert().describedAs(text).isEqualTo(type)
            val held = (type as? ExprType.Whole)?.sql
            if (held != null) {
                HeldTypes(scope, written = true).of(call)?.sql.assert().describedAs(text).isEqualTo(held)
            }
            val function = text.substringBefore('(')
            val nulls = DatasetNullTypes(scope)
            nulls.neverNull(call).assert().describedAs(text).isEqualTo(function != "nullIf")
            val nullable = NULLABLE.entries.fold(text) { made, (column, other) -> made.replace(column, other) }
            nulls.neverNull(DatasetExpression.parse(nullable)).assert().describedAs(nullable)
                .isEqualTo(function in NEVER_NULL)
        }
    }

    private companion object {
        val COLUMN = Regex("""r\.\w+""")

        /** The columns a call of [CALLS] reads, and those of the same types that may be null. */
        val NULLABLE = mapOf("k.i64" to "k.n64", "k.tag" to "k.n_tag", "k.at" to "k.n_at")

        /** The functions whose call in [CALLS] gives no null even where the column it reads may be null. */
        val NEVER_NULL = setOf("today", "now", "coalesce", "ifNull", "isNull", "isNotNull")

        val UINT8 = ExprType.Whole(8, signed = false)
        val UINT32 = ExprType.Whole(32, signed = false)
        val INT64 = ExprType.Whole(64, signed = true)
        val UINT64 = ExprType.Whole(64, signed = false)

        /** One call of each function, of columns that are never null, and its type to what computes with it. */
        val CALLS: Map<String, ExprType> = mapOf(
            "toString(k.i64)" to ExprType.Other,
            "toInt32(k.tag)" to ExprType.Whole(32, signed = true),
            "toInt64(k.tag)" to INT64,
            "toUInt32(k.tag)" to UINT32,
            "toUInt64(k.tag)" to UINT64,
            "toFloat64(k.i64)" to ExprType.Float,
            "toDecimal64(k.i64, 2)" to ExprType.Decimal(2),
            "toDate(k.tag)" to ExprType.Temporal(),
            "toDateTime(k.tag)" to ExprType.Temporal(),
            "toDateTime64(k.tag, 3)" to ExprType.Temporal(3),
            "toBool(k.i64)" to ExprType.Flag,
            "toYear(k.at)" to ExprType.Whole(16, signed = false),
            "toQuarter(k.at)" to UINT8,
            "toMonth(k.at)" to UINT8,
            "toDayOfMonth(k.at)" to UINT8,
            "toDayOfWeek(k.at)" to UINT8,
            "toHour(k.at)" to UINT8,
            "toMinute(k.at)" to UINT8,
            "toStartOfYear(k.at)" to ExprType.Temporal(),
            "toStartOfQuarter(k.at)" to ExprType.Temporal(),
            "toStartOfMonth(k.at)" to ExprType.Temporal(),
            "toStartOfWeek(k.at)" to ExprType.Temporal(),
            "toStartOfDay(k.at)" to ExprType.Temporal(),
            "toStartOfHour(k.at)" to ExprType.Temporal(),
            "toYYYYMM(k.at)" to UINT32,
            "toYYYYMMDD(k.at)" to UINT32,
            "dateDiff('day', k.at, k.at)" to INT64,
            "addDays(k.at, 1)" to ExprType.Temporal(3),
            "addMonths(k.at, 1)" to ExprType.Temporal(3),
            "addHours(k.at, 1)" to ExprType.Temporal(3),
            "formatDateTime(k.at, '%Y')" to ExprType.Other,
            "today()" to ExprType.Temporal(),
            "now()" to ExprType.Temporal(),
            "concat(k.tag, 'x')" to ExprType.Other,
            "lower(k.tag)" to ExprType.Other,
            "upper(k.tag)" to ExprType.Other,
            "trim(k.tag)" to ExprType.Other,
            "substring(k.tag, 1, 2)" to ExprType.Other,
            "length(k.tag)" to UINT64,
            "replaceAll(k.tag, 'a', 'b')" to ExprType.Other,
            "position(k.tag, 'x')" to UINT64,
            "like(k.tag, 'x%')" to ExprType.Flag,
            "notLike(k.tag, 'x%')" to ExprType.Flag,
            "leftPad(k.tag, 5, '0')" to ExprType.Other,
            "rightPad(k.tag, 5, '0')" to ExprType.Other,
            "if(k.flag, k.i64, 0)" to INT64,
            "multiIf(k.flag, k.i64, 0)" to INT64,
            "coalesce(k.i64, 0)" to INT64,
            "ifNull(k.i64, 0)" to INT64,
            "nullIf(k.i64, 0)" to INT64,
            "isNull(k.i64)" to ExprType.Flag,
            "isNotNull(k.i64)" to ExprType.Flag,
            "empty(k.tag)" to ExprType.Flag,
            "notEmpty(k.tag)" to ExprType.Flag,
            "abs(k.i64)" to UINT64,
            "round(k.i64)" to INT64,
            "floor(k.i64)" to INT64,
            "ceil(k.i64)" to INT64,
            "greatest(k.i64, 0)" to INT64,
            "least(k.i64, 0)" to INT64,
            "intDiv(k.i64, 2)" to INT64,
            "contains(k.tag, 'x')" to ExprType.Flag,
            "containsIgnoreCase(k.tag, 'x')" to ExprType.Flag,
            "startsWith(k.tag, 'x')" to ExprType.Flag,
            "startsWithIgnoreCase(k.tag, 'x')" to ExprType.Flag,
            "endsWith(k.tag, 'x')" to ExprType.Flag,
            "endsWithIgnoreCase(k.tag, 'x')" to ExprType.Flag,
        )
    }
}
