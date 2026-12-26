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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.runtime.sink.SinkHistory
import me.ahoo.wow.spi.sink.PreparableSink

/**
 * Per-node preparation gate of a [PreparableSink]: serializes [PreparableSink.prepare] across partitions on this node
 * and remembers once it has succeeded so the sink's subscriptions never take an entry or save a checkpoint above 0
 * before its tables or index exist.
 */
internal class SinkPreparation(private val sink: PreparableSink) {
    private val lock = Mutex()

    /** Whether [PreparableSink.prepare] has succeeded on this node. */
    @Volatile
    var done: Boolean = false
        private set

    suspend fun ensure() {
        if (done) {
            return
        }
        lock.withLock {
            if (done) {
                return
            }
            sink.prepare()
            done = true
        }
    }
}

/**
 * What a subscription that writes to an external sink has beside the others (transport, ClickHouse, Elasticsearch,
 * custom `PublishedSinks`): when a partition also runs store-bound subscriptions, its catch-up permit is released once
 * the store-bound subscriptions catch up, so a slow external sink never starves other partitions' store-bound
 * catch-ups (#7953).
 *
 * [history] checks what the sink wrote against the log it was written from, before the node starts or, where that could
 * not tell, before the sink takes an entry of the partition ([PartitionRunner]); null for a sink whose destination
 * names no commit. [preparation] gates a [PreparableSink]'s subscriptions until [PreparableSink.prepare] succeeds on
 * this node; null for a sink that does not prepare tables or indices. [records] bounds the bytes its records hold while
 * they are built, wait and are written; null for no bound.
 */
internal class ExternalSink(
    val history: SinkHistory? = null,
    val preparation: SinkPreparation? = null,
    val records: RecordBudget? = null,
)

/** Whether this subscription writes to a [PreparableSink] whose [PreparableSink.prepare] has not succeeded here yet. */
internal val Subscription.needsPreparation: Boolean
    get() = externalSink?.preparation?.done == false
