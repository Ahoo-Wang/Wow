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
import me.ahoo.wow.spi.read.CodecConformingMasks
import me.ahoo.wow.spi.read.StateMasks
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies [SinkSubscription]'s zero-tree-parse fast path and `#7827` security invariants:
 * - live locally-committed closed unmasked states and events skip `readTree` + mask invocation completely;
 * - rebuilt states encoded by this node's codec skip the state mask while still running the event mask on DB-loaded
 *   (non-local / rolling-upgrade) event payloads;
 * - upgraded events re-encoded by this node's codec skip the event mask when conforming;
 * - imported commits, tampered streams, raw non-codec `SerializedState`s, non-conforming schemas, and plain
 *   [StateMasks] implementations ALWAYS run the full mask.
 */
class SinkMaskFastPathTest {
    data class Deposit(val amount: Long)

    data class DoubleDeposit(val first: Long, val second: Long)

    data class Deposited(val amount: Long)

    class AccountState {
        var balance: Long = 0
    }

    /**
     * Counting [StateMasks] + [CodecConformingMasks] double that strips any property named `"secret"` whenever the
     * mask lambda is actually invoked, proving both fast-path bypass (0 invocations) and slow-path enforcement.
     */
    private class SpyConformingMasks(
        private val stateConformsResult: Boolean,
        private val eventConformsResult: Boolean,
    ) : StateMasks, CodecConformingMasks {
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

        override fun stateConforms(
            type: AggregateType,
            revealsDisplay: Boolean,
            stateType: Class<*>,
            mapper: JsonMapper,
        ): Boolean = stateConformsResult

        override fun eventConforms(
            type: AggregateType,
            event: String,
            revealsDisplay: Boolean,
            eventType: Class<*>,
            mapper: JsonMapper,
        ): Boolean = eventConformsResult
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

    private fun sink(masks: StateMasks): SinkSubscription = SinkSubscription(
        NAME,
        type,
        { },
        SharedStateReader(NAME, listOf(model), kernel, codec, views),
        masks = RecordMasks(masks, type, revealsDisplay = false),
    )

    @Test
    fun `live committed conforming state and events bypass tree parse and mask invocation completely`(): Unit =
        runBlocking {
            val spy = SpyConformingMasks(stateConformsResult = true, eventConformsResult = true)
            val sink = sink(spy)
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
            spy.stateMaskCalls.get().assert().isEqualTo(0)
            spy.eventMaskCalls.get().assert().isEqualTo(0)

            // Multi-event commit and fresh EventRecord copies (PostgresEventLog.tail path with distinct list/record refs).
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
            spy.stateMaskCalls.get().assert().isEqualTo(0)
            spy.eventMaskCalls.get().assert().isEqualTo(0)
        }

    @Test
    fun `recordCommitted without prior expect still marks local codec provenance`(): Unit = runBlocking {
        val spy = SpyConformingMasks(stateConformsResult = true, eventConformsResult = true)
        val sink = sink(spy)
        val ref = type.ref("t", "a-direct")
        val committed = kernel.execute(model, Command("c-1", "r-1", ref, Deposit(50L))) as CommandOutcome.Committed
        views.recordCommitted(model, committed, expectedOnly = false)

        val entry = sink.subscription.decoder.decode(committed.stream, log.positionOf(ref, 1), null)
        val record = checkNotNull(sink.recordOf(entry))
        record.state!!.stateText.assert().isEqualTo("""{"balance":50}""")
        record.events.single().bodyText.assert().isEqualTo("""{"amount":50}""")
        spy.stateMaskCalls.get().assert().isEqualTo(0)
        spy.eventMaskCalls.get().assert().isEqualTo(0)
    }

    @Test
    fun `replayed log entry from another node still runs event mask and strips undeclared secret while rebuilt state bypasses`():
        Unit = runBlocking {
        val spy = SpyConformingMasks(stateConformsResult = true, eventConformsResult = true)
        val sink = sink(spy)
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
        // State was rebuilt and encoded by THIS node's codec from AccountState -> safe fast path (0 state mask calls).
        record.state!!.stateText.assert().isEqualTo("""{"balance":42}""")
        spy.stateMaskCalls.get().assert().isEqualTo(0)
        // Event body came from the log, NOT this node's local commit -> full mask ran and stripped "secret"!
        spy.eventMaskCalls.get().assert().isEqualTo(1)
        record.events.single().body.assert().isEqualTo(WowJson.mapper.readTree("""{"amount":42}"""))
    }

    @Test
    fun `upgraded event re-encoded by local codec bypasses event mask when conforming`(): Unit = runBlocking {
        val spy = SpyConformingMasks(stateConformsResult = true, eventConformsResult = true)
        val sink = sink(spy)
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
        spy.stateMaskCalls.get().assert().isEqualTo(0)
        spy.eventMaskCalls.get().assert().isEqualTo(0)
    }

    @Test
    fun `imported commits and tampered local events still run event masks`(): Unit = runBlocking {
        val spy = SpyConformingMasks(stateConformsResult = true, eventConformsResult = true)
        val sink = sink(spy)
        val ref = type.ref("t", "a-sec")
        val committed = executor.execute(model, Command("c-1", "r-1", ref, Deposit(10L))) as CommandOutcome.Committed
        val stream = committed.stream
        val entry = sink.subscription.decoder.decode(stream, log.positionOf(ref, 1), null)

        // 1. Imported commit ALWAYS parses and invokes the event mask.
        val importedRecord = checkNotNull(sink.recordOf(entry.copy(imported = true)))
        importedRecord.events.single().bodyText.assert().isNull()
        spy.eventMaskCalls.get().assert().isEqualTo(1)

        // 2. Tampered stream.events (body, size, name, revision mismatches) MUST run mask.
        val tamperedBody = entry.copy(
            stream = stream.copyWith(
                events = listOf(EventRecord("bank.account.Deposited", 2, """{"amount":10,"secret":"leak"}""")),
            ),
        )
        checkNotNull(sink.recordOf(tamperedBody)).events.single().body
            .assert().isEqualTo(WowJson.mapper.readTree("""{"amount":10}"""))
        spy.eventMaskCalls.get().assert().isEqualTo(2)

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
        spy.eventMaskCalls.get().assert().isEqualTo(4)

        val tamperedRev = entry.copy(
            stream = stream.copyWith(
                events = listOf(EventRecord("bank.account.Deposited", 1, """{"amt":10}""")),
            ),
        )
        checkNotNull(sink.recordOf(tamperedRev)).events.single().bodyText.assert().isEqualTo("""{"amount":10}""")

        val tamperedName = SerializedState(
            version = 1,
            state = """{"balance":10}""",
            stateEncodedByCodec = true,
            localEvents = listOf(EventRecord("bank.account.Other", 2, """{"amount":10}""")),
        )
        tamperedName.hasLocalEvents(stream.events).assert().isFalse()
        val tamperedRevision = SerializedState(
            version = 1,
            state = """{"balance":10}""",
            stateEncodedByCodec = true,
            localEvents = listOf(EventRecord("bank.account.Deposited", 1, """{"amount":10}""")),
        )
        tamperedRevision.hasLocalEvents(stream.events).assert().isFalse()
        val sameElementsNewList = SerializedState(
            version = 1,
            state = """{"balance":10}""",
            stateEncodedByCodec = true,
            localEvents = stream.events.toList(),
        )
        sameElementsNewList.hasLocalEvents(stream.events).assert().isTrue()
    }

    @Test
    fun `raw SerializedState, non-conforming schema, and plain StateMasks still run masks`(): Unit = runBlocking {
        val spy = SpyConformingMasks(stateConformsResult = true, eventConformsResult = true)
        val sink = sink(spy)

        // 1. Hand-crafted raw SerializedState (stateEncodedByCodec = false) MUST run state mask and strip "secret".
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
        spy.stateMaskCalls.get().assert().isEqualTo(1)

        // 2. Non-conforming schema (stateConforms=false, eventConforms=false) ALWAYS runs both masks on live commit.
        val nonConforming = SpyConformingMasks(stateConformsResult = false, eventConformsResult = false)
        val nonConformingSink = sink(nonConforming)
        val ncRef = type.ref("t", "a-nc")
        val ncCommitted = executor.execute(
            model,
            Command("c-nc", "r-nc", ncRef, Deposit(5L))
        ) as CommandOutcome.Committed
        val ncEntry = nonConformingSink.subscription.decoder.decode(ncCommitted.stream, log.positionOf(ncRef, 1), null)
        checkNotNull(nonConformingSink.recordOf(ncEntry))
        nonConforming.stateMaskCalls.get().assert().isEqualTo(1)
        nonConforming.eventMaskCalls.get().assert().isEqualTo(1)

        // 3. Plain StateMasks (not implementing CodecConformingMasks) ALWAYS runs both masks on live commit.
        val plainCalls = AtomicInteger()
        val plainMasks = object : StateMasks {
            override fun stateMaskOf(type: AggregateType, revealsDisplay: Boolean): (JsonNode) -> JsonNode? = {
                plainCalls.incrementAndGet()
                null
            }

            override fun eventMaskOf(type: AggregateType, event: String, revealsDisplay: Boolean): (JsonNode) -> JsonNode? = {
                plainCalls.incrementAndGet()
                null
            }
        }
        val plainSink = sink(plainMasks)
        val plainRef = type.ref("t", "a-plain")
        val plainCommitted = executor.execute(
            model,
            Command("c-p", "r-p", plainRef, Deposit(7L))
        ) as CommandOutcome.Committed
        val plainEntry = plainSink.subscription.decoder.decode(plainCommitted.stream, log.positionOf(plainRef, 1), null)
        checkNotNull(plainSink.recordOf(plainEntry))
        plainCalls.get().assert().isEqualTo(2)
    }

    private companion object {
        const val NAME = "wow.transport-sink.account"
    }
}
