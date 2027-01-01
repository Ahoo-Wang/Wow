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

package me.ahoo.wow.migrate

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

internal class InstanceAppendsTest : EventStreamImporterFixtures() {
    @Test
    fun `a request id another instance holds is imported under a stable new one`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val other = copyOf(first, "other").copy(requestId = first.requestId)
        val source = InMemoryNineXEventSource(listOf(first, other))
        importer(source).importAll(order).rewritten.assert().isEqualTo(1)
        // Instances are imported concurrently, so either may claim the request id first; the other is rewritten.
        val requestIds = listOf(first, other).associateWith { stream ->
            log.read(NineXExample.orderModel.type.ref("(0)", stream.aggregateId.id)).toList().single().requestId
        }
        requestIds.values.assert().containsExactlyInAnyOrder(
            first.requestId,
            requestIds.entries.single { it.value != first.requestId }.key.let { "${first.requestId}#${it.id}" },
        )
        importer(source, ImportOptions(restart = true)).importAll(order).also {
            it.imported.assert().isEqualTo(0)
            it.skipped.assert().isEqualTo(2)
        }
    }

    @Test
    fun `a chained request id collision where the first rewrite is also taken still imports and reruns idempotently`(): Unit =
        runTest {
            val base = NineXExample.stream("order-stream-v1.json")
            val third = copyOf(base, "order-c").copy(id = "s3", requestId = "shared-req")
            val first = copyOf(base, "order-a").copy(id = "s1", requestId = "shared-req")
            val second = copyOf(base, "order-b").copy(id = "s2", requestId = "shared-req#s3")
            val source = InMemoryNineXEventSource(listOf(first, second, third))
            importer(source, ImportOptions(pageSize = 1, concurrency = 1, readParallelism = 1)).importAll(order).also {
                it.imported.assert().isEqualTo(3)
                it.rewritten.assert().isEqualTo(1)
            }
            val importedReqIds = listOf("order-a", "order-b", "order-c").map { id ->
                log.read(NineXExample.orderModel.type.ref("(0)", id)).toList().single().requestId
            }
            importedReqIds.assert().containsExactly("shared-req", "shared-req#s3", "shared-req#s3#2")
            importer(
                source,
                ImportOptions(pageSize = 1, concurrency = 1, readParallelism = 1, restart = true),
            ).importAll(order).also {
                it.imported.assert().isEqualTo(0)
                it.skipped.assert().isEqualTo(3)
            }
        }

    /** The request ids the log holds of [source]'s first streams, by 9.x stream id. */
    private suspend fun requestIds(source: InMemoryNineXEventSource): Map<String, String> =
        source.aggregateIds(order, null, Int.MAX_VALUE).associate { id ->
            val stream = source.streams(order, id, 1, 1).single()
            stream.id to log.read(NineXExample.orderModel.type.ref(id.tenantId, id.id)).toList().single().requestId
        }

    /** A store of the streams [ids], each another instance's first and with its request id of [REQUESTS], read in turn. */
    private fun colliding(ids: List<String>): InMemoryNineXEventSource {
        val first = NineXExample.stream("order-stream-v1.json")
        return InMemoryNineXEventSource(
            ids.mapIndexed { at, id -> copyOf(first, "order-$at").copy(id = id, requestId = REQUESTS.getValue(id)) },
        )
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("commitOrders")
    fun `a run again finds each colliding stream under its request id, whichever the log took first`(
        ids: List<String>,
        expected: Map<String, String>,
    ): Unit = runTest {
        val source = colliding(ids)
        importer(source, ONE_BY_ONE).importAll(order).also {
            it.imported.assert().isEqualTo(ids.size.toLong())
            it.rewritten.assert().isEqualTo(expected.count { (id, held) -> held != REQUESTS[id] }.toLong())
        }
        requestIds(source).assert().isEqualTo(expected)
        importer(source, ONE_BY_ONE.copy(restart = true)).importAll(order).also {
            it.imported.assert().isEqualTo(0)
            it.skipped.assert().isEqualTo(ids.size.toLong())
        }
        requestIds(source).assert().isEqualTo(expected)
    }

    @Test
    fun `a stream under a rewritten request id names the append of its own conversion, on every run`(): Unit = runTest {
        val source = colliding(listOf("s1", "s3"))
        val converter = StreamConverter(NineXExample.plan)
        val ids = source.aggregateIds(order, null, Int.MAX_VALUE)
        val converted = ids.map { id -> converter.convert(source.streams(order, id, 1, 1).single()).appendId }
        converted.toSet().assert().hasSize(2)
        importer(source, ONE_BY_ONE).importAll(order).rewritten.assert().isEqualTo(1)
        repeat(2) {
            ids.map { id ->
                log.read(NineXExample.orderModel.type.ref(id.tenantId, id.id)).toList().single().appendId
            }.assert().isEqualTo(converted)
            importer(source, ONE_BY_ONE.copy(restart = true)).importAll(order).skipped.assert().isEqualTo(2)
        }
    }

    @ParameterizedTest(name = "{0} at once")
    @ValueSource(ints = [1, 8])
    fun `colliding streams of one page are each imported once, in one group or a group each`(concurrency: Int): Unit =
        runTest {
            val source = colliding(listOf("s1", "s2", "s3"))
            val options = ImportOptions(concurrency = concurrency, readParallelism = 1)
            importer(source, options).importAll(order).imported.assert().isEqualTo(3)
            // The groups race for the ids when there are several: which stream keeps its own is not told.
            val held = requestIds(source)
            held.values.assert().doesNotHaveDuplicates()
            held.forEach { (id, requestId) -> requestId.assert().startsWith(REQUESTS.getValue(id)) }
            importer(source, options.copy(restart = true)).importAll(order).also {
                it.imported.assert().isEqualTo(0)
                it.skipped.assert().isEqualTo(3)
            }
            requestIds(source).assert().isEqualTo(held)
        }

    @Test
    fun `another command at the version under a rewritten request id stops the import`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val converter = StreamConverter(NineXExample.plan)
        val colliding = copyOf(first, "order-b").copy(id = "s3", requestId = "r")
        log.append(converter.convert(copyOf(first, "order-a").copy(requestId = "r")))
        log.append(converter.convert(colliding).copyWith(commandId = "v10-command", requestId = "r#s3"))
        assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(colliding))).importAll(order)
        }.message.assert().contains("is command v10-command, not the 9.x stream s3's ${colliding.commandId}")
            .contains("V10 has been written to")
        log.read(NineXExample.orderModel.type.ref("(0)", "order-b")).toList().single().commandId.assert()
            .isEqualTo("v10-command")
    }

    @Test
    fun `a rewritten append that committed, its outcome unknown, is found and not written twice`(): Unit = runTest {
        val source = colliding(listOf("s1", "s3"))
        var lost = 0
        val losing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                val outcome = log.append(stream, transport)
                return if (stream.requestId == "r#s3" && lost++ == 0) {
                    AppendOutcome.Unknown(IllegalStateException("timeout"))
                } else {
                    outcome
                }
            }
        }
        importer(source, ONE_BY_ONE, losing).importAll(order).also {
            it.imported.assert().isEqualTo(1)
            it.skipped.assert().isEqualTo(1)
        }
        lost.assert().describedAs("the append, and the one that found it").isEqualTo(2)
        requestIds(source).assert().isEqualTo(mapOf("s1" to "r", "s3" to "r#s3"))
    }

    @Test
    fun `an instance V10 has written to stops the import`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val record = StreamConverter(NineXExample.plan).convert(first)
        log.append(record.copyWith(commandId = "v10-command", requestId = "v10-request"))
        val failure = assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(first))).importAll(order)
        }
        failure.message!!.assert().contains("V10 has been written to")
    }

    @Test
    fun `another command at the version under the 9x request id stops the import`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val record = StreamConverter(NineXExample.plan).convert(first)
        log.append(record.copyWith(commandId = "v10-command"))
        val failure = assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(first))).importAll(order)
        }
        failure.message!!.assert().contains("V10 has been written to").contains("v10-command").contains(first.commandId)
        log.read(record.ref).toList().single().commandId.assert().isEqualTo("v10-command")
    }

    @Test
    fun `a log ahead of 9x stops the import`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val converter = StreamConverter(NineXExample.plan)
        log.append(converter.convert(first).copyWith(requestId = "other"))
        log.append(converter.convert(first).copyWith(version = 2, requestId = "next"))
        assertThrows<MigrationException> { importer(InMemoryNineXEventSource(listOf(first))).importAll(order) }
    }

    @Test
    fun `a log holding the instance up to a version resumes after it`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val converter = StreamConverter(NineXExample.plan)
        // Appended under other request ids, so only the version tells they are there, as PostgreSQL reports it.
        streams.take(2).forEach { log.append(converter.convert(it).copyWith(requestId = "r${it.version}")) }
        importer(InMemoryNineXEventSource(streams)).importAll(order).also {
            it.imported.assert().isEqualTo(2)
            it.skipped.assert().isEqualTo(2)
        }
    }

    @ParameterizedTest(name = "its request ids held by other instances: {0}")
    @ValueSource(booleans = [true, false])
    fun `another command at the version stops the import, though the log's last version is 9x's`(held: Boolean): Unit =
        runTest {
            val base = NineXExample.stream("order-stream-v1.json")
            val converter = StreamConverter(NineXExample.plan)
            val first = copyOf(base, "order-c").copy(id = "s3", requestId = "r")
            val second = copyOf(NineXExample.stream("order-stream-v2.json"), "order-c")
            if (held) {
                log.append(converter.convert(copyOf(base, "order-a").copy(requestId = "r")))
                log.append(converter.convert(copyOf(base, "order-b").copy(requestId = "r#s3")))
            }
            log.append(converter.convert(first).copyWith(commandId = "v10-command", requestId = "v10-request"))
            log.append(converter.convert(second))
            val ref = NineXExample.orderModel.type.ref("(0)", "order-c")
            log.read(ref).toList().map { it.commandId }.assert().containsExactly("v10-command", second.commandId)
            assertThrows<MigrationException> {
                importer(InMemoryNineXEventSource(listOf(first, second)), ONE_BY_ONE).importAll(order)
            }.message.assert().contains("$ref v1 in the V10 log is not the 9.x stream s3: V10 has been written to")
        }

    @Test
    fun `a log that holds a later version of the instance but not the stream's stops the import`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val converter = StreamConverter(NineXExample.plan)
        streams.take(2).forEach { log.append(converter.convert(it).copyWith(requestId = "r${it.version}")) }
        val holed = object : EventLog by log {
            override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int) =
                log.readEntries(ref, maxOf(fromVersion, 2), toVersion)
        }
        assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(streams), target = holed).importAll(order)
        }.message.assert().contains(
            "v1 in the V10 log is not the 9.x stream ${streams.first().id}: V10 has been written to"
        )
    }

    @Test
    fun `a gap in the 9x history stops the import`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val failure = assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(streams.filter { it.version != 2 })).importAll(order)
        }
        failure.message!!.assert().contains("gap")
    }

    @Test
    fun `a gap a dry run meets one stream at a time stops it`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order && it.version != 2 }
        assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(streams), ImportOptions(dryRun = true)).importAll(order)
        }.message!!.assert().contains("is version 3 where 2 was expected: the 9.x history has a gap")
    }

    @Test
    fun `a request id an instance's earlier stream holds is imported under a stable new one`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val first = streams.single { it.version == 1 }
        // A 9.x client sent two commands to one instance under one request id.
        val reused = streams.map { if (it.version == 2) it.copy(requestId = first.requestId) else it }
        importer(InMemoryNineXEventSource(reused)).importAll(order).also {
            it.imported.assert().isEqualTo(4)
            it.rewritten.assert().isEqualTo(1)
        }
        val second = reused.single { it.version == 2 }
        log.read(NineXExample.orderModel.type.ref("(0)", first.aggregateId.id)).toList().map { it.requestId }.assert()
            .containsExactly(
                first.requestId,
                "${first.requestId}#${second.id}",
                streams[2].requestId,
                streams[3].requestId
            )
    }

    @Test
    fun `a log holding a version 9x lacks stops the import, whatever later version 9x holds`(): Unit = runTest {
        val streams = NineXExample.streams().filter { it.aggregate == order }
        val converter = StreamConverter(NineXExample.plan)
        // The log holds 9.x's v1, its v2 under another request id, and a v3 V10 wrote itself; 9.x has no v3, but a v4.
        log.append(converter.convert(streams[0]))
        log.append(converter.convert(streams[1]).copyWith(requestId = "r2"))
        log.append(converter.convert(streams[1]).copyWith(version = 3, requestId = "v10", commandId = "v10"))
        val inMemory = InMemoryNineXEventSource(streams.filter { it.version != 3 })
        val inPart = object : NineXEventSource by inMemory {
            override fun instances(aggregate: NineXAggregate, after: NineXAggregateId?, limit: Int, maxStreams: Int) =
                inMemory.instances(aggregate, after, limit, 2)
        }
        assertThrows<MigrationException> { importer(inPart).importAll(order) }.message!!.assert()
            .contains("v3 in the V10 log is not the 9.x stream there (none)")
    }

    @Test
    fun `an unknown outcome is tried again, then stops the import`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val position = LogPosition(0, 1)
        val flaky = mockk<EventLog>()
        coEvery { flaky.append(any(), any()) } returnsMany listOf(
            AppendOutcome.Unknown(IllegalStateException("timeout")),
            AppendOutcome.Conflict(0),
            AppendOutcome.Committed(position),
        )
        appendsOneByOne(flaky)
        importer(
            InMemoryNineXEventSource(listOf(first)),
            target = flaky
        ).importAll(order).imported.assert().isEqualTo(1)
        val broken = mockk<EventLog>()
        coEvery { broken.append(any(), any()) } returns AppendOutcome.Unknown(IllegalStateException("timeout"))
        appendsOneByOne(broken)
        checkpoints.save(ImportCheckpoints.EMPTY)
        val failure = assertThrows<MigrationException> {
            importer(
                InMemoryNineXEventSource(listOf(first)),
                ImportOptions(maxUnknownRetries = 1),
                broken
            ).importAll(order)
        }
        failure.message!!.assert().contains("unknown")
        // The store's failure is among its causes (a coroutine's recovered copy may come first): a run it stops is the
        // store's to retry, not the tool's verdict.
        generateSequence<Throwable>(failure) { it.cause }.map { it.message }.toList().assert().contains("timeout")
        val unavailable = mockk<EventLog>()
        coEvery { unavailable.append(any(), any()) } returns
            AppendOutcome.Unknown(StorageUnavailableException("the log is down"))
        appendsOneByOne(unavailable)
        checkpoints.save(ImportCheckpoints.EMPTY)
        val stopped = assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(first)), ImportOptions(maxUnknownRetries = 1), unavailable)
                .importAll(order)
        }
        retryable(stopped).assert().isTrue()
        retryable(failure).assert().describedAs("an outcome unknown for a reason no store gave").isFalse()
    }

    @Test
    fun `a stream the log refuses stops the import with the log's reason`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val refusing = mockk<EventLog>()
        val cause = IllegalArgumentException("unsupported Unicode escape sequence")
        coEvery { refusing.append(any(), any()) } returns AppendOutcome.Rejected(cause)
        appendsOneByOne(refusing)
        val failure = assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(first)), target = refusing).importAll(order)
        }
        failure.message!!.assert().contains("refuses").contains(cause.message)
    }

    @Test
    fun `a stream whose request V10 voided stops the import, V10 having been written to`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val voiding = mockk<EventLog>()
        coEvery { voiding.append(any(), any()) } returns AppendOutcome.Voided.of(null)
        appendsOneByOne(voiding)
        val failure = assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(first)), target = voiding).importAll(order)
        }
        failure.message!!.assert().contains("voided request").contains("V10 has been written to")
    }

    @Test
    fun `a request id still taken after the rewrite stops the import`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val record = StreamConverter(NineXExample.plan).convert(first)
        val taken = mockk<EventLog>()
        coEvery { taken.append(any(), any()) } returns
            AppendOutcome.AlreadyCommitted(record.copyWith(ref = record.ref.copy(id = "someone-else")))
        appendsOneByOne(taken)
        assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(first)), target = taken).importAll(order)
        }.message.assert().isEqualTo(
            // The log answers with a stream of the first request id for the rewritten one too: it would do so for ever.
            "9.x stream ${first.id}: the request id ${first.requestId}#${first.id} is committed for " +
                "${record.ref.copy(id = "someone-else")} v1.",
        )
    }

    @Test
    fun `a log that answers each request id tried with the same stream stops the import`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val record = StreamConverter(NineXExample.plan).convert(first)
        val someoneElse = record.ref.copy(id = "someone-else")
        val tried = mutableListOf<String>()
        val echoing = mockk<EventLog>()
        coEvery { echoing.append(any(), any()) } answers {
            val attempt = firstArg<EventStreamRecord>()
            tried += attempt.requestId
            // The stream holds whichever id it was asked for, so no id would ever be free.
            AppendOutcome.AlreadyCommitted(attempt.copyWith(ref = someoneElse))
        }
        appendsOneByOne(echoing)
        assertThrows<MigrationException> {
            importer(InMemoryNineXEventSource(listOf(first)), target = echoing).importAll(order)
        }.message.assert().isEqualTo(
            "9.x stream ${first.id}: the request id ${first.requestId}#${first.id} is committed for $someoneElse v1.",
        )
        // The page's group, then the stream alone, and once more under the id of its own.
        tried.assert().containsExactly(first.requestId, first.requestId, "${first.requestId}#${first.id}")
    }

    @Test
    fun `a page's streams are appended in groups of whole instances, one call of the log each`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val calls = mutableListOf<Int>()
        var single = 0
        val counting = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                single++
                return log.append(stream, transport)
            }

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                synchronized(calls) { calls += streams.size }
                return log.appendAll(streams)
            }
        }
        // Five instances, two of them holding a second stream: seven streams in two groups, by whole instances.
        val streams = (1..5).map { copyOf(first, "order-$it") } +
            (1..2).map { copyOf(NineXExample.stream("order-stream-v2.json"), "order-$it") }
        importer(
            InMemoryNineXEventSource(streams),
            ImportOptions(concurrency = 2, readParallelism = 1),
            counting
        ).importAll(order)
            .also {
                it.imported.assert().isEqualTo(7)
                it.instances.assert().isEqualTo(5)
            }
        calls.sorted().assert().containsExactly(3, 4)
        single.assert().isEqualTo(0)
        log.read(NineXExample.orderModel.type.ref("(0)", "order-1")).toList().map { it.version }.assert()
            .containsExactly(1, 2)
        // A rerun meets every stream in the log: each instance goes on alone from its first, and skips it.
        calls.clear()
        importer(
            InMemoryNineXEventSource(streams),
            ImportOptions(concurrency = 2, restart = true, readParallelism = 1),
            counting
        )
            .importAll(order).also {
                it.imported.assert().isEqualTo(0)
                it.skipped.assert().isEqualTo(7)
            }
        calls.sorted().assert().containsExactly(3, 4)
    }

    @Test
    fun `a gap in an instance's 9x versions stops the import before its group is appended`(): Unit = runTest {
        val first = NineXExample.stream("order-stream-v1.json")
        val third = NineXExample.stream("order-stream-v3.json")
        val source = InMemoryNineXEventSource(listOf(first, third))
        assertThrows<MigrationException> { importer(source).importAll(order) }.message.assert()
            .isEqualTo(
                "9.x stream ${third.id} of example-service.order/${first.aggregateId} is version 3 where 2 was " +
                    "expected: the 9.x history has a gap.",
            )
        log.read(NineXExample.orderModel.type.ref("(0)", first.aggregateId.id)).toList().assert().isEmpty()
    }

    /** [log] answering a group commit as the log's own default does: one append after another. */
    private fun appendsOneByOne(log: EventLog) {
        every { log.accessWalks } returns null
        coEvery { log.appendAll(any()) } coAnswers {
            firstArg<List<Append>>().map { log.append(it.stream, it.transport) }
        }
    }

    private companion object {
        val ONE_BY_ONE = ImportOptions(pageSize = 1, concurrency = 1, readParallelism = 1)

        /**
         * The request ids 9.x recorded of the colliding streams, each of another instance: `s1` and `s3` share one, `s2`
         * has the one `s3` is rewritten to, and `s4` the one after it.
         */
        val REQUESTS = mapOf("s1" to "r", "s2" to "r#s3", "s3" to "r", "s4" to "r#s3#2")

        /** The streams in the order the log takes them, and the request id each is then held under. */
        @JvmStatic
        fun commitOrders(): List<Arguments> = listOf(
            Arguments.of(listOf("s1", "s2", "s3"), mapOf("s1" to "r", "s2" to "r#s3", "s3" to "r#s3#2")),
            Arguments.of(listOf("s1", "s3", "s2"), mapOf("s1" to "r", "s3" to "r#s3", "s2" to "r#s3#s2")),
            Arguments.of(listOf("s2", "s1", "s3"), mapOf("s2" to "r#s3", "s1" to "r", "s3" to "r#s3#2")),
            Arguments.of(listOf("s2", "s3", "s1"), mapOf("s2" to "r#s3", "s3" to "r", "s1" to "r#s1")),
            Arguments.of(listOf("s3", "s1", "s2"), mapOf("s3" to "r", "s1" to "r#s1", "s2" to "r#s3")),
            Arguments.of(listOf("s3", "s2", "s1"), mapOf("s3" to "r", "s2" to "r#s3", "s1" to "r#s1")),
            // Both rewrites of s3 are taken.
            Arguments.of(
                listOf("s1", "s2", "s4", "s3"),
                mapOf("s1" to "r", "s2" to "r#s3", "s4" to "r#s3#2", "s3" to "r#s3#3"),
            ),
        )
    }
}
