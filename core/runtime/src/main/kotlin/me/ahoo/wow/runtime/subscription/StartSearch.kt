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

/**
 * The search for where [workers] start in a partition: before the first entry written at or after [start]'s instant,
 * found by reading the partition from its first entry ([SubscriptionStart.At]). On a long partition that takes long, so
 * it runs in the partition's readers once the partition reads ([PartitionRunner]), and holds up neither the start of
 * the partition nor its other subscriptions (#10654). The workers that start at one instant share one search.
 *
 * Until it ends its workers stand at 0 with nothing saved, so a stop meanwhile begins it again at the next start, and
 * are [CheckpointSaves.locating], so nothing takes them for caught up. Then their first checkpoints are saved, all or
 * none, and each catches up from there as a [me.ahoo.wow.spi.transport.ReadPosition.First] read; an unprepared
 * [me.ahoo.wow.spi.sink.PreparableSink]'s is saved once its own `prepare()` succeeds ([placing]).
 */
internal class StartSearch(
    val start: SubscriptionStart.At,
    val workers: List<SubscriptionWorker>,
    /** Finds the checkpoint before the start, calling `began` when an attempt starts (before any permit wait). */
    private val find: suspend (began: () -> Unit) -> Long,
    /** Saves a checkpoint as the first of the workers given, unless one stands already, and moves them to it. */
    private val place: suspend (List<SubscriptionWorker>, Long) -> Unit,
    /** Re-checks stored checkpoints for first-read workers before opening after a catch-up permit wait. */
    val syncFirstReads: (suspend () -> Unit)? = null,
    /** Outage-grouped log and failure tracker for the search and its catch-up opening. */
    val reader: ReadOutages.Reader = ReadOutages("search").reader(0),
) {
    /** The failing reads of the search, and of what follows it until its workers catch up. */
    val failures: ReadFailures get() = reader.failures

    /** Whether its workers read from where they start: no longer searching, nor waiting for a catch-up permit. */
    @Volatile
    var ended = false

    /** What [find] found: a save that failed is made again without another search. */
    private var found: Long? = null

    /** Finds the start and places the workers there whose sinks are prepared. */
    suspend fun run() {
        val checkpoint = found ?: find(reader::began).also { found = it }
        place(workers.filterNot { it.subscription.needsPreparation }, checkpoint)
    }

    /** What places [worker] once its sink is prepared; null when [run] placed it. */
    fun placing(worker: SubscriptionWorker): (suspend () -> Unit)? =
        if (worker.saves.locating) {
            {
                if (worker.saves.locating) {
                    place(listOf(worker), checkNotNull(found))
                }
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
internal class StartSearches(
    private val source: EntrySource,
    options: SubscriptionOptions,
    /** Node-wide search permits shared across runtimes; falls back to a per-runtime bound for standalone runtimes. */
    permits: Semaphore? = null,
    private val place: suspend (
        Running,
        Int,
        List<SubscriptionWorker>,
        Map<String, Checkpoint>,
        Set<String>,
    ) -> Map<String, Checkpoint>,
    private val sync: suspend (Running, Int, List<SubscriptionWorker>) -> Unit = { _, _, _ -> },
) {
    private val permits: Semaphore? = permits ?: options.maxCatchUps.takeIf { it > 0 }?.let { Semaphore(it) }

    /** The search of [partition] of [run] for where its [workers] start [at] an instant. */
    fun of(run: Running, partition: Int, at: SubscriptionStart.At, workers: List<SubscriptionWorker>): StartSearch =
        StartSearch(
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
                    worker.subscription.name to Checkpoint.of(worker.subscription.name, partition, checkpoint)
                }
                place(run, partition, target, starts, starts.keys)
            },
            syncFirstReads = suspend { sync(run, partition, workers) },
            reader = run.outages.reader(partition, "search:${at.instant}"),
        )
}
