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

package me.ahoo.wow.runtime.access

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * No stamp of the log outruns a Sink that has read a stream in flight and not yet written and checkpointed past it,
 * whatever makes it: a catch-up of `wow.access`, its retry, a walk, or an operator's retry of what a walk skipped. What
 * the log is not stamped with yet, its own entry stamps, and the targets with it.
 */
internal class CatchUpTargetStampRaceTest : RestampFixtures() {
    @Test
    fun `CATCH_UP stamps target index after target subscription passes the entry rather than racing ahead of it`() =
        raced(restarted = false)

    @Test
    fun `CATCH_UP stamps target index and log on the next node when the one that met the lagging target is gone`() =
        raced(restarted = true)

    /**
     * The Sinks hold the entries in flight as `wow.access` catches up on the last of them, which stamps nothing until
     * they wrote and checkpointed them; then this node does, or, [restarted], another one that knows nothing of it.
     */
    private fun raced(restarted: Boolean): Unit = runBlocking {
        val service = Service()
        repeat(3) { service.commit("d-1", "sales") }
        service.claims(completed = true)
        val fourth = service.commit("d-1", "sales")
        service.runs.forEach { sink -> repeat(4) { sink.reads() } }

        val node = service.Node()
        assertThrows<TargetCatchUpPendingException> { runBlocking { node.follow(fourth) } }
            .position.assert().isEqualTo(fourth.position)
        service.log.read(ref("d-1")).toList().map { it.access }.assert().isEqualTo(List(4) { access("sales") })

        // The Sinks write what they read, with the attributes it had, and checkpoint past the last entry.
        service.sinksPass(fourth)
        service.index.history(ref("d-1")).assert().isEqualTo(List(4) { access("sales") })

        // The entry, which no checkpoint passed, is read again.
        (if (restarted) service.Node() else node).follow("d-1", 4)
        service.holds("d-1", "sales")
    }

    /** What a walk leaves behind when older nodes commit past the barrier it waited at, and no Sink passed them yet. */
    private inner class Straggling(val service: Service) {
        val node = service.Node()
        lateinit var entries: List<LogEntry>

        /** Fixes the barrier of the open walk at the one stream before it, then commits [departments] of `d-1`. */
        suspend fun commits(vararg departments: String) {
            val before = service.commit("d-0", "sales")
            service.claims(completed = false)
            node.walking.maintain().assert().isFalse()
            entries = departments.map { service.commit("d-1", it) }
            service.accessPasses(before)
        }

        /** The entry of version [version], still ahead of a Sink, is not caught up on. */
        fun waits(version: Int) {
            assertThrows<TargetCatchUpPendingException> { runBlocking { node.follow("d-1", version) } }
                .position.assert().isEqualTo(entries[version - 1].position)
        }

        suspend fun epochs(vararg epochs: Int) = service.epochs("d-1").assert().isEqualTo(epochs.toList())
    }

    private suspend fun leftToTheirEntries(service: Service) {
        val straggling = Straggling(service)
        straggling.commits("legal", "ops", "sales")
        val (node, entries) = straggling.node to straggling.entries
        service.sinksPass(entries[0])

        // The walk reads all three, one of them passed by the Sinks but past its barrier: it stamps none.
        node.walks()
        service.holds("d-0", "sales")
        straggling.epochs(0, 0, 0)

        // Each is stamped at its own entry, with the attributes of the state by then, once the Sinks passed it.
        node.follow("d-1", 1)
        straggling.epochs(1, 0, 0)
        service.log.read(ref("d-1")).toList().first().access.assert().isEqualTo(derived("sales"))
        straggling.waits(2)
        straggling.epochs(1, 0, 0)
        service.sinksPass(entries[1])
        node.follow("d-1", 2)
        straggling.epochs(1, 1, 0)
        straggling.waits(3)
        service.sinksPass(entries[2])
        node.follow("d-1", 3)
        straggling.epochs(1, 1, 1)
        service.holds("d-1", "sales")
    }

    @Test
    fun `a walk leaves streams committed past its barrier to their own entries, which stamp the log and the targets`(): Unit =
        runBlocking { leftToTheirEntries(Service()) }

    @Test
    fun `a target of the current states alone ends with the current row when a walk meets streams past its barrier`(): Unit =
        runBlocking { leftToTheirEntries(Service(sinks = listOf(STATE))) }

