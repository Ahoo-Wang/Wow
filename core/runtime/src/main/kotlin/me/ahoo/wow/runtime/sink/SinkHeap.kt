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

package me.ahoo.wow.runtime.sink

import me.ahoo.wow.runtime.subscription.RecordBudget
import java.util.concurrent.atomic.AtomicInteger

/**
 * The heap the records of a node's sinks take together (#10807): a [HEAP_SHARE] of the JVM's maximum heap, as its state
 * caches take ([me.ahoo.wow.runtime.StateCacheSizing]), split evenly between the node's sink subscriptions. One budget
 * each, so a sink whose destination does not answer takes no room from the others.
 *
 * There is no least size: a budget lets one record through however small it is.
 */
internal class SinkHeap(maxHeap: Long = Runtime.getRuntime().maxMemory()) {
    private val share = (maxHeap * HEAP_SHARE).toLong()
    private val sinks = AtomicInteger()

    /**
     * The budget of one more sink of the node, whose limit is an even share of the sinks that asked for one so far: the
     * node assembles them all before any of them runs.
     */
    fun budget(): RecordBudget {
        sinks.incrementAndGet()
        return RecordBudget { share / sinks.get() }
    }

    companion object {
        /** The share of the maximum heap the records of a node's sinks take together. */
        const val HEAP_SHARE: Double = 0.1
    }
}
