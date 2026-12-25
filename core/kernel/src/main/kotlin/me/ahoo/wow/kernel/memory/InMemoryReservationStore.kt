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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore

/**
 * A [ReservationStore] in memory, for tests and samples: a text per `(aggregate type, tenant, namespace, digest)`,
 * every call serialized by one lock. It starts with [rows], a copy of another store's ([rows]).
 */
@InternalWowApi
class InMemoryReservationStore(rows: Map<Pair<ReservationScope, String>, String> = emptyMap()) : ReservationStore {
    private val lock = Mutex()
    private val rows = HashMap(rows)

    override suspend fun read(scope: ReservationScope, digest: String, majority: Boolean): String? {
        ReservationKey.requireDigest(digest)
        return lock.withLock { rows[scope to digest] }
    }

    override suspend fun replace(scope: ReservationScope, digest: String, before: String?, after: String?): Boolean {
        ReservationKey.requireDigest(digest)
        require(before != null || after != null) { "A row that is not there has nothing to replace it by." }
        return lock.withLock {
            val held = rows[scope to digest] == before
            if (held) {
                if (after == null) rows.remove(scope to digest) else rows[scope to digest] = after
            }
            held
        }
    }

    /** A copy of its rows, for a store that goes on from them. */
    suspend fun rows(): Map<Pair<ReservationScope, String>, String> = lock.withLock { HashMap(rows) }
}
