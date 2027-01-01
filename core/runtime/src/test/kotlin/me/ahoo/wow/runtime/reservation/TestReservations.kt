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
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import java.util.UUID

/** The row of the key [name] in [scope], null when it has none. */
internal suspend fun ReservationStore.row(scope: ReservationScope, name: String): ReservationRow? =
    ReservationRows(this).read(scope, scope.digestOf(name))

/** Whether the key [name] in [scope] is [owner]'s by a commit, which only the `reservation` subscription says. */
internal suspend fun ReservationStore.confirmedBy(scope: ReservationScope, name: String, owner: AggregateRef): Boolean =
    row(scope, name)?.conf?.owner == owner

/** The key [name] as an aggregate reserves it in [this] scope. */
internal fun ReservationScope.key(name: String): ReservationKey = ReservationKey(namespace, digestOf(name), isSystem)

/** An attempt of [owner] that no kernel under test made. */
internal fun holdOf(owner: AggregateRef, request: String = "r-${owner.id}", version: Int = 1): ReservationHold =
    ReservationHold(UUID.randomUUID().toString(), owner, request, version, sourceAppendId = null)

/**
 * A node's view of [delegate] when it crashes after each append: it reserves its keys, and of what it gives up after a
 * commit nothing is written.
 */
internal class CrashingAfterAppend(private val delegate: ReservationStore) : ReservationStore by delegate {
    override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
        fun holds(text: String) = ReservationRow.of(scope, text).holds.size
        val givesUp = before != null && (after == null || holds(after) < holds(before))
        return givesUp || delegate.replace(scope, digest, before, after)
    }
}
