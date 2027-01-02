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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.log.readSnapshotTailApart
import me.ahoo.wow.spi.log.readWithoutSnapshot
import me.ahoo.wow.tck.ExactJson
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test

/**
 * The read cases of the [EventLog] contract: an aggregate's streams read by version, whole across pages, and with its
 * tail, its earlier request keys and its snapshot. They read only [EventLogFixtures]' fixtures, hooks and constants;
 * see [EventLogFixtures] for the chain of families this class is part of.
 */
@WowSpi
abstract class EventLogReadCases internal constructor() : EventLogEntryCases() {
    @Test
    fun `read returns a version range in version order`(): Unit = runBlocking {
        val log = createLog()
        (1..5).forEach { log.append(stream("a", it)) }
        log.read(type.ref("tenant", "a"), 2, 4).toList().map { it.version }.assert().containsExactly(2, 3, 4)
        log.read(type.ref("tenant", "missing")).toList().assert().isEmpty()
    }

    @Test
    fun `readKeyChanges returns only commits with key changes from fromVersion in version order`(): Unit = runBlocking {
        val log = createLog()
        val ref = type.ref("tenant", "a")
        val firstKey = reservedKey("user.name", "d1")
        val secondKey = reservedKey("user.email", "d2")
        val c1 = KeyChanges.of(reserved = listOf(firstKey), hold = "h-1")
        val c3 = KeyChanges.of(reserved = listOf(secondKey), released = listOf(firstKey), hold = "h-3")
        val c5 = KeyChanges.ofText("""{"released":[],"future_v99":true}""")

        // Empty / missing aggregate returns empty list.
        log.readKeyChanges(ref).assert().isEmpty()
        assertThrownBy<IllegalArgumentException> { runBlocking { log.readKeyChanges(ref, 0) } }

        log.append(stream("a", 1).copyWith(keyChanges = c1))
        log.append(stream("a", 2))
        log.append(stream("a", 3).copyWith(keyChanges = c3))
        log.append(stream("a", 4))
        log.append(stream("a", 5).copyWith(keyChanges = c5))
        // Another aggregate and another tenant with key changes must not leak into ref's results.
        log.append(stream("b", 1).copyWith(keyChanges = c1))
        log.append(stream("a", 1, tenant = "other").copyWith(keyChanges = c1))

        log.readKeyChanges(ref, 1).map { it.text }.assert().containsExactly(c1.text, c3.text, c5.text)
        log.readKeyChanges(ref, 2).map { it.text }.assert().containsExactly(c3.text, c5.text)
        log.readKeyChanges(ref, 3).map { it.text }.assert().containsExactly(c3.text, c5.text)
        log.readKeyChanges(ref, 4).map { it.text }.assert().containsExactly(c5.text)
        log.readKeyChanges(ref, 6).assert().isEmpty()
    }

    @Test
    fun `a long read is whole and in order across its pages, read and readEntries alike`(): Unit = runBlocking {
        // A backend reads a page of VersionPages.SIZE streams at a time; its pages join with no gap nor repeat.
        val log = createLog()
        val ref = type.ref("tenant", "long")
        val count = 2 * VersionPages.SIZE + 3
        val appended = (1..count).map { stream("long", it) }
        appended.chunked(APPEND_GROUP).forEachIndexed { index, group ->
            log.appendAll(group.map { Append.of(it) }).assert().allMatch { it is AppendOutcome.Committed }
            // Another aggregate's streams between, which no page of this one takes.
            log.append(stream("between", index + 1))
        }
        fun versions(
            from: Int,
            to: Int = Int.MAX_VALUE
        ) = runBlocking { log.read(ref, from, to).toList().map { it.version } }

        val read = log.read(ref).toList()
        read.map { it.version }.assert().isEqualTo((1..count).toList())
        read[VersionPages.SIZE].assertSameAs(appended[VersionPages.SIZE])
        versions(1, VersionPages.SIZE).assert().isEqualTo((1..VersionPages.SIZE).toList())
        versions(
            VersionPages.SIZE,
            VersionPages.SIZE + 1
        ).assert().containsExactly(VersionPages.SIZE, VersionPages.SIZE + 1)
        versions(VersionPages.SIZE + 1).assert().isEqualTo((VersionPages.SIZE + 1..count).toList())
        versions(count + 1).assert().isEmpty()
        val entries = log.readEntries(ref).toList()
        entries.map { it.stream.version }.assert().isEqualTo((1..count).toList())
        entries.map { it.position.sequence }.assertIncreasingAfter(0)
        log.readEntries(ref, 2 * VersionPages.SIZE).toList().map { it.stream.version }
            .assert().isEqualTo((2 * VersionPages.SIZE..count).toList())
        // A read stopped after its first stream reads no more.
        log.read(ref).first().version.assert().isEqualTo(1)
    }

