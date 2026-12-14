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

package me.ahoo.wow.kernel.memory

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.RecordedIncarnation
import java.util.concurrent.ConcurrentHashMap

/**
 * A [CheckpointStore] in memory, for tests and samples: the positions of each (group, subscription) by partition, so
 * a subscription's checkpoints are read by the prefix of the key, as the backends read theirs; and the incarnations
 * recorded of each lease group, apart from them.
 */
@InternalWowApi
class InMemoryCheckpointStore : CheckpointStore {
    private val checkpoints = ConcurrentHashMap<Key, ConcurrentHashMap<Int, Checkpoint>>()
    private val incarnations = ConcurrentHashMap<LeaseGroup, ConcurrentHashMap<String, Long>>()

    override suspend fun load(group: CheckpointGroup, subscription: String, partition: Int): Long? =
        loadCheckpoint(group, subscription, partition)?.position

    override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
        checkpoints[Key(group, subscription)]?.get(partition)

    override suspend fun list(group: CheckpointGroup): List<Checkpoint> = checkpoints.entries
        .filter { it.key.group == group }
        .flatMap { (_, stored) -> stored.values }

    override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> =
        checkpoints[Key(group, subscription)]?.values?.toList().orEmpty()

    override suspend fun save(group: CheckpointGroup, subscription: String, partition: Int, position: Long) {
        save(group, subscription, partition, position, null)
    }

    override suspend fun save(
        group: CheckpointGroup,
        subscription: String,
        partition: Int,
        position: Long,
        leaderEpoch: Int?,
    ) {
        val next = Checkpoint.of(subscription, partition, position, leaderEpoch)
        val stored = checkpoints.computeIfAbsent(Key(group, subscription)) { ConcurrentHashMap() }
        stored.compute(partition) { _, existing -> Checkpoint.advance(existing, next) ?: existing }
    }

    override suspend fun recordIncarnation(group: LeaseGroup, incarnation: String, at: Long) {
        incarnations.computeIfAbsent(group) { ConcurrentHashMap() }.putIfAbsent(incarnation, at)
    }

    override suspend fun incarnations(group: LeaseGroup): List<RecordedIncarnation> = incarnations[group].orEmpty()
        .map { (incarnation, at) -> RecordedIncarnation.of(incarnation, at) }
        .sortedWith(compareBy({ it.recordedAt }, { it.incarnation }))

    private data class Key(val group: CheckpointGroup, val subscription: String)
}
