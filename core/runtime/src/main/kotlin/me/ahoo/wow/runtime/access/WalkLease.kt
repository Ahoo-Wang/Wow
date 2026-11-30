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

import kotlinx.coroutines.delay
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * The walk lease [lease] a run of [node] holds in [leases] for [ttl] after each renewal, as [time] measures it: renewed
 * once a third of [ttl] has passed since the last renewal ([keep]), the pace's pauses included ([paused]), so a walk
 * that waits holds its lease as one that stamps does. Once a renewal answers nothing the lease is [lost]: another node
 * may hold it now, and the run stops, recording nothing more over that node's progress.
 */
internal class WalkLease(
    private val leases: LeaseStore,
    private val node: String,
    private val lease: String,
    private val ttl: Duration,
    private val time: TimeSource,
) {
    private var renewed = time.markNow()

    /** Whether a renewal answered nothing: the run that held the lease stops. */
    var lost: Boolean = false
        private set

    /** Renews the lease when a third of its TTL has passed since the last renewal; whether it is still held. */
    suspend fun keep(): Boolean {
        if (!lost && renewed.elapsedNow() >= ttl / RENEWALS) {
            renew()
        }
        return !lost
    }

    /** Renews the lease now; whether it is still held. */
    suspend fun renew(): Boolean {
        lost = leases.renew(lease, listOf(0), node, ttl).isEmpty()
        renewed = time.markNow()
        return !lost
    }

    /** Waits [pause], renewing the lease when due meanwhile; whether it is still held, which ends the wait once not. */
    suspend fun paused(pause: Duration): Boolean {
        var left = pause
        while (left.isPositive() && keep()) {
            val step = minOf(left, ttl / RENEWALS)
            delay(step)
            left -= step
        }
        return keep()
    }

    private companion object {
        /** The renewals of a walk's lease within its time to live, at the least. */
        const val RENEWALS = 3
    }
}