    @Test
    fun `readTail gives the tail from a version and the latest earlier request keys, newest first`(): Unit =
        runBlocking {
            val log = createLog()
            val appended = (1..6).map { stream("a", it, commandType = "$context.aggregate.Act$it") }
            appended.forEach { log.append(it) }
            log.append(stream("a", 1, tenant = "other"))
            log.append(stream("b", 1))
            val tail = log.readTail(type.ref("tenant", "a"), 4, 2)
            tail.streams.map { it.version }.assert().containsExactly(4, 5, 6)
            tail.streams.first().assertSameAs(appended[3])
            tail.earlier.assert().containsExactly(
                CommittedRequest.of(appended[2]),
                CommittedRequest.of(appended[1]),
            )
        }

    @Test
    fun `readTail gives fewer earlier request keys only when none is left before them`(): Unit = runBlocking {
        val log = createLog()
        val appended = (1..3).map { stream("a", it) }
        appended.forEach { log.append(it) }
        val ref = type.ref("tenant", "a")
        val whole = log.readTail(ref, 3, 10)
        whole.streams.map { it.version }.assert().containsExactly(3)
        whole.earlier.map { it.version }.assert().containsExactly(2, 1)
        whole.earlier.map { it.requestId }.assert().containsExactly(appended[1].requestId, appended[0].requestId)
        log.readTail(ref, 3, 0).earlier.assert().isEmpty()
        log.readTail(ref, 1, 5).earlier.assert().isEmpty()
        log.readTail(ref, 4, 2).let {
            it.streams.assert().isEmpty()
            it.earlier.map { key -> key.version }.assert().containsExactly(3, 2)
        }
        log.readTail(type.ref("tenant", "missing"), 1, 5).assert().isEqualTo(AggregateTail.of(emptyList(), emptyList()))
    }

    @Test
    fun `a snapshot tail read gives the snapshot and the tail from its version with the earlier request keys`(): Unit =
        runBlocking {
            val snapshots = createSnapshots(context)
            Assumptions.assumeTrue(
                snapshots != null,
                "createSnapshots is null: this backend has no snapshot store to read with the log."
            )
            checkNotNull(snapshots)
            val log = createLog()
            val appended = (1..6).map { stream("a", it) }
            appended.forEach { log.append(it) }
            log.append(stream("b", 1))
            val saved = snapshot("a", 4)
            snapshots.save(saved).written.assert().isTrue()
            snapshots.save(snapshot("a", 2).copyWith(ref = type.ref("other", "a"))).written.assert().isTrue()
            val read = log.snapshotTail(type.ref("tenant", "a"), snapshots, 2)
            val loaded = checkNotNull(read.snapshot)
            ExactJson.of(loaded.state).assert().isEqualTo(ExactJson.of(saved.state))
            loaded.copyWith(state = saved.state).assert().isEqualTo(saved)
            read.tail.streams.map { it.version }.assert().containsExactly(4, 5, 6)
            read.tail.streams.first().assertSameAs(appended[3])
            read.tail.earlier.assert().containsExactly(
                CommittedRequest.of(appended[2]),
                CommittedRequest.of(appended[1])
            )
            log.snapshotTail(type.ref("tenant", "a"), snapshots, 0).tail.earlier.assert().isEmpty()
        }

