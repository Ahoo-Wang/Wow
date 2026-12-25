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

package me.ahoo.wow.runtime.access

/**
 * Shared paged claim-fenced loop driving both snapshot in-place rebuilds and access history walks under a [WalkLease].
 */
internal class ClaimedRun<C : Any, K : Any>(
    private val lease: WalkLease,
    private val work: Work<C, K>,
) {
    interface Work<C : Any, K : Any> {
        suspend fun claim(): C?

        suspend fun page(claim: C): List<K>

        /** Visits one [row] under [claim]; returns `false` when the claim moved and the run must stop at once. */
        suspend fun visit(claim: C, row: K): Boolean

        /** Records progress after a non-empty [page]; null when the claim moved or the run is finished. */
        suspend fun turned(claim: C, page: List<K>): C?

        /** Called after an empty page: null when done, else the claim to go on under. */
        suspend fun ended(claim: C): C?

        /** Optional read-scoping hook around one turn (such as `AccessWalks.afterClaim`). */
        suspend fun <T> reading(claim: C, block: suspend () -> T): T = block()
    }

    enum class End { DONE, MOVED, LEASE_LOST, DEADLINE }

    private sealed interface Turn<out C>
    private class On<C>(val claim: C) : Turn<C>
    private class Over(val end: End) : Turn<Nothing>

    suspend fun run(goesOn: () -> Boolean): End {
        var claim = work.claim() ?: return End.MOVED
        while (goesOn()) {
            val current = claim
            when (val next = work.reading(current) { turn(current) }) {
                is On -> claim = next.claim
                is Over -> return next.end
            }
        }
        return End.DEADLINE
    }

    private suspend fun turn(claim: C): Turn<C> {
        val page = lease.during { work.page(claim) } ?: return Over(End.LEASE_LOST)
        if (page.isEmpty()) return work.ended(claim)?.let { On(it) } ?: Over(End.DONE)
        for (row in page) {
            if (!lease.keep()) return Over(End.LEASE_LOST)
            if (!work.visit(claim, row)) return Over(End.MOVED)
        }
        if (!lease.renew()) return Over(End.LEASE_LOST)
        return work.turned(claim, page)?.let { On(it) } ?: Over(End.MOVED)
    }
}
