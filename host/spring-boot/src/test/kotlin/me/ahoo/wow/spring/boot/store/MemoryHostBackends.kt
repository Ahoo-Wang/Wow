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

package me.ahoo.wow.spring.boot.store

import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.store.StoreLayout
import me.ahoo.wow.runtime.store.StoreTypes
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.store.StoreConfig

/** Test-only in-memory [HostBackends], optionally wrapping each context's snapshot store. */
internal fun memoryHostBackends(
    partitions: Int?,
    snapshots: (context: String) -> SnapshotStore = { InMemorySnapshotStore() },
): HostBackends {
    val store = MemoryStore(StoreConfig(ContextBackends.DEFAULT_STORE, StoreTypes.MEMORY), snapshotsOf = snapshots)
    return HostBackends.of(mapOf(store.name to store), StoreLayout(store.name), partitions)
}