    @Test
    fun `a snapshot tail read without a snapshot gives every stream and no earlier request keys`(): Unit = runBlocking {
        val snapshots = createSnapshots(context)
        Assumptions.assumeTrue(
            snapshots != null,
            "createSnapshots is null: this backend has no snapshot store to read with the log."
        )
        checkNotNull(snapshots)
        val log = createLog()
        val appended = (1..3).map { stream("a", it) }
        appended.forEach { log.append(it) }
        val read = log.snapshotTail(type.ref("tenant", "a"), snapshots, 5)
        read.snapshot.assert().isNull()
        read.tail.streams.map { it.version }.assert().containsExactly(1, 2, 3)
        read.tail.streams.last().assertSameAs(appended[2])
        read.tail.earlier.assert().isEmpty()
        log.snapshotTail(type.ref("tenant", "missing"), snapshots, 5)
            .assert().isEqualTo(SnapshotTail.of(null, AggregateTail.of(emptyList(), emptyList())))
    }

    @Test
    fun `readTail gives one page of a longer tail, with the latest earlier request keys`(): Unit = runBlocking {
        val log = createLog()
        val ref = type.ref("tenant", "long")
        val appended = log.appendLong("long")
        log.readTail(ref, 1, EARLIER).assertPage(appended, from = 1)
        log.readTail(ref, OLD, EARLIER).assertPage(appended, from = OLD)
        log.readWithoutSnapshot(ref).let {
            it.snapshot.assert().isNull()
            it.tail.assertPage(appended, from = 1)
        }
        // The last page is full when it ends the log, and short from one version later.
        val last = appended.size - VersionPages.SIZE + 1
        log.readTail(ref, last, 0).streams.map { it.version }.assert().isEqualTo((last..appended.size).toList())
        log.readTail(ref, last + 1, 0).streams.map { it.version }.assert().isEqualTo((last + 1..appended.size).toList())
    }

    @Test
    fun `a snapshot tail read gives one page of a longer tail, with a snapshot and without one`(): Unit = runBlocking {
        val snapshots = createSnapshots(context)
        Assumptions.assumeTrue(
            snapshots != null,
            "createSnapshots is null: this backend has no snapshot store to read with the log."
        )
        checkNotNull(snapshots)
        val log = createLog()
        val ref = type.ref("tenant", "long")
        val appended = log.appendLong("long")
        val reads: List<suspend () -> SnapshotTail> = listOf(
            { log.snapshotTail(ref, snapshots, EARLIER) },
            { log.readSnapshotTailApart(ref, snapshots, EARLIER) },
        )
        for (read in reads) {
            val replayed = read()
            replayed.snapshot.assert().isNull()
            replayed.tail.assertPage(appended, from = 1)
        }
        snapshots.save(snapshot("long", OLD)).written.assert().isTrue()
        for (read in reads) {
            val loaded = read()
            loaded.snapshot?.version.assert().isEqualTo(OLD)
            loaded.tail.assertPage(appended, from = OLD)
        }
    }

    /**
     * Removing a committed middle entry leaves a hole in the partition's sequences and in the aggregate's versions:
     * a partition tail delivers up to the hole and stops there rather than stepping over it, while reads by aggregate
     * continue past the missing version so callers (kernel commands, state reads, exporter) detect the version gap and
     * report incomplete history.
     */
    @Test
    fun `removing a committed entry stalls tail at the hole and leaves the version gap visible to reads`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            val first = stream("a", 1)
            val middle = stream("a", 2)
            val third = stream("a", 3)
            val pos1 = (log.append(first) as AppendOutcome.Committed).position
            val pos2 = (log.append(middle) as AppendOutcome.Committed).position
            val pos3 = (log.append(third) as AppendOutcome.Committed).position
            // Settle any open sequence block before deleting entry 2 so the hole lies in settled history; the case
            // below leaves the block open.
            log.handedOff(0)
            val trailing = stream("b", 1)
            val pos4 = (log.append(trailing) as AppendOutcome.Committed).position

