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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.TestTrace
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.RunEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.sink.Sink
import me.ahoo.wow.spi.sink.SinkRefusedException
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The records a sink subscription writes (design 04 §4, decisions D58, D133, D140). */
class SinkSubscriptionTest {
    data class SetPrice(val amount: BigDecimal)

    /** Revision 2: revision 1 was `{"price": …}`, stored as `shop.order.PriceSet`. */
    data class Priced(val amount: BigDecimal, val currency: String)

    class PricedOrder {
        var amount: BigDecimal = BigDecimal.ZERO
        var currency: String = ""
    }

    private val type = AggregateType("shop", "order")
    private val ref = type.ref("t", "o-1")
    private val model: AggregateModel<PricedOrder> = aggregate<PricedOrder>("shop", "order") {
        initial { PricedOrder() }
        decide<SetPrice>(Creation.ALLOWED) { _, body -> Decision.events(Priced(body.amount, "EUR")) }
        evolve<Priced>(revision = 2) {
            amount = it.amount
            currency = it.currency
        }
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
    private val executor = Executor(kernel, views = views)
    private val written = CopyOnWriteArrayList<StateEventRecord>()
    private val commands = AtomicInteger()

    private fun sink(
        includeState: Boolean = true,
        masks: RecordMasks? = null,
        everyCommit: Boolean = false,
        published: Boolean = false,
    ) = SinkSubscription(
        NAME,
        type,
        { written += it },
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        includeState,
        masks,
        everyCommit = everyCommit,
        published = published,
    )

    private suspend fun commit(
        body: Any,
        scope: Scope = Scope.NONE,
        headers: Map<String, String> = emptyMap(),
    ): EventStreamRecord {
        val id = commands.incrementAndGet()
        val command = Command("c-$id", "r-$id", ref, body, scope = scope, headers = headers)
        return (executor.execute(model, command) as CommandOutcome.Committed).stream
    }

    private suspend fun handle(sink: SinkSubscription, stream: EventStreamRecord, transport: Transport? = null) {
        val position = log.positionOf(stream.ref, stream.version)
        sink.subscription.handle(sink.subscription.decoder.decode(stream, position, transport))
    }

    private fun tree(json: String) = WowJson.mapper.readTree(json)

    /** The event as it was committed, and the state's fingerprint with the field a newer node's event holds and it lacks. */
    @Test
    fun `a state computed without a field of its events should be published saying so`(): Unit = runBlocking {
        val body = """{"amount":2.50,"currency":"EUR","discount":1}"""
        val stream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c",
            requestId = "r",
            commandType = "shop.order.SetPrice",
            commitTime = 1,
            events = listOf(EventRecord("shop.order.Priced", 2, body)),
            scope = Scope.NONE,
        )
        log.append(stream)
        handle(sink(), stream)
        val record = written.single()
        record.events.single().body.assert().isEqualTo(tree(body))
        record.state!!.schemaFingerprint.assert()
            .isEqualTo("${codec.stateSchemaFingerprint(model)} without Priced:${Priced::class.java.name}.discount")
        record.state!!.state.assert().isEqualTo(tree("""{"amount":2.50,"currency":"EUR"}"""))
    }

    /**
     * D485 ④: a record the transport sink publishes on the state topic, to other contexts, leaves out the client's
     * address and `User-Agent`, personal data the log of the service the request reached keeps; the application and the
     * host's request facts go on. A store's sink, the service's own, keeps the log's headers.
     */
    @Test
    fun `a published record should leave out the client's address and User-Agent, and a store's keep them`(): Unit =
        runBlocking {
            val facts = mapOf(
                RequestFacts.APP_ID to "console",
                RequestFacts.REMOTE_IP to "203.0.113.7",
                RequestFacts.USER_AGENT to "curl/8.9",
                "X-Region" to "eu",
            )
            val stream = commit(SetPrice(BigDecimal("2.50")), headers = facts)
            stream.headers.assert().containsAllEntriesOf(facts)
            handle(sink(everyCommit = true, published = true), stream)
            written.single().headers.let { headers ->
                headers.keys.assert().doesNotContain(RequestFacts.REMOTE_IP, RequestFacts.USER_AGENT)
                headers.assert().isEqualTo(stream.headers - RequestFacts.REMOTE_IP - RequestFacts.USER_AGENT)
                    .containsEntry(RequestFacts.APP_ID, "console").containsEntry("X-Region", "eu")
            }
            written.clear()
            handle(sink(), stream)
            written.single().headers.assert().isEqualTo(stream.headers)
        }

