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
import tools.jackson.databind.node.ObjectNode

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

    /** A later release's, which renamed the discount at revision 2. */
    data class Rebated(val price: Price, val rebate: Int = 0)

    @JsonIgnoreProperties("discount")
    data class GivingUp(val price: Price)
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

    /** Keeps every state it is given, as the cache of a node does the state of an aggregate that commits often. */
    private class KeptStates : StateCache {
        private val states = HashMap<AggregateRef, CachedState>()

        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    /** A node of one release: it caches no state unless it is given [states], so every command loads it. */
    private inner class Node(val model: AggregateModel<Order>, states: StateCache = StateCache.None) {
        private val codec = EventCodec()
        private val kernel = Kernel(log, codec, snapshots = snapshots, states = states)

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
                    appendId = stream.appendId,
                    access = emptyMap(),
                    leftOut = committed.leftOut,
                ),
            ).written.assert().isTrue()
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

    /** A release whose event gives the discount up by name, and which keeps the states it loads. */
    private fun givingUp() = Node(model { evolve<GivingUp>(PLACED) { total += it.price.amount } }, KeptStates())

    private suspend fun fingerprint(): String = snapshots.load(ref)!!.schemaFingerprint

    /** Has the snapshot name [type] for [Placed]: one class of two releases, which are two classes here. */
    private suspend fun nameInstead(type: Class<*>) {
        val row = snapshots.load(ref)!!
        val marked = row.schemaFingerprint.replace(Placed::class.java.name, type.name)
        marked.assert().isNotEqualTo(row.schemaFingerprint)
        snapshots.rewrite(row.copyWith(schemaFingerprint = marked), row.tag).assert().isTrue()
    }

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

    /** The model says what a node leaves out, so one that has just started knows it too. */
    @Test
    fun `a field no release knows costs no node a replay, whatever other field the newer one adds`() = runTest {
        importer().run { repeat(5) { execute(Place(10)) } }
        older().look().assert().isEqualTo(50 to 5)
        older().look().assert().isEqualTo(50 to 1)
        newer().look().assert().isEqualTo(50 to 1)
        older().look().assert().isEqualTo(50 to 1)
    }

    /** Else each commit of an aggregate in the cache would mark its table rebuilding again, whatever was rebuilt. */
    @Test
    fun `a release that gives the field up writes whole snapshots from one without it on, from its cache too`() =
        runTest {
            newer().execute(Place(10, 3))
            older().look().assert().isEqualTo(10 to 1)
            nameInstead(GivingUp::class.java)
            val node = givingUp()
            // From the snapshot: its own stream alone is read, and nothing once the state is cached.
            node.look().assert().isEqualTo(10 to 1)
            snapshots.load(ref)!!.incomplete.assert().isFalse()
            node.look().assert().isEqualTo(10 to 0)
            snapshots.load(ref)!!.incomplete.assert().isFalse()
        }

    @Test
    fun `an older release, which gives nothing up, carries the field on into each snapshot, from its cache too`() =
        runTest {
            newer().execute(Place(10, 3))
            older().look().assert().isEqualTo(10 to 1)
            val marked = fingerprint()
            marked.assert().endsWith(" without OrderPlaced:${Placed::class.java.name}.discount")
            val node = Node(older().model, KeptStates())
            node.look().assert().isEqualTo(10 to 1)
            fingerprint().assert().isEqualTo(marked)
            node.look().assert().isEqualTo(10 to 0)
            fingerprint().assert().isEqualTo(marked)
        }

    @Test
    fun `a release that gives one field up carries on the others the snapshot lacks`() = runTest {
        newer().execute(Place(10, 3))
        older().look().assert().isEqualTo(10 to 1)
        nameInstead(GivingUp::class.java)
        val others = "OrderPlaced:com.old.Placed.discount, OrderPlaced:${GivingUp::class.java.name}.legacy"
        val row = snapshots.load(ref)!!
        snapshots.rewrite(row.copyWith(schemaFingerprint = "${row.schemaFingerprint}, $others"), row.tag)
            .assert().isTrue()
        givingUp().look().assert().isEqualTo(10 to 1)
        fingerprint().assert().endsWith(" without $others")
    }

    /** A name the form would otherwise split: its own writer goes on from the snapshot all the same. */
    @Test
    fun `a node goes on from its own snapshot whatever the field is called`() = runTest {
        val first = older().execute(Place(10)).stream
        val record = EventRecord(PLACED, 1, """{"price":{"amount":5},"a, b":1,"c.d":2,"*":3}""")
        log.append(first.copyWith(version = 2, commandId = "odd", requestId = "odd", events = listOf(record)))
        older().look().assert().isEqualTo(15 to 2)
        val names = listOf("%2A", "a%2C%20b", "c%2Ed").map { "OrderPlaced:${Placed::class.java.name}.$it" }
        fingerprint().assert().endsWith(names.joinToString(", ", " without "))
        older().look().assert().isEqualTo(15 to 1)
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

    /** The class has no `discount`, and yet reads it: the upgrade gives it the value as `rebate`. */
    @Test
    fun `a node that reads the field through an upgrade goes on from no snapshot without it`() = runTest {
        newer().execute(Place(10, 3))
        older().look().assert().isEqualTo(10 to 1)
        nameInstead(Rebated::class.java)
        val renaming = model {
            evolve<Rebated>(PLACED, revision = 2) { total += it.price.amount - it.rebate }
            upgrade<Rebated>(1) { node ->
                (node as ObjectNode).also { body -> body.remove("discount")?.let { body.set("rebate", it) } }
            }
        }
        Node(renaming).look().first.assert().isEqualTo(7)
    }

    /** An earlier release's class, still there, gives the discount up; the event is read into another one, which reads it. */
    @Test
    fun `a node goes on from no snapshot by a class it does not read the event into`() = runTest {
        newer().execute(Place(10, 3))
        older().look().assert().isEqualTo(10 to 1)
        nameInstead(GivingUp::class.java)
        newer().look().first.assert().isEqualTo(7)
    }

    /** What an upgrade does with a field nothing tells, so such a node hears of it first, once a start. */
    @Test
    fun `a node of an event with upgrades goes on from its own snapshot once it left the field out`() = runTest {
        val revised = model {
            evolve<Placed>(PLACED, revision = 2) { total += it.price.amount }
            upgrade<Placed>(1) { it }
        }
        val first = older().execute(Place(10)).stream
        val record = EventRecord(PLACED, 2, """{"price":{"amount":5},"legacy":1}""")
        log.append(first.copyWith(version = 2, commandId = "later", requestId = "later", events = listOf(record)))
        Node(revised).look().assert().isEqualTo(15 to 2)
        val started = Node(revised)
        started.look().assert().isEqualTo(15 to 1 + 3)
        started.look().assert().isEqualTo(15 to 1)
    }

    @Test
    fun `leftOutFields should return empty for complete snapshots, field names when partial, and star when many`() =
        runTest {
            newer().execute(Place(10, 3))
            older().look()
            val partial = snapshots.load(ref)!!
            partial.leftOutFields().assert().containsExactly("OrderPlaced:${Placed::class.java.name}.discount")

            val base = LeftOutFields.fingerprintOf(partial.schemaFingerprint)
            val many = partial.copyWith(schemaFingerprint = "$base without *")
            many.leftOutFields().assert().containsExactly("*")

            newer().execute(Place(10, 3))
            newer().look()
            snapshots.load(ref)!!.leftOutFields().assert().isEmpty()
        }

    private companion object {
        val ORDER = AggregateType("shop", "order")
        const val PLACED = "shop.order.OrderPlaced"
    }
}
