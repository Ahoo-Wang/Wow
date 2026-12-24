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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogPosition
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
    /**
     * Told when a type's walk read or claimed is another claim than the one before it ([recorded]): what a node kept of
     * the walk it replaces, such as the barrier its writers had passed ([AccessWalkWriters]), is for that one alone.
     */
    private val onClaimed: (AggregateType) -> Unit = {},
    /** How long after its first run this node reads a completed walk again: another node may claim it anew ([unsettled]). */
    private val settling: Duration = Duration.ZERO,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    /** The walk of each type as last read or claimed. */
    private val walked = ConcurrentHashMap<AggregateType, AccessWalk>()

    /** While no walk of a type is recorded: the frontier of a partition read before the last read found none. */
    private val unclaimed = ConcurrentHashMap<Pair<AggregateType, Int>, Long>()

    /** The types this node found without a store, read again after fewer runs each time. */
    private val absent = AbsentTypes()

    /**
     * The types a run or a heartbeat saw a member of another schema serve while this node's schema's walk was recorded,
     * completed or not, or none was known: [pending] stays true from the crossing until the second walk completes, which
     * the first run that sees none left claims over the new heads ([refresh], #7462).
     */
    private val crossed = ConcurrentHashMap<AggregateType, Crossing>()

    /** The [heads] of the walk that was crossed; null when this node knew of none, so it may be any it reads later. */
    private class Crossing(val heads: Map<Int, Long>?)

    /** When this node's first run started; null before it. */
    private var since: TimeMark? = null

    /** Whether this node read each type's walk [settling] after its first run or later. */
    @Volatile
    private var settled = false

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

    /**
     * Whether a walk of [type] may stamp its streams without this node knowing of it, as well as while its own is
     * [pending]: what it remembers of a stream's attributes may then not be what the log holds. So it is until
     * [settling] after its first run: a node that starts once the last node of another schema left reads the walk
     * completed, and one that saw the other schema claims it again at its next run ([reclaim]).
     */
    fun unsettled(type: AggregateType): Boolean = !settled || pending(type)

    /** Updates the cached walk of [type] after advancing or observing a walk claimed elsewhere. */
    fun recorded(type: AggregateType, walk: AccessWalk) {
        val previous = walked.put(type, walk)
        if (previous != walk) {
            if (previous == null || claimedSince(previous, walk)) {
                onClaimed(type)
            }
            onChanged(type)
        }
    }

    /**
     * Whether [walk] is another claim than [previous]: another schema's, or one that starts over. A walk only advances:
     * its cursor and count move on and it completes, so a cursor back at the start, a smaller count or a completed walk
     * not completed any more is a claim made since, whatever its heads: the frontiers it was claimed at may equal the
     * previous claim's while the log moved on above them (#8429).
     */
    private fun claimedSince(previous: AccessWalk, walk: AccessWalk): Boolean =
        previous.schema != walk.schema ||
            previous.completed && !walk.completed ||
            walk.walked < previous.walked ||
            walk.cursor == null && previous.cursor != null

    /**
     * Whether the walk of [type] stamps the stream at [position]: the recorded walk's heads reach it, or no walk is
     * recorded yet, whose claim reads heads that will. A stream it does not reach is the follower's to stamp.
     *
     * The heads are the log's frontiers ([EventLog.frontier]), here and in a claim, not its heads: a stream at or below
     * one committed before it was read, so before the walk began, which then reads it with its aggregate's history. A
     * stream below the head can commit after it on MongoDB (an open block below the head), after the walk has passed its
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
     * Reads the walk of each type, claiming it for this node's schema as the class says. A walk of this node's schema,
     * completed or not, is not final while a member of another schema serves the type: that node may append streams of
     * its schema's attributes. Once a run, or a heartbeat meanwhile ([look]), has seen one, the type stays [pending], and
     * the first run that sees none left claims the walk again over the log's new heads: a walk still under way stops at
     * its next page, since the new one covers all it had left. It rests on a node of this schema that saw the other and
     * still runs then: every node up all the while saw it ([AccessMembership]), and one that starts later reads that
     * claim: until it is [settled], it reads a completed walk too. So a walk under way is not left to complete first,
     * though it starts over each time while nodes of another schema keep coming back, and stays [pending]: until it
     * completed, the crossing would be known to this node alone.
     *
     * A type whose log store fails holds back no other type's claim: the first failure is thrown once all are done.
     */
    suspend fun refresh() {
        val settles = (since ?: time.markNow().also { since = it }).elapsedNow() >= settling
        val failed = LinkedHashMap<AggregateType, Exception>()
        schemas.forEach { (type, schema) ->
            attempt(type, failed) {
                if (ownWalk(type)?.completed != true) {
                    claim(type, schema)
                } else if (unsettled(type)) {
                    walksOf(type)?.walk(type)?.let { recorded(type, it) }
                }
            }
        }
        val mixed = look()
        crossed.filterKeys { it !in mixed && it !in failed }.forEach { (type, crossing) ->
            attempt(type, failed) { reclaim(type, crossing) }
        }
        failed.values.firstOrNull()?.let { throw it }
        if (settles) {
            settled = true
        }
    }

    /** Runs [work] on [type], keeping its failure in [failed]. */
    private suspend fun attempt(
        type: AggregateType,
        failed: MutableMap<AggregateType, Exception>,
        work: suspend () -> Unit,
    ) {
        try {
            work()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (
            @Suppress("TooGenericExceptionCaught") // Thrown once the other types are done ([refresh]).
            failure: Exception,
        ) {
            failed[type] = failure
        }
    }

    /**
     * Marks each type that a member of another schema serves now as crossed, unless the walk last read is another
     * schema's, whose claim waits for its nodes; returns the types so served. A run does it ([refresh]), and each
     * heartbeat of the membership ([AccessMembership.keep]), so that a node that came and went while one run took long is
     * seen all the same.
     */
    suspend fun look(): Set<AggregateType> {
        // Read before the members: a walk claimed since was claimed once the last member of another schema was gone.
        val walks = walks()
        val served = if (schemas.isEmpty()) emptySet() else membership.served()
        val mixed = schemas.filter { (type, schema) ->
            served.any { it.startsWith("${type.name}@") && it != membership.servedOf(type, schema) }
        }
        mixed.forEach { (type, schema) ->
            val walk = walks[type]
            if ((walk == null || walk.schema == schema) && crossed.put(type, Crossing(walk?.heads)) == null) {
                onChanged(type)
            }
        }
        return mixed.keys
    }

    /**
     * Claims the walk of [type] again over the log's heads when the one this run read is still the one [crossing] is of;
     * another was claimed since, by another node that saw the crossing, and is taken as it is. The crossing goes once
     * the store took the claim, so a failure leaves the type [pending] and the next run claims. Nodes that find the same
     * heads, no stream being appended since, or that knew no walk, each claim it once, within a run of one another.
     * A type still without a store was not crossed: no node of another schema is left to append to one.
     */
    private suspend fun reclaim(type: AggregateType, crossing: Crossing) {
        val walk = ownWalk(type)
        if (walk == null) {
            if (!checkNotNull(walksOf(type)).holds(type)) {
                crossed.remove(type, crossing)
            }
            return
        }
        if (crossing.heads == null || crossing.heads == walk.heads) {
            record(type, checkNotNull(walksOf(type)), walk.schema, expected = walk.schema)
        }
        crossed.remove(type, crossing)
    }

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
     * when the log is empty, every head read after the frontiers null. Frontiers at 0 alone do not say so: a log whose
     * first sequences are still in flight holds streams above them.
     */
    private suspend fun record(type: AggregateType, walks: AccessWalks, schema: String, expected: String?) {
        val log = checkNotNull(logOf(type))
        val heads = frontiersOf(log)
        val empty = log.heads(heads.keys).values.all { it == null }
        val walk = AccessWalk(schema, heads, completed = empty)
        if (!walks.claim(type, walk, expected)) {
            walks.walk(type)?.let { recorded(type, it) }
            return
        }
        // The walk before it may read the same, claimed at the same frontiers and not a page on.
        onClaimed(type)
        recorded(type, walk)
        logger.info { "The access walk of $type is claimed for the schema [$schema], up to the frontiers $heads." }
    }

    /**
     * The frontier of each partition of [log], once a claim: a few round trips each on MongoDB, so at most
     * [FRONTIER_READS] at once rather than one after another.
     */
    private suspend fun frontiersOf(log: EventLog): Map<Int, Long> = coroutineScope {
        val permits = Semaphore(FRONTIER_READS)
        (0 until log.partitions).map { partition ->
            async { permits.withPermit { partition to log.frontier(partition) } }
        }.awaitAll().toMap()
    }

    private fun walksOf(type: AggregateType): AccessWalks? = logOf(type) as? AccessWalks

    private companion object {
        /** The walks' own: an operator's filter names it. */
        val logger = KotlinLogging.logger(AccessWalking::class.java.name)

        /** The partitions' frontiers a claim reads at once. */
        const val FRONTIER_READS = 8
    }
}
