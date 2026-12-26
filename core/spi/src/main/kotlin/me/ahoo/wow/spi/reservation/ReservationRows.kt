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

package me.ahoo.wow.spi.reservation

import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.StorageBusyException
import kotlin.random.Random

/**
 * The changes of a key's row in [store] that need nothing but the row: a [release], an [abandon], and an [import] of a
 * key no commit took. [KeyReservations] adds those that ask the log.
 *
 * Each reads the row, decides, and replaces exactly the row it read; one that lost a race to another writer starts over
 * ([retrying]).
 */
@InternalWowApi
class ReservationRows(private val store: ReservationStore) {
    /** The row of the key of [digest] in [scope], null when it has none. */
    suspend fun read(scope: ReservationScope, digest: String, majority: Boolean = false): ReservationRow? =
        store.read(scope, digest, majority)?.let { ReservationRow.of(scope, it) }

    /**
     * Gives up what [owner] holds of the key of [digest] up to its commit at [version], which released it. A key a
     * later commit of [owner] took, the hold of a later attempt, and what another aggregate holds stay. With
     * [majority], every attempt reads the row from a majority directly, so the healthy path takes one read when the key
     * is already released and nothing-to-give-up is always taken from what a majority holds.
     *
     * @return whether anything was given up.
     */
    suspend fun release(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
        majority: Boolean = false,
    ): Boolean = change(scope, digest, majority) { it.released(owner, version) }

    /** Gives up the [hold] of an attempt that surely did not commit with the key of [digest]. */
    suspend fun abandon(scope: ReservationScope, digest: String, hold: String): Boolean =
        change(scope, digest, majority = false) { it.abandoned(hold) }

    /**
     * Gives the key of [digest] to [owner] without a commit ([ReservationRow.IMPORTED]): a key nobody has, or that only
     * attempts of [owner] hold, whose holds stay.
     *
     * @return who has the key then: [owner], or the other aggregate that holds it, which keeps it.
     */
    suspend fun import(scope: ReservationScope, digest: String, owner: AggregateRef): AggregateRef {
        require(owner.type == scope.type) { "$owner holds keys of its own aggregate type only." }
        return retrying(scope) {
            val row = read(scope, digest)
            val holder = row?.conf?.owner ?: row?.holds?.firstOrNull { it.owner != owner }?.owner
            val after = row?.imported(owner) ?: ReservationRow.imported(owner)
            holder ?: owner.takeIf { store.replace(scope, digest, row?.text, after) }
        }
    }

    private suspend fun change(
        scope: ReservationScope,
        digest: String,
        majority: Boolean,
        change: (ReservationRow) -> String?,
    ): Boolean = retrying(scope) {
        val row = read(scope, digest, majority) ?: return@retrying false
        val after = change(row)
        if (after == row.text) false else store.replace(scope, digest, row.text, after).takeIf { it }
    }

    /**
     * What [attempt] answers, tried again after a short random pause while it answers null, having lost a race for a row
     * in [scope]; [ATTEMPTS] times at most, then the store is busy.
     */
    internal suspend fun <T : Any> retrying(scope: ReservationScope, attempt: suspend () -> T?): T {
        repeat(ATTEMPTS) { tried ->
            if (tried > 0) delay(Random.nextLong(1, MAX_PAUSE_MILLIS + 1))
            attempt()?.let { return it }
        }
        throw StorageBusyException("A reserved key in $scope kept changing under a write of it; retry later.")
    }

    private companion object {
        const val ATTEMPTS = 64
        const val MAX_PAUSE_MILLIS = 20L
    }
}
