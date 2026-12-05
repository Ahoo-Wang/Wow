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

package me.ahoo.wow.test.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventType
import me.ahoo.wow.test.query.InventoryModels.Companion.STOCK
import me.ahoo.wow.test.query.InventoryModels.Stock
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * The rule of [MemoryQueries.snapshot]: it holds the snapshot given as the latest of its aggregate in both reads at
 * once, the snapshot queries and the state read by id, so the two never answer two states of one aggregate. A
 * snapshot given again replaces the one held at its version or a later one, whichever entry point gives it; one of an
 * earlier version is refused, and both reads keep the one held.
 */
class SnapshotGivenAgainTest {
    data class Received(val quantity: Int)

    /**
     * A row: the mug's stock given as 7 at version 1, then [again]: both reads answer [state] at [version] in
     * [scope]; when [refused] names the versions, [again]'s last snapshot is refused naming them, the one held and its
     * own, and both reads keep the one held.
     */
    class Row(
        private val name: String,
        val state: Stock,
        val version: Int,
        val scope: Scope = Scope.NONE,
        val refused: List<String> = emptyList(),
        val again: MemoryQueries.() -> Unit,
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a snapshot given again should be what both reads answer`(row: Row): Unit = runBlocking {
        val queries = memoryQueries { snapshot(STOCK, "mug", Stock(7), tenantId = TENANT) }
        if (row.refused.isNotEmpty()) {
            assertThrows<IllegalArgumentException> { row.again(queries) }.message.assert().contains(row.refused)
        } else {
            row.again(queries)
        }
        val stocks = queries.tenant(TENANT).snapshots<Stock>()
        val read = stocks.state("mug")!!
        val listed = stocks.list(listQuery { }).toList().single()
        listOf(read.state, read.version, read.scope).assert().containsExactly(row.state, row.version, row.scope)
        listOf(listed.state, listed.version, listed.scope).assert().containsExactly(row.state, row.version, row.scope)
    }

    @Test
    fun `snapshots refused for one of them should hold none of them`(): Unit = runBlocking {
        val queries = memoryQueries { snapshot(STOCK, "mug", Stock(7), tenantId = TENANT, version = 2) }
        assertThrows<IllegalArgumentException> {
            queries.snapshots(STOCK, "cup" to Stock(1), "mug" to Stock(0), tenantId = TENANT)
        }.message.assert().contains("version 2", "not at 1", "snapshots(...)")
        val stocks = queries.tenant(TENANT).snapshots<Stock>()
        stocks.state("cup").assert().isNull()
        stocks.list(listQuery { }).toList().map { it.ref.id to it.state }.assert().containsExactly("mug" to Stock(7))
    }

    companion object {
        private const val TENANT = "acme"

        private val stockModel = AggregateModel(
            type = STOCK,
            stateType = Stock::class.java,
            initial = { Stock(0) },
            deciders = emptyMap(),
            evolvers = mapOf(
                Received::class.java to { state: Stock, event: Any ->
                    Stock(state.available + (event as Received).quantity)
                },
            ),
            eventTypes = listOf(EventType("received", 1, Received::class.java)),
            commandTypes = emptyList(),
        )

        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row("#7910 a state given again at its version", Stock(0), 1) {
                snapshot(STOCK, "mug", Stock(0), tenantId = TENANT)
            },
            Row("a state given again at its version in another scope", Stock(0), 1, Scope(ownerId = "alice")) {
                snapshot(STOCK, "mug", Stock(0), tenantId = TENANT, owner = Scope(ownerId = "alice"))
            },
            Row("a state given again among the snapshots of its type", Stock(3), 1) {
                snapshots(STOCK, "mug" to Stock(3), tenantId = TENANT)
            },
            Row("a state given again from one event, at its version", Stock(2), 1) {
                snapshot(stockModel, "mug", Received(2), tenantId = TENANT)
            },
            Row("a state given again at a later version", Stock(0), 2) {
                snapshot(STOCK, "mug", Stock(0), tenantId = TENANT, version = 2)
            },
            Row(
                "a state given again at an earlier version is refused",
                Stock(5),
                3,
                refused = listOf("version 3", "not at 2")
            ) {
                snapshot(STOCK, "mug", Stock(5), tenantId = TENANT, version = 3)
                snapshot(STOCK, "mug", Stock(0), tenantId = TENANT, version = 2)
            },
            Row(
                "a state given again from fewer events than the one held is refused",
                Stock(3),
                2,
                refused = listOf("version 2", "not at 1", "the count of its events"),
            ) {
                snapshot(stockModel, "mug", Received(1), Received(2), tenantId = TENANT)
                snapshot(stockModel, "mug", Received(5), tenantId = TENANT)
            },
        )
    }
}
