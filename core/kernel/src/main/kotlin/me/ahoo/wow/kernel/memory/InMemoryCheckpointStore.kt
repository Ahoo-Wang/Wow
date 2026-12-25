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
import java.util.concurrent.ConcurrentHashMap

/**
 * A [CheckpointStore] in memory, for tests and samples: per group, the checkpoints of each subscription by partition,
 * so a subscription's are read by the prefix of the key, as the backends read theirs.
 *
 * A group's checkpoints are read and written under the group's own monitor, so a [begin] is stored whole or not at all
 * for every reader too; groups never wait for one another.
 */
@InternalWowApi
class InMemoryCheckpointStore : CheckpointStore {
    private val groups = ConcurrentHashMap<CheckpointGroup, GroupCheckpoints>()

    override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
        groups[group]?.load(subscription, partition)

    override suspend fun list(group: CheckpointGroup): List<Checkpoint> = groups[group]?.list().orEmpty()

    override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> =
        groups[group]?.list(subscription).orEmpty()

    override suspend fun listByIncarnation(group: LeaseGroup): Map<String, List<Checkpoint>> = groups
        .filterKeys { it.group == group }
        .map { (each, kept) -> each.incarnation to kept.list() }
        .toMap()

    override suspend fun services(group: String): Set<String> =
        groups.keys.filter { it.group.name == group }.mapTo(HashSet()) { it.group.service }

    override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
        if (checkpoints.isEmpty()) return
        groups.compute(group) { _, kept -> (kept ?: GroupCheckpoints()).also { it.save(checkpoints) } }
    }

    override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
        val first = Checkpoint.inKeyOrder(checkpoints)
        if (first.isEmpty()) return emptyList()
        var standing: List<Checkpoint> = emptyList()
        groups.compute(group) { _, kept -> (kept ?: GroupCheckpoints()).also { standing = it.begin(first) } }
        return standing
    }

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
        fun save(checkpoints: List<Checkpoint>) = checkpoints.forEach { next ->
            val partitions = stored.getOrPut(next.subscription) { HashMap() }
            Checkpoint.advance(partitions[next.partition], next)?.let { partitions[next.partition] = it }
        }

        @Synchronized
        fun begin(first: List<Checkpoint>): List<Checkpoint> =
            first.map { stored.getOrPut(it.subscription) { HashMap() }.getOrPut(it.partition) { it } }
    }
}
