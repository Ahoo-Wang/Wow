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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.ModelRegistry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Stale snapshot verification across [KernelStateReads] (#8771): `at(version)`, `at(instant)`, `caughtUp`,
 * `latest(minVersion)` (both the fast path and the wait loop), and `trace` must never adopt a snapshot of a lost
 * history or its stale first-commit metadata.
 */
class StaleSnapshotStateReadsTest {
    class Purse {
        var amount = 0
    }

    data class Funded(val amount: Int)

    private val codec = EventCodec()
    private val purseModel = aggregate<Purse>("snapshop", "purse") {
        initial { Purse() }
        evolve<Funded> { amount += it.amount }
    }
    private val ref: AggregateRef = purseModel.type.ref("t", "purse-1")
    private val scope = Scope("alice", null)

    private suspend fun logUpTo(maxVersion: Int): InMemoryEventLog {
        val log = InMemoryEventLog(partitions = 1)
        (1..maxVersion).forEach { version ->
            log.append(
                EventStreamRecord(
                    ref = ref,
                    version = version,
                    commandId = "cmd-$version",
                    requestId = "req-$version",
                    commandType = "snapshop.purse.Fund",
                    commitTime = 1_000L * version,
                    events = listOf(codec.encode(purseModel, Funded(10 * version))),
                    scope = scope,
                    operator = Operator.of("op-$version", "t"),
                    appendId = "append-$version",
                ),
            )
        }
        return log
    }

    private fun validSnapshotAtThree(): SnapshotRecord = codec.snapshotOf(
        purseModel,
        ref,
        Purse().apply { amount = 60 },
        3,
        scope,
        firstEventTime = 1_000L,
        lastEventTime = 3_000L,
        appendId = "append-3",
        operator = Operator.of("op-3", "t"),
        firstOperator = Operator.of("op-1", "t"),
    )

    private fun lostSnapshotAtThree(): SnapshotRecord = codec.snapshotOf(
        purseModel,
        ref,
        Purse().apply { amount = 600 },
        3,
        scope,
        firstEventTime = 500L,
        lastEventTime = 9_000L,
        appendId = "append-lost",
        operator = Operator.of("op-3", "t"),
        firstOperator = Operator.of("lost-creator", "t"),
    )

    private fun reads(
        log: EventLog,
        snapshots: SnapshotStore,
        wait: Duration = KernelStateReads.DEFAULT_MIN_VERSION_WAIT,
        apart: (AggregateType) -> Boolean = { false },
        rejected: MutableList<Pair<AggregateRef, SnapshotRejected.Reason?>> = ArrayList(),
    ): KernelStateReads = KernelStateReads(
        ModelRegistry(listOf(purseModel)),
        mapOf(
            "snapshop" to KernelStateReads.ContextReads(
                Kernel(log, discarded = { ref, reason -> rejected += ref to reason }),
                snapshots,
                apart,
            ),
        ),
        minVersionWait = wait,
    )

    private fun amountOf(read: Snapshot<JsonNode>?): Int? = read?.state?.get("amount")?.asInt()

    @Test
    fun `control every read answers the log when the stored snapshot matches it`(): Unit = runBlocking {
        val log = logUpTo(4)
        val snapshots = InMemorySnapshotStore().apply { save(validSnapshotAtThree()) }
        val reads = reads(log, snapshots)

        amountOf(reads.at(ref, 3)).assert().isEqualTo(60)
        amountOf(reads.at(ref, Instant.MAX)).assert().isEqualTo(100)
        amountOf((reads.caughtUp(ref) as StateReads.CatchUp.Head).state).assert().isEqualTo(100)
        amountOf(reads.latest(ref, 3)).assert().isEqualTo(60)
        amountOf(reads.latest(ref, 4)).assert().isEqualTo(100)
        reads.trace(ref, 4, 4, 1).single().state["amount"].asInt().assert().isEqualTo(100)
    }

    @Test
    fun `at version, at instant, caughtUp, and trace ignore a stale snapshot and its first commit`(): Unit = runBlocking {
        val log = logUpTo(4)
        val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
        val reads = reads(log, snapshots)

        val atThree = reads.at(ref, 3)!!
        amountOf(atThree).assert().isEqualTo(60)
        atThree.firstEventTime.assert().isEqualTo(1_000L)
        atThree.firstOperator.assert().isEqualTo(Operator.of("op-1", "t"))

        val atHead = reads.at(ref, Instant.MAX)!!
        amountOf(atHead).assert().isEqualTo(100)
        atHead.firstEventTime.assert().isEqualTo(1_000L)
        atHead.firstOperator.assert().isEqualTo(Operator.of("op-1", "t"))

        val caught = (reads.caughtUp(ref) as StateReads.CatchUp.Head).state
        amountOf(caught).assert().isEqualTo(100)
        caught.firstEventTime.assert().isEqualTo(1_000L)
        caught.firstOperator.assert().isEqualTo(Operator.of("op-1", "t"))

        reads.trace(ref, 4, 4, 1).single().state["amount"].asInt().assert().isEqualTo(100)

        // Stale snapshot over an empty log reports CatchUp.Missing (not NoSnapshot).
        val emptyReads = reads(InMemoryEventLog(partitions = 1), snapshots)
        emptyReads.caughtUp(ref).assert().isEqualTo(StateReads.CatchUp.Missing)
    }

    @Test
    fun `latest with minVersion verifies a snapshot at or above minVersion against the log`(): Unit = runBlocking {
        val log = logUpTo(4)
        val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
        val reads = reads(log, snapshots)

        // snapshot.version (3) >= minVersion (3): must not short-circuit on the stale snapshot.
        val atMin = reads.latest(ref, 3)!!
        atMin.version.assert().isEqualTo(4)
        amountOf(atMin).assert().isEqualTo(100)
        atMin.firstEventTime.assert().isEqualTo(1_000L)
        atMin.firstOperator.assert().isEqualTo(Operator.of("op-1", "t"))

        // snapshot.version (3) < minVersion (4): caught-up replay must also reject the stale snapshot.
        val atFour = reads.latest(ref, 4)!!
        amountOf(atFour).assert().isEqualTo(100)
    }

    @Test
    fun `latest with minVersion does not adopt a stale snapshot ahead of the log and warns once across polls`(): Unit =
        runBlocking {
            // Log only has v1..v2, stale snapshot is at v3 (ahead of log), caller asks for minVersion=3.
            val behind = logUpTo(2)
            val snapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
            val aheadResult = reads(behind, snapshots, wait = 30.milliseconds).latest(ref, 3)!!
            aheadResult.version.assert().isEqualTo(2)
            amountOf(aheadResult).assert().isEqualTo(30)

            // Log has v1..v3 (new history), stale snapshot is at v3 (lost history), caller waits for minVersion=4.
            val atThree = logUpTo(3)
            val loads = AtomicInteger()
            val counted = object : SnapshotStore by snapshots {
                override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                    snapshots.load(ref).also { loads.incrementAndGet() }
            }
            LoggedEvents.of<Kernel>().use { logged ->
                val result = reads(atThree, counted, wait = 180.milliseconds).latest(ref, 4)!!
                result.version.assert().isEqualTo(3)
                amountOf(result).assert().isEqualTo(60)
                loads.get().assert().isGreaterThanOrEqualTo(3)
                logged.messages.filter { "does not match its log" in it }.assert().hasSize(1)
            }

            // Control: waiting with a valid snapshot at v3 keeps using it without warning.
            val validSnapshots = InMemorySnapshotStore().apply { save(validSnapshotAtThree()) }
            LoggedEvents.of<Kernel>().use { logged ->
                val result = reads(atThree, validSnapshots, wait = 120.milliseconds).latest(ref, 4)!!
                result.version.assert().isEqualTo(3)
                amountOf(result).assert().isEqualTo(60)
                logged.messages.assert().isEmpty()
            }
        }

    @Test
    fun `plain latest verifies against the log when snapshot store is apart and skips check when same store`():
        Unit = runBlocking {
        val log = logUpTo(4)
        val logReads = AtomicInteger()
        val countingLog = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                log.read(ref, fromVersion, toVersion).onEach { logReads.incrementAndGet() }
        }
        val validSnapshots = InMemorySnapshotStore().apply { save(validSnapshotAtThree()) }
        val rejected = ArrayList<Pair<AggregateRef, SnapshotRejected.Reason?>>()

        // Same-store: skips the log check completely (0 log reads).
        val sameStore = reads(countingLog, validSnapshots, apart = { false }, rejected = rejected)
        val sameRead = sameStore.latest(ref)!!
        sameRead.version.assert().isEqualTo(3)
        amountOf(sameRead).assert().isEqualTo(60)
        logReads.get().assert().isEqualTo(0)
        rejected.assert().isEmpty()

        // Apart store with matching snapshot: verifies via 1 log read and returns the v3 snapshot without catching up.
        val apartValid = reads(countingLog, validSnapshots, apart = { true }, rejected = rejected)
        val apartRead = apartValid.latest(ref)!!
        apartRead.version.assert().isEqualTo(3)
        amountOf(apartRead).assert().isEqualTo(60)
        logReads.get().assert().isEqualTo(1)
        rejected.assert().isEmpty()

        // Apart store with diverged snapshot: rejects, reports DIVERGED, and falls back to the log.
        val divergedSnapshots = InMemorySnapshotStore().apply { save(lostSnapshotAtThree()) }
        val diverged = reads(log, divergedSnapshots, apart = { true }, rejected = rejected)
        val fromLog = diverged.latest(ref)!!
        fromLog.version.assert().isEqualTo(4)
        amountOf(fromLog).assert().isEqualTo(100)
        fromLog.firstEventTime.assert().isEqualTo(1_000L)
        rejected.assert().containsExactly(ref to SnapshotRejected.Reason.DIVERGED)

        // Apart store with ahead snapshot: rejects, reports AHEAD, and falls back to the shorter log.
        rejected.clear()
        val behindLog = logUpTo(2)
        val ahead = reads(behindLog, divergedSnapshots, apart = { true }, rejected = rejected)
        val behindRead = ahead.latest(ref)!!
        behindRead.version.assert().isEqualTo(2)
        amountOf(behindRead).assert().isEqualTo(30)
        rejected.assert().containsExactly(ref to SnapshotRejected.Reason.AHEAD)

        // Apart store with ahead snapshot over empty log: reports AHEAD and returns null.
        rejected.clear()
        val empty = reads(InMemoryEventLog(partitions = 1), divergedSnapshots, apart = { true }, rejected = rejected)
        empty.latest(ref).assert().isNull()
        rejected.assert().containsExactly(ref to SnapshotRejected.Reason.AHEAD)

        // Apart store with undecodable snapshot: rejects, reports UNDECODABLE, and falls back to the log.
        rejected.clear()
        val corrupt = InMemorySnapshotStore().apply { save(validSnapshotAtThree().copyWith(state = "{bad")) }
        val undecodable = reads(log, corrupt, apart = { true }, rejected = rejected)
        val recovered = undecodable.latest(ref)!!
        recovered.version.assert().isEqualTo(4)
        amountOf(recovered).assert().isEqualTo(100)
        rejected.assert().containsExactly(ref to SnapshotRejected.Reason.UNDECODABLE)

        // Apart store when the log is down: latest(ref) fails instead of serving unverified snapshots.
        val downLog = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                throw StorageUnavailableException("Log is down.")
        }
        assertThrows<StorageUnavailableException> {
            runBlocking { reads(downLog, validSnapshots, apart = { true }).latest(ref) }
        }
    }
}
