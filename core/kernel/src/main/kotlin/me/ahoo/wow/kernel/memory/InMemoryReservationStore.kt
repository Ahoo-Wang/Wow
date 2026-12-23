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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import java.time.Clock
import kotlin.time.Duration

/**
 * A [ReservationStore] in memory, for tests and samples: one entry per `(aggregate type, tenant, namespace, key)`. Every
 * operation is serialized by one lock; expiry follows [clock].
 */
@InternalWowApi
class InMemoryReservationStore(private val clock: Clock = Clock.systemUTC()) : ReservationStore {
    private val lock = Mutex()
    private val reservations = HashMap<Pair<ReservationScope, String>, Reservation>()

    override suspend fun reserve(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
    ): ReserveOutcome {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        require(owner.type == scope.type) { "$owner reserves keys of its own aggregate type only." }
        return lock.withLock {
            val now = clock.millis()
            val hold = ReservationHold(attempt, now + ttl.inWholeMilliseconds)
            val held = reservations[scope to key]
            when {
                held == null -> Reservation(scope, key, owner, hold.expiresAt, listOf(hold))
                held.owner != owner ->
                    return@withLock if (held.isLive(now)) ReserveOutcome.Held(held) else ReserveOutcome.Expired(held)
                // Confirmed, it stays so, and keeps the hold: a release by an earlier fact leaves the key to it.
                held.confirmed -> held.copyWith(holds = held.holds.with(hold))
                // Live or expired, the earlier holds stay: one of them may have committed with the key.
                else -> held.copyWith(
                    expiresAt = maxOf(held.expiresAt!!, hold.expiresAt),
                    holds = held.holds.with(hold),
                )
            }.also { reservations[scope to key] = it }.let(ReserveOutcome::Reserved)
        }
    }

    override suspend fun takeOver(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
        expired: Reservation,
    ): Reservation? {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        require(owner.type == scope.type) { "$owner reserves keys of its own aggregate type only." }
        return lock.withLock {
            val now = clock.millis()
            val held = reservations[scope to key]
            if (held?.isStill(expired, now) != true) {
                return@withLock null
            }
            val hold = ReservationHold(attempt, now + ttl.inWholeMilliseconds)
            Reservation(scope, key, owner, hold.expiresAt, expired.holdsTakenOverBy(owner, hold))
                .also { reservations[scope to key] = it }
        }
    }

    override suspend fun abandon(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Boolean = lock.withLock {
        val held = reservations[scope to key]?.takeIf { it.owner == owner }
        if (held == null || held.holds.none { it.attempt.id == attempt.id }) {
            return@withLock false
        }
        val left = held.holds.without(attempt)
        when {
            held.confirmed -> reservations[scope to key] = held.copyWith(holds = left)
            left.isEmpty() -> reservations.remove(scope to key)
            // The hold given up keeps the key no longer: it expires as the holds left do.
            else -> reservations[scope to key] = held.copyWith(expiresAt = left.maxOf { it.expiresAt }, holds = left)
        }
        true
    }

    override suspend fun confirm(
        scope: ReservationScope,
        key: String,
        owner: AggregateRef,
        version: Int,
    ): ConfirmOutcome = lock.withLock {
        val held = reservations[scope to key]
        if (held != null && held.owner != owner && held.isLive(clock.millis())) {
            return@withLock ConfirmOutcome.Taken(held)
        }
        val own = held?.takeIf { it.owner == owner }
        val confirmed = maxOf(version, own?.version ?: version)
        // The holds of the owner's attempts at later versions stay: a release by this fact leaves the key to them.
        val later = own?.holds.orEmpty().filter { it.attempt.version > version }
        reservations[scope to key] = Reservation(scope, key, owner, null, later, version = confirmed)
        ConfirmOutcome.Confirmed
    }

    override suspend fun release(scope: ReservationScope, key: String, owner: AggregateRef, version: Int): Boolean =
        lock.withLock {
            val held = reservations[scope to key]
            if (held?.owner != owner || held.confirmed && held.version > version) {
                return@withLock false
            }
            // A later attempt of the owner reserved the key again: it stays pending for it, as it reserved it.
            val later = held.holds.filter { it.attempt.version > version }
            if (!held.confirmed && later.size == held.holds.size) {
                return@withLock false
            }
            if (later.isEmpty()) {
                reservations.remove(scope to key)
            } else {
                // A pending one keeps its expiry; a confirmed one expires when the latest of them does.
                reservations[scope to key] =
                    Reservation(scope, key, owner, held.expiresAt ?: later.maxOf { it.expiresAt }, later)
            }
            true
        }

    /**
     * Whether this reservation is still [expired], the same owner with the same expiry and the same holds, and expired
     * at [now].
     */
    private fun Reservation.isStill(expired: Reservation, now: Long): Boolean =
        owner == expired.owner && expiresAt == expired.expiresAt && holds == expired.holds && !isLive(now)

    override suspend fun find(scope: ReservationScope, key: String): Reservation? = lock.withLock {
        reservations[scope to key]?.takeIf { it.isLive(clock.millis()) }
    }

    override suspend fun lookup(scope: ReservationScope, key: String): ReservationLookup = lock.withLock {
        val held = reservations[scope to key] ?: return@withLock ReservationLookup.Absent
        if (held.isLive(clock.millis())) ReservationLookup.Live(held) else ReservationLookup.Expired(held)
    }

    /** These holds with [hold]: in its attempt's place, with the later of its expiries, or last. */
    private fun List<ReservationHold>.with(hold: ReservationHold): List<ReservationHold> =
        if (none { it.attempt.id == hold.attempt.id }) {
            this + hold
        } else {
            map {
                if (it.attempt.id == hold.attempt.id) {
                    ReservationHold(
                        it.attempt,
                        maxOf(it.expiresAt, hold.expiresAt)
                    )
                } else {
                    it
                }
            }
        }

    /** These holds without [attempt]'s. */
    private fun List<ReservationHold>.without(attempt: ReservationAttempt): List<ReservationHold> =
        filterNot { it.attempt.id == attempt.id }
}
