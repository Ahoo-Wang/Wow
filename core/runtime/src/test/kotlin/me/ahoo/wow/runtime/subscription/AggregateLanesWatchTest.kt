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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.AttemptWatch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** A worker's lanes loop sweeps its lanes with its watch (#8425), in real time, as a node runs it. */
class AggregateLanesWatchTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterEach
    fun cancel() {
        scope.cancel()
    }

    @Test
    fun `the lanes' watch should end an attempt no sooner than its timeout, and within one period after`(): Unit =
        runBlocking {
            // Real time, through the loop the lanes run: the bounds a node keeps.
            val timeout = 500.milliseconds
            val watched = AttemptWatch(timeout)
            val monitor = Any()
            val took = CompletableDeferred<Long>()
            val lanes = AggregateLanes<String>(
                "watched",
                monitor,
                scope,
                handle = { _, lane, _ ->
                    val start = System.nanoTime()
                    watched.run(lane) { awaitCancellation() }
                    took.complete(System.nanoTime() - start)
                },
                stopped = { _, _, _ -> },
                watch = watched,
            )
            synchronized(monitor) { lanes.enqueue(cart("x"), "x", first = false) }
            val elapsed = withTimeout(WITHIN) { took.await() }.nanoseconds
            elapsed.assert().isGreaterThanOrEqualTo(timeout)
            // One period late at most, and what a loaded runner adds to wake the loop and the lane.
            elapsed.assert().isLessThan(timeout + watched.period + LATE)
        }

    private companion object {
        /** How long a row waits in real time for what its gates already released. */
        val WITHIN = 5.seconds

        /** What a loaded runner may add to a sweep's wake-up and the lane's resumption. */
        val LATE = 400.milliseconds
    }
}
