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

package me.ahoo.wow.kernel

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Inter-node wall-clock skew (#11568): snapshot creation, matching, and incremental sourcing when a later stream's
 * commit time is earlier than version 1's (or than an existing snapshot's last event time).
 */
class SnapshotClockSkewTest {
    private class CountingLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var streamsRead = 0

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).onEach { streamsRead++ }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            delegate.readTail(ref, fromVersion, earlier).also { streamsRead += it.streams.size }
    }

    private val codec = EventCodec()
    private val ref = cartModel.type.ref("tenant", "cart-skew")
    private val owned = Scope("alice", "space")
    private var sequence = 0

    private suspend fun send(kernel: Kernel, body: Any, scope: Scope = Scope.NONE): CommandOutcome.Committed =
        kernel.execute(
            cartModel,
            Command("c-${++sequence}", "r-$sequence", ref, body, scope = scope, caller = clerk),
        ) as CommandOutcome.Committed

    @Test
    fun `EventCodec snapshotOf builds and matches snapshots across 2-event and 3-event clock skew`() = runTest {
        var now = 1_000L
        val log = InMemoryEventLog()
        val kernel = Kernel(log, codec, clock = { now })

        val v1 = send(kernel, CreateCart("ahoo"), owned)
        now = 995L
        val v2 = send(kernel, AddItem("apple", 1))
        now = 998L
        val v3 = send(kernel, AddItem("pear", 2))

        val snapV2 = codec.snapshotOf(
            cartModel,
            ref,
            v2.state as CartState,
            v2.stream.version,
            v2.stream.scope,
            firstEventTime = v1.stream.commitTime,
            lastEventTime = v2.stream.commitTime,
            appendId = v2.stream.appendId,
        )
        snapV2.firstEventTime.assert().isEqualTo(1_000L)
        snapV2.lastEventTime.assert().isEqualTo(995L)
        kernel.snapshotMatches(snapV2, v2.stream).assert().isTrue()
        // A restored log's stream is told by its append, whatever its commit time.
        kernel.snapshotMatches(snapV2, v2.stream.copyWith(appendId = "append-other")).assert().isFalse()
        kernel.snapshotMatches(snapV2, v2.stream.copyWith(commitTime = 996L)).assert().isTrue()

        val snapV3 = codec.snapshotOf(
            cartModel,
            ref,
            codec.stateText(v3.state as CartState),
            v3.stream.version,
            v3.stream.scope,
            firstEventTime = v1.stream.commitTime,
            lastEventTime = v3.stream.commitTime,
            appendId = v3.stream.appendId,
            access = codec.accessOf(cartModel, v3.state),
            leftOut = emptySet(),
        )
        snapV3.firstEventTime.assert().isEqualTo(1_000L)
        snapV3.lastEventTime.assert().isEqualTo(998L)
        kernel.snapshotMatches(snapV3, v3.stream).assert().isTrue()
    }

    @Test
    fun `a command goes on from a snapshot whose first and last commits are later than its own`() =
        runTest {
            var now = 1_000L
            val log = CountingLog()
            val snapshots = InMemorySnapshotStore()
            val kernel = Kernel(log, codec, snapshots = snapshots, clock = { now })

            val v1 = send(kernel, CreateCart("ahoo"), owned)
            now = 1_005L
            val v2 = send(kernel, AddItem("apple", 1))
            val snapV2 = codec.snapshotOf(
                cartModel,
                ref,
                v2.state as CartState,
                v2.stream.version,
                v2.stream.scope,
                firstEventTime = v1.stream.commitTime,
                lastEventTime = v2.stream.commitTime,
                appendId = v2.stream.appendId,
            )
            snapshots.save(snapV2)

            // Next command commits with clock < snapshot.firstEventTime (and < snapshot.lastEventTime).
            log.streamsRead = 0
            now = 995L
            val v3 = send(kernel, AddItem("pear", 2))
            // Loaded from v2 snapshot (verified against v2 stream alone) rather than replaying from v1.
            log.streamsRead.assert().isEqualTo(1)
            v3.first!!.eventTime.assert().isEqualTo(1_000L)
            v3.stream.commitTime.assert().isEqualTo(995L)

            val snapV3 = codec.snapshotOf(
                cartModel,
                ref,
                v3.state as CartState,
                v3.stream.version,
                v3.stream.scope,
                firstEventTime = v3.first.eventTime,
                lastEventTime = v3.stream.commitTime,
                appendId = v3.stream.appendId,
            )
            snapshots.save(snapV3)

            // The next command goes on from the skewed v3 snapshot, its own clock earlier still.
            log.streamsRead = 0
            now = 990L
            val v4 = send(kernel, AddItem("apple", 3))
            log.streamsRead.assert().isEqualTo(1)
            v4.first!!.eventTime.assert().isEqualTo(1_000L)
            v4.stream.commitTime.assert().isEqualTo(990L)
            val v4State = v4.state as CartState
            v4State.items.assert().isEqualTo(mapOf("apple" to 4, "pear" to 2))

            val snapV4 = codec.snapshotOf(
                cartModel,
                ref,
                v4State,
                v4.stream.version,
                v4.stream.scope,
                firstEventTime = v4.first.eventTime,
                lastEventTime = v4.stream.commitTime,
                appendId = v4.stream.appendId,
            )
            snapV4.firstEventTime.assert().isEqualTo(1_000L)
            snapV4.lastEventTime.assert().isEqualTo(990L)
            kernel.snapshotMatches(snapV4, v4.stream).assert().isTrue()
        }

    /**
     * The limit [Kernel.stateAt] by time declares: a read stops at the first commit after the time, in version order,
     * and one from a snapshot looks at the snapshot's own commit alone, so they differ only within the clock's step.
     */
    @Test
    fun `a state by time differs with a skewed snapshot only within the clock's step`() = runTest {
        var now = 1_000L
        val log = CountingLog()
        val kernel = Kernel(log, codec, clock = { now })
        val v1 = send(kernel, CreateCart("ahoo"), owned)
        now = 995L
        val v2 = send(kernel, AddItem("apple", 1))
        val snapshot = codec.snapshotOf(
            cartModel,
            ref,
            v2.state as CartState,
            v2.stream.version,
            v2.stream.scope,
            firstEventTime = v1.stream.commitTime,
            lastEventTime = v2.stream.commitTime,
            appendId = v2.stream.appendId,
        )
        suspend fun versionAt(millis: Long, from: SnapshotRecord? = null): Int? =
            kernel.stateAt(cartModel, ref, Instant.ofEpochMilli(millis), from)?.version

        // Before the step and from its end on, the snapshot changes no answer.
        versionAt(994L).assert().isNull()
        versionAt(994L, snapshot).assert().isNull()
        versionAt(1_000L).assert().isEqualTo(2)
        log.streamsRead = 0
        versionAt(1_000L, snapshot).assert().isEqualTo(2)
        log.streamsRead.assert().isEqualTo(1)

        // Within it, version 1 ends the replay before anything is folded, while the snapshot's own commit has passed.
        versionAt(995L).assert().isNull()
        versionAt(995L, snapshot).assert().isEqualTo(2)
    }
}
