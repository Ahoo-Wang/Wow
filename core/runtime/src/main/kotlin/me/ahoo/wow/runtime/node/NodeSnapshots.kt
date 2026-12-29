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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.snapshot.SnapshotAssembly
import me.ahoo.wow.runtime.snapshot.SnapshotRebuildModel
import me.ahoo.wow.runtime.snapshot.SnapshotRefreshes
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.snapshot.SnapshotWriter
import me.ahoo.wow.runtime.snapshot.SnapshotWriters
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.Observer

/** Which aggregates of a node keep snapshots, as its [manifest] says, and what that gives each context. */
internal class NodeSnapshots(
    private val manifest: Manifest,
    /** How the backfills' rebuilds and the refreshes of single snapshots replay the log: the node's gate. */
    private val gate: ReplayGate,
) {
    /**
     * Whether the Manifest enables [model]'s snapshots; a built-in job aggregate, not in it, keeps them, and a built-in
     * rebuild aggregate does not.
     */
    fun enabled(model: AggregateModel<*>): Boolean = manifest.contexts
        .firstOrNull { it.name == model.type.context }?.aggregates
        ?.firstOrNull { it.name == model.type.name }?.snapshot?.enabled
        ?: !SnapshotRebuildModel.isRebuild(model)

    /**
     * The built-in rebuild aggregate of each context of [opened] whose snapshots are kept, taking the requests of its
     * snapshotted aggregate types among [models].
     */
    fun rebuildModels(
        opened: Map<String, ContextBackends>,
        models: Collection<AggregateModel<*>>,
    ): List<AggregateModel<*>> = opened.mapNotNull { (context, backends) ->
        backends.primarySnapshots ?: return@mapNotNull null
        val snapshotted = models.filter { it.type.context == context && enabled(it) }
        snapshotted.takeIf { it.isNotEmpty() }?.let {
            SnapshotRebuildModel.model(context, it.mapTo(LinkedHashSet()) { model -> model.type.name })
        }
    }

    /** The `<context>#model` writer tags for the snapshotted models among [models] under [targets]. */
    fun writerTags(models: Collection<AggregateModel<*>>, targets: SnapshotTargets?): Set<String> =
        SnapshotWriter.tagsOf(models.filter(::enabled), targets)

    /**
     * The snapshot parts of [context]: its targets and the [models] whose snapshots it keeps, those of the [refreshes]
     * the [kernel] offers written again, and those its subscriptions reject told to the [observer].
     */
    fun assembly(
        context: String,
        models: List<AggregateModel<*>>,
        backends: ContextBackends,
        kernel: Kernel,
        log: EventLog,
        codec: EventCodec,
        refreshes: SnapshotRefreshes,
        epochs: ClaimEpochs<Pair<String, AggregateType>> = ClaimEpochs(),
        membershipHeld: () -> Boolean = { true },
        observer: Observer = Observer.NONE,
    ): SnapshotAssembly {
        val targets = backends.snapshots?.placedBy(backends::isApart)
        val snapshotted = if (targets == null) emptyList() else models.filter { enabled(it) }
        return SnapshotAssembly(
            context,
            targets,
            snapshotted,
            kernel,
            log,
            codec,
            gate,
            refreshes,
            epochs,
            membershipHeld,
            observer,
        )
    }
}

/**
 * Whether the snapshot store named [store] is on another database than the log of [type], so that one may be restored
 * without the other: by the two stores' [me.ahoo.wow.spi.store.Store.location], for two of other names may share one.
 * Null for backends an application opened itself, whose databases no configuration tells.
 */
internal fun ContextBackends.isApart(store: String, type: AggregateType): Boolean? {
    val log = placements?.logStoreOf(type) ?: return null
    val snapshots = stores.all.firstOrNull { it.name == store } ?: return null
    return snapshots.location != log.location
}

/**
 * Prepares the context's snapshot tables before the node joins, or before it stands by ([standby]), and registers their
 * backfills with each log group's runtime once active (a standby node joins no subscription until activated, when this
 * runs again with `standby = false`). A node that keeps no snapshot of the context records so too: its release may be
 * one before the first aggregate type that has them ([SnapshotWriters]).
 */
internal suspend fun ContextNode.prepareSnapshots(standby: Boolean) {
    val maintenance = snapshotMaintenance
    if (maintenance == null) {
        if (!standby) {
            SnapshotWriters(group, backends.checkpoints).settle(emptyList())
        }
        return
    }
    val backfills = maintenance.prepare(standby)
    if (standby) return
    backfills.forEach { backfill ->
        logGroups.map { it.subscriptions }
            .filter { runtime -> runtime.subscriptionIds.none { it.name == backfill.name } }
            .forEach { it.add(backfill.subscription) }
    }
}
