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

package me.ahoo.wow.runtime.access

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.spi.access.AccessWalk
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The writer-subscription barrier of [AccessWalking]: a walk of a type does not stamp until every subscription that
 * writes the type's history from log entries (`wow.access` and each stamping target Sink registered via
 * [AccessWalking.target]) has saved a checkpoint at or past `walk.heads` in every non-empty partition of the type's
 * log group (#7473). Ordering by checkpoint ensures no buffered or late entry at or before `walk.heads` can stamp older
 * attributes back over walked history at the same version. A checkpoint passes what a parking holds back: its retry
 * stamps the history once more after it handled those entries, a Sink's in its own store ([AccessWalking.stampRetried]).
 * The Sinks are the ones of the node that walks: every node runs the same ones while a walk runs, as the operations
 * pages ask.
 *
 * The walk's heads are the log's frontiers when it was claimed ([AccessWalkClaims.covers]), which lie below its heads
 * while a lower sequence may still commit (MongoDB, #8429). A stream committed between them before the claim is in the
 * walk's history reads all the same, so the writers must have passed it too: the barrier is the log's heads, read at
 * this node's first check of the walk, and never below the walk's own. A stream that commits below those heads after
 * the read is passed by a writer only once its tail delivered it, so it is in the writer's store before the walk
 * stamps it.
 *
 * While any writer is behind, [ready] returns false (keeping the walk unfinished and `wow.access.walk.pending` at 1)
 * and logs once per lagging writer set; once all writers pass `walk.heads`, it caches those heads for the type and logs
 * once that the walk resumes.
 *
 * A stream that an earlier access schema commits past the barrier is in the walk's history reads too, and a Sink may
 * hold it unwritten: the walk stamps an aggregate through what the barrier holds alone ([passed], [AccessRestamps]), and
 * `wow.access` catches up on the stream at its own entry, which is past the walk's heads.
 */
internal class AccessWalkWriters(
    private val progressOf: (AggregateType) -> LogProgress?,
) {
    /** The subscription names of the stamping target Sinks registered per type. */
    private val targets = ConcurrentHashMap<AggregateType, CopyOnWriteArrayList<String>>()

    /** The `(epoch, heads)` every writer of a type has already passed, so subsequent pages do not re-read checkpoints. */
    private val confirmed = ConcurrentHashMap<AggregateType, Pair<Int, Map<Int, Long>>>()

    /** The heads each type's writers must pass for the walk it was read for ([required]), keyed by `(epoch, heads)`. */
    private val barriers = ConcurrentHashMap<AggregateType, Pair<Pair<Int, Map<Int, Long>>, Map<Int, Long>>>()

    /** The lagging writer subscription names last logged for a type; cleared once every writer passes. */
    private val waiting = ConcurrentHashMap<AggregateType, List<String>>()

    /** Registers [subscription], a stamping target Sink's subscription for [type], as a writer a walk waits for. */
    fun register(type: AggregateType, subscription: String) {
        val list = targets.computeIfAbsent(type) { CopyOnWriteArrayList() }
        if (subscription !in list) {
            list += subscription
            confirmed.remove(type)
        }
    }

    /**
     * Whether every writer subscription of [type] has checkpointed at or past the barrier of [walk] ([required]) in each
     * partition where it is above 0; true immediately when no [LogProgress] is wired (hand-wired tests without
     * checkpoints) or the barrier is 0 in every partition (an empty log). Not when the walk's heads alone are 0: they
     * are frontiers, at 0 while a first sequence is in flight with streams committed above it (#8429).
     */
    suspend fun ready(type: AggregateType, walk: AccessWalk): Boolean {
        val progress = progressOf(type) ?: return true
        val key = walk.epoch to walk.heads
        if (confirmed[type] == key) {
            return true
        }
        val required = required(type, walk, progress)
        if (required.isEmpty()) {
            return true
        }
        val writers = buildList {
            add(AccessStamping.NAME)
            targets[type]?.let(::addAll)
        }
        val lagging = laggingOf(progress, writers, required)
        if (lagging.isEmpty()) {
            confirmed[type] = key
            if (waiting.remove(type) != null) {
                logger.info { "The access walk of $type resumes: every writer subscription passed its heads." }
            }
            return true
        }
        val laggingNames = lagging.map { it.first }
        if (waiting.put(type, laggingNames) != laggingNames) {
            val detail = lagging.joinToString(", ") { it.second }
            logger.warn {
                "The access walk of $type waits for writer subscriptions to pass its heads: $detail."
            }
        }
        return false
    }

    /**
     * What every target Sink of [type] holds, for [walk] to stamp: the barrier [ready] confirmed for its claim, nothing
     * while it confirmed none; null when [type] has no target with a subscription, or no checkpoints are at hand.
     */
    fun passed(type: AggregateType, walk: AccessWalk): PassedPositions? {
        if (targets[type].isNullOrEmpty() || progressOf(type) == null) return null
        val key = walk.epoch to walk.heads
        val barrier = barriers[type]?.takeIf { it.first == key && confirmed[type] == key }
        return PassedPositions(barrier?.second.orEmpty())
    }

    /**
     * The barrier of [walk]: in each partition the log's head read at the first check of this walk, or the walk's head
     * when that is higher, the partitions at 0 left out. Read once a walk, so that writers following a busy log are not
     * held behind a head that moves on.
     */
    private suspend fun required(type: AggregateType, walk: AccessWalk, progress: LogProgress): Map<Int, Long> {
        val key = walk.epoch to walk.heads
        barriers[type]?.takeIf { it.first == key }?.let { return it.second }
        val heads = progress.log.heads(walk.heads.keys)
        val required = walk.heads.mapValues { (partition, head) -> maxOf(head, heads[partition] ?: 0L) }
            .filterValues { it > 0L }
        barriers[type] = key to required
        return required
    }

    private suspend fun laggingOf(
        progress: LogProgress,
        writers: List<String>,
        required: Map<Int, Long>,
    ): List<Pair<String, String>> {
        val partitions = required.entries.sortedBy { it.key }
        return writers.mapNotNull { subscription ->
            val saved = progress.checkpoints.list(progress.checkpointGroup, subscription)
                .associate { it.partition to it.position }
            val behind = partitions.mapNotNull { (partition, head) ->
                val at = saved[partition] ?: 0L
                if (at < head) "p$partition=$at/$head" else null
            }
            if (behind.isEmpty()) null else subscription to "$subscription (${behind.joinToString(", ")})"
        }
    }

    private companion object {
        /** The walks' own: an operator's filter names it. */
        val logger = KotlinLogging.logger(AccessWalking::class.java.name)
    }
}
