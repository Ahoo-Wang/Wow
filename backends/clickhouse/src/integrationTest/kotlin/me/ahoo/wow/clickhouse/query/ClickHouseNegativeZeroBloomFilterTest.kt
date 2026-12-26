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

package me.ahoo.wow.clickhouse.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.clickhouse.ObjectLookup
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Verifies that `EQ 0` and `NE 0` filters on `Float64`, `Float32`, and `Nullable(Float*)` columns match stored `-0.0`
 * and `+0.0` even when an external `bloom_filter` data-skipping index is present on the float column, while preserving
 * `Nullable` three-valued logic and primary-key granule pruning (#11291).
 */
class ClickHouseNegativeZeroBloomFilterTest {
    private val executor = ClickHouseExecutor(ClickHouseContainers.client)
    private val id = QueryField("id")
    private val amount = QueryField("amount")
    private val ascending = listOf(Sort(id, Sort.Direction.ASC))

    private fun bloomTable(
        table: String,
        nativeType: String,
        nullable: Boolean,
        rows: List<Pair<String, String>>,
    ): Pair<String, DatasetTarget> {
        val database = ClickHouseContainers.DATABASE
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.$table")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.$table (" +
                "id String, tenant_id String, amount $nativeType, " +
                "INDEX idx_amount amount TYPE bloom_filter GRANULARITY 1" +
                ") ENGINE = MergeTree ORDER BY id " +
                "SETTINGS index_granularity = 1, ratio_of_defaults_for_sparse_serialization = 1",
        )
        // Insert one row per part so each granule's bloom filter hashes only that row's raw IEEE-754 bits.
        rows.forEach { (rowId, sqlExpr) ->
            ClickHouseContainers.execute(
                "INSERT INTO $database.$table (id, tenant_id, amount) VALUES ('$rowId', 't1', $sqlExpr)",
            )
        }
        val dataset = QueryDataset.of(AggregateType("bloom", table)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$database.$table"))
            listOf("id", "tenant_id").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            field("amount") {
                types(QueryValueType.DECIMAL)
                nullable(nullable)
            }
        }
        return table to DatasetTarget(dataset, ClickHouseDatasetBindings(ClickHouseContainers.client))
    }

    /** Executes the raw `WHERE` compiled by [ClickHouseFilterCompiler] directly so ClickHouse applies skip indexes. */
    private suspend fun Pair<String, DatasetTarget>.directIds(filter: FilterExpression): List<String> {
        val (table, target) = this
        val admitted = QueryAdmission.Trusted.count(CountQuery(filter), target.schema())
        val typed = (executor.lookupTable(ClickHouseContainers.DATABASE, table) as ObjectLookup.Present).value
        val parameters = SqlParameters()
        val where = ClickHouseFilterCompiler(admitted, typed, parameters).compile(admitted.query.filter)
        val sql = "SELECT id FROM ${typed.qualifiedName} WHERE $where ORDER BY id ASC"
        return executor.all(parameters.statement(sql)).map { it.path("id").stringValue() }
    }

    private suspend fun DatasetTarget.listIds(filter: FilterExpression): List<String> {
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter, sort = ascending, limit = 10), schema())
        return backend.list(admitted).toList().map { it.path("id").stringValue() }
    }

    private suspend fun DatasetTarget.countRows(filter: FilterExpression): Long =
        backend.count(QueryAdmission.Trusted.count(CountQuery(filter), schema()))

    @Test
    fun `Float64 EQ 0 and NE 0 match negative zero under external bloom_filter skip index`(): Unit = runBlocking {
        val negZero = "reinterpretAsFloat64(toUInt64(${(-0.0).toRawBits().toULong()}))"
        val posZero = "reinterpretAsFloat64(toUInt64(${0.0.toRawBits().toULong()}))"
        val target = bloomTable(
            "bloom_neg_zero_f64",
            "Float64",
            nullable = false,
            rows = listOf("a_neg" to negZero, "b_pos" to posZero, "c_other" to "1.5"),
        )
        listOf<Any>(0, 0L, 0.0, -0.0, BigDecimal.ZERO, BigDecimal("0.00")).forEach { zero ->
            target.directIds(EqualFilter(amount, zero)).assert().describedAs("direct EQ $zero")
                .containsExactly("a_neg", "b_pos")
            target.directIds(NotEqualFilter(amount, zero)).assert().describedAs("direct NE $zero")
                .containsExactly("c_other")
            target.second.listIds(EqualFilter(amount, zero)).assert().describedAs("list EQ $zero")
                .containsExactly("a_neg", "b_pos")
            target.second.listIds(NotEqualFilter(amount, zero)).assert().describedAs("list NE $zero")
                .containsExactly("c_other")
            target.second.countRows(EqualFilter(amount, zero)).assert().describedAs("count EQ $zero")
                .isEqualTo(2L)
            target.second.countRows(NotEqualFilter(amount, zero)).assert().describedAs("count NE $zero")
                .isEqualTo(1L)
        }
        // Non-zero filters still work unchanged.
        target.directIds(EqualFilter(amount, 1.5)).assert().containsExactly("c_other")
        target.directIds(NotEqualFilter(amount, 1.5)).assert().containsExactly("a_neg", "b_pos")

        // Keyset cursor pagination across tied -0.0 and +0.0 values does not lose the tied granule under bloom_filter.
        val schema = target.second.schema()
        val sortByAmount = listOf(Sort(amount, Sort.Direction.ASC), Sort(id, Sort.Direction.ASC))
        val pages = mutableListOf<String>()
        var cursor: String? = null
        repeat(3) {
            val page = target.second.backend.cursor(
                QueryAdmission.Trusted.cursor(CursorQuery(sort = sortByAmount, size = 1, cursor = cursor), schema),
            )
            pages += page.list.map { it.path("id").stringValue() }
            cursor = page.nextCursor
        }
        pages.assert().containsExactly("a_neg", "b_pos", "c_other")
    }

    @Test
    fun `Float32 EQ 0 and NE 0 match negative zero under external bloom_filter skip index`(): Unit = runBlocking {
        val negZero = "reinterpretAsFloat32(toUInt32(${(-0.0f).toRawBits().toUInt()}))"
        val posZero = "reinterpretAsFloat32(toUInt32(${0.0f.toRawBits().toUInt()}))"
        val target = bloomTable(
            "bloom_neg_zero_f32",
            "Float32",
            nullable = false,
            rows = listOf("a_neg" to negZero, "b_pos" to posZero, "c_other" to "1.5"),
        )
        listOf<Any>(0, 0.0, -0.0, 0.0f, -0.0f, BigDecimal.ZERO).forEach { zero ->
            target.directIds(EqualFilter(amount, zero)).assert().describedAs("direct f32 EQ $zero")
                .containsExactly("a_neg", "b_pos")
            target.directIds(NotEqualFilter(amount, zero)).assert().describedAs("direct f32 NE $zero")
                .containsExactly("c_other")
            target.second.listIds(EqualFilter(amount, zero)).assert().describedAs("list f32 EQ $zero")
                .containsExactly("a_neg", "b_pos")
            target.second.listIds(NotEqualFilter(amount, zero)).assert().describedAs("list f32 NE $zero")
                .containsExactly("c_other")
        }
    }

    @Test
    fun `Nullable Float64 preserves NULL semantics under EQ 0, NE 0, and NOR with bloom_filter skip index`(): Unit =
        runBlocking {
            val negZero = "reinterpretAsFloat64(toUInt64(${(-0.0).toRawBits().toULong()}))"
            val posZero = "reinterpretAsFloat64(toUInt64(${0.0.toRawBits().toULong()}))"
            val target = bloomTable(
                "bloom_neg_zero_nf64",
                "Nullable(Float64)",
                nullable = true,
                rows = listOf("a_neg" to negZero, "b_pos" to posZero, "c_other" to "1.5", "d_null" to "NULL"),
            )
            listOf<Any>(0, 0.0, -0.0, BigDecimal.ZERO).forEach { zero ->
                // EQ excludes NULL and matches both -0.0 and +0.0.
                target.directIds(EqualFilter(amount, zero)).assert().describedAs("direct nullable EQ $zero")
                    .containsExactly("a_neg", "b_pos")
                target.second.listIds(EqualFilter(amount, zero)).assert().describedAs("list nullable EQ $zero")
                    .containsExactly("a_neg", "b_pos")
                // NE includes NULL and non-zero rows, excluding both -0.0 and +0.0.
                target.directIds(NotEqualFilter(amount, zero)).assert().describedAs("direct nullable NE $zero")
                    .containsExactly("c_other", "d_null")
                target.second.listIds(NotEqualFilter(amount, zero)).assert().describedAs("list nullable NE $zero")
                    .containsExactly("c_other", "d_null")
                // NOR(EQ 0) matches non-zero and NULL rows.
                target.directIds(NorFilter(listOf(EqualFilter(amount, zero)))).assert()
                    .describedAs("direct nullable NOR EQ $zero")
                    .containsExactly("c_other", "d_null")
                target.second.listIds(NorFilter(listOf(EqualFilter(amount, zero)))).assert()
                    .describedAs("list nullable NOR EQ $zero")
                    .containsExactly("c_other", "d_null")
            }

            val negZero32 = "reinterpretAsFloat32(toUInt32(${(-0.0f).toRawBits().toUInt()}))"
            val posZero32 = "reinterpretAsFloat32(toUInt32(${0.0f.toRawBits().toUInt()}))"
            val target32 = bloomTable(
                "bloom_neg_zero_nf32",
                "Nullable(Float32)",
                nullable = true,
                rows = listOf("a_neg" to negZero32, "b_pos" to posZero32, "c_other" to "1.5", "d_null" to "NULL"),
            )
            target32.directIds(EqualFilter(amount, 0.0)).assert().containsExactly("a_neg", "b_pos")
            target32.directIds(NotEqualFilter(amount, 0.0)).assert().containsExactly("c_other", "d_null")
            target32.second.listIds(EqualFilter(amount, -0.0)).assert().containsExactly("a_neg", "b_pos")
            target32.second.listIds(NotEqualFilter(amount, -0.0)).assert().containsExactly("c_other", "d_null")
        }

    @Test
    fun `Float64 EQ 0 keeps PrimaryKey granule pruning intact`(): Unit = runBlocking {
        val database = ClickHouseContainers.DATABASE
        val table = "pruning_float_zero"
        ClickHouseContainers.execute("DROP TABLE IF EXISTS $database.$table")
        ClickHouseContainers.execute(
            "CREATE TABLE $database.$table (" +
                "id String, amount Float64, tenant_id String, " +
                "INDEX idx_amount amount TYPE bloom_filter GRANULARITY 1" +
                ") ENGINE = MergeTree ORDER BY amount SETTINGS index_granularity = 8",
        )
        ClickHouseContainers.execute(
            "INSERT INTO $database.$table " +
                "SELECT toString(number), if(number = 0, reinterpretAsFloat64(toUInt64(${(-0.0).toRawBits().toULong()})), " +
                "toFloat64(number)), 't1' FROM numbers(10000)",
        )
        val dataset = QueryDataset.of(AggregateType("bloom", table)) {
            tenant("tenant_id")
            identity("id")
            storage(WowJson.mapper.createObjectNode().put("table", "$database.$table"))
            listOf("id", "tenant_id").forEach {
                field(it) {
                    types(QueryValueType.STRING)
                    nullable(false)
                }
            }
            field("amount") {
                types(QueryValueType.DECIMAL)
                nullable(false)
            }
        }
        val target = DatasetTarget(dataset, ClickHouseDatasetBindings(ClickHouseContainers.client))
        val admitted = QueryAdmission.Trusted.count(CountQuery(EqualFilter(amount, 0.0)), target.schema())
        val typed = (executor.lookupTable(database, table) as ObjectLookup.Present).value
        val parameters = SqlParameters()
        val where = ClickHouseFilterCompiler(admitted, typed, parameters).compile(admitted.query.filter)
        val plan = executor.all(
            parameters.statement("EXPLAIN indexes = 1 SELECT count() FROM ${typed.qualifiedName} WHERE $where"),
        ).map { it.path("explain").stringValue().trim() }
        val selected = plan.dropWhile { it != "PrimaryKey" }.first { it.startsWith("Granules:") }
        selected.removePrefix("Granules:").trim().substringBefore('/').toInt().assert().isLessThanOrEqualTo(2)
        // And the -0.0 row is found.
        executor.all(parameters.statement("SELECT id FROM ${typed.qualifiedName} WHERE $where"))
            .map { it.path("id").stringValue() }
            .assert().containsExactly("0")
    }
}
