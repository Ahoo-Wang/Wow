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
import kotlinx.coroutines.runBlocking
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import kotlin.time.TimeSource

/**
 * Assembles an explicit [ModelMembership] and [AccessWalking] wired with `onReenter` for standalone tests.
 * When [heartbeat] is true, performs one synchronous heartbeat so the real production `membership.held` gate is live.
 */
internal fun accessWalkingWithMembership(
    context: String,
    group: LeaseGroup,
    node: String,
    models: Collection<AggregateModel<*>>,
    kernel: Kernel,
    logOf: (AggregateType) -> EventLog?,
    leases: LeaseStore,
    options: AccessStampOptions = AccessStampOptions(),
    observer: Observer = Observer.NONE,
    gate: ReplayGate = ReplayGate.OPEN,
    time: TimeSource = TimeSource.Monotonic,
    skips: MaintenanceSkips? = null,
    progressOf: (AggregateType) -> LogProgress? = { null },
    membership: ModelMembership = ModelMembership(group, node, models, leases, options.memberTtl, time = time),
    epochs: ClaimEpochs<AggregateType> = ClaimEpochs { membership.held },
    heartbeat: Boolean = true,
): AccessWalking = AccessWalking(
    context,
    group,
    node,
    models,
    kernel,
    logOf,
    leases,
    membership,
    options,
    observer,
    gate,
    time,
    skips,
    progressOf,
    epochs,
).also { walking ->
    membership.onReenter {
        epochs.clear()
        walking.bumpForeign(throwOnFailure = true)
    }
    if (heartbeat) {
        runBlocking { membership.heartbeat() }
    }
}

/** Enters this walking's [ModelMembership] and bumps foreign walks, mirroring `NodeLifecycle`. */
internal suspend fun AccessWalking.enterMembership(scope: CoroutineScope) {
    membership.enter(scope)
    bumpForeign()
}

/** Stops this walking and leaves its [ModelMembership], mirroring `NodeLifecycle`. */
internal suspend fun AccessWalking.stopWithMembership() {
    stop()
    membership.leave()
}
