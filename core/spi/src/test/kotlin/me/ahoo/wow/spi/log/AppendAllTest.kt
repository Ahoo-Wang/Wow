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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

/** [EventLog.appendAll]'s default: each stream appended alone, a failure thrown only while nothing may be written. */
class AppendAllTest {
    private val type = AggregateType("ctx", "agg")

    private fun stream(id: String, version: Int = 1, ref: AggregateRef = type.ref("tenant", id)): Append = Append.of(
        EventStreamRecord.of(
            ref,
            version,
            "command-$id-$version",
            "request-$id-$version",
            "ctx.agg.Act",
            0L,
            listOf(EventRecord.of("ctx.agg.Acted", 1, "{}")),
            Scope.NONE,
            appendId = "append-$id-$version",
        )
    )

    @Test
    fun `a failure while nothing of the call may be written is thrown, a conflict before it included`() {
        val lost = IOException("lost")
        val alone = Scripted(mapOf("a" to lost))
        assertThrows<IOException> { runBlocking { alone.appendAll(listOf(stream("a"))) } }.assert().isSameAs(lost)
        val afterConflict = Scripted(mapOf("b" to lost), conflicts = setOf("a"))
        val streams = listOf(stream("a"), stream("b"))
        assertThrows<IOException> { runBlocking { afterConflict.appendAll(streams) } }.assert().isSameAs(lost)
    }

