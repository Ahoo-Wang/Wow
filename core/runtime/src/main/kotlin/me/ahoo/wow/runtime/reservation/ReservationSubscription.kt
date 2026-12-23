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
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore

/**
 * The built-in `reservation` subscription of one bounded [context]: confirms the keys a
 * committed entry reserved (held already or not), then releases the keys it released, as the kernel records them in
 * the stream itself ([me.ahoo.wow.spi.log.EventStreamRecord.keyChanges]).
 * The kernel's after-append actions are only the fast path; this subscription applies them when they never ran,
 * because the process crashed between the append and them, they failed, or the append was answered unknown, so a
 * committed fact keeps a key it gave up for no longer than the subscription takes to reach it. Its pending
 * reservation's expiry does not free the key meanwhile: a reservation of another owner looks the holder's request up
 * in the log first, and confirms the key for the fact it finds.
 *
 * Register [subscription] in the context's [me.ahoo.wow.runtime.subscription.SubscriptionRuntime]: it then runs on
 * each partition's owner, checkpoints and parks like any subscription. A store that keeps failing parks the
 * aggregate; retrying it reads the aggregate's streams again and applies what is left.
 *
 * - **Owner and scope**: the entry's aggregate, field by field, and the key's scope in its context and tenant (or
 *   across tenants for a system key, [ReservationScope.of]), as the kernel reserves.
 * - **Idempotent**: confirming a key its owner holds confirmed changes nothing, and releasing one it no longer holds
 *   does nothing, so a replay is harmless; a release frees only a key no later entry confirmed, so replaying an
 *   old rename (`A→B`, then `B→A`) never frees the key the later entry confirmed again (it may hold the old key back
 *   until the later entry is replayed and releases it), and neither a replayed confirmation nor a replayed release
 *   gives up the hold of an attempt at a later version, which reserved the key again and may commit with it (#8497);
 *   neither ever touches another owner's key, so an old owner running beside
 *   the new one never takes a key from the owner that holds it now. A confirmation gets a free key back
 *   for the committed fact. A key another owner holds is lost to it, which is logged as an error and passed over:
 *   parking cannot get it back. A pending reservation's expiry never causes it: a taker voids the holder's request
 *   before it takes the key, so an append of it still in flight then commits nothing (#8491). It takes two committed
 *   facts of a key, the later confirmation then finding the earlier ([ReservationStore.confirm]).
 * - **Keys it cannot read**: an entry whose changed keys this version cannot read parks its aggregate here, at once and
 *   alone, as an entry it cannot decode does; no other subscription reads them, so none is held back.
 * - **Expiry**: a pending reservation that no entry carries is never confirmed: the attempt crashed before appending,
 *   or committed without the key, which its decision released again, and crashed before giving it up. It expires in the
 *   store, and the next reservation of the key, finding that its request did not commit with the key, takes it over.
 */
@InternalWowApi
class ReservationSubscription(
    private val context: String,
    private val store: ReservationStore,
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
        val owner = entry.ref
        for (key in reservedIn(changes)) {
            val scope = ReservationScope.of(owner, key)
            val outcome = store.confirm(scope, key.digest, owner, entry.version)
            if (outcome is ConfirmOutcome.Taken) {
                logger.error {
                    "${entry.ref}@${entry.version} reserved a key in $scope, which ${outcome.by.owner} holds: the " +
                        "committed fact lost its key."
                }
                observer.observed(ObservedEvent.ReservationLost(context))
            }
        }
        for (key in changes.released) {
            store.release(ReservationScope.of(owner, key), key.digest, owner, entry.version)
        }
    }

    /** The keys [changes] reserved, read here first: a text this version cannot read is its aggregate's own failure. */
    @Suppress("TooGenericExceptionCaught") // Reading it only parses a text: whatever that throws, it cannot be read.
    private fun reservedIn(changes: KeyChanges): List<ReservationKey> = try {
        changes.reserved
    } catch (failure: RuntimeException) {
        throw UndecodableEntryException(failure)
    }
}

private val logger = KotlinLogging.logger {}
