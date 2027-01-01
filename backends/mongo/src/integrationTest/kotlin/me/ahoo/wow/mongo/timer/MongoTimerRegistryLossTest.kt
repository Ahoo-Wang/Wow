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

package me.ahoo.wow.mongo.timer

import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * Lost `wow_timer_aggregate` documents (#8748): a start under a `ddl` that checks refuses when a timer collection of
 * its context exists without a registry document, naming it; a running store keeps the collections it already has in
 * hand when a `due` or `parked` read sees the registry changed.
 */
class MongoTimerRegistryLossTest {
    private val client = MongoLogFixture.client
    private val database = MongoLogFixture.DATABASE
    private val registry = client.getDatabase(database).getCollection(MongoTimerStore.REGISTRY)

    @Test
    fun `auto and validate startups refuse when a timer collection of the context is missing from the registry`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("timer-loss")
            val orderItem = AggregateType(context, "order-item")
            val longAggregate = AggregateType(context, "a".repeat(60))
            val initial = MongoTimerStore(client, database, context, PARTITIONS).also { it.createSchema() }
            initial.put(timer(orderItem.ref("t", "o-1"))).assert().isTrue()
            initial.put(timer(longAggregate.ref("t", "l-1"))).assert().isTrue()

            val orderCollection = initial.collectionName(orderItem.name)
            val longCollection = initial.collectionName(longAggregate.name)
            deleteRegistryDocs(context)

            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                assertThrownBy<IllegalStateException> {
                    MongoTimerStore(client, database, context, PARTITIONS, ddl = ddl).createSchema()
                }.message().contains(orderCollection, longCollection, MongoTimerStore.REGISTRY)
            }

            // Under ddl none, a start looks for no unrecorded collection.
            MongoTimerStore(client, database, context, PARTITIONS, ddl = Ddl.NONE).createSchema()

            // Restoring the registry documents lets startup pass again.
            restoreRegistryDoc(context, orderItem.name, orderCollection)
            restoreRegistryDoc(context, longAggregate.name, longCollection)
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                val recovered = MongoTimerStore(client, database, context, PARTITIONS, ddl = ddl)
                    .also { it.createSchema() }
                recovered.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.owner }
                    .assert().containsExactlyInAnyOrder(orderItem.ref("t", "o-1"), longAggregate.ref("t", "l-1"))
            }
        }

    @Test
    fun `startup ignores timer collections belonging to other contexts, including shared prefixes and folded names`(): Unit =
        runBlocking {
            val base = MongoLogFixture.newContext("shop")
            val prefixed = "$base-cart"
            val folded = base.replace('-', '_')
            val prefixedRef = AggregateType(prefixed, "order").ref("t", "p-1")
            val foldedRef = AggregateType(folded, "invoice").ref("t", "f-1")

            MongoTimerStore(client, database, prefixed, PARTITIONS).also { it.createSchema() }
                .put(timer(prefixedRef)).assert().isTrue()
            MongoTimerStore(client, database, folded, PARTITIONS).also { it.createSchema() }
                .put(timer(foldedRef)).assert().isTrue()

            // Neither prefixed's collection nor folded's registered collection triggers a refusal for base.
            listOf(Ddl.AUTO, Ddl.VALIDATE).forEach { ddl ->
                MongoTimerStore(client, database, base, PARTITIONS, ddl = ddl).createSchema()
            }

            // A long context whose truncated prefix matches a sibling ignores the sibling's unrecorded collection, whose
            // name is whole: a shortened one of either would read the same.
            val longBase = "l${MongoLogFixture.newContext("long").replace('-', '_')}".padEnd(42, 'x')
            val longSibling = "$longBase-o"
            val siblingStore = MongoTimerStore(client, database, longSibling, PARTITIONS).also { it.createSchema() }
            siblingStore.put(timer(AggregateType(longSibling, "order").ref("t", "ls-1"))).assert().isTrue()
            deleteRegistryDocs(longSibling)
            MongoTimerStore(client, database, longBase, PARTITIONS, ddl = Ddl.AUTO).createSchema()
            restoreRegistryDoc(longSibling, "order", siblingStore.collectionName("order"))

            // When a sibling's shortened collection lands on the same 52-char cut and its registry doc is lost, startup
            // conservatively refuses rather than risking missed timers.
            val cutBase = "c${MongoLogFixture.newContext("cut").replace('-', '_')}".padEnd(41, 'x')
            val cutSibling = "$cutBase-other"
            val cutSiblingStore = MongoTimerStore(client, database, cutSibling, PARTITIONS).also { it.createSchema() }
            val cutSiblingCollection = cutSiblingStore.collectionName("order")
            cutSiblingStore.put(timer(AggregateType(cutSibling, "order").ref("t", "cs-1"))).assert().isTrue()
            deleteRegistryDocs(cutSibling)
            assertThrownBy<IllegalStateException> {
                MongoTimerStore(client, database, cutBase, PARTITIONS, ddl = Ddl.AUTO).createSchema()
            }.message().contains(cutSiblingCollection, MongoTimerStore.REGISTRY)
            restoreRegistryDoc(cutSibling, "order", cutSiblingCollection)
            MongoTimerStore(client, database, cutBase, PARTITIONS, ddl = Ddl.AUTO).createSchema()
        }

    @Test
    fun `a running store keeps ensured and previously registered collections in hand when registry docs disappear`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("timer-inhand")
            val order = AggregateType(context, "order")
            val cart = AggregateType(context, "cart")
            val invoice = AggregateType(context, "invoice")
            val orderRef = order.ref("t", "o-1")
            val cartRef = cart.ref("t", "c-1")
            val invoiceRef = invoice.ref("t", "i-1")

            val writer = MongoTimerStore(client, database, context, PARTITIONS).also { it.createSchema() }
            val reader = MongoTimerStore(client, database, context, PARTITIONS).also { it.createSchema() }

            // writer ensures order; reader learns order via due() (registered, not ensured) and ensures cart itself.
            val parkedTimer = timer(orderRef, key = "parked")
            writer.put(timer(orderRef, key = "due")).assert().isTrue()
            writer.put(parkedTimer).assert().isTrue()
            writer.settle(listOf(TimerChange(parkedTimer, parkedTimer.copyWith(status = TimerStatus.PARKED))))
                .assert().containsExactly(true)
            reader.put(timer(cartRef, key = "cart-due")).assert().isTrue()
            reader.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("due", "cart-due")

            // Delete both registry documents under the running nodes.
            deleteRegistryDocs(context)

            // Both writer (ensured order) and reader (ensured cart + previously registered order) keep their collections.
            writer.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }.assert().containsExactly("due")
            writer.parked(orderRef).map { it.key }.assert().containsExactly("parked")
            reader.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("due", "cart-due")
            reader.parked(orderRef).map { it.key }.assert().containsExactly("parked")

            // Delete 2 registry docs (order, cart) and add EXACTLY 2 new aggregate types (invoice, payment), so
            // registry doc count (2) equals reader's known size (2): reader still discovers both new types and keeps
            // the old ones for both due and parked reads.
            val payment = AggregateType(context, "payment")
            val otherWriter = MongoTimerStore(client, database, context, PARTITIONS)
            otherWriter.put(timer(invoiceRef, key = "inv-due")).assert().isTrue()
            val invParked = timer(invoiceRef, key = "inv-parked", target = orderRef)
            otherWriter.put(invParked).assert().isTrue()
            otherWriter.settle(listOf(TimerChange(invParked, invParked.copyWith(status = TimerStatus.PARKED))))
                .assert().containsExactly(true)
            otherWriter.put(timer(payment.ref("t", "p-1"), key = "pay-due")).assert().isTrue()

            val other = MongoTimerStore(client, database, context, PARTITIONS, ddl = Ddl.NONE)
                .also { it.createSchema() }
            other.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("inv-due", "pay-due")
            reader.due(ALL_PARTITIONS, Long.MAX_VALUE, 10).map { it.key }
                .assert().containsExactlyInAnyOrder("due", "cart-due", "inv-due", "pay-due")
            reader.parked(orderRef).map { it.key }
                .assert().containsExactlyInAnyOrder("parked", "inv-parked")
        }

    private fun deleteRegistryDocs(context: String) {
        registry.deleteMany(Filters.eq(MongoTimerStore.CONTEXT, context)).deletedCount.assert().isPositive()
    }

    private fun restoreRegistryDoc(context: String, aggregate: String, collection: String) {
        registry.insertOne(
            Document(MongoTimerStore.REGISTRY_ID, collection)
                .append(MongoTimerStore.CONTEXT, context)
                .append(MongoTimerStore.AGGREGATE, aggregate),
        )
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
