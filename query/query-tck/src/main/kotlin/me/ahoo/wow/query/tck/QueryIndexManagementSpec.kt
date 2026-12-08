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
import org.junit.jupiter.api.Assumptions.assumeTrue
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
 * collection, behind a transaction that holds it for long: a build or a drop there waits, building, or is put off
 * until the transaction ends, as the store does it.
 *
 * A store's test gives its index members under each `ddl` ([queries]), and the fixtures only a store can make: a build
 * held while it runs ([holdBuild]), a long transaction that holds its table ([holdWrites]), an index whose build was
 * interrupted ([interrupt]), an index of its operator's own ([operatorIndex]), the names of every index the table
 * holds ([indexNames]) and an index's identity, which a build gives anew ([identity]).
 */
@WowSpi
abstract class QueryIndexManagementSpec : SnapshotQueryFixtures() {
    /** The index members of this store's snapshot queries, opened with [ddl] as its `ddl`. */
    protected abstract fun queries(ddl: Ddl = Ddl.AUTO): SnapshotStoreQueries

    /**
     * Holds each index build that starts on [type]'s table or collection until the handle closes, as a long writer the
     * build waits for does: the build is under way, answered as building, and reads and writes go by it.
     */
    protected abstract fun holdBuild(): AutoCloseable

    /**
     * Opens a transaction that holds [type]'s table or collection as a long writer does, uncommitted, until the handle
     * closes: reads and other writes go by it, and a build or a drop waits for it to end, or is put off until then.
     */
    protected abstract fun holdWrites(): AutoCloseable

    /**
     * Leaves the index [name] of [type], built, as an interrupted build leaves it: there and not usable, or gone, where
     * the store keeps nothing of a build that did not finish.
     */
    protected abstract fun interrupt(name: String)

    /** Creates an index of the operator's own on [type]'s table or collection, under a name no store manages. */
    protected abstract fun operatorIndex(): String

    /** The names of every index [type]'s table or collection holds, the store's own included. */
    protected abstract fun indexNames(): Set<String>

    /** The identity of the index [name], which a build gives anew: equal before and after means not built again. */
    protected abstract fun identity(name: String): Any

    /**
     * Where the store holds one index of one specification: replaces the index [name] of [type] by one exactly as it,
     * under a name of the operator's own, and answers that name. Null, by default, for a store that holds several.
     */
    protected open fun sameSpecification(name: String): String? = null

    /**
     * The longest a read or a write may take behind a long transaction while a build or a drop meets it: the store's
     * own bound on how long a step holds them back, with room for the read and the write themselves.
     */
    protected open val heldWritesBound: Duration = ANSWER_BOUND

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
    fun `a held build should keep building, however long it is held`() {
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
        // Invalid where the store keeps what an interrupted build left, missing where it keeps nothing of it.
        val left = queries(Ddl.VALIDATE).manageIndexes(type, plan)
        left.assert().isIn(report(invalid = listOf(name)), report(missing = listOf(name)))
        queries().manageIndexes(type, plan)
            .assert().isEqualTo(report(created = listOf(name), missing = left.missing, invalid = left.invalid))
        // Built again, and valid.
        queries().inspectIndexes(type, plan).assert().isEqualTo(QueryIndexReport.NONE)
    }

    @Test
    fun `an index exactly as planned should be the planned one whatever its name, where a store holds one of each`() {
        seeded()
        val earlier = blocking { plan(STATUS) }
        val name = queries().manageIndexes(type, earlier).created.single()
        val twin = sameSpecification(name)
        assumeTrue(twin != null, "The store holds several indexes of one specification.")
        indexNames().assert().contains(twin).doesNotContain(name)
        // It stands as the planned index: nothing is built, missing or unplanned.
        queries().manageIndexes(type, earlier).assert().isEqualTo(QueryIndexReport.NONE)
        queries().inspectIndexes(type, earlier).assert().isEqualTo(QueryIndexReport.NONE)
        // Another plan's drop leaves it alone: its name is the operator's.
        val later = blocking { plan(AMOUNT_PATH) }
        queries().manageIndexes(type, later).unplanned.assert().isEmpty()
        queries().dropUnplannedIndexes(type, later).assert().isEmpty()
        indexNames().assert().contains(twin)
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
        val old = queries().manageIndexes(type, earlier).created.single()
        val later = blocking { plan(STATUS, AMOUNT_PATH) }
        val new = queries().inspectIndexes(type, later).missing.single()
        // The build waits for the long transaction, or is put off until it ends, or, where the store cannot see its
        // step wait, waits as long as the store's own bound on the transaction: a read and a write go by it.
        behindWrites("built", { queries().manageIndexes(type, later) }) { answer ->
            answer?.let { new in it.created || it.building.any { build -> build.name == new } }
                ?: queries().inspectIndexes(type, later).building.any { it.name == new }
        }
        settled(later).assert().isEqualTo(report(unplanned = listOf(old)))
        // The drop, in a call of its own, waits for it too, or gives up until it ends, while a read and a write go by.
        val dropped = behindWrites("dropped", { queries().dropUnplannedIndexes(type, later) }) { true }
        dropped.ifEmpty { queries().dropUnplannedIndexes(type, later) }.assert().containsExactly(old)
        queries().inspectIndexes(type, later).assert().isEqualTo(QueryIndexReport.NONE)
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

    /** Reads [type]'s records and writes one within [heldWritesBound]: neither waits behind a build or a drop. */
    private fun readAndWrite(id: String) = blocking {
        withTimeout(heldWritesBound) {
            withContext(Dispatchers.IO) {
                given(emptyList()).ids(MatchAllFilter).assert().isNotEmpty()
                store(listOf(snapshot(id, """{"name":"$id","status":"NEW","amount":1}""")))
            }
        }
    }

    /**
     * Runs [call] behind a long transaction ([holdWrites]): a read and a write ([readAndWrite], [id]) go by once it
     * waits, then, once [started] says of its answer (null while there is none) that the call met the transaction,
     * the transaction ends; answers what the call answered.
     */
    private fun <T> behindWrites(id: String, call: suspend () -> T, started: (answer: T?) -> Boolean): T {
        val holder = holdWrites()
        return runBlocking {
            val answer = async(Dispatchers.IO) { call() }
            try {
                delay(SETTLE)
                readAndWrite(id)
                withTimeout(ANSWER_BOUND) {
                    while (!started(if (answer.isCompleted) answer.await() else null)) {
                        delay(POLL)
                    }
                }
            } finally {
                holder.close()
            }
            answer.await()
        }
    }

    /** What stands of [plan] once each of its builds ended, asked again until none is missing or building. */
    private fun settled(plan: QueryIndexPlan): QueryIndexReport = blocking {
        withTimeout(ANSWER_BOUND) {
            while (queries().manageIndexes(type, plan).let { it.building.isNotEmpty() || it.missing != it.created }) {
                delay(POLL)
            }
        }
        queries().inspectIndexes(type, plan)
    }

    /**
     * Runs a build of [plan] held while it runs ([holdBuild]): [during] once [name] is building, then lets the build
     * go and answers what it then left.
     */
    private fun withHeldBuild(plan: QueryIndexPlan, name: String, during: () -> Unit): QueryIndexReport {
        val holder = holdBuild()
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
