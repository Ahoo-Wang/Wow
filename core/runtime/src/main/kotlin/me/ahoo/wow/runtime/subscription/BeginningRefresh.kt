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

import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Workers placed by this start, with every checkpoint this start stored or tried to store for each before reading
 * began (#10855, #11056). Only those checkpoints may be overwritten when retention advances before opening.
 */
internal class FirstCheckpoints {
    private val entries = ConcurrentHashMap<SubscriptionWorker, MutableSet<Checkpoint>>()

    /** Records [checkpoint] as one this start stored or tried to store for [worker]. */
    fun record(worker: SubscriptionWorker, checkpoint: Checkpoint) {
        entries.computeIfAbsent(worker) { ConcurrentHashMap.newKeySet() } += checkpoint
    }

    /** Snapshot of tracked workers. */
    fun workers(): List<SubscriptionWorker> = entries.keys.toList()

    /** Whether [worker] is tracked by this start. */
    operator fun contains(worker: SubscriptionWorker): Boolean = entries.containsKey(worker)

    /** Whether [checkpoint] is one this start stored or tried to store for [worker]. */
    fun wasTried(worker: SubscriptionWorker, checkpoint: Checkpoint): Boolean =
        entries[worker]?.contains(checkpoint) == true

    /** Stops tracking [worker] once it has begun reading. */
    fun remove(worker: SubscriptionWorker) {
        entries.remove(worker)
    }

    /** Clears all tracking once the partition has opened. */
    fun clear() {
        entries.clear()
    }
}

/**
 * Re-checks the first retained offset for workers this start placed at the beginning in [part] once the partition
 * finishes waiting to open (#10855), invoking [onMoved] as soon as any worker's cursor advances.
 */
internal suspend fun refreshBeginningStarts(
    group: CheckpointGroup,
    source: EntrySource,
    checkpoints: CheckpointStore,
    run: Running,
    part: PartitionRun,
    onMoved: () -> Unit,
) {
    val partition = part.partition
    refreshFirstStarts(
        group = group,
        checkpoints = checkpoints,
        run = run,
        partition = partition,
        candidates = part.beginningStarts(),
        tracked = part.beginnings,
        firstOf = { source.checkpointOf(SubscriptionStart.Beginning, partition) },
        onMoved = onMoved,
    )
}

/**
 * Re-checks the earliest retained offset for [candidates] tracked in [tracked] before they begin reading
 * (#10855, #11056), invoking [onMoved] as soon as any worker's cursor advances.
 *
 * Because [CheckpointStore] has no compare-and-set, each behind worker's stored checkpoint is read just before saving:
 * only one this start stored or tried to store is overwritten, and another owner's standing checkpoint is followed
 * instead (leaving only the brief window between load and save, or before a new owner's first save).
 */
@Suppress("LongParameterList")
internal suspend fun refreshFirstStarts(
    group: CheckpointGroup,
    checkpoints: CheckpointStore,
    run: Running,
    partition: Int,
    candidates: List<SubscriptionWorker>,
    tracked: FirstCheckpoints,
    firstOf: suspend (List<SubscriptionWorker>) -> Long,
    onMoved: () -> Unit,
) {
    val eligible = candidates.filter { it in tracked }
    if (eligible.isEmpty()) {
        return
    }
    val first = firstOf(eligible)
    val behind = eligible.filter { it.cursor < first }
    if (behind.isEmpty()) {
        return
    }
    val toSave = ArrayList<Pair<SubscriptionWorker, Checkpoint>>()
    val toFollow = ArrayList<Pair<SubscriptionWorker, Checkpoint>>()
    for (worker in behind) {
        val stored = checkpoints.loadCheckpoint(group, worker.subscription.name, partition)
        if (stored != null && !tracked.wasTried(worker, stored)) {
            toFollow += worker to stored
        } else {
            val next = Checkpoint.of(worker.subscription.name, partition, first)
            tracked.record(worker, next)
            toSave += worker to next
        }
    }
    if (toSave.isNotEmpty()) {
        checkpoints.saveAll(group, toSave.map { it.second })
        toSave.forEach { (worker, checkpoint) -> moveWorkerAndTrack(run, worker, partition, checkpoint, onMoved) }
    }
    toFollow.forEach { (worker, stored) -> moveWorkerAndTrack(run, worker, partition, stored, onMoved) }
}

private suspend fun moveWorkerAndTrack(
    run: Running,
    worker: SubscriptionWorker,
    partition: Int,
    checkpoint: Checkpoint,
    onMoved: () -> Unit,
) {
    val before = worker.cursor
    moveWorkerTo(run, worker, partition, checkpoint)
    if (worker.cursor > before) {
        onMoved()
    }
}

/**
 * Holds back what is parked now in [partition] of [run] (fenced by the worker's marks so a parking resolved meanwhile
 * is never re-parked in memory, #9781) and moves [worker] to [checkpoint], its leader epoch with it: from then on its
 * position says how far it has come.
 */
internal suspend fun moveWorkerTo(
    run: Running,
    worker: SubscriptionWorker,
    partition: Int,
    checkpoint: Checkpoint,
) {
    worker.marks.reading { mark ->
        run.parked.parkedIn(worker.subscription, setOf(partition))[partition].orEmpty().values
            .forEach { worker.parkedExternally(it, mark) }
    }
    worker.saves.saved(checkpoint)
    if (checkpoint.position > 0L) {
        val position = LogPosition(partition, checkpoint.position)
        worker.accept(PassedOverMessage.entryOf(position, checkpoint.leaderEpoch))
    }
    worker.saves.locating = false
}
