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
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The wait context a published record carries (#7808): it names the node the wait started on, with its internal
 * address, and every reader of the stream's topic reads it, so the transport sink publishes it only while a reader of
 * the stream may answer it: when the hop the entry waits for next is a subscription of another context, the only kind
 * that reads a published stream. A wait whose chain goes on in the stream's own context, or that ended there, is
 * published without it. A store's sink, the service's own, keeps it as the log's entry holds it.
 *
 * Each row runs for a stream published with its state and without it.
 */
class SinkPublishedWaitTest {
    data class SetPrice(val amount: BigDecimal)

    data class Priced(val amount: BigDecimal)

    class PricedOrder {
        var amount: BigDecimal = BigDecimal.ZERO
    }

    private val type = AggregateType("shop", "order")
    private val model: AggregateModel<PricedOrder> = aggregate<PricedOrder>("shop", "order") {
        initial { PricedOrder() }
        decide<SetPrice>(Creation.ALLOWED) { _, body -> Decision.events(Priced(body.amount)) }
        evolve<Priced> { amount = it.amount }
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog(1)
    private val kernel = Kernel(log, codec = codec)
    private val views = SharedStates(codec, mapOf(NAME to setOf(type)))
    private val executor = Executor(kernel, views = views)
    private val written = CopyOnWriteArrayList<StateEventRecord>()
    private val commands = AtomicInteger()

    private fun sink(includeState: Boolean, published: Boolean = true) = SinkSubscription(
        NAME,
        type,
        { written += it },
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        includeState,
        masks = null,
        everyCommit = published,
        published = published,
    )

    /** The record [sink] writes of a commit whose log entry carries [transport]. */
    private suspend fun recordOf(sink: SinkSubscription, transport: Transport?): StateEventRecord {
        val id = commands.incrementAndGet()
        val command = Command("c-$id", "r-$id", type.ref("t", "o-1"), SetPrice(BigDecimal.ONE))
        val stream = (executor.execute(model, command) as CommandOutcome.Committed).stream
        val position = log.positionOf(stream.ref, stream.version)
        sink.subscription.handle(sink.subscription.decoder.decode(stream, position, transport))
        return written.last()
    }

    private fun waitOf(vararg remaining: Hop) = WaitContext("w", ORIGIN, remaining.toList(), Long.MAX_VALUE)

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a command that waits for nothing beyond COMMITTED should carry no wait`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        recordOf(sink, null).transport.assert().isNull()
        recordOf(sink, Transport(trace = TRACE)).transport.assert().isEqualTo(Transport(trace = TRACE))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a wait whose chain goes on or ends in its own context should carry none`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        val own = listOf(
            // A projection of the context, named with it and without (a hop that names none is of the command's).
            waitOf(Hop.handled("OrderView.onEvent", "shop")),
            waitOf(Hop.handled("OrderView.onEvent")),
            // A saga of the context whose commands carry the chain on into another one: they carry it, not the record.
            waitOf(Hop.handled("Fulfilment", "shop"), Hop.committed("stock")),
            // A wait with no hop left: the kernel stores none so, but nothing a reader answers is in it.
            waitOf(),
        )
        own.forEach { wait ->
            recordOf(sink, Transport(wait, trace = TRACE)).transport.assert().isEqualTo(Transport(trace = TRACE))
            recordOf(sink, Transport(wait)).transport.assert().isNull()
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a published record of a wait whose next hop is a reader in another context should carry it`(
        includeState: Boolean,
    ): Unit = runBlocking {
        val sink = sink(includeState)
        val projected = waitOf(Hop.handled("Board", "stock"))
        val carried = waitOf(Hop.handled("Picker", "stock"), Hop.committed("stock"))
        recordOf(sink, Transport(projected, trace = TRACE)).transport.assert()
            .isEqualTo(Transport(projected, trace = TRACE))
        recordOf(sink, Transport(carried)).transport.assert().isEqualTo(Transport(carried))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a store's sink should keep the wait whatever context its next hop names`(includeState: Boolean): Unit =
        runBlocking {
            val sink = sink(includeState, published = false)
            listOf(waitOf(Hop.handled("OrderView.onEvent", "shop")), waitOf(Hop.handled("Board", "stock"))).forEach {
                recordOf(sink, Transport(it, trace = TRACE)).transport.assert().isEqualTo(Transport(it, trace = TRACE))
            }
        }

    private companion object {
        const val NAME = "wow.transport-sink.order"
        val ORIGIN = Origin("shop", "n-1", "10.0.0.7:9090")
        val TRACE = mapOf("traceparent" to "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")
    }
}
