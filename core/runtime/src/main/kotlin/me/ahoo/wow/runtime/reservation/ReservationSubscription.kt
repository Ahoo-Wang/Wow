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

package me.ahoo.wow.runtime.reservation

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.UndecodableEntryException
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope

/**
 * The built-in `reservation` subscription of one bounded [context]: confirms the keys a
 * committed entry reserved (held already or not), then releases the keys it released, as the kernel records them in
 * the stream itself ([me.ahoo.wow.spi.log.EventStreamRecord.keyChanges]).
 * It alone confirms a key, by the hold the entry names; the kernel still releases right after an append so a released
 * key is normally free immediately after `Committed` (for another aggregate, a saga handover, or routing by key) rather
 * than waiting for this subscription. Here `release` starts directly from the majority read (`ReservationRows.release`),
 * removing the redundant plain read on the healthy path (while a lost race with the kernel's delete retries with a
 * second majority read).
 * Until it reaches an entry, the entry's hold keeps the key: whoever asks for it looks the hold up in the log first,
 * expired or not ([KeyReservations]).
 *
 * Register [subscription] in the context's [me.ahoo.wow.runtime.subscription.SubscriptionRuntime]: it then runs on
 * each partition's owner, checkpoints and parks like any subscription. A store that keeps failing parks the
 * aggregate; retrying it reads the aggregate's streams again and applies what is left.
 *
 * - **Owner and scope**: the entry's aggregate, field by field, and the key's scope in its context and tenant (or
 *   across tenants for a system key, [ReservationScope.of]), as the kernel reserves.
 * - **Idempotent**: a confirmation whose hold is gone does nothing when the key is its owner's by a commit, or its
 *   owner released it since; a release frees only what its owner's commits up to it took. So replaying an old rename
 *   (`A→B`, then `B→A`) never frees the key a later entry took again, nor the hold of an attempt at a later version
 *   (#8497), and never touches another aggregate's key. That there is nothing to do is only taken from what a majority
 *   of the store holds, so the checkpoint never moves past a change a failover takes back.
 * - **A lost key** (#10328): a commit whose hold is gone though it should be there. A free key is not taken back, since
 *   someone may have been told it is free. Once every other key of the entry is settled, it is logged as an error,
 *   observed, and parks its aggregate here at once ([ReservationLostException]). An expiry never causes it: a taker
 *   voids the holder's request before it takes the key, so an append of it still in flight then commits nothing (#8491).
 * - **Keys it cannot read**: an entry whose changed keys this version cannot read, or that names no hold for them, parks
 *   its aggregate here, at once and alone, as an entry it cannot decode does; no other subscription reads them, so none
 *   is held back.
 * - **Expiry**: a hold that no entry names is never confirmed: the attempt crashed before appending, or committed
 *   without the key, which its decision released again, and crashed before giving it up. It expires, and the next
 *   reservation of the key takes it over.
 */
@InternalWowApi
class ReservationSubscription(
    private val context: String,
    private val keys: KeyReservations,
    /** Told of each key a committed fact lost ([ObservedEvent.ReservationLost]). */
    private val observer: Observer = Observer.NONE,
) {
    /**
     * The subscription to register: named [SystemSubscriptions.RESERVATION], of every aggregate type of the context.
     */
    val subscription: Subscription = Subscription.builtIn(
        SystemSubscriptions.RESERVATION,
        SubscriptionFilter(context),
        FunctionKind.SYSTEM,
        ::apply,
    )

    private suspend fun apply(entry: SubscribedEntry) {
        val changes = entry.stream.keyChanges ?: return
        val (hold, reserved) = reservedIn(changes)
        // Every key first, the released ones too: a key lost keeps no other of the entry unsettled.
        val lost = reserved.mapNotNull { key -> lossOf(entry, key, checkNotNull(hold)) }
        for (key in changes.released) {
            keys.release(ReservationScope.of(entry.ref, key), key.digest, entry.ref, entry.version, majority = true)
        }
        lost.firstOrNull()?.let { throw it }
    }

    /** Confirms [key], which [entry] reserved by [hold]; what it says when the key is lost, else null. */
    private suspend fun lossOf(entry: SubscribedEntry, key: ReservationKey, hold: String): ReservationLostException? {
        val confirmation = keys.confirm(ReservationScope.of(entry.ref, key), key, entry.ref, entry.version, hold)
        if (!confirmation.lost) return null
        val loss = ReservationLostException(entry.ref, entry.version, key.namespace, confirmation.holder)
        logger.error { loss.message }
        observer.observed(ObservedEvent.ReservationLost(context))
        return loss
    }

    /**
     * The keys [changes] reserved, and the hold it did by, read here first: a text this version cannot read is its
     * aggregate's own failure.
     */
    @Suppress("TooGenericExceptionCaught") // Reading it only parses a text: whatever that throws, it cannot be read.
    private fun reservedIn(changes: KeyChanges): Pair<String?, List<ReservationKey>> = try {
        changes.hold to changes.reserved
    } catch (failure: RuntimeException) {
        throw UndecodableEntryException(failure)
    }
}

private val logger = KotlinLogging.logger {}