    @Test
    fun `a commit should be written with its facts, current events and the state after it`(): Unit = runBlocking {
        val sink = sink()
        val stream = commit(SetPrice(BigDecimal("2.50")), Scope(ownerId = "alice"))
        handle(sink, stream)
        val record = written.single()
        record.id.assert().isEqualTo("shop.order/t/o-1@1")
        record.commandId.assert().isEqualTo(stream.commandId)
        record.requestId.assert().isEqualTo(stream.requestId)
        record.commandType.assert().isEqualTo("shop.order.SetPrice")
        record.commitTime.assert().isEqualTo(stream.commitTime)
        record.scope.assert().isEqualTo(Scope(ownerId = "alice"))
        record.events.single().name.assert().isEqualTo("shop.order.Priced")
        record.events.single().revision.assert().isEqualTo(2)
        record.events.single().body.assert().isEqualTo(tree("""{"amount":2.50,"currency":"EUR"}"""))
        record.state!!.version.assert().isEqualTo(1)
        record.state!!.schemaFingerprint.assert().isEqualTo(codec.stateSchemaFingerprint(model))
        record.state!!.state.assert().isEqualTo(tree("""{"amount":2.50,"currency":"EUR"}"""))
        record.deleted.assert().isFalse()
        record.transport.assert().isNull()
        sink.toString().assert().isEqualTo("SinkSubscription($NAME)")
    }

    @Test
    fun `the payloads and the state should go as the codec's text, parsed only when read`(): Unit = runBlocking {
        val sink = sink()
        val stream = commit(SetPrice(BigDecimal("2.50")))
        val entry = sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
        val record = checkNotNull(sink.recordOf(entry))
        record.events.single().bodyText.assert().isEqualTo(stream.events.single().body)
        record.state!!.stateText.assert().isEqualTo(entry.state().state)
        record.events.single().body.assert().isEqualTo(tree("""{"amount":2.50,"currency":"EUR"}"""))
    }

    @Test
    fun `an imported commit's payloads should be parsed, so one that is not JSON fails its entry`(): Unit =
        runBlocking {
            val sink = sink()
            val stream = commit(SetPrice(BigDecimal("2.50")))
            val entry = sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
                .copy(imported = true)
            val record = checkNotNull(sink.recordOf(entry))
            record.events.single().bodyText.assert().isNull()
            record.events.single().body.assert().isEqualTo(tree("""{"amount":2.50,"currency":"EUR"}"""))
            // The state is the view's, the codec's own text, whatever the commit's origin.
            record.state!!.stateText.assert().isNotNull()
            val broken = entry.copy(
                stream = stream.copyWith(events = listOf(EventRecord("shop.order.Priced", 2, """{"amount":"""))),
            )
            runCatching { sink.recordOf(broken) }.exceptionOrNull().assert().isInstanceOf(JacksonException::class.java)
        }

    @Test
    fun `a masked state and event body should be written masked, parsed for it, the rest of each as committed`(): Unit =
        runBlocking {
            val masks = FieldMasks("currency", setOf("shop.order.Priced"))
            val sink = sink(masks = RecordMasks(masks, type, revealsDisplay = true))
            val stream = commit(SetPrice(BigDecimal("2.50")))
            val entry = sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
            val record = checkNotNull(sink.recordOf(entry))
            record.state!!.stateText.assert().isNull()
            record.state!!.state.assert().isEqualTo(tree("""{"amount":2.50,"currency":"***"}"""))
            record.state!!.schemaFingerprint.assert().isEqualTo(codec.stateSchemaFingerprint(model))
            record.events.single().bodyText.assert().isNull()
            record.events.single().body.assert().isEqualTo(tree("""{"amount":2.50,"currency":"***"}"""))
            // An imported commit's payload, parsed anyway, is masked as well.
            val imported = checkNotNull(sink.recordOf(entry.copy(imported = true)))
            imported.events.single().body.assert().isEqualTo(tree("""{"amount":2.50,"currency":"***"}"""))
            // The state's mask is taken once, with the sink; an event's on its first record.
            masks.asked.assert().containsExactly(
                "state shop.order revealsDisplay=true",
                "event shop.order shop.order.Priced revealsDisplay=true",
            )
        }

