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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.health.RoundFailure
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.CONTEXT
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.GROUP
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.STORE
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.TENANT
import me.ahoo.wow.runtime.snapshot.SnapshotRepairFixture.Companion.TYPE
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration.Companion.hours

/**
 * The narrow cases of moving a snapshot back to a restored log, or deleting it: what an outage in between leaves, what a
 * row that moved meanwhile is spared, and who alone may delete one.
 */
class SnapshotRetractEdgesTest {
    private val fixture = SnapshotRepairFixture()
    private val store get() = fixture.store

    /** [memory], whose retracts are what [retract] makes of them. */
    private inner class Retracting(
        private val retract: suspend (ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?) -> Boolean,
    ) : SnapshotStore by store, SnapshotRebuildStore by store {
        override val rebuilds: SnapshotRebuildStore get() = this
        override suspend fun retract(ref: AggregateRef, before: SnapshotTag, snapshot: SnapshotRecord?): Boolean =
            retract.invoke(ref, before, snapshot)
    }

    /** The log's read that verifies an apart row is no replay of its data: an outage there must not park it. */
    @Test
    fun `an outage of the log while an apart row is verified parks nothing, and the row keeps its epoch`(): Unit =
        runBlocking {
            val snapshot = fixture.commit("a")
            fixture.maintenance().apply { prepareWithMembership() }.stopWithMembership()
            store.save(snapshot.copyWith(epoch = 1)).written.assert().isTrue()
            val log = SnapshotRepairFixture.FailingLog(fixture.log)
            val maintenance = fixture.maintenance(log = log, model = fixture.model(accessRevision = 2), node = "node-2")
                .apply { prepareWithMembership() }
            store.table(TYPE)!!.epoch.assert().isEqualTo(2)

            log.down = true
            assertThrows<RoundFailure> { maintenance.maintain() }.cause.assert()
                .isInstanceOf(StorageUnavailableException::class.java)
            fixture.parked().assert().isEmpty()
            store.load(snapshot.ref)!!.epoch.assert().isEqualTo(1)
            store.table(TYPE)!!.rebuilding.assert().isTrue()

            log.down = false
            maintenance.maintain()
            store.load(snapshot.ref)!!.epoch.assert().isEqualTo(2)
            store.table(TYPE)!!.rebuilding.assert().isFalse()
        }

    /** Resolved and parked anew each pass, its entry got another id: an operator's retry of the one listed was stale. */
    @Test
    fun `an aggregate the log holds nothing of stays parked by the same entry, told once`(): Unit = runBlocking {
        val ghost = fixture.commit("ghost", into = fixture.lost)
        store.save(ghost).written.assert().isTrue()
        val maintenance = fixture.maintenance().apply { prepareWithMembership() }
        fixture.leaveToRebuild(ghost.ref)
        maintenance.maintain()
        val parkingId = fixture.parked().single().parkingId

        repeat(2) {
            fixture.leaveToRebuild(ghost.ref)
            maintenance.maintain()
        }

        fixture.parked().single().parkingId.assert().isEqualTo(parkingId)
        fixture.observed.filterIsInstance<ObservedEvent.MaintenanceSkipped>().assert().hasSize(1)
        store.table(TYPE)!!.rebuilding.assert().isFalse()
        maintenance.retry(STORE, ghost.ref, parkingId).assert().isEqualTo(RetryOutcome.RESOLVED)
        store.load(ghost.ref).assert().isNull()
    }

    @Test
    fun `an operator's retry moves an ahead snapshot back, marked or not, and confirms it`(): Unit = runBlocking {
        val maintenance = fixture.maintenance().apply { prepareWithMembership() }
        listOf("clean" to false, "stale" to true).forEach { (id, marked) ->
            val held = fixture.commit(id)
            store.save(held.copyWith(version = 7, epoch = 1, state = """{"total":70}""")).written.assert().isTrue()
            if (marked) store.markStale(held.ref).assert().isTrue()

            maintenance.retry(STORE, held.ref, null).assert().isEqualTo(RetryOutcome.RESOLVED)

            store.load(held.ref).assert().isEqualTo(held.copyWith(epoch = 1))
        }
        maintenance.maintain()
        store.table(TYPE)!!.rebuilding.assert().isFalse()
    }

