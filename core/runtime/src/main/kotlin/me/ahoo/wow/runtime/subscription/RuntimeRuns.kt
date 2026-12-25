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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.spi.subscription.Checkpoint
import java.util.concurrent.ConcurrentHashMap

/**
 * A run of a [SubscriptionRuntime], from its start to its stop. Guarded by its `lifecycle`, except [workers], which
 * waits and the checkpoint ticker read from any thread.
 */
internal class Running(
    val root: Job,
    val scope: CoroutineScope,
    /** The aggregates held back in the partitions the run starts, the moved ones looked for once. */
    val parked: ParkedAtStart,
) {
    val partitions = ConcurrentHashMap<Int, PartitionRun>()
    val workers = ConcurrentHashMap<Pair<String, Int>, SubscriptionWorker>()

    /** The saves a held lane asked for ([SubscriptionWorker.hold]), as many as asked meanwhile taken as one. */
    val saveRequests = Channel<Unit>(Channel.CONFLATED)

    /**
     * The partitions [SubscriptionRuntime.startPartition] is reading the starts of, outside the mutex, each done once
     * it opened.
     */
    val starting = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

    /**
     * The partitions [SubscriptionRuntime.stopPartition] is stopping, outside the mutex, each done once its workers
     * are gone: a start of the partition, and the run's own stop, wait for it.
     */
    val stopping = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()

    /**
     * The partitions [PartitionRestarts] took out of the run to start them again, until each is read again: a stop of
     * one meanwhile takes it off, and its restart then opens nothing.
     */
    val restarting = ConcurrentHashMap<Int, PartitionRestart>()

    /** Per partition, the subscriptions that had read it when the runtime started ([WorkerStarts.joinedSubscriptions]). */
    var joined: Map<Int, Set<String>> = emptyMap()

    /**
     * Partition heads verified when the run started, each consumed once by the first [SubscriptionRuntime.startPartition]
     * of that partition so startup does not re-read every partition's head; later re-acquisitions read fresh.
     */
    val startHeads = ConcurrentHashMap<Int, Long>()
}

/** A restart of a partition under way: the [job] it runs in, and whether its starts fail ([failures]). */
internal class PartitionRestart(val job: Job, val failures: ReadFailures)

/**
 * One partition being read: its shared tail and catch-up reads, and its subscriptions' lanes, stopped together.
 * Its reads wait for [reads], when given ([SubscriptionRuntime.startPartition]). It started under the store's crash-life
 * [life], read before its checkpoints were; null where the checkpoints cover no snapshot ([CheckpointFlush]).
 */
internal class PartitionRun(
    val partition: Int,
    run: Running,
    val reads: Job?,
    val life: String?,
    source: EntrySource,
    options: SubscriptionOptions,
    catchUps: Semaphore?,
) {
    val readersJob = SupervisorJob(run.root)
    val lanesJob = SupervisorJob(run.root)
    val lanes = CoroutineScope(run.scope.coroutineContext + lanesJob)
    val runner = PartitionRunner(
        partition,
        source,
        CoroutineScope(run.scope.coroutineContext + readersJob),
        options,
        reads,
        catchUps,
    )
    val workers = ArrayList<SubscriptionWorker>()

    /**
     * Workers placed at the beginning by this start, with every checkpoint this start stored or tried to store for
     * each before the partition opened (#10855). Cleared once the partition reads.
     */
    private val beginnings = ConcurrentHashMap<SubscriptionWorker, MutableSet<Checkpoint>>()

    /** Whether the partition reads: not held back, nor waiting for a catch-up permit. */
    val reading: Boolean get() = runner.reading

    /**
     * Adds [worker] to the partition, recording its beginning checkpoint when this start placed it there, or that it is
     * yet to find where it starts.
     */
    fun take(worker: SubscriptionWorker, start: WorkerStart) {
        workers += worker
        worker.saves.locating = start.search != null
        start.placedAtBeginning?.let { recordBeginning(worker, it) }
    }

    /** Records [checkpoint] as one this start stored or tried to store for [worker] from the beginning. */
    fun recordBeginning(worker: SubscriptionWorker, checkpoint: Checkpoint) {
        if (!reading) {
            beginnings.computeIfAbsent(worker) { ConcurrentHashMap.newKeySet() } += checkpoint
        }
    }

    /** Snapshot of workers this start placed at the beginning. */
    fun beginningStarts(): List<SubscriptionWorker> = beginnings.keys.toList()

    /** Whether [checkpoint] is one this start stored or tried to store for [worker] from the beginning. */
    fun wasTriedBeginning(worker: SubscriptionWorker, checkpoint: Checkpoint): Boolean =
        beginnings[worker]?.contains(checkpoint) == true

    /** Clears beginning tracking once the partition has opened and begun reading. */
    fun clearBeginnings() {
        beginnings.clear()
    }
}
