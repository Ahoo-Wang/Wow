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

import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The one rule of the reserved keys, for every [store]: who may take a key, who holds it, and what a commit makes of it
 * (documentation/designs/01-programming-model.md §7). A key has one row ([ReservationRow]), and [log] says what a hold
 * in it came to.
 *
 * A hold **stands** when [log] has the stream of its request, of its own aggregate, which names this very hold and has
 * this key among those it reserved, and the aggregate has not released the key since. A key whose hold stands is never
 * given away, expired or not; and since a commit names its hold, nothing takes a key by a commit whose hold is gone.
 *
 * 1. [reserve]: a free key takes the hold in one call. The aggregate's own key takes it beside what is there, its latest
 *    earlier hold that stands made `conf` first. Another's is refused while it is live.
 * 2. Else the holds are judged: every one is looked up before the request of any is voided ([EventLog.voidRequest]), so
 *    a key that a commit holds voids nobody. One that stands keeps the key, and is made `conf`. If none does, the
 *    requests are voided, an append of them still in flight then commits nothing, and the key is taken over.
 *    A hold of the taker's own request is kept and not voided where the appends of the two meet at one request key, so
 *    that at most one commits ([EventLog.sharesRequestKey]). Where they do not, both could: it is voided as any other's.
 * 3. The commit names the hold ([me.ahoo.wow.spi.log.KeyChanges.hold]).
 * 4. [confirm], by the `reservation` subscription alone, makes that hold `conf`.
 * 5. [release], and 6. [abandon], give up what a commit released, or what surely did not commit.
 * 7. [find] says who holds a key, and only reads.
 *
 * When a hold expires is judged by [clock], the node's own: clocks that disagree only shift when a key is asked for,
 * since its safety rests on the voids. A hold is live for [ttl].
 */
