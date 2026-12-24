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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.Reservation
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationLookup
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.reservation.ReserveOutcome
import kotlin.time.Duration

/**
 * The reservations of a context whose aggregates are in several log groups: an aggregate type's
 * reservations follow its log, so each call goes to the reservation store of the scope's type's group, [groups] for
 * the types they name, [default] for the others. Uniqueness is within a type ([ReservationScope.type]), so no key is
 * ever looked up in two stores.
 */
internal class ReservationRouter(
    private val default: ReservationStore?,
    private val groups: Map<AggregateType, ReservationStore>,
) : ReservationStore {
    /** The reservation store of [type]'s group. */
    fun storeOf(type: AggregateType): ReservationStore =
        groups[type] ?: checkNotNull(default) { "The log group of $type has no ReservationStore." }

    override suspend fun reserve(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
    ): ReserveOutcome = storeOf(scope.type).reserve(scope, digest, owner, attempt, ttl)

    override suspend fun takeOver(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
        expired: Reservation,
    ): Reservation? = storeOf(scope.type).takeOver(scope, digest, owner, attempt, ttl, expired)

    override suspend fun abandon(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Boolean = storeOf(scope.type).abandon(scope, digest, owner, attempt)

    override suspend fun confirm(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): ConfirmOutcome =
        storeOf(scope.type).confirm(scope, digest, owner, version)

    override suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean =
        storeOf(scope.type).release(scope, digest, owner, version)

    override suspend fun find(scope: ReservationScope, digest: String): Reservation? =
        storeOf(scope.type).find(scope, digest)

    override suspend fun lookup(scope: ReservationScope, digest: String): ReservationLookup =
        storeOf(scope.type).lookup(scope, digest)

    override fun toString(): String = "ReservationRouter(default=$default, groups=$groups)"

    companion object {
        /**
         * The reservations of a context over its [default] group's store and its other [groups]' stores: [default]
         * itself when no group has a store of its own, null when no group has one at all.
         */
        fun of(default: ReservationStore?, groups: Map<AggregateType, ReservationStore>): ReservationStore? {
            val own = groups.filterValues { it !== default }
            return if (own.isEmpty()) default else ReservationRouter(default, own)
        }
    }
}
