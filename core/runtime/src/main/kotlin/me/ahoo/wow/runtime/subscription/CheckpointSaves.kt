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

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointStore

/**
 * Where a [SubscriptionWorker] stores its [watermark], the checkpoint of its [subscription] in [partition]:
 * in the runtime's saves of its workers, periodic, on a stop or as soon as a held lane asks ([unsaved], then [saved]).
 * It remembers the last position stored, starting at the [checkpoint] the worker started from, so it never stores one
 * twice nor a lower one, and lets a lane wait until it has stored one at or past an entry ([awaitStored]).
 */
internal class CheckpointSaves(
    private val subscription: Subscription,
    private val partition: Int,
    checkpoint: Long,
    leaderEpoch: Int? = null,
    /** The worker's watermark checkpoint now (atomic position and leader epoch). */
    private val watermark: () -> Checkpoint,
) {
    private val lock = Mutex()

    /** The last position stored. Written under `lock`. */
    private val saved = MutableStateFlow(checkpoint)

    /** The last checkpoint stored (position and leader epoch). Written under `lock`. */
    @Volatile
    private var savedCheckpoint = Checkpoint.of(subscription.name, partition, checkpoint, leaderEpoch)

    /**
     * Whether the store refused the watermark: what it covers may be lost ([CheckpointFlush]). The worker's checkpoint
     * is saved no more, and its partition starts again from the stored one.
     */
    @Volatile
    var refused = false
        private set

    /**
     * Whether the worker still looks for the instant it starts at ([StartSearch]): it stands at 0 with nothing stored,
     * whatever its partition holds, and is not to be read as caught up. Until it is moved to its start ([moveWorkerTo]).
     */
    @Volatile
    var locating = false

    /**
     * The watermark when it moved since the last save (higher position, or a new/higher leader epoch at the same
     * position), else null, as once [refused]: what the runtime's saves store, periodic or on a stop, several workers
     * at once ([CheckpointStore.saveAll]), then report with [saved] or [refuse].
     */
    fun unsaved(): Checkpoint? {
        if (refused) return null
        val current = watermark()
        // After a SourceGap clears the watermark's leader epoch, do not persist a higher offset under the stale
        // pre-gap epoch (stores coalesce null back to the old epoch, causing false truncation on restart).
        if (current.leaderEpoch == null && savedCheckpoint.leaderEpoch != null) {
            return null
        }
        return Checkpoint.advance(savedCheckpoint, current)
    }

    /** Records that the store refused [unsaved], and would refuse any later one: see [refused]. */
    fun refuse() {
        refused = true
    }

    /** Records that [checkpoint], from [unsaved], is stored. */
    suspend fun saved(checkpoint: Checkpoint) = lock.withLock {
        val advanced = Checkpoint.advance(savedCheckpoint, checkpoint) ?: return@withLock
        savedCheckpoint = advanced
        if (advanced.position > saved.value) {
            saved.value = advanced.position
        }
    }

    /** Returns once a position at or past [sequence] is stored: a handling of the source again starts after it. */
    suspend fun awaitStored(sequence: Long) {
        saved.first { it >= sequence }
    }

    /** Returns true once a position at or past [sequence] is stored, or false when [stop] completes first (#8967). */
    suspend fun awaitStored(sequence: Long, stop: Deferred<Unit>): Boolean {
        if (saved.value >= sequence) return true
        if (stop.isCompleted) return false
        return coroutineScope {
            val stored = async(start = CoroutineStart.UNDISPATCHED) { saved.first { it >= sequence } }
            try {
                select<Boolean> {
                    stop.onAwait { false }
                    stored.onAwait { true }
                }
            } finally {
                stored.cancel()
            }
        }
    }
}
