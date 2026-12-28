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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.health.RoundFailures
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Lease
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Starting and stopping the partitions one [PartitionOwnership] holds, around their leases: [acquire] takes a
 * partition's lease, makes its gate and starts its runtimes, intake and timers; [handOff] stops them, in order, and
 * releases the lease; [dropLost] stops those whose lease was lost, together, and acquires again each one the node is
 * to keep once its own stop ended; [stop] stops the runtimes, the intake and the timers whole.
 *
 * It alone puts, removes and clears the entries of [gates], which the ownership builds and passes it; the ownership and
 * its [LeaseRenewals] only read them, and flip a gate's own fields.
 *
 * An acquisition is asked only when the node's [acquisitions] gate admits one: while the lease store fails, none for a
 * growing window, then one at a time; a partition not asked stays missing for a later reconcile.
 *
 * Each step it finishes for one partition, an acquisition started or given up, a hand-off or a drop, is reported to
 * [progressed]: the ownership takes a reconcile with no step for its reconcile timeout as stuck. A lease it takes while
 * the ownership is [fenced] is marked lost at once, so it is never renewed. A partition whose gate is lost before its
 * start ends, to a fence or a renewal, starts no timer ([PartitionWork]), or stops those it started once it ends.
 */
internal class PartitionRuns(
    private val group: LeaseGroup,
    private val node: String,
    private val leases: LeaseStore,
    private val options: ClusterOptions,
    private val timeSource: TimeSource,
    private val unrenewedLimit: Duration,
    private val gates: MutableMap<Int, PartitionGate>,
    /** The runtimes reading the partitions held: the context's (or the topic's), then its other groups'. */
    private val runtimes: List<SubscriptionRuntime>,
    private val intake: SubscriptionRuntime?,
    /** The context's timer runners and its jobs' bringing-in-line ([PartitionWork]). */
    private val timers: List<PartitionWork>,
    private val partitionChanged: (Int) -> Unit,
    /** Told each step finished for one partition. */
    private val progressed: () -> Unit = {},
    /** Whether the ownership is fenced: a lease taken now is not renewed. */
    private val fenced: () -> Boolean = { false },
    /** The bound on the group's lease calls, which the ownership builds: an acquisition runs within it. */
    private val leaseCalls: LeaseCalls = LeaseCalls(options.leaseParallelism),
    /** Told each partition handed off once its commands in flight are drained, before its lease is released. */
    private val drained: suspend (Int) -> Unit = {},
    /** The node's acquisitions on [leases], held back while the store fails ([AcquisitionGate]); none in some tests. */
    private val acquisitions: AcquisitionGate? = null,
    /** Partitions handed off by this node whose next owner has not been seen owning the lease yet (#10053). */
    private val handedOff: MutableSet<Int> = ConcurrentHashMap.newKeySet(),
    /** Told each step out of a partition or of the group that failed ([runPast]). */
    private val observer: Observer = Observer.NONE,
) {
    /**
     * Not cancellable: a lease acquired is either tracked by a gate or released. The partition's subscriptions read once
     * [reads] completes, when given. Runs within the group's bound on lease calls ([leaseCalls]).
     *
     * @return `true` if this call acquired the lease and opened the partition's gate; `false` otherwise.
     */
    suspend fun acquire(partition: Int, reads: Job?, failures: RoundFailures? = null): Boolean = leaseCalls.bounded {
        try {
            start(partition, reads, failures)
        } finally {
            progressed()
        }
    }

    private suspend fun start(partition: Int, reads: Job?, failures: RoundFailures?): Boolean {
        val caller = currentCoroutineContext()
        return withContext(NonCancellable) {
            val asked = timeSource.markNow()
            try {
                acquireLease(partition) ?: return@withContext false
            } catch (cancelled: CancellationException) {
                if (failures != null && caller.isActive) {
                    failures.record("partition $partition", cancelled)
                    return@withContext false
                }
                throw cancelled
            }
            // Tracked from now on, so the renewals keep the lease while the partition starts; it takes no command yet.
            val gate = PartitionGate(asked, unrenewedLimit)
            gate.current = !gate.overdue
            // Put before the fence is asked: a fence that falls after the put sees the gate when it walks the gates, and
            // one that fell before is seen here. Either way the gate is lost, never renewed, and expires for the others.
            handedOff.remove(partition)
            gates[partition] = gate
            closeIfFenced(gate)
            try {
                // Another node may have committed to the partition's aggregates since this one last cached them.
                partitionChanged(partition)
                runtimes.forEach { it.startPartition(partition, reads) }
                intake?.startPartition(partition, reads)
                // The timers and the jobs send commands as the partition's owner: never under a gate already lost.
                closeIfFenced(gate)
                if (!gate.lost) {
                    timers.forEach { it.startPartition(partition) }
                }
            } catch (cancelled: CancellationException) {
                // A start cancelled from within takes the same way out: when the caller itself stays active, a round
                // records it as a partition failure (#9778, #10056); otherwise it propagates as cancellation.
                val localFailure = failures != null && caller.isActive
                failedStart(partition, gate, cancelled, log = !localFailure)
                if (localFailure) {
                    failures.record("partition $partition", cancelled)
                    return@withContext false
                }
                throw cancelled
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                failedStart(partition, gate, failure, log = failures == null)
                failures?.record("partition $partition", failure)
                return@withContext false
            }
            gate.started()
            // A fence may have fallen while the partition started, its walk closing a gate this start then opened: asked
            // again once the gate is open, and closed at once.
            closeIfFenced(gate)
            if (gate.lost) {
                // Lost while it started, to a fence or a renewal: its timers and jobs, should they have started, stop now;
                // the next reconcile stops the rest, as any partition whose lease was lost.
                stopTimers(partition)
                logger.warn { "$node lost the lease of partition $partition of ${group.display} while starting it." }
                false
            } else {
                logger.debug { "$node acquired partition $partition of ${group.display}." }
                true
            }
        }
    }

    /** Logs a single INFO summary line for all partitions acquired during a reconcile wave. */
    internal fun logAcquired(partitions: Collection<Int>) {
        if (partitions.isEmpty()) return
        val count = partitions.size
        val noun = if (count == 1) "partition" else "partitions"
        logger.info { "$node acquired $count $noun (${formatPartitionRanges(partitions)}) of ${group.display}." }
    }

    /** Asks [leases] for [partition] once, through [acquisitions] when present. */
    private suspend fun acquireLease(partition: Int): Lease? {
        val acquire: suspend () -> Lease? = { leases.acquire(group, partition, node, options.leaseTtl) }
        val gate = acquisitions ?: return acquire()
        val admission = gate.admit() ?: return null
        return gate.recorded("an acquisition of partition $partition of ${group.display}", admission, acquire)
    }

    /** Closes [gate] for good when the ownership is fenced: it takes no command, and its lease is not renewed. */
    private fun closeIfFenced(gate: PartitionGate) {
        if (fenced()) {
            gate.lost = true
            gate.accepting = false
        }
    }

    /**
     * A start of [partition] that [failure] ended: logged when [log] (when no round report logs it), its timers,
     * intake and subscriptions stopped as a hand-off stops them, whichever had started, its lease released and its gate
     * removed.
     */
    private suspend fun failedStart(partition: Int, gate: PartitionGate, failure: Exception, log: Boolean) {
        if (log) {
            logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                "$node failed to start partition $partition of ${group.display} " +
                    "(${FailureReasons.DEFAULT.reasonOf(failure)}); releasing it."
            }
        }
        stopTimers(partition)
        stopIntake(partition)
        stopSubscriptions(partition)
        release(partition, gate)
        gates.remove(partition, gate)
    }

    /**
     * Hands off [handed] concurrently, each in order: stop accepting, drain, tell the log ([drained]), save
     * checkpoints, release. The releases run within the group's bound on lease calls ([leaseCalls]), which the
     * acquisitions share.
     */
    suspend fun handOff(handed: List<Int>) = coroutineScope {
        handed.map { partition ->
            async {
                val gate = gates[partition] ?: return@async
                gate.accepting = false
                stopTimers(partition)
                // The intake stops taking the partition's commands, settles those in flight and saves its checkpoint.
                stopIntake(partition)
                withTimeoutOrNull(options.drainTimeout) { gate.inFlight.awaitZero() } ?: logger.warn {
                    "$node handed off partition $partition of ${group.display} with commands still in flight."
                }
                runPast(node, group, "close the log's sequences of partition $partition", LOG_RESOLVES, observer) {
                    drained(partition)
                }
                stopSubscriptions(partition)
                leaseCalls.bounded { release(partition, gate) }
                dropStates(partition)
                handedOff += partition
                gates.remove(partition, gate)
                logger.info { "$node handed off partition $partition of ${group.display}." }
                progressed()
            }
        }.awaitAll()
    }

    /**
     * Stops [lost], the partitions whose lease expired before it was renewed (another node may own them now), together,
     * as a hand-off stops its partitions (#6379). Each one stops in order: its timers, its intake, its subscriptions,
     * its cached states, its gate. Each of [retaken] is acquired again once its own stop ended, never before, so this
     * node never reads a partition twice; one partition's stop holds up no other's, nor another's acquisition. The
     * first acquisition that failed is thrown once every partition stopped. A failed drop of a partition's cached
     * states is logged and its stop goes on, as a hand-off's does: [acquire] drops them again before it reads.
     */
    suspend fun dropLost(
        lost: Map<Int, PartitionGate>,
        retaken: Set<Int>,
        reads: Job?,
        failures: RoundFailures? = null,
        onAcquired: (Int) -> Unit = {},
    ) = supervisorScope {
        lost.map { (partition, gate) ->
            async {
                drop(partition, gate)
                if (partition in retaken && acquire(partition, reads, failures)) {
                    onAcquired(partition)
                }
            }
        }.awaitEach()
    }

    private suspend fun drop(partition: Int, gate: PartitionGate) {
        stopTimers(partition)
        stopIntake(partition)
        stopSubscriptions(partition)
        dropStates(partition)
        gates.remove(partition, gate)
        progressed()
    }

    private suspend fun dropStates(partition: Int) =
        runPast(node, group, "drop the cached states of partition $partition", STATES_DROPPED_AGAIN, observer) {
            partitionChanged(partition)
        }

    /**
     * Releases [partition]'s lease, [gate] marked released first: until the gate is removed, a renewal round that finds
     * the lease gone takes it for no loss.
     */
    private suspend fun release(partition: Int, gate: PartitionGate) {
        gate.released = true
        runPast(node, group, "release partition $partition", LEASE_EXPIRES, observer) {
            leases.release(group, partition, node)
        }
    }

    private suspend fun stopTimers(partition: Int) = timers.forEach { runner ->
        runPast(node, group, "stop the timers of partition $partition", OTHERS_STOPPED, observer) {
            runner.stopPartition(partition)
        }
    }

    private suspend fun stopIntake(partition: Int) =
        runPast(node, group, "stop the command intake of partition $partition", OTHERS_STOPPED, observer) {
            intake?.stopPartition(partition)
        }

    private suspend fun stopSubscriptions(partition: Int) = coroutineScope {
        val action = "stop the subscriptions of partition $partition"
        runtimes.forEach {
            launch { runPast(node, group, action, OTHERS_STOPPED, observer) { it.stopPartition(partition) } }
        }
    }

    /**
     * Stops the timers, the intake and the subscriptions, each failure observed and logged: a stop leaves none of them
     * running.
     */
    suspend fun stop() {
        timers.forEach {
            runPast(node, group, "stop the timers of ${group.display}", REST_STOPPED, observer) { it.stop() }
        }
        runPast(node, group, "stop the command intake of ${group.display}", REST_STOPPED, observer) { intake?.stop() }
        runtimes.forEach {
            runPast(node, group, "stop the subscriptions of ${group.display}", REST_STOPPED, observer) { it.stop() }
        }
    }

    /** Forgets every partition at once, as a crash would: the gates are dropped, nothing is stopped or released. */
    fun clear() {
        gates.clear()
        handedOff.clear()
    }

    private companion object {
        /** What follows a stop of one of a partition's parts that failed. */
        const val OTHERS_STOPPED = "the partition's other parts are stopped all the same"

        /** What follows a stop of the whole runtimes, intake or timers that failed. */
        const val REST_STOPPED = "the others are stopped all the same"

        /** What follows a release that failed. */
        const val LEASE_EXPIRES = "its lease expires on its own"

        /** What follows a failed close of the sequences the log gave the partition's owner ahead. */
        const val LOG_RESOLVES = "the next owner's tail resolves them after its grace"

        /** What follows a failed drop of a partition's cached states. */
        const val STATES_DROPPED_AGAIN = "they are dropped again before the partition is taken back"
    }
}

