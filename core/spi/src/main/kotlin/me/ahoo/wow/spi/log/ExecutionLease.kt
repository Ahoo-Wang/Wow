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

package me.ahoo.wow.spi.log

import me.ahoo.wow.api.annotation.InternalWowApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Whether the command the kernel executes in this coroutine runs on the owner of its log partition (C4), as the
 * router that chose this node says:
 *
 * - [HELD]: this node holds the partition's lease and accepts its commands; it caches the states it loads. The lease
 *   does not make it the aggregate's only writer (a command degraded on another node commits beside it), so a decide
 *   that does I/O looks its request id up on a miss all the same.
 * - [NOT_HELD]: the command runs here without the lease, degraded to `Local` or for a partition about to
 *   be acquired. Its states are not cached: another node may be committing to the aggregate meanwhile.
 *
 * Without either (a `Local` router, a context without a lease group, a command intake), states are cached as under
 * [HELD].
 *
 * The log reads it too: the coroutine of an [EventLog.append] or [EventLog.appendAll] carries the mark of the commands
 * whose streams it appends. A backend that gives a partition's owner its sequences ahead may give an append under
 * [NOT_HELD] only those it writes, so a command run without the lease leaves none open behind it (MongoDB's blocks).
 */
@InternalWowApi
class ExecutionLease private constructor(val held: Boolean) : AbstractCoroutineContextElement(Key) {
    override fun toString(): String = if (held) "ExecutionLease(held)" else "ExecutionLease(not held)"

    @InternalWowApi
    companion object Key : CoroutineContext.Key<ExecutionLease> {
        @JvmField
        val HELD: ExecutionLease = ExecutionLease(true)

        @JvmField
        val NOT_HELD: ExecutionLease = ExecutionLease(false)
    }
}
