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
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.state.SerializedState
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.read.StateMasks
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies that [SinkSubscription] runs every mask there is, wherever a value came from (`#7827`):
 * - a state and an event's body are masked alike whether this node committed them, rebuilt them, upgraded them, or read
 *   them from the log, from an import or from a view;
 * - one its mask changed nothing of is written as the codec's text, its bytes kept, but for an imported commit's body,
 *   which is written from the tree it was parsed to.
 */
class SinkMaskFastPathTest {
    data class Deposit(val amount: Long)

    data class DoubleDeposit(val first: Long, val second: Long)

    data class Deposited(val amount: Long)

    class AccountState {
        var balance: Long = 0
    }

    /** [StateMasks] that count their calls and strip any property named `"secret"`; null when there was none. */
    private class CountingMasks : StateMasks {
        val stateMaskCalls = AtomicInteger()
        val eventMaskCalls = AtomicInteger()

        private fun stripSecret(node: JsonNode): JsonNode? {
            val obj = node as? ObjectNode ?: return null
            return if (obj.remove("secret") != null) obj else null
        }

        override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): (JsonNode) -> JsonNode? = { node ->
            stateMaskCalls.incrementAndGet()
            stripSecret(node)
        }

        override fun eventMaskOf(type: AggregateType, event: String, revealsDisplay: Boolean): (JsonNode) -> JsonNode? =
            { node ->
                eventMaskCalls.incrementAndGet()
                stripSecret(node)
            }