@InternalWowApi
class KeyReservations(
    private val store: ReservationStore,
    private val log: EventLog,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttl: Duration = DEFAULT_TTL,
) {
    private val rows = ReservationRows(store)

    init {
        require(ttl.isPositive()) { "A reservation's time to live is positive." }
    }

    /**
     * Reserves [key] in [scope] by [hold]; its [ReservationHold.expiresAt] is set here.
     *
     * @return whether [hold]'s aggregate may commit with the key; false when it is another's.
     */
    suspend fun reserve(scope: ReservationScope, key: ReservationKey, hold: ReservationHold): Boolean {
        require(hold.owner.type == scope.type) { "${hold.owner} reserves keys of its own aggregate type only." }
        if (store.replace(scope, key.digest, null, ReservationRow.first(hold.until(expiry())))) return true
        return rows.retrying(scope) {
            val row = rows.read(scope, key.digest)
            val mine = hold.until(expiry())
            val answer = when {
                row == null -> Answer(true, ReservationRow.first(mine))
                row.has(hold.id) -> Answer(true, row.text)
                else -> answerOf(key, row, mine)
            }
            answer.reserved.takeIf { answer.after == row?.text || store.replace(scope, key.digest, row?.text, answer.after) }
        }
    }

    /** What a reserve by [mine] makes of [row]: whether it has the key, and the [Answer.after] the row then is. */
    private suspend fun answerOf(key: ReservationKey, row: ReservationRow, mine: ReservationHold): Answer {
        val own = row.holds.filter { it.owner == mine.owner }
        return when {
            row.conf != null && row.conf.owner != mine.owner -> Answer(false, row.text)
            row.conf != null || row.holds.all { it.owner == mine.owner || it.sharesRequestWith(mine) } -> {
                val earlier = own.filter { it.version < mine.version }.sortedByDescending { it.version }
                Answer(true, row.reserved(mine, earlier.firstOrNull { stands(key, it) }))
            }
            own.isEmpty() && row.isLive(clock()) -> Answer(false, row.text)
            else -> judged(key, row, mine)
        }
    }

    /** [answerOf] a [row] whose holds the log has to judge: all looked up first, then the other requests voided. */
    private suspend fun judged(key: ReservationKey, row: ReservationRow, mine: ReservationHold): Answer {
        val standing = row.holds.firstOrNull { stands(key, it) }
            ?: row.holds.firstOrNull { !it.sharesRequestWith(mine) && standsVoided(key, it) }
        return when (standing?.owner) {
            null -> Answer(true, row.taken(mine) { it.sharesRequestWith(mine) })
            mine.owner -> Answer(true, row.reserved(mine, standing))
            else -> Answer(false, row.confirmed(standing.owner, standing.version))
        }
    }

    /**
     * Makes [hold], which [owner]'s commit at [version] names, the holder of [key] in [scope]. When the hold is not
     * there, which is only taken from what a majority of the store holds: the key is [owner]'s by a commit already, or
     * [owner] released it since, and there is nothing to do; else the key is lost.
     */
    suspend fun confirm(
        scope: ReservationScope,
        key: ReservationKey,
        owner: AggregateRef,
        version: Int,
        hold: String,
    ): Confirmation = rows.retrying(scope) {
        val row = rows.read(scope, key.digest)?.takeIf {
            it.has(hold) && (it.conf == null || it.conf.owner == owner)
        } ?: rows.read(scope, key.digest, majority = true)
        val holder = row?.conf?.owner
        when {
            holder == owner && !row.has(hold) -> Confirmation.HELD
            row != null && row.has(hold) && (holder == null || holder == owner) ->
                Confirmation.HELD.takeIf { store.replace(scope, key.digest, row.text, row.confirmed(owner, version)) }
            releasedSince(key, owner, version) -> Confirmation.HELD
            else -> Confirmation.lostTo(holder ?: row?.holds?.firstOrNull { it.owner != owner }?.owner)
        }
    }

    /** Gives up what [owner] holds of the key of [digest] up to its commit at [version] ([ReservationRows.release]). */
    suspend fun release(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        version: Int,
        majority: Boolean = false,
    ): Boolean = rows.release(scope, digest, owner, version, majority)

    /**
     * Gives up [hold] of the key of [digest]: its attempt surely did not commit, released the key again, or never
     * included the key in its stream. Never for a key the stream names when the outcome of its append is unknown.
     */
    suspend fun abandon(scope: ReservationScope, digest: String, hold: ReservationHold): Boolean =
        rows.abandon(scope, digest, hold.id)

    /**
     * The aggregate that holds the key of [digest] in [scope], null when none does: that of its commit; that of its live
     * holds when they are all one aggregate's, though it may not commit yet; else that of the hold that stands. Changes
     * nothing, and voids no request.
     */
    suspend fun find(scope: ReservationScope, digest: String): AggregateRef? {
        val row = rows.read(scope, digest) ?: return null
        val owners = row.conf?.let { listOf(it.owner) } ?: row.holds.map { it.owner }.distinct()
        if (owners.size == 1 && row.isLive(clock())) return owners.single()
        val key = ReservationKey(scope.namespace, digest, scope.isSystem)
        return row.holds.firstOrNull { stands(key, it) }?.owner
    }

    private fun expiry(): Long = clock() + ttl.inWholeMilliseconds

    /** Whether this hold and [other] are of one request that commits for one of the two at most. */
    private fun ReservationHold.sharesRequestWith(other: ReservationHold): Boolean =
        requestId == other.requestId && log.sharesRequestKey(owner, other.owner)

    /** Whether [hold] stands for [key] in the log. */
    private suspend fun stands(key: ReservationKey, hold: ReservationHold): Boolean =
        standsIn(log.findByRequestId(hold.owner, hold.requestId), key, hold)

    /** [stands], the request of [hold] voided unless it committed. */
    private suspend fun standsVoided(key: ReservationKey, hold: ReservationHold): Boolean =
        standsIn(log.voidRequest(hold.owner, hold.requestId), key, hold)

    /**
     * Whether [found], what holds the request key of [hold], says that [hold] stands for [key]. The keys of one decision
     * share a hold, and one it reserved and released again is not in its stream, so the hold's id is not enough.
     */
    private suspend fun standsIn(found: RequestLookup?, key: ReservationKey, hold: ReservationHold): Boolean {
        val stream = (found as? EventStreamRecord)?.takeIf { it.ref == hold.owner } ?: return false
        val changes = stream.keyChanges ?: return false
        return changes.hold == hold.id && key in changes.reserved && !releasedSince(key, stream.ref, stream.version)
    }

    /** Whether a commit of [owner] after the one at [version] released [key]. */
    private suspend fun releasedSince(key: ReservationKey, owner: AggregateRef, version: Int): Boolean =
        log.read(owner, version + 1).firstOrNull { key in it.keyChanges?.released.orEmpty() } != null

    /** Whether a reserve has the key, and the text [after] of the row. */
    private class Answer(val reserved: Boolean, val after: String)

    /**
     * What a commit's key came to: its aggregate's, or [lost], to the aggregate [holder], or to none when nobody holds
     * it: a commit whose hold is gone does not take a free key, which someone may have been told is free.
     */
    @InternalWowApi
    class Confirmation private constructor(val lost: Boolean, val holder: AggregateRef?) {
        override fun toString(): String = if (lost) "Lost(holder=$holder)" else "Held"

        internal companion object {
            val HELD = Confirmation(lost = false, holder = null)

            fun lostTo(holder: AggregateRef?) = Confirmation(lost = true, holder)
        }
    }

    @InternalWowApi
    companion object {
        /** How long a hold is live unless its commit, or its attempt's failure, settles it first. */
        val DEFAULT_TTL: Duration = 30.seconds

        private fun ReservationRow?.has(hold: String): Boolean = this != null && holds.any { it.id == hold }
    }
}
