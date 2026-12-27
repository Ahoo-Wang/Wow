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

import kotlinx.coroutines.CancellationException
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The stores of each type's history an [AccessWalking] stamps besides its log ([AccessWalking.target]), at most [batch]
 * streams in one stamp: the indices of its streams, which Sinks write.
 */
internal class AccessWalkTargets(
    private val batch: Int,
    /** Where an aggregate whose stamps a store refuses is parked; none: its failure stops the run. */
    private val skips: MaintenanceSkips?,
) {
    /** One [store] of a type's history, and the [subscription] that writes it from the log; null when none is known. */
    class Target(val store: AccessStamps, val subscription: String?)

    private val targets = ConcurrentHashMap<AggregateType, MutableList<Target>>()

    fun add(type: AggregateType, store: AccessStamps, subscription: String?) {
        targets.computeIfAbsent(type) { CopyOnWriteArrayList() } += Target(store, subscription)
    }

    fun of(type: AggregateType): List<Target> = targets[type].orEmpty()

    /** Writes [stamp] to [target]. */
    suspend fun stamp(target: Target, stamp: AccessStamp) {
        target.store.stampAllIn(listOf(stamp), batch)
    }

    /** Writes [stamps], a page's of [type], to each of its stores; false when there is nothing to write or none. */
    suspend fun flush(type: AggregateType, stamps: List<AccessStamp>): Boolean {
        val written = of(type)
        if (written.isEmpty() || stamps.isEmpty()) return false
        written.forEach { flush(it.store, stamps) }
        return true
    }

    // Isolates an unrecoverable failure of a store to its aggregate.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun flush(store: AccessStamps, stamps: List<AccessStamp>) {
        if (stamps.size == 1) {
            attempt(stamps.single().ref) { store.stampAllIn(stamps, batch) }
            return
        }
        try {
            store.stampAllIn(stamps, batch)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (!isolatable(failure)) {
                throw failure
            }
            stamps.forEach { stamp -> attempt(stamp.ref) { store.stampAllIn(listOf(stamp), batch) } }
        }
    }

    /** Runs [work], the stamps of [ref] in one store; an entry that parks [ref] stays: it may be another store's. */
    private suspend fun attempt(ref: AggregateRef, work: suspend () -> Unit) {
        skips?.attemptPart(ref, work) ?: work()
    }

    private fun isolatable(failure: Exception): Boolean = skips != null && !PacedWalk.refused(failure) &&
        failure !is StorageUnavailableException && failure !is StorageTimeoutException
}
