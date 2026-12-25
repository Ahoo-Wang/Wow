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

import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows

/** Where a key the import gave to its owner ([ImportedKey]) stands now. */
internal enum class Standing {
    /**
     * V10 no longer holds it for the recorded owner by the import: released, never imported by a stopped run, or taken
     * by a command of V10's own since, whose key an import does not release.
     */
    GONE,

    /** V10 holds it for the recorded owner, and 9.x still confirms it to that owner in that scope. */
    CURRENT,

    /** V10 holds it for the recorded owner, which 9.x no longer confirms it to: released or moved in 9.x. */
    STALE,
}

/** Where [record] stands in the V10 [rows] and the 9.x [keys] ([Standing]). */
internal suspend fun ReservationPlan.standing(
    record: ImportedKey,
    rows: ReservationRows,
    keys: NineXReservationSource,
    source: NineXEventSource,
): Standing {
    if (rows.read(record.scope(), record.digest())?.conf != ReservationRow.Conf(record.owner(), ReservationRow.IMPORTED)) {
        return Standing.GONE
    }
    val current = blocking { keys.key(record.name, record.key) }
    if (current == null || !current.confirmed) {
        return Standing.STALE
    }
    val owner = blocking { ownerOf(current, source) }
    val confirmed = KeyOwner.Found(record.owner(), record.scope(), record.digest())
    return if (owner == confirmed) Standing.CURRENT else Standing.STALE
}
