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
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.VersionPages
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Version contiguity (`1, 2, 3, ...`, no skipped versions and no duplicate versions) enforced on every fold from the
 * log (#8755): commands refuse before deciding, and state reads fail, with an [IllegalStateException] naming the
 * aggregate and both versions and nothing of its data. A state read answers null (empty for a trace) only for what was
 * never committed.
 */
class BrokenHistoryTest {
    private val codec = EventCodec()
    private val ref = cartModel.type.ref("tenant", "cart-1")
    private val owned = Scope("alice", "space-a")
    private val alice = Operator.of("alice", "tenant")

    /**
     * An [EventLog] whose reads of [broken] return [served] filtered by version range, simulating a store that hands
     * out duplicate or skipped versions.
     */
    private class BrokenEventLog(
        private val broken: AggregateRef,
        var served: List<EventStreamRecord>,
        private val delegate: InMemoryEventLog = InMemoryEventLog(),
    ) : EventLog by delegate {
        val reads = mutableListOf<IntRange>()

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
            if (ref != broken) return delegate.read(ref, fromVersion, toVersion)
            reads += fromVersion..toVersion
            return served.filter { it.version in fromVersion..toVersion }.asFlow()
        }

        override suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail {
            if (ref != broken) return delegate.readTail(ref, fromVersion, earlier)
            val tail = served.filter { it.version >= fromVersion }.take(VersionPages.SIZE)
            val prior = served.filter { it.version < fromVersion }.takeLast(earlier).asReversed()
                .map(CommittedRequest::of)
            return AggregateTail.of(tail, prior)
        }
    }

    /** That [read] fails for the broken history of [ref], as [case], naming the aggregate and none of its data. */
    private inline fun assertBroken(case: String, read: () -> Unit) {
        val failure = runCatching(read).exceptionOrNull()
        failure.assert().describedAs(case).isInstanceOf(NonContiguousHistoryException::class.java)
        failure!!.message.assert().describedAs(case).contains(ref.toString()).contains("not contiguous")
            .doesNotContain("pear").doesNotContain("plum").doesNotContain("apple")
    }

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

    /** Produces four contiguous committed streams (v1..v4) at commit times 1000..4000, plus a duplicate v3 stream. */
    private suspend fun sampleStreams(): Sample {
        var now = 1_000L
        val log = InMemoryEventLog()
        val kernel = Kernel(log, codec, clock = { now })
        val c1 = kernel.execute(
            cartModel,
            Command("c-1", "r-1", ref, CreateCart("ahoo"), scope = owned, operator = alice),
        ) as CommandOutcome.Committed
        now = 2_000L
        val c2 = kernel.execute(
            cartModel,
            Command("c-2", "r-2", ref, AddItem("apple", 1), scope = owned, operator = alice),
        ) as CommandOutcome.Committed
        now = 3_000L
        val c3 = kernel.execute(
            cartModel,
            Command("c-3", "r-3", ref, AddItem("pear", 2), scope = owned, operator = alice),
        ) as CommandOutcome.Committed
        now = 4_000L
        val c4 = kernel.execute(
            cartModel,
            Command("c-4", "r-4", ref, AddItem("apple", 3), scope = owned, operator = alice),
        ) as CommandOutcome.Committed

        // A competing v3 stream (same version 3, different item) built from a forked v1..v2 log.
        val fork = InMemoryEventLog()
        fork.append(c1.stream, null)
        fork.append(c2.stream, null)
        val forkKernel = Kernel(fork, codec, clock = { 3_000L })
        val c3Dup = forkKernel.execute(
            cartModel,
            Command("c-3b", "r-3b", ref, AddItem("plum", 5), scope = owned, operator = alice),
        ) as CommandOutcome.Committed

        // A competing v2 stream at the same version 2.
        val fork2 = InMemoryEventLog()
        fork2.append(c1.stream, null)
        val fork2Kernel = Kernel(fork2, codec, clock = { 2_000L })
        val c2Dup = fork2Kernel.execute(
            cartModel,
            Command("c-2b", "r-2b", ref, AddItem("mango", 4), scope = owned, operator = alice),
        ) as CommandOutcome.Committed

        val snapV2 = codec.snapshotOf(
            cartModel,
            ref,
            c2.state as CartState,
            2,
            c2.stream.scope,
            firstEventTime = c1.stream.commitTime,
            lastEventTime = c2.stream.commitTime,
            appendId = c2.stream.appendId,
            operator = c2.stream.operator,
            firstOperator = alice,
        )
        return Sample(c1.stream, c2.stream, c2Dup.stream, c3.stream, c3Dup.stream, c4.stream, snapV2)
    }

    private class Sample(
        val v1: EventStreamRecord,
        val v2: EventStreamRecord,
        val v2Dup: EventStreamRecord,
        val v3: EventStreamRecord,
        val v3Dup: EventStreamRecord,
        val v4: EventStreamRecord,
        val snapV2: SnapshotRecord,
    )

    private fun countingModel(decided: AtomicInteger): AggregateModel<CartState> =
        aggregate<CartState>("example", "cart") {
            initial { CartState(it.id) }
            decide<CreateCart>(Creation.REQUIRED) { _, body ->
                decided.incrementAndGet()
                Decision.events(CartCreated(body.owner))
            }
            decide<AddItem>(Creation.ALLOWED) { _, body ->
                decided.incrementAndGet()
                Decision.events(ItemAdded(body.productId, body.quantity))
            }
            evolve<CartCreated> { owner = it.owner }
            evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
        }

    @Test
    fun `execute refuses before deciding on duplicate, skipped, or missing-first history, with or without snapshot`():
        Unit = runTest {
        val s = sampleStreams()
        val cases = listOf(
            Case("duplicate v3, no snapshot", listOf(s.v1, s.v2, s.v3, s.v3Dup), null, 4, 3),
            Case("missing v2, no snapshot", listOf(s.v1, s.v3), null, 2, 3),
            Case("missing v1, no snapshot", listOf(s.v2, s.v3), null, 1, 2),
            Case("matching v2 snapshot with duplicate v3 tail", listOf(s.v1, s.v2, s.v3, s.v3Dup), s.snapV2, 4, 3),
            Case("matching v2 snapshot with skipped v3 tail", listOf(s.v1, s.v2, s.v4), s.snapV2, 3, 4),
            Case("matching v2 snapshot with duplicate v2 tail", listOf(s.v1, s.v2, s.v2Dup), s.snapV2, 3, 2),
            Case("v2 snapshot over missing v2 falls back and refuses", listOf(s.v1, s.v3), s.snapV2, 2, 3),
        )
        for (case in cases) {
            val log = BrokenEventLog(ref, case.streams)
            val snapshots = case.snapshot?.let { snap -> InMemorySnapshotStore().also { it.save(snap) } }
            val decided = AtomicInteger(0)
            val model = countingModel(decided)
            val kernel = Kernel(log, codec, snapshots = snapshots)
            val failure = assertThrows<IllegalStateException> {
                kernel.execute(model, Command("c-new", "r-new", ref, AddItem("grape", 1), scope = owned))
            }
            decided.get().assert().describedAs(case.name).isZero()
            failure.message.assert().describedAs(case.name)
                .contains(ref.toString())
                .contains("${case.expected}")
                .contains("${case.actual}")
        }
    }

    @Test
    fun `executeBatch refuses before deciding on non-contiguous history`(): Unit = runTest {
        val s = sampleStreams()
        for ((streams, expected, actual) in listOf(
            Triple(listOf(s.v1, s.v3), 2, 3),
            Triple(listOf(s.v1, s.v2, s.v3, s.v3Dup), 4, 3),
        )) {
            val log = BrokenEventLog(ref, streams)
            val decided = AtomicInteger(0)
            val kernel = Kernel(log, codec)
            val queued = listOf(
                QueuedCommand(Command("c-b1", "r-b1", ref, AddItem("grape", 1), scope = owned)),
            )
            // The first command runs alone, as execute runs it, when its state does not load (#9791).
            val failure = (kernel.executeBatch(countingModel(decided), queued).single() as BatchOutcome.Failed).failure
            failure.assert().isInstanceOf(IllegalStateException::class.java)
            decided.get().assert().isZero()
            failure.message.assert().contains(ref.toString()).contains("$expected").contains("$actual")
        }
    }

    @Test
    fun `stateAt version fails on duplicate or missing versions, the one asked for among them`(): Unit = runTest {
        val s = sampleStreams()
        val cases = listOf(
            ReadCase("duplicate v3, no snapshot", listOf(s.v1, s.v2, s.v3, s.v3Dup), 3, null, 100),
            ReadCase("duplicate v3 at maxReplay boundary", listOf(s.v1, s.v2, s.v3, s.v3Dup), 3, null, 3),
            ReadCase("duplicate v3 with matching v2 snapshot", listOf(s.v1, s.v2, s.v3, s.v3Dup), 3, s.snapV2, 100),
            ReadCase("duplicate v3 with v2 snapshot at maxReplay=1", listOf(s.v1, s.v2, s.v3, s.v3Dup), 3, s.snapV2, 1),
            ReadCase("duplicate v2 at snapshot's own version", listOf(s.v1, s.v2, s.v2Dup), 2, s.snapV2, 100),
            ReadCase("missing v2, no snapshot", listOf(s.v1, s.v3), 3, null, 100),
            ReadCase("missing v2 with stale v2 snapshot", listOf(s.v1, s.v3), 3, s.snapV2, 100),
            ReadCase("missing v3 with matching v2 snapshot", listOf(s.v1, s.v2, s.v4), 4, s.snapV2, 100),
            ReadCase("missing v1", listOf(s.v2, s.v3), 3, null, 100),
            // The version asked for is the one the log lost: the log goes on past it.
            ReadCase("missing v2 asked for", listOf(s.v1, s.v3), 2, null, 100),
            ReadCase("missing v3 asked for, v2 snapshot", listOf(s.v1, s.v2, s.v4), 3, s.snapV2, 1),
            ReadCase("missing v1 asked for", listOf(s.v2, s.v3), 1, null, 1),
        )
        for (case in cases) {
            val kernel = Kernel(BrokenEventLog(ref, case.streams), codec)
            assertBroken(case.name) { kernel.stateAt(cartModel, ref, case.version, case.snapshot, case.maxReplay) }
        }
    }

    @Test
    fun `stateAt instant fails on duplicate or missing versions`(): Unit = runTest {
        val s = sampleStreams()
        assertStateAtInstantRefused(
            listOf(
                InstantCase("duplicate v3 at MAX, no snapshot", listOf(s.v1, s.v2, s.v3, s.v3Dup), Instant.MAX, null),
                InstantCase(
                    "duplicate v3 at t=3000",
                    listOf(s.v1, s.v2, s.v3, s.v3Dup),
                    Instant.ofEpochMilli(3_000L),
                    null,
                ),
                InstantCase(
                    "duplicate v3 at MAX, matching v2 snapshot",
                    listOf(s.v1, s.v2, s.v3, s.v3Dup),
                    Instant.MAX,
                    s.snapV2,
                ),
                InstantCase("missing v2 at MAX, no snapshot", listOf(s.v1, s.v3), Instant.MAX, null),
                InstantCase("missing v3 at MAX, matching v2 snapshot", listOf(s.v1, s.v2, s.v4), Instant.MAX, s.snapV2),
                InstantCase("missing v1 at MAX", listOf(s.v2, s.v3), Instant.MAX, null),
            ),
        )
    }

    @Test
    fun `stateAt instant checks contiguity of the terminating stream after the cutoff`(): Unit = runTest {
        val s = sampleStreams()
        val v3Later = s.v3Dup.copyWith(commitTime = 3_500L)
        val v2Later = s.v2Dup.copyWith(commitTime = 2_500L)
        val at2000 = Instant.ofEpochMilli(2_000L)
        val at2500 = Instant.ofEpochMilli(2_500L)
        val at3000 = Instant.ofEpochMilli(3_000L)
        assertStateAtInstantRefused(
            listOf(
                InstantCase(
                    "duplicate v3 later timestamp, no snapshot",
                    listOf(s.v1, s.v2, s.v3, v3Later),
                    at3000,
                    null,
                ),
                InstantCase(
                    "duplicate v3 later timestamp, snapV2",
                    listOf(s.v1, s.v2, s.v3, v3Later),
                    at3000,
                    s.snapV2,
                ),
                InstantCase("duplicate v2 at snapV2 later timestamp", listOf(s.v1, s.v2, v2Later), at2000, s.snapV2),
                InstantCase("missing v3 after cutoff, no snapshot", listOf(s.v1, s.v2, s.v4), at2500, null),
                InstantCase("missing v3 after cutoff, snapV2", listOf(s.v1, s.v2, s.v4), at2500, s.snapV2),
            ),
        )
    }

    private suspend fun assertStateAtInstantRefused(cases: List<InstantCase>) {
        for (case in cases) {
            val kernel = Kernel(BrokenEventLog(ref, case.streams), codec)
            assertBroken(case.name) { kernel.stateAt(cartModel, ref, case.at, case.snapshot) }
        }
    }

    @Test
    fun `stateAt from base and fromSnapshot fail on duplicate or missing tail`(): Unit = runTest {
        val s = sampleStreams()
        val baseV1 = Kernel(BrokenEventLog(ref, listOf(s.v1)), codec).stateAt(cartModel, ref, 1)!!

        // stateAt(version, base): duplicate v3, missing v2 and missing v3 asked for.
        for (streams in listOf(listOf(s.v1, s.v2, s.v3, s.v3Dup), listOf(s.v1, s.v3), listOf(s.v1, s.v2, s.v4))) {
            val kernel = Kernel(BrokenEventLog(ref, streams), codec)
            assertBroken("${streams.map { it.version }}") { kernel.stateAt(cartModel, ref, 3, baseV1.copy()) }
        }

        // Kernel.fromSnapshot: duplicate v3 tail, duplicate v2 at snapshot version, skipped v3, and v3 asked for.
        for ((streams, until) in listOf(
            listOf(s.v1, s.v2, s.v3, s.v3Dup) to 3,
            listOf(s.v1, s.v2, s.v2Dup) to 2,
            listOf(s.v1, s.v2, s.v4) to 4,
            listOf(s.v1, s.v2, s.v4) to 3,
        )) {
            val kernel = Kernel(BrokenEventLog(ref, streams), codec)
            val decoded = kernel.snapshotState(cartModel, s.snapV2)!!
            assertBroken("${streams.map { it.version }} until $until") {
                kernel.fromSnapshot(cartModel, s.snapV2, decoded, until)
            }
        }
    }

    @Test
    fun `trace fails on duplicate or missing versions, those asked for among them`(): Unit = runTest {
        val s = sampleStreams()
        val cases = listOf(
            TraceCase("duplicate v3 from 1..3", listOf(s.v1, s.v2, s.v3, s.v3Dup), 1, 3, 10, null),
            TraceCase("duplicate v3 from 1 limit 3", listOf(s.v1, s.v2, s.v3, s.v3Dup), 1, 10, 3, null),
            TraceCase("duplicate v3 from 2..3", listOf(s.v1, s.v2, s.v3, s.v3Dup), 2, 3, 10, null),
            TraceCase("duplicate v3 before from=4", listOf(s.v1, s.v2, s.v3, s.v3Dup, s.v4), 4, 4, 10, null),
            TraceCase("missing v2 from 1..3", listOf(s.v1, s.v3), 1, 3, 10, null),
            TraceCase("missing v1 from 1..3", listOf(s.v2, s.v3), 1, 3, 10, null),
            TraceCase("missing v3 with matching v2 snapshot", listOf(s.v1, s.v2, s.v4), 3, 4, 10, s.snapV2),
            TraceCase("missing v2 from 1..2", listOf(s.v1, s.v3), 1, 2, 10, null),
            TraceCase("missing v2 from 1 limit 2", listOf(s.v1, s.v3), 1, 9, 2, null),
            TraceCase("missing v3 alone, v2 snapshot", listOf(s.v1, s.v2, s.v4), 3, 3, 10, s.snapV2),
            TraceCase("missing v3 before from=4", listOf(s.v1, s.v2, s.v4), 4, 4, 10, null),
        )
        for (case in cases) {
            val kernel = Kernel(BrokenEventLog(ref, case.streams), codec)
            assertBroken(case.name) {
                kernel.trace(cartModel, ref, case.from, case.to, case.limit, case.snapshot)
            }
        }
    }

    @Test
    fun `replay distinguishes empty streams from non-contiguous streams and describes the failure without domain data`():
        Unit = runTest {
        val s = sampleStreams()
        val kernel = Kernel(InMemoryEventLog(), codec)

        kernel.replay(cartModel, ref, emptyList()).assert().isNull()
        kernel.replay(cartModel, ref, listOf(s.v1, s.v2, s.v3))!!.version.assert().isEqualTo(3)

        val otherModel = aggregate<CartState>("example", "other") { initial { CartState(it.id) } }
        assertThrows<IllegalArgumentException> { kernel.replay(otherModel, ref, emptyList()) }

        for ((streams, expected, actual) in listOf(
            Triple(listOf(s.v1, s.v3), 2, 3),
            Triple(listOf(s.v1, s.v2, s.v3, s.v3Dup), 4, 3),
            Triple(listOf(s.v2, s.v3), 1, 2),
        )) {
            val failure = assertThrows<IllegalStateException> { kernel.replay(cartModel, ref, streams) }
            failure.message.assert().contains(ref.toString()).contains("$expected").contains("$actual")
            FailureReasons.DEFAULT.reasonOf(failure).assert()
                .contains("expected version $expected got $actual")
                .doesNotContain(ref.id)
                .doesNotContain("pear")
                .doesNotContain("plum")
        }
    }

    @Test
    fun `control contiguous history succeeds on every command and state read with no warnings`(): Unit = runTest {
        val s = sampleStreams()
        val backing = InMemoryEventLog()
        listOf(s.v1, s.v2, s.v3).forEach { backing.append(it, null) }
        val log = BrokenEventLog(ref, listOf(s.v1, s.v2, s.v3), backing)
        val snapshots = InMemorySnapshotStore().also { it.save(s.snapV2) }
        val kernel = Kernel(log, codec, snapshots = snapshots)
        val warnings = warningsOf {
            kernel.stateAt(cartModel, ref, 3, s.snapV2)!!.version.assert().isEqualTo(3)
            kernel.stateAt(cartModel, ref, Instant.MAX, s.snapV2)!!.version.assert().isEqualTo(3)
            kernel.stateAt(cartModel, ref, Instant.ofEpochMilli(2_500L))!!.version.assert().isEqualTo(2)
            kernel.stateAt(cartModel, ref, Instant.ofEpochMilli(2_500L), s.snapV2)!!.version.assert().isEqualTo(2)
            val baseV1 = kernel.stateAt(cartModel, ref, 1)!!
            kernel.stateAt(cartModel, ref, 3, baseV1)!!.version.assert().isEqualTo(3)
            kernel.fromSnapshot(cartModel, s.snapV2, kernel.snapshotState(cartModel, s.snapV2)!!, 3)!!
                .version.assert().isEqualTo(3)
            kernel.trace(cartModel, ref, 1, 3, 10).map { it.version }.assert().containsExactly(1, 2, 3)
            kernel.replayed(cartModel, ref, listOf(s.v1, s.v2, s.v3))!!.version.assert().isEqualTo(3)
            kernel.replayed(cartModel, ref, emptyList()).assert().isNull()
            kernel.replayed(cartModel, ref, listOf(s.v1, s.v3)).assert().isNull()
            kernel.execute(cartModel, Command("c-ok", "r-ok", ref, AddItem("apple", 2), scope = owned))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
        warnings.assert().isEmpty()
    }

    /** What was never committed is no gap: a version, a range or a time outside a whole history, or no history at all. */
    @Test
    fun `a read of what was never committed still answers nothing`(): Unit = runTest {
        val s = sampleStreams()
        val kernel = Kernel(BrokenEventLog(ref, listOf(s.v1, s.v2, s.v3)), codec)
        kernel.stateAt(cartModel, ref, 4).assert().isNull()
        kernel.stateAt(cartModel, ref, 9, s.snapV2).assert().isNull()
        kernel.stateAt(cartModel, ref, 4, kernel.stateAt(cartModel, ref, 1)!!).assert().isNull()
        kernel.fromSnapshot(cartModel, s.snapV2, kernel.snapshotState(cartModel, s.snapV2)!!, 4).assert().isNull()
        kernel.stateAt(cartModel, ref, Instant.ofEpochMilli(999L)).assert().isNull()
        kernel.trace(cartModel, ref, 5, 9, 10).assert().isEmpty()
        kernel.trace(cartModel, ref, 2, 9, 10).map { it.version }.assert().containsExactly(2, 3)
        val none = Kernel(InMemoryEventLog(), codec)
        none.stateAt(cartModel, ref, 1).assert().isNull()
        none.stateAt(cartModel, ref, Instant.MAX).assert().isNull()
        none.trace(cartModel, ref, 1, 9, 10).assert().isEmpty()
    }

    @Test
    fun `NonContiguousHistoryException detail names one missing version, a missing range, or a duplicate version`() {
        NonContiguousHistoryException(ref, expected = 2, actual = 3).detail.assert()
            .isEqualTo("The history of $ref is incomplete: version 2 is missing.")
        NonContiguousHistoryException(ref, expected = 2, actual = 5).detail.assert()
            .isEqualTo("The history of $ref is incomplete: versions 2 to 4 are missing.")
        NonContiguousHistoryException(ref, expected = 4, actual = 3).detail.assert()
            .isEqualTo("The history of $ref is inconsistent: version 3 is stored more than once.")
    }

    /** A version committed while a read of it ran is no gap: the read found none, as it was when it began. */
    @Test
    fun `a version committed since the read began is no gap`(): Unit = runTest {
        val s = sampleStreams()
        val log = BrokenEventLog(ref, listOf(s.v1, s.v2))
        val committing = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                log.read(ref, fromVersion, toVersion).onCompletion { log.served = listOf(s.v1, s.v2, s.v3) }
        }
        Kernel(committing, codec).stateAt(cartModel, ref, 3).assert().isNull()
        Kernel(committing, codec).stateAt(cartModel, ref, 3)!!.version.assert().isEqualTo(3)
    }

    @Test
    fun `a command that appends nothing on a cached state fails once the log lost the next version`(): Unit = runTest {
        val s = sampleStreams()
        val snapV3 = codec.snapshotOf(
            cartModel,
            ref,
            CartState(ref.id).apply {
                owner = "ahoo"
                items["apple"] = 1
                items["pear"] = 2
            },
            3,
            s.v3.scope,
            firstEventTime = s.v1.commitTime,
            lastEventTime = s.v3.commitTime,
            appendId = s.v3.appendId,
            operator = s.v3.operator,
            firstOperator = alice,
        )
        for ((name, command, withSnapV3) in listOf(
            Triple(
                "standing admission refusal (CreateCart)",
                Command("c-adm", "r-adm", ref, CreateCart("ahoo"), scope = owned, operator = alice),
                false
            ),
            Triple(
                "standing no-op (ClearCart)",
                Command("c-noop", "r-noop", ref, ClearCart("tidy"), scope = owned, operator = alice),
                false
            ),
            Triple(
                "standing no-op with snapshot at v3",
                Command("c-snap", "r-snap", ref, ClearCart("tidy"), scope = owned, operator = alice),
                true
            ),
        )) {
            val backing = InMemoryEventLog()
            val log = BrokenEventLog(ref, listOf(s.v1), backing)
            val cache = MapCache()
            val snapshots = if (withSnapV3) InMemorySnapshotStore().also { it.save(snapV3) } else null
            val kernel = Kernel(log, codec, states = cache, snapshots = snapshots)
            // Warm cache at v1 while the log still ends at v1.
            kernel.execute(
                cartModel,
                Command("c-warm", "r-warm", ref, ClearCart("warm"), scope = owned, operator = alice)
            )
                .assert().isEqualTo(CommandOutcome.Unchanged(1))
            cache.map[ref]?.version.assert().isEqualTo(1)
            // Now the log has a gap: {v1, v3} (v2 missing).
            log.served = listOf(s.v1, s.v3)
            val failure = assertThrows<NonContiguousHistoryException> {
                kernel.execute(cartModel, command)
            }
            failure.expected.assert().describedAs(name).isEqualTo(2)
            failure.actual.assert().describedAs(name).isEqualTo(3)
            cache.map[ref].assert().describedAs("$name drops cached v1").isNull()
        }
    }

    @Test
    fun `a command refused once its events evolved a cached state fails once the log lost the next version`(): Unit =
        runTest {
            val filling = AccessAttribute.single<CartState, String>("filling", String::class.java)
            // Its caller may change an empty cart alone: an item leaves the cart out of reach, told once it evolved.
            val governed = aggregate<CartState>("example", "cart") {
                initial { CartState(it.id) }
                decide<AddItem> { _, body -> Decision.events(ItemAdded(body.productId, body.quantity)) }
                decide<ClearCart> { _, _ -> Decision.NoOp }
                evolve<CartCreated> { owner = it.owner }
                evolve<ItemAdded> { items[it.productId] = (items[it.productId] ?: 0) + it.quantity }
                access(filling) { state -> if (state.items.isEmpty()) "empty" else "filled" }
            }
            val policy = accessPolicy(CartState::class.java) {
                read { filling eq "empty" }
                write { filling eq "empty" }
            }
            val s = sampleStreams()
            val log = BrokenEventLog(ref, listOf(s.v1))
            val cache = MapCache()
            val kernel = Kernel(
                log,
                codec,
                states = cache,
                policies = WritePolicies.of(listOf(policy), listOf(governed)),
            )
            val caller = Caller.of(tenantId = "tenant", subject = "alice")
            fun command(id: String, body: Any) =
                Command("c-$id", "r-$id", ref, body, scope = owned, caller = caller)

            suspend fun warm(id: String) {
                kernel.execute(governed, command(id, ClearCart("warm"))).assert().isEqualTo(CommandOutcome.Unchanged(1))
                cache.map[ref]?.version.assert().isEqualTo(1)
            }

            // While the log ends at v1, the command is refused and the state it evolved is dropped.
            warm("warm-1")
            val refused = kernel.execute(governed, command("refused", AddItem("apple", 1))) as CommandOutcome.Rejected
            refused.rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
            cache.map[ref].assert().isNull()

            warm("warm-2")
            log.served = listOf(s.v1, s.v3)
            val failure = assertThrows<NonContiguousHistoryException> {
                kernel.execute(governed, command("gapped", AddItem("apple", 1)))
            }
            failure.expected.assert().isEqualTo(2)
            failure.actual.assert().isEqualTo(3)
            cache.map[ref].assert().isNull()
        }

    @Test
    fun `a cached state at Int MAX_VALUE stands without overflowing behindLog`(): Unit = runTest {
        val s = sampleStreams()
        val log = BrokenEventLog(ref, listOf(s.v1))
        val cache = MapCache()
        val kernel = Kernel(log, codec, states = cache)
        val atMax = CachedState(
            CartState(ref.id).apply { owner = "ahoo" },
            Int.MAX_VALUE,
            owned,
            deleted = false,
            schedules = emptyMap(),
        )

        cache.put(ref, atMax)
        kernel.execute(cartModel, Command("c-max-noop", "r-max-noop", ref, ClearCart("tidy"), scope = owned))
            .assert().isEqualTo(CommandOutcome.Unchanged(Int.MAX_VALUE))
        log.reads.assert().isEmpty()

        cache.put(ref, atMax)
        kernel.execute(cartModel, Command("c-max-refuse", "r-max-refuse", ref, CreateCart("ahoo"), scope = owned))
            .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        log.reads.assert().isEmpty()
    }

    private class MapCache : StateCache {
        val map = HashMap<AggregateRef, CachedState>()

        override fun take(ref: AggregateRef): CachedState? = map.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            map[ref] = state
        }
    }

    private fun CachedState.copy(): CachedState = CachedState(
        CartState((state as CartState).id).also {
            it.owner = state.owner
            it.items.putAll(state.items)
        },
        version,
        scope,
        deleted,
        schedules,
    )

    private class Case(
        val name: String,
        val streams: List<EventStreamRecord>,
        val snapshot: SnapshotRecord?,
        val expected: Int,
        val actual: Int,
    )

    private class ReadCase(
        val name: String,
        val streams: List<EventStreamRecord>,
        val version: Int,
        val snapshot: SnapshotRecord?,
        val maxReplay: Int,
    )

    private class InstantCase(
        val name: String,
        val streams: List<EventStreamRecord>,
        val at: Instant,
        val snapshot: SnapshotRecord?,
    )

    private class TraceCase(
        val name: String,
        val streams: List<EventStreamRecord>,
        val from: Int,
        val to: Int,
        val limit: Int,
        val snapshot: SnapshotRecord?,
    )
}