            Assumptions.assumeTrue(removeEntry(log, LogEntry(pos2, middle, null)), NOT_REMOVED)

            val snapshots = createSnapshots(context)
            val readers = if (opensOneStorePerContext) listOf(log, createLog(context, 1)) else listOf(log)
            // Run the stall-at-hole tail checks across all readers concurrently so a multi-second wait runs once.
            coroutineScope {
                readers.map { reader -> async { assertTailStallsAtHole(reader, pos1, pos2, pos3) } }.awaitAll()
            }
            for (reader in readers) {
                assertReadsExposeHole(reader, first, pos1, pos3, trailing.ref, pos4)
            }

            if (snapshots != null) {
                snapshots.save(snapshot("a", 1)).written.assert().isTrue()
                for (reader in readers) {
                    reader.snapshotTail(first.ref, snapshots, earlier = 1).tail.streams.map { it.version }.assert()
                        .describedAs("snapshotTail from v1 exposes version gap")
                        .containsExactly(1, 3)
                }
                snapshots.save(snapshot("a", 2)).written.assert().isTrue()
                for (reader in readers) {
                    reader.snapshotTail(first.ref, snapshots, earlier = 1).tail.let { tail ->
                        tail.streams.map { it.version }.assert()
                            .describedAs("snapshotTail from missing v2 exposes later versions")
                            .containsExactly(3)
                        tail.earlier.map { it.version }.assert().containsExactly(1)
                    }
                }
            }
        }

    /**
     * The same of an entry removed while the block its sequence came from is still open (#11581): a log that numbers its
     * streams from blocks closes, from another node's tail, what an abandoned write left in one, and must not take the
     * lost entry for such a write. The aggregate's later version tells the two apart. An aggregate's last version
     * removed from an open block leaves no such trace, so no case asks for it ([removeEntry]).
     */
    @Test
    fun `removing a committed entry from an open block stalls tail at the hole and leaves the version gap visible to reads`(): Unit =
        runBlocking {
            val log = createLog(partitions = 1)
            val first = stream("a", 1)
            val middle = stream("a", 2)
            val pos1 = (log.append(first) as AppendOutcome.Committed).position
            val pos2 = (log.append(middle) as AppendOutcome.Committed).position
            val pos3 = (log.append(stream("a", 3)) as AppendOutcome.Committed).position
            // Never handed off: the block stays open.
            Assumptions.assumeTrue(removeEntry(log, LogEntry(pos2, middle, null)), NOT_REMOVED)

            val readers = if (opensOneStorePerContext) listOf(log, createLog(context, 1)) else listOf(log)
            coroutineScope {
                readers.map { reader -> async { assertTailStallsAtHole(reader, pos1, pos2, pos3) } }.awaitAll()
            }
            for (reader in readers) {
                reader.read(first.ref).toList().map { it.version }.assert()
                    .describedAs("read exposes version gap")
                    .containsExactly(1, 3)
            }
        }

    private suspend fun assertTailStallsAtHole(
        reader: EventLog,
        pos1: LogPosition,
        pos2: LogPosition,
        pos3: LogPosition,
    ) {
        withTimeout(tailTimeout) { reader.tail(0).first() }.position.assert().isEqualTo(pos1)
        coroutineScope {
            val pastHole = async { withTimeoutOrNull(holeStallWait) { reader.tail(0).take(2).toList() } }
            val afterFirst = async {
                withTimeoutOrNull(holeStallWait) { reader.tail(0, after = pos1.sequence).first() }
            }
            pastHole.await().assert()
                .describedAs("tail must stop at missing sequence ${pos2.sequence}, never skip to ${pos3.sequence}")
                .isNull()
            afterFirst.await().assert()
                .describedAs("tail after ${pos1.sequence} must stop at missing sequence ${pos2.sequence}")
                .isNull()
        }
    }

    /** That [reader] gives the versions 1, which is [v1], and 3 of an aggregate whose version 2 was removed. */
    private suspend fun assertReadsExposeHole(
        reader: EventLog,
        v1: EventStreamRecord,
        pos1: LogPosition,
        pos3: LogPosition,
        trailingRef: AggregateRef,
        pos4: LogPosition,
    ) {
        val ref = v1.ref
        // Reads by aggregate expose the gap (1, 3) rather than truncating at 1 as if history ended there.
        reader.read(ref).toList().map { it.version }.assert()
            .describedAs("read exposes version gap")
            .containsExactly(1, 3)
        reader.readEntries(ref).toList().let { entries ->
            entries.map { it.stream.version }.assert().describedAs("readEntries exposes version gap")
                .containsExactly(1, 3)
            entries.map { it.position }.assert().containsExactly(pos1, pos3)
        }
        reader.readTail(ref, fromVersion = 1, earlier = 0).streams.map { it.version }.assert()
            .describedAs("readTail from v1 exposes version gap")
            .containsExactly(1, 3)
        reader.readTail(ref, fromVersion = 2, earlier = 1).let { tail ->
            tail.streams.map { it.version }.assert()
                .describedAs("readTail from missing version exposes later versions")
                .containsExactly(3)
            tail.earlier.map { it.version }.assert().containsExactly(1)
        }
        // The earlier requests are counted as the streams are: past the hole, the next one before it is taken.
        reader.readTail(ref, fromVersion = 3, earlier = 1).let { tail ->
            tail.streams.map { it.version }.assert().containsExactly(3)
            tail.earlier.map { it.version }.assert()
                .describedAs("readTail counts earlier requests past the missing version")
                .isEqualTo(listOf(1))
            tail.earlier.single().requestId.assert().isEqualTo(v1.requestId)
        }
        reader.positionOf(ref, 1).assert().isEqualTo(pos1)
        reader.positionOf(ref, 2).assert().isNull()
        reader.positionOf(ref, 3).assert().isEqualTo(pos3)
        reader.positionOf(trailingRef, 1).assert().isEqualTo(pos4)
    }

    /** Appends an aggregate [id] of more than two pages, and one stream of another, which no page of it takes. */
    private suspend fun EventLog.appendLong(id: String): List<EventStreamRecord> {
        val appended = (1..2 * VersionPages.SIZE + 5).map { stream(id, it) }
        appended.chunked(APPEND_GROUP).forEach { group ->
            appendAll(group.map { Append.of(it) }).assert().allMatch { it is AppendOutcome.Committed }
        }
        append(stream("other-$id", 1))
        return appended
    }

    /**
     * Asserts this is one page of [appended], in version order from version [from], with the request keys of the
     * [EARLIER] streams before it, or of all there are, the latest first.
     */
    private fun AggregateTail.assertPage(appended: List<EventStreamRecord>, from: Int) {
        val page = appended.subList(from - 1, from - 1 + VersionPages.SIZE)
        streams.map { it.version }.assert().isEqualTo(page.map { it.version })
        streams.first().assertSameAs(page.first())
        streams.last().assertSameAs(page.last())
        val keys = appended.take(from - 1).takeLast(EARLIER).asReversed().map { CommittedRequest.of(it) }
        earlier.assert().isEqualTo(keys)
    }

    private companion object {
        /** The version of an old snapshot, more than [EARLIER] streams into its aggregate. */
        const val OLD = 10

        /** The request keys a tail read asks for before the tail. */
        const val EARLIER = 5

        /** Why a missing-entry case is skipped. */
        const val NOT_REMOVED =
            "removeEntry returned false: this backend's store cannot remove a committed entry directly."
    }
}
