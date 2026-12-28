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

package me.ahoo.wow.tck.log
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.TransportCodec
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The batch cases of the [EventLog] contract: what `appendAll` commits, sequences and refuses, stream by stream and
 * partition by partition, against what `append` would. They read only [EventLogFixtures]' fixtures, hooks and
 * constants; see [EventLogFixtures] for the chain of families this class is part of.
 */
@WowSpi
abstract class EventLogBatchCases internal constructor() : EventLogReadCases() {
    @Suppress("DestructuringDeclarationWithTooManyEntries")
    @Test
    fun `appendAll gives each stream the outcome append would`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val (fits, behind, ahead, duplicate) = idsInPartitionZero(4, 4)
        log.append(stream(behind, 1))
        log.append(stream(duplicate, 1, requestId = "taken"))
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(fits, 1)),
                Append.of(stream(behind, 1)),
                Append.of(stream(ahead, 3)),
            ),
        )
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[1].assert().isEqualTo(AppendOutcome.Conflict(1))
        outcomes[2].assert().isEqualTo(AppendOutcome.Conflict(0))
        val withDuplicate = log.appendAll(
            listOf(Append.of(stream(ahead, 1)), Append.of(stream(duplicate, 2, requestId = "taken"))),
        )
        withDuplicate[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (withDuplicate[1] as AppendOutcome.AlreadyCommitted).existing.ref.id.assert().isEqualTo(duplicate)
    }

    @Test
    fun `a stream the backend refuses is rejected, and in appendAll fails alone`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val (before, bad, after) = idsInPartitionZero(3, 4)
        val probe = refused(stream(bad, 1))
        Assumptions.assumeTrue(probe != null, "refused is null: this backend stores every stream.")
        val refused = checkNotNull(probe)
        log.append(refused).assertRefusedForGood()
        log.head(0).assert().isNull()
        // The refused stream failed the whole group.
        val outcomes = log.appendAll(
            listOf(Append.of(stream(before, 1)), Append.of(refused), Append.of(stream(after, 1)))
        )
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[1].assertRefusedForGood()
        outcomes[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.read(refused.ref).toList().assert().isEmpty()
        withTimeout(tailTimeout) { log.tail(0).take(2).toList() }.map { it.stream.ref.id }
            .assert().containsExactlyInAnyOrder(before, after)
    }

    /**
     * Rejected with the SPI's refusal as its cause, never the driver's own exception: a subscription whose command is
     * refused so parks its aggregate at once, rather than spending its retries on what no retry changes (#10878).
     */
    private fun AppendOutcome.assertRefusedForGood() {
        assert().isInstanceOf(AppendOutcome.Rejected::class.java)
        (this as AppendOutcome.Rejected).cause.assert().isInstanceOf(StorageRefusedException::class.java)
    }

    @Test
    fun `a type the store cannot write is unwritable, alone and in appendAll, and the other types commit`(): Unit = runBlocking {
        val probe = unwritableType(context, partitions = 4, unwritable = other)
        Assumptions.assumeTrue(
            probe != null,
            "unwritableType is null: this backend has no per-type write refusal the kit can reach."
        )
        val log = checkNotNull(probe)
        val ids = idsInPartitionZero(4, 4)
        val before = ids[0]
        val refusedFirst = stream(ids[1], 1, aggregate = other)
        val refusedSecond = stream(ids[2], 1, aggregate = other)
        val after = ids[3]
        // A single append of the unwritable type answers so, writing nothing: a throw would say nothing of it.
        log.append(refusedFirst).assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
        log.head(0).assert().isNull()
        // A group of the unwritable type alone answers Unwritable for every stream, never throwing.
        val alone = log.appendAll(listOf(Append.of(refusedFirst), Append.of(refusedSecond)))
        alone.size.assert().isEqualTo(2)
        alone.forEach { it.assert().isInstanceOf(AppendOutcome.Unwritable::class.java) }
        log.head(0).assert().isNull()
        // Mixed with writable types, each unwritable stream is Unwritable and the other types commit.
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(before, 1, aggregate = type)),
                Append.of(refusedFirst),
                Append.of(refusedSecond),
                Append.of(stream(after, 1, aggregate = type)),
            ),
        )
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
        outcomes[2].assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
        outcomes[3].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.read(refusedFirst.ref).toList().assert().isEmpty()
        log.read(refusedSecond.ref).toList().assert().isEmpty()
        withTimeout(tailTimeout) { log.tail(0).take(2).toList() }.map { it.stream.ref.id }
            .assert().containsExactlyInAnyOrder(before, after)
    }

    @Test
    fun `a read that fails after appendAll wrote keeps the outcomes the write gave`(): Unit = runBlocking {
        val probe = failingReadAfterWrite(context, partitions = 4)
        Assumptions.assumeTrue(
            probe != null,
            "failingReadAfterWrite is null: this backend's appendAll reads nothing after it writes, or a suite of its own holds it."
        )
        val log = checkNotNull(probe)
        val (fresh, taken, after) = idsInPartitionZero(3, 4)
        createLog(partitions = 4).append(stream(taken, 1, requestId = "first"))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        // The write commits fresh and after, and refuses taken's version 1; the lookup of what refused it fails.
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(fresh, 1)),
                Append.of(stream(taken, 1, requestId = "second")),
                Append.of(stream(after, 1)),
            ),
        )
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Unknown::class.java)
        outcomes[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        listOf(fresh, after).forEach { id -> log.read(type.ref("tenant", id)).toList().size.assert().isEqualTo(1) }
        // Unknown, its stream appended again is answered as it is: a conflict at the version the first request took.
        log.append(stream(taken, 1, requestId = "second")).assert().isEqualTo(AppendOutcome.Conflict(1))
        log.read(type.ref("tenant", taken)).toList().single().requestId.assert().isEqualTo("first")
    }

    @Test
    fun `a stream whose write lost its answer stands, and is never answered as not written`(): Unit = runBlocking {
        val ids = idsInPartitionZero(3, 4)
        lostAnswer(listOf(stream(ids[0], 1))) { log, streams -> streams.map { log.append(it) } }
        lostAnswer(ids.drop(1).map { stream(it, 1) }) { log, streams -> log.appendAll(streams.map { Append.of(it) }) }
    }

    /**
     * Writes [streams] by [write] to a log whose first write loses its answer: that write is of the first of them at
     * least. A throw says nothing of the write, so it is as right as an unknown outcome; an outcome that says the
     * stream was not written gives its command's holds away while its events stand.
     */
    private suspend fun lostAnswer(
        streams: List<EventStreamRecord>,
        write: suspend (EventLog, List<EventStreamRecord>) -> List<AppendOutcome>,
    ) {
        val lost = AtomicBoolean()
        val probe = losingAnswer(context, partitions = 4) { lost.set(true) }
        Assumptions.assumeTrue(
            probe != null,
            "losingAnswer is null: this backend has no answer to lose, or the kit cannot reach its writes."
        )
        val outcomes = try {
            write(checkNotNull(probe), streams)
        } catch (
            // Whatever it throws, a throw is allowed: only a value can be wrong.
            @Suppress("TooGenericExceptionCaught", "SwallowedException")
            thrown: Exception,
        ) {
            null
        }
        lost.get().assert().describedAs("losingAnswer's log lost the answer of its first write").isTrue()
        val stored = createLog(partitions = 4)
        stored.read(streams.first().ref).toList().single().assertSameAs(streams.first())
        outcomes?.forEachIndexed { at, outcome ->
            if (stored.read(streams[at].ref).toList().isNotEmpty()) {
                outcome.assert().describedAs("the outcome of a stream that stands, ${streams[at].ref}")
                    .isInstanceOfAny(AppendOutcome.Committed::class.java, AppendOutcome.Unknown::class.java)
            }
        }
    }

    /**
     * A command's events and the schedules it sets commit atomically: when a write of a multi-event stream carrying
     * schedule system events disconnects mid-flight, every read observes either the whole stream (every domain event,
     * schedule event, changed key and transport) or none of it — never a partial write.
     */
    @Test
    fun `a multi-event stream with schedules whose write disconnects mid-flight reads back whole or not at all`(): Unit =
        runBlocking {
            val ids = idsInPartitionZero(10, 4)
            val transport = TransportCodec.encode(Transport(trace = mapOf("traceparent" to "disconnect-atomic")))
            var afterTail: Long? = null

            afterTail = assertAtomicDisconnect(
                streams = listOf(multiEventWithSchedules(ids[0]) to transport),
                afterTail = afterTail,
                sentinelId = ids[6],
                hookName = "disconnectingWrite",
                factory = { disconnected -> disconnectingWrite(context, partitions = 4, disconnected) },
            ) { log, appends -> appends.map { log.append(it.stream, it.transport) } }

            afterTail = assertAtomicDisconnect(
                streams = listOf(
                    multiEventWithSchedules(ids[1]) to transport,
                    multiEventWithSchedules(ids[2]) to null,
                ),
                afterTail = afterTail,
                sentinelId = ids[7],
                hookName = "disconnectingWrite",
                factory = { disconnected -> disconnectingWrite(context, partitions = 4, disconnected) },
            ) { log, appends -> log.appendAll(appends) }

            // Also verify the committed-before-disconnect path for both single append and group appendAll when the
            // backend supports losingAnswer, catching any backend that splits events and schedules across writes.
            afterTail = assertLosingAnswerAtomic(
                streams = listOf(multiEventWithSchedules(ids[3]) to transport),
                afterTail = afterTail,
                sentinelId = ids[8],
            ) { log, appends -> appends.map { log.append(it.stream, it.transport) } }

            assertLosingAnswerAtomic(
                streams = listOf(
                    multiEventWithSchedules(ids[4]) to transport,
                    multiEventWithSchedules(ids[5]) to null,
                ),
                afterTail = afterTail,
                sentinelId = ids[9],
            ) { log, appends -> log.appendAll(appends) }
        }

    private suspend fun assertLosingAnswerAtomic(
        streams: List<Pair<EventStreamRecord, ByteArray?>>,
        afterTail: Long?,
        sentinelId: String,
        write: suspend (EventLog, List<Append>) -> List<AppendOutcome>,
    ): Long? {
        val lost = AtomicBoolean()
        val losing = losingAnswer(context, partitions = 4) { lost.set(true) } ?: return afterTail
        return assertAtomicDisconnect(
            streams = streams,
            afterTail = afterTail,
            sentinelId = sentinelId,
            hookName = "losingAnswer",
            factory = { disconnected ->
                object : EventLog by losing {
                    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                        try {
                            losing.append(stream, transport)
                        } finally {
                            if (lost.get()) disconnected()
                        }

                    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                        try {
                            losing.appendAll(streams)
                        } finally {
                            if (lost.get()) disconnected()
                        }
                }
            },
            requireFirstCommitted = true,
            write = write,
        )
    }

    private fun multiEventWithSchedules(id: String): EventStreamRecord {
        val base = stream(id, 1)
        val extra = EventRecord("$context.aggregate.Recorded", 1, """{"step":3,"flag":true}""")
        val scheduleSet = EventRecord(
            "wow.schedule.ScheduleSet",
            1,
            """{"key":"pay-timeout","rule":{"type":"after","millis":600000},"target":{"type":{"context":"$context",""" +
                """"name":"aggregate"},"tenantId":"tenant","id":"$id"},"commandType":"$context.aggregate.Expire",""" +
                """"command":{"reason":"timeout"}}""",
        )
        val scheduleCancelled = EventRecord("wow.schedule.ScheduleCancelled", 1, """{"key":"old-reminder"}""")
        return base.copyWith(
            events = base.events + listOf(extra, scheduleSet, scheduleCancelled),
            keyChanges = KeyChanges.of(reserved = listOf(reservedKey("atomic-key", id)), hold = "hold-$id"),
        )
    }

    @Suppress("LongParameterList", "LongMethod")
    private suspend fun assertAtomicDisconnect(
        streams: List<Pair<EventStreamRecord, ByteArray?>>,
        afterTail: Long?,
        sentinelId: String,
        hookName: String,
        factory: (() -> Unit) -> EventLog?,
        requireFirstCommitted: Boolean = false,
        write: suspend (EventLog, List<Append>) -> List<AppendOutcome>,
    ): Long {
        val triggered = AtomicBoolean()
        val probe = factory { triggered.set(true) }
        Assumptions.assumeTrue(
            probe != null,
            "$hookName is null: this backend cannot sever a write in flight.",
        )
        val faultyLog = checkNotNull(probe)
        val appends = streams.map { (record, transport) -> Append.of(record, transport) }
        val outcomes = try {
            write(faultyLog, appends)
        } catch (
            // A mid-write disconnect may throw or return an outcome: what stands in the store is what must be atomic.
            @Suppress("TooGenericExceptionCaught", "SwallowedException")
            thrown: Exception,
        ) {
            null
        }
        triggered.get().assert().describedAs("$hookName disconnected its first write").isTrue()
        // Close any unused sequence block on the faulty writer so the reader's tail advances immediately.
        faultyLog.handedOff(0)

        val reader = if (opensOneStorePerContext) createLog(partitions = 4) else faultyLog
        val tailAfter = if (opensOneStorePerContext) afterTail else null
        val sentinel = stream(sentinelId, 1)
        val sentinelPos = (reader.append(sentinel) as AppendOutcome.Committed).position
        val committed = mutableListOf<Pair<EventStreamRecord, ByteArray?>>()

        streams.forEachIndexed { at, (expected, transport) ->
            val byVersion = reader.read(expected.ref).toList()
            val entries = reader.readEntries(expected.ref).toList()
            val tailRead = reader.readTail(expected.ref, fromVersion = 1, earlier = 5)
            val byRequest = reader.findByRequestId(expected.ref, expected.requestId)
            val byTypeRequest = reader.findByRequestId(type, expected.ref.tenantId, expected.requestId)
            val position = reader.positionOf(expected.ref, expected.version)
            val outcome = outcomes?.get(at)

            if (requireFirstCommitted && at == 0) {
                byVersion.assert().describedAs("committed stream ${expected.ref} must stand whole").hasSize(1)
            }

            if (byVersion.isEmpty()) {
                entries.assert().describedAs("no partial readEntries for ${expected.ref}").isEmpty()
                tailRead.streams.assert().describedAs("no partial readTail for ${expected.ref}").isEmpty()
                byRequest.assert().describedAs("no partial findByRequestId(ref) for ${expected.ref}").isNull()
                byTypeRequest.assert().describedAs("no partial findByRequestId(type) for ${expected.ref}").isNull()
                position.assert().describedAs("no partial positionOf for ${expected.ref}").isNull()
                if (outcome != null) {
                    outcome.assert().describedAs("absent stream ${expected.ref} must not be reported committed")
                        .isNotInstanceOf(AppendOutcome.Committed::class.java)
                        .isNotInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
                }
            } else {
                byVersion.size.assert().describedAs("single whole stream for ${expected.ref}").isEqualTo(1)
                byVersion.single().assertSameAs(expected)
                entries.size.assert().describedAs("single whole entry for ${expected.ref}").isEqualTo(1)
                entries.single().stream.assertSameAs(expected)
                entries.single().transport.assert().isEqualTo(transport)
                tailRead.streams.size.assert().describedAs("single whole readTail stream for ${expected.ref}")
                    .isEqualTo(1)
                tailRead.streams.single().assertSameAs(expected)
                checkNotNull(byRequest.committed()).assertSameAs(expected)
                checkNotNull(byTypeRequest.committed()).assertSameAs(expected)
                position.assert().isEqualTo(entries.single().position)
                if (outcome != null) {
                    outcome.assert().describedAs("standing stream ${expected.ref} outcome")
                        .isInstanceOfAny(AppendOutcome.Committed::class.java, AppendOutcome.Unknown::class.java)
                }
                committed += expected to transport
            }
        }

        val tailed = withTimeout(tailTimeout) {
            reader.tail(0, after = tailAfter).take(committed.size + 1).toList()
        }
        tailed.dropLast(1).zip(committed).forEach { (entry, pair) ->
            entry.stream.assertSameAs(pair.first)
            entry.transport.assert().isEqualTo(pair.second)
        }
        tailed.last().stream.assertSameAs(sentinel)
        reader.handedOff(0)
        return sentinelPos.sequence
    }

    @Test
    fun `appendAll sequences a group in order, and the next group after it`(): Unit = runBlocking {
        // A backend may leave sequences unused (MongoDB's blocks): a group's increase, not each by one.
        val log = createLog(partitions = 4)
        val ids = idsInPartitionZero(10, 4)
        val outcomes = log.appendAll(ids.map { Append.of(stream(it, 1)) })
        val first = outcomes.map { (it as AppendOutcome.Committed).position.sequence }
        first.assertIncreasingAfter(0L)
        val more = log.appendAll(ids.take(3).map { Append.of(stream(it, 2)) })
        val second = more.map { (it as AppendOutcome.Committed).position.sequence }
        second.assertIncreasingAfter(first.last())
        withTimeout(tailTimeout) { log.tail(0).take(13).toList() }.map { it.position.sequence }
            .assert().isEqualTo(first + second)
    }

    @Suppress("DestructuringDeclarationWithTooManyEntries")
    @Test
    fun `appendAll sequences the streams around a conflict in order`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val (first, gap, taken, last) = idsInPartitionZero(4, 4)
        val before = (log.append(stream(taken, 1)) as AppendOutcome.Committed).position.sequence
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(first, 1)),
                Append.of(stream(gap, 2)),
                Append.of(stream(taken, 1)),
                Append.of(stream(last, 1))
            ),
        )
        outcomes[1].assert().isEqualTo(AppendOutcome.Conflict(0))
        outcomes[2].assert().isEqualTo(AppendOutcome.Conflict(1))
        // A backend may leave the conflicting streams' sequences unused: they only increase.
        val committed = listOf(outcomes[0], outcomes[3]).map { (it as AppendOutcome.Committed).position.sequence }
        committed.assertIncreasingAfter(before)
        log.head(0).assert().isEqualTo(committed.last())
        withTimeout(tailTimeout) { log.tail(0).take(3).toList() }.map { it.stream.ref.id }
            .assert().isEqualTo(listOf(taken, first, last))
    }

    @Test
    fun `appendAll fails alone a stream whose version another writer took since, and commits the others in order`(): Unit = runBlocking {
        // Another node committed a command without the partition's lease: this log still remembers the version
        // before it, so only the store's version key finds the conflict.
        Assumptions.assumeTrue(
            opensOneStorePerContext,
            "opensOneStorePerContext is false: this backend's logs are stores of their own."
        )
        val log = createLog(partitions = 4)
        val ids = idsInPartitionZero(4, 4)
        val firsts = ids.map { stream(it, 1) }
        val before = log.appendAll(firsts.map { Append.of(it) })
            .maxOf { (it as AppendOutcome.Committed).position.sequence }
        createLog(partitions = 4).append(stream(ids[1], 2, requestId = "elsewhere"))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val outcomes = log.appendAll(ids.map { Append.of(stream(it, 2)) })
        outcomes[1].assert().isEqualTo(AppendOutcome.Conflict(2))
        val committed = listOf(outcomes[0], outcomes[2], outcomes[3])
            .map { (it as AppendOutcome.Committed).position.sequence }
        committed.assertIncreasingAfter(before)
        log.read(type.ref("tenant", ids[1])).toList().map { it.requestId }.assert()
            .containsExactly(firsts[1].requestId, "elsewhere")
        // Where the other writer's stream lies among them is the backend's sequencing.
        withTimeout(tailTimeout) { log.tail(0).take(8).toList() }.map { it.stream.ref.id to it.stream.version }
            .assert().containsExactlyInAnyOrderElementsOf(ids.map { it to 1 } + ids.map { it to 2 })
    }

    @Test
    fun `appendAll commits an aggregate's consecutive streams together, in order`(): Unit = runBlocking {
        // A kernel's batch of one aggregate's commands, beside another aggregate's append.
        val log = createLog(partitions = 4)
        val (hot, other) = idsInPartitionZero(2, 4)
        val before = (log.append(stream(hot, 1)) as AppendOutcome.Committed).position.sequence
        val chain = (2..5).map { stream(hot, it) }
        val outcomes = log.appendAll(
            listOf(
                Append.of(chain[0]),
                Append.of(stream(other, 1)),
                Append.of(chain[1]),
                Append.of(chain[2]),
                Append.of(chain[3])
            ),
        )
        outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        outcomes.map { (it as AppendOutcome.Committed).position.sequence }.assertIncreasingAfter(before)
        log.read(type.ref("tenant", hot)).toList().map { it.version }.assert().containsExactly(1, 2, 3, 4, 5)
        (log.append(stream(hot, 6)) as AppendOutcome.Committed).position.sequence
            .assert().isGreaterThan((outcomes.last() as AppendOutcome.Committed).position.sequence)
    }

    /** One aggregate id in each of [partitions] partitions, in partition order, the [nth] one found in each. */
    private fun idsByPartition(partitions: Int, nth: Int = 0): List<String> = (0 until partitions).map { partition ->
        generateSequence(1) { it + 1 }.map { "p-$it" }
            .filter { Partitioner.partitionOf(type.ref("tenant", it), partitions) == partition }
            .drop(nth)
            .first()
    }

    @Suppress("DestructuringDeclarationWithTooManyEntries")
    @Test
    fun `appendAll across partitions sequences each partition on its own, and one's conflict stops none of the others`():
        Unit = runBlocking {
        // A log that takes several partitions a call is handed several partitions' groups at once.
        val log = createLog(partitions = 4)
        Assumptions.assumeTrue(log.appendsAcrossPartitions, "This log takes one partition a call.")
        val (zero, one, two, three) = idsByPartition(4)
        val repeated = idsByPartition(4, nth = 1)[1]
        log.append(stream(one, 1))
        log.append(stream(idsByPartition(4, nth = 2)[1], 1, requestId = "taken"))
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(zero, 1)),
                Append.of(stream(one, 1)),
                Append.of(stream(two, 1)),
                Append.of(stream(zero, 2)),
                Append.of(stream(repeated, 1, requestId = "taken")),
                Append.of(stream(three, 1)),
                Append.of(stream(two, 2)),
            ),
        )
        // A conflict and a duplicate in partition 1: the other partitions' streams commit all the same.
        outcomes[1].assert().isEqualTo(AppendOutcome.Conflict(1))
        outcomes[4].assert().isInstanceOf(AppendOutcome.AlreadyCommitted::class.java)
        listOf(0, 2, 3, 5, 6).forEach { outcomes[it].assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val positions = outcomes.filterIsInstance<AppendOutcome.Committed>().map { it.position }
        positions.groupBy { it.partition }.keys.assert().containsExactlyInAnyOrder(0, 2, 3)
        // Each partition's streams take its sequences in the order they came, after what it held.
        (outcomes[3] as AppendOutcome.Committed).position.sequence
            .assert().isGreaterThan((outcomes[0] as AppendOutcome.Committed).position.sequence)
        (outcomes[6] as AppendOutcome.Committed).position.sequence
            .assert().isGreaterThan((outcomes[2] as AppendOutcome.Committed).position.sequence)
        log.read(type.ref("tenant", zero)).toList().map { it.version }.assert().containsExactly(1, 2)
        log.read(type.ref("tenant", two)).toList().map { it.version }.assert().containsExactly(1, 2)
    }

    @Test
    fun `appendAll refuses a group whose streams of one aggregate skip a version, before it writes any`(): Unit =
        runBlocking {
            val log = createLog(partitions = 4)
            val (gapped, beside) = idsInPartitionZero(2, 4)
            assertThrows<IllegalArgumentException> {
                log.appendAll(
                    listOf(Append.of(stream(gapped, 1)), Append.of(stream(beside, 1)), Append.of(stream(gapped, 3))),
                )
            }
            log.head(0).assert().isNull()
            log.read(type.ref("tenant", gapped)).toList().assert().isEmpty()
            log.read(type.ref("tenant", beside)).toList().assert().isEmpty()
        }

    @Test
    fun `appendAll refuses a group that holds a stream of another bounded context, before it writes any`(): Unit =
        runBlocking {
            val log = createLog(partitions = 4)
            val (first, second) = idsInPartitionZero(2, 4)
            assertThrows<IllegalArgumentException> {
                log.appendAll(listOf(Append.of(stream(first, 1)), Append.of(stream(second, 1, aggregate = elsewhere))))
            }
            log.heads((0 until 4).toList()).values.assert().containsOnlyNulls()
            log.read(type.ref("tenant", first)).toList().assert().isEmpty()
        }

    @Test
    fun `appendAll appends none of an aggregate's streams after its first conflicts`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val (hot, other) = idsInPartitionZero(2, 4)
        log.append(stream(hot, 1))
        log.append(stream(hot, 2))
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(hot, 2)),
                Append.of(stream(hot, 3)),
                Append.of(stream(other, 1)),
                Append.of(stream(hot, 4))
            ),
        )
        outcomes[0].assert().isEqualTo(AppendOutcome.Conflict(2))
        outcomes[1].assert().isEqualTo(AppendOutcome.Conflict(2))
        outcomes[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[3].assert().isEqualTo(AppendOutcome.Conflict(2))
        log.read(type.ref("tenant", hot)).toList().map { it.version }.assert().containsExactly(1, 2)
        log.append(stream(hot, 3)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `appendAll commits an aggregate's streams up to one that is a duplicate, and none after it`(): Unit =
        runBlocking {
            val log = createLog(partitions = 4)
            val (hot, other, elsewhere) = idsInPartitionZero(3, 4)
            log.append(stream(elsewhere, 1, requestId = "taken"))
            val outcomes = log.appendAll(
                listOf(
                    Append.of(stream(hot, 1)),
                    Append.of(stream(hot, 2, requestId = "taken")),
                    Append.of(stream(other, 1)),
                    Append.of(stream(hot, 3)),
                ),
            )
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            (outcomes[1] as AppendOutcome.AlreadyCommitted).existing.ref.id.assert().isEqualTo(elsewhere)
            outcomes[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            outcomes[3].assert().isEqualTo(AppendOutcome.Conflict(1))
            log.read(type.ref("tenant", hot)).toList().map { it.version }.assert().containsExactly(1)
        }

    @Test
    fun `appendAll commits a request id repeated in a group once, the repeat is a duplicate`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val (first, repeat, other) = idsInPartitionZero(3, 4)
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(first, 1, requestId = "request")),
                Append.of(stream(repeat, 1, requestId = "request")),
                Append.of(stream(other, 1)),
            ),
        )
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (outcomes[1] as AppendOutcome.AlreadyCommitted).existing.ref.id.assert().isEqualTo(first)
        outcomes[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.read(type.ref("tenant", repeat)).toList().assert().isEmpty()
        val tailed = withTimeout(tailTimeout) { log.tail(0).take(2).toList() }
        tailed.map { it.stream.ref.id }.assert().isEqualTo(listOf(first, other))
        tailed.map { it.position.sequence }.assertIncreasingAfter(0L)
    }

    @Test
    fun `appendAll sequences a group of two aggregate types in order`(): Unit = runBlocking {
        val log = createLog(partitions = 4)
        val ids = idsInPartitionZero(3, 4).zip(idsInPartitionZero(3, 4, other))
        val group = ids.flatMap { (first, second) ->
            listOf(Append.of(stream(first, 1)), Append.of(stream(second, 1, aggregate = other)))
        }
        log.appendAll(group).map { (it as AppendOutcome.Committed).position.sequence }.assertIncreasingAfter(0L)
        val entries = withTimeout(tailTimeout) { log.tail(0).take(6).toList() }
        entries.map { it.stream.ref }.assert().isEqualTo(group.map { it.stream.ref })
    }
}
