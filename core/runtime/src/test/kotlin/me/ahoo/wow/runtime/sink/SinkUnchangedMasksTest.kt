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
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.read.StateMasks
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.math.BigDecimal

/**
 * A mask that changed nothing answers null (#7827): the sink then writes the codec's text, unparsed, as for a type
 * with no mask, so a record that nothing was left out of keeps its bytes (a number's token among them); an imported
 * commit's payload, parsed anyway, is written as parsed.
 */
class SinkUnchangedMasksTest {
    data class SetPrice(val amount: BigDecimal)

    data class Priced(val amount: BigDecimal, val currency: String)

    class PricedOrder {
        var amount: BigDecimal = BigDecimal.ZERO
    }

    /** Masks whose every mask changes nothing it is given, as a schema that describes every value it holds. */
    private object UnchangedMasks : StateMasks {
        private val mask: (JsonNode) -> JsonNode? = { null }

        override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): ((JsonNode) -> JsonNode?) = mask

        override fun eventMaskOf(type: AggregateType, event: String, revealsDisplay: Boolean): ((JsonNode) -> JsonNode?) =
            mask
    }

    private val type = AggregateType("shop", "order")
    private val model: AggregateModel<PricedOrder> = aggregate<PricedOrder>("shop", "order") {
        initial { PricedOrder() }
        decide<SetPrice>(Creation.ALLOWED) { _, body -> Decision.events(Priced(body.amount, "EUR")) }
        evolve<Priced> { amount = it.amount }
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog(1)
    private val kernel = Kernel(log, codec = codec)
    private val views = SharedStates(codec, mapOf(NAME to setOf(type)))
    private val executor = Executor(kernel, views = views)
    private val sink = SinkSubscription(
        NAME,
        type,
        { },
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        masks = RecordMasks(UnchangedMasks, type, revealsDisplay = false),
    )

    private suspend fun entry(): SubscribedEntry {
        val command = Command("c-1", "r-1", type.ref("t", "o-1"), SetPrice(BigDecimal("1.2345678E7")))
        val stream = (executor.execute(model, command) as CommandOutcome.Committed).stream
        return sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
    }

    @Test
    fun `a state and a body a mask changed nothing of go as the codec's text`(): Unit = runBlocking {
        val entry = entry()
        val record = checkNotNull(sink.recordOf(entry))
        record.state!!.stateText.assert().isEqualTo(entry.state().state)
        record.events.single().bodyText.assert().isEqualTo(entry.stream.events.single().body)
    }

    @Test
    fun `an imported commit's body a mask changed nothing of goes as parsed`(): Unit = runBlocking {
        val entry = entry()
        val record = checkNotNull(sink.recordOf(entry.copy(imported = true)))
        record.events.single().bodyText.assert().isNull()
        record.events.single().body.assert().isEqualTo(WowJson.mapper.readTree(entry.stream.events.single().body))
    }

    private companion object {
        const val NAME = "wow.transport-sink.order"
    }
}
