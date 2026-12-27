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

package me.ahoo.wow.runtime.cluster

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.health.launchWorker
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One renewal round of [node] in [group]: the [leases] it held, of which [lost] were found already expired or
 * taken, or went unrenewed for `leaseTtl − renewInterval`, and [failed] threw, and how long the round
 * took. A round longer than `leaseTtl − renewInterval` lets the node's own leases expire between renewals.
 */
@InternalWowApi
data class RenewalRound(
    val group: LeaseGroup,
    val node: String,
    val leases: Int,
    val lost: Int,
    val failed: Int,
    val duration: Duration,
)

/**
 * The renewals of the leases one [PartitionOwnership] holds, and their fencing: every round renews all of them with one
 * [LeaseStore.renew], and a lease the store did not give back, or one left unrenewed for [unrenewedLimit]
 * (`leaseTtl − renewInterval`), is taken as lost: its partition stops taking commands at once, and the reconciler is
 * woken ([wake]) to stop it. Each round is reported to [renewalRounds].
 *
 * It reads [gates], which the ownership builds and alone changes, and flips only a gate's own fields
 * ([PartitionGate.renewedAt], [PartitionGate.lost], [PartitionGate.accepting]): it never puts, removes or clears an entry.
 */
internal class LeaseRenewals(
    private val group: LeaseGroup,
    private val node: String,
    private val leases: LeaseStore,
    private val options: ClusterOptions,
    private val timeSource: TimeSource,
    private val gates: Map<Int, PartitionGate>,
    private val unrenewedLimit: Duration,
    private val renewalRounds: (RenewalRound) -> Unit,
    /** The node's acquisitions on [leases]: a renewal that fails, or leases left unrenewed, hold them back. */
    private val acquisitions: AcquisitionGate? = null,
    private val wake: () -> Unit,
) {
    /**
     * Launches the renewals' loop in [scope]: a round ([renew]) every [ClusterOptions.renewInterval], counted from the
     * start of the previous one, until [steppedOut] or the scope stops.
     *
     * A loop that ends otherwise ended on an error no round catches (`NodeLoops.kt`): nothing restarts it, so the node
     * can renew no lease of [group] again. [ended] is then called with why ([ENDED]), apart from the loop, for the node
     * to step out of the group rather than acquire its partitions again, each one only to lose it once it is overdue.
     *
     * A loop the scope's stop ended (the ownership's stop, abandon or abort cancel its root) ended nothing. That cancel
     * reaches the loop and its watch one after the other, so the loop may complete, and resume the watch, before the
     * watch is cancelled (#7078). The scope's job is no longer active from the start of that cancel, before it reaches
     * either, so the watch reads the stop from it, not from the loop, which reads as cancelled after its own failure too.
     */
    fun launchIn(scope: CoroutineScope, steppedOut: () -> Boolean, ended: suspend (String) -> Unit): Job {
        val owner = scope.coroutineContext.job
        val loop = scope.launchWorker("lease renewals", onDemand = true) {
            if (steppedOut()) {
                return@launchWorker false
            }
            val started = timeSource.markNow()
            // One with no lease left to renew, all of them lost to failed renewals say, does not show that they work.
            reportRound("renew the leases", Round::asked) { renew().also { round -> round.failure?.let { throw it } } }
            delay(options.renewInterval - started.elapsedNow())
            true
        }
        scope.launch {
            loop.join()
            if (owner.isActive && !steppedOut()) {
                logger.error {
                    "The lease renewals of $node in ${group.display} ended, and nothing restarts them: the node steps out of " +
                        "${group.display} and acquires none of its partitions again, so the other nodes take them over."
                }
                ended(ENDED)
            }
        }
        return loop
    }

    /**
     * Renews every held lease once, all with one [LeaseStore.renew]. A partition the call does not
     * give back is lost, unless this node released it meanwhile ([PartitionGate.released]) or handed it off; a call that
     * throws leaves every lease to the next round, each lost only once it is overdue: one this node held current that is
     * overdue by then holds the node's acquisitions back, as [loseOverdue] does. A released lease is not asked.
     */
    @Suppress("TooGenericExceptionCaught") // A failed renewal is retried on the next round.
    suspend fun renew(): Round {
        val started = timeSource.markNow()
        var thrown: Exception? = null
        // A lease left unrenewed too long is taken as lost here, not renewed.
        val overdue = loseOverdue()
        // A lease this node released, or is releasing, is no longer renewed: it ends released, or expires by its TTL.
        val held = gates.entries.filter { !it.value.lost && !it.value.released }.map { it.key to it.value }
        var lost = overdue
        var failed = 0
        if (held.isNotEmpty()) {
            val asked = timeSource.markNow()
            val renewed = try {
                val partitions = held.map { it.first }
                val renew: suspend () -> List<Lease> =
                    { leases.renew(group, partitions, node, options.leaseTtl) }
                inTime("a renewal of ${held.size} leases of ${group.display}", renew).mapTo(HashSet()) { it.partition }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                thrown = failure
                null
            }
            var woke = false
            var lapsed = 0
            held.forEach { (partition, gate) ->
                when (renewalOf(partition, gate, asked, renewed)) {
                    Renewal.LAPSED -> {
                        lost++
                        woke = true
                        lapsed++
                    }
                    Renewal.NEWLY_LOST -> {
                        lost++
                        woke = true
                    }
                    Renewal.LOST -> lost++
                    Renewal.FAILED -> failed++
                    Renewal.RENEWED -> Unit
                }
            }
            // Renewals stopped succeeding: hold acquisitions before waking the reconciler, so it never asks the store
            // before the gate is HOLDING ([loseOverdue]).
            if (lapsed > 0) {
                acquisitions?.failed("renewing $lapsed leases of ${group.display} for $unrenewedLimit", hold = true)
            }
            if (woke) {
                wake()
            }
        }
        report(RenewalRound(group, node, held.size + overdue, lost, failed, started.elapsedNow()))
        return Round(asked = held.isNotEmpty(), thrown)
    }

    /** What came of a round ([renew]), for the loop's report: whether it [asked] the store, and what the call threw. */
    class Round(val asked: Boolean, val failure: Exception?)

    /**
     * How [partition]'s lease fared in a round asked at [asked]: [renewed] the partitions renewed, null on a failure, in
     * which a lease overdue by the answer is [Renewal.LAPSED] when this node held it current, else lost as any other.
     */
    private fun renewalOf(partition: Int, gate: PartitionGate, asked: TimeMark, renewed: Set<Int>?): Renewal {
        if (renewed == null) {
            if (gate.lost) {
                // Taken as lost while the call ran, overdue ([inTime]) or fenced: the round reports it.
                return Renewal.LOST
            }
            if (!loseIfOverdue(partition, gate)) {
                return Renewal.FAILED
            }
            // Overdue while the failing call ran: a lease held current lapsed, renewals having stopped succeeding;
            // one overdue from the start came from a slow acquisition that the store did answer.
            return if (gate.current) Renewal.LAPSED else Renewal.NEWLY_LOST
        }
        if (gate.lost) {
            // Taken as lost while the round ran, overdue: the round reports it.
            return Renewal.LOST
        }
        if (partition in renewed) {
            gate.renewedAt = asked
            gate.current = true
            return Renewal.RENEWED
        }
        if (gate.released || gates[partition] !== gate) {
            // Released by this node meanwhile, in a hand-off or a failed start, its gate removed or not yet: nothing
            // was lost.
            return Renewal.RENEWED
        }
        logger.warn { "$node lost the lease of partition $partition of ${group.display}." }
        gate.lost = true
        gate.accepting = false
        return Renewal.NEWLY_LOST
    }

    /**
     * Runs a renewal ([renew], recorded on [acquisitions] as [what]), taking each lease that goes overdue while it runs
     * as lost as it does ([loseOverdue]), not once the store answers: a store may take up to the TTL to answer, and one
     * that blocks its thread (JDBC, a synchronous driver) is not given up by a cancellation, so a partition would
     * otherwise keep running up to about `renewInterval` past its lease's expiry. A watch beside the call does it; the
     * round neither waits for the watch nor suspends after the answer, so the answer is read as it comes.
     */
    private suspend fun inTime(what: String, renew: suspend () -> List<Lease>): List<Lease> {
        val watch = CoroutineScope(currentCoroutineContext()).launch {
            while (true) {
                delay((untilOverdue() ?: break).coerceAtLeast(MIN_WAIT))
                try {
                    loseOverdue()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                    // The round's own check after the answer takes the overdue leases as lost then.
                    logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                        "$node failed to take its overdue leases of ${group.display} as lost: " +
                            "${FailureReasons.DEFAULT.reasonOf(failure)}."
                    }
                    break
                }
            }
        }
        try {
            return acquisitions?.recorded(what, call = renew) ?: renew()
        } finally {
            watch.cancel()
        }
    }

    /** How long until the first lease still taking commands goes overdue ([loseIfOverdue]), or null when none does. */
    private fun untilOverdue(): Duration? =
        gates.values.filter { it.accepting && !it.lost }.minOfOrNull { it.untilOverdue }

    private fun report(round: RenewalRound) {
        val margin = options.leaseTtl - options.renewInterval
        if (round.duration > margin / 2) {
            logger.warn {
                "$node took ${round.duration} to renew ${round.leases} leases of ${group.display}, more than half the margin " +
                    "$margin before they expire; lost ${round.lost}, failed ${round.failed}."
            }
        } else {
            logger.debug { "$node renewed ${round.leases} leases of ${group.display} in ${round.duration}." }
        }
        try {
            renewalRounds(round)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                "The renewal round hook of $node in ${group.display} failed: ${FailureReasons.DEFAULT.reasonOf(
                    failure
                )}."
            }
        }
    }

    /**
     * Takes the leases left unrenewed for `leaseTtl − renewInterval` as lost here, and holds the node's acquisitions back
     * ([acquisitions]) when one of them was current before ([PartitionGate.current]), renewals having stopped: the
     * store may be unreachable while the log is not, and the lease may expire before the next round renews it. The
     * partition stops as if its lease were lost, without a release the store would not take either; once renewals
     * work again, the next reconcile acquires it anew.
     */
    fun loseOverdue(): Int {
        var lapsed = 0
        val lost = gates.count { (partition, gate) ->
            loseIfOverdue(partition, gate).also { if (it && gate.current) lapsed++ }
        }
        // Renewals that stopped succeeding are the store failing; a lease overdue on arrival is a slow answer.
        // Hold acquisitions before waking the reconciler so it never asks the store before the gate is HOLDING.
        if (lapsed > 0) {
            acquisitions?.failed("renewing $lapsed leases of ${group.display} for $unrenewedLimit", hold = true)
        }
        if (lost > 0) {
            wake()
        }
        return lost
    }

    /** Takes [gate]'s lease as lost when it is overdue (see [loseOverdue]); whether it did now. */
    private fun loseIfOverdue(partition: Int, gate: PartitionGate): Boolean {
        if (gate.lost || !gate.accepting || !gate.overdue) {
            return false
        }
        logger.error {
            "$node has not renewed the lease of partition $partition of ${group.display} for $unrenewedLimit; it stops the " +
                "partition before the lease may expire."
        }
        gate.lost = true
        gate.accepting = false
        return true
    }

    /** [LAPSED]: a lease this node held current, overdue by the answer of a renewal that failed. */
    private enum class Renewal { RENEWED, LOST, NEWLY_LOST, LAPSED, FAILED }

    private companion object {
        // The lines moved from the ownership keep its logger's name.
        val logger = KotlinLogging.logger(PartitionOwnership::class.java.name)

        /** The shortest a round's watch waits before it looks for overdue leases again ([inTime]). */
        val MIN_WAIT = 1.milliseconds

        /** Why a node steps out of a group whose renewals ended ([launchIn]). */
        const val ENDED = "its lease renewals ended"
    }
}
