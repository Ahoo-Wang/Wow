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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.index.QueryIndexPlan
import me.ahoo.wow.query.store.QueryIndexNames
import me.ahoo.wow.query.store.QueryIndexReport
import me.ahoo.wow.query.store.SnapshotStoreQueries
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * The contract of a store's index members ([SnapshotStoreQueries], #8435), held for every store with the same cases:
 * a planned index is built once and never again; a changed definition is another index, built beside the one it
 * replaces, which stays valid until it is dropped, and is dropped only once the plan is valid; a build another manager
 * runs is answered as building, at once, never waited for; an interrupted build is built again; no index of a name
 * the store does not manage is dropped; and no build or drop holds back the reads and writes of the table or
 * collection, behind a transaction that holds it for long.
 *
 * A store's test gives its index members under each `ddl` ([queries]), and the fixtures only a store can make: a
 * long transaction that holds its table ([hold]), an index whose build was interrupted ([interrupt]), an index of its
 * operator's own ([operatorIndex]), the names of every index the table holds ([indexNames]) and an index's identity,
 * which a build gives anew ([identity]).
 */
@WowSpi
abstract class QueryIndexManagementSpec : SnapshotQueryFixtures() {
    /** The index members of this store's snapshot queries, opened with [ddl] as its `ddl`. */
    protected abstract fun queries(ddl: Ddl = Ddl.AUTO): SnapshotStoreQueries

    /**
     * Opens a transaction that holds [type]'s table or collection as a long writer does, uncommitted, until the handle
     * closes: a build waits for it to end, reads and other writes do not.
     */
    protected abstract fun hold(): AutoCloseable

    /** Leaves the index [name] of [type], built, as an interrupted build leaves it: there, and not usable. */
    protected abstract fun interrupt(name: String)

    /** Creates an index of the operator's own on [type]'s table or collection, under a name no store manages. */
    protected abstract fun operatorIndex(): String

    /** The names of every index [type]'s table or collection holds, the store's own included. */
    protected abstract fun indexNames(): Set<String>

    /** The identity of the index [name], which a build gives anew: equal before and after means not built again. */
    protected abstract fun identity(name: String): Any

    private suspend fun plan(vararg keys: String): QueryIndexPlan = indexPlan(INDEX to keys.toList())

    /** Two indexes, each of one key, built one after the other. */
    private suspend fun two(): QueryIndexPlan = indexPlan(INDEX to listOf(STATUS), SECOND to listOf(AMOUNT_PATH))

    /** Stores the records an index is built over, and the table or collection they are in. */
    private fun seeded() = blocking {
        store(orders())
        queries().prepare(type)
    }