    @Test
    fun `once a stream committed, a later failure is unknown, and so are the streams not tried after it`(): Unit =
        runBlocking {
            val lost = IOException("lost")
            val log = Scripted(mapOf("b" to lost))
            val outcomes = log.appendAll(
                listOf(stream("a"), stream("b"), stream("c"), stream("b", 2), stream("c", 2)),
            )
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
            (outcomes[2] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
            // The aggregate whose stream is unknown does not go on: its next stream is not appended.
            outcomes[3].assert().isEqualTo(notAppendedAfter(stream("b").stream, outcomes[1]))
            // Nor one whose stream was not tried: no write carried either, a conflict behind it.
            outcomes[4].assert().isEqualTo(AppendOutcome.Conflict.of(0))
            log.appended.assert().containsExactly("a", "b")
        }

    @Test
    fun `a stream whose outcome is unknown may have committed, so a later failure is unknown too`(): Unit =
        runBlocking {
            val lost = IOException("lost")
            val timedOut = IOException("timed out")
            val log = Scripted(mapOf("b" to lost), unknown = mapOf("a" to timedOut))
            val outcomes = log.appendAll(listOf(stream("a"), stream("b")))
            (outcomes[0] as AppendOutcome.Unknown).cause.assert().isSameAs(timedOut)
            (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
        }

    @Test
    fun `a store cancellation before anything may be written is thrown`() {
        val cancelled = CancellationException("store timed out")
        val log = Scripted(mapOf("a" to cancelled))
        assertThrows<CancellationException> { runBlocking { log.appendAll(listOf(stream("a"), stream("b"))) } }
            .assert().isSameAs(cancelled)
        log.appended.assert().containsExactly("a")
    }

    @Test
    fun `a store cancellation after a stream may have committed is unknown while caller is active (#10044)`(): Unit =
        runBlocking {
            val cancelled = CancellationException("store timed out")
            val log = Scripted(mapOf("b" to cancelled))
            val outcomes = log.appendAll(
                listOf(stream("a"), stream("b"), stream("c"), stream("b", 2), stream("c", 2)),
            )
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(cancelled)
            (outcomes[2] as AppendOutcome.Unknown).cause.assert().isSameAs(cancelled)
            outcomes[3].assert().isEqualTo(notAppendedAfter(stream("b").stream, outcomes[1]))
            outcomes[4].assert().isEqualTo(AppendOutcome.Conflict.of(0))
            log.appended.assert().containsExactly("a", "b")
        }

    @Test
    fun `the caller's own cancellation is rethrown even after an earlier stream committed (#10044)`(): Unit =
        runBlocking {
            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val log = Scripted(emptyMap(), beforeAppend = { id ->
                if (id == "b") {
                    entered.complete(Unit)
                    gate.await()
                }
            })
            val job = async { log.appendAll(listOf(stream("a"), stream("b"))) }
            entered.await()
            job.cancel()
            assertThrows<CancellationException> { job.await() }
            log.appended.assert().containsExactly("a", "b")
        }

    @Test
    fun `a group of two contexts, or whose streams of one aggregate are no chain, is refused before any is appended`() {
        val elsewhere = AggregateType("other", "agg").ref("tenant", "b")
        val log = Scripted(emptyMap())
        listOf(
            listOf(stream("a"), stream("b", ref = elsewhere)),
            listOf(stream("a", 1), stream("a", 3)),
        ).forEach { group ->
            assertThrows<IllegalArgumentException> { runBlocking { log.appendAll(group) } }
        }
        log.appended.assert().isEmpty()
    }

    @Test
    fun `a stream the store cannot write is unwritable with those behind it, and the group goes on`(): Unit =
        runBlocking {
            val refused = IllegalStateException("The type's table is missing.")
            val log = Scripted(emptyMap(), unwritable = mapOf("a" to refused))
            val outcomes = log.appendAll(listOf(stream("a"), stream("b"), stream("a", 2), stream("c")))
            (outcomes[0] as AppendOutcome.Unwritable).cause.assert().isSameAs(refused)
            // Not a conflict, for which its caller would decide it again.
            outcomes[2].assert().isSameAs(outcomes[0])
            listOf(1, 3).forEach { outcomes[it].assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            log.appended.assert().containsExactly("a", "b", "c")
        }

    @Test
    fun `once the store could not be reached no later stream is tried, and each has that outcome`(): Unit =
        runBlocking {
            val outage = StorageUnavailableException("The store is out of reach.", IOException("lost"))
            val log = Scripted(emptyMap(), conflicts = setOf("a"), unwritable = mapOf("b" to outage))
            val outcomes = log.appendAll(
                listOf(stream("a"), stream("b"), stream("c"), stream("b", 2), stream("c", 2), stream("a", 2)),
            )
            outcomes[0].assert().isEqualTo(AppendOutcome.Conflict.of(1))
            (outcomes[1] as AppendOutcome.Unwritable).cause.assert().isSameAs(outage)
            (2..4).forEach { outcomes[it].assert().isSameAs(outcomes[1]) }
            // Behind a conflict, met before the outage, it is still that conflict's.
            outcomes[5].assert().isEqualTo(notAppendedAfter(stream("a").stream, outcomes[0]))
            log.appended.assert().containsExactly("a", "b")
        }

    @Test
    fun `once the store did not answer no later stream is tried, and the other aggregates' are surely not appended`(): Unit =
        runBlocking {
            val hung = StorageUnavailableException("The store did not answer.", IOException("timed out"))
            val streams = listOf(stream("a"), stream("b"), stream("c"), stream("b", 2), stream("c", 2))
            mapOf(
                "answered" to Scripted(emptyMap(), unknown = mapOf("b" to hung)),
                "thrown" to Scripted(mapOf("b" to hung)),
            ).forEach { (how, log) ->
                val outcomes = log.appendAll(streams)
                outcomes[0].assert().describedAs(how).isInstanceOf(AppendOutcome.Committed::class.java)
                (outcomes[1] as AppendOutcome.Unknown).cause.assert().describedAs(how).isSameAs(hung)
                // Behind the stream that may be there, its aggregate's next is no stream the store refused.
                outcomes[3].assert().describedAs(how).isEqualTo(notAppendedAfter(stream("b").stream, outcomes[1]))
                listOf(2, 4).forEach {
                    (outcomes[it] as AppendOutcome.Unwritable).cause.assert().describedAs(how).isSameAs(hung)
                }
                log.appended.assert().describedAs("$how: each later stream would wait as long")
                    .containsExactly("a", "b")
            }
        }

    @Test
    fun `an error short of fatal after a commit is unknown, and one fatal to the JVM is thrown`(): Unit = runBlocking {
        val error = NoClassDefFoundError("A driver's class.")
        val outcomes = Scripted(mapOf("b" to error)).appendAll(listOf(stream("a"), stream("b")))
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(error)

        val fatal = OutOfMemoryError("not really")
        runCatching { Scripted(mapOf("b" to fatal)).appendAll(listOf(stream("a"), stream("b"))) }.exceptionOrNull()
            .assert().isSameAs(fatal)
    }

    @Test
    fun `a fatal error in what the store threw is thrown itself, whether or not a stream committed before it`() {
        val fatal = OutOfMemoryError("not really")
        val streams = listOf(stream("a"), stream("b"), stream("c"))
        mapOf(
            "its cause" to IOException("lost", fatal),
            "suppressed by it" to IOException("lost").apply { addSuppressed(fatal) },
            "suppressed by a cancellation" to CancellationException("timed out").apply { addSuppressed(fatal) },
        ).forEach { (how, failure) ->
            listOf("a", "b").forEach { failing ->
                val log = Scripted(mapOf(failing to failure))
                assertThrows<OutOfMemoryError> { runBlocking { log.appendAll(streams) } }
                    .assert().describedAs("$how, of $failing").isSameAs(fatal)
                log.appended.last().assert().isEqualTo(failing)
            }
        }
    }

    @Test
    fun `a cancellation a fatal error caused, and a stack overflow in a failure, stay unknown after a commit`(): Unit =
        runBlocking {
            listOf(
                CancellationException("timed out").apply { initCause(OutOfMemoryError("The parent's.")) },
                IOException("lost", StackOverflowError("nested")),
                IOException("lost").apply { addSuppressed(StackOverflowError("suppressed")) },
            ).forEach { failure ->
                val outcomes = Scripted(mapOf("b" to failure)).appendAll(listOf(stream("a"), stream("b")))
                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(failure)
            }
        }

    /**
     * A log whose append fails for the ids in [failures], conflicts for [conflicts], is unknown for [unknown] and
     * unwritable for [unwritable], and commits the others.
     */
    private class Scripted(
        private val failures: Map<String, Throwable>,
        private val conflicts: Set<String> = emptySet(),
        private val unknown: Map<String, Exception> = emptyMap(),
        private val unwritable: Map<String, Exception> = emptyMap(),
        private val beforeAppend: suspend (String) -> Unit = {},
    ) : EventLog {
        val appended = mutableListOf<String>()
        override val partitions: Int = 1

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            appended += stream.ref.id
            beforeAppend(stream.ref.id)
            failures[stream.ref.id]?.let { throw it }
            if (stream.ref.id in conflicts) return AppendOutcome.Conflict.of(stream.version)
            unknown[stream.ref.id]?.let { return AppendOutcome.Unknown.of(it) }
            unwritable[stream.ref.id]?.let { return AppendOutcome.Unwritable.of(it) }
            return AppendOutcome.Committed.of(LogPosition(0, appended.size.toLong()))
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = emptyFlow()

        override suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int): List<KeyChanges> = emptyList()

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            AggregateTail.of(emptyList(), emptyList())

        override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = emptyFlow()

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null

        override suspend fun findByRequestId(
            type: AggregateType,
            tenantId: String,
            requestId: String,
        ): RequestLookup? = null

        override suspend fun claimCreation(
            type: AggregateType,
            tenantId: String,
            requestId: String,
            claim: CreationClaim,
        ): CreationClaim = claim

        override suspend fun hasCreationClaims(type: AggregateType): Boolean = false

        override suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup = error(
            "Not voided here."
        )

        override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean =
            one.type == other.type && one.tenantId == other.tenantId

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = emptyFlow()

        override suspend fun head(partition: Int): Long? = null

        override suspend fun frontier(partition: Int): Long = 0L

        override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> = emptySet()

        override suspend fun handedOff(partition: Int) = Unit
    }
}
