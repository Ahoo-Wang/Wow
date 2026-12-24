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

package me.ahoo.wow.test

import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStore

/** A write a store took, kept so that a fork rebuilds an equal store. */
internal typealias TimerWrite = suspend (TimerStore) -> Unit

/**
 * The timers of a specification in memory, which keep the writes they took: a fork rebuilds an equal store from
 * [writes], without running the commands that made them again.
 */
internal class ForkableTimerStore(writes: List<TimerWrite> = emptyList()) : TimerStore {
    private val store = InMemoryTimerStore()
    private val journal = ArrayList(writes)

    init {
        runBlocking { writes.forEach { it(store) } }
    }

    /** The writes the store took, in order. */
    val writes: List<TimerWrite> get() = journal.toList()

    private suspend fun <T> write(op: suspend (TimerStore) -> T): T = op(store).also { journal += { op(it) } }

    override suspend fun put(timer: Timer): Boolean = write { it.put(timer) }

    override suspend fun cancel(owner: AggregateRef, key: String, version: Int): Boolean =
        write { it.cancel(owner, key, version) }

    override suspend fun cancelAll(owner: AggregateRef, version: Int): Int = write { it.cancelAll(owner, version) }

    override suspend fun settle(changes: List<TimerChange>): List<Boolean> = write { it.settle(changes) }

    override suspend fun find(owner: AggregateRef, key: String): Timer? = store.find(owner, key)

    override suspend fun due(partitions: Set<Int>, until: Long, perPartition: Int): List<Timer> =
        store.due(partitions, until, perPartition)

    override suspend fun parked(target: AggregateRef): List<Timer> = store.parked(target)
}
