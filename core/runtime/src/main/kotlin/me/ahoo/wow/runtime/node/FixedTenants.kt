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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.HeldLogsDeniedException

/** The commits of [type] that [store] holds outside the [tenant] the type is fixed to, those of [found] among them. */
internal data class HiddenCommits(
    val type: AggregateType,
    val tenant: String,
    val store: String,
    val found: AggregateRef,
) {
    /** The setting that lets the node start all the same. */
    val allow: String get() = "wow.aggregates.[$type].allow-other-tenants=true"

    /** What is hidden and what comes of it, as the refusal and the warning say it. */
    override fun toString(): String =
        "The tenant of $type is fixed to $tenant, but the store $store holds its commits in other tenants, such as the " +
            "aggregate ${found.id} of the tenant ${found.tenantId}. Commands and reads of the type go to $tenant " +
            "alone, so those aggregates would not be found, and a create could begin a second one."
}

/**
 * What a node checks after [MovedLogs] as it starts or is activated: that no aggregate type's tenant is fixed
 * ([AdmissionPlugins.tenants]) while its log holds commits in other tenants (#10424). It asks the type's log store for
 * one of them ([HeldLogs.outside]), not its snapshots, which come from the log and may be on another store or on none.
 *
 * It sees the log as it is then. A fixed tenant taken out later hides what was committed in it, and nothing here says
 * so; nor does it see what a node of the earlier configuration, still running, commits elsewhere after the check: the
 * next start refuses that.
 */
internal object FixedTenants {
    private val logger = KotlinLogging.logger(ServiceNode::class.java.name)

    /**
     * Refuses the start, every type of [contexts] that hides commits named, to be decided in one stop. One that
     * [admission] lets have them ([AdmissionPlugins.otherTenants]) is warned of instead, at every start, and starts
     * with a warning even when the probe cannot finish, a cancellation of the store's own included: that failure is told
     * to [observer], and kept in [startChecks] until a later probe of the type is answered.
     */
    suspend fun requireNoneHidden(
        contexts: Collection<ContextNode>,
        admission: AdmissionPlugins,
        startChecks: StartChecks = StartChecks(),
        observer: Observer = Observer.NONE,
    ) {
        val unasked = LinkedHashMap<String, MutableList<AggregateType>>()
        val (allowed, refused) = contexts.flatMap { hiddenIn(it, admission, unasked, startChecks, observer) }
            .partition { it.type in admission.otherTenants }
        unasked.forEach { (store, types) ->
            logger.info {
                "The store $store cannot say which tenants its logs hold commits of, so the fixed tenants of $types " +
                    "were not checked against them."
            }
        }
        allowed.forEach { hidden -> logger.warn { "$hidden The node starts all the same: ${hidden.allow}." } }
        if (refused.isEmpty()) return
        throw WowConfigurationException(
            "wow.aggregates.[${refused.first().type}].tenant",
            refused.first().tenant,
            refused.joinToString(" "),
            "Fix the type to the tenant its aggregates are in, or take the key out. If that data is left there on " +
                "purpose, set ${refused.joinToString { it.allow }}: the node then starts and warns of it.",
        )
    }

    /** The types of [context] that hide commits; a fixed one whose store cannot be asked goes to [unasked], by store. */
    private suspend fun hiddenIn(
        context: ContextNode,
        admission: AdmissionPlugins,
        unasked: MutableMap<String, MutableList<AggregateType>>,
        startChecks: StartChecks,
        observer: Observer,
    ): List<HiddenCommits> {
        val types = context.logGroups.flatMap { it.types }
        val placements = context.backends.placements
        if (placements == null) {
            val fixed = types.filter { admission.tenants.fixedTenant(it) != null }
            if (fixed.isNotEmpty()) {
                logger.info {
                    "The context ${context.context} has no store placements, so the fixed tenants of $fixed were not " +
                        "checked against its logs."
                }
            }
            return emptyList()
        }
        return types.mapNotNull { type ->
            val tenant = admission.tenants.fixedTenant(type) ?: return@mapNotNull null
            val store = placements.logStoreOf(type)
            if (store.facet(HeldLogs::class.java) == null) {
                unasked.getOrPut(store.name) { ArrayList() } += type
            }
            val allowed = type in admission.otherTenants
            val found = probe(placements, store.name, type, tenant, allowed, startChecks, observer)
            found?.let { HiddenCommits(type, tenant, store.name, it) }
        }
    }

    private suspend fun probe(
        placements: LogPlacements,
        store: String,
        type: AggregateType,
        tenant: String,
        allowed: Boolean,
        startChecks: StartChecks,
        observer: Observer,
    ): AggregateRef? = try {
        val found = placements.outside(type, tenant)
        startChecks.clear(NodeStepFailed.Step.FIXED_TENANTS, type.toString())
        found
    } catch (cancelled: CancellationException) {
        if (!allowed) throw cancelled
        // The caller's own cancellation ends the start; one the store threw is a probe that did not finish.
        currentCoroutineContext().ensureActive()
        recordUnfinished(type, unanswered(store, type, tenant), cancelled, startChecks, observer)
        null
    } catch (failure: IllegalStateException) {
        if (!allowed) throw failure
        val reason = when (failure.cause) {
            is HeldLogsDeniedException, is StorageRefusedException -> failure.message
            else -> unanswered(store, type, tenant)
        }
        // What the store threw, which the placements wrap in an operator's words.
        recordUnfinished(type, reason, failure.cause ?: failure, startChecks, observer)
        null
    }

    private fun unanswered(store: String, type: AggregateType, tenant: String): String =
        "The store $store did not answer whether it holds commits of $type outside the tenant $tenant."

    /** Keeps the probe of [type] that [failure] ended in [startChecks], tells [observer], and warns with its [reason]. */
    private fun recordUnfinished(
        type: AggregateType,
        reason: String?,
        failure: Throwable,
        startChecks: StartChecks,
        observer: Observer,
    ) {
        val event = NodeStepFailed.of(NodeStepFailed.Step.FIXED_TENANTS, type.toString(), failure)
        startChecks.record(event)
        observer.observed(event)
        logger.warn {
            "$reason The node starts all the same: wow.aggregates.[$type].allow-other-tenants=true."
        }
    }
}
