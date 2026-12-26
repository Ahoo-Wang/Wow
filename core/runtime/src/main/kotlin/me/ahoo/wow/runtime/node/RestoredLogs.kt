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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.runtime.sink.LostHistoryException
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.spi.snapshot.SnapshotNewest
import me.ahoo.wow.spi.snapshot.SnapshotRecord

/**
 * What a node checks before it starts or is activated, before its gateway opens or any context joins: that no log was
 * restored to an earlier point than what is kept beside it.
 */
internal object RestoredLogs {
    /**
     * Refuses the start when a context's log group has no checkpoint under this service while another service holds
     * checkpoints under the same group name (#10697), when a registered subscription's checkpoint is past its log's
     * head (#8764), when what a sink of its [subscriptions], by context, wrote comes from a commit its log no longer
     * holds (#10449), or when a snapshot store that serves [me.ahoo.wow.spi.snapshot.SnapshotRebuildStore.newest]
     * holds a snapshot the event log no longer holds or disagrees with (#10329): every affected target named, for the
     * operator to clear in one stop.
     */
    suspend fun requireNoneBehind(subscriptions: Map<ContextNode, List<Subscription>>) {
        subscriptions.keys.forEach { context -> context.logGroups.forEach { it.subscriptions.checkCheckpoints() } }
        val histories = subscriptions.values.flatten().mapNotNull { it.externalSink?.history }
        // A destination away answers after its client's timeout: asked together, so the start does not wait for each.
        val lost = coroutineScope { histories.map { async { it.lost() } }.awaitAll() }.flatten()
        if (lost.isNotEmpty()) {
            throw LostHistoryException.of(lost).also { refused -> logger.error { refused.message } }
        }
        val ahead = checkSnapshots(subscriptions.keys)
        if (ahead.isNotEmpty()) {
            throw SnapshotsAheadException.of(ahead).also { refused -> logger.error { refused.message } }
        }
    }

    private suspend fun checkSnapshots(contexts: Collection<ContextNode>): List<AheadSnapshot> = coroutineScope {
        contexts.flatMap { context ->
            val targets = context.snapshotMaintenance?.targets ?: context.backends.snapshots ?: return@flatMap emptyList()
            val types = context.snapshotMaintenance?.types ?: context.models.mapTo(LinkedHashSet()) { it.type }
            targets.storesOf(types).flatMap { (store, storeTypes) ->
                storeTypes.map { type -> async { checkSnapshot(context, targets, store, type) } }
            }
        }.awaitAll().filterNotNull()
    }

    private suspend fun checkSnapshot(
        context: ContextNode,
        targets: SnapshotTargets,
        store: String,
        type: AggregateType,
    ): AheadSnapshot? {
        val newest = targets.stores.getValue(store).rebuilds.newest(type)
        if (newest !is SnapshotNewest.Found) {
            return null
        }
        val snapshot = newest.snapshot
        val log = context.logGroups.firstOrNull { type in it.types }?.log ?: context.backends.log
        val stream = log.read(snapshot.ref, snapshot.version, snapshot.version).firstOrNull()
        if (stream != null && context.kernel.snapshotMatches(snapshot, stream)) {
            return null
        }
        return AheadSnapshot(
            store = store,
            type = type,
            snapshot = snapshot,
            copy = targets.placementOf(type).isCopy(store),
            generation = targets.generationOf(store, type),
        )
    }

    private val logger = KotlinLogging.logger(ServiceNode::class.java.name)
}

/** A snapshot store target whose newest snapshot disagrees with or is absent from its event log (#10329). */
internal data class AheadSnapshot(
    val store: String,
    val type: AggregateType,
    val snapshot: SnapshotRecord,
    val copy: Boolean,
    val generation: Int,
) {
    val generationKey: String get() = if (copy) "query.snapshot.generation" else "snapshot.generation"
}

/**
 * One or more snapshot stores hold snapshots the event log does not hold or disagrees with: the log was restored to an
 * earlier point while the snapshot store kept later or diverged commits, or another deployment writes to the same
 * store (#10329).
 */
internal class SnapshotsAheadException private constructor(message: String) : IllegalStateException(message) {
    companion object {
        fun of(ahead: List<AheadSnapshot>): SnapshotsAheadException {
            val ordered = ahead.sortedWith(compareBy({ it.store }, { it.type.context }, { it.type.name }))
            val listed = ordered.joinToString("; ") {
                "${it.store} (${it.type}) holds ${it.snapshot.ref}@${it.snapshot.version} " +
                    "(lastEventTime=${it.snapshot.lastEventTime})"
            }
            val steps = ordered.joinToString("; ") {
                "for ${it.store} (${it.type}), delete its snapshot table or index (for Elasticsearch, the concrete " +
                    "index behind its alias) and raise ${it.generationKey} from ${it.generation} to " +
                    "${it.generation + 1}"
            }
            return SnapshotsAheadException(
                "One or more snapshot stores hold commits the event log does not hold or disagrees with: $listed. " +
                    "Either the log was restored to an earlier point without clearing them, or another deployment " +
                    "writes to the same store. $steps. Raising the generation alone keeps the rows the log no longer " +
                    "holds.",
            )
        }
    }
}
