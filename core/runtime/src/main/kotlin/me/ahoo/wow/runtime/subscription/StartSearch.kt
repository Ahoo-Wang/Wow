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

import kotlinx.coroutines.sync.Semaphore
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore

/**
 * The search for where [workers] start in a partition: before the first entry written at or after [start]'s instant,
 * found by reading the partition from its first entry ([SubscriptionStart.At]). On a long partition that takes long, so
 * it runs in the partition's readers once the partition reads ([PartitionRunner]), and holds up neither the start of
 * the partition nor its other subscriptions (#10654). The workers that start at one instant share one search.
 *
 * Until it ends its workers stand at 0 with nothing saved, so a stop meanwhile begins it again at the next start, and
 * are [CheckpointSaves.locating], so nothing takes them for caught up. Then their first checkpoints are saved, all or
 * none, re-checked against the first retained offset right before reading begins ([refresh], #11056), and each catches
 * up from there; an unprepared [me.ahoo.wow.spi.sink.PreparableSink]'s is saved and re-checked once its own `prepare()`
 * succeeds ([placing]).
 */
internal class StartSearch(
    val start: SubscriptionStart.At,
    val workers: List<SubscriptionWorker>,
    /** Finds the checkpoint before the start, calling `began` when an attempt starts (before any permit wait). */
    private val find: suspend (began: () -> Unit) -> Long,
    /** Saves a checkpoint as the first of the workers given, unless one stands already, and moves them to it. */
    private val place: suspend (List<SubscriptionWorker>, Long) -> Unit,
    /** Re-checks the earliest retained offset for the given workers placed by this search before they read. */
    private val refreshWorkers: suspend (List<SubscriptionWorker>, () -> Unit) -> Unit,
    /** Clears tracking for [worker] once it has begun reading. */
    private val clearWorker: (SubscriptionWorker) -> Unit,
) {
    /** The failing reads of the search, and of what follows it until its workers catch up. */
    val failures = ReadFailures()

    /** Whether its workers read from where they start: no longer searching, nor waiting for a catch-up permit. */
    @Volatile
    var ended = false

    /** What [find] found: a save that failed is made again without another search. */
    private var found: Long? = null

    /** Finds the start and places the workers there whose sinks are prepared. */
    suspend fun run() {
        val checkpoint = found ?: find(failures::began).also { found = it }
        place(workers.filterNot { it.subscription.needsPreparation }, checkpoint)
    }

    /** Re-checks the earliest retained offset for the already-placed workers of this search before they read (#11056). */
    suspend fun refresh(onMoved: () -> Unit) {
        refreshWorkers(workers.filterNot { it.saves.locating }, onMoved)
    }

    /** Clears tracking for the workers placed by [run] once they begin reading. */
    fun clearOpened() {
        workers.filterNot { it.saves.locating }.forEach(clearWorker)
    }

    /** What places and refreshes [worker] once its sink is prepared; null when [run] placed it. */
    fun placing(worker: SubscriptionWorker): (suspend () -> Unit)? =
        if (worker.saves.locating) {
            {
                if (worker.saves.locating) {
                    place(listOf(worker), checkNotNull(found))
                }
                refreshWorkers(listOf(worker)) {}
                clearWorker(worker)
            }
        } else {
            null
        }

    /** The checkpoint [worker] catches up from, once found. */
    fun checkpointOf(worker: SubscriptionWorker): Long =
        if (worker.saves.locating) checkNotNull(found) else worker.cursor
}

/**
 * Makes the [StartSearch]es of a runtime that reads [source], whose workers [place] saves the first checkpoints of and
 * moves to them. As many read at once as the node catches partitions up at once ([SubscriptionOptions.maxCatchUps]),
 * for each reads a partition from its first entry beside the commands; with permits of their own, for one may take
 * long, and no catch-up is to wait for it.
 */
@Suppress("LongParameterList")
internal class StartSearches(
    private val group: CheckpointGroup,
    private val source: EntrySource,
    private val checkpoints: CheckpointStore,
    options: SubscriptionOptions,
    /** Node-wide search permits shared across runtimes; falls back to a per-runtime bound for standalone runtimes. */
    permits: Semaphore? = null,
    private val place: suspend (
        Running,
        Int,
        List<SubscriptionWorker>,
        Map<String, Checkpoint>,
    ) -> Map<String, Checkpoint>,
) {
    private val permits: Semaphore? = permits ?: options.maxCatchUps.takeIf { it > 0 }?.let { Semaphore(it) }

    /** The search of [partition] of [run] for where its [workers] start [at] an instant. */
    fun of(run: Running, partition: Int, at: SubscriptionStart.At, workers: List<SubscriptionWorker>): StartSearch {
        val asked = FirstCheckpoints()
        val placed = FirstCheckpoints()
        return StartSearch(
            at,
            workers,
            find = { began ->
                began()
                this.permits?.acquire()
                try {
                    source.checkpointOf(at, partition)
                } finally {
                    this.permits?.release()
                }
            },
            place = { target, checkpoint ->
                val starts = target.associate { worker ->
                    val cp = Checkpoint.of(worker.subscription.name, partition, checkpoint)
                    asked.record(worker, cp)
                    worker.subscription.name to cp
                }
                val standing = place(run, partition, target, starts)
                target.forEach { worker ->
                    val stood = standing.getValue(worker.subscription.name)
                    if (asked.wasTried(worker, stood)) {
                        placed.record(worker, stood)
                    }
                }
            },
            refreshWorkers = { target, onMoved ->
                refreshFirstStarts(
                    group = group,
                    checkpoints = checkpoints,
                    run = run,
                    partition = partition,
                    candidates = target,
                    tracked = placed,
                    firstOf = { eligible -> source.retainedFrom(at, eligible.minOf { it.cursor }, partition) },
                    onMoved = onMoved,
                )
            },
            clearWorker = { worker ->
                placed.remove(worker)
                asked.remove(worker)
            },
        )
    }
}
