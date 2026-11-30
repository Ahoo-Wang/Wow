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

import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.access.AccessStampOptions
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.testOptions
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

/** In-memory stores of every context, opened once per context and shared by the nodes given this factory. */
class InMemoryBackends(private val partitions: Int = 8) : BackendFactory {
    val opened = ConcurrentHashMap<String, ContextBackends>()

    override fun backends(context: String): ContextBackends = opened.computeIfAbsent(context) {
        ContextBackends(
            log = InMemoryEventLog(partitions),
            checkpoints = InMemoryCheckpointStore(),
            leases = InMemoryLeaseStore(),
            ledger = InMemoryFailureLedger(),
            snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
            reservations = InMemoryReservationStore(),
        )
    }
}

/**
 * Node options with the short cluster and subscription timings ([fastOptions], [testOptions] with [maxAttempts]
 * attempts of a handler), and access walks every 100 ms: at the default 5 s, a type without a store as the node
 * starts is skipped for a run and walked at the third, about 10 s in, which a test's wait for the walk meets at its
 * own 10 s bound (#6828, #6829).
 */
fun fastNodeOptions(maxAttempts: Int = 3): ServiceNodeOptions = ServiceNodeOptions(
    cluster = fastOptions(),
    subscription = testOptions(maxAttempts = maxAttempts),
    access = AccessStampOptions(interval = 100.milliseconds),
)