        fun assertCalls(state: Int, event: Int) {
            stateMaskCalls.get().assert().describedAs("state mask calls").isEqualTo(state)
            eventMaskCalls.get().assert().describedAs("event mask calls").isEqualTo(event)
        }
    }

    private val type = AggregateType("bank", "account")
    private val model: AggregateModel<AccountState> = aggregate<AccountState>("bank", "account") {
        initial { AccountState() }
        decide<Deposit>(Creation.ALLOWED) { _, body -> Decision.events(Deposited(body.amount)) }
        decide<DoubleDeposit>(Creation.ALLOWED) { _, body ->
            Decision.events(Deposited(body.first), Deposited(body.second))
        }
        evolve<Deposited>(revision = 2) { balance += it.amount }
        upgrade<Deposited>(1) { node ->
            (node as ObjectNode).deepCopy().also {
                it.set("amount", node["amt"])
                it.remove("amt")
            }
        }
        alias<Deposited>("bank.account.AmtDeposited")
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog(1)
    private val kernel = Kernel(log, codec = codec)
    private val views = SharedStates(codec, mapOf(NAME to setOf(type)))
    private val executor = Executor(kernel, views = views)
    private val masks = CountingMasks()

    private fun sink(masks: StateMasks = this.masks): SinkSubscription = SinkSubscription(
        NAME,
        type,
        { },
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        masks = RecordMasks(masks, type, revealsDisplay = false),
    )

    @Test
    fun `a live commit's state and events should be masked, and keep their text when nothing changed`(): Unit =
        runBlocking {
            val sink = sink()
            val ref = type.ref("t", "a-1")
            val committed = executor.execute(
                model,
                Command("c-1", "r-1", ref, Deposit(100L))
            ) as CommandOutcome.Committed
            val stream = committed.stream

            // Live entry with exact stream reference (InMemoryEventLog path).
            val entry = sink.subscription.decoder.decode(stream, log.positionOf(ref, 1), null)
            val record = checkNotNull(sink.recordOf(entry))
            record.state!!.stateText.assert().isEqualTo("""{"balance":100}""")
            record.events.single().bodyText.assert().isEqualTo("""{"amount":100}""")
            masks.assertCalls(state = 1, event = 1)

            // Multi-event commit and fresh EventRecord copies (what PostgresEventLog.tail reads).
            val multi = executor.execute(
                model,
                Command("c-2", "r-2", ref, DoubleDeposit(10L, 20L))
            ) as CommandOutcome.Committed
            val copiedStream = multi.stream.copyWith(
                events = multi.stream.events.map { EventRecord(it.name, it.revision, it.body) },
            )
            val multiEntry = sink.subscription.decoder.decode(copiedStream, log.positionOf(ref, 2), null)
            val multiRecord = checkNotNull(sink.recordOf(multiEntry))
            multiRecord.events.map { it.bodyText }.assert().containsExactly("""{"amount":10}""", """{"amount":20}""")
            masks.assertCalls(state = 2, event = 3)
        }

    @Test
    fun `a commit recorded without a prior expect should be masked too`(): Unit = runBlocking {
        val sink = sink()
        val ref = type.ref("t", "a-direct")
        val committed = kernel.execute(model, Command("c-1", "r-1", ref, Deposit(50L))) as CommandOutcome.Committed
        views.recordCommitted(model, committed, expectedOnly = false)

        val entry = sink.subscription.decoder.decode(committed.stream, log.positionOf(ref, 1), null)
        val record = checkNotNull(sink.recordOf(entry))
        record.state!!.stateText.assert().isEqualTo("""{"balance":50}""")
        record.events.single().bodyText.assert().isEqualTo("""{"amount":50}""")
        masks.assertCalls(state = 1, event = 1)
    }

    @Test
    fun `a replayed log entry from another node should lose its undeclared secret, its state masked too`(): Unit =
        runBlocking {
            val sink = sink()
            val ref = type.ref("t", "a-remote")
            // Simulates a newer node (rolling upgrade) writing an additive undeclared field to the log.
            val remoteStream = EventStreamRecord(
                ref = ref,
                version = 1,
                commandId = "c-remote",
                requestId = "r-remote",
                commandType = "bank.account.Deposit",
                commitTime = 10L,
                events = listOf(EventRecord("bank.account.Deposited", 2, """{"amount":42,"secret":"top-secret"}""")),
                scope = Scope.NONE,
            )
            log.append(remoteStream).assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val entry = sink.subscription.decoder.decode(remoteStream, log.positionOf(ref, 1), null)
            val record = checkNotNull(sink.recordOf(entry))
            // The state was rebuilt and encoded by this node's codec from AccountState: masked, and nothing to strip.
            record.state!!.stateText.assert().isEqualTo("""{"balance":42}""")
            // The event's body came from the log: its mask stripped "secret".
            record.events.single().body.assert().isEqualTo(WowJson.mapper.readTree("""{"amount":42}"""))
            masks.assertCalls(state = 1, event = 1)
        }

    @Test
    fun `an upgraded event should be masked after the local codec encoded it again`(): Unit = runBlocking {
        val sink = sink()
        val ref = type.ref("t", "a-upgrade")
        val legacyStream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c-legacy",
            requestId = "r-legacy",
            commandType = "bank.account.Deposit",
            commitTime = 11L,
            events = listOf(EventRecord("bank.account.AmtDeposited", 1, """{"amt":77,"secret":"ignored"}""")),
            scope = Scope.NONE,
        )
        log.append(legacyStream).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val entry = sink.subscription.decoder.decode(legacyStream, log.positionOf(ref, 1), null)
        val record = checkNotNull(sink.recordOf(entry))
        record.events.single().bodyText.assert().isEqualTo("""{"amount":77}""")
        masks.assertCalls(state = 1, event = 1)
    }

    @Test
    fun `imported commits and tampered local events should be masked`(): Unit = runBlocking {
        val sink = sink()
        val ref = type.ref("t", "a-sec")
        val committed = executor.execute(model, Command("c-1", "r-1", ref, Deposit(10L))) as CommandOutcome.Committed
        val stream = committed.stream
        val entry = sink.subscription.decoder.decode(stream, log.positionOf(ref, 1), null)

        // 1. An imported commit is parsed and masked, and written from its tree though the mask changed nothing.
        val importedRecord = checkNotNull(sink.recordOf(entry.copy(imported = true)))
        importedRecord.events.single().bodyText.assert().isNull()
        importedRecord.events.single().body.assert().isEqualTo(WowJson.mapper.readTree("""{"amount":10}"""))
        masks.eventMaskCalls.get().assert().isEqualTo(1)

        // 2. Events that differ from those this node committed (body, size, revision) are masked as they are read.
        val tamperedBody = entry.copy(
            stream = stream.copyWith(
                events = listOf(EventRecord("bank.account.Deposited", 2, """{"amount":10,"secret":"leak"}""")),
            ),
        )
        checkNotNull(sink.recordOf(tamperedBody)).events.single().body
            .assert().isEqualTo(WowJson.mapper.readTree("""{"amount":10}"""))
        masks.eventMaskCalls.get().assert().isEqualTo(2)

        val importedSecret = checkNotNull(sink.recordOf(tamperedBody.copy(imported = true)))
        importedSecret.events.single().body.assert().isEqualTo(WowJson.mapper.readTree("""{"amount":10}"""))
        masks.eventMaskCalls.get().assert().isEqualTo(3)

        val tamperedSize = entry.copy(
            stream = stream.copyWith(
                events = listOf(
                    EventRecord("bank.account.Deposited", 2, """{"amount":10,"secret":"leak"}"""),
                    EventRecord("bank.account.Deposited", 2, """{"amount":10}"""),
                ),
            ),
        )
        checkNotNull(sink.recordOf(tamperedSize)).events.first().body
            .assert().isEqualTo(WowJson.mapper.readTree("""{"amount":10}"""))
        masks.eventMaskCalls.get().assert().isEqualTo(5)

        val tamperedRev = entry.copy(
            stream = stream.copyWith(
                events = listOf(EventRecord("bank.account.Deposited", 1, """{"amt":10}""")),
            ),
        )
        checkNotNull(sink.recordOf(tamperedRev)).events.single().bodyText.assert().isEqualTo("""{"amount":10}""")
        masks.eventMaskCalls.get().assert().isEqualTo(6)
    }

    @Test
    fun `a raw state no codec wrote should lose its secret, and so should its event`(): Unit = runBlocking {
        val sink = sink()
        val rawRef = type.ref("t", "a-raw")
        views.put(rawRef, SerializedState(1, """{"balance":10,"secret":"leak"}"""))
        val rawStream = EventStreamRecord(
            ref = rawRef,
            version = 1,
            commandId = "c-raw",
            requestId = "r-raw",
            commandType = "bank.account.Deposit",
            commitTime = 12L,
            events = listOf(EventRecord("bank.account.Deposited", 2, """{"amount":10,"secret":"leak"}""")),
            scope = Scope.NONE,
        )
        val rawEntry = sink.subscription.decoder.decode(rawStream, null, null)
        val rawRecord = checkNotNull(sink.recordOf(rawEntry))
        rawRecord.state!!.state.assert().isEqualTo(WowJson.mapper.readTree("""{"balance":10}"""))
        rawRecord.events.single().body.assert().isEqualTo(WowJson.mapper.readTree("""{"amount":10}"""))
        masks.assertCalls(state = 1, event = 1)
    }

    @Test
    fun `without a mask for the type a value should be written as its text`(): Unit = runBlocking {
        val none = object : StateMasks {
            override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): ((JsonNode) -> JsonNode?)? = null

            override fun eventMaskOf(
                type: AggregateType,
                event: String,
                revealsDisplay: Boolean,
            ): ((JsonNode) -> JsonNode?)? = null
        }
        val sink = sink(none)
        val ref = type.ref("t", "a-plain")
        val committed = executor.execute(model, Command("c-p", "r-p", ref, Deposit(7L))) as CommandOutcome.Committed

        val entry = sink.subscription.decoder.decode(committed.stream, log.positionOf(ref, 1), null)
        val record = checkNotNull(sink.recordOf(entry))
        record.state!!.stateText.assert().isEqualTo("""{"balance":7}""")
        record.events.single().bodyText.assert().isEqualTo("""{"amount":7}""")
        // An imported body is parsed all the same, so a text that is not JSON is never written into an envelope.
        checkNotNull(sink.recordOf(entry.copy(imported = true))).events.single().bodyText.assert().isNull()
    }

    private companion object {
        const val NAME = "wow.transport-sink.account"
    }
}
