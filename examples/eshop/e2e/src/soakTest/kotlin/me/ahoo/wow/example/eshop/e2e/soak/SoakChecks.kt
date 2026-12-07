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

package me.ahoo.wow.example.eshop.e2e.soak

import java.io.File
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The soak's checks: [sample]s while the soak runs (the checkpoints, the parked ledger and, every few samples, the
 * logs' contiguity), the [settle]ment once the load and the faults stop, and the [finalChecks].
 */
class SoakChecks(
    private val stack: SoakStack,
    private val config: SoakConfig,
    private val faults: FaultInjector,
    private val evidence: File,
    private val log: (String) -> Unit,
) {
    val invariants = Invariants()
    private val running = AtomicBoolean(true)
    private var sampler: Thread? = null
    private val checkpoints = HashMap<String, Long>()

    /** Since when each lease (`context|group|partition`) has had no live owner, and whether its stall is reported. */
    private val unowned = HashMap<String, Long>()
    private val stalled = HashSet<String>()

    /** Every stall of a partition without an owner: when it began, when it ended, the thread dumps taken. */
    val stalls = mutableListOf<MutableMap<String, Any?>>()

    /** Every parked entry seen, by database and key, with when it was first and last seen. */
    val parkedSeen = LinkedHashMap<String, MutableMap<String, Any?>>()
    var samples = 0
        private set
    var failedSamples = 0
        private set

    /** What the settlement found: how long it took, and what had not settled by its deadline. */
    val settlement = linkedMapOf<String, Any?>()

    fun startSampling() {
        sampler = thread(name = "soak-sampler", isDaemon = true) {
            while (running.get()) {
                sample()
                Thread.sleep(config.sampleInterval.toMillis())
            }
        }
    }

    fun stopSampling() {
        running.set(false)
        sampler?.join()
        sample()
    }

    /** One sample of every database; one that fails (PostgreSQL paused or restarting) is counted and skipped. */
    @Synchronized
    fun sample() {
        samples++
        SoakConfig.CONTEXTS.forEach { context ->
            try {
                stack.connect(SoakStack.DATABASES.getValue(context)).use { connection ->
                    val database = SoakDatabase(connection, context)
                    sampleCheckpoints(database)
                    sampleLeases(database)
                    sampleParked(database)
                    if (samples % CONTIGUITY_EVERY == 1) checkContiguity(database)
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Exception,
            ) {
                failedSamples++
                if (failedSamples % LOG_FAILED_EVERY == 1) log("sample of $context failed: $failure")
            }
        }
    }

    private fun sampleCheckpoints(database: SoakDatabase) {
        val now = System.currentTimeMillis()
        database.checkpoints().forEach { (key, position) ->
            val id = "${database.context}|$key"
            invariants.checkpointsMonotonic.check()
            val before = checkpoints.put(id, position)
            if (before != null && position < before) {
                invariants.checkpointsMonotonic.violate(
                    linkedMapOf(
                        "checkpoint" to id,
                        "before" to before,
                        "after" to position,
                        "at" to now,
                        "fault" to faultAround(now),
                    ),
                )
                log("checkpoint $id moved back from $before to $position")
            }
        }
    }

    /**
     * Tracks each lease that needs an owner ([LeaseLiveness]) and has no live one; one still without after
     * [OWNERLESS_LIMIT] is a stall, reported once with a thread dump of the context's nodes, and closed when the
     * partition has an owner again or needs none any more.
     */
    private fun sampleLeases(database: SoakDatabase) {
        val now = System.currentTimeMillis()
        // The leases first: a walk is completed before its lease is released, so a released lease read here finds
        // its walk completed.
        val leases = database.leases()
        val required = LeaseLiveness.requiringOwner(leases, database.walksDue(), database::walkLeaseGroup)
        val context = "${database.context}|"
        unowned.keys.filter { it.startsWith(context) && it.removePrefix(context) !in required }
            .forEach { closeStall(it, now, owner = null) }
        required.forEach { (key, lease) ->
            val id = "$context$key"
            val (owner, expiresAt) = lease
            if (expiresAt > now) {
                closeStall(id, now, owner)
                return@forEach
            }
            invariants.partitionsOwned.check()
            val since = unowned.getOrPut(id) { now }
            if (now - since > OWNERLESS_LIMIT.toMillis() && stalled.add(id)) {
                val dumps = stack.threadDumps(
                    database.context,
                    evidence,
                    "${id.replace('|', '_').replace('/', '_').replace(':', '_')}-$now"
                )
                val stall = linkedMapOf<String, Any?>(
                    "lease" to id,
                    "lastOwner" to owner,
                    "unownedSince" to since,
                    "reportedAt" to now,
                    "ended" to null,
                    "fault" to faultAround(since),
                    "nodes" to stack.nodes(database.context).map { it.id },
                    "threadDumps" to dumps.map { it.name },
                )
                stalls += stall
                invariants.partitionsOwned.violate(stall)
                log("lease $id has had no owner since $since (last $owner); thread dumps ${dumps.map { it.name }}")
            }
        }
    }

    /** The lease [id] waits for no owner any more: [owner] holds it, or (null) it needs none. */
    private fun closeStall(id: String, now: Long, owner: String?) {
        unowned.remove(id)
        if (stalled.remove(id)) {
            stalls.lastOrNull { it["lease"] == id }?.set("ended", now)
            stalls.lastOrNull { it["lease"] == id }?.set("owner", owner)
            log(if (owner != null) "lease $id has an owner again: $owner" else "lease $id needs no owner any more")
        }
    }

    private fun sampleParked(database: SoakDatabase) {
        val now = System.currentTimeMillis()
        val current = database.parked()
        current.forEach { (key, entry) ->
            val id = "${database.context}|$key"
            val seen = parkedSeen.getOrPut(id) {
                log("parked in ${database.context}: $key: ${entry["reason"]}")
                (entry + mapOf("firstSeen" to now, "fault" to faultAround(entry["failedAt"] as Long))).toMutableMap()
            }
            seen["lastSeen"] = now
            seen["reason"] = entry["reason"]
            seen["resolved"] = false
        }
        parkedSeen.filterKeys { it.startsWith("${database.context}|") && it.removePrefix("${database.context}|") !in current }
            .values.forEach { it["resolved"] = true }
    }

    private fun checkContiguity(database: SoakDatabase) {
        val tables = database.logTables().values
        invariants.logContiguous.check()
        database.partitionGaps(tables).forEach { gap ->
            invariants.logContiguous.violate(gap + ("at" to System.currentTimeMillis()))
            log("log gap: $gap")
        }
        tables.forEach { table ->
            database.versionGaps(table).forEach { gap ->
                invariants.logContiguous.violate(gap + ("at" to System.currentTimeMillis()))
                log("version gap: $gap")
            }
        }
    }

    /**
     * Waits until every checked-out order has settled, shipping each paid one the client did not ship (its checkout
     * did not see the payment), for at most [SoakConfig.quiescence]. Settled: shipped, or cancelled.
     */
    fun settle(load: SoakLoad) {
        val begun = System.nanoTime()
        val shipping = mutableSetOf<String>()
        val byBuyer = load.orders.associateBy { it.buyer }
        var pending: List<String> = emptyList()
        while (System.nanoTime() - begun < config.quiescence.toNanos()) {
            val numbers = runCatching { orderNumbers() }.getOrNull()
            val statuses = runCatching { orderStatuses() }.getOrNull()
            val checkedOut = runCatching { checkedOutBuyers() }.getOrNull()
            if (numbers != null && statuses != null && checkedOut != null) {
                // The orders whose checkout's answer did not name them, found by their buyer.
                numbers.forEach { (buyer, number) -> byBuyer[buyer]?.let { it.orderId = it.orderId ?: number } }
                shipPaid(load, checkedOut.mapNotNull { buyer -> byBuyer[buyer] }, statuses, shipping)
                pending = unsettled(checkedOut, numbers, statuses)
                if (pending.isEmpty()) break
            }
            Thread.sleep(SETTLE_POLL.toMillis())
        }
        settlement["millis"] = Duration.ofNanos(System.nanoTime() - begun).toMillis()
        settlement["shippedWhileSettling"] = shipping.size
        settlement["unsettled"] = pending.size
        settlement["unsettledOrders"] = pending.take(MAX_LISTED)
        log("settled in ${settlement["millis"]} ms, ${shipping.size} shipped while settling, ${pending.size} unsettled")
        // The snapshots trail the commits: give the last ones the time to be written.
        awaitSnapshots()
    }

    /** Ships each of [orders] that is paid and meant to be shipped, once ([shipping] holds those shipped). */
    private fun shipPaid(
        load: SoakLoad,
        orders: List<SoakOrder>,
        statuses: Map<String, String?>,
        shipping: MutableSet<String>
    ) {
        orders.filter { it.scenario == Scenario.PAID }.forEach { order ->
            val id = order.orderId ?: return@forEach
            if (statuses[id] == "PAID" && shipping.add(id)) load.ship(order)
        }
    }

    /**
     * The orders of the [checkedOut] buyers not settled yet (neither shipped nor cancelled), by number; a checkout
     * whose order the ordering has not submitted yet counts too, by its buyer.
     */
    private fun unsettled(
        checkedOut: List<String>,
        numbers: Map<String, String>,
        statuses: Map<String, String?>,
    ): List<String> = checkedOut.mapNotNull { buyer ->
        val number = numbers[buyer] ?: return@mapNotNull "$buyer (no order yet)"
        number.takeIf { statuses[it] != "SHIPPED" && statuses[it] != "CANCELLED" }
    }

    private fun orderStatuses(): Map<String, String?> = stack.connect(SoakStack.DATABASES.getValue("ordering")).use {
        SoakDatabase(it, "ordering").snapshotStatuses(ORDER_TABLE)
    }

    /**
     * The number of each buyer's order, by the order's owner: the ordering numbers the orders, and each soak buyer
     * checks out once.
     */
    private fun orderNumbers(): Map<String, String> = stack.connect(SoakStack.DATABASES.getValue("ordering")).use {
        SoakDatabase(it, "ordering").snapshotOwners(ORDER_TABLE).entries
            .mapNotNull { (id, owner) -> owner?.let { buyer -> buyer to id } }.toMap()
    }

    /** The buyers whose checkout the basket committed. */
    private fun checkedOutBuyers(): List<String> = stack.connect(SoakStack.DATABASES.getValue("basket")).use {
        SoakDatabase(
            it,
            "basket"
        ).requestIds(BASKET_TABLE, "%:checkout").keys.map { id -> id.removeSuffix(":checkout") }
    }

    private fun awaitSnapshots() {
        val until = System.nanoTime() + SNAPSHOT_DEADLINE.toNanos()
        while (System.nanoTime() < until) {
            val behind = SoakConfig.CONTEXTS.sumOf { context ->
                stack.connect(SoakStack.DATABASES.getValue(context)).use { connection ->
                    val database = SoakDatabase(connection, context)
                    database.logTables().values.sumOf { database.snapshotsBehind(it).size }
                }
            }
            if (behind == 0) return
            Thread.sleep(SETTLE_POLL.toMillis())
        }
    }

    /** The checks at the end, once settled: every invariant over the whole run, streamed so heap stays bounded (#7188). */
    fun finalChecks(load: SoakLoad) {
        val tablesByContext = SoakConfig.CONTEXTS.associateWith { context ->
            stack.connect(SoakStack.DATABASES.getValue(context)).use { connection ->
                val database = SoakDatabase(connection, context)
                checkContiguity(database)
                sampleParked(database)
                val tables = database.logTables()
                tables.values.forEach { table ->
                    invariants.readModelsConverge.check(database.aggregateCount(table))
                    database.snapshotsBehind(table).forEach { invariants.readModelsConverge.violate(it) }
                }
                tables
            }
        }
        checkParked()
        SoakFinalChecks(stack, config, invariants, ::faultAround).run(load.orders.toList(), tablesByContext)
    }

    private fun checkParked() {
        parkedSeen.values.forEach { entry ->
            invariants.parkedEmpty.check()
            if (entry["resolved"] != true) invariants.parkedEmpty.violate(entry)
        }
    }

    /** The fault whose window holds [at] (from its start to a minute after its recovery), if any. */
    fun faultAround(at: Long): String? = faults.timeline.lastOrNull { event ->
        event.began <= at && at <= (event.recovered ?: event.injected ?: Long.MAX_VALUE) + FAULT_TAIL.toMillis()
    }?.let { "${it.kind}@${it.began}" }

    companion object {
        const val SEED_STOCK = 1_000_000
        const val SHORT_STOCK = 1
        private const val ORDER_TABLE = "wow_log__eshop_ordering__order"
        private const val BASKET_TABLE = "wow_log__eshop_basket__basket"
        private const val CONTIGUITY_EVERY = 6
        private const val LOG_FAILED_EVERY = 10
        private const val MAX_LISTED = 50
        private val SETTLE_POLL: Duration = Duration.ofSeconds(5)
        private val SNAPSHOT_DEADLINE: Duration = Duration.ofSeconds(60)
        private val FAULT_TAIL: Duration = Duration.ofMinutes(1)
        private val OWNERLESS_LIMIT: Duration = Duration.ofMinutes(1)
    }
}
