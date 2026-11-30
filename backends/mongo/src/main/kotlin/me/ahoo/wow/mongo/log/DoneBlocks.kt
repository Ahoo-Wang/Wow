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

package me.ahoo.wow.mongo.log

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The done blocks a log's tails take out of the counter's list ([MongoSequencer]): a listed block a tail read went
 * through, from before its first sequence (each of its sequences an entry or a final placeholder: a seal's inside a
 * listed block stops the read, so a half-sealed block is never read through, #7597), is done, but its node's next
 * reservation in the partition
 * takes it out in the update it makes anyway. So a tail takes it out only once it has been seen read through for
 * [grace]: by then a live node has reserved again (at load, within a second), and a block still listed is a stopped
 * node's, which leaves by time.
 *
 * Kept in memory, per partition, keyed by the block's node and first sequence: a block is marked by the first read
 * that went through it, and forgotten only once no longer listed (taken out by its node, or by another tail), so a
 * tail of the partition behind another does not restart the other's grace.
 */
internal class DoneBlocks(
    private val grace: Duration = GRACE,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    private data class Key(val partition: Int, val node: String, val from: Long)

    private val seen = ConcurrentHashMap<Key, TimeMark>()

    /**
     * Of [listed], [partition]'s blocks as the counter lists them, those to take out now: wholly after [after], where
     * the read began, and at or below [through], the sequence it went through without a gap, so that the read went
     * through every sequence of it (#7597: a tail that began past a block read none of it); and seen so for [grace].
     */
    fun due(
        partition: Int,
        listed: List<MongoSequencer.OpenBlock>,
        after: Long,
        through: Long,
    ): List<MongoSequencer.OpenBlock> {
        // Forgotten only once no longer listed: another tail of the partition, behind this one, keeps its sighting.
        val keys = listed.associateBy { Key(partition, it.node, it.from) }
        seen.keys.removeIf { it.partition == partition && it !in keys }
        return keys.filter { (_, block) -> block.from > after && block.to <= through }
            .filter { (key, _) -> seen.computeIfAbsent(key) { time.markNow() }.elapsedNow() >= grace }
            .onEach { (key, _) -> seen.remove(key) }
            .values.toList()
    }

    companion object {
        /** How long a tail leaves a done block listed for its node's next reservation. */
        val GRACE: Duration = 30.seconds
    }
}
