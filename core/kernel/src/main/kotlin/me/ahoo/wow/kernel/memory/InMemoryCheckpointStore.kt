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
 * A [CheckpointStore] in memory, for tests and samples: per group, the checkpoints of each subscription by partition,
 * so a subscription's are read by the prefix of the key, as the backends read theirs; and the incarnations recorded of
 * each lease group, apart from them.
 *
 * A group's checkpoints are read and written under the group's own monitor, so a [begin] is stored whole or not at all
 * for every reader too; groups never wait for one another.
 */
@InternalWowApi
class InMemoryCheckpointStore : CheckpointStore {
    private val groups = ConcurrentHashMap<CheckpointGroup, GroupCheckpoints>()
    private val incarnations = ConcurrentHashMap<LeaseGroup, ConcurrentHashMap<String, Long>>()

    override suspend fun load(group: CheckpointGroup, subscription: String, partition: Int): Long? =
        loadCheckpoint(group, subscription, partition)?.position

    override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
        groups[group]?.load(subscription, partition)

    override suspend fun list(group: CheckpointGroup): List<Checkpoint> = groups[group]?.list().orEmpty()

    override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> =
        groups[group]?.list(subscription).orEmpty()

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
        of(group).save(Checkpoint.of(subscription, partition, position, leaderEpoch))
    }

    override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
        val first = Checkpoint.inKeyOrder(checkpoints)
        return if (first.isEmpty()) emptyList() else of(group).begin(first)
    }

    override suspend fun recordIncarnation(group: LeaseGroup, incarnation: String, at: Long) {
        incarnations.computeIfAbsent(group) { ConcurrentHashMap() }.putIfAbsent(incarnation, at)
    }

    override suspend fun incarnations(group: LeaseGroup): List<RecordedIncarnation> = incarnations[group].orEmpty()
        .map { (incarnation, at) -> RecordedIncarnation.of(incarnation, at) }
        .sortedWith(compareBy({ it.recordedAt }, { it.incarnation }))

    private fun of(group: CheckpointGroup): GroupCheckpoints = groups.computeIfAbsent(group) { GroupCheckpoints() }

    /** One group's checkpoints, by subscription, then partition; its monitor guards them. */
    private class GroupCheckpoints {
        private val stored = HashMap<String, HashMap<Int, Checkpoint>>()

        @Synchronized
        fun load(subscription: String, partition: Int): Checkpoint? = stored[subscription]?.get(partition)

        @Synchronized
        fun list(): List<Checkpoint> = stored.values.flatMap { it.values }

        @Synchronized
        fun list(subscription: String): List<Checkpoint> = stored[subscription]?.values?.toList().orEmpty()

        @Synchronized
        fun save(next: Checkpoint) {
            val partitions = stored.getOrPut(next.subscription) { HashMap() }
            Checkpoint.advance(partitions[next.partition], next)?.let { partitions[next.partition] = it }
        }

        @Synchronized
        fun begin(first: List<Checkpoint>): List<Checkpoint> =
            first.map { stored.getOrPut(it.subscription) { HashMap() }.getOrPut(it.partition) { it } }
    }
}
