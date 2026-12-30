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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The turns of the posts to one webhook, so that a burst of notices to a receiver that does not answer holds a bounded
 * number of connections and of waiting notices (#10656): [maxConcurrent] post at once, at most [maxWaiting] more wait
 * for a turn, each no longer than [patience], and any other is dropped.
 *
 * A drop is no failure: [run] returns without posting, and [tell] is given how many were dropped since it was last
 * told, once no post waits any more, or at a post's leave of the queue [tellEvery] after the first of them, by [time],
 * while others keep waiting. So a burst is told once, and a receiver down for hours once each [tellEvery].
 */
internal class PostTurns(
    private val patience: Duration,
    maxConcurrent: Int = POSTING,
    private val maxWaiting: Int = WAITING,
    private val tellEvery: Duration = TELL_EVERY,
    private val time: TimeSource = TimeSource.Monotonic,
    private val tell: (dropped: Long) -> Unit,
) {
    private val turns = Semaphore(maxConcurrent)

    /** Guards what follows; held for a few instructions, never while suspended or in [tell]. */
    private val lock = ReentrantLock()
    private var waiting = 0

    /** The drops not told yet, and when the first of them was. */
    private var dropped = 0L
    private var since: TimeMark? = null

    init {
        // With no place to wait, no post would ever leave the queue, which is when drops are told.
        require(maxWaiting > 0) { "At least one post may wait for its turn: $maxWaiting." }
    }

    /**
     * Runs [post] in its turn, or drops it: at once when the queue is full, or when no turn came within [patience]. A
     * caller cancelled while it waits is no drop.
     */
    suspend fun run(post: suspend () -> Unit) {
        var turn = turns.tryAcquire()
        try {
            if (!turn) {
                if (!enter()) return
                var missed = false
                try {
                    withTimeoutOrNull(patience) {
                        turns.acquire()
                        // At once, so that a turn taken as the patience ends, or as the caller is cancelled, is known.
                        turn = true
                    }
                    missed = !turn
                } finally {
                    leave(missed)
                }
                if (missed) return
            }
            post()
        } finally {
            if (turn) turns.release()
        }
    }

    /** Takes a place in the queue, or drops the post when there is none. */
    private fun enter(): Boolean = lock.withLock {
        if (waiting < maxWaiting) {
            waiting++
            true
        } else {
            drop()
            false
        }
    }

    /** Gives the place in the queue back, the post dropped when it [missed] its turn, and tells the drops when due. */
    private fun leave(missed: Boolean) {
        val told = lock.withLock {
            waiting--
            if (missed) drop()
            takeDue()
        }
        if (told > 0) tell(told)
    }

    private fun drop() {
        if (dropped++ == 0L) since = time.markNow()
    }

    /** The drops to tell now, which are then told; 0 when there are none, or not yet. */
    private fun takeDue(): Long {
        val first = since ?: return 0
        if (waiting > 0 && first.elapsedNow() < tellEvery) return 0
        return dropped.also {
            dropped = 0
            since = null
        }
    }

    companion object {
        /** How many posts one webhook gets at once. */
        const val POSTING: Int = 4

        /** How many more wait for their turn. */
        const val WAITING: Int = 128

        /** How often drops are told while posts keep waiting. */
        val TELL_EVERY: Duration = 1.minutes
    }
}
