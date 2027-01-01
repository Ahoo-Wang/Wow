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

import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.reservation.KeyReservations
import me.ahoo.wow.spi.reservation.ReservationHold
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationRow
import me.ahoo.wow.spi.reservation.ReservationRows
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import java.util.UUID
import kotlin.time.Duration

/** The keys of [store] beside a kernel under test: what their rows say, and what other nodes make of them. */
internal class TestKeys(
    private val store: ReservationStore,
    private val log: EventLog,
    private val clock: () -> Long = System::currentTimeMillis,
    ttl: Duration = KeyReservations.DEFAULT_TTL,
) {
    val rule = KeyReservations(store, log, clock, ttl)

    suspend fun row(scope: ReservationScope, name: String): ReservationRow? =
        ReservationRows(store).read(scope, scope.digestOf(name))

    suspend fun holder(scope: ReservationScope, name: String): AggregateRef? {
        val row = row(scope, name) ?: return null
        return row.conf?.owner ?: row.holds.map { it.owner }.distinct().singleOrNull()?.takeIf { row.isLive(clock()) }
    }

    /** Reserves [name] by an attempt of [owner] at [version] for [request], one that the kernel under test never made. */
    suspend fun reserve(
        scope: ReservationScope,
        name: String,
        owner: AggregateRef,
        request: String,
        version: Int = 1,
    ): ReservationHold {
        val hold = ReservationHold(UUID.randomUUID().toString(), owner, request, version, sourceAppendId = null)
        val key = ReservationKey(scope.namespace, scope.digestOf(name), scope.isSystem)
        rule.reserve(scope, key, hold).assert().isTrue()
        return hold
    }

    /**
     * Settles the keys the streams of [ref] at [versions] changed, as the `reservation` subscription does, which alone
     * confirms a key; the keys they lost.
     */
    suspend fun settle(ref: AggregateRef, versions: IntRange = 1..Int.MAX_VALUE): List<ReservationKey> =
        log.read(ref).toList().filter { it.version in versions }.flatMap { stream ->
            val changes = stream.keyChanges ?: return@flatMap emptyList()
            val lost = changes.reserved.filter {
                rule.confirm(ReservationScope.of(ref, it), it, ref, stream.version, changes.hold!!).lost
            }
            changes.released.forEach {
                rule.release(ReservationScope.of(ref, it), it.digest, ref, stream.version, majority = true)
            }
            lost
        }
}