    /** A node that stops between the two leaves the row stale in a table that is rebuilding, never in a sealed one. */
    @Test
    fun `an ahead snapshot an operator's retry could not confirm is left to the rebuild`(): Unit = runBlocking {
        val held = fixture.commit("half")
        val log = SnapshotRepairFixture.FailingLog(fixture.log)
        val halting = Retracting { ref, before, snapshot ->
            store.retract(ref, before, snapshot).also { log.down = true }
        }
        val maintenance = fixture.maintenance(halting, log).apply { prepareWithMembership() }
        maintenance.maintain()
        store.table(TYPE)!!.rebuilding.assert().isFalse()
        store.save(held.copyWith(version = 7, epoch = 1)).written.assert().isTrue()

        assertThrows<StorageUnavailableException> { maintenance.retry(STORE, held.ref, null) }

        store.load(held.ref)!!.staleVersion.assert().isEqualTo(held.version)
        store.table(TYPE)!!.rebuilding.assert().isTrue()
        log.down = false
        maintenance.maintain()
        store.load(held.ref).assert().isEqualTo(held.copyWith(epoch = 1))
        store.table(TYPE)!!.rebuilding.assert().isFalse()
    }

    @Test
    fun `an operator's retry deletes a snapshot of a lost history in another model's table too`(): Unit = runBlocking {
        fixture.maintenance(model = fixture.model(revision = 2), node = "newer").prepareWithMembership()
        val ghost = fixture.commit("ghost", into = fixture.lost)
        store.save(ghost).written.assert().isTrue()
        val older = fixture.maintenance(node = "older").apply { membership.heartbeat() }

        older.retry(STORE, ghost.ref, null).assert().isEqualTo(RetryOutcome.RESOLVED)

        store.load(ghost.ref).assert().isNull()
    }

    @Test
    fun `a snapshot of a later claim than the table read is not deleted`(): Unit = runBlocking {
        val maintenance = fixture.maintenance().apply { prepareWithMembership() }
        val ghost = fixture.commit("ghost", into = fixture.lost)
        store.save(ghost.copyWith(epoch = 5)).written.assert().isTrue()

        maintenance.retry(STORE, ghost.ref, null).assert().isEqualTo(RetryOutcome.PARKED)

        store.load(ghost.ref).assert().isEqualTo(ghost.copyWith(epoch = 5))
    }

    /** The row moved under the retry: it may be of the new history, so it stands and its aggregate stays parked. */
    @Test
    fun `a row that moved before its delete stands, and its aggregate stays parked`(): Unit = runBlocking {
        val ghost = fixture.commit("ghost", into = fixture.lost)
        val newer = ghost.copyWith(version = 4, epoch = 1)
        val moving = Retracting { ref, before, snapshot ->
            if (snapshot == null) store.save(newer).written.assert().isTrue()
            store.retract(ref, before, snapshot)
        }
        val maintenance = fixture.maintenance(moving).apply { prepareWithMembership() }
        store.save(ghost).written.assert().isTrue()
        fixture.leaveToRebuild(ghost.ref)
        maintenance.maintain()
        val parkingId = fixture.parked().single().parkingId

        maintenance.retry(STORE, ghost.ref, parkingId).assert().isEqualTo(RetryOutcome.PARKED)

        store.load(ghost.ref).assert().isEqualTo(newer)
        fixture.parked().single().parkingId.assert().isEqualTo(parkingId)
    }

    @Test
    fun `a delete the store did not answer keeps its failure, and what the log's read after it failed with`(): Unit =
        runBlocking {
            val log = SnapshotRepairFixture.FailingLog(fixture.log)
            val ghost = fixture.commit("ghost", into = fixture.lost)
            store.save(ghost).written.assert().isTrue()
            val unanswered = StorageUnavailableException("The connection dropped.")
            val model = fixture.model()
            val membership = ModelMembership(GROUP, "node-1", listOf(model), fixture.leases, 2.hours)
                .apply { heartbeat() }
            val rebuild = SnapshotTargetRebuild(
                fixture.targets(
                    Retracting { ref, before, snapshot ->
                        store.retract(ref, before, snapshot).assert().isTrue()
                        log.down = true
                        throw unanswered
                    },
                ),
                RebuiltSnapshots(Kernel(log, fixture.codec), fixture.codec, log),
                membership,
                ClaimEpochs(),
                { _, _, _ -> },
            ) { _, _ -> true }

            val thrown = assertThrows<UnconfirmedDeleteException> { rebuild.rebuildSingle(STORE, model, ghost.ref) }

            thrown.cause.assert().isSameAs(unanswered)
            unanswered.suppressed.single().message.assert().isEqualTo("The log is down.")
        }

