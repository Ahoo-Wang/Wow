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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.HeldLogsDeniedException
import me.ahoo.wow.spi.store.Store
import java.util.concurrent.ConcurrentHashMap

/**
 * Reports aggregate types recorded in the node's log stores that the service's model does not know (#10331): an
 * aggregate or a context renamed without keeping its old name would otherwise read every existing aggregate as empty
 * without a word.
 *
 * It is a report and never a refusal: a type removed on purpose stays recorded for good, and rolling back to an
 * earlier release before a new aggregate meets the same record. A node built without [LogPlacements] or placed stores
 * (e.g. via `ContextBackends.of(...)`) has no store instance to ask and is not checked. A store that cannot be read is
 * kept in the node's start checks until a later [refresh] reads it, and observed as a [NodeStepFailed].
 */
internal class UnmodelledLogTypes(private val assembly: NodeAssembly) {
    /** Last known unmodelled types per store location, retained if a later refresh cannot read that store. */
    private val byStore = ConcurrentHashMap<Any, Set<AggregateType>>()

    /** Aggregate types recorded in the node's log stores that the service's model does not know (#10331). */
    @Volatile
    var current: List<AggregateType> = emptyList()
        private set

    /** Re-reads the node's log stores, warns on any unknown types, and updates [current]. */
    suspend fun refresh() {
        val stores = logStoresOf(assembly.contexts.values)
        if (stores.isEmpty()) {
            current = emptyList()
            return
        }
        val manifestContexts = assembly.manifest.contexts.mapTo(HashSet()) { it.name }
        val declared = assembly.manifest.contexts.flatMapTo(HashSet()) { context ->
            context.aggregates.map { AggregateType(context.name, it.name) }
        }
        val warnedByType = LinkedHashMap<AggregateType, MutableSet<String>>()
        for (store in stores) {
            val recorded = readRecordedTypes(store) ?: continue
            val unknown = recorded.filterTo(LinkedHashSet()) {
                !isKnown(it, declared, manifestContexts, assembly.leftOutContexts)
            }
            byStore[store.location] = unknown
            for (type in unknown) {
                warnedByType.getOrPut(type) { LinkedHashSet() } += store.name
            }
        }
        if (warnedByType.isNotEmpty()) {
            val sorted = warnedByType.keys.sortedBy { it.toString() }
            val named = sorted.joinToString(", ") { type ->
                val storeNames = warnedByType.getValue(type).joinToString(", ") { "store $it" }
                "$type ($storeNames)"
            }
            logger.warn {
                "Node ${assembly.node} of ${assembly.service}: its log stores record aggregate types its model does " +
                    "not know: $named. If one was renamed, its aggregates load as empty and a command may begin a " +
                    "second history: keep the old name with @Name on the aggregate or @BoundedContext(name) on the " +
                    "context. If it was removed on purpose, or a later release added it, leave it."
            }
        }
        current = stores.flatMapTo(LinkedHashSet()) { byStore[it.location].orEmpty() }.sortedBy { it.toString() }
    }

    /** The types [store]'s logs recorded, or null when it keeps no such record or cannot be read ([recordFailed]). */
    @Suppress("TooGenericExceptionCaught") // Report-only: a store read failure never refuses startup.
    private suspend fun readRecordedTypes(store: Store): Set<AggregateType>? {
        val node = assembly.node
        val service = assembly.service
        val held = store.facet(HeldLogs::class.java)
        if (held == null) {
            logger.info {
                "Node $node of $service: store ${store.name} keeps no record of its logs' aggregate types, so it was " +
                    "not checked for unmodelled types."
            }
            return null
        }
        return try {
            val types = held.types()
            assembly.startChecks.clear(NodeStepFailed.Step.UNMODELLED_LOG_TYPES, store.name)
            types
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            recordFailed(store, cancelled)
            logger.warn(FailureReasons.DEFAULT.forLog(cancelled)) {
                "Node $node of $service: store ${store.name} did not answer which aggregate types its logs recorded, " +
                    "so it was not checked for unmodelled types."
            }
            null
        } catch (denied: HeldLogsDeniedException) {
            recordFailed(store, denied)
            logger.warn(FailureReasons.DEFAULT.forLog(denied)) {
                "Node $node of $service: store ${store.name} could not be checked for unmodelled log types. " +
                    denied.message
            }
            null
        } catch (failure: Exception) {
            recordFailed(store, failure)
            logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                "Node $node of $service: store ${store.name} did not answer which aggregate types its logs recorded, " +
                    "so it was not checked for unmodelled types: ${FailureReasons.DEFAULT.reasonOf(failure)}."
            }
            null
        }
    }

    /** Keeps the check of [store] that [failure] ended in the node's start checks, and tells the node's observer. */
    private fun recordFailed(store: Store, failure: Exception) {
        val event = NodeStepFailed.of(NodeStepFailed.Step.UNMODELLED_LOG_TYPES, store.name, failure)
        assembly.startChecks.record(event)
        assembly.observer.observed(event)
    }

    companion object {
        private val logger = KotlinLogging.logger(ServiceNode::class.java.name)

        private fun logStoresOf(contexts: Collection<ContextNode>): List<Store> = contexts.flatMap { context ->
            val fromPlacements = context.backends.placements?.logStores.orEmpty()
            val fromPlaced = context.backends.stores.all.filter { it.holdsLogs }
            fromPlacements + fromPlaced
        }.distinctBy { it.location }

        private fun isKnown(
            type: AggregateType,
            declared: Set<AggregateType>,
            manifestContexts: Set<String>,
            leftOutContexts: Set<String>,
        ): Boolean = type in declared ||
            (type.context in manifestContexts && type.name in NameRules.RESERVED_AGGREGATE_NAMES) ||
            type.context in leftOutContexts
    }
}
