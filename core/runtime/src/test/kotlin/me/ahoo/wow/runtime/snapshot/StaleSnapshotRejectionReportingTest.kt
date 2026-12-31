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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.LeaseGroup
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Store-accurate [SnapshotRejected] reporting across primary, query-copy, and backfill [SnapshotSubscription]s.
 */
class StaleSnapshotRejectionReportingTest : SnapshotSubscriptionFixtures() {
    private val now = System.currentTimeMillis()
    private val lostCreator = Operator("lost-creator", "t")

    /** The snapshot a lost history left of `a` at [version]. */
    private fun lostAt(version: Int) = codec.snapshotOf(
        counter,
        ref("a"),
        Counter().apply { total = 99 },
        version,
        Scope.NONE,
        firstEventTime = now - 9_000L,
        lastEventTime = now - 3_000L,
        appendId = "append-lost",
        operator = lostCreator,
        firstOperator = lostCreator,
    )

    /** The snapshot subscriptions of the counter an assembly makes over [targets], by the store each writes. */
    private inner class Assembled(private val targets: SnapshotTargets) {
        val told = CopyOnWriteArrayList<SnapshotRejected>()
        val refreshes = SnapshotRefreshes("shop")
        private val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is SnapshotRejected) told += event
            }
        }

        /** It loads no snapshot, and tells, as a node's, of what a subscription leaves to it as of the type's own store. */
        private val sourced = Kernel(log, codec, discarded = refreshes.discarded(observer, targets))
        private val assembly = SnapshotAssembly(
            "shop",
            targets,
            listOf(counter),
            sourced,
            log,
            codec,
            refreshes = refreshes,
            observer = observer,
        )
        val views = SharedStates(codec, assembly.readers)
        private val subscriptions = assembly.subscriptions(views, SnapshotOptions(), 16).associateBy { it.name }

        /** Commits 1 to `a` on this node, its state a view, or on another, which leaves none. */
        suspend fun commit(viewed: Boolean) {
            Executor(sourced, views = views.takeIf { viewed }).execute(counter, add("a"))
        }

        /** Has the subscription [name]d take the stream of `a` at [version], as a parked one's retry if [retried]. */
        suspend fun handle(version: Int, retried: Boolean = false, name: String = SystemSubscriptions.SNAPSHOT) {
            handle(version, subscriptions.getValue(name), retried)
        }

        suspend fun handle(version: Int, by: SnapshotSubscription, retried: Boolean = false) {
            val stream = log.read(ref("a"), version, version).toList().single()
            by.subscription.handle(by.subscription.decoder.decode(stream, null, null).copy(retried = retried))
        }

        /** The backfills a node's maintenance prepares, the subscription [started] being past the log's beginning. */
        suspend fun backfills(started: String): List<SnapshotSubscription> {
            val group = LeaseGroup.of("shop-service", "shop")
            val progress = LogProgress(group, log, InMemoryCheckpointStore(), InMemoryFailureLedger())
            progress.checkpoints.saveAll(progress.checkpointGroup, listOf(Checkpoint.of(started, 0, 1)))
            val leases = InMemoryLeaseStore()
            val options = SnapshotOptions()
            val membership = ModelMembership(
                group,
                "node-1",
                listOf(counter),
                leases,
                options.memberTtl,
                extra = SnapshotWriter.tagsOf(listOf(counter), targets),
            )
            membership.heartbeat()
            val maintenance = assembly.maintenance(
                group,
                "node-1",
                leases,
                listOf(progress),
                options,
                { "node-1" },
                { MaintenanceSkips("shop", Work.SNAPSHOT_REWRITE, { null }, subscriptionName = it) },
                membership,
            )
            return checkNotNull(maintenance).prepare()
        }
    }

    @Test
    fun `a snapshot of a lost history is told of once, whichever way its entry's state is read`(): Unit = runBlocking {
        listOf(true to false, false to false, true to true, false to true).forEach { (viewed, retried) ->
            val main = InMemorySnapshotStore()
            val assembled = Assembled(SnapshotTargets("main", mapOf("main" to main)))
            assembled.commit(viewed)
            val version = log.read(ref("a")).toList().last().version
            main.save(lostAt(version)).written.assert().isTrue()

            assembled.handle(version, retried)

            assembled.told.assert()
                .containsExactly(SnapshotRejected(counter.type, "main", SnapshotRejected.Reason.DIVERGED))
            main.load(ref("a"))!!.state.assert().isEqualTo("""{"total":$version}""")
        }
    }

    /** The state is evolved from that view, and the reader never looks at the snapshot. */
    @Test
    fun `a snapshot of a lost history is told of once when the view of the version before is held`(): Unit = runBlocking {
        val main = InMemorySnapshotStore()
        val assembled = Assembled(SnapshotTargets("main", mapOf("main" to main)))
        assembled.commit(viewed = true)
        assembled.handle(1)
        assembled.commit(viewed = false)
        assembled.views.floor(ref("a"), 2)!!.version.assert().isEqualTo(1)
        main.save(lostAt(2)).written.assert().isTrue()

        assembled.handle(2)

        assembled.told.assert()
            .containsExactly(SnapshotRejected(counter.type, "main", SnapshotRejected.Reason.DIVERGED))
        main.load(ref("a"))!!.state.assert().isEqualTo("""{"total":2}""")
    }

    /** A refresh looks at the type's own store: offered for the copy's, it would read, and find, nothing wrong. */
    @Test
    fun `a copy of a lost history is told of as its own store's, and offers the healthy one no refresh`(): Unit =
        runBlocking {
            val main = InMemorySnapshotStore()
            val es = InMemorySnapshotStore()
            val placement = SnapshotPlacement("main", copy = "es")
            val assembled = Assembled(
                SnapshotTargets("main", mapOf("main" to main, "es" to es), mapOf(counter.type to placement)),
            )
            val offered = CopyOnWriteArrayList<AggregateRef>()
            assembled.commit(viewed = false)
            assembled.handle(1)
            es.save(lostAt(1)).written.assert().isTrue()

            assembled.handle(1, name = "wow.snapshot:es")

            assembled.told.assert()
                .containsExactly(SnapshotRejected(counter.type, "es", SnapshotRejected.Reason.DIVERGED))
            es.load(ref("a"))!!.state.assert().isEqualTo("""{"total":1}""")
            assembled.refreshes.start(this) { offered.add(it) }
            assembled.refreshes.offer(ref("last"))
            eventually { ref("last") in offered }
            offered.assert().containsExactly(ref("last"))

            assembled.commit(viewed = false)
            main.save(lostAt(2)).written.assert().isTrue()
            assembled.handle(2)
            assembled.told.last().assert()
                .isEqualTo(SnapshotRejected(counter.type, "main", SnapshotRejected.Reason.DIVERGED))
            eventually { ref("a") in offered }
            assembled.refreshes.stop()
        }

    /** The kernel, which it would tell without a teller of its own, takes every snapshot for the type's own store's. */
    @Test
    fun `a backfill of a copy tells of a lost history as its own store's, and offers the healthy one no refresh`():
        Unit = runBlocking {
        val main = InMemorySnapshotStore()
        val es = InMemorySnapshotStore()
        val placement = SnapshotPlacement("main", copy = "es")
        val assembled = Assembled(
            SnapshotTargets("main", mapOf("main" to main, "es" to es), mapOf(counter.type to placement)),
        )
        assembled.commit(viewed = false)
        assembled.handle(1)
        es.save(lostAt(1)).written.assert().isTrue()
        val backfill = assembled.backfills(started = "wow.snapshot:es").single()
        backfill.name.assert().startsWith("wow.snapshot:es#")

        assembled.handle(1, by = backfill)

        assembled.told.assert()
            .containsExactly(SnapshotRejected(counter.type, "es", SnapshotRejected.Reason.DIVERGED))
        es.load(ref("a"))!!.state.assert().isEqualTo("""{"total":1}""")
        val offered = CopyOnWriteArrayList<AggregateRef>()
        assembled.refreshes.start(this) { offered.add(it) }
        assembled.refreshes.offer(ref("last"))
        eventually { ref("last") in offered }
        offered.assert().containsExactly(ref("last"))
        assembled.refreshes.stop()
    }
}
