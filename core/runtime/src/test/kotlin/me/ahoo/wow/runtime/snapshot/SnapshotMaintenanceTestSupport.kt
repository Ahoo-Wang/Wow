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

import kotlinx.coroutines.CoroutineScope
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.access.ClaimEpochs
import me.ahoo.wow.runtime.access.ModelMembership
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.TimeSource

/** Creates a [ModelMembership] with snapshot writer tags for standalone tests. */
internal fun snapshotMembershipOf(
    group: LeaseGroup,
    node: String,
    models: Collection<AggregateModel<*>>,
    targets: SnapshotTargets,
    leases: LeaseStore,
    options: SnapshotOptions = SnapshotOptions(),
    time: TimeSource = TimeSource.Monotonic,
): ModelMembership = ModelMembership(
    group,
    node,
    models,
    leases,
    options.memberTtl,
    time = time,
    extra = SnapshotWriter.tagsOf(models, targets),
)

/** Assembles an explicit [ModelMembership] and [SnapshotMaintenance] wired with `onReenter` for standalone tests. */
internal fun snapshotMaintenanceWithMembership(
    context: String,
    group: LeaseGroup,
    node: String,
    models: Collection<AggregateModel<*>>,
    targets: SnapshotTargets,
    kernel: Kernel,
    codec: EventCodec,
    log: EventLog,
    leases: LeaseStore,
    progress: List<LogProgress>,
    options: SnapshotOptions = SnapshotOptions(),
    gate: ReplayGate = ReplayGate.OPEN,
    skips: Map<String, MaintenanceSkips> = emptyMap(),
    time: TimeSource = TimeSource.Monotonic,
    refreshes: SnapshotRefreshes = SnapshotRefreshes(context),
    membership: ModelMembership = snapshotMembershipOf(group, node, models, targets, leases, options, time),
    epochs: ClaimEpochs<Pair<String, AggregateType>> = ClaimEpochs { membership.held },
    backfillThrottle: BackfillThrottle? = BackfillThrottle.of(options, time),
    subscriptionBackfilling: MutableSet<Pair<String, AggregateType>> = ConcurrentHashMap.newKeySet(),
    rejectedIn: (String) -> ((AggregateRef, SnapshotRejected.Reason?) -> Unit)? = { null },
    observer: Observer = Observer.NONE,
): SnapshotMaintenance = SnapshotMaintenance(
    context,
    group,
    node,
    models,
    targets,
    kernel,
    codec,
    log,
    leases,
    progress,
    membership,
    options,
    gate,
    skips,
    time,
    refreshes,
    epochs,
    backfillThrottle,
    subscriptionBackfilling,
    rejectedIn,
    observer,
).also { maintenance ->
    membership.onReenter {
        epochs.clear()
        maintenance.bumpForeign(throwOnFailure = true)
    }
}

/** Heartbeats this maintenance's [ModelMembership] and runs [SnapshotMaintenance.prepare]. */
internal suspend fun SnapshotMaintenance.prepareWithMembership(standby: Boolean = false): List<SnapshotSubscription> {
    membership.heartbeat()
    return prepare(standby)
}

/** Enters this maintenance's [ModelMembership] and bumps foreign claims, mirroring `NodeLifecycle`. */
internal suspend fun SnapshotMaintenance.enterMembership(scope: CoroutineScope) {
    membership.enter(scope)
    bumpForeign()
}

/** Stops this maintenance and leaves its [ModelMembership], mirroring `NodeLifecycle`. */
internal suspend fun SnapshotMaintenance.stopWithMembership() {
    stop()
    membership.leave()
}
