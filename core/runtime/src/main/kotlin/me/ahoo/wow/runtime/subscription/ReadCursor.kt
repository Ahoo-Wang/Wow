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
import me.ahoo.wow.spi.transport.ReadPosition

/**
 * Tracks a reader's current offset, broker leader epoch, and whether it is still on its first read
 * ([ReadPosition.First]) or resuming ([ReadPosition.Resume]).
 *
 * Guarded by its owner's lock (a [SubscriptionWorker]'s monitor or a [PartitionRunner]'s mutex); [position] is
 * `@Volatile` so lag and catch-up checks can read it without locking.
 */
internal class ReadCursor(
    position: Long = 0L,
    leaderEpoch: Int? = null,
    first: Boolean = false,
) {
    /** The sequence (or next topic offset) reached so far. */
    @Volatile
    var position: Long = position
        private set

    /** The highest broker leader epoch observed at or before [position], or null when none. */
    var leaderEpoch: Int? = leaderEpoch
        private set

    /** Whether no entry has been read yet from a freshly placed first checkpoint. */
    var first: Boolean = first
        private set

    /** The [ReadPosition] to pass to [EntrySource.tail]. */
    fun readPosition(): ReadPosition =
        if (first) ReadPosition.First.of(position) else ReadPosition.Resume.of(position, leaderEpoch)

    /** Advances to [nextPosition] with optional [nextEpoch], leaving first-read mode. */
    fun advance(nextPosition: Long, nextEpoch: Int?) {
        position = nextPosition
        if (nextEpoch != null) {
            leaderEpoch = nextEpoch
        }
        first = false
    }

    /** Marks whether the current position represents a freshly placed first read (before reading any entry). */
    fun markFirst(firstRead: Boolean) {
        first = firstRead
    }

    /** Sets this cursor directly from [from] (when initializing a shared tail's head). */
    fun setFrom(from: ReadPosition) {
        position = from.offset
        when (from) {
            is ReadPosition.First -> {
                first = true
                leaderEpoch = null
            }
            is ReadPosition.Resume -> {
                first = false
                leaderEpoch = from.leaderEpoch
            }
        }
    }

    /**
     * Initializes this cursor from the most advanced of [workers]: uses [ReadPosition.First] only when every worker at
     * the leading offset is on its first read, and carries the highest leader epoch among resuming workers there.
     */
    fun resetTo(workers: List<SubscriptionWorker>) {
        val maxPosition = workers.maxOfOrNull { it.cursor } ?: 0L
        val leading = workers.filter { it.cursor >= maxPosition }.map { it.readPosition() }
        position = maxPosition
        if (leading.isNotEmpty() && leading.all { it is ReadPosition.First }) {
            first = true
            leaderEpoch = null
        } else {
            first = false
            leaderEpoch = leading.filterIsInstance<ReadPosition.Resume>().mapNotNull { it.leaderEpoch }.maxOrNull()
        }
    }

    /** Rejects [entryEpoch] at [sequence] when it regresses below [leaderEpoch]. */
    fun requireNotRegressed(
        group: CheckpointGroup,
        subscription: String,
        partition: Int,
        sequence: Long,
        entryEpoch: Int,
    ) {
        val knownEpoch = leaderEpoch ?: return
        if (entryEpoch < knownEpoch) {
            throw LeaderEpochRegressionException(group, subscription, partition, sequence, entryEpoch, knownEpoch)
        }
    }

    /**
     * Tightens this cursor when another worker joins at the same [position]: if the joining worker is resuming, the
     * shared tail must resume too and enforce the highest known leader epoch.
     */
    fun mergeAtSamePosition(from: ReadPosition) {
        if (from !is ReadPosition.Resume) {
            return
        }
        first = false
        val epoch = from.leaderEpoch
        if (epoch != null) {
            leaderEpoch = leaderEpoch?.let { maxOf(it, epoch) } ?: epoch
        }
    }
}

/**
 * Holds back what is parked now in [partition] of [run] (fenced by the worker's marks so a parking resolved meanwhile
 * is never re-parked in memory, #9781) and moves [worker] to [checkpoint], its leader epoch and [firstRead] flag with
 * it: from then on its position says how far it has come.
 */
internal suspend fun moveWorkerTo(
    run: Running,
    worker: SubscriptionWorker,
    partition: Int,
    checkpoint: Checkpoint,
    firstRead: Boolean = false,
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
    worker.markFirst(firstRead)
    worker.saves.locating = false
}

/**
 * Re-checks [checkpoints] for any worker still in [ReadPosition.First] right before opening reads after a wait:
 * if another owner advanced or recorded a leader epoch in the store meanwhile, adopt that checkpoint as a
 * [ReadPosition.Resume] read instead of overwriting it.
 */
internal suspend fun syncFirstReads(
    group: CheckpointGroup,
    checkpoints: CheckpointStore,
    run: Running,
    partition: Int,
    workers: List<SubscriptionWorker>,
) {
    for (worker in workers) {
        val position = worker.readPosition() as? ReadPosition.First ?: continue
        val stored = checkpoints.loadCheckpoint(group, worker.subscription.name, partition) ?: continue
        if (stored.position != position.offset || stored.leaderEpoch != null) {
            moveWorkerTo(run, worker, partition, stored, firstRead = false)
        }
    }
}
