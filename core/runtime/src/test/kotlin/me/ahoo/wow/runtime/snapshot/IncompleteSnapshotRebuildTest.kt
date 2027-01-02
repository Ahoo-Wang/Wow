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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.health.RoundFailure
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The rebuild of a table whose incomplete snapshots (#10399) only a node of the newer version can rewrite, while both
 * versions are of the state revision the table is claimed at: node N, which would write the same incomplete snapshot
 * again, rewrites what it can, leaves the rest stale and the table rebuilding, and gives the lease to whoever can go
 * on; alone, after a rollback, it tries again ever less often. Each test starts from what node N's write leaves, set by
 * hand ([leftIncomplete]).
 */
class IncompleteSnapshotRebuildTest : IncompleteSnapshotFixtures() {
    private suspend fun leaseIsFree() = leases.owners(REBUILD_LEASE).assert().isEmpty()

    /** The snapshot of [ref] as node N left it: its total, still stale, its table still rebuilding. */
    private suspend fun assertLeftFor(newer: String, vararg refs: AggregateRef) {
        pending().assert().describedAs("what is left for $newer").containsExactly(*refs)
        rebuilding().assert().describedAs("rebuilding until $newer rewrote the last").isTrue()
        leaseIsFree()
    }

    @Test
    fun `node N leaves an incomplete snapshot and the lease to node N+1, whose next round corrects it`(): Unit =
        runBlocking {
            val n = Node("n", older)
            val n1 = Node("n1", newer)
            listOf(n, n1).forEach { it.maintenance.prepareWithMembership() }
            val ref = placed("a")
            leftIncomplete(ref)

            n.round()
            assertLeftFor("N+1", ref)
            store.load(ref).assert()
                .isEqualTo(incompleteOf(ref).let { it.copyWith(epoch = 1, staleVersion = it.version) })

            n1.round()
            totalOf(ref).assert().isEqualTo(7)
            pending().assert().isEmpty()
            rebuilding().assert().isFalse()
            leaseIsFree()
        }

    @Test
    fun `node N rewrites the snapshots of a page it can, and node N+1 the one it cannot`(): Unit = runBlocking {
        val n = Node("n", older)
        val n1 = Node("n1", newer)
        listOf(n, n1).forEach { it.maintenance.prepareWithMembership() }
        // Stale for a reason of their own, of events node N knows whole.
        val fixable = (1..99).map { placed("a$it", 0, by = older) }
        fixable.forEach { ref ->
            store.save(snapshotBy(older, ref).copyWith(state = """{"total":-1}""", epoch = 1)).written.assert().isTrue()
            leftStale(ref)
        }
        val lacking = placed("a50-lacking")
        leftIncomplete(lacking)
        pending().assert().hasSize(100)

        n.round()
        assertLeftFor("N+1", lacking)
        fixable.map { totalOf(it) }.distinct().assert().containsExactly(AMOUNT)

        n1.round()
        totalOf(lacking).assert().isEqualTo(7)
        pending().assert().isEmpty()
        rebuilding().assert().isFalse()
        // The 99 were rewritten once, by node N.
        n1.replays.map { it.first }.assert().containsExactly(lacking.id)
    }

    @Test
    fun `node N never writes its state over the complete snapshot of the version, though that is marked stale`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
            val ref = placed("a")
            val complete = snapshotBy(newer, ref).copyWith(epoch = 1)
            store.save(complete).written.assert().isTrue()
            leftStale(ref)

            n.round()

            store.load(ref).assert().isEqualTo(complete.copyWith(staleVersion = complete.version))
            assertLeftFor("N+1", ref)
        }

    @Test
    fun `node N rewrites a snapshot behind the log or of another state revision, and leaves it stale`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
            val behind = placed("behind")
            leftIncomplete(behind)
            commit(newer, behind, DISCOUNT)
            // What a rollback finds: written at revision 2, of a table claimed at revision 1 again.
            val rolledBack = placed("rolled-back")
            store.save(snapshotBy(newer, rolledBack).copyWith(stateRevision = 2, epoch = 0)).written.assert().isTrue()

            n.round()

            store.load(behind).assert()
                .isEqualTo(incompleteOf(behind).let { it.copyWith(epoch = 1, staleVersion = it.version) })
            store.load(behind)!!.version.assert().isEqualTo(2)
            store.load(rolledBack).assert()
                .isEqualTo(incompleteOf(rolledBack).let { it.copyWith(epoch = 1, staleVersion = it.version) })
            assertLeftFor("N+1", behind, rolledBack)

            Node("n1", newer).round()
            listOf(behind, rolledBack).map { totalOf(it) }.assert().containsExactly(14, 7)
            rebuilding().assert().isFalse()
        }

    @Test
    fun `node N leaves the ledger entry of a snapshot node N+1 parked as it is`(): Unit = runBlocking {
        val n = Node("n", older)
        // Its replay fails where the older version, which leaves the field out, has none.
        val n1 = Node("n1", newer(unreadable = 4))
        listOf(n, n1).forEach { it.maintenance.prepareWithMembership() }
        val parked = placed("parked", 4)
        leftIncomplete(parked)
        n1.round()
        (ledger.parked(REWRITES, parked) != null).assert().isTrue()
        rebuilding().assert().isFalse()
        val ref = placed("rest")
        leftIncomplete(ref)

        n.round()
        (ledger.parked(REWRITES, parked) != null).assert().isTrue()
        // Nor does it park one it cannot complete: nothing failed.
        (ledger.parked(REWRITES, ref) != null).assert().isFalse()
        assertLeftFor("N+1", parked, ref)

        n1.round()
        totalOf(ref).assert().isEqualTo(7)
        (ledger.parked(REWRITES, parked) != null).assert().isTrue()
        rebuilding().assert().isFalse()
    }

    @Test
    fun `with no newer node left, node N should try an incomplete snapshot again ever less often, never giving up`():
        Unit = runBlocking {
        val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
        val ref = placed("a")
        leftIncomplete(ref)

        n.rounds(2.hours)

        assertLeftFor("a newer node", ref)
        val gaps = n.replaysOf(ref).gaps()
        // 1, 2, 4, 8 and then 15 minutes apart: about a dozen in two hours, of the 1440 rounds.
        n.replaysOf(ref).size.assert().isBetween(8, 14)
        gaps.first().assert().isBetween(1.minutes, 1.minutes + ROUND)
        gaps.last().assert().isBetween(8.minutes, 15.minutes + ROUND)
        gaps.assert().isSorted()
    }

    @Test
    fun `node N should start over at the shortest wait once it rewrote a snapshot`(): Unit = runBlocking {
        val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
        val lacking = placed("lacking")
        leftIncomplete(lacking)
        n.rounds(1.hours)
        assertLeftFor("a newer node", lacking)

        val fixable = placed("fixable", 0, by = older)
        store.save(snapshotBy(older, fixable).copyWith(epoch = 1)).written.assert().isTrue()
        leftStale(fixable)
        n.rounds(1.hours)

        assertLeftFor("a newer node", lacking)
        // Found at its next try, whenever that was due; the one after comes as after the first.
        val rewritten = n.replaysOf(fixable).single()
        val next = n.replaysOf(lacking).first { it > rewritten }
        (next - rewritten).assert().isBetween(1.minutes, 1.minutes + ROUND)
    }

    @Test
    fun `node N should try at once when the table was claimed at another revision and is its own again`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
            val ref = placed("a")
            leftIncomplete(ref)
            n.rounds(1.hours)
            assertLeftFor("a newer node", ref)
            val before = n.replaysOf(ref).size

            // A node of revision 2 came and went: this one rolls its claim back in its next round.
            val current = checkNotNull(store.memory.table(TYPE))
            store.memory.replace(TYPE, current, current.claimed(2, current.accessSchema)).assert().isTrue()
            store.memory.table(TYPE)!!.revision.assert().isEqualTo(2)
            n.rounds(ROUND)

            store.memory.table(TYPE)!!.revision.assert().isEqualTo(1)
            n.replaysOf(ref).size.assert().isEqualTo(before + 1)
            assertLeftFor("a newer node", ref)
        }

    @Test
    fun `an incomplete snapshot should not keep node N from those behind it`(): Unit = runBlocking {
        val n = Node("n", older, SnapshotOptions(rebuildPageSize = 2)).also { it.maintenance.prepareWithMembership() }
        val lacking = listOf("a", "b").map { placed(it) }
        lacking.forEach { leftIncomplete(it) }
        val fixable = listOf("c", "d").map { placed(it, 0, by = older) }
        fixable.forEach {
            store.save(snapshotBy(older, it).copyWith(epoch = 1)).written.assert().isTrue()
            leftStale(it)
        }

        n.rounds(1.hours)

        assertLeftFor("a newer node", *lacking.toTypedArray())
    }

    @Test
    fun `an operator's rebuild on node N writes over no complete snapshot, its access attributes in doubt, and leaves it to node N+1`():
        Unit = runBlocking {
        val n = Node("n", older)
        val n1 = Node("n1", newer)
        listOf(n, n1).forEach {
            it.maintenance.membership.heartbeat()
            it.maintenance.prepareWithMembership()
        }
        val ref = placed("a")
        // Written before the model declared the attribute: what the rebuild is asked for.
        val complete = snapshotBy(newer, ref).copyWith(access = emptyMap(), epoch = 1)
        store.save(complete).written.assert().isTrue()

        n.maintenance.rebuildForTest(ref)

        // Node N's lacks the discount, whatever attributes it holds: node N+1 tells which are the aggregate's.
        store.load(ref).assert().isEqualTo(complete.copyWith(staleVersion = complete.version))
        totalOf(ref).assert().isEqualTo(7)
        pending().assert().containsExactly(ref)
        rebuilding().assert().isTrue()

        n1.round()
        totalOf(ref).assert().isEqualTo(7)
        store.load(ref)!!.access.assert().isEqualTo(mapOf(NUMBER.name to "a"))
        pending().assert().isEmpty()
        rebuilding().assert().isFalse()
    }

    @Test
    fun `node N should give up the lease between two runs of one scan too, and try each snapshot once in it`(): Unit =
        runBlocking {
            val options = SnapshotOptions(rebuildPageSize = 1, rebuildMaxPages = 1)
            val n = Node("n", older, options).also { it.maintenance.prepareWithMembership() }
            val refs = listOf("a", "b", "c").map { placed(it) }
            refs.forEach { leftIncomplete(it) }

            repeat(3) {
                n.rounds(ROUND)
                leaseIsFree()
            }
            n.rounds(30.seconds)

            refs.forEach { n.replaysOf(it).assert().describedAs("the replays of $it").hasSize(1) }
            assertLeftFor("a newer node", *refs.toTypedArray())
        }

    @Test
    fun `a run that fails behind an incomplete snapshot should give up the lease, and go on where it failed`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
            val lacking = placed("a")
            leftIncomplete(lacking)
            val busy = placed("b", 0, by = older)
            store.save(snapshotBy(older, busy).copyWith(epoch = 1)).written.assert().isTrue()
            leftStale(busy)

            n.unreadable = busy
            repeat(5) {
                assertThrows<RoundFailure> { n.rounds(ROUND) }.cause.assert()
                    .isInstanceOf(StorageUnavailableException::class.java)
                leaseIsFree()
            }
            n.unreadable = null
            n.rounds(ROUND)

            assertLeftFor("a newer node", lacking)
            n.replaysOf(lacking).assert().hasSize(1)
        }

    /** A node of N+1 wrote a rule node N cannot read, say: its load answers null, as of no snapshot. */
    @Test
    fun `node N should leave a stored snapshot it cannot read`(): Unit = runBlocking {
        val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
        val ref = placed("a")
        val complete = snapshotBy(newer, ref).copyWith(epoch = 1)
        store.save(complete).written.assert().isTrue()
        leftStale(ref)
        store.unreadable = ref

        n.round()

        store.memory.load(ref).assert().isEqualTo(complete.copyWith(staleVersion = complete.version))
        assertLeftFor("N+1", ref)
    }

    @Test
    fun `an operator's retry or request on node N keeps the entry for node N+1, whose rewrite resolves it`(): Unit =
        runBlocking {
            val n = Node("n", older)
            val broken = Node("n1", newer(unreadable = 4))
            val fixed = Node("n1-fixed", newer)
            listOf(n, broken, fixed).forEach {
                it.maintenance.membership.heartbeat()
                it.maintenance.prepareWithMembership()
            }
            val ref = placed("a", 4)
            leftIncomplete(ref)
            broken.round()
            (ledger.parked(REWRITES, ref) != null).assert().isTrue()
            rebuilding().assert().isFalse()

            n.maintenance.retry(SnapshotTargets.DEFAULT_STORE, ref, parkingId = null)
                .assert().isEqualTo(RetryOutcome.PARKED)
            (ledger.parked(REWRITES, ref) != null).assert().isTrue()
            assertLeftFor("N+1", ref)

            n.requestRebuild(ref)
            (ledger.parked(REWRITES, ref) != null).assert().isTrue()
            assertLeftFor("N+1", ref)

            fixed.round()
            totalOf(ref).assert().isEqualTo(6)
            (ledger.parked(REWRITES, ref) != null).assert().isFalse()
            rebuilding().assert().isFalse()
        }

    @JsonIgnoreProperties("discount")
    data class GivingUpPlaced(val amount: Int)

    @Test
    fun `leftAlone should name store, type, count, fields and wait, leaveAlone should log fields, and sealing should clear it`():
        Unit = runBlocking {
        val n = Node("n", older)
        val n1 = Node("n1", newer)
        listOf(n, n1).forEach { it.maintenance.prepareWithMembership() }
        val first = placed("a")
        val second = placed("b")
        leftIncomplete(first)
        leftIncomplete(second)
        val expectedField = "OrderPlaced:${Placed::class.java.name}.discount"

        LoggedEvents.of<SnapshotMaintenance>().use { logged ->
            n.round()
            val tables = n.maintenance.leftAlone()
            tables.assert().hasSize(1)
            val entry = tables.single()
            entry.store.assert().isEqualTo(SnapshotTargets.DEFAULT_STORE)
            entry.type.assert().isEqualTo(TYPE)
            entry.incomplete.assert().isEqualTo(2)
            entry.fields.assert().containsExactly(expectedField)
            entry.wait.assert().isEqualTo(RebuildWaits.FIRST)
            logged.messages.last().assert().contains(expectedField)
        }

        // Once node N+1 seals the table, node N's next round clears leftAlone.
        n1.round()
        rebuilding().assert().isFalse()
        n.round()
        n.maintenance.leftAlone().assert().isEmpty()
    }

    @Test
    fun `a node that gives the field up in JsonIgnoreProperties should seal a table an older node left`(): Unit =
        runBlocking {
            val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
            val ref = placed("a")
            leftIncomplete(ref)
            n.round()
            n.maintenance.leftAlone().assert().hasSize(1)

            val givingUp = aggregate<Order>(TYPE.context, TYPE.name) {
                initial { Order(it.id) }
                access(NUMBER) { it.number }
                decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(GivingUpPlaced(body.amount)) }
                evolve<GivingUpPlaced>(PLACED) { total += it.amount }
            }
            val fixed = Node("n-fixed", givingUp).also { it.maintenance.prepareWithMembership() }
            fixed.round()

            rebuilding().assert().isFalse()
            pending().assert().isEmpty()
            fixed.maintenance.leftAlone().assert().isEmpty()
            n.round()
            n.maintenance.leftAlone().assert().isEmpty()
        }

    @Test
    fun `more than 128 distinct left-out fields across snapshots should collapse to star`(): Unit = runBlocking {
        val n = Node("n", older).also { it.maintenance.prepareWithMembership() }
        // Commit 3 aggregates with 50 distinct unknown fields each (150 > 128).
        repeat(3) { batch ->
            val ref = placed("many-$batch", 0, by = older)
            val stream = log.read(ref).let { flow ->
                val list = mutableListOf<me.ahoo.wow.spi.log.EventStreamRecord>()
                flow.collect { list += it }
                list.last()
            }
            val extras = (1..50).joinToString(",") { "\"extra_${batch}_$it\":$it" }
            val record = EventRecord(PLACED, 1, """{"amount":5,$extras}""")
            log.append(
                stream.copyWith(
                    version = stream.version + 1,
                    commandId = "c-extra-$batch",
                    requestId = "r-extra-$batch",
                    events = listOf(record),
                ),
            )
            val snap = snapshotBy(older, ref).copyWith(epoch = 1)
            store.save(snap).written.assert().isTrue()
            leftStale(ref)
        }

        n.round()
        val entry = n.maintenance.leftAlone().single()
        entry.incomplete.assert().isEqualTo(3)
        entry.fields.assert().containsExactly("*")
    }

    /** The time between each two of these. */
    private fun List<Duration>.gaps(): List<Duration> = zipWithNext { earlier, later -> later - earlier }
}
