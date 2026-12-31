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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.readSnapshotTailApart
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.SnapshotLoaded.Outcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Instant

/**
 * What a load does with a snapshot it does not go on from (#10332): it is observed once, as discarded and not as a hit,
 * and the aggregate is told to the kernel's `discarded` before the log is replayed, when writing that one snapshot again
 * helps the next load.
 */
class DiscardedSnapshotTest {
    data class Add(val amount: Int)
    data class Added(val amount: Int)
    data class Check(val by: String = "check")
    class Tally {
        var total: Int = 0
    }

    /** A stored snapshot, by what is wrong with it: the [outcome] of its load, and whether it is [told]. */
    enum class Stored(
        val outcome: Outcome,
        val told: Boolean,
        val reason: SnapshotRejected.Reason?,
        val misfit: SnapshotMisfit?,
        val of: (SnapshotRecord) -> SnapshotRecord,
    ) {
        FITTING(Outcome.HIT, false, null, null, { it }),
        OTHER_REVISION(Outcome.DISCARDED, false, null, SnapshotMisfit.REVISION, { it.copyWith(stateRevision = 2) }),
        OTHER_SCHEMA(Outcome.DISCARDED, true, null, SnapshotMisfit.SCHEMA, { it.copyWith(schemaFingerprint = OTHER) }),

        /** The event's class as an earlier release named it, which no class here is called any more. */
        MOVED_CLASS(
            Outcome.DISCARDED,
            true,
            null,
            SnapshotMisfit.LEFT_OUT,
            { it.copyWith(schemaFingerprint = "${it.schemaFingerprint} without Added:com.old.Added.amount") },
        ),

        /** No node accepts this mark, so rewriting it on every load would not end. */
        MANY_LEFT_OUT(
            Outcome.DISCARDED,
            false,
            null,
            SnapshotMisfit.MANY_LEFT_OUT,
            { it.copyWith(schemaFingerprint = "${it.schemaFingerprint} without *") },
        ),
        MANY_LEFT_OUT_OF_OTHER_SCHEMA(
            Outcome.DISCARDED,
            true,
            null,
            SnapshotMisfit.SCHEMA,
            { it.copyWith(schemaFingerprint = "$OTHER without *") },
        ),

        /** Rejected once decoded or checked against the log: reported as [SnapshotRejected] and offered for refresh. */
        UNDECODABLE(
            Outcome.HIT,
            true,
            SnapshotRejected.Reason.UNDECODABLE,
            null,
            { it.copyWith(state = """{"total":"many"}""") },
        ),
        OF_ANOTHER_HISTORY(
            Outcome.HIT,
            true,
            SnapshotRejected.Reason.DIVERGED,
            null,
            { it.copyWith(appendId = "append-lost") },
        ),
        BEYOND_ITS_LOG(
            Outcome.HIT,
            true,
            SnapshotRejected.Reason.AHEAD,
            null,
            { it.copyWith(version = 9) },
        ),
        ;

        /** Whether header inspection alone (`misfitOf`) says a rewrite may help before decoding or reading the log. */
        val headerTold: Boolean get() = misfit?.rewritten == true
    }

    private val codec = EventCodec()
    private val log = InMemoryEventLog()
    private val snapshots = InMemorySnapshotStore()
    private val ref = TALLY.ref("t", "a-1")
    private val loaded = ArrayList<ObservedEvent.SnapshotLoaded>()
    private val told = ArrayList<Pair<AggregateRef, SnapshotRejected.Reason?>>()
    private val model = aggregate<Tally>(TALLY.context, TALLY.name) {
        initial { Tally() }
        decide<Add>(Creation.ALLOWED) { _, body -> Decision.events(Added(body.amount)) }
        evolve<Added>("shop.tally.Added") { total += it.amount }
        decide<Check>(Creation.NONE) { state, _ -> Decision.reject("check", "${state.total}") }
    }

    private val reader = SnapshotTailReader { ref, earlier -> log.readSnapshotTailApart(ref, snapshots, earlier) }

