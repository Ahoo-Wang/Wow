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
 *
 * The lock of an instance is kept while a run holds it or waits for it, and no longer: a `TENANT` job has an instance
 * for each of its tenants, and a table that kept every one a node ever ran would grow with its tenants.
 */
internal class JobExecutionGate {
    /** The lock of one job instance, and how many runs hold it or wait for it: it leaves [locks] when none does. */
    private class Entry {
        val mutex = Mutex()
        var runs = 0
    }

    private val locks = ConcurrentHashMap<AggregateRef, Entry>()

    /**
     * Counts a run of [instance] and gives it the instance's lock. The count is taken inside the table's own lock on
     * the instance's entry, so a lock is never removed under a run that has found it: one leaves when no run is
     * counted, and a run is counted before it locks.
     */
    private fun enter(instance: AggregateRef): Entry {
        var entered: Entry? = null
        locks.compute(instance) { _, held ->
            val entry = held ?: Entry()
            entry.runs++
            entered = entry
            entry
        }
        return checkNotNull(entered)
    }

    private fun leave(instance: AggregateRef, entry: Entry) {
        locks.compute(instance) { _, held -> if (held === entry && --entry.runs == 0) null else held }
    }

    /** Runs [block] while holding [instance]'s exclusive lock, waiting if another run holds it. */
    suspend fun <T> withLock(instance: AggregateRef, block: suspend () -> T): T {
        val entry = enter(instance)
        try {
            return entry.mutex.withLock { block() }
        } finally {
            leave(instance, entry)
        }
    }

    /** Runs [block] while holding [instance]'s exclusive lock, or returns null immediately when already held. */
    suspend fun <T> tryWithLock(instance: AggregateRef, block: suspend () -> T): T? {
        val entry = enter(instance)
        try {
            if (!entry.mutex.tryLock()) {
                return null
            }
            return try {
                block()
            } finally {
                entry.mutex.unlock()
            }
        } finally {
            leave(instance, entry)
        }
    }
}