/**
 * Runs [block], [action] of [node] in [group]; a failure, never a cancellation, is told to [observer], logged at WARN
 * with what follows it ([then]) and not thrown: what happens all the same. A loop's round reports itself instead
 * ([me.ahoo.wow.runtime.health.reportRound]).
 */
internal suspend fun runLogged(
    node: String,
    group: LeaseGroup,
    action: String,
    then: String,
    observer: Observer = Observer.NONE,
    block: suspend () -> Unit
) = runLogged(node, group.display, action, then, observer, block)

@Suppress("TooGenericExceptionCaught") // Whatever failed, what follows it is the caller's to say.
private suspend fun runLogged(
    node: String,
    place: String,
    action: String,
    then: String,
    observer: Observer,
    block: suspend () -> Unit
) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        observer.observed(NodeStepFailed.of(NodeStepFailed.Step.PARTITION_STEP, place, failure))
        logger.warn(FailureReasons.DEFAULT.forLog(failure)) { "$node failed to $action in $place; $then." }
    }
}

/**
 * [runLogged] for a step on the way out of a partition or a group (a hand-off, a drop, a stop, a step-out, the undo of
 * a start): a cancellation of the block's own (a timeout that escaped a store's call, say) is that step's failure,
 * observed and logged, and the way out goes on to what follows; the caller's own cancellation is thrown (#9778).
 */
