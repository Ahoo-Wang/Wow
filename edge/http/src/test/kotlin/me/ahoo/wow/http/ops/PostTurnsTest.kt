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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The turns of a webhook's posts (#10656), on the test scheduler's virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class PostTurnsTest {
    /** What the turns told, in order. */
    private val told = mutableListOf<Long>()
    private var posted = 0
    private var posting = 0
    private var mostPosting = 0

    private fun TestScope.turns(
        patience: Duration = 5.seconds,
        maxConcurrent: Int = 2,
        maxWaiting: Int = 3,
    ) = PostTurns(patience, maxConcurrent, maxWaiting, time = testTimeSource) { told += it }

    /** Runs a post that [answer] ends, counted while it runs, and starts it up to its first wait. */
    private fun TestScope.post(turns: PostTurns, answer: suspend () -> Unit): Job {
        val job = launch {
            turns.run {
                posted++
                mostPosting = maxOf(mostPosting, ++posting)
                try {
                    answer()
                } finally {
                    posting--
                }
            }
        }
        runCurrent()
        return job
    }

    /** Every turn is free again, and none was given back twice: [maxConcurrent] posts run at once, and one more waits. */
    private suspend fun TestScope.assertAllTurnsFree(turns: PostTurns, maxConcurrent: Int = 2) {
        posting.assert().isZero()
        posted = 0
        val release = CompletableDeferred<Unit>()
        val jobs = List(maxConcurrent + 1) { post(turns) { release.await() } }
        posted.assert().isEqualTo(maxConcurrent)
        release.complete(Unit)
        jobs.forEach { it.join() }
        posted.assert().isEqualTo(maxConcurrent + 1)
    }

    @Test
    fun `no more posts than turns should run at once, and those waiting should run in turn`() = runTest {
        val turns = turns()
        val jobs = List(5) { post(turns) { delay(1.seconds) } }
        posting.assert().isEqualTo(2)
        jobs.forEach { it.join() }
        posted.assert().isEqualTo(5)
        mostPosting.assert().isEqualTo(2)
        // Two at once, one second each.
        currentTime.assert().isEqualTo(3_000L)
        told.assert().isEmpty()
        assertAllTurnsFree(turns)
    }

    @Test
    fun `a post beyond the queue should be dropped at once, and told when the queue is empty`() = runTest {
        val turns = turns()
        val release = CompletableDeferred<Unit>()
        val taken = List(5) { post(turns) { release.await() } }
        val beyond = List(4) { post(turns) { release.await() } }
        beyond.forEach { it.isCompleted.assert().isTrue() }
        currentTime.assert().isZero()
        // The queue is still full: nothing is told while others wait.
        told.assert().isEmpty()
        release.complete(Unit)
        taken.forEach { it.join() }
        posted.assert().isEqualTo(5)
        told.assert().containsExactly(4L)
        assertAllTurnsFree(turns)
    }

    @Test
    fun `a post whose turn does not come within the patience should be dropped`() = runTest {
        val turns = turns(patience = 200.milliseconds)
        val stalled = List(2) { post(turns) { awaitCancellation() } }
        val waiting = List(3) { post(turns) { error("It has no turn.") } }
        waiting.forEach { it.join() }
        currentTime.assert().isEqualTo(200L)
        posted.assert().isEqualTo(2)
        // Three drops of one burst, told once by the last to leave the queue.
        told.assert().containsExactly(3L)
        stalled.forEach { it.cancelAndJoin() }
        assertAllTurnsFree(turns)
    }

    @Test
    fun `a caller cancelled while it waits should be no drop, and the last to leave should tell the others'`() =
        runTest {
            val turns = turns()
            val stalled = List(2) { post(turns) { awaitCancellation() } }
            val waiting = List(3) { post(turns) { error("It has no turn.") } }
            post(turns) { error("It has no place in the queue.") }.isCompleted.assert().isTrue()
            waiting.take(2).forEach { it.cancelAndJoin() }
            told.assert().isEmpty()
            waiting.last().cancelAndJoin()
            // The one dropped by the full queue, and none of the three cancelled.
            told.assert().containsExactly(1L)
            posted.assert().isEqualTo(2)
            stalled.forEach { it.cancelAndJoin() }
            assertAllTurnsFree(turns)
        }

    @Test
    fun `a caller cancelled, or failing, in its turn should give it back`() = runTest {
        val turns = turns(maxConcurrent = 1)
        val stalled = post(turns) { awaitCancellation() }
        val next = post(turns) { awaitCancellation() }
        posted.assert().isEqualTo(1)
        stalled.cancelAndJoin()
        runCurrent()
        // The one that waited has the turn it gave back, and gives it back in its turn.
        posted.assert().isEqualTo(2)
        next.cancelAndJoin()
        runCatching { turns.run { error("refused") } }.exceptionOrNull()!!.message.assert().isEqualTo("refused")
        told.assert().isEmpty()
        assertAllTurnsFree(turns, maxConcurrent = 1)
    }

    @Test
    fun `a caller cancelled as its turn comes should give it back`() = runTest {
        val turns = turns(maxConcurrent = 1)
        val release = CompletableDeferred<Unit>()
        lateinit var next: Job
        val first = launch {
            turns.run { release.await() }
            // The turn is given to the one that waits, which has not run since.
            next.cancel()
        }
        runCurrent()
        next = post(turns) { error("It is cancelled.") }
        release.complete(Unit)
        first.join()
        next.join()
        posted.assert().isZero()
        told.assert().isEmpty()
        assertAllTurnsFree(turns, maxConcurrent = 1)
    }

    @Test
    fun `drops should be told once a minute while the pressure lasts, and add up to every drop`() = runTest {
        val turns = turns(patience = 4.seconds)
        val stalled = List(2) { post(turns) { awaitCancellation() } }
        // One more each second for three minutes, so that some post always waits and each is dropped by its patience.
        val waiting = List(180) {
            post(turns) { error("It has no turn.") }.also { delay(1.seconds) }
        }
        val whilePressed = told.size
        whilePressed.assert().isEqualTo(2)
        waiting.forEach { it.join() }
        // The last to leave the queue tells the rest.
        told.assert().hasSize(whilePressed + 1)
        told.sum().assert().isEqualTo(180L)
        posted.assert().isEqualTo(2)
        stalled.forEach { it.cancelAndJoin() }
        assertAllTurnsFree(turns)
    }

    @Test
    fun `a queue without a place should be refused, since nothing would tell its drops`() {
        assertThrownBy<IllegalArgumentException> { PostTurns(1.minutes, maxWaiting = 0) { told += it } }
    }
}