    /** Only an operator's retry of the parked aggregate deletes: a request names ids, right or wrong. */
    @Test
    fun `a rebuild request leaves a snapshot the log holds nothing of`(): Unit = runBlocking {
        val maintenance = fixture.maintenance().apply { prepareWithMembership() }
        val ghost = fixture.commit("ghost", into = fixture.lost)
        store.save(ghost).written.assert().isTrue()
        fixture.leaveToRebuild(ghost.ref)
        val row = store.load(ghost.ref)

        maintenance.rebuildSubscription.handle(SubscribedEntry(rebuildRequest(ghost.ref.id), null, emptyList()))

        store.load(ghost.ref).assert().isEqualTo(row)
    }

    /** The request left it as it was, without a word: the rebuild judges it now, and only the log moves it back. */
    @Test
    fun `a rebuild request has a snapshot past the end of its log moved back by the table's rebuild`(): Unit =
        runBlocking {
            val maintenance = fixture.maintenance().apply { prepareWithMembership() }
            maintenance.maintain()
            store.table(TYPE)!!.rebuilding.assert().isFalse()
            val held = fixture.commit("ahead")
            store.save(held.copyWith(version = 7, epoch = 1)).written.assert().isTrue()

            maintenance.rebuildSubscription.handle(SubscribedEntry(rebuildRequest(held.ref.id), null, emptyList()))

            store.load(held.ref)!!.let {
                it.version.assert().isEqualTo(7)
                it.staleVersion.assert().isEqualTo(7)
            }
            store.table(TYPE)!!.rebuilding.assert().isTrue()
            maintenance.maintain()
            store.load(held.ref).assert().isEqualTo(held.copyWith(epoch = 1))
            store.table(TYPE)!!.rebuilding.assert().isFalse()
        }

    /** The row moved since the scan, or is gone: what stands then is met in the next pass, and the table not sealed. */
    @Test
    fun `an ahead row the store does not mark or move back is met again before the table is sealed`(): Unit =
        runBlocking {
            fixture.maintenance().apply { prepareWithMembership() }.stopWithMembership()
            val held = fixture.commit("ahead")
            store.save(held.copyWith(version = 7, epoch = 1)).written.assert().isTrue()
            var marks = 0
            var retracts = 0
            val refusing = object : SnapshotStore by store, SnapshotRebuildStore by store {
                override val rebuilds: SnapshotRebuildStore get() = this
                override suspend fun markStale(ref: AggregateRef): Boolean = marks++ > 0 && store.markStale(ref)
                override suspend fun retract(
                    ref: AggregateRef,
                    before: SnapshotTag,
                    snapshot: SnapshotRecord?,
                ): Boolean = retracts++ > 0 && store.retract(ref, before, snapshot)
            }
            // A raised state revision: the row is met for its epoch, unmarked.
            val maintenance = fixture.maintenance(refusing, model = fixture.model(revision = 2), node = "node-2")
                .apply { prepareWithMembership() }

            // A pass for each refusal, then the three it takes: more pages than one run reads.
            repeat(2) { maintenance.maintain() }

            store.load(held.ref)!!.let {
                it.version.assert().isEqualTo(1)
                it.staleVersion.assert().isNull()
            }
            store.table(TYPE)!!.rebuilding.assert().isFalse()
            listOf(marks, retracts).assert().containsExactly(2, 2)
        }

    private fun rebuildRequest(id: String) = EventStreamRecord(
        ref = AggregateType(CONTEXT, SnapshotRebuilds.AGGREGATE).ref(TENANT, TYPE.name),
        version = 1,
        commandId = "c-rebuild",
        requestId = "r-rebuild",
        commandType = "$CONTEXT.${SnapshotRebuilds.AGGREGATE}.RebuildSnapshot",
        commitTime = 0L,
        events = listOf(EventRecord(SnapshotRebuilds.SNAPSHOT_REBUILD_REQUESTED, 1, """{"ids":["$id"]}""")),
        scope = Scope.NONE,
        appendId = "append-rebuild",
    )
}
