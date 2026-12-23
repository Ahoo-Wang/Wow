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

package me.ahoo.wow.mongo.reservation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationScope
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom

/**
 * Single-flight in-flight deduplication for [MongoReservationStore]: eliminates concurrent identical `confirm` or
 * `release` writes to the same `_id` on the same JVM without caching outcomes across sequential calls, preserving
 * cross-node consistency when ownership or reservations change on another replica.
 */
internal class MongoReservationCoalescer {
    private data class OperationKey(
        val scope: ReservationScope,
        val digest: String,
        val owner: AggregateRef,
        val version: Int,
    )

    private val inFlightConfirms = ConcurrentHashMap<OperationKey, CompletableDeferred<ConfirmOutcome>>()
    private val inFlightReleases = ConcurrentHashMap<OperationKey, CompletableDeferred<Boolean>>()

    /** Invoked right before a follower awaits an in-flight operation; used by concurrency tests as a gate. */
    @Volatile
    internal var onCoalesced: () -> Unit = {}

    suspend fun confirm(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
        execute: suspend () -> ConfirmOutcome,
    ): ConfirmOutcome {
        val opKey = OperationKey(scope, digest, owner, version)
        while (true) {
            inFlightConfirms[opKey]?.let { existing ->
                onCoalesced()
                try {
                    return existing.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val flight = CompletableDeferred<ConfirmOutcome>()
            if (inFlightConfirms.putIfAbsent(opKey, flight) != null) {
                continue
            }
            @Suppress("TooGenericExceptionCaught")
            return try {
                val outcome = execute()
                inFlightConfirms.remove(opKey, flight)
                flight.complete(outcome)
                outcome
            } catch (failure: Throwable) {
                inFlightConfirms.remove(opKey, flight)
                flight.completeExceptionally(failure)
                throw failure
            } finally {
                inFlightConfirms.remove(opKey, flight)
            }
        }
    }

    suspend fun release(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
        execute: suspend () -> Boolean,
    ): Boolean {
        val opKey = OperationKey(scope, digest, owner, version)
        while (true) {
            inFlightReleases[opKey]?.let { existing ->
                // Coalesce with the concurrent release; at most one caller reports true for the same release.
                onCoalesced()
                try {
                    existing.await()
                    return false
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val flight = CompletableDeferred<Boolean>()
            if (inFlightReleases.putIfAbsent(opKey, flight) != null) {
                continue
            }
            @Suppress("TooGenericExceptionCaught")
            return try {
                val released = execute()
                inFlightReleases.remove(opKey, flight)
                flight.complete(released)
                released
            } catch (failure: Throwable) {
                inFlightReleases.remove(opKey, flight)
                flight.completeExceptionally(failure)
                throw failure
            } finally {
                inFlightReleases.remove(opKey, flight)
            }
        }
    }

    companion object {
        private const val MAX_BACKOFF_MILLIS = 25L

        /** Exponential backoff with full jitter in `[base, base * 2]`, bounded to `[1, 50]` ms. */
        fun jitteredBackoffMillis(retry: Int): Long {
            val base = (1L shl (retry - 1).coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MILLIS)
            return base + ThreadLocalRandom.current().nextLong(base + 1)
        }
    }
}
