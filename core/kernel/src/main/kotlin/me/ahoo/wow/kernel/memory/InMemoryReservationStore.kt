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
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import java.time.Clock
import kotlin.time.Duration

/**
 * A [ReservationStore] in memory, for tests and samples: one entry per `(aggregate type, tenant, namespace, digest)`.
 * Every operation is serialized by one lock; expiry follows [clock].
 */
@InternalWowApi
class InMemoryReservationStore(private val clock: Clock = Clock.systemUTC()) : ReservationStore {
    private val lock = Mutex()
    private val reservations = HashMap<Pair<ReservationScope, String>, Reservation>()

    override suspend fun reserve(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
    ): ReserveOutcome {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        require(owner.type == scope.type) { "$owner reserves keys of its own aggregate type only." }
        return lock.withLock {
            val now = clock.millis()
            val hold = ReservationHold(attempt, now + ttl.inWholeMilliseconds)
            val held = reservations[id(scope, digest)]
            when {
                held == null -> Reservation(scope, digest, owner, hold.expiresAt, listOf(hold))
                held.owner != owner ->
                    return@withLock if (held.isLive(now)) ReserveOutcome.Held(held) else ReserveOutcome.Expired(held)
                // Confirmed, it stays so, and keeps the hold: a release by an earlier fact leaves the key to it.
                held.confirmed -> held.copyWith(holds = held.holds.with(hold))
                // Live or expired, the earlier holds stay: one of them may have committed with the key.
                else -> held.copyWith(
                    expiresAt = maxOf(held.expiresAt!!, hold.expiresAt),
                    holds = held.holds.with(hold),
                )
            }.also { reservations[id(scope, digest)] = it }.let(ReserveOutcome::Reserved)
        }
    }

    override suspend fun takeOver(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
        expired: Reservation,
    ): Reservation? {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
        require(owner.type == scope.type) { "$owner reserves keys of its own aggregate type only." }
        return lock.withLock {
            val now = clock.millis()
            val held = reservations[id(scope, digest)]
            if (held?.isStill(expired, now) != true) {
                return@withLock null
            }
            val hold = ReservationHold(attempt, now + ttl.inWholeMilliseconds)
            Reservation(scope, digest, owner, hold.expiresAt, expired.holdsTakenOverBy(owner, hold))
                .also { reservations[id(scope, digest)] = it }
        }
    }

    override suspend fun abandon(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Boolean = lock.withLock {
        val held = reservations[id(scope, digest)]?.takeIf { it.owner == owner }
        if (held == null || held.holds.none { it.attempt.id == attempt.id }) {
            return@withLock false
        }
        val left = held.holds.without(attempt)
        when {
            held.confirmed -> reservations[id(scope, digest)] = held.copyWith(holds = left)
            left.isEmpty() -> reservations.remove(id(scope, digest))
            // The hold given up keeps the key no longer: it expires as the holds left do.
            else ->
                reservations[id(scope, digest)] = held.copyWith(expiresAt = left.maxOf { it.expiresAt }, holds = left)
        }
        true
    }

    override suspend fun confirm(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
    ): ConfirmOutcome = lock.withLock {
        val held = reservations[id(scope, digest)]
        if (held != null && held.owner != owner && held.isLive(clock.millis())) {
            return@withLock ConfirmOutcome.Taken(held)
        }
        val own = held?.takeIf { it.owner == owner }
        val confirmed = maxOf(version, own?.version ?: version)
        // The holds of the owner's attempts at later versions stay: a release by this fact leaves the key to them.
        val later = own?.holds.orEmpty().filter { it.attempt.version > version }
        reservations[id(scope, digest)] = Reservation(scope, digest, owner, null, later, version = confirmed)
        ConfirmOutcome.Confirmed
    }

    override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean =
        lock.withLock {
            val held = reservations[id(scope, digest)]
            if (held?.owner != owner || held.confirmed && held.version > version) {
                return@withLock false
            }
            // A later attempt of the owner reserved the key again: it stays pending for it, as it reserved it.
            val later = held.holds.filter { it.attempt.version > version }
            if (!held.confirmed && later.size == held.holds.size) {
                return@withLock false
            }
            if (later.isEmpty()) {
                reservations.remove(id(scope, digest))
            } else {
                // A pending one keeps its expiry; a confirmed one expires when the latest of them does.
                reservations[id(scope, digest)] =
                    Reservation(scope, digest, owner, held.expiresAt ?: later.maxOf { it.expiresAt }, later)
            }
            true
        }

    /**
     * Whether this reservation is still [expired], the same owner with the same expiry and the same holds, and expired
     * at [now].
     */
    private fun Reservation.isStill(expired: Reservation, now: Long): Boolean =
        owner == expired.owner && expiresAt == expired.expiresAt && holds == expired.holds && !isLive(now)

    override suspend fun find(scope: ReservationScope, digest: String): Reservation? = lock.withLock {
        reservations[id(scope, digest)]?.takeIf { it.isLive(clock.millis()) }
    }

    override suspend fun lookup(scope: ReservationScope, digest: String): ReservationLookup = lock.withLock {
        val held = reservations[id(scope, digest)] ?: return@withLock ReservationLookup.Absent
        if (held.isLive(clock.millis())) ReservationLookup.Live(held) else ReservationLookup.Expired(held)
    }

    /** The entry of [digest] in [scope]; refuses a text that is no digest. */
    private fun id(scope: ReservationScope, digest: String): Pair<ReservationScope, String> {
        ReservationKey.requireDigest(digest)
        return scope to digest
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
