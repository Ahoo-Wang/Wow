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

package me.ahoo.wow.migrate

import kotlinx.coroutines.flow.transformWhile
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.EventLog

/**
 * Where this log ends, by partition ([EventLog.head]), the empty ones left out: what a run reads up to ([changedSince])
 * and records once it has read through them, when nothing at or below them can land any more: the tail delivers the
 * head's entry only once every lower sequence has resolved.
 */
internal suspend fun EventLog.heads(): Map<Int, Long> =
    (0 until partitions).mapNotNull { partition -> head(partition)?.let { partition to it } }.toMap()

/**
 * Where this log has settled, by partition ([EventLog.frontier]), those still at 0 left out: what a walk or a
 * comparison records before its first instance, without reading the log, so a later run reads only what the log holds
 * after it ([changedSince]). Not the heads: on MongoDB an append in flight may still land below a head (#8429), after
 * the walk passed its instance, and a later run that read after the head would never see it.
 */
internal suspend fun EventLog.frontiers(): Map<Int, Long> =
    (0 until partitions).mapNotNull { partition -> frontier(partition).takeIf { it > 0 }?.let { partition to it } }
        .toMap()

/**
 * The instances of [type] this log holds entries of after [from] up to [to], [heads] read after [from] was recorded:
 * each partition whose head moved past [from] read from the sequence after it (from its first entry when it had none)
 * until the entry at its head, as the tail does not end by itself.
 *
 * The log only grows, and [from] is a point nothing lands at or below any more ([frontiers], or [heads] a run read
 * through), so an instance it holds no entry of after [from] has the history it had then.
 */
internal suspend fun EventLog.changedSince(
    type: AggregateType,
    from: Map<Int, Long>,
    to: Map<Int, Long>,
): Set<AggregateRef> {
    val refs = LinkedHashSet<AggregateRef>()
    for ((partition, head) in to) {
        val after = from[partition]
        if (after != null && after >= head) {
            continue
        }
        tail(partition, after)
            .transformWhile { entry ->
                emit(entry)
                entry.position.sequence < head
            }
            .collect { entry -> entry.stream.ref.takeIf { it.type == type }?.let(refs::add) }
    }
    return refs
}
