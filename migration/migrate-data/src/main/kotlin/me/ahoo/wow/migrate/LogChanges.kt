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
 * Where this log has settled, by partition ([EventLog.frontier]), those still at 0 left out: what a walk records
 * before its first instance, so a later run reads only what the log holds after it ([changedSince]). Not the heads: on
 * MongoDB an append in flight may still land below a head (#8429), and a later run that read after the head would
 * never see it.
 */
internal suspend fun EventLog.frontiers(): Map<Int, Long> =
    (0 until partitions).mapNotNull { partition -> frontier(partition).takeIf { it > 0 }?.let { partition to it } }
        .toMap()

/**
 * The instances of [type] this log holds entries of after [from] up to [to], two [frontiers] read in that order: each
 * partition whose frontier moved read from the sequence after its old one (from its first entry when it had none)
 * until the first entry at or past its new one, as the tail does not end by itself; the head's entry is one.
 *
 * The log only grows, and nothing lands at or below a frontier after it was read, so an instance it holds no entry of
 * after [from] has the history it had then.
 */
internal suspend fun EventLog.changedSince(
    type: AggregateType,
    from: Map<Int, Long>,
    to: Map<Int, Long>,
): Set<AggregateRef> {
    val refs = LinkedHashSet<AggregateRef>()
    for ((partition, frontier) in to) {
        val after = from[partition]
        if (after != null && after >= frontier) {
            continue
        }
        tail(partition, after)
            .transformWhile { entry ->
                emit(entry)
                entry.position.sequence < frontier
            }
            .collect { entry -> entry.stream.ref.takeIf { it.type == type }?.let(refs::add) }
    }
    return refs
}
