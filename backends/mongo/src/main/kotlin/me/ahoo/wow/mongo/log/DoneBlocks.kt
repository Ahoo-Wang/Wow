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
 * The done blocks a log's tails take out of the counter's list ([MongoSequencer]). A listed block a tail's read went
 * through (each of its sequences an entry or a final placeholder) is done, but its node's next reservation in the
 * partition takes it out in the update it makes anyway. So a tail takes it out only once [grace] has passed since a
 * read first went through it: by then a live node has reserved again (at load, within a second), and a block still
 * listed is a stopped node's. And only once a read went through every sequence of it from before its first (#7597),
 * which [due] asks of its caller: a tail that began inside or past a block read none of what lies behind it, where a
 * seal's placeholder may still wait for its block to leave the list ([MongoTailReads.read]).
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
     * Of [listed], [partition]'s blocks as the counter lists them, those to take out now: wholly at or below
     * [through], the sequence a read went through without a gap, for [grace] since a read first did; and read through
     * from before their first sequence ([readThrough], asked only then). One that is not waits another grace.
     */
    fun due(
        partition: Int,
        listed: List<MongoSequencer.OpenBlock>,
        through: Long,
        readThrough: (MongoSequencer.OpenBlock) -> Boolean,
    ): List<MongoSequencer.OpenBlock> {
        // Forgotten only once no longer listed: another tail of the partition, behind this one, keeps its sighting.
        val keys = listed.associateBy { Key(partition, it.node, it.from) }
        seen.keys.removeIf { it.partition == partition && it !in keys }
        val due = ArrayList<MongoSequencer.OpenBlock>()
        for ((key, block) in keys) {
            if (block.to > through || seen.computeIfAbsent(key) { time.markNow() }.elapsedNow() < grace) continue
            if (readThrough(block)) {
                // Taken out: a read that still finds it listed (its pull lost) starts a new grace.
                seen.remove(key)
                due += block
            } else {
                seen[key] = time.markNow()
            }
        }
        return due
    }

    companion object {
        /** How long a tail leaves a done block listed for its node's next reservation. */
        val GRACE: Duration = 30.seconds
    }
}