    /** It caches no state, so every command loads it; with [together], the snapshot comes with the log's tail. */
    private fun kernel(together: Boolean = false) = Kernel(
        log,
        codec,
        snapshots = snapshots,
        observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.SnapshotLoaded) loaded += event
            }
        },
        snapshotTailReaders = { reader.takeIf { together } },
        discarded = { ref, reason -> told += ref to reason },
    )

    /** [commits] of 1 each, and [stored], the snapshot of the one at [version]. */
    private suspend fun history(commits: Int, version: Int, stored: Stored) {
        val writer = Kernel(log, codec)
        repeat(commits) {
            val committed = writer.execute(model, Command("c-$it", "r-$it", ref, Add(1))) as CommandOutcome.Committed
            if (committed.stream.version == version) {
                val first = committed.first!!
                val fitting = codec.snapshotOf(
                    model,
                    ref,
                    committed.state as Tally,
                    version,
                    committed.stream.scope,
                    first.eventTime,
                    committed.stream.commitTime,
                    appendId = committed.stream.appendId,
                )
                snapshots.save(stored.of(fitting)).written.assert().isTrue()
            }
        }
    }

    private suspend fun totalSeenBy(kernel: Kernel): String {
        val outcome = kernel.execute(model, Command("c-check", "r-check", ref, Check()))
        return (outcome as CommandOutcome.Rejected).rejection.message.orEmpty()
    }

    @ParameterizedTest
    @EnumSource
    fun `a load counts the snapshot once and tells the one worth writing again`(stored: Stored) = runTest {
        history(commits = 3, version = 3, stored)
        listOf(false, true).forEach { together ->
            loaded.clear()
            told.clear()
            totalSeenBy(kernel(together)).assert().contains("3")
            loaded.map { it.outcome }.assert().containsExactly(stored.outcome)
            told.assert().isEqualTo(if (stored.told) listOf(ref to stored.reason) else emptyList())
        }
    }

    @ParameterizedTest
    @EnumSource
    fun `a snapshot's header alone says why it does not fit`(stored: Stored) = runTest {
        history(commits = 3, version = 3, stored)
        val misfit = codec.misfitOf(model, snapshots.load(ref)!!)
        misfit.assert().isEqualTo(stored.misfit)
        (misfit?.rewritten == true).assert().isEqualTo(stored.headerTold)
    }

    /** The read ends in its limit: nothing but the rewrite would ever have the next one answered. */
    @ParameterizedTest
    @EnumSource(names = ["OTHER_SCHEMA", "MOVED_CLASS"])
    fun `a read past its limit tells the snapshot first`(stored: Stored) = runTest {
        history(commits = 4, version = 2, stored)
        val snapshot = snapshots.load(ref)
        val kernel = kernel()
        listOf<suspend () -> Any?>(
            { kernel.stateAt(model, ref, 4, snapshot, maxReplay = 2) },
            { kernel.stateAt(model, ref, Instant.MAX, snapshot, maxReplay = 2) },
            { kernel.trace(model, ref, 4, 4, 1, snapshot, maxReplay = 2) },
        ).forEach { read ->
            told.clear()
            assertThrows<ReplayLimitExceededException> { read() }
            told.assert().containsExactly(ref to null)
        }
    }

    /** Refused for the distance before the snapshot is looked at: one at the log's head would have it answered. */
    @ParameterizedTest
    @EnumSource
    fun `a read of a version too far past its snapshot tells the one worth writing again`(stored: Stored) = runTest {
        history(commits = 4, version = 1, stored)
        assertThrows<ReplayLimitExceededException> {
            kernel().stateAt(model, ref, 4, snapshots.load(ref), maxReplay = 2)
        }
        told.assert().isEqualTo(if (stored.headerTold) listOf(ref to null) else emptyList())
    }

    @Test
    fun `reading a snapshot's state alone tells nothing, for nothing is replayed`() = runTest {
        history(commits = 1, version = 1, Stored.OTHER_SCHEMA)
        kernel().snapshotState(model, snapshots.load(ref)!!).assert().isNull()
        told.assert().isEmpty()
    }

    @Test
    fun `a state consumer's load counts a discarded snapshot of a model it knows`() = runTest {
        history(commits = 1, version = 1, Stored.OTHER_SCHEMA)
        val none = TALLY.ref("t", "none")
        kernel().tolerant(snapshots) { type -> model.takeIf { it.type == type } }.let { tolerant ->
            tolerant.load(ref).assert().isNotNull()
            tolerant.loadAll(listOf(ref, none)).keys.assert().containsExactly(ref)
        }
        kernel().tolerant(snapshots) { null }.load(ref).assert().isNotNull()
        loaded.map { it.outcome }.assert()
            .containsExactly(Outcome.DISCARDED, Outcome.DISCARDED, Outcome.MISS, Outcome.HIT)
        told.assert().isEmpty()
    }

    private companion object {
        val TALLY = AggregateType("shop", "tally")
        const val OTHER = "0123456789abcdef"
    }
}
