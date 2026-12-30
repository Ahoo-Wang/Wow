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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationStore

/** The [ReservationBatchOps] of a [store] without batches, such as one in memory: one key after the other. */
internal class OneByOneReservationBatchOps(store: ReservationStore) : ReservationBatchOps {
    private val rows = ReservationRows(store)

    override suspend fun findAll(
        type: AggregateType,
        keys: List<ReservationKeyRef>,
    ): Map<ReservationKeyRef, ReservationRow> = buildMap {
        keys.forEach { key -> rows.read(key.scope, key.digest)?.let { put(key, it) } }
    }

    override suspend fun importAll(type: AggregateType, entries: List<ReservationImport>): List<AggregateRef> =
        entries.map { rows.import(it.key.scope, it.key.digest, it.owner) }
}
