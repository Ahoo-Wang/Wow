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
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import java.util.UUID
import kotlin.time.Duration

/**
 * How an attempt takes, gives up, confirms and releases keys of [store]: pending for [ttl] by a hold of its own
 * ([Holds]), and never from another owner's expired pending reservation whose attempts may have committed. The store
 * reports such a reservation ([ReserveOutcome.Expired]); its holds name their requests, and [log] says whether one of
 * them committed a stream that reserved the key. One did: the key is that fact's, renewed for it from exactly that
 * reservation ([ReservationStore.takeOver]) until the `reservation` subscription confirms it, and refused to this
 * attempt. None did: the key is taken over from exactly that reservation. Either way a reservation that changed in
 * between (confirmed, released, renewed) is never overwritten: the key is reserved again. The lookups are paid on that
 * path only: a free key, or the owner's own, costs the one reserve it always did.
 *
 * The lookup reads the log as it stands: an append of a holder still in flight then, which commits after it, is not
 * seen, and that fact loses its key ([confirm] reports it). It takes an attempt alive past [ttl], a stalled append; an
 * append has no declared bound to rule it out (#8491).
 */
internal class KeyReservations(
    private val store: ReservationStore,
    private val log: EventLog,
    private val ttl: Duration,
    private val observer: Observer,
) {
    /**
     * Reserves [key] in [scope] for [owner]'s attempt [hold]: the reservation [owner] now holds, or null when the key
     * is another owner's. A takeover or renewal whose reservation changed in between reserves again,
     * [TAKEOVER_ATTEMPTS] times at most before it fails as a busy store.
     */
    suspend fun reserve(scope: ReservationScope, key: ReservationKey, owner: AggregateRef, hold: String): Reservation? {
        repeat(TAKEOVER_ATTEMPTS) {
            when (val outcome = store.reserve(scope, key.key, owner, hold, ttl)) {
                is ReserveOutcome.Reserved -> return outcome.reservation
                is ReserveOutcome.Expired -> {
                    val expired = outcome.by
                    val committed = committedWith(expired, key)
                    if (committed == null) {
                        store.takeOver(scope, key.key, owner, hold, ttl, expired)?.let { return it }
                    } else if (store.takeOver(scope, key.key, expired.owner, committed, ttl, expired) != null) {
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
     * The hold of [expired] whose request committed a stream with [key], or null when none did: a hold whose request
     * has no stream of [expired]'s owner never committed it yet, one whose request committed without the key never
     * will, a request committing once, and one whose request was voided never commits. A stream found but not read back fails the lookup: it is never taken for
     * one without the key.
     */
    private suspend fun committedWith(expired: Reservation, key: ReservationKey): String? {
        for (hold in expired.holds) {
            val stream = (log.findByRequestId(expired.owner, Holds.requestOf(hold)) as? EventStreamRecord)
                ?.takeIf { it.ref == expired.owner } ?: continue
            val entry = checkNotNull(log.readEntries(stream.ref, stream.version, stream.version).firstOrNull()) {
                "${stream.ref}@${stream.version} is committed, but its entry could not be read."
            }
            if (entry.decodedTransport?.reservations?.contains(key) == true) {
                return hold
            }
        }
        return null
    }

    /** Gives up [owner]'s attempt [hold] on [key]: its events are surely not appended. */
    suspend fun abandon(scope: ReservationScope, key: String, owner: AggregateRef, hold: String) {
        store.abandon(scope, key, owner, hold)
    }

    /**
     * Confirms [key] for [owner]'s fact committed at [version], logging and reporting a key another owner holds by
     * then: confirming cannot get it back.
     */
    suspend fun confirm(scope: ReservationScope, key: String, owner: AggregateRef, version: Int) {
        val outcome = store.confirm(scope, key, owner, version)
        if (outcome is ConfirmOutcome.Taken) {
            logger.error { "$owner committed with a key in $scope, which ${outcome.by.owner} holds: the key is lost." }
            observer.observed(ObservedEvent.ReservationLost(owner.type.context))
        }
    }

    /** Releases [key] for [owner]'s fact committed at [version], which gave it up. */
    suspend fun release(scope: ReservationScope, key: String, owner: AggregateRef, version: Int) {
        store.release(scope, key, owner, version)
    }

    private companion object {
        /** The reserves of one key a takeover makes before it fails: each lost a race to another writer. */
        const val TAKEOVER_ATTEMPTS = 8
    }
}

/**
 * An attempt's hold of a pending reservation: a random UUID, then the attempt's request id. The UUID makes the hold the
 * attempt's own among its request's attempts (a handover, a retry), so its compensation gives up only its own; the
 * request id lets a taker look the attempt's commit up. The UUID's text is always [UUID_LENGTH] characters, so the
 * request id is what follows them, whatever characters it holds.
 */
internal object Holds {
    private const val UUID_LENGTH = 36

    /** A new hold of an attempt of [requestId]. */
    fun of(requestId: String): String = UUID.randomUUID().toString() + requestId

    /** The request id of [hold]. */
    fun requestOf(hold: String): String = hold.substring(UUID_LENGTH)
}

private val logger = KotlinLogging.logger(Kernel::class.java.name)
