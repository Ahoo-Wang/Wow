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

package me.ahoo.wow.postgres

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** Verifies [PostgresEventLogTables] memoizes dynamic SQL statements and precomputes column projections accurately. */
class PostgresEventLogTablesCacheTest {
    @Test
    fun `AggregateLogTable precomputed FITS_COLUMNS and UNNEST_COLUMNS match COLUMNS`() {
        val columns = AggregateLogTable.COLUMNS.split(", ")
        columns.size.assert().isEqualTo(AggregateLogTable.STREAM_PARAMETERS)
        AggregateLogTable.FITS_COLUMNS.assert().isEqualTo(columns.joinToString(", ") { "fits.$it" })
        AggregateLogTable.UNNEST_COLUMNS.assert().isEqualTo(
            columns.joinToString(", ") { if (it == "transport") "decode(t.transport, 'hex')" else "t.$it" },
        )
    }

    @Test
    fun `tail caches empty, single-table, and multi-table SQL`() {
        val tables = PostgresEventLogTables("shop")
        val order = tables.aggregate("order")
        val cart = tables.aggregate("cart")

        val emptyFirst = tables.tail(emptyList())
        tables.tail(emptyList()).assert().isSameAs(emptyFirst)
        emptyFirst.assert().contains("WHERE false")

        val singleFirst = tables.tail(listOf(order))
        tables.tail(listOf(tables.aggregate("order"))).assert().isSameAs(singleFirst)
        singleFirst.assert().contains("SELECT 0 AS branch").contains(order.log)

        val multiFirst = tables.tail(listOf(order, cart))
        tables.tail(listOf(tables.aggregate("order"), tables.aggregate("cart"))).assert().isSameAs(multiFirst)
        multiFirst.assert().contains("SELECT 0 AS branch").contains("SELECT 1 AS branch").contains("UNION ALL")
    }

    @Test
    fun `appendGroupAcross memoizes single-table fast path and multi-table or large batch shapes`() {
        val tables = PostgresEventLogTables("shop")
        val order = tables.aggregate("order")
        val cart = tables.aggregate("cart")

        // Single-table fast path (batchSize 1..64, all branches 0) returns the exact cached String instance.
        val single3 = tables.appendGroupAcross(listOf(order), listOf(0, 0, 0))
        tables.appendGroupAcross(listOf(tables.aggregate("order")), listOf(0, 0, 0)).assert().isSameAs(single3)
        single3.count { it == '?' }.assert().isEqualTo(3 * PostgresEventLogTables.ACROSS_STREAM_PARAMETERS)
        single3.assert()
            .startsWith("WITH input (ord, branch, part, ${AggregateLogTable.COLUMNS}) AS (VALUES (0, 0,")
            .contains("SELECT fits.part, bump.sequence - fits.total + fits.rank, ${AggregateLogTable.FITS_COLUMNS}")
            .contains("ORDER BY partition FOR UPDATE")
            .endsWith("ORDER BY current.ord")

        // Multi-table shape caches distinctly by table list and branch pattern.
        val multiA = tables.appendGroupAcross(listOf(cart, order), listOf(0, 1, 0))
        val multiB = tables.appendGroupAcross(listOf(cart, order), listOf(1, 0, 0))
        tables.appendGroupAcross(listOf(cart, order), listOf(0, 1, 0)).assert().isSameAs(multiA)
        multiA.assert().isNotEqualTo(multiB)
        multiA.count { it == '?' }.assert().isEqualTo(3 * PostgresEventLogTables.ACROSS_STREAM_PARAMETERS)
        multiA.assert().contains("appended_0 AS (INSERT INTO ${cart.log}")
            .contains("appended_1 AS (INSERT INTO ${order.log}")
            .contains("UNION ALL")

        // Batch sizes above the direct single-table array bound still memoize via the bounded map.
        val largeBranches = List(65) { 0 }
        val largeSql = tables.appendGroupAcross(listOf(order), largeBranches)
        tables.appendGroupAcross(listOf(order), largeBranches).assert().isSameAs(largeSql)
        largeSql.count { it == '?' }.assert().isEqualTo(65 * PostgresEventLogTables.ACROSS_STREAM_PARAMETERS)
    }

