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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.read.StateMasks
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList

/** The stored position a sink's record gives an event that followed a retired one in its commit (#11093). */
class SinkStoredPositionsTest {
    data class SetPrice(val amount: BigDecimal)

    /** Revision 2: revision 1 was `{"price": …}`, stored as `shop.order.PriceSet`. */
    data class Priced(val amount: BigDecimal, val currency: String)

    class PricedOrder {
        var amount: BigDecimal = BigDecimal.ZERO
    }

    /** Event masks that are asked about every payload and change none. */
    private object UnchangedMasks : StateMasks {
        override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): ((JsonNode) -> JsonNode?)? = null

        override fun eventMaskOf(
            type: AggregateType,
            event: String,
            revealsDisplay: Boolean,
        ): ((JsonNode) -> JsonNode?) = { null }
    }

    private val type = AggregateType("shop", "order")
    private val ref = type.ref("t", "o-1")
    private val model: AggregateModel<PricedOrder> = aggregate<PricedOrder>("shop", "order") {
        initial { PricedOrder() }
        decide<SetPrice>(Creation.ALLOWED) { _, body -> Decision.events(Priced(body.amount, "EUR")) }
        evolve<Priced>(revision = 2) { amount = it.amount }
        upgrade<Priced>(1) { node ->
            (node as ObjectNode).deepCopy().also {
                it.set("amount", node["price"])
                it.remove("price")
                it.put("currency", "EUR")
            }
        }
        alias<Priced>("shop.order.PriceSet")
        retired(DISCOUNTED)
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog(1)
    private val kernel = Kernel(log, codec = codec)
    private val views = SharedStates(codec, mapOf(NAME to setOf(type)))
    private val written = CopyOnWriteArrayList<StateEventRecord>()
    private val retired = EventRecord(DISCOUNTED, 1, """{"percent":10}""")

    private fun sink(masks: StateMasks? = null, everyCommit: Boolean = false) = SinkSubscription(
        NAME,
        type,
        { written += it },
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        masks = masks?.let { RecordMasks(it, type, revealsDisplay = true) },
        everyCommit = everyCommit,
    )

    /** An event priced at [amount], which the tests give the stored position of. */
    private fun priced(amount: Int) = EventRecord("shop.order.Priced", 2, """{"amount":$amount,"currency":"EUR"}""")

    private suspend fun append(version: Int, events: List<EventRecord>): EventStreamRecord {
        val stream = EventStreamRecord(
            ref = ref,
            version = version,
            commandId = "c-$version",
            requestId = "r-$version",
            commandType = "shop.order.SetPrice",
            commitTime = version.toLong(),
            events = events,
            scope = Scope.NONE,
        )
        log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        return stream
    }

    private suspend fun recordOf(sink: SinkSubscription, stream: EventStreamRecord, imported: Boolean = false) =
        sink.recordOf(
            sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
                .copy(imported = imported),
        )

    @Test
    fun `an event should carry its stored position only where a retired event before it moved it`(): Unit =
        runBlocking {
            val cases: List<Pair<List<EventRecord>, List<Int?>>> = listOf(
                listOf(priced(0), priced(1)) to listOf(null, null),
                listOf(retired, priced(1)) to listOf(1),
                listOf(priced(0), retired, priced(2)) to listOf(null, 2),
                listOf(retired, priced(1), retired, priced(3)) to listOf(1, 3),
                listOf(priced(0), retired, priced(2), retired, priced(4)) to listOf(null, 2, 4),
                listOf(priced(0), priced(1), retired) to listOf(null, null),
                listOf(retired, retired) to emptyList(),
            )
            val sink = sink(everyCommit = true)
            cases.forEachIndexed { at, (events, indexes) ->
                val stream = append(at + 1, events)
                val record = checkNotNull(recordOf(sink, stream))
                record.events.map { it.index }.assert().isEqualTo(indexes)
                record.appendId.assert().isEqualTo(stream.appendId)
                // Each payload is the one stored at the position it names.
                record.events.mapIndexed { place, event -> event.body["amount"].intValue() to (event.index ?: place) }
                    .forEach { (amount, position) -> amount.assert().isEqualTo(position) }
                record.events.size.assert().isEqualTo(events.count { it != retired })
            }
        }

    @Test
    fun `retired events after every kept one should leave the published events byte for byte as without them`(): Unit =
        runBlocking {
            val sink = sink()
            val whole = checkNotNull(recordOf(sink, append(1, listOf(priced(0), priced(1)))))
            val trailing = checkNotNull(recordOf(sink, append(2, listOf(priced(0), priced(1), retired))))
            WowJson.mapper.writeValueAsString(trailing.events)
                .assert().isEqualTo(WowJson.mapper.writeValueAsString(whole.events))
        }

    @Test
    fun `a sink of a store should write nothing for a commit of only retired events`(): Unit = runBlocking {
        recordOf(sink(), append(1, listOf(retired, retired))).assert().isNull()
    }

    @Test
    fun `a moved event should keep its stored position however its payload is made`(): Unit = runBlocking {
        val former = EventRecord("shop.order.PriceSet", 1, """{"price":3.10}""")
        val stream = append(1, listOf(retired, priced(1), retired, former))
        suspend fun eventsOf(sink: SinkSubscription, imported: Boolean = false) =
            checkNotNull(recordOf(sink, stream, imported)).events

        // The codec's text, one of them upgraded.
        val unmasked = eventsOf(sink())
        unmasked.map { it.index }.assert().containsExactly(1, 3)
        unmasked.map { it.bodyText != null }.assert().containsExactly(true, true)
        unmasked[1].body["amount"].decimalValue().assert().isEqualByComparingTo("3.10")
        // Parsed for a mask that changes nothing: still the codec's text.
        val unchanged = eventsOf(sink(UnchangedMasks))
        unchanged.map { it.index }.assert().containsExactly(1, 3)
        unchanged.map { it.bodyText != null }.assert().containsExactly(true, true)
        // Masked: written from the masked tree.
        val masked = eventsOf(sink(FieldMasks("currency", setOf("shop.order.Priced"), masksStates = false)))
        masked.map { it.index }.assert().containsExactly(1, 3)
        masked.map { it.body["currency"].stringValue() }.assert().containsExactly("***", "***")
        // Imported: written from the parsed tree.
        val imported = eventsOf(sink(), imported = true)
        imported.map { it.index }.assert().containsExactly(1, 3)
        imported.map { it.bodyText }.assert().containsOnlyNulls()
    }

    private companion object {
        const val NAME = "wow.transport-sink.order"
        const val DISCOUNTED = "shop.order.Discounted"
    }
}
