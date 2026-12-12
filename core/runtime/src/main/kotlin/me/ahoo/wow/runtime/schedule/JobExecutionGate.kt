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

package me.ahoo.wow.runtime.schedule

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateRef
import java.util.concurrent.ConcurrentHashMap

/**
 * Serializes executions of each `@OnSchedule` job instance on one node between its regular tick subscriptions and
 * manual on-demand runs ([me.ahoo.wow.runtime.node.ScheduleOps]). It holds on this node only: a manual run on another
 * node is kept apart from a tick still being handled here by waiting until every subscription of the job has handled
 * the instance's last tick ([me.ahoo.wow.runtime.node.PriorTicks]).
 */
internal class JobExecutionGate {
    private val locks = ConcurrentHashMap<AggregateRef, Mutex>()

    /** Runs [block] while holding [instance]'s exclusive lock, waiting if another run holds it. */
    suspend fun <T> withLock(instance: AggregateRef, block: suspend () -> T): T =
        locks.computeIfAbsent(instance) { Mutex() }.withLock { block() }

    /** Runs [block] while holding [instance]'s exclusive lock, or returns null immediately when already held. */
    suspend fun <T> tryWithLock(instance: AggregateRef, block: suspend () -> T): T? {
        val mutex = locks.computeIfAbsent(instance) { Mutex() }
        if (!mutex.tryLock()) {
            return null
        }
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }
}
