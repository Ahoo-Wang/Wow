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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * This node's membership in the access walks of its context: [node], reachable at [address], is a member of the
 * membership `<context>#access` of its service in [leases] for [ttl] after each heartbeat, serving
 * `<aggregate>@<schema hash>` for its access schema of each type ([schemas]). A node of another schema reads it before
 * it claims a type's walk ([AccessWalking]), so it means that the node is alive: once kept ([keep]), it is heartbeated
 * on a timer of its own, every third of [ttl], until the node stops ([endHeartbeats]), whatever its runs do meanwhile.
 * A run is bounded by the interval, a single store call in it is not.
 *
 * A node that stops leaves its membership to expire, as one that crashed does: it stays a member for two thirds of
 * [ttl] at least, in which every other node looks at the members ([keep]), so each sees one that was up for a moment.
 */
internal class AccessMembership(
    private val group: LeaseGroup,
    private val node: String,
    private val schemas: Map<AggregateType, String>,
    private val leases: LeaseStore,
    private val ttl: Duration,
    private val address: () -> String,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    /** The membership of the nodes of the context, within its service, each serving its schema of each type. */
    private val membership = "${group.name}#access"
    private val served: Set<String> = schemas.mapTo(LinkedHashSet()) { (type, schema) -> servedOf(type, schema) }

    @Volatile
    private var kept: Job? = null

    /** When the last heartbeat call started: the next runs a third of [ttl] after that mark (#8140). */
    @Volatile
    private var heartbeated: TimeMark? = null

    /**
     * Heartbeats this node's membership every third of [ttl] counted from the previous call's start in [scope],
     * [name] the loop, until [endHeartbeats], and then has it [look] at the members, for as long at most; called once a
     * node, as it is ready to join. A heartbeat that fails is logged and the next one comes a third of [ttl] after it
     * started, so one failure in a row costs no membership.
     */
    fun keep(scope: CoroutineScope, name: String, look: suspend () -> Unit) {
        val interval = ttl / HEARTBEATS_PER_TTL
        kept = scope.launchLoop(name) {
            val wait = (interval - (heartbeated?.elapsedNow() ?: Duration.ZERO)).coerceAtLeast(Duration.ZERO)
            if (wait.isPositive()) {
                delay(wait)
            }
            try {
                heartbeat()
                withTimeoutOrNull(interval) { look() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (
                @Suppress("TooGenericExceptionCaught") // A heartbeat that fails is logged; the next one tries again.
                failure: Exception,
            ) {
                logger.warn(failure) { "A heartbeat of $node's access walk membership, or its look, failed; it runs again." }
            }
        }
    }

    /** Ends the heartbeats [keep] runs, the one under way included: the membership then expires. */
    suspend fun endHeartbeats() {
        kept?.cancelAndJoin()
        kept = null
    }

    /** Keeps this node a member of the context's walks, serving its schema of each type. */
    suspend fun heartbeat() {
        if (schemas.isNotEmpty()) {
            val asked = time.markNow()
            try {
                leases.heartbeat(group.service, node, address(), ttl, served, membership)
            } finally {
                heartbeated = asked
            }
        }
    }

    /** Whether a member of the context's walks serves [type] under [schema]. */
    suspend fun has(type: AggregateType, schema: String): Boolean =
        leases.members(group.service, membership).any { servedOf(type, schema) in it.groups }

    /** What the members of the context's walks serve, all of them, read once. */
    suspend fun served(): Set<String> = leases.members(group.service, membership).flatMapTo(HashSet()) { it.groups }

    /** What a member serves for [type] under [schema]: `<aggregate>@<schema hash>`. */
    fun servedOf(type: AggregateType, schema: String): String = "${type.name}@${AccessSchema.hashOf(schema)}"

    private companion object {
        /** How many heartbeats the membership's TTL holds: one may fail, and the next keeps it. */
        const val HEARTBEATS_PER_TTL = 3

        /** The walks' own: an operator's filter names it. */
        val logger = KotlinLogging.logger(AccessWalking::class.java.name)
    }
}
