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
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalks
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.Member
import java.util.concurrent.ConcurrentHashMap

/**
 * The epoch-fenced walk claims of an [AccessWalking]: tracks each type's recorded walk, claims new walks via
 * whole-record CAS ([AccessWalks.replace]) once no member of the recorded schema remains ([membership]), learns
 * claim epochs into [epochs], tracks absent stores ([AbsentTypes]), and answers whether a stream's [LogPosition] is
 * covered by a walk's heads ([covers]).
 */
internal class AccessWalkClaims(
    private val schemas: Map<AggregateType, String>,
    private val logOf: (AggregateType) -> EventLog?,
    private val membership: ModelMembership,
    private val epochs: ClaimEpochs<AggregateType>,
    /** Whether this node has nothing left to stamp in a type's walk, though it is not completed ([PartialScan.done]). */
    private val scanDone: (AggregateType, AccessWalk) -> Boolean = { _, _ -> false },
) {
    /** The walk of each type as last read or claimed. */
    private val walked = ConcurrentHashMap<AggregateType, AccessWalk>()

    /** While no walk of a type is recorded: the frontier of a partition read before the last read found none. */
    private val unclaimed = ConcurrentHashMap<Pair<AggregateType, Int>, Long>()

    /** The types this node found without a store, read again after fewer runs each time. */
    private val absent = AbsentTypes()

    /** The types whose in-flight walk this node already reclaimed once, so flapping foreign nodes cannot livelock it. */
    private val restarted = HashSet<AggregateType>()

    /** Types seen with a live foreign access schema before their store existed. */
    private val crossedBeforeStore = HashSet<AggregateType>()

    /** Types seen with a live foreign access schema whose `crossings` bump failed (store down); retried on reclaim. */
    private val crossedLocally = HashSet<AggregateType>()

    /** Last epoch warned about a foreign schema serving alongside this node's own walk. */
    private val warned = ConcurrentHashMap<AggregateType, Int>()

    /** The walk of each type, as this node last read or claimed it. */
    fun walks(): Map<AggregateType, AccessWalk> = HashMap(walked)

    /** The walk of [type] of this node's access schema, as this node last read or claimed it; null otherwise. */
    fun ownWalk(type: AggregateType): AccessWalk? = walked[type]?.takeIf { it.schema == schemas[type] }

    /**
     * Whether the walk of [type] of this node's access schema is still to complete cleanly: unclaimed, another schema's,
     * not completed, or crossed by another schema (`crossings > 0`).
     */
    fun pending(type: AggregateType): Boolean = ownWalk(type)?.let { !it.completed || it.crossings > 0 } ?: true

    /** Updates the cached walk of [type] and advances [epochs] monotonically. */
    fun recorded(type: AggregateType, walk: AccessWalk) {
        walked[type] = walk
        epochs.learn(type, walk.epoch, own = walk.schema == schemas[type])
    }

    /** Linearizably reads [type]'s walk from its store, updating the cache and [epochs]. */
    suspend fun readWalk(type: AggregateType): AccessWalk? =
        walksOf(type)?.walk(type)?.also { recorded(type, it) }

    /**
     * Bumps `crossings` once on every existing foreign-schema walk at node startup (after entering [membership], before
     * admitting commands) so any in-flight completion CAS fails atomically, and learns initial claim epochs.
     */
    suspend fun bumpForeign(throwOnFailure: Boolean = false) {
        schemas.forEach { (type, schema) ->
            try {
                val walks = walksOf(type) ?: return@forEach
                if (!walks.holds(type)) return@forEach
                repeat(CAS_ATTEMPTS) {
                    val current = walks.walk(type) ?: return@forEach
                    recorded(type, current)
                    if (current.schema == schema) return@forEach
                    val next = current.joined()
                    if (walks.replace(type, current, next)) {
                        recorded(type, next)
                        return@forEach
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // Best-effort startup bump; required on re-entry.
                failure: Exception,
            ) {
                if (throwOnFailure) throw failure
                logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                    "Could not check foreign access walk of $type on startup " +
                        "(${FailureReasons.DEFAULT.reasonOf(failure)}); maintenance retries."
                }
            }
        }
    }

    /**
     * Idempotently marks a foreign-schema [walk] crossed when `walk.crossings == 0` so steady-state rolling deploys do
     * not cause repeated CAS writes on the control record.
     */
    suspend fun markCrossed(type: AggregateType, walk: AccessWalk) {
        val schema = schemas[type] ?: return
        val walks = walksOf(type) ?: return
        var current: AccessWalk = walk
        repeat(CAS_ATTEMPTS) {
            if (current.schema == schema || current.crossings > 0) return
            val next = current.joined()
            if (walks.replace(type, current, next)) {
                recorded(type, next)
                return
            }
            current = walks.walk(type) ?: return
            recorded(type, current)
        }
    }

    /**
     * Whether the walk of [type] stamps the stream at [position]: the recorded walk's heads reach it, or no walk is
     * recorded yet, whose claim reads heads that will.
     */
    suspend fun covers(type: AggregateType, position: LogPosition?): Boolean {
        val walks = walksOf(type) ?: return false
        position ?: return false
        walked[type]?.let { return position.sequence <= (it.heads[position.partition] ?: 0L) }
        val key = type to position.partition
        if (position.sequence <= (unclaimed[key] ?: 0L)) {
            return true
        }
        val frontier = logOf(type)?.frontier(position.partition) ?: 0L
        val walk = walks.walk(type)
        if (walk != null) {
            recorded(type, walk)
            return position.sequence <= (walk.heads[position.partition] ?: 0L)
        }
        unclaimed[key] = frontier
        return position.sequence <= frontier
    }

    /** Reads each type's walk, claiming or bumping crossings as [membership] says; returns what failed, by type. */
    suspend fun refresh(): WalkFailures {
        val failures = WalkFailures()
        val members = if (schemas.isEmpty()) emptyList() else membership.members()
        schemas.forEach { (type, schema) ->
            failures.attempt(type) { refreshType(type, schema, members) }
        }
        return failures
    }

    private suspend fun refreshType(type: AggregateType, schema: String, members: List<Member>) {
        val walks = checkNotNull(walksOf(type))
        val foreignAlive = membership.foreignAccess(type, members)
        if (!absent.due(type)) {
            if (foreignAlive && walked[type] == null) {
                crossedBeforeStore += type
            } else if (!foreignAlive && type in crossedBeforeStore && !walks.holds(type)) {
                crossedBeforeStore -= type
            }
            return
        }
        if (!walks.holds(type)) {
            absent.absent(type)
            if (foreignAlive) crossedBeforeStore += type else crossedBeforeStore -= type
            return
        }
        absent.found(type)
        val crossedEarlier = crossedBeforeStore.remove(type)
        val current = walks.walk(type)
        if (current == null) {
            claimFirst(type, walks, schema, members)
            return
        }
        recorded(type, current)
        if (current.schema == schema) {
            maintainOwn(type, walks, current, members, crossedEarlier)
        } else {
            maintainForeign(type, walks, schema, current, members)
        }
    }

    private suspend fun maintainOwn(
        type: AggregateType,
        walks: AccessWalks,
        current: AccessWalk,
        members: List<Member>,
        crossedEarlier: Boolean,
    ) {
        if (current.crossings > 0) {
            crossedLocally -= type
        }
        if (membership.foreignAccess(type, members)) {
            if (warned.put(type, current.epoch) != current.epoch) {
                logger.warn {
                    "A node of another access schema serves $type, whose walk is recorded for this node's " +
                        "[${current.schema}]. Only nodes of one of the two are to stay: $PAGE"
                }
            }
            if (current.crossings == 0) {
                crossedLocally += type
                bumpOnce(type, walks, current)
            }
            return
        }
        // A walk this node scanned to its end went as far here as a completed one: claiming it again undoes no progress.
        val ended = current.completed || scanDone(type, current)
        if (current.crossings > 0 || crossedEarlier || type in crossedLocally) {
            if (!ended && type in restarted) {
                return
            }
            if (claimOver(type, walks, current.schema, current)) {
                crossedLocally -= type
                if (ended) restarted -= type else restarted += type
            }
        } else if (ended) {
            restarted -= type
        }
    }

    private suspend fun maintainForeign(
        type: AggregateType,
        walks: AccessWalks,
        schema: String,
        current: AccessWalk,
        members: List<Member>,
    ) {
        if (!membership.servesAccess(type, current.schema, members)) {
            claimOver(type, walks, schema, current)
        } else if (current.crossings == 0) {
            bumpOnce(type, walks, current)
        }
    }

    private suspend fun bumpOnce(type: AggregateType, walks: AccessWalks, current: AccessWalk) {
        val next = current.joined()
        if (walks.replace(type, current, next)) {
            crossedLocally -= type
            recorded(type, next)
        } else {
            walks.walk(type)?.let {
                if (it.crossings > 0) crossedLocally -= type
                recorded(type, it)
            }
        }
    }

    private suspend fun claimFirst(type: AggregateType, walks: AccessWalks, schema: String, members: List<Member>) {
        val log = checkNotNull(logOf(type))
        val heads = frontiersOf(log)
        val empty = log.heads(heads.keys).values.all { it == null }
        val base = AccessWalk.first(schema, heads, completed = empty)
        val walk = if (membership.foreignAccess(type, members)) base.joined() else base
        if (walks.replace(type, null, walk)) {
            recorded(type, walk)
            logger.info {
                "The access walk of $type is claimed for the schema [$schema] at epoch ${walk.epoch}, " +
                    "up to the frontiers $heads."
            }
        } else {
            walks.walk(type)?.let { recorded(type, it) }
        }
    }

    private suspend fun claimOver(
        type: AggregateType,
        walks: AccessWalks,
        schema: String,
        before: AccessWalk,
    ): Boolean {
        val log = checkNotNull(logOf(type))
        val heads = frontiersOf(log)
        val empty = log.heads(heads.keys).values.all { it == null }
        val walk = before.claimed(schema, heads, completed = empty)
        if (walks.replace(type, before, walk)) {
            recorded(type, walk)
            logger.info {
                "The access walk of $type is claimed for the schema [$schema] at epoch ${walk.epoch}, " +
                    "up to the frontiers $heads."
            }
            return true
        }
        walks.walk(type)?.let { recorded(type, it) }
        return false
    }

    private suspend fun frontiersOf(log: EventLog): Map<Int, Long> = coroutineScope {
        val permits = Semaphore(FRONTIER_READS)
        (0 until log.partitions).map { partition ->
            async { permits.withPermit { partition to log.frontier(partition) } }
        }.awaitAll().toMap()
    }

    private fun walksOf(type: AggregateType): AccessWalks? = logOf(type)?.accessWalks

    private companion object {
        val logger = KotlinLogging.logger(AccessWalking::class.java.name)
        const val PAGE = "https://wow.ahoo.me/operate/replay#access-attributes"
        const val FRONTIER_READS = 8
        const val CAS_ATTEMPTS = 64
    }
}
