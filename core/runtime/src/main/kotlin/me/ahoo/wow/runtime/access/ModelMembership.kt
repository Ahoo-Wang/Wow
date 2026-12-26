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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Unified per-context model membership in [leases] (`<context>#model`), advertising
 * `<aggregate>@<stateRevision>/<accessSchemaHash>` for every aggregate model this node serves and any extra tags (such
 * as `snapshot:<aggregate>/<store>/<0|1>` for active snapshot writers) with one O(1) heartbeat per context.
 *
 * [held] becomes `false` once two thirds of [ttl] have elapsed since the start of the last successful heartbeat (or
 * before entering / after leaving), gating snapshot saves, non-loop rewrites, and [ClaimEpochs].
 */
@InternalWowApi
class ModelMembership(
    private val group: LeaseGroup,
    private val node: String,
    models: Collection<AggregateModel<*>>,
    private val leases: LeaseStore,
    private val ttl: Duration,
    private val address: () -> String = { node },
    private val time: TimeSource = TimeSource.Monotonic,
    extra: Set<String> = emptySet(),
) {
    /** The membership name of this context's served models within the service. */
    val membership: String = "${group.name}#model"

    private val own: Map<AggregateType, String> = models.associate { model ->
        model.type to groupOf(model.type, model.stateRevision, AccessSchema.of(model))
    }
    private val accessSuffix: Map<AggregateType, String> = models.associate { model ->
        model.type to "/${AccessSchema.hashOf(AccessSchema.of(model))}"
    }
    private val served: Set<String> = buildSet(own.size + extra.size) {
        addAll(own.values)
        addAll(extra)
    }

    @Volatile
    private var kept: Job? = null

    @Volatile
    private var lastHeartbeatStart: TimeMark? = null

    @Volatile
    private var lastHeartbeatSucceeded: TimeMark? = null

    @Volatile
    private var left: Boolean = false

    @Volatile
    private var entered: Boolean = false

    @Volatile
    private var onReenter: (suspend () -> Unit)? = null

    /** Whether this membership has completed at least one successful heartbeat. */
    internal val hasEntered: Boolean get() = entered

    /** Registers [action] to run after a heartbeat recovers from a lapse, before [held] returns `true` again. */
    internal fun onReenter(action: suspend () -> Unit) {
        onReenter = action
    }

    /**
     * Whether this node's model membership is live: false before the first successful heartbeat, after [leave], or once
     * two thirds of [ttl] have elapsed without a successful heartbeat.
     */
    val held: Boolean
        get() {
            if (left) return false
            if (served.isEmpty()) return true
            val succeeded = lastHeartbeatSucceeded ?: return false
            return succeeded.elapsedNow() < ttl * HELD_NUMERATOR / HELD_DENOMINATOR
        }

    /** Sends one heartbeat synchronously and keeps it running in [scope] every third of [ttl] until [leave]. */
    suspend fun enter(scope: CoroutineScope) {
        left = false
        heartbeat()
        keep(scope)
    }

    /**
     * Sends one heartbeat synchronously, updating [held] only if the call succeeds. A heartbeat recovering from a lapse
     * runs [onReenter] after the lease store confirms membership and before [held] turns `true` again.
     */
    suspend fun heartbeat() {
        if (served.isEmpty() || left) return
        val wasLapsed = entered && !held
        val asked = time.markNow()
        try {
            leases.heartbeat(group.service, node, address(), ttl, served, membership)
            if (wasLapsed || (entered && !held)) {
                onReenter?.invoke()
            }
            if (!left) {
                lastHeartbeatSucceeded = asked
                entered = true
            }
        } finally {
            lastHeartbeatStart = asked
        }
    }

    private fun keep(scope: CoroutineScope) {
        if (served.isEmpty()) return
        val interval = ttl / HEARTBEATS_PER_TTL
        kept = scope.launchLoop("model membership of ${group.name}") {
            val wait = (interval - (lastHeartbeatStart?.elapsedNow() ?: Duration.ZERO)).coerceAtLeast(Duration.ZERO)
            if (wait.isPositive()) {
                delay(wait)
            }
            reportRound("heartbeat the model membership $membership") { heartbeat() }
        }
    }

    /** Stops the background heartbeat loop without calling `leases.leave`. */
    suspend fun endHeartbeats() {
        kept?.cancelAndJoin()
        kept = null
    }

    /** Leaves the context's model membership once background heartbeats have ended. */
    suspend fun leave() {
        left = true
        endHeartbeats()
        if (served.isNotEmpty()) {
            leases.leave(group.service, node, membership)
        }
    }

    /** Reads all live members of this context's model membership once. */
    suspend fun members(): List<Member> = leases.members(group.service, membership)

    /** Whether any live member serves [type] with a different `(stateRevision, accessSchema)` than this node. */
    suspend fun foreign(type: AggregateType): Boolean = foreign(type, members())

    /** Whether any member in [members] serves [type] with a different `(stateRevision, accessSchema)` than this node. */
    fun foreign(type: AggregateType, members: List<Member>): Boolean {
        val ownGroup = own[type] ?: return false
        val prefix = "${type.name}@"
        return members.any { member -> member.groups.any { it.startsWith(prefix) && it != ownGroup } }
    }

    /**
     * Whether any other live member in [members] does not advertise [tag]: a release without the type, a node writing
     * its snapshots to another store or with snapshots disabled, or an older release before tags were advertised.
     */
    internal fun lacks(tag: String, members: List<Member>): Boolean =
        members.any { it.node != node && tag !in it.groups }

    /** Whether any live member serves [type] at exact [revision] and [accessSchema]. */
    suspend fun serves(type: AggregateType, revision: Int, accessSchema: String): Boolean =
        serves(type, revision, accessSchema, members())

    /** Whether any member in [members] serves [type] at exact [revision] and [accessSchema]. */
    fun serves(type: AggregateType, revision: Int, accessSchema: String, members: List<Member>): Boolean {
        val target = groupOf(type, revision, accessSchema)
        return members.any { target in it.groups }
    }

    /** Whether any live member serves [type] with a different access schema than this node. */
    suspend fun foreignAccess(type: AggregateType): Boolean = foreignAccess(type, members())

    /** Whether any member in [members] serves [type] with a different access schema than this node. */
    fun foreignAccess(type: AggregateType, members: List<Member>): Boolean {
        val suffix = accessSuffix[type] ?: return false
        val prefix = "${type.name}@"
        return members.any { member -> member.groups.any { it.startsWith(prefix) && !it.endsWith(suffix) } }
    }

    /** Whether any live member serves [type] with [accessSchema] (at any state revision). */
    suspend fun servesAccess(type: AggregateType, accessSchema: String): Boolean =
        servesAccess(type, accessSchema, members())

    /** Whether any member in [members] serves [type] with [accessSchema] (at any state revision). */
    fun servesAccess(type: AggregateType, accessSchema: String, members: List<Member>): Boolean {
        val prefix = "${type.name}@"
        val suffix = "/${AccessSchema.hashOf(accessSchema)}"
        return members.any { member -> member.groups.any { it.startsWith(prefix) && it.endsWith(suffix) } }
    }

    @InternalWowApi
    companion object {
        const val HEARTBEATS_PER_TTL: Int = 3
        private const val HELD_NUMERATOR = 2
        private const val HELD_DENOMINATOR = 3

        /** Group tag advertised for [type] at [stateRevision] and [accessSchema]: `<aggregate>@<rev>/<schemaHash>`. */
        fun groupOf(type: AggregateType, stateRevision: Int, accessSchema: String): String =
            "${type.name}@$stateRevision/${AccessSchema.hashOf(accessSchema)}"
    }
}
