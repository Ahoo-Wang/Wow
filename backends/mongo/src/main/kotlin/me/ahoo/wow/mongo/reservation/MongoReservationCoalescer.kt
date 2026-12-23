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
import me.ahoo.wow.spi.reservation.ReservationStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Single-flight deduplication and short-lived stamp-guarded settled-operation cache for [MongoReservationStore]:
 * eliminates concurrent identical `confirm`/`release` writes to the same `_id` and skips redundant post-commit
 * subscription confirmations while preventing stale repopulation across concurrent mutations.
 */
internal class MongoReservationCoalescer {
    private enum class SettledKind { CONFIRM, RELEASE }

    private data class CacheKey(val scope: ReservationScope, val key: String)

    private data class OperationKey(
        val scope: ReservationScope,
        val key: String,
        val owner: AggregateRef,
        val version: Int,
    )

    private class Settled(
        val kind: SettledKind,
        val owner: AggregateRef,
        val version: Int,
        val at: TimeMark,
    )

    private val inFlightConfirms = ConcurrentHashMap<OperationKey, CompletableDeferred<ConfirmOutcome>>()
    private val inFlightReleases = ConcurrentHashMap<OperationKey, CompletableDeferred<Boolean>>()
    private val settled = ConcurrentHashMap<CacheKey, Settled>()
    private val stamps = AtomicLongArray(STAMP_STRIPES)

    /** Monotonic time source for [settled] expiration; replaceable in unit tests. */
    @Volatile
    var timeSource: TimeSource = TimeSource.Monotonic

    fun invalidate(scope: ReservationScope, key: String): Long = invalidateSettled(CacheKey(scope, key))

    suspend fun confirm(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        version: Int,
        execute: suspend () -> ConfirmOutcome,
    ): ConfirmOutcome {
        val cacheKey = CacheKey(scope, key)
        if (isSettled(cacheKey, SettledKind.CONFIRM, owner, version)) {
            return ConfirmOutcome.Confirmed
        }
        val opKey = OperationKey(scope, key, owner, version)
        while (true) {
            inFlightConfirms[opKey]?.let { existing ->
                try {
                    return existing.await()
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val flight = CompletableDeferred<ConfirmOutcome>()
            if (inFlightConfirms.putIfAbsent(opKey, flight) != null) {
                continue
            }
            val stamp = stampOf(cacheKey)
            @Suppress("TooGenericExceptionCaught")
            return try {
                val outcome = execute()
                if (outcome is ConfirmOutcome.Confirmed) {
                    recordSettledIfUnchanged(cacheKey, stamp, SettledKind.CONFIRM, owner, version)
                } else {
                    invalidateSettled(cacheKey)
                }
                inFlightConfirms.remove(opKey, flight)
                flight.complete(outcome)
                outcome
            } catch (failure: Throwable) {
                invalidateSettled(cacheKey)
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
        key: String,
        owner: AggregateRef,
        version: Int,
        execute: suspend () -> Boolean,
    ): Boolean {
        val cacheKey = CacheKey(scope, key)
        if (version != ReservationStore.ANY_VERSION && isSettled(cacheKey, SettledKind.RELEASE, owner, version)) {
            return false
        }
        val opKey = OperationKey(scope, key, owner, version)
        while (true) {
            inFlightReleases[opKey]?.let { existing ->
                // Coalesce with the concurrent release; at most one caller reports true for the same release.
                try {
                    existing.await()
                    return false
                } catch (cancelled: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val flight = CompletableDeferred<Boolean>()
            if (inFlightReleases.putIfAbsent(opKey, flight) != null) {
                continue
            }
            // Bump stamp before releasing so any concurrent older confirm cannot overwrite this release's cache state.
            val stamp = invalidateSettled(cacheKey)
            @Suppress("TooGenericExceptionCaught")
            return try {
                val released = execute()
                if (released && version != ReservationStore.ANY_VERSION) {
                    recordSettledIfUnchanged(cacheKey, stamp, SettledKind.RELEASE, owner, version)
                } else {
                    invalidateSettled(cacheKey)
                }
                inFlightReleases.remove(opKey, flight)
                flight.complete(released)
                released
            } catch (failure: Throwable) {
                invalidateSettled(cacheKey)
                inFlightReleases.remove(opKey, flight)
                flight.completeExceptionally(failure)
                throw failure
            } finally {
                inFlightReleases.remove(opKey, flight)
            }
        }
    }

    private fun stripeOf(key: CacheKey): Int = key.hashCode() and (STAMP_STRIPES - 1)

    private fun stampOf(key: CacheKey): Long = stamps.get(stripeOf(key))

    private fun invalidateSettled(key: CacheKey): Long {
        val next = stamps.incrementAndGet(stripeOf(key))
        settled.remove(key)
        return next
    }

    private fun isSettled(key: CacheKey, kind: SettledKind, owner: AggregateRef, version: Int): Boolean {
        val cached = settled[key] ?: return false
        if (cached.at.elapsedNow() >= SETTLED_TTL) {
            settled.remove(key, cached)
            return false
        }
        return cached.kind == kind && cached.owner == owner && cached.version >= version
    }

    private fun recordSettledIfUnchanged(
        key: CacheKey,
        expectedStamp: Long,
        kind: SettledKind,
        owner: AggregateRef,
        version: Int,
    ) {
        if (stampOf(key) != expectedStamp) {
            return
        }
        if (settled.size >= MAX_SETTLED) {
            settled.entries.removeIf { it.value.at.elapsedNow() >= SETTLED_TTL }
            if (settled.size >= MAX_SETTLED) {
                settled.clear()
            }
        }
        settled.compute(key) { _, _ ->
            if (stampOf(key) == expectedStamp) Settled(kind, owner, version, timeSource.markNow()) else null
        }
    }

    companion object {
        const val MAX_SETTLED = 16_384
        val SETTLED_TTL: Duration = 10.seconds
        const val STAMP_STRIPES = 1_024
        private const val MAX_BACKOFF_MILLIS = 25L

        /** Exponential backoff with full jitter in `[base, base * 2]`, bounded to `[1, 50]` ms. */
        fun jitteredBackoffMillis(retry: Int): Long {
            val base = (1L shl (retry - 1).coerceAtMost(5)).coerceAtMost(MAX_BACKOFF_MILLIS)
            return base + ThreadLocalRandom.current().nextLong(base + 1)
        }
    }
}
