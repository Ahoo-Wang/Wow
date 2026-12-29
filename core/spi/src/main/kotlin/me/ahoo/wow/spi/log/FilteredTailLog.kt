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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.ahoo.wow.api.annotation.WowSpi

/**
 * An [EventLog] that can tail some aggregates of a partition without reading the payloads of the others: an optional
 * capability a log implements beside [EventLog]. A subscription of one aggregate that catches up over a long history
 * then transfers positions alone for everything it would pass over.
 *
 * It is an interface of its own, not a member of [EventLog] with a default: a wrapper written as `EventLog by inner`
 * that overrides [EventLog.tail] would have such a member forwarded past its override. A wrapper offers this
 * capability only when it implements it; callers go through [tailFiltered], which falls back to [EventLog.tail].
 */
@WowSpi
interface FilteredTailLog {
    /**
     * [EventLog.tail] of [partition] after [after], narrowed to the aggregate types named in [aggregates]; every type
     * when it is empty, each entry then delivered as [EventLog.tail] does.
     *
     * It keeps [EventLog.tail]'s contract for what it passes over too: the signals come in increasing sequence, it
     * never goes past a sequence that may still commit, of whatever aggregate, and it does not complete. A run of other
     * aggregates is told as [TailSignal.Advanced], as few as the log likes, but without waiting for the next entry
     * asked for: a reader's position reaches the partition's [EventLog.head] when nothing past it is asked for.
     *
     * No signal lies past that head. A log that leaves sequences unused (MongoDB's placeholders) tells the last stream
     * it went past, never an unused sequence behind it: a reader saves the position as its checkpoint, and a
     * checkpoint past the head is refused at the next start, as one of a log restored behind it.
     */
    fun tail(partition: Int, after: Long? = null, aggregates: Set<String>): Flow<TailSignal>
}

/**
 * The tail of [partition] after [after], narrowed to [aggregates] ([FilteredTailLog.tail]): the log's own when it is a
 * [FilteredTailLog], else its [EventLog.tail] with each entry of another aggregate told as [TailSignal.Advanced].
 */
@WowSpi
fun EventLog.tailFiltered(partition: Int, after: Long? = null, aggregates: Set<String>): Flow<TailSignal> = when {
    aggregates.isEmpty() -> tail(partition, after)
    this is FilteredTailLog -> tail(partition, after, aggregates)
    else -> tail(partition, after).map { entry ->
        if (entry.stream.ref.type.name in aggregates) entry else TailSignal.Advanced.of(entry.position)
    }
}
