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

package me.ahoo.wow.runtime.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.FirstCommit
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stale snapshot verification in [SharedStateReader] (#8771): a stored snapshot at, right before, or earlier than the
 * stream's version must never be adopted or evolved when it disagrees with the log, while a matching snapshot at the
 * stream's version is verified in memory with zero log reads.
 */
class StaleSnapshotSharedStateTest {
    class Bag {
        var items: List<String> = emptyList()

        init {
            instances.incrementAndGet()
        }
    }

    data class Packed(val items: List<String>)

    private class CountingLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var streamsRead = 0

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).onEach { streamsRead++ }
    }

    private val codec = EventCodec()
    private val bagModel = aggregate<Bag>("snapbag", "bag") {
        initial { Bag() }
        decide<Packed>(Creation.ALLOWED) { _, body -> Decision.events(Packed(body.items)) }
        evolve<Packed> { items = items + it.items }
    }
    private val type: AggregateType = bagModel.type
    private val ref: AggregateRef = type.ref("t", "bag-1")
    private val scope = Scope("alice", null)

    private suspend fun restoredLog(): CountingLog {
        val log = CountingLog()
        listOf("apple", "pear", "mango", "kiwi", "plum").forEachIndexed { index, item ->
            val version = index + 1
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = version,
                    commandId = "cmd-$version",
                    requestId = "req-$version",
                    commandType = "snapbag.bag.Pack",
                    commitTime = 1_000L * version,
                    events = listOf(codec.encode(bagModel, Packed(listOf(item)))),
                    scope = scope,
                    operator = Operator.of("op-$version", "t"),
                    appendId = "append-$version",
                ),
            )
        }
        return log
    }

    private fun lostSnapshotAtThree(): SnapshotRecord = codec.snapshotOf(
        bagModel,
        ref,
        Bag().apply { items = listOf("lost") },
        3,
        scope,
        firstEventTime = 500L,
        lastEventTime = 9_000L,
        appendId = "append-lost",
        operator = Operator.of("op-3", "t"),
        firstOperator = Operator.of("lost-creator", "t"),
    )

    private fun validSnapshotAtThree(): SnapshotRecord = codec.snapshotOf(
        bagModel,
        ref,
        Bag().apply { items = listOf("apple", "pear", "mango") },
        3,
        scope,
        firstEventTime = 1_000L,
        lastEventTime = 3_000L,
        appendId = "append-3",
        operator = Operator.of("op-3", "t"),
        firstOperator = Operator.of("op-1", "t"),
    )

    private suspend fun readAfter(
        version: Int,
        snapshots: InMemorySnapshotStore,
        log: CountingLog? = null,
        views: SharedStates = SharedStates(codec, mapOf(READER to setOf(type))),
        rejected: MutableList<Pair<AggregateRef, SnapshotRejected.Reason?>> = ArrayList(),
    ): Pair<SerializedState, SerializedState?> {
        val activeLog = log ?: restoredLog()
        val kernel = Kernel(activeLog, codec, discarded = { ref, reason -> rejected += ref to reason })
        val reader = SharedStateReader(READER, listOf(bagModel), kernel, codec, views, snapshots)
        val stream = activeLog.read(ref, version, version).toList().single()
        activeLog.streamsRead = 0
        val read = reader.read(stream)
        return read to views.get(stream)
    }

    private fun SerializedState.items(): List<String> = codec.decodeState(bagModel, state).items

    @Test
    fun `control matching snapshot at the stream's version is verified in memory with zero log reads`(): Unit =
        runBlocking {
            val log = restoredLog()
            val snapshots = InMemorySnapshotStore().apply { save(validSnapshotAtThree()) }
            val (read, shared) = readAfter(3, snapshots, log)
            read.items().assert().containsExactly("apple", "pear", "mango")
            read.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
            shared!!.items().assert().containsExactly("apple", "pear", "mango")
            log.streamsRead.assert().isEqualTo(0)
        }

    @Test
    fun `a matching snapshot at the stream's version that does not fit falls back to an earlier view or replay`(): Unit =
        runBlocking {
            val snapshots = InMemorySnapshotStore().apply {
                save(validSnapshotAtThree().copyWith(schemaFingerprint = "other-schema"))
            }
            val (replayed, _) = readAfter(3, snapshots)
            replayed.items().assert().containsExactly("apple", "pear", "mango")
        }

    @Test
    fun `a stale snapshot at the stream's version is ignored, reported via kernel, and replayed from the log`():
        Unit = runBlocking {
        val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
        val rejected = ArrayList<Pair<AggregateRef, SnapshotRejected.Reason?>>()
        LoggedEvents.of<Kernel>().use { logged ->
            val (read, shared) = readAfter(3, snapshots, rejected = rejected)
            read.items().assert().containsExactly("apple", "pear", "mango")
            read.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
            shared!!.items().assert().containsExactly("apple", "pear", "mango")
            logged.messages.any { "does not match its log" in it }.assert().isTrue()
            rejected.assert().containsExactly(ref to SnapshotRejected.Reason.DIVERGED)
        }
    }

    @Test
    fun `an undecodable snapshot is rejected and reported via kernel on both same-version and earlier paths`():
        Unit = runBlocking {
        val corrupt = InMemorySnapshotStore().apply { save(validSnapshotAtThree().copyWith(state = "{bad")) }
        val sameVersionRejected = ArrayList<Pair<AggregateRef, SnapshotRejected.Reason?>>()
        val (atThree, _) = readAfter(3, corrupt, rejected = sameVersionRejected)
        atThree.items().assert().containsExactly("apple", "pear", "mango")
        sameVersionRejected.assert().containsExactly(ref to SnapshotRejected.Reason.UNDECODABLE)

        val earlierRejected = ArrayList<Pair<AggregateRef, SnapshotRejected.Reason?>>()
        val (atFour, _) = readAfter(4, corrupt, rejected = earlierRejected)
        atFour.items().assert().containsExactly("apple", "pear", "mango", "kiwi")
        earlierRejected.assert().containsExactly(ref to SnapshotRejected.Reason.UNDECODABLE)
    }

    /** It looked at the snapshot before it waited, and rebuilds the state itself once the other's rebuild failed. */
    @Test
    fun `a reader that waits for a rebuild that fails tells of its stale snapshot once`(): Unit = runBlocking {
        val log = restoredLog()
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val down = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                flow<EventStreamRecord> {
                    reading.complete(Unit)
                    release.await()
                    throw StorageUnavailableException("The log is down.")
                }
        }
        val views = SharedStates(codec, mapOf(OTHER_READER to setOf(type), READER to setOf(type)))
        val leader = SharedStateReader(OTHER_READER, listOf(bagModel), Kernel(down, codec), codec, views)
        val rejected = ArrayList<Pair<AggregateRef, SnapshotRejected.Reason?>>()
        val kernel = Kernel(log, codec, discarded = { ref, reason -> rejected += ref to reason })
        val waiting = SharedStateReader(READER, listOf(bagModel), kernel, codec, views)
        val third = log.read(ref, 3, 3).toList().single()

        val failed = async { runCatching { leader.read(third) } }
        reading.await()
        val read = async { waiting.read(third, lostSnapshotAtThree()) }
        while (rejected.isEmpty()) yield()
        views.rebuilds.assert().isEqualTo(1)
        release.complete(Unit)

        failed.await().isFailure.assert().isTrue()
        read.await().items().assert().containsExactly("apple", "pear", "mango")
        rejected.assert().containsExactly(ref to SnapshotRejected.Reason.DIVERGED)
    }

    /** A reader of another store than the kernel's names who is told: the kernel would take it for its own store's. */
    @Test
    fun `a reader tells whom it is given of a snapshot it gives up, on each path, and not the kernel's`(): Unit =
        runBlocking {
            val log = restoredLog()
            val byKernel = ArrayList<Pair<AggregateRef, SnapshotRejected.Reason?>>()
            val kernel = Kernel(log, codec, discarded = { ref, reason -> byKernel += ref to reason })
            val told = ArrayList<SnapshotRejected.Reason?>()
            suspend fun read(version: Int, snapshot: SnapshotRecord) {
                val views = SharedStates(codec, mapOf(READER to setOf(type)))
                val reader = SharedStateReader(
                    READER,
                    listOf(bagModel),
                    kernel,
                    codec,
                    views,
                    rejected = { _, reason -> told += reason },
                )
                reader.read(log.read(ref, version, version).toList().single(), snapshot)
            }
            read(3, lostSnapshotAtThree())
            read(4, lostSnapshotAtThree())
            read(4, validSnapshotAtThree().copyWith(state = "{bad"))
            told.assert().containsExactly(
                SnapshotRejected.Reason.DIVERGED,
                SnapshotRejected.Reason.DIVERGED,
                SnapshotRejected.Reason.UNDECODABLE,
            )
            byKernel.assert().isEmpty()
        }

    @Test
    fun `a stale snapshot at the version before or earlier is neither evolved nor shared`(): Unit = runBlocking {
        val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }

        // Version right after stale snapshot (v3 -> v4).
        val (atFour, sharedFour) = readAfter(4, snapshots)
        atFour.items().assert().containsExactly("apple", "pear", "mango", "kiwi")
        atFour.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
        sharedFour!!.items().assert().containsExactly("apple", "pear", "mango", "kiwi")

        // Gap after stale snapshot (v3 -> v5).
        val (atFive, sharedFive) = readAfter(5, snapshots)
        atFive.items().assert().containsExactly("apple", "pear", "mango", "kiwi", "plum")
        atFive.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
        sharedFive!!.items().assert().containsExactly("apple", "pear", "mango", "kiwi", "plum")
    }

    @Test
    fun `a stale snapshot at the stream's version falls back to an earlier verified view when present`(): Unit =
        runBlocking {
            val log = restoredLog()
            val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
            val views = SharedStates(codec, mapOf(READER to setOf(type)))
            views.put(
                ref,
                SerializedState(
                    1,
                    codec.stateText(Bag().apply { items = listOf("apple") }),
                    scope,
                    first = FirstCommit(1_000L, Operator.of("op-1", "t")),
                ),
            )
            val (read, _) = readAfter(3, snapshots, log, views)
            read.items().assert().containsExactly("apple", "pear", "mango")
            read.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
            // Evolved from the verified view at v1 (streams 2 and 3), not replayed from v1.
            log.streamsRead.assert().isEqualTo(2)
        }

    @Test
    fun `a snapshot of another aggregate is ignored by read with snapshot`(): Unit = runBlocking {
        val log = restoredLog()
        val views = SharedStates(codec, mapOf(READER to setOf(type)))
        val reader = SharedStateReader(READER, listOf(bagModel), Kernel(log, codec), codec, views)
        val other = validSnapshotAtThree().copyWith(ref = type.ref("t", "other-bag"))
        val stream = log.read(ref, 3, 3).toList().single()
        reader.read(stream, other).items().assert().containsExactly("apple", "pear", "mango")
    }

    @Test
    fun `a stale snapshot before the stream falls back to an earlier trusted view instead of replaying from 1`(): Unit =
        runBlocking {
            val log = CountingLog()
            (1..12).forEach { version ->
                log.append(
                    EventStreamRecord(
                        ref = ref,
                        version = version,
                        commandId = "cmd-$version",
                        requestId = "req-$version",
                        commandType = "snapbag.bag.Pack",
                        commitTime = 1_000L * version,
                        events = listOf(codec.encode(bagModel, Packed(listOf("i-$version")))),
                        scope = scope,
                        operator = Operator.of("op-$version", "t"),
                        appendId = "append-$version",
                    ),
                )
            }
            // Trusted view at v2, stale snapshot at v7 (lost history), reading stream v12.
            val views = SharedStates(codec, mapOf(READER to setOf(type)))
            views.put(
                ref,
                SerializedState(
                    2,
                    codec.stateText(Bag().apply { items = listOf("i-1", "i-2") }),
                    scope,
                    first = FirstCommit(1_000L, Operator.of("op-1", "t")),
                ),
            )
            val staleAtSeven = codec.snapshotOf(
                bagModel,
                ref,
                Bag().apply { items = listOf("lost") },
                7,
                scope,
                firstEventTime = 500L,
                lastEventTime = 99_000L,
                appendId = "append-lost",
                operator = Operator.of("op-7", "t"),
            )
            val snapshots = InMemorySnapshotStore().apply { save(staleAtSeven) }
            val (read, _) = readAfter(12, snapshots, log, views)
            read.items().assert().containsExactly(*(1..12).map { "i-$it" }.toTypedArray())
            read.first.assert().isEqualTo(FirstCommit(1_000L, Operator.of("op-1", "t")))
            // Stream 7 proved the snapshot stale (1 stream), then streams 3..12 evolved from trusted view@2 (10 streams):
            // streams 1 and 2 were never replayed.
            log.streamsRead.assert().isEqualTo(11)
        }

    @Test
    fun `a stale snapshot triggering a multi-page replay is governed by the replay gate with the true stream count`():
        Unit = runBlocking {
        val total = VersionPages.SIZE + 2
        val log = CountingLog()
        (1..total).forEach { version ->
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = version,
                    commandId = "cmd-$version",
                    requestId = "req-$version",
                    commandType = "snapbag.bag.Pack",
                    commitTime = 1_000L * version,
                    events = listOf(codec.encode(bagModel, Packed(listOf("i-$version")))),
                    scope = scope,
                    operator = Operator.of("op-$version", "t"),
                    appendId = "append-$version",
                ),
            )
        }
        val staleNearHead = codec.snapshotOf(
            bagModel,
            ref,
            Bag().apply { items = listOf("lost") },
            total - 1,
            scope,
            firstEventTime = 500L,
            lastEventTime = 999_999L,
            appendId = "append-lost",
            operator = Operator.of("op-${total - 1}", "t"),
        )
        val snapshots = InMemorySnapshotStore().apply { save(staleNearHead) }
        val gated = AtomicInteger()
        val refusingGate = object : ReplayGate {
            override suspend fun <T> replay(ref: AggregateRef, read: suspend () -> T): T {
                gated.incrementAndGet()
                throw StorageBusyException("The log's store runs as many queries as it allows at once.")
            }
        }
        val views = SharedStates(codec, mapOf(READER to setOf(type)), gate = refusingGate)
        val reader = SharedStateReader(READER, listOf(bagModel), Kernel(log, codec), codec, views, snapshots)
        val headStream = log.read(ref, total, total).toList().single()
        assertThrows<StorageBusyException> { runBlocking { reader.read(headStream) } }
        gated.get().assert().isEqualTo(1)
    }

    @Test
    fun `a valid earlier snapshot is deserialized once when rebuilding a later stream`(): Unit = runBlocking {
        val log = restoredLog()
        val snapshots = InMemorySnapshotStore().apply { save(validSnapshotAtThree()) }
        val views = SharedStates(codec, mapOf(READER to setOf(type)))
        val reader = SharedStateReader(READER, listOf(bagModel), Kernel(log, codec), codec, views, snapshots)
        val fifth = log.read(ref, 5, 5).toList().single()

        instances.set(0)
        val read = reader.read(fifth)
        // One Bag instance decoded from the snapshot (baseOf -> Base.Unverified -> Kernel.fromSnapshot), never two.
        instances.get().assert().isEqualTo(1)
        read.items().assert().containsExactly("apple", "pear", "mango", "kiwi", "plum")
    }

    private companion object {
        const val READER = "stale-snap-reader"
        const val OTHER_READER = "other-reader"
        val instances = AtomicInteger()
    }
}
