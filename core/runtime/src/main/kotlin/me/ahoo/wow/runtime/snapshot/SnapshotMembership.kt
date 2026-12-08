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

package me.ahoo.wow.runtime.snapshot

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.cluster.memberKey
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * This node's membership in its state revision of each snapshotted type, [revisions]: [node], reachable at [address],
 * is a member of the lease group `<group>#snapshot/<aggregate>@<revision>` in [leases] for [ttl] after each heartbeat.
 * A node of another revision reads it ([noneLeft]) before it lowers a table's claim ([SnapshotMaintenance]), so it
 * means that the node is alive: once kept ([keep]), it is heartbeated on a timer of its own, every third of [ttl], until
 * the node leaves ([leave]), whatever its maintenance does meanwhile. A round, and a single store call in it, may take
 * longer than [ttl].
 */
internal class SnapshotMembership(
    private val group: LeaseGroup,
    private val node: String,
    private val revisions: Map<AggregateType, Int>,
    private val leases: LeaseStore,
    private val ttl: Duration,
    private val address: () -> String,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    @Volatile
    private var kept: Job? = null

    /** When the last heartbeat call started: the next runs a third of [ttl] after that mark (#8140). */
    @Volatile
    private var heartbeated: TimeMark? = null

    /**
     * Heartbeats this node's memberships every third of [ttl] counted from the previous call's start in [scope],
     * [name] the loop, until [leave]; called once a node, as it is ready to join. A heartbeat that fails is logged and
     * the next one comes a third of [ttl] after it started, so one failure in a row costs no membership.
     */
    fun keep(scope: CoroutineScope, name: String) {
        val interval = ttl / HEARTBEATS_PER_TTL
        kept = scope.launchLoop(name) {
            val wait = (interval - (heartbeated?.elapsedNow() ?: Duration.ZERO)).coerceAtLeast(Duration.ZERO)
            if (wait.isPositive()) {
                delay(wait)
            }
            try {
                heartbeat()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // A heartbeat that fails is logged; the next one tries again.
                failure: Exception,
            ) {
                logger.warn(failure) { "A heartbeat of $node's snapshot state revision memberships failed; it runs again." }
            }
        }
    }

    /** Keeps this node a member of its revision of each type. */
    suspend fun heartbeat() {
        if (revisions.isEmpty()) {
            return
        }
        val asked = time.markNow()
        try {
            revisions.forEach { (type, revision) ->
                leases.heartbeat(
                    memberGroup(type, revision),
                    node,
                    address(),
                    ttl
                )
            }
        } finally {
            heartbeated = asked
        }
    }

    /** Whether no node of [revision] of [type] is a member any more. */
    suspend fun noneLeft(type: AggregateType, revision: Int): Boolean =
        leases.members(memberGroup(type, revision)).isEmpty()

    /** Ends the heartbeats [keep] runs, the one under way included: the memberships then expire unless [leave] comes. */
    suspend fun endHeartbeats() {
        kept?.cancelAndJoin()
        kept = null
    }

    /**
     * Leaves this node's revision of each type at once, once the heartbeats [keep] runs have ended: none comes after the
     * leave and makes the node a member again.
     */
    suspend fun leave() {
        endHeartbeats()
        revisions.forEach { (type, revision) -> leases.leave(memberGroup(type, revision), node) }
    }

    private fun memberGroup(type: AggregateType, revision: Int): String =
        LeaseGroup.of(group.service, "${group.name}#snapshot/${type.name}@$revision").memberKey

    private companion object {
        /** How many heartbeats a membership's TTL holds: one may fail, and the next keeps it. */
        const val HEARTBEATS_PER_TTL = 3

        /** The maintenance's own: an operator's filter names it. */
        val logger = KotlinLogging.logger(SnapshotMaintenance::class.java.name)
    }
}
