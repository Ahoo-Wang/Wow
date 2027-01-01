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

package me.ahoo.wow.postgres.timer

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test

/**
 * Lost `wow_timer_aggregate` rows (#8748): a start under a `ddl` that checks refuses when a timer table of its
 * context exists without a registry row, naming it; a running store keeps the tables it already has in hand when a
 * `due` or `parked` read sees the registry changed.
 */
class PostgresTimerRegistryLossTest {
    private val dataSource = PostgresFixture.dataSource

    @Test
    fun `auto and validate startups refuse when a timer table of the context is missing from the registry`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("timer-loss")
            val orderItem = AggregateType(context, "order-item")
            val longAggregate = AggregateType(context, "a".repeat(60))
            val initial = PostgresTimerStore(dataSource, context).also { it.createSchema() }
            initial.put(timer(orderItem.ref("t", "o-1"))).assert().isTrue()
            initial.put(timer(longAggregate.ref("t", "l-1"))).assert().isTrue()

            val tables = PostgresTimerTables(context)
            val orderTable = tables.aggregate(orderItem.name).base
            val longTable = tables.aggregate(longAggregate.name).base
            deleteRegistryRows(context)

            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                assertThrownBy<IllegalStateException> {
                    PostgresTimerStore(dataSource, context, ddl = ddl).createSchema()
                }.message().contains(orderTable, longTable, PostgresTimerTables.REGISTRY)
            }

            // Under ddl none, a start looks for no unrecorded table.
            PostgresTimerStore(dataSource, context, ddl = Ddl.NONE).createSchema()

            // Restoring the registry records lets startup pass again.
            restoreRegistryRow(context, orderItem.name, orderTable)
            restoreRegistryRow(context, longAggregate.name, longTable)
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val recovered = PostgresTimerStore(dataSource, context, ddl = ddl).also { it.createSchema() }
                recovered.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.owner }
                    .assert().containsExactlyInAnyOrder(orderItem.ref("t", "o-1"), longAggregate.ref("t", "l-1"))
            }
        }

    @Test
    fun `startup ignores timer tables belonging to other contexts, including shared prefixes and folded names`(): Unit =
        runBlocking {
            val base = PostgresFixture.newContext("shop")
            val prefixed = "$base-cart"
            val folded = base.replace('-', '_')
            val prefixedRef = AggregateType(prefixed, "order").ref("t", "p-1")
            val foldedRef = AggregateType(folded, "invoice").ref("t", "f-1")

            PostgresTimerStore(dataSource, prefixed).also { it.createSchema() }
                .put(timer(prefixedRef)).assert().isTrue()
            PostgresTimerStore(dataSource, folded).also { it.createSchema() }
                .put(timer(foldedRef)).assert().isTrue()

            // Neither prefixed's table nor folded's registered table triggers a refusal for base.
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                PostgresTimerStore(dataSource, base, ddl = ddl).createSchema()
            }

            // A long context whose scanPrefix is truncated ignores an unrecorded table of a sibling context, whose
            // name is whole: a shortened one of either would read the same.
            val longBase = "l${PostgresFixture.newContext("long").replace('-', '_')}".padEnd(42, 'x')
            val longSibling = "$longBase-o"
            PostgresTimerStore(dataSource, longSibling).also { it.createSchema() }
                .put(timer(AggregateType(longSibling, "order").ref("t", "ls-1"))).assert().isTrue()
            deleteRegistryRows(longSibling)
            PostgresTimerStore(dataSource, longBase, ddl = Ddl.AUTO).createSchema()
            // Restore sibling's registry row so it does not linger unrecorded.
            restoreRegistryRow(longSibling, "order", PostgresTimerTables(longSibling).aggregate("order").base)

            // When a sibling's shortened table lands on the same 52-char cut and its registry row is lost, startup
            // conservatively refuses rather than risking missed timers.
            val cutBase = "c${PostgresFixture.newContext("cut").replace('-', '_')}".padEnd(41, 'x')
            val cutSibling = "$cutBase-other"
            val cutSiblingTable = PostgresTimerTables(cutSibling).aggregate("order").base
            PostgresTimerStore(dataSource, cutSibling).also { it.createSchema() }
                .put(timer(AggregateType(cutSibling, "order").ref("t", "cs-1"))).assert().isTrue()
            deleteRegistryRows(cutSibling)
            assertThrownBy<IllegalStateException> {
                PostgresTimerStore(dataSource, cutBase, ddl = Ddl.AUTO).createSchema()
            }.message().contains(cutSiblingTable, PostgresTimerTables.REGISTRY)
            restoreRegistryRow(cutSibling, "order", cutSiblingTable)
            PostgresTimerStore(dataSource, cutBase, ddl = Ddl.AUTO).createSchema()
        }

    @Test
    fun `a running store keeps ensured and previously registered tables in hand when their registry rows disappear`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("timer-inhand")
            val order = AggregateType(context, "order")
            val cart = AggregateType(context, "cart")
            val invoice = AggregateType(context, "invoice")
            val orderRef = order.ref("t", "o-1")
            val cartRef = cart.ref("t", "c-1")
            val invoiceRef = invoice.ref("t", "i-1")

            val writer = PostgresTimerStore(dataSource, context).also { it.createSchema() }
            val reader = PostgresTimerStore(dataSource, context).also { it.createSchema() }

            // writer ensures order; reader learns order via due() (registered, not ensured) and ensures cart itself.
            val parkedTimer = timer(orderRef, key = "parked")
            writer.put(timer(orderRef, key = "due")).assert().isTrue()
            writer.put(parkedTimer).assert().isTrue()
            writer.settle(listOf(TimerChange(parkedTimer, parkedTimer.copyWith(status = TimerStatus.PARKED))))
                .assert().containsExactly(true)
            reader.put(timer(cartRef, key = "cart-due")).assert().isTrue()
            reader.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("due", "cart-due")

            // Delete both registry rows under the running nodes.
            deleteRegistryRows(context)

            // Both writer (ensured order) and reader (ensured cart + previously registered order) keep their tables.
            writer.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }.assert().containsExactly("due")
            writer.parked(orderRef).map { it.key }.assert().containsExactly("parked")
            reader.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("due", "cart-due")
            reader.parked(orderRef).map { it.key }.assert().containsExactly("parked")

            // Delete 2 registry rows (order, cart) and add EXACTLY 2 new aggregate types (invoice, payment), so
            // registry row count (2) equals reader's known size (2): reader still discovers both new types and keeps
            // the old ones for both due and parked reads.
            val payment = AggregateType(context, "payment")
            val paymentRef = payment.ref("t", "p-1")
            val otherWriter = PostgresTimerStore(dataSource, context, ddl = Ddl.AUTO)
            otherWriter.put(timer(invoiceRef, key = "inv-due")).assert().isTrue()
            val invParked = timer(invoiceRef, key = "inv-parked", target = orderRef)
            otherWriter.put(invParked).assert().isTrue()
            otherWriter.settle(listOf(TimerChange(invParked, invParked.copyWith(status = TimerStatus.PARKED))))
                .assert().containsExactly(true)
            otherWriter.put(timer(paymentRef, key = "pay-due")).assert().isTrue()

            val other = PostgresTimerStore(dataSource, context, ddl = Ddl.NONE).also { it.createSchema() }
            other.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("inv-due", "pay-due")
            reader.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("due", "cart-due", "inv-due", "pay-due")
            reader.parked(orderRef).map { it.key }
                .assert().containsExactlyInAnyOrder("parked", "inv-parked")
        }

    private fun deleteRegistryRows(context: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement("DELETE FROM ${PostgresTimerTables.REGISTRY} WHERE context = ?").use {
                it.setString(1, context)
                it.executeUpdate().assert().isPositive()
            }
        }
    }

    private fun restoreRegistryRow(context: String, aggregate: String, table: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "INSERT INTO ${PostgresTimerTables.REGISTRY} (context, aggregate, timer_table) VALUES (?, ?, ?)",
            ).use {
                it.setString(1, context)
                it.setString(2, aggregate)
                it.setString(3, table)
                it.executeUpdate().assert().isEqualTo(1)
            }
        }
    }

    private fun timer(owner: AggregateRef, key: String = "k", target: AggregateRef = owner) = Timer(
        id = "$owner#$key@1",
        owner = owner,
        key = key,
        version = 1,
        partition = Partitioner.partitionOf(owner, PARTITIONS),
        rule = ScheduleRule.At(5),
        dueAt = 5,
        target = target,
        commandType = "${owner.type.context}.order.Cancel",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    private companion object {
        const val PARTITIONS = 4
        val ALL_PARTITIONS = (0 until PARTITIONS).toSet()
    }
}