    @Test
    fun `appendGroupAcrossArrays and appendGroup memoize per shape and stay bounded`() {
        val tables = PostgresEventLogTables("shop")
        val order = tables.aggregate("order")
        val cart = tables.aggregate("cart")

        val singleArrays = tables.appendGroupAcrossArrays(listOf(order))
        tables.appendGroupAcrossArrays(listOf(tables.aggregate("order"))).assert().isSameAs(singleArrays)
        singleArrays.count { it == '?' }.assert().isEqualTo(PostgresEventLogTables.ACROSS_ARRAYS)
        singleArrays.assert().contains("decode(t.transport, 'hex')").contains("WITH ORDINALITY")

        val multiArrays = tables.appendGroupAcrossArrays(listOf(cart, order))
        tables.appendGroupAcrossArrays(listOf(cart, order)).assert().isSameAs(multiArrays)
        multiArrays.count { it == '?' }.assert().isEqualTo(PostgresEventLogTables.ACROSS_ARRAYS)
        multiArrays.assert().contains("appended_0").contains("appended_1")

        val singleGroupArrays = tables.appendGroupArrays(listOf(order))
        tables.appendGroupArrays(listOf(tables.aggregate("order"))).assert().isSameAs(singleGroupArrays)
        singleGroupArrays.count { it == '?' }.assert().isEqualTo(PostgresEventLogTables.GROUP_ARRAYS)
        singleGroupArrays.assert()
            .startsWith("WITH input (ord, branch, ${AggregateLogTable.COLUMNS}) AS (")
            .contains("decode(t.transport, 'hex')")
            .contains("WITH ORDINALITY")
            .contains("WHERE partition = ?::integer AND EXISTS (SELECT 1 FROM fits)")
            .contains("RETURNING partition, sequence")
            .contains(
                "SELECT bump.partition, bump.sequence - fits.total + fits.rank, ${AggregateLogTable.FITS_COLUMNS}",
            )
            .endsWith("ORDER BY current.ord")

        val multiGroupArrays = tables.appendGroupArrays(listOf(cart, order))
        tables.appendGroupArrays(listOf(cart, order)).assert().isSameAs(multiGroupArrays)
        multiGroupArrays.count { it == '?' }.assert().isEqualTo(PostgresEventLogTables.GROUP_ARRAYS)
        multiGroupArrays.assert().contains("appended_0").contains("appended_1").contains("UNION ALL")

        val p0 = tables.appendGroup(0, listOf(order), listOf(0, 0))
        val p1 = tables.appendGroup(1, listOf(order), listOf(0, 0))
        tables.appendGroup(0, listOf(order), listOf(0, 0)).assert().isSameAs(p0)
        p0.assert().isNotEqualTo(p1)
        p0.count { it == '?' }.assert().isEqualTo(2 * AggregateLogTable.STREAM_PARAMETERS)
        p0.assert()
            .startsWith("WITH input (ord, branch, ${AggregateLogTable.COLUMNS}) AS (VALUES (0, 0,")
            .contains("SELECT 0, bump.sequence - fits.total + fits.rank, ${AggregateLogTable.FITS_COLUMNS}")
            .contains("WHERE partition = 0 AND EXISTS (SELECT 1 FROM fits)")
            .endsWith("ORDER BY current.ord")

        // Exceeding MAX_CACHED_SHAPES (512) continues returning valid SQL without failing.
        val overflow = (0..520).map { partition ->
            tables.appendGroup(partition, listOf(order), listOf(0))
        }
        overflow.last().assert().contains("WHERE partition = 520 AND EXISTS (SELECT 1 FROM fits)")
    }
}