    @Test
    fun `an entry parked while the Sinks are behind stays parked until they passed each stream, then resolves stamped`(): Unit =
        runBlocking {
            val service = Service()
            val straggling = Straggling(service)
            straggling.commits("legal", "ops", "sales")
            val (node, entries) = straggling.node to straggling.entries
            val parked = SubscriptionId("office", AccessStamping.NAME)
            val runtime = SubscriptionRuntime(
                CheckpointGroup.of(GROUP),
                service.log,
                service.checkpoints,
                service.ledger,
                listOf(node.access),
                testOptions(maxAttempts = 2),
            )
            suspend fun retried(): RetryOutcome {
                var outcome = RetryOutcome.NOT_HERE
                eventually {
                    runtime.retry(AccessStamping.NAME, ref("d-1")).also { outcome = it } != RetryOutcome.NOT_HERE
                }
                return outcome
            }
            runtime.start(setOf(0))
            try {
                eventually { service.ledger.parked(parked, ref("d-1")) != null }
                service.sinksPass(entries[0])
                node.walks()
                straggling.epochs(0, 0, 0)

                retried().assert().isEqualTo(RetryOutcome.PARKED)
                straggling.epochs(1, 0, 0)
                service.sinksPass(entries[1])
                retried().assert().isEqualTo(RetryOutcome.PARKED)
                straggling.epochs(1, 1, 0)
                service.ledger.parked(parked, ref("d-1")).assert().isNotNull()

                service.sinksPass(entries[2])
                retried().assert().isEqualTo(RetryOutcome.RESOLVED)
                service.ledger.parked(parked, ref("d-1")).assert().isNull()
                service.holds("d-1", "sales")
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `a stream committed right before a retry's last stamp keeps its epoch until its own entry`(): Unit = runBlocking {
        val service = Service()
        val straggling = Straggling(service)
        straggling.commits("legal", "ops", "finance")
        val node = straggling.node
        service.sinksPass(straggling.entries.last())
        node.walks()
        straggling.entries.forEach { node.follow(it, retried = true) }
        straggling.epochs(1, 1, 1)

        val fourth = service.commit("d-1", "sales")
        node.afterRetry(ref("d-1"))
        straggling.epochs(1, 1, 1, 0)
        service.index.history(ref("d-1")).assert().isEqualTo(List(3) { derived("sales") })
        assertThrows<TargetCatchUpPendingException> { runBlocking { node.follow(fourth) } }

        service.sinksPass(fourth)
        node.follow("d-1", 4)
        service.holds("d-1", "sales")
    }

    @Test
    fun `an operator's retry of what the walk skipped stamps through what the Sinks passed, and no further`(): Unit =
        runBlocking {
            val service = Service()
            val straggling = Straggling(service)
            straggling.commits("legal", "ops", "sales")
            val node = straggling.node
            service.sinksPass(straggling.entries[1])
            node.walks()

            node.walking.retry(ref("d-1")).assert().isTrue()
            straggling.epochs(1, 1, 0)
            service.index.history(ref("d-1")).assert().isEqualTo(List(2) { derived("sales") })
            straggling.waits(3)

            service.sinksPass(straggling.entries[2])
            node.follow("d-1", 3)
            service.holds("d-1", "sales")
        }

    @Test
    fun `a bare stream committed before every attempt holds an entry back no longer than the Sinks take to pass it`(): Unit =
        runBlocking {
            val service = Service()
            val straggling = Straggling(service)
            straggling.commits("legal")
            val node = straggling.node
            repeat(3) {
                service.commit("d-1", "ops", CommittedBy.BARE)
                straggling.waits(1)
            }
            service.sinksPass(straggling.entries.single())
            node.walks()
            service.commit("d-1", "sales", CommittedBy.BARE)
            node.follow("d-1", 1)
            straggling.epochs(1, 0, 0, 0, 0)

            // The later ones are stamped at their own entries.
            service.sinksPass(service.log.readEntries(ref("d-1")).toList().last())
            (2..5).forEach { node.follow("d-1", it) }
            service.holds("d-1", "sales")
        }

    @Test
    fun `a stream of the walk's claim committed before every attempt does not hold an entry back`(): Unit = runBlocking {
        val service = Service()
        val straggling = Straggling(service)
        straggling.commits("legal")
        val node = straggling.node
        repeat(3) {
            service.commit("d-1", "ops", CommittedBy.CLAIM)
            straggling.waits(1)
        }
        service.sinksPass(straggling.entries.single())
        node.walks()
        service.commit("d-1", "sales", CommittedBy.CLAIM)
        node.follow("d-1", 1)
        straggling.epochs(1, 1, 1, 1, 1)

        service.sinksPass(service.log.readEntries(ref("d-1")).toList().last())
        (2..5).forEach { node.follow("d-1", it) }
        service.holds("d-1", "sales")
    }

    @Test
    fun `a node that ends between a walk's stamp of the log and the targets' leaves the page to the next, which stamps them`():
        Unit = runBlocking {
        val service = Service()
        val seed = service.commit("d-0", "sales")
        service.claims(completed = false)
        service.accessPasses(seed)
        service.sinksPass(seed)
        val logStamps = ArrayList<NextWrite>()
        service.meanwhile = { next ->
            if (next == NextWrite.LOG) logStamps += next
            if (next == NextWrite.TARGET) throw StorageUnavailableException("The node ends.")
        }
        assertThrows<StorageUnavailableException> { runBlocking { service.Node().walking.maintain() } }
        service.epochs("d-0").assert().containsExactly(1)
        service.index.history(ref("d-0")).assert().containsExactly(access("sales"))
        service.walk().cursor.assert().isNull()
        service.keepsTheRule()

        service.meanwhile = { next -> if (next == NextWrite.LOG) logStamps += next }
        service.Node().walks()
        service.holds("d-0", "sales")
        // The log held the page's stamps already: the next owner writes the targets alone.
        logStamps.assert().hasSize(1)
    }
}
