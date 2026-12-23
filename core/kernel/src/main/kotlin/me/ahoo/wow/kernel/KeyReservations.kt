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

package me.ahoo.wow.kernel

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import java.util.UUID
import kotlin.time.Duration

/**
 * How an attempt takes, finds, gives up, confirms and releases keys of [store], each named by its digest
 * ([ReservationScope.digestOf]), which a caller takes where the key enters: pending for [ttl] by a hold of its own
 * ([Holds]), and never from another owner's expired pending reservation whose attempts may have committed. The store
 * reports such a reservation ([ReserveOutcome.Expired], [ReservationLookup.Expired]); its holds name their requests,
 * and [log] says whether one of them committed a stream that reserved the key. One did: the key is that fact's,
 * renewed for it from exactly that reservation ([ReservationStore.takeOver]) until the `reservation` subscription
 * confirms it, and refused to another owner's reserve (and answered to [find], #8490). None did: a reserve takes the
 * key over from exactly that reservation; [find] answers null without changing [store] or voiding any request. Either
 * way a reservation that changed in between (confirmed, released, renewed) is never overwritten: the operation tries
 * again. The lookups are paid on that path only: a free key, a live key, or the owner's own costs the one store call
 * it always did.
 *
 * A key is taken over only once no hold's request can commit after it: each hold's request is voided first
 * ([EventLog.voidRequest]), and an append of it still in flight then meets the void and commits nothing (#8491). A
 * void that finds the request committed answers its stream instead, which is looked at as the lookup's. A hold of the
 * taker's own request (a retry, under another aimed id, of a creation whose attempt crashed) is not voided: its
 * attempts meet at the request key, so one commits at most, and a void would refuse the taker itself.
 *
 * Holds are looked up before any is voided, so a key the lookup finds its owner's committed fact holding voids none of
 * the owner's attempts. A fact that commits, or a reservation its owner renews, only after the lookup can still leave
 * an attempt of the owner voided while the key stays the owner's: its retry is answered as voided, and sent again
 * under a new request id.
 */
@InternalWowApi
class KeyReservations(
    private val store: ReservationStore,
    private val log: EventLog,
    private val ttl: Duration = KernelOptions.DEFAULT_RESERVATION_TTL,
    private val observer: Observer = Observer.NONE,
) {
    /**
     * Reserves [key] in [scope] for [owner]'s [attempt]: the reservation [owner] now holds, or null when the key
     * is another owner's. A takeover or renewal whose reservation changed in between reserves again,
     * [TAKEOVER_ATTEMPTS] times at most before it fails as a busy store.
     */
    suspend fun reserve(
        scope: ReservationScope,
        key: ReservationKey,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Reservation? {
        repeat(TAKEOVER_ATTEMPTS) {
            when (val outcome = store.reserve(scope, key.digest, owner, attempt, ttl)) {
                is ReserveOutcome.Reserved -> return outcome.reservation
                is ReserveOutcome.Expired -> {
                    val expired = outcome.by
                    val committed = committedWith(expired, key, log::findByRequestId)
                        ?: committedWith(expired, key) { holder, requestId ->
                            // The taker's own request: a scope's owners are all of its type, so its tenant tells it.
                            if (requestId == attempt.requestId && holder.tenantId == owner.tenantId) {
                                null
                            } else {
                                log.voidRequest(holder, requestId)
                            }
                        }
                    if (committed == null) {
                        store.takeOver(scope, key.digest, owner, attempt, ttl, expired)?.let { return it }
                    } else if (store.takeOver(scope, key.digest, expired.owner, committed, ttl, expired) != null) {
                        return null
                    }
                }
                // Another owner's live reservation, or a case added later: not reserved.
                else -> return null
            }
        }
        throw StorageBusyException("Taking over a key in $scope for $owner kept racing other writers.")
    }

    /**
     * Finds who holds the key of [digest] in [scope]: a live reservation directly from [store], or an expired pending
     * one whose hold's request committed a stream with the key in [log], renewed for its owner from exactly that reservation
     * ([ReservationStore.takeOver]) until the `reservation` subscription confirms it (#8490). An expired pending
     * reservation none of whose holds committed answers null without changing [store] or voiding any request.
     *
     * Live and absent keys pay the one lookup in [store] alone. A renewal whose reservation changed in between looks
     * up again, [TAKEOVER_ATTEMPTS] times at most before it fails as a busy store.
     */
    suspend fun find(scope: ReservationScope, digest: String): Reservation? {
        repeat(TAKEOVER_ATTEMPTS) {
            when (val found = store.lookup(scope, digest)) {
                is ReservationLookup.Live -> return found.reservation
                is ReservationLookup.Expired -> {
                    val expired = found.by
                    val key = ReservationKey(scope.namespace, digest, scope.isSystem)
                    val committed = committedWith(expired, key, log::findByRequestId) ?: return null
                    store.takeOver(scope, digest, expired.owner, committed, ttl, expired)?.let { return it }
                }
                // Absent, or a case added later: no reservation holds the key.
                else -> return null
            }
        }
        throw StorageBusyException("Finding a key in $scope kept racing other writers.")
    }

    /**
     * The attempt of [expired] whose request committed a stream with [key], or null when none did, as [held] answers
     * what holds each hold's request key: a hold whose request has no stream of [expired]'s owner never committed it
     * yet (and, once voided, never will), one whose request committed without the key never will, a request committing
     * once. The stream itself names the keys its commit reserved ([EventStreamRecord.keyChanges]); one whose keys this
     * version cannot read fails the lookup, and is never taken for one without the key.
     */
    private suspend fun committedWith(
        expired: Reservation,
        key: ReservationKey,
        held: suspend (AggregateRef, String) -> RequestLookup?,
    ): ReservationAttempt? {
        for (hold in expired.holds) {
            val stream = (held(expired.owner, hold.attempt.requestId) as? EventStreamRecord)
                ?.takeIf { it.ref == expired.owner } ?: continue
            if (stream.keyChanges?.reserved?.contains(key) == true) return hold.attempt
        }
        return null
    }

    /**
     * Gives up [owner]'s [attempt] on the key of [digest]: surely not appended, or committed without the key, which it
     * released again.
     */
    suspend fun abandon(scope: ReservationScope, digest: String, owner: AggregateRef, attempt: ReservationAttempt) {
        store.abandon(scope, digest, owner, attempt)
    }

    /**
     * Confirms the key of [digest] for [owner]'s fact committed at [version], logging and reporting a key another
     * owner holds by then: confirming cannot get it back.
     */
    suspend fun confirm(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int) {
        val outcome = store.confirm(scope, digest, owner, version)
        if (outcome is ConfirmOutcome.Taken) {
            logger.error { "$owner committed with a key in $scope, which ${outcome.by.owner} holds: the key is lost." }
            observer.observed(ObservedEvent.ReservationLost(owner.type.context))
        }
    }

    /** Releases the key of [digest] for [owner]'s fact committed at [version], which gave it up. */
    suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int) {
        store.release(scope, digest, owner, version)
    }

    private companion object {
        /** The reserves of one key a takeover makes before it fails: each lost a race to another writer. */
        const val TAKEOVER_ATTEMPTS = 8
    }
}

/** The attempts that reserve keys: each its own among its request's attempts (a handover, a retry). */
internal object Holds {
    /** A new attempt of [requestId] whose stream commits at [version], if at all. */
    fun of(requestId: String, version: Int): ReservationAttempt =
        ReservationAttempt(UUID.randomUUID().toString(), requestId, version)
}

private val logger = KotlinLogging.logger(Kernel::class.java.name)
