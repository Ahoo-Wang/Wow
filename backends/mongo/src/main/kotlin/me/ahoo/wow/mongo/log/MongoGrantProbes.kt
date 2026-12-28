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

package me.ahoo.wow.mongo.log

import com.mongodb.MongoException
import com.mongodb.MongoExecutionTimeoutException
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.MongoFailures
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Sends the updates that probe a store account's grants at its start, each again while MongoDB fails transiently
 * (#11546): an election, a host name that does not resolve for a moment or a timeout says nothing of the grant, and
 * would otherwise end the start. A probe is sent at most [attempts] times, [initialBackoff] after the first and twice
 * as long after each later one, up to a second; what the last one fails with is thrown as it is. Any other failure,
 * `Unauthorized` before all, is thrown at once.
 */
internal class MongoGrantProbes(
    private val attempts: Int,
    private val initialBackoff: Duration,
    private val sleep: (Duration) -> Unit,
) {
    init {
        require(attempts >= 1) { "A grant is probed at least once, not $attempts times." }
        require(!initialBackoff.isNegative()) { "The backoff of a grant's probe is not negative: $initialBackoff." }
    }

    /** What [update], the probe of the grant on [collection], answers. */
    fun <T> probe(collection: () -> String, update: () -> T): T {
        var backoff = minOf(initialBackoff, MAX_BACKOFF)
        for (attempt in 1 until attempts) {
            try {
                return update()
            } catch (failure: MongoException) {
                if (!isRetryable(failure)) throw failure
                logger.warn {
                    "The check of the store account's grant on ${collection()} failed transiently " +
                        "(${MongoFailures.summaryOf(failure)}), attempt $attempt of $attempts; retrying in $backoff."
                }
                pause(backoff, failure)
            }
            backoff = minOf(backoff * 2, MAX_BACKOFF)
        }
        return update()
    }

    /** Waits [backoff]. An interrupt ends the probe with [failure], its last one, and stays set on the thread. */
    private fun pause(backoff: Duration, failure: MongoException) {
        try {
            sleep(backoff)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        }
    }

    internal companion object {
        /** The longest wait between two attempts. */
        private val MAX_BACKOFF: Duration = 1.seconds

        /**
         * The server's codes of a failure that passes, for one the driver throws as a plain command's:
         * `HostUnreachable` (6), `HostNotFound` (7), `MaxTimeMSExpired` (50), `NetworkTimeout` (89),
         * `ShutdownInProgress` (91), `PrimarySteppedDown` (189), `ExceededTimeLimit` (262), `SocketException` (9001),
         * `NotWritablePrimary` (10107), `InterruptedAtShutdown` (11600), `InterruptedDueToReplStateChange` (11602),
         * `NotPrimaryNoSecondaryOk` (13435) and `NotPrimaryOrSecondary` (13436).
         */
        private val TRANSIENT_CODES = setOf(6, 7, 50, 89, 91, 189, 262, 9001, 10107, 11600, 11602, 13435, 13436)

        /** The labels of a failure that passes, beside those [MongoFailures.isTransient] reads. */
        private val TRANSIENT_LABELS = listOf("ResetPool", "RetryableError")

        /**
         * Whether a probe that failed with [failure] is sent again. A refusal of the grant is the probe's answer,
         * whatever its labels. A probe matches no document, so one that times out is as safe to send again.
         */
        fun isRetryable(failure: MongoException): Boolean = when {
            failure.code == MongoFailures.UNAUTHORIZED -> false
            else ->
                MongoFailures.isTransient(failure) ||
                    failure is MongoExecutionTimeoutException ||
                    failure.code in TRANSIENT_CODES ||
                    TRANSIENT_LABELS.any(failure::hasErrorLabel)
        }
    }
}

private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)
