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
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogPosition
import java.util.concurrent.ConcurrentHashMap

/**
 * The walk claims of an [AccessWalking]: tracks each type's recorded walk, claims new walks for this node's [schemas]
 * once no member of another schema remains ([membership]), tracks absent stores ([AbsentTypes]), and answers whether a
 * stream's [LogPosition] is covered by a walk's heads ([covers]).
 */
internal class AccessWalkClaims(
    private val schemas: Map<AggregateType, String>,
    private val logOf: (AggregateType) -> EventLog?,
    private val membership: AccessMembership,
    private val onChanged: (AggregateType) -> Unit = {},
) {
    /** The walk of each type as last read or claimed. */
    private val walked = ConcurrentHashMap<AggregateType, AccessWalk>()

    /** While no walk of a type is recorded: the frontier of a partition read before the last read found none. */
    private val unclaimed = ConcurrentHashMap<Pair<AggregateType, Int>, Long>()

    /** The types this node found without a store, read again after fewer runs each time. */
    private val absent = AbsentTypes()

    /**
     * The types whose walk of this node's schema (completed or in-flight, walked or not) a run saw a member of another
     * schema serve, mapped to that walk's heads: [pending] stays true from the crossing until the second walk completes,
     * and the first run that sees none left and the crossed walk completed re-claims the walk over the new heads
     * ([refresh], #7462).
     */
    private val crossed = ConcurrentHashMap<AggregateType, Map<Int, Long>>()

    /** The walk of each type, as this node last read or claimed it. */
    fun walks(): Map<AggregateType, AccessWalk> = walked.toMap()

    /**
     * The walk of [type] of this node's access schema, as this node last read or claimed it; null while the log records
     * none, or another schema's, which stays while a node of that schema is left ([claim]): a rolling deployment's that
     * changes the schema, completed or not, says nothing of this node's, which has not started.
     */
    fun ownWalk(type: AggregateType): AccessWalk? = walked[type]?.takeIf { it.schema == schemas[type] }

    /**
     * Whether the walk of [type] of this node's access schema is still to complete ([ownWalk]): claimed and not
     * completed, not started while the log records another schema's, or crossed by another schema until the second walk
     * completes.
     */
    fun pending(type: AggregateType): Boolean = ownWalk(type)?.completed != true || crossed.containsKey(type)

    /** Updates the cached walk of [type] after advancing or observing a walk claimed elsewhere. */
    fun recorded(type: AggregateType, walk: AccessWalk) {
        if (walked.put(type, walk) != walk) {
            onChanged(type)
        }
    }

    /**
     * Whether the walk of [type] stamps the stream at [position]: the recorded walk's heads reach it, or no walk is
     * recorded yet, whose claim reads heads that will. A stream it does not reach is the follower's to stamp.
     *
     * The heads are the log's frontiers ([EventLog.frontier]), here and in a claim, not its heads: a stream at or below
     * one committed before it was read, so before the walk began, which then reads it with its aggregate's history. A
     * stream below the head can commit after it on MongoDB (another node's open block), after the walk has passed its
     * aggregate: the follower stamps it (#8429).
     */
    suspend fun covers(type: AggregateType, position: LogPosition?): Boolean {
        val walks = walksOf(type) ?: return false
        position ?: return false
        walked[type]?.let { return position.sequence <= (it.heads[position.partition] ?: 0) }
        val key = type to position.partition
        if (position.sequence <= (unclaimed[key] ?: 0)) {
            return true
        }
        // The frontier first: a claim after the read of no walk reads the frontiers after it.
        val frontier = logOf(type)?.frontier(position.partition) ?: 0
        val walk = walks.walk(type)
        if (walk != null) {
            recorded(type, walk)
            return position.sequence <= (walk.heads[position.partition] ?: 0)
        }
        unclaimed[key] = frontier
        return position.sequence <= frontier
    }

    /**
     * Reads the walk of each type, claiming it for this node's schema as the class says. Any walk of this node's schema
     * (completed or in-flight, walked or not) is not final while a member of another schema serves the type: that node
     * may append streams of its schema's attributes. Once a run has seen one, the type stays [pending] and the first
     * run that sees none left once the crossed walk has completed re-claims the walk over the log's new heads. It rests
     * on a node of this schema that saw the other and is still up once it is gone, which a rolling deployment gives.
     */
    suspend fun refresh() {
        var served: Set<String>? = null

        // Whether a member of the walks serves a type under another schema: the members read once a run, if at all.
        suspend fun mixed(type: AggregateType, schema: String): Boolean {
            val groups = served ?: membership.served().also { served = it }
            return groups.any { it.startsWith("${type.name}@") && it != membership.servedOf(type, schema) }
        }
        schemas.forEach { (type, schema) ->
            var walk = walked[type]
            if (walk == null || walk.schema != schema || !walk.completed) {
                claim(type, schema)
                walk = walked[type]
            }
            if (walk == null || walk.schema != schema) {
                return@forEach
            }
            when {
                mixed(type, schema) -> markCrossed(type, walk.heads)
                walk.completed -> crossed[type]?.let { crossedHeads ->
                    reclaim(type, schema, crossedHeads)
                }
            }
        }
    }

    private fun markCrossed(type: AggregateType, heads: Map<Int, Long>) {
        if (crossed.putIfAbsent(type, heads) == null) {
            onChanged(type)
        }
    }

    /**
     * Claims the walk of [type] for [schema] again over the log's heads, while the log still records [schema]'s walk
     * completed at [crossedHeads]; else adopts the one recorded, which another node of [schema] claimed again already.
     * Removes [type] from [crossed] only after the store call succeeds, so a transient failure stays [pending] and
     * retries on the next run. If zero appends occurred between the first and second walks and a second node checks
     * after the second walk already completed, it may claim at most one bounded extra walk before clearing [crossed].
     */
    private suspend fun reclaim(type: AggregateType, schema: String, crossedHeads: Map<Int, Long>) {
        val walks = checkNotNull(walksOf(type))
        val recorded = walks.walk(type)
        if (recorded != null && recorded.matchesCrossed(schema, crossedHeads)) {
            record(type, walks, schema, expected = schema)
        } else {
            recorded?.let { recorded(type, it) }
        }
        crossed.remove(type, crossedHeads)
    }

    /** Whether this walk is [schema]'s, completed at [crossedHeads]. */
    private fun AccessWalk.matchesCrossed(schema: String, crossedHeads: Map<Int, Long>): Boolean =
        this.schema == schema && completed && heads == crossedHeads

    /** Reads the walk of [type], claiming it for [schema] as the class says. */
    private suspend fun claim(type: AggregateType, schema: String) {
        val walks = checkNotNull(walksOf(type))
        // A type without a store of its history has nothing to walk, and its store is its first append's to create:
        // the first run due after it claims the walk, with heads that reach it, unless the creation recorded it.
        if (!absent.due(type)) {
            return
        }
        if (!walks.holds(type)) {
            absent.absent(type)
            return
        }
        absent.found(type)
        val recorded = walks.walk(type)
        // Another schema's walk stays while a node of it is left.
        if (recorded != null && (recorded.schema == schema || membership.has(type, recorded.schema))) {
            recorded(type, recorded)
            return
        }
        record(type, walks, schema, recorded?.schema)
    }

    /**
     * Claims the walk of [type] for [schema] in place of [expected]'s, up to the log's frontiers ([covers]): completed
     * when empty.
     */
    private suspend fun record(type: AggregateType, walks: AccessWalks, schema: String, expected: String?) {
        val heads = headsOf(type)
        val walk = AccessWalk(schema, heads, completed = heads.values.all { it == 0L })
        if (!walks.claim(type, walk, expected)) {
            walks.walk(type)?.let { recorded(type, it) }
            return
        }
        recorded(type, walk)
        logger.info { "The access walk of $type is claimed for the schema [$schema], up to the heads $heads." }
    }

    /** The frontier of each partition of [type]'s log: a round trip each, once a claim. */
    private suspend fun headsOf(type: AggregateType): Map<Int, Long> {
        val log = checkNotNull(logOf(type))
        return (0 until log.partitions).associateWith { log.frontier(it) }
    }

    private fun walksOf(type: AggregateType): AccessWalks? = logOf(type) as? AccessWalks

    private companion object {
        /** The walks' own: an operator's filter names it. */
        val logger = KotlinLogging.logger(AccessWalking::class.java.name)
    }
}