    @Test
    fun `a planned index should be built once, under a managed name, and never again`() {
        seeded()
        val plan = blocking { plan(STATUS) }
        val built = queries().manageIndexes(type, plan)
        val name = built.created.single()
        built.assert().isEqualTo(report(created = listOf(name), missing = listOf(name)))
        QueryIndexNames.isManaged(name).assert().isTrue()
        indexNames().assert().contains(name)
        val identity = identity(name)
        queries().manageIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        identity(name).assert().isEqualTo(identity)
        queries().inspectIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `validate should answer what is missing, building and dropping nothing`() {
        seeded()
        val plan = blocking { plan(STATUS) }
        val before = indexNames()
        val missing = queries(Ddl.VALIDATE).manageIndexes(type, plan)
        missing.assert().isEqualTo(report(missing = listOf(missing.missing.single())))
        queries(Ddl.VALIDATE).inspectIndexes(type, plan).assert().isEqualTo(missing)
        queries(Ddl.VALIDATE).dropUnplannedIndexes(type, plan).assert().isEmpty()
        indexNames().assert().isEqualTo(before)
        queries(Ddl.NONE).manageIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
        queries(Ddl.NONE).inspectIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `a changed definition should be built beside the index it replaces, which goes only once it stands`() {
        seeded()
        val earlier = blocking { plan(STATUS) }
        val old = queries().manageIndexes(type, earlier).created.single()
        val later = blocking { plan(STATUS, AMOUNT_PATH) }
        val replacement = queries().inspectIndexes(type, later)
        val new = replacement.missing.single()
        replacement.assert().isEqualTo(report(missing = listOf(new), unplanned = listOf(old)))
        // Nothing is dropped while the plan is not valid.
        queries().dropUnplannedIndexes(type, later).assert().isEmpty()
        val identity = identity(old)
        withHeldBuild(later, new) {
            val held = queries().inspectIndexes(type, later)
            held.building.map { it.name }.assert().containsExactly(new)
            held.unplanned.assert().containsExactly(old)
            queries().dropUnplannedIndexes(type, later).assert().isEmpty()
            identity(old).assert().isEqualTo(identity)
        }.assert().isEqualTo(report(created = listOf(new), missing = listOf(new), unplanned = listOf(old)))
        queries().dropUnplannedIndexes(type, later).assert().containsExactly(old)
        indexNames().assert().doesNotContain(old)
        queries().inspectIndexes(type, later).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `a build another manager runs should be answered as building at once, its progress with it`() {
        seeded()
        val plan = blocking { plan(STATUS) }
        val name = queries().inspectIndexes(type, plan).missing.single()
        withHeldBuild(plan, name) {
            val other = atOnce { queries().manageIndexes(type, plan) }
            other.created.assert().isEmpty()
            val build = other.building.single()
            build.name.assert().isEqualTo(name)
            build.builder.assert().isNotNull()
            build.phase.assert().isNotNull()
        }
    }

    @Test
    fun `every planned index another manager's build keeps from a manager should be answered as building at once`() {
        seeded()
        val plan = blocking { two() }
        val (first, second) = queries().inspectIndexes(type, plan).missing
        withHeldBuild(plan, first) {
            // The first one builds; the second waits for the same manager: neither is this one's to build.
            val other = atOnce { queries().manageIndexes(type, plan) }
            other.created.assert().isEmpty()
            other.building.map { it.name }.assert().containsExactlyInAnyOrder(first, second)
            other.building.forEach { it.builder.assert().isNotNull() }
        }.created.assert().containsExactly(first, second)
    }

    @Test
    fun `a build of an index the plan does not name should be no reason to wait, nor a reason to drop`() {
        seeded()
        val earlier = blocking { plan(STATUS) }
        val old = queries().manageIndexes(type, earlier).created.single()
        val later = blocking { plan(STATUS, AMOUNT_PATH) }
        val new = queries().inspectIndexes(type, later).missing.single()
        withHeldBuild(later, new) {
            // A node of the earlier plan: its index stands, and another plan's build is only unplanned.
            atOnce { queries().manageIndexes(type, earlier) }.assert().isEqualTo(report(unplanned = listOf(new)))
            atOnce { queries().dropUnplannedIndexes(type, earlier) }.assert().isEmpty()
            indexNames().assert().contains(old, new)
        }
    }

    @Test
    fun `a build behind a long transaction should keep building, however long it waits`() {
        seeded()
        val plan = blocking { plan(STATUS) }
        val name = queries().inspectIndexes(type, plan).missing.single()
        withHeldBuild(plan, name) {
            // Longer than any lock wait a schema step takes: the build is not given up and taken again.
            val started = TimeSource.Monotonic.markNow()
            while (started.elapsedNow() < LONG_HOLD) {
                queries().inspectIndexes(type, plan).building.map { it.name }.assert().containsExactly(name)
                Thread.sleep(POLL.inWholeMilliseconds)
            }
        }.created.assert().containsExactly(name)
    }

    @Test
    fun `an interrupted build should be built again`() {
        seeded()
        val plan = blocking { plan(STATUS) }
        val name = queries().manageIndexes(type, plan).created.single()
        interrupt(name)
        queries(Ddl.VALIDATE).manageIndexes(type, plan).assert().isEqualTo(report(invalid = listOf(name)))
        queries().manageIndexes(type, plan).assert().isEqualTo(report(created = listOf(name), invalid = listOf(name)))
        // Built again, and valid.
        queries().inspectIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `no index of a name the store does not manage should be dropped`() {
        seeded()
        val earlier = blocking { plan(STATUS) }
        val own = indexNames()
        val operator = operatorIndex()
        val old = queries().manageIndexes(type, earlier).created.single()
        val later = blocking { plan(AMOUNT_PATH) }
        queries().manageIndexes(type, later).unplanned.assert().containsExactly(old)
        queries().dropUnplannedIndexes(type, later).assert().containsExactly(old)
        indexNames().assert().contains(operator).containsAll(own)
    }

    @Test
    fun `no build or drop should hold back the table's reads and writes behind a long transaction`() {
        seeded()
        val earlier = blocking { plan(STATUS) }
        queries().manageIndexes(type, earlier)
        val later = blocking { plan(STATUS, AMOUNT_PATH) }
        val new = queries().inspectIndexes(type, later).missing.single()
        // The build waits for the long transaction; a read and a write go by it.
        withHeldBuild(later, new) {
            readAndWrite("built")
            queries().inspectIndexes(type, later).building.map { it.name }.assert().containsExactly(new)
        }
        // The drop waits for it too, in a call of its own, while a read and a write go by.
        val holder = hold()
        val dropping = runBlocking {
            async(Dispatchers.IO) { queries().dropUnplannedIndexes(type, later) }.also {
                delay(SETTLE)
                readAndWrite("dropped")
                it.isActive.assert().isTrue()
                holder.close()
            }.await()
        }
        dropping.assert().hasSize(1)
    }

    private fun report(
        created: List<String> = emptyList(),
        missing: List<String> = emptyList(),
        invalid: List<String> = emptyList(),
        unplanned: List<String> = emptyList(),
    ) = QueryIndexReport(created, missing, invalid, emptyList(), unplanned)

    /**
     * [block], answered within [ANSWER_BOUND] on a thread of its own, or a [java.util.concurrent.TimeoutException]: a
     * call that waited for a build would answer only once the build ended, which the test holds back meanwhile.
     */
    private fun <T> atOnce(block: suspend () -> T): T =
        CompletableFuture.supplyAsync { runBlocking { block() } }.get(
            ANSWER_BOUND.inWholeMilliseconds,
            TimeUnit.MILLISECONDS
        )

    /** Reads [type]'s records and writes one, each within [ANSWER_BOUND]: neither waits behind a build or a drop. */
    private fun readAndWrite(id: String) = blocking {
        withTimeout(ANSWER_BOUND) {
            withContext(Dispatchers.IO) {
                given(emptyList()).ids(MatchAllFilter).assert().isNotEmpty()
                store(listOf(snapshot(id, """{"name":"$id","status":"NEW","amount":1}""")))
            }
        }
    }

    /**
     * Runs a build of [plan] behind a long transaction ([hold]): [during] once [name] is building, then ends the
     * transaction and answers what the build then left.
     */
    private fun withHeldBuild(plan: QueryIndexPlan, name: String, during: () -> Unit): QueryIndexReport {
        val holder = hold()
        return runBlocking {
            val building = async(Dispatchers.IO) { queries().manageIndexes(type, plan) }
            try {
                withTimeout(ANSWER_BOUND) {
                    while (queries().inspectIndexes(type, plan).building.none { it.name == name }) {
                        delay(POLL)
                    }
                }
                during()
            } finally {
                holder.close()
            }
            building.await()
        }
    }

    private companion object {
        const val INDEX = "ix_tck_status"
        const val SECOND = "ix_tck_amount"
        const val STATUS = "state.status"
        const val AMOUNT_PATH = "state.amount"
        val POLL: Duration = 20.milliseconds
        val SETTLE: Duration = 300.milliseconds

        /** Past the store's lock wait of a schema step (5 s): what a build behind a long transaction outlasts. */
        val LONG_HOLD: Duration = 6.seconds

        /** Within a store's one lock wait: an answer that came after waiting for a build would take longer. */
        val ANSWER_BOUND: Duration = 4.seconds
    }
}