    @Test
    fun `a type whose masks mask nothing should go as the codec's text, its masks asked once`(): Unit = runBlocking {
        val masks = FieldMasks("currency", emptySet(), masksStates = false)
        val sink = sink(masks = RecordMasks(masks, type, revealsDisplay = true))
        repeat(2) {
            val stream = commit(SetPrice(BigDecimal("2.50")))
            val entry = sink.subscription.decoder.decode(stream, log.positionOf(stream.ref, stream.version), null)
            val record = checkNotNull(sink.recordOf(entry))
            record.events.single().bodyText.assert().isEqualTo(stream.events.single().body)
            record.state!!.stateText.assert().isEqualTo(entry.state().state)
        }
        masks.asked.assert().containsExactly(
            "state shop.order revealsDisplay=true",
            "event shop.order shop.order.Priced revealsDisplay=true",
        )
    }

    @Test
    fun `an event of an older revision under a former name should be written upgraded`(): Unit = runBlocking {
        val stream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.order.SetPrice",
            commitTime = 7L,
            events = listOf(EventRecord("shop.order.PriceSet", 1, """{"price":3.10}""")),
            scope = Scope.NONE,
            causation = Causation("root", "shop.cart/t/alice@2"),
            headers = mapOf("app" to "web"),
        )
        log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        handle(sink(), log.read(ref).first())
        val record = written.single()
        record.events.single().name.assert().isEqualTo("shop.order.Priced")
        record.events.single().revision.assert().isEqualTo(2)
        record.events.single().body.assert().isEqualTo(tree("""{"amount":3.10,"currency":"EUR"}"""))
        // No view was taken: the state is the log replayed.
        record.state!!.state.assert().isEqualTo(tree("""{"amount":3.10,"currency":"EUR"}"""))
        record.causation.assert().isEqualTo(Causation("root", "shop.cart/t/alice@2"))
        record.headers.assert().isEqualTo(mapOf("app" to "web"))
    }

    @Test
    fun `a retired event should be left out, and a stream of only retired events not written`(): Unit = runBlocking {
        val discounted = EventRecord(DISCOUNTED, 1, """{"percent":10}""")
        fun stream(version: Int, vararg events: EventRecord) = EventStreamRecord(
            ref = ref,
            version = version,
            commandId = "c-$version",
            requestId = "r-$version",
            commandType = "shop.order.SetPrice",
            commitTime = version.toLong(),
            events = events.toList(),
            scope = Scope.NONE,
            appendId = "append-$version",
        )
        val priced = EventRecord("shop.order.Priced", 2, """{"amount":1.20,"currency":"EUR"}""")
        log.append(stream(1, discounted, priced)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream(2, discounted)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val sink = sink()
        log.read(ref).collect { handle(sink, it) }
        // Decision D219: version 1 without its retired event; version 2, all retired, is passed over.
        val record = written.single()
        record.version.assert().isEqualTo(1)
        record.events.map { it.name }.assert().containsExactly("shop.order.Priced")
        record.state!!.state.assert().isEqualTo(tree("""{"amount":1.20,"currency":"EUR"}"""))
    }

    @Test
    fun `a published event after a retired earlier event should carry its stored index on the wire`(): Unit =
        runBlocking {
            val discounted = EventRecord(DISCOUNTED, 1, """{"percent":10}""")
            val priced = EventRecord("shop.order.Priced", 2, """{"amount":1.20,"currency":"EUR"}""")
            val stream = EventStreamRecord(
                ref = ref,
                version = 1,
                commandId = "c-1",
                requestId = "r-1",
                commandType = "shop.order.SetPrice",
                commitTime = 1L,
                events = listOf(discounted, priced),
                scope = Scope.NONE,
            )
            log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            handle(sink(everyCommit = true, published = true), stream)
            val wire = tree(String(EnvelopeCodec.placed(written.single(), 1).value))["payload"]["events"][0]
            wire["index"]?.intValue().assert().isEqualTo(1)
        }

    @Test
    fun `a sink of every commit should write a stream of only retired events as a record that holds none`(): Unit =
        runBlocking {
            val discounted = EventRecord(DISCOUNTED, 1, """{"percent":10}""")
            val priced = EventRecord("shop.order.Priced", 2, """{"amount":1.20,"currency":"EUR"}""")
            listOf(listOf(discounted, priced), listOf(discounted)).forEachIndexed { index, events ->
                val version = index + 1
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
            }
            val sink = sink(everyCommit = true)
            log.read(ref).collect { handle(sink, it) }
            // The transport sink's: version 2 is published too, so the aggregate's versions on its topic are contiguous.
            written.map { it.version }.assert().containsExactly(1, 2)
            written[1].events.assert().isEmpty()
            written[1].state!!.version.assert().isEqualTo(2)
        }

    @Test
    fun `a sink of every commit should take a stream that only changes schedules, which a store's sink passes over`() {
        val scheduled = EventStreamRecord(
            ref = ref,
            version = 2,
            commandId = "c-2",
            requestId = "r-2",
            commandType = "wow.schedule.SetSchedule",
            commitTime = 2L,
            events = Schedules.EVENTS.keys.take(1).map { EventRecord(it, 1, "{}") },
            scope = Scope.NONE,
        )
        sink(everyCommit = true).subscription.takes(scheduled).assert().isTrue()
        sink().subscription.takes(scheduled).assert().isFalse()
    }

    @Test
    fun `a stored TagsApplied of the tags Wow no longer has should be left out as a retired event`(): Unit =
        runBlocking {
            val tagsApplied = EventRecord("wow.lifecycle.TagsApplied", 1, """{"tags":{"region":["eu"]}}""")
            fun stream(version: Int, vararg events: EventRecord) = EventStreamRecord(
                ref = ref,
                version = version,
                commandId = "c-$version",
                requestId = "r-$version",
                commandType = "shop.order.SetPrice",
                commitTime = version.toLong(),
                events = events.toList(),
                scope = Scope.NONE,
                appendId = "append-$version",
            )
            val priced = EventRecord("shop.order.Priced", 2, """{"amount":1.20,"currency":"EUR"}""")
            log.append(stream(1, priced, tagsApplied)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.append(stream(2, tagsApplied)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val sink = sink()
            log.read(ref).collect { handle(sink, it) }
            val record = written.single()
            record.version.assert().isEqualTo(1)
            record.events.map { it.name }.assert().containsExactly("shop.order.Priced")
        }

    @Test
    fun `a stream published without its state should still carry the deleted mark`(): Unit = runBlocking {
        val sink = sink(includeState = false)
        handle(sink, commit(SetPrice(BigDecimal.ONE)))
        handle(sink, commit(DeleteAggregate()))
        written.map { it.state }.assert().containsOnlyNulls()
        written.map { it.version }.assert().containsExactly(1, 2)
        written[0].deleted.assert().isFalse()
        written[1].deleted.assert().isTrue()
        written[1].events.single().name.assert().isEqualTo("wow.lifecycle.AggregateDeleted")
    }

    @Test
    fun `the wait context and the trace should go with the record`(): Unit = runBlocking {
        val sink = sink()
        val wait = WaitContext("w", Origin("shop", "n-1"), listOf(Hop.handled("OrderView.onEvent")), 9L)
        handle(sink, commit(SetPrice(BigDecimal.ONE)), Transport(wait, mapOf("traceparent" to "t")))
        handle(sink, commit(SetPrice(BigDecimal.TEN)), Transport())
        written[0].transport.assert().isEqualTo(Transport(wait, trace = mapOf("traceparent" to "t")))
        written[1].transport.assert().isNull()
    }

    @Test
    fun `an observed sink should write the trace of its own handling instead of the entry's`(): Unit = runBlocking {
        val sink = sink()
        val wait = WaitContext("w", Origin("shop", "n-1"), listOf(Hop.handled("OrderView.onEvent")), 9L)
        withContext(TestTrace("sink")) {
            handle(sink, commit(SetPrice(BigDecimal.ONE)), Transport(wait, trace = mapOf("traceparent" to "t")))
            handle(sink, commit(SetPrice(BigDecimal.TEN)))
        }
        written[0].transport.assert().isEqualTo(Transport(wait, trace = mapOf("traceparent" to "sink")))
        written[1].transport.assert().isEqualTo(Transport(trace = mapOf("traceparent" to "sink")))
    }

    @Test
    fun `a sink that takes one record a call should be handed its entries one by one`() {
        val sink = sink()
        sink.subscription.maxRun.assert().isEqualTo(1)
        sink.subscription.runHandler.assert().isNull()
        sink.subscription.kind.assert().isEqualTo(FunctionKind.SYSTEM)
        Batching().subscription().kind.assert().isEqualTo(FunctionKind.SYSTEM)
    }

    /** A sink that takes [MAX_BATCH] records a write, records each write by version and refuses [refusing]. */
    private inner class Batching(val refusing: Set<Int> = emptySet()) : Sink {
        val writes = CopyOnWriteArrayList<List<Int>>()
        override val maxBatch: Int = MAX_BATCH

        override suspend fun write(records: List<StateEventRecord>) {
            writes += records.map { it.version }
            records.firstOrNull { it.version in refusing }?.let { throw IllegalArgumentException("v${it.version}") }
        }

        fun subscription() =
            SinkSubscription(
                NAME,
                type,
                this,
                SharedStateReader(NAME, listOf(model), kernel, codec, views),
                masks = null,
            ).subscription
    }

    /**
     * Versions 1 and 3 price the order; version 2 holds a retired event only, so it has no record, unless [second]
     * gives its events.
     */
    private suspend fun runOf(
        subscription: Subscription,
        second: List<EventRecord>? = null,
        aggregate: AggregateRef = ref,
        partition: Int? = null,
    ): List<RunEntry> {
        val discounted = EventRecord(DISCOUNTED, 1, """{"percent":10}""")
        val priced = EventRecord("shop.order.Priced", 2, """{"amount":1.20,"currency":"EUR"}""")
        listOf(listOf(priced), second ?: listOf(discounted), listOf(priced)).forEachIndexed { index, events ->
            val version = index + 1
            val stream = EventStreamRecord(
                ref = aggregate,
                version = version,
                commandId = "c-${aggregate.id}-$version",
                requestId = "r-${aggregate.id}-$version",
                commandType = "shop.order.SetPrice",
                commitTime = version.toLong(),
                events = events,
                scope = Scope.NONE,
            )
            log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        return log.read(aggregate).toList().map { stream ->
            val position = log.positionOf(stream.ref, stream.version)
                ?.let { if (partition == null) it else LogPosition(partition, it.sequence) }
            RunEntry(subscription.decoder.decode(stream, position, null), EmptyCoroutineContext)
        }
    }

    @Test
    fun `a batching sink's run should be one write of its records, an entry without one done with them`(): Unit =
        runBlocking {
            val sink = Batching()
            val subscription = sink.subscription()
            subscription.maxRun.assert().isEqualTo(MAX_BATCH)
            val handled = subscription.runHandler!!(runOf(subscription))
            handled.done.assert().isEqualTo(3)
            handled.failure.assert().isNull()
            sink.writes.assert().containsExactly(listOf(1, 3))
        }

    @Test
    fun `a refused record should answer the entries before its own, and its failure`(): Unit = runBlocking {
        val sink = Batching(refusing = setOf(3))
        val subscription = sink.subscription()
        val handled = subscription.runHandler!!(runOf(subscription))
        // Version 1 written, version 2 without a record: the third entry, version 3's, failed.
        handled.done.assert().isEqualTo(2)
        handled.failure!!.message.assert().isEqualTo("v3")
        sink.writes.assert().containsExactly(listOf(1, 3), listOf(1), listOf(3))
    }

    @Test
    fun `an entry whose record cannot be built fails there, after the records before it are written`(): Unit =
        runBlocking {
            val sink = Batching()
            val subscription = sink.subscription()
            // The second entry's record cannot be built: its event is of a name the model does not know.
            val run = runOf(subscription, second = listOf(EventRecord("shop.order.Unknown", 1, "{}")))
            val handled = subscription.runHandler!!(run)
            handled.done.assert().isEqualTo(1)
            handled.failure.assert().isNotNull()
            sink.writes.assert().containsExactly(listOf(1))
        }

    @Test
    fun `a fatal error of the sink is thrown by the run, not answered`(): Unit = runBlocking {
        val sink = object : Sink {
            override val maxBatch: Int = MAX_BATCH

            override suspend fun write(records: List<StateEventRecord>): Unit = throw OutOfMemoryError("test")
        }
        val reader = SharedStateReader(NAME, listOf(model), kernel, codec, views)
        val subscription = SinkSubscription(NAME, type, sink, reader, masks = null).subscription
        assertThrows<OutOfMemoryError> { runBlocking { subscription.runHandler!!(runOf(subscription)) } }
    }

    @Test
    fun `runs of different partitions ready together should go in one write`(): Unit = runBlocking {
        val sink = Batching()
        val subscription = sink.subscription()
        val runs = listOf(
            runOf(subscription, aggregate = type.ref("t", "o-1"), partition = 0),
            runOf(subscription, aggregate = type.ref("t", "o-2"), partition = 3),
            runOf(subscription, aggregate = type.ref("t", "o-3"), partition = 1),
        )
        // Ready in the same instant: the first leads, and the others, of other partitions, join its write.
        val handled = runs.map { async { subscription.runHandler!!(it) } }.awaitAll()
        handled.map { it.done }.assert().containsExactly(3, 3, 3)
        sink.writes.map { it.size }.assert().containsExactly(6)
    }

    /** A batching sink paced to one write every [interval]. */
    private class Paced(override val maxBatch: Int, override val minWriteInterval: Duration) : Sink {
        override suspend fun write(records: List<StateEventRecord>) = Unit

        override fun toString(): String = "Paced(wow.test.sink.interval=$minWriteInterval)"
    }

    @Test
    fun `a paced sink paces its subscription's runs, and one that takes a record a write is refused`() {
        val reader = SharedStateReader(NAME, listOf(model), kernel, codec, views)
        val subscription = SinkSubscription(NAME, type, Paced(MAX_BATCH, 1.seconds), reader, masks = null).subscription
        subscription.minRunInterval.assert().isEqualTo(1.seconds)
        subscription.paced.assert().isEqualTo("Paced(wow.test.sink.interval=1s)")
        val refused = assertThrows<IllegalArgumentException> {
            SinkSubscription(NAME, type, Paced(1, 1.seconds), reader, masks = null)
        }
        refused.message.assert().contains("only a batching sink (maxBatch above 1) is paced")
    }

    @Test
    fun `a node refuses a paced sink whose interval is more than half its handler timeout, naming both settings`() {
        val reader = SharedStateReader(NAME, listOf(model), kernel, codec, views)
        val subscription = SinkSubscription(NAME, type, Paced(MAX_BATCH, 1.seconds), reader, masks = null).subscription
        fun runtime(timeout: Duration) = SubscriptionRuntime(
            testGroup("shop"),
            InMemoryEventLog(1),
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            listOf(subscription),
            SubscriptionOptions(retry = RetryPolicy(timeout = timeout)),
        )
        val refused = assertThrows<IllegalArgumentException> { runtime(1.5.seconds) }
        refused.message.assert().contains("Paced(wow.test.sink.interval=1s)")
        refused.message.assert().contains("handler timeout of 1.5s")
        refused.message.assert().contains("wow.subscription.retry.timeout")
        // Half the timeout, and no timeout at all, take it.
        runtime(2.seconds).group.assert().isEqualTo(testGroup("shop"))
        runtime(Duration.INFINITE).group.assert().isEqualTo(testGroup("shop"))
    }

    @Test
    fun `a sink should read the shared states under its own name`() {
        assertThrows<IllegalArgumentException> {
            SinkSubscription(
                NAME,
                type,
                {},
                SharedStateReader("other", listOf(model), kernel, codec, views),
                masks = null,
            )
        }
    }

    @Test
    fun `published headers without client facts and clean transport are kept without copying`(): Unit = runBlocking {
        val sink = sink(published = true)
        val headers = mapOf(me.ahoo.wow.api.decide.RequestFacts.APP_ID to "web")
        val command = Command("c-h", "r-h", ref, SetPrice(BigDecimal.ONE), headers = headers)
        val stream = (executor.execute(model, command) as CommandOutcome.Committed).stream
        val cleanTransport = Transport(trace = mapOf("traceparent" to "tp-1"))
        handle(sink, stream, cleanTransport)
        val record = written.single()
        record.headers.assert().isEqualTo(headers)
        (record.transport === cleanTransport).assert().isTrue()
    }

    @Test
    fun `a TopicSink subscription uses default maxBatch 512 and runs up to writesInFlight concurrent sends`(): Unit =
        runBlocking {
            val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
            val sent = CopyOnWriteArrayList<List<TopicMessage>>()
            val producer = object : TopicProducer {
                override suspend fun send(topic: String, messages: List<TopicMessage>) {
                    val gate = CompletableDeferred<Unit>()
                    gates += gate
                    sent += messages
                    gate.await()
                }
            }
            val topicSink = TopicSink(producer, "shop.order.state", partitions = 4)
            topicSink.maxBatch.assert().isEqualTo(512)
            topicSink.writesInFlight.assert().isEqualTo(4)
            topicSink.catchUpWritesInFlight.assert().isEqualTo(8)

            val reader = SharedStateReader(NAME, listOf(model), kernel, codec, views)
            val subscription = SinkSubscription(NAME, type, topicSink, reader, masks = null).subscription
            subscription.maxRun.assert().isEqualTo(512)

            // Four independent aggregate runs start 4 concurrent broker sends (writesInFlight = 4).
            val runs = (1..5).map { i -> runOf(subscription, aggregate = type.ref("t", "topic-$i"), partition = i % 4) }
            val inFlight = (0 until 4).map { i ->
                async { subscription.runHandler!!(runs[i]) }.also {
                    eventually { sent.size == i + 1 }
                }
            }
            // Fifth run queues until one of the 4 concurrent sends completes.
            val fifth = async { subscription.runHandler!!(runs[4]) }
            yield()
            sent.size.assert().isEqualTo(4)

            gates.forEach { it.complete(Unit) }
            // Release any subsequent send gate for the 5th run as soon as it enters.
            eventually { gates.size == 5 }
            gates[4].complete(Unit)

            (inFlight + fifth).awaitAll().forEach {
                it.done.assert().isEqualTo(3)
                it.failure.assert().isNull()
            }
            sent.sumOf { it.size }.assert().isEqualTo(10)
        }

    @Test
    fun `sink-owned refusal backoff bounds probes across batched and lone retries and resumes batched writes on recovery`(): Unit =
        runBlocking {
            val probes = AtomicInteger(0)
            val batchSizes = CopyOnWriteArrayList<Int>()
            val now = AtomicInteger(0)
            val refused = AtomicBoolean(true)
            val lock = Any()
            var refusedUntil = -1
            var lastRefusal: SinkRefusedException? = null
            val gate = CompletableDeferred<Unit>()
            val batchingSink = object : Sink {
                override val maxBatch: Int = MAX_BATCH
                override suspend fun write(records: List<StateEventRecord>) {
                    val active = synchronized(lock) {
                        if (now.get() < refusedUntil) lastRefusal else null
                    }
                    active?.let { throw it }
                    if (refused.get()) {
                        val failure = synchronized(lock) {
                            if (now.get() < refusedUntil) {
                                lastRefusal!!
                            } else {
                                probes.incrementAndGet()
                                SinkRefusedException("tables missing").also {
                                    lastRefusal = it
                                    refusedUntil = now.get() + 1_000
                                }
                            }
                        }
                        throw failure
                    }
                    synchronized(lock) {
                        refusedUntil = -1
                        lastRefusal = null
                    }
                    if (!gate.isCompleted) gate.await()
                    batchSizes += records.size
                    written += records
                }
            }
            val reader = SharedStateReader(NAME, listOf(model), kernel, codec, views)
            val subscription = SinkSubscription(NAME, type, batchingSink, reader, masks = null).subscription

            // 1. Batched failure across 3 aggregate runs + subsequent lone handler retries (as LaneRuns.handleAlone runs)
            //    probe the destination only once within the refusal window.
            val runs = (1..3).map { i -> runOf(subscription, aggregate = type.ref("t", "refused-$i")) }
            runs.map { run -> async { subscription.runHandler!!(run) } }.awaitAll().forEach {
                it.done.assert().isEqualTo(0)
                it.failure.assert().isInstanceOf(SinkRefusedException::class.java)
            }
            runs.forEach { run ->
                assertThrows<SinkRefusedException> { subscription.handle(run.first().entry) }
            }
            probes.get().assert().isEqualTo(1)

            // 2. Once repaired and past the backoff window, a lone retry succeeds and clears refusal,
            //    and subsequent runs immediately resume batched writes together (no single-row storm).
            refused.set(false)
            now.addAndGet(1_000)
            gate.complete(Unit)
            subscription.handle(runs[0].first().entry)
            batchSizes.assert().containsExactly(1)

            val freshRuns = (1..3).map { i -> runOf(subscription, aggregate = type.ref("t", "recovered-$i")) }
            freshRuns.map { run -> async { subscription.runHandler!!(run) } }.awaitAll().forEach {
                it.done.assert().isEqualTo(3)
                it.failure.assert().isNull()
            }
            // Multiple runs combined into a single batched write > 1 immediately after recovery.
            batchSizes.drop(1).any { it > 1 }.assert().isTrue()
        }

    private companion object {
        const val NAME = "wow.transport-sink.order"
        const val DISCOUNTED = "shop.order.Discounted"
        const val MAX_BATCH = 8
    }
}
