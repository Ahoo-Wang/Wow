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

package me.ahoo.wow.spi.log

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.id.DerivedIds
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.Proxy

/** The append a commit names ([EventStreamRecord.appendId]): given once for each, kept by each copy, never blank. */
class AppendIdsTest {
    private val ref = AggregateType("ctx", "agg").ref("tenant", "a")
    private val events = listOf(EventRecord("ctx.agg.Acted", 1, "{}"))

    private fun stream() = EventStreamRecord(ref, 1, "command-1", "request-1", "ctx.agg.Act", 0L, events, Scope.NONE)

    @Test
    fun `each append takes an id of its own, which a copy of its stream keeps`() {
        List(IDS) { AppendIds.next() }.toSet().assert().hasSize(IDS)
        // The same facts at the same time, decided twice: two appends.
        stream().appendId.assert().isNotEqualTo(stream().appendId)
        val stream = stream()
        stream.copyWith(version = 2, commitTime = 5L).appendId.assert().isEqualTo(stream.appendId)
        stream.toString().assert().doesNotContain(stream.appendId)
    }

    @Test
    fun `a record made of given facts takes no blank id`() {
        listOf("", " ").forEach { blank ->
            assertThrows<IllegalArgumentException> {
                EventStreamRecord.of(
                    ref,
                    1,
                    "command-1",
                    "request-1",
                    "ctx.agg.Act",
                    0L,
                    events,
                    Scope.NONE,
                    appendId = blank,
                )
            }.message.assert().contains("appendId")
            assertThrows<IllegalArgumentException> {
                SnapshotRecord.of(ref, 1, "fp", "{}", firstEventTime = 0, lastEventTime = 0, appendId = blank)
            }.message.assert().contains("appendId")
            assertThrows<IllegalArgumentException> {
                StateEventRecord.of(ref, 1, "command-1", "request-1", "ctx.agg.Act", 0L, emptyList(), appendId = blank)
            }.message.assert().contains("appendId")
            assertThrows<IllegalArgumentException> { CommitMark(ref, 1, blank, LogPosition(0, 1), "command-1") }
                .message.assert().contains("appendId")
        }
    }

    @Test
    fun `a stream that names no append is refused before a log writes, and one that does is not`() {
        AppendIds.require(stream())
        assertThrows<IllegalArgumentException> { AppendIds.require(stream().copyWith(appendId = " ")) }
            .message.assert().contains("$ref@1", "appendId")
    }

    @Test
    fun `an Append is not built of a stream that names no append`() {
        val stream = stream()
        Append.of(stream).stream.assert().isSameAs(stream)
        listOf("", "   ").forEach { blank ->
            assertThrows<IllegalArgumentException> { Append.of(stream.copyWith(appendId = blank)) }
                .message.assert().contains("$ref@1", "appendId")
        }
    }

    @Test
    fun `a stored id is read as it is, and refused by its field when there is none`() {
        AppendIds.stored("append-1", "append_id") { error("Not asked.") }.assert().isEqualTo("append-1")
        listOf(null, "", " ").forEach { stored ->
            assertThrows<IllegalStateException> { AppendIds.stored(stored, "append_id") { "The stream of $ref@1" } }
                .message.assert().contains("append_id", "$ref@1")
        }
    }

    /** A log that has no [EventLog.appendAll] of its own appends one by one: nothing of a refused group is. */
    @Test
    fun `a group with a stream that names no append is refused before its first stream is appended`() {
        val appended = ArrayList<EventStreamRecord>()
        val log = object : EventLog by unused {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                appended += stream
                return AppendOutcome.Committed(LogPosition(0, appended.size.toLong()))
            }

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                super<EventLog>.appendAll(streams)
        }
        val group = listOf(stream(), stream().copyWith(ref = ref.type.ref("tenant", "b"), appendId = ""))
        assertThrows<IllegalArgumentException> { runBlocking { log.appendAll(group.map { Append.of(it) }) } }
            .message.assert().contains("appendId")
        appended.assert().isEmpty()
        runBlocking { log.appendAll(group.take(1).map { Append.of(it) }) }.assert().hasSize(1)
    }

    @Test
    fun `a derived id is the name-based UUID of its text, prefixed for a request`() {
        DerivedIds.uuidOf("a").assert().isEqualTo("0cc175b9-c0f1-36a8-b1c3-99e269772661")
        DerivedIds.idOf("a").assert().isEqualTo("wow:0cc175b9-c0f1-36a8-b1c3-99e269772661")
        DerivedIds.uuidOf("b").assert().isNotEqualTo(DerivedIds.uuidOf("a"))
    }

    @Test
    fun `a stored source is read as it is, none as null, and refused by its field when it is no id`() {
        AppendIds.storedSource("append-1", "source_append_id") { "The stream of x" }.assert().isEqualTo("append-1")
        AppendIds.storedSource(null, "source_append_id") { "The stream of x" }.assert().isNull()
        listOf("", " ", 5, mapOf("id" to "append-1")).forEach { stored ->
            assertThrows<IllegalArgumentException> {
                AppendIds.storedSource(stored, "source_append_id") { "The stream of x" }
            }.message.assert().describedAs("$stored").contains("source_append_id", "The stream of x")
        }
    }

    @Test
    fun `a blank source is refused on a stream, a command and a void, and a caller's command takes none`() {
        val ref = AggregateType("shop", "order").ref("t", "o-1")
        val stream = EventStreamRecord(
            ref = ref,
            version = 1,
            commandId = "c-1",
            requestId = "r-1",
            commandType = "shop.order.Create",
            commitTime = 1L,
            events = listOf(EventRecord("shop.order.Created", 1, "{}")),
            scope = Scope.NONE,
        )
        val command = Command("c-1", "r-1", ref, Unit)
        listOf("", " ").forEach { blank ->
            listOf<() -> Any>(
                { stream.copyWith(sourceAppendId = blank) },
                { command.copyWith(sourceAppendId = blank) },
                { RequestLookup.Voided.of(blank) },
                { AppendOutcome.Voided.of(blank) },
            ).forEach { built ->
                assertThrows<IllegalArgumentException> { built() }.message.assert().contains("sourceAppendId")
            }
        }
        val caller = Caller.of(tenantId = "t", scope = Scope.NONE, subject = "alice")
        command.copyWith(caller = caller).sourceAppendId.assert().isNull()
        assertThrows<IllegalArgumentException> { command.copyWith(caller = caller, sourceAppendId = "append-1") }
            .message.assert().contains("sourceAppendId")
        command.copyWith(sourceAppendId = "append-1").run {
            copyWith(id = "c-2").sourceAppendId.assert().isEqualTo("append-1")
            toString().assert().doesNotContain("append-1")
        }
        stream.copyWith(sourceAppendId = "append-0").run {
            copyWith(version = 2).sourceAppendId.assert().isEqualTo("append-0")
            toString().assert().doesNotContain("append-0")
        }
    }

    private companion object {
        const val IDS = 10_000

        /** A log whose every call fails: what the test's log answers itself is all it is asked. */
        val unused: EventLog = EventLog::class.java.cast(
            Proxy.newProxyInstance(EventLog::class.java.classLoader, arrayOf(EventLog::class.java)) { _, method, _ ->
                throw UnsupportedOperationException("The log has no ${method.name}.")
            },
        )
    }
}
