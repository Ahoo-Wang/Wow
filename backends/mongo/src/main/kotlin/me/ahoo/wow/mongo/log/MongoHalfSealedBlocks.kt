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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.mongo.log.MongoMissingSequences.Companion.LOST_CONFIRMED
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The done blocks a tail of a log began to seal and stopped half done, every tail being past them now (#7650): what
 * [MongoTailReads] asks to finish the seal of one, before it takes the block off the counter's list. It honors what
 * [MongoMissingSequences] honors at a sequence a tail waits at: a collection the registry does not list, `ddl: none`,
 * and an entry the log lost in the block ([lostEntries], #11581). One per log, its tails sharing what it said.
 */
internal class MongoHalfSealedBlocks(
    private val context: String,
    private val collections: MongoLogCollections,
    private val placeholders: MongoLogPlaceholders,
    private val lostEntries: MongoLostEntries,
) {
    /** When this log last said of each block, and for which cause, that its seal is not finished. */
    private val said = ConcurrentHashMap<String, TimeMark>()

    /** How many looks in a row have shown that the log lost an entry in each block ([lost]). */
    private val lostLooks = ConcurrentHashMap<String, Int>()

    /**
     * Finishes the seal of [block] across all collections it names. True only when every collection holds every
     * sequence of [block] with majority acknowledgement, so the caller may safely take it off the counter's list.
     */
    fun finish(partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        if (!block.collections.all(collections::lists)) {
            return false
        }
        val refusal = collections.sealRefusal(block.collections)
        if (refusal != null) {
            if (says("ddl", partition, block)) {
                logger.warn {
                    "Cannot finish half-sealed block ${block.from}..${block.to} of node ${block.node} on partition " +
                        "$partition of $context under ddl none; it stays listed until it can be sealed. $refusal"
                }
            }
            return false
        }
        return !lost(partition, block) && placeholders.sealCollections(partition, block)
    }

    /**
     * Whether the log lost a committed entry in [block] ([MongoLostEntries.provenIn]), so that its seal is not
     * finished. One look that shows it keeps the block; the next one that does, a grace later, tells the operator, as
     * a tail that waits does ([LOST_CONFIRMED]): right after a failover one read may be served an older commit point
     * than the read before it. A failed look is thrown and counts neither way.
     */
    private fun lost(partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        val key = keyOf(partition, block)
        if (!lostEntries.provenIn(partition, block)) {
            lostLooks.remove(key)
            return false
        }
        val looks = lostLooks.merge(key, 1) { before, one -> before + one } ?: 1
        if (looks >= LOST_CONFIRMED && says("lost", partition, block)) {
            logger.error { "Cannot finish a seal begun: ${MongoLostEntries.lossOf(context, partition, block)}" }
        }
        return true
    }

    /** Whether to say now that [block] is not sealed for [cause]: at the first time, then each [UNLISTED_REPEAT]. */
    private fun says(cause: String, partition: Int, block: MongoSequencer.OpenBlock): Boolean {
        val key = "$cause:${keyOf(partition, block)}"
        if (said[key]?.let { it.elapsedNow() < UNLISTED_REPEAT } == true) return false
        said[key] = TimeSource.Monotonic.markNow()
        return true
    }

    private fun keyOf(partition: Int, block: MongoSequencer.OpenBlock): String =
        "$partition:${block.node}:${block.from}"
}

// The log's category, which the tail's lines keep.
private val logger = KotlinLogging.logger(MongoEventLog::class.java.name)
