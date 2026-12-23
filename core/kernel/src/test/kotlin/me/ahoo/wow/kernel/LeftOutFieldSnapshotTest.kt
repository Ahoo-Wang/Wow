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

package me.ahoo.wow.kernel

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/** What nodes that know different fields of one event go on from: a snapshot says which fields it was computed without. */
class LeftOutFieldSnapshotTest {
    /** The event of release N. */
    data class Placed(val price: Price)

    /** Release N+1's, which subtracts the discount. */
    data class Discounted(val price: Price, val discount: Int = 0)
    data class Price(val amount: Int)

    /** What another system wrote: no release knows its `legacy`. */
    data class Imported(val price: LegacyPrice)
    data class LegacyPrice(val amount: Int, val legacy: Int = 1)

    @JsonIgnoreProperties("legacy")
    data class Forgetting(val amount: Int)
    data class Looked(val total: Int)

    data class Place(val amount: Int, val discount: Int = 0)
    data class Look(val by: String = "look")
    class Order {
        var total: Int = 0
    }

    private class CountingLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var streamsRead = 0

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).onEach { streamsRead++ }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            delegate.readTail(ref, fromVersion, earlier).also { streamsRead += it.streams.size }
    }

    private val log = CountingLog()
    private val snapshots = InMemorySnapshotStore()
    private val ref = ORDER.ref("t", "o-1")
    private var sequence = 0

    /** A node of one release: it caches no state, so every command loads it. */
    private inner class Node(val model: AggregateModel<Order>) {
        private val codec = EventCodec()
        private val kernel = Kernel(log, codec, snapshots = snapshots)

        suspend fun execute(body: Any, ref: AggregateRef = this@LeftOutFieldSnapshotTest.ref): CommandOutcome.Committed =
            kernel.execute(model, Command("c-${++sequence}", "r-$sequence", ref, body)) as CommandOutcome.Committed

        /** Writes the snapshot of [committed], as the snapshot subscription does. */
        suspend fun save(committed: CommandOutcome.Committed) {
            val stream = committed.stream
            val first = committed.first!!
            snapshots.save(
                codec.snapshotOf(
                    model,
                    stream.ref,
                    codec.stateText(committed.state),
                    stream.version,
                    stream.scope,
                    first.eventTime,
                    stream.commitTime,
                    access = emptyMap(),
                    leftOut = committed.leftOut,
                ),
            ).assert().isTrue()
        }

        /** Decides on the state and saves its snapshot: the total it saw, and the streams it read for it. */
        suspend fun look(ref: AggregateRef = this@LeftOutFieldSnapshotTest.ref): Pair<Int, Int> {
            log.streamsRead = 0
            val committed = execute(Look(), ref)
            val read = log.streamsRead
            save(committed)
            return (committed.state as Order).total to read
        }
    }

    private fun model(evolves: AggregateModelBuilder<Order>.() -> Unit): AggregateModel<Order> =
        aggregate(ORDER.context, ORDER.name) {
            initial { Order() }
            evolves()
            decide<Look>(Creation.ALLOWED) { state, _ -> Decision.events(Looked(state.total)) }
            evolve<Looked> { }
        }

    private fun older() = Node(
        model {
            decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(Price(body.amount))) }
            evolve<Placed>(PLACED) { total += it.price.amount }
        },
    )

    private fun newer() = Node(
        model {
            decide<Place>(Creation.ALLOWED) { _, body ->
                Decision.events(Discounted(Price(body.amount), body.discount))
            }
            evolve<Discounted>(PLACED) { total += it.price.amount - it.discount }
        },
    )

    private fun importer() = Node(
        model {
            decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Imported(LegacyPrice(body.amount))) }
            evolve<Imported>(PLACED) { total += it.price.amount }
        },
    )

    private suspend fun fingerprint(): String = snapshots.load(ref)!!.schemaFingerprint

    /** One discount is lost to the older node, not three hundred: it goes on from the snapshots it wrote itself. */
    @Test
    fun `a node goes on from its own marked snapshot, and a node that knows the field does not`() = runTest {
        val newer = newer()
        repeat(299) { newer.execute(Place(10, 3)) }
        newer.save(newer.execute(Place(10, 3)))
        val plain = fingerprint()
        newer.execute(Place(11, 3))

        val older = older()
        older.look().assert().isEqualTo(2111 to 2)
        fingerprint().assert().isEqualTo("$plain without OrderPlaced:${Placed::class.java.name}.discount")
        older.look().assert().isEqualTo(2111 to 1)
        // The snapshot's own stream first, which came with it, then the whole log.
        newer.look().assert().isEqualTo(2108 to 1 + 303)
        fingerprint().assert().isEqualTo(plain)
        newer.look().assert().isEqualTo(2108 to 1)
        older.look().assert().isEqualTo(2108 to 1)
    }

    @Test
    fun `a field no release knows costs each node one replay, whatever other field the newer one adds`() = runTest {
        val other = ORDER.ref("t", "o-2")
        importer().run {
            repeat(5) { execute(Place(10)) }
            repeat(5) { execute(Place(10), other) }
        }
        val older = older()
        older.look().assert().isEqualTo(50 to 5)
        older.look().assert().isEqualTo(50 to 1)
        older.look(other).assert().isEqualTo(50 to 5)

        val newer = newer()
        newer.look().assert().isEqualTo(50 to 1 + 7)
        newer.look().assert().isEqualTo(50 to 1)
        // It met the field, so it goes on from the older node's snapshot of another aggregate at once.
        newer.look(other).assert().isEqualTo(50 to 1)
        older.look().assert().isEqualTo(50 to 1)
    }

    /** As an import leaves them behind: many fields of old events, which no class has any more. */
    @Test
    fun `a node goes on from its own snapshot of a state that lacks many fields`() = runTest {
        val first = older().execute(Place(10)).stream
        val dropped = (1..40).joinToString(",") { """"dropped$it":$it""" }
        val record = EventRecord(PLACED, 1, """{"price":{"amount":5},$dropped}""")
        log.append(first.copyWith(version = 2, commandId = "old", requestId = "old", events = listOf(record)))
        val older = older()
        older.look().assert().isEqualTo(15 to 2)
        older.look().assert().isEqualTo(15 to 1)
    }

    /** The upgrade kept the discount and the class dropped it; the release after reads it again, at that revision. */
    @Test
    fun `a node that reads again what an upgrade left over goes on from no snapshot without it`() = runTest {
        newer().execute(Place(10, 3))
        val dropping = Node(
            model {
                evolve<Placed>(PLACED, revision = 2) { total += it.price.amount }
                upgrade<Placed>(1) { it }
            },
        )
        dropping.look().assert().isEqualTo(10 to 1)
        fingerprint().assert().endsWith(" without OrderPlaced:${Placed::class.java.name}.discount")
        val reading = Node(
            model {
                evolve<Discounted>(PLACED, revision = 2) { total += it.price.amount - it.discount }
                upgrade<Discounted>(1) { it }
            },
        )
        reading.look().first.assert().isEqualTo(7)
    }

    /** The way out the warning names: the class says that no release is to read the field, and nothing replays for it. */
    @Test
    fun `a node whose class names the field goes on from a snapshot without it`() = runTest {
        val older = older()
        older.save(older.execute(Place(10)))
        val plain = snapshots.load(ref)!!
        val forgetting = "${plain.schemaFingerprint} without OrderPlaced:${Forgetting::class.java.name}"
        snapshots.rewrite(plain.copyWith(schemaFingerprint = "$forgetting.legacy")).assert().isTrue()
        older().look().assert().isEqualTo(10 to 1)
        // Neither a field it does not name, nor one of a class it does not have.
        val second = snapshots.load(ref)!!
        listOf("$forgetting.legacy, OrderPlaced:${Price::class.java.name}.tax", "$forgetting.tax", "$forgetting.Gone.x")
            .forEach { marked ->
                snapshots.rewrite(second.copyWith(schemaFingerprint = marked)).assert().isTrue()
                EventCodec().lacksFields(older().model, snapshots.load(ref)!!).assert().describedAs(marked).isTrue()
            }
    }

    private companion object {
        val ORDER = AggregateType("shop", "order")
        const val PLACED = "shop.order.OrderPlaced"
    }
}
