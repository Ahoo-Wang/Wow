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

import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import org.junit.jupiter.api.Test

/**
 * A value class over a polymorphic value, or over a list of a plain class, in a command, an event and a state
 * (#11049): what a decide function sees is what was committed, whether the state is the one just evolved, replayed from
 * the log, or loaded from a snapshot.
 */
class ValueClassStateTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Payment

    /** Each field has a value to be read as when it is not written: a field lost is then lost unseen. */
    @JsonTypeName("card")
    data class Card(val number: String = "none", val coupon: String? = null) : Payment

    data class Line(val sku: String, val quantity: Int)

    @JvmInline
    value class Tender(val payment: Payment)

    @JvmInline
    value class Lines(val all: List<Line>)

    class Order {
        var tender: Tender? = null
        var earlier: List<Tender> = emptyList()
        var lines: Lines = Lines(emptyList())

        fun pay(next: Tender) {
            earlier = earlier + listOfNotNull(tender)
            tender = next
        }

        /** Each value by its own class, as a decide function reads it. */
        fun seen(): String = "$tender after $earlier of ${lines.all.map { "${it.quantity} ${it.sku}" }}"
    }

    data class Pay(val tender: Tender, val lines: Lines)
    data class Paid(val tender: Tender, val lines: Lines)

    /** An event that holds the payment itself, whose log is whole on every release. */
    data class Settle(val payment: Payment)
    data class Settled(val payment: Payment)
    data class Look(val by: String)
    data class Looked(val order: String)

    private val model = aggregate<Order>(ORDER.context, ORDER.name) {
        initial { Order() }
        decide<Pay>(Creation.ALLOWED) { _, body -> Decision.events(Paid(body.tender, body.lines)) }
        evolve<Paid>("shop.order.Paid") {
            pay(it.tender)
            lines = it.lines
        }
        decide<Settle>(Creation.ALLOWED) { _, body -> Decision.events(Settled(body.payment)) }
        evolve<Settled>("shop.order.Settled") { pay(Tender(it.payment)) }
        decide<Look> { state, _ -> Decision.events(Looked(state.seen())) }
        evolve<Looked> { }
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog(partitions = 1)
    private val ref = ORDER.ref("t", "o-1")
    private val first = Pay(Tender(Card("4111", "C10")), Lines(listOf(Line("apple", 2))))
    private val second = Pay(Tender(Card("4222", "C20")), Lines(listOf(Line("pear", 3), Line("fig", 1))))

    /** What a decide function sees after [first] and [second]. */
    private val whole = "Tender(payment=Card(number=4222, coupon=C20)) after " +
        "[Tender(payment=Card(number=4111, coupon=C10))] of [3 pear, 1 fig]"

    private suspend fun committed(kernel: Kernel, id: String, body: Any) =
        kernel.execute(model, Command(id, id, ref, body)) as CommandOutcome.Committed

    /** What a decide function sees on a kernel that holds no state yet, over [log] and [snapshots]. */
    private suspend fun seen(id: String, log: EventLog = this.log, snapshots: InMemorySnapshotStore? = null): String {
        val kernel = if (snapshots == null) Kernel(log) else Kernel(log, snapshots = snapshots)
        val body = committed(kernel, id, Look(id)).stream.events.single().body
        return StateJson.mapper.readValue(body, Looked::class.java).order
    }

    private suspend fun snapshotOf(state: Order, version: Int): SnapshotRecord {
        val streams = log.read(ref).toList()
        val last = streams.first { it.version == version }
        return codec.snapshotOf(
            model,
            ref,
            state,
            version,
            last.scope,
            streams.first().commitTime,
            last.commitTime,
            appendId = last.appendId,
        )
    }

    @Test
    fun `an event reads back as the one encoded`() {
        val event = Paid(first.tender, first.lines)
        val record = codec.encode(model, event)
        codec.decode(model, record).assert().describedAs("read back from ${record.body}").isEqualTo(event)
        StateJson.mapper.readTree(record.body).assert().isEqualTo(
            StateJson.mapper.readTree(
                """{"tender":{"type":"card","number":"4111","coupon":"C10"},"lines":[{"sku":"apple","quantity":2}]}""",
            ),
        )
    }

    @Test
    fun `a state replayed from the log is the one the commands left`() = runTest {
        val kernel = Kernel(log)
        committed(kernel, "c-1", first)
        committed(kernel, "c-2", second)
        seen("c-3").assert().describedAs("log: ${log.read(ref).toList().map { it.events.single().body }}")
            .isEqualTo(whole)
    }

    @Test
    fun `a state written to a snapshot reads back as itself`() = runTest {
        val kernel = Kernel(log)
        committed(kernel, "c-1", first)
        // Evolved here, not decoded: what the snapshot holds is told from what the log holds.
        val state = Order().apply {
            pay(first.tender)
            pay(second.tender)
            lines = second.lines
        }
        val text = snapshotOf(state, 1).state
        StateJson.mapper.readTree(text).assert().isEqualTo(
            StateJson.mapper.readTree(
                """{"tender":{"type":"card","number":"4222","coupon":"C20"},""" +
                    """"earlier":[{"type":"card","number":"4111","coupon":"C10"}],""" +
                    """"lines":[{"sku":"pear","quantity":3},{"sku":"fig","quantity":1}]}""",
            ),
        )
        codec.decodeState(model, text).seen().assert().isEqualTo(whole)
    }

    /** The snapshot holds another payment than the log, so that a replay of the log in its place is told. */
    @Test
    fun `a state loaded from a snapshot decides on what the snapshot holds`() = runTest {
        committed(Kernel(log), "c-1", Settle(Card("in the log")))
        val state = Order().apply {
            pay(first.tender)
            pay(second.tender)
            lines = second.lines
        }
        val snapshots = InMemorySnapshotStore()
        snapshots.save(snapshotOf(state, 1)).assert().isEqualTo(SnapshotSaveOutcome.Written)
        seen("c-2", snapshots = snapshots).assert().isEqualTo(whole)
    }

    /**
     * What a release with the defect stored, under the schema the state still has: the subtype's fields are not in it,
     * and the log, whose event holds the payment itself, has them. A snapshot is not the truth, so the log is replayed.
     */
    @Test
    fun `a snapshot that lost a subtype's fields gives way to the log that holds them`() = runTest {
        committed(Kernel(log), "c-1", Settle(Card("4111", "C10")))
        val lossy = snapshotOf(Order().apply { pay(Tender(Card("4111", "C10"))) }, 1)
            .copyWith(state = """{"tender":{"type":"card"},"earlier":[],"lines":[]}""")
        val snapshots = InMemorySnapshotStore()
        snapshots.save(lossy).assert().isEqualTo(SnapshotSaveOutcome.Written)
        seen("c-2", snapshots = snapshots).assert()
            .isEqualTo("Tender(payment=Card(number=4111, coupon=C10)) after [] of []")
    }

    private companion object {
        val ORDER = AggregateType("shop", "order")
    }
}
