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

package me.ahoo.wow.runtime.access

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.StorageBusyException
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * One run of the access walk of [type] on this node: its work on the log store, one piece after another, each followed
 * by the wait its [pace] says of the time it took, the lease it holds ([held]) renewed meanwhile. Work the store refuses
 * ([refused]) presses the pace, and is tried again a period later.
 */
internal class PacedWalk(
    private val type: AggregateType,
    private val pace: WalkPace,
    val held: WalkLease,
    private val gate: ReplayGate,
    private val time: TimeSource,
) {
    /** Runs [work], which stamps an aggregate ([WalkPace.pause]); false too when the lease was lost waiting to try again. */
    suspend fun stamping(work: suspend () -> Boolean): Boolean = paced(pace::pause, work)

    /** Runs [work], which stamps none ([WalkPace.rest]); false too when the lease was lost waiting to try again. */
    suspend fun other(work: suspend () -> Boolean): Boolean = paced(pace::rest, work)

    @Suppress("TooGenericExceptionCaught") // Only a refusal is the walk's to wait out; the rest is rethrown.
    private suspend fun paced(pause: (Duration) -> Duration, work: suspend () -> Boolean): Boolean {
        while (true) {
            pace.sense { gate.pressed(type) }
            val began = time.markNow()
            val done = try {
                work()
            } catch (failure: Exception) {
                if (!refused(failure)) throw failure
                logger.debug(FailureReasons.DEFAULT.forLog(failure)) {
                    "The log store refused a read of the access walk of $type."
                }
                pace.press()
                if (!held.paused(WalkPace.PERIOD)) return false
                continue
            }
            held.paused(pause(began.elapsedNow()))
            return done
        }
    }

    companion object {
        /** How deep a failure's causes are searched for a refusal. */
        private const val MAX_CAUSES = 8

        /** The walks' own: an operator's filter names it. */
        private val logger = KotlinLogging.logger(AccessWalking::class.java.name)

        /** Whether the store did not admit the call: a bound throws [StorageBusyException] as the cause of its own error. */
        fun refused(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }
                .take(MAX_CAUSES)
                .any { it is StorageBusyException }
    }
}