internal suspend fun runPast(
    node: String,
    group: LeaseGroup,
    action: String,
    then: String,
    observer: Observer = Observer.NONE,
    block: suspend () -> Unit
) = runPast(node, group.display, action, then, observer, block)

/** [runPast] for a step out of [place], a context or a service, rather than of a lease group. */
internal suspend fun runPast(
    node: String,
    place: String,
    action: String,
    then: String,
    observer: Observer = Observer.NONE,
    block: suspend () -> Unit
) {
    try {
        runLogged(node, place, action, then, observer, block)
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        observer.observed(NodeStepFailed.of(NodeStepFailed.Step.PARTITION_STEP, place, cancelled))
        logger.warn(FailureReasons.DEFAULT.forLog(cancelled)) {
            "$node failed to $action in $place, with a cancellation of its own; $then."
        }
    }
}

/**
 * Awaits every one of these, then throws the first failure among them: in a supervisor scope, one that fails leaves
 * the others running to their end, a partition's stop above all.
 */
internal suspend fun List<Deferred<*>>.awaitEach() {
    val failures = map { deferred -> runCatching { deferred.await() }.exceptionOrNull() }
    failures.firstOrNull { it != null }?.let { throw it }
}

/** Formats [partitions] as compact sorted ranges, e.g. `"0..2, 5, 8..9"` or `"0..63"`. */
internal fun formatPartitionRanges(partitions: Collection<Int>): String {
    val sorted = partitions.toSortedSet()
    if (sorted.isEmpty()) return ""
    val ranges = mutableListOf<String>()
    val iterator = sorted.iterator()
    var start = iterator.next()
    var end = start
    while (iterator.hasNext()) {
        val current = iterator.next()
        if (current == end + 1) {
            end = current
        } else {
            ranges += formatRange(start, end)
            start = current
            end = current
        }
    }
    ranges += formatRange(start, end)
    return ranges.joinToString(", ")
}

private fun formatRange(start: Int, end: Int): String = if (start == end) "$start" else "$start..$end"

// The lines moved from the ownership keep its logger's name.
private val logger = KotlinLogging.logger(PartitionOwnership::class.java.name)
