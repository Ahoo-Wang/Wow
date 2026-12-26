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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * Stale snapshot verification across the kernel's command path (#8768) and history reads (#8771): a snapshot from a
 * history the log lost to a point-in-time restore must not be adopted once the new history reaches its version.
 */
class StaleSnapshotVerificationTest {
    private class CountingLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var streamsRead = 0

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
            delegate.read(ref, fromVersion, toVersion).onEach { streamsRead++ }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail =
            delegate.readTail(ref, fromVersion, earlier).also { streamsRead += it.streams.size }
    }

    private class Restored(
        val kernel: Kernel,
        val snapshots: InMemorySnapshotStore,
        val log: CountingLog,
    )

    private val codec = EventCodec()
    private val ref = cartModel.type.ref("tenant", "cart-1")
    private val owned = Scope("alice", "space-a")
    private val alice = Operator.of("alice", "tenant")
    private val bob = Operator.of("bob", "tenant")
    private var sequence = 0

    private suspend fun send(
        kernel: Kernel,
        body: Any,
        scope: Scope = Scope.NONE,
        operator: Operator? = null,
    ): CommandOutcome = kernel.execute(
        cartModel,
        Command("c-${++sequence}", "r-$sequence", ref, body, scope = scope, operator = operator, caller = clerk),
    )

    private suspend fun warningsOf(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(Kernel::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    /**
     * A cart's history before a point-in-time restore (v1 CreateCart, v2 AddItem apple, v3 AddItem pear at t=9_000),
     * brought back to v1..v2 (t=1_000, 2_000), leaving the lost history's v3 snapshot in the store when [stale] is
     * true.
     */
    private suspend fun restoredBehind(
        stale: Boolean,
        change: (SnapshotRecord) -> SnapshotRecord = { it },
    ): Restored {
        var now = 1_000L
        val before = InMemoryEventLog()
        val original = Kernel(before, codec, clock = { now })
        send(original, CreateCart("ahoo"), scope = owned, operator = alice)
        now = 2_000L
        send(original, AddItem("apple", 1), operator = alice)
        now = 9_000L
        val third = send(original, AddItem("pear", 2), operator = alice) as CommandOutcome.Committed
        val snapshots = InMemorySnapshotStore()
        if (stale) {
            val lost = codec.snapshotOf(
                cartModel,
                ref,
                third.state as CartState,
                3,
                third.stream.scope,
                firstEventTime = 1_000L,
                lastEventTime = third.stream.commitTime,
                operator = third.stream.operator,
                firstOperator = alice,
            )
            snapshots.save(change(lost))
        }
        val restored = CountingLog()
        before.read(ref, 1, 2).toList().forEach { restored.append(it, null) }
        var restoredNow = 3_000L
        val kernel = Kernel(
            log = restored,
            codec = codec,
            clock = { restoredNow.also { restoredNow += 1_000L } },
            snapshots = snapshots,
        )
        return Restored(kernel, snapshots, restored)
    }

    @Test
    fun `control with no stale snapshot rejects a third product and matching snapshots stay on the tail`(): Unit =
        runTest {
            val restored = restoredBehind(stale = false)
            val third = send(restored.kernel, AddItem("plum", 5), operator = alice) as CommandOutcome.Committed
            send(restored.kernel, AddItem("pear", 2), operator = alice)
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            // Saving a matching snapshot at version 3 serves subsequent commands from the tail alone.
            restored.snapshots.save(
                codec.snapshotOf(
                    cartModel,
                    ref,
                    third.state as CartState,
                    3,
                    third.stream.scope,
                    firstEventTime = 1_000L,
                    lastEventTime = third.stream.commitTime,
                    operator = third.stream.operator,
                    firstOperator = alice,
                ),
            )
            restored.log.streamsRead = 0
            val warnings = warningsOf {
                send(restored.kernel, AddItem("apple", 2), operator = alice)
                    .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            }
            restored.log.streamsRead.assert().isEqualTo(1)
            warnings.assert().isEmpty()
        }

    @Test
    fun `a snapshot of a lost history is ignored on the command path once the new history reaches its version`(): Unit =
        runTest {
            val restored = restoredBehind(stale = true)
            val warnings = warningsOf {
                val first = send(restored.kernel, AddItem("plum", 5), operator = alice) as CommandOutcome.Committed
                first.stream.version.assert().isEqualTo(3)
                // New history holds {apple=1, plum=5}; stale v3 snapshot holds {apple=1, pear=2}.
                val second = send(restored.kernel, AddItem("pear", 2), operator = alice)
                second.assert().isInstanceOf(CommandOutcome.Rejected::class.java)
            }
            warnings.any { "beyond its log" in it }.assert().isTrue()
            warnings.any { "does not match its log" in it }.assert().isTrue()
            warnings.forEach { message ->
                message.assert().doesNotContain("pear")
                message.assert().doesNotContain("plum")
            }
        }

    @Test
    fun `a stale snapshot's scope, deleted mark, or operator mismatch is never adopted on the command path`(): Unit =
        runTest {
            // Different scope, same commit time (3_000L) and operator as the new v3 stream.
            val wrongScope = restoredBehind(stale = true) {
                it.copyWith(scope = Scope("other-owner", "other-space"), lastEventTime = 3_000L)
            }
            send(wrongScope.kernel, AddItem("plum", 5), operator = alice)
            val afterScope = send(wrongScope.kernel, AddItem("apple", 1), operator = alice) as CommandOutcome.Committed
            afterScope.stream.scope.assert().isEqualTo(owned)
            (afterScope.state as CartState).items.assert().isEqualTo(mapOf("apple" to 2, "plum" to 5))

            // Deleted in the lost history (different commitTime); live in the restored log.
            val wrongDeleted = restoredBehind(stale = true) { it.copyWith(deleted = true) }
            send(wrongDeleted.kernel, AddItem("plum", 5), operator = alice)
            val afterDeleted =
                send(wrongDeleted.kernel, AddItem("apple", 1), operator = alice) as CommandOutcome.Committed
            afterDeleted.deleted.assert().isFalse()
            (afterDeleted.state as CartState).items.assert().isEqualTo(mapOf("apple" to 2, "plum" to 5))

            // Different operator, same commit time and scope as the new v3 stream.
            val wrongOperator = restoredBehind(stale = true) {
                it.copyWith(lastEventTime = 3_000L, operator = bob)
            }
            send(wrongOperator.kernel, AddItem("plum", 5), operator = alice)
            send(wrongOperator.kernel, AddItem("pear", 2), operator = alice)
                .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        }

    @Test
    fun `stateAt version, stateAt instant, and trace ignore a stale snapshot and answer the log`(): Unit = runTest {
        val restored = restoredBehind(stale = true)
        send(restored.kernel, AddItem("plum", 5), operator = alice)
        send(restored.kernel, CheckStock("mango"), operator = alice)
        val stale = restored.snapshots.load(ref)!!

        val atThree = restored.kernel.stateAt(cartModel, ref, 3, stale)!!
        (atThree.state as CartState).items.assert().isEqualTo(mapOf("apple" to 1, "plum" to 5))
        atThree.fromSnapshot.assert().isFalse()
        atThree.first.assert().isEqualTo(FirstCommit(1_000L, alice))

        val atHead = restored.kernel.stateAt(cartModel, ref, Instant.MAX, stale)!!
        (atHead.state as CartState).items.assert().isEqualTo(mapOf("apple" to 1, "plum" to 5, "mango" to 0))
        atHead.fromSnapshot.assert().isFalse()
        atHead.first.assert().isEqualTo(FirstCommit(1_000L, alice))

        val trace = restored.kernel.trace(cartModel, ref, 4, 4, 1, stale)
        trace.single().state["items"]["plum"].asInt().assert().isEqualTo(5)
        trace.single().state["items"].has("pear").assert().isFalse()
    }

    @Test
    fun `control stateAt and trace use a matching snapshot without replaying from version 1`(): Unit = runTest {
        val restored = restoredBehind(stale = false)
        val third = send(restored.kernel, AddItem("plum", 5), operator = alice) as CommandOutcome.Committed
        send(restored.kernel, CheckStock("mango"), operator = alice)
        val valid = codec.snapshotOf(
            cartModel,
            ref,
            third.state as CartState,
            3,
            third.stream.scope,
            firstEventTime = 1_000L,
            lastEventTime = third.stream.commitTime,
            operator = third.stream.operator,
            firstOperator = alice,
        )

        restored.log.streamsRead = 0
        val atThree = restored.kernel.stateAt(cartModel, ref, 3, valid)!!
        (atThree.state as CartState).items.assert().isEqualTo(mapOf("apple" to 1, "plum" to 5))
        atThree.fromSnapshot.assert().isTrue()
        atThree.first.assert().isEqualTo(FirstCommit(1_000L, alice))
        restored.log.streamsRead.assert().isEqualTo(1)

        restored.log.streamsRead = 0
        val atHead = restored.kernel.stateAt(cartModel, ref, Instant.MAX, valid)!!
        (atHead.state as CartState).items.assert().isEqualTo(mapOf("apple" to 1, "plum" to 5, "mango" to 0))
        restored.log.streamsRead.assert().isEqualTo(2)

        restored.log.streamsRead = 0
        val trace = restored.kernel.trace(cartModel, ref, 4, 4, 1, valid)
        trace.single().state["items"]["plum"].asInt().assert().isEqualTo(5)
        restored.log.streamsRead.assert().isEqualTo(2)
    }

    @Test
    fun `snapshotMatches checks ref, version, commitTime, scope, and operator`(): Unit = runTest {
        val restored = restoredBehind(stale = false)
        val third = send(restored.kernel, AddItem("plum", 5), operator = alice) as CommandOutcome.Committed
        val stream = third.stream
        val matching = codec.snapshotOf(
            cartModel,
            ref,
            third.state as CartState,
            stream.version,
            stream.scope,
            firstEventTime = 1_000L,
            lastEventTime = stream.commitTime,
            operator = stream.operator,
            firstOperator = alice,
        )
        restored.kernel.snapshotMatches(matching, stream).assert().isTrue()
        restored.kernel.snapshotMatches(matching.copyWith(ref = cartModel.type.ref("tenant", "other")), stream)
            .assert().isFalse()
        restored.kernel.snapshotMatches(matching.copyWith(version = 2), stream).assert().isFalse()
        restored.kernel.snapshotMatches(matching.copyWith(lastEventTime = stream.commitTime + 1), stream)
            .assert().isFalse()
        restored.kernel.snapshotMatches(matching.copyWith(scope = Scope("bob", null)), stream).assert().isFalse()
        restored.kernel.snapshotMatches(matching.copyWith(operator = bob), stream).assert().isFalse()

        // Kernel.fromSnapshot verifies & evolves an already-decoded snapshot and rejects invalid ref/until.
        val decoded = restored.kernel.snapshotState(cartModel, matching)!!
        restored.kernel.fromSnapshot(cartModel, matching, decoded, 3)!!.version.assert().isEqualTo(3)
        restored.kernel.fromSnapshot(cartModel, matching, decoded, 4).assert().isNull()
        val otherModel = aggregate<CartState>("example", "other") { initial { CartState(it.id) } }
        runCatching { restored.kernel.fromSnapshot(otherModel, matching, decoded, 3) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
        runCatching { restored.kernel.fromSnapshot(cartModel, matching, decoded, 2) }.exceptionOrNull()
            .assert().isInstanceOf(IllegalArgumentException::class.java)
    }
}
