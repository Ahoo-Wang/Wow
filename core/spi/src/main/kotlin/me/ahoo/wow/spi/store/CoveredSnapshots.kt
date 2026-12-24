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

package me.ahoo.wow.spi.store

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore

/**
 * Snapshot writes a later durable write to the same store covers: a facet of a [Store] ([Store.facet]) whose
 * snapshots can then be written without waiting for their own durability.
 *
 * The node [cover]s a context when its log, the checkpoints its snapshot subscription saves, and every store its
 * snapshots go to are this one store. The subscription saves a checkpoint only once the snapshots it covers are
 * written, and only while the database is still in the crash-life the partition started under ([CoveringCheckpoints]):
 * a crash of the server before the snapshots' WAL is flushed ends that life, so the node refuses to save a stale
 * watermark past lost snapshots and restarts its partitions from their stored checkpoints instead. A context split
 * over stores is never covered, since there a checkpoint durable in one store says nothing of the snapshots another
 * lost. A store without the facet writes every snapshot durably, as one not covered does.
 *
 * Internal to Wow: only its runtime and its PostgreSQL store use it; a third-party store may ask for it later.
 */
@InternalWowApi
fun interface CoveredSnapshots {
    /** [context]'s snapshot writes on this store are covered by its checkpoints there. */
    fun cover(context: String): CoveringCheckpoints
}

/**
 * The crash-life guard of a store whose checkpoints cover asynchronous snapshot writes ([CoveredSnapshots]): each
 * partition reads the database's current [life] before reading its checkpoints, and saves checkpoints through
 * [saveAll] only while that life still stands.
 */
@InternalWowApi
interface CoveringCheckpoints {
    /** The database's current crash-life, begun when none is recorded yet. */
    suspend fun life(): String

    /**
     * Saves [checkpoints] of [group] as [CheckpointStore.saveAll] does, only while [life] is still the database's
     * current crash-life. Returns `true` when saved, or `false` (saving nothing) when [life] has ended.
     */
    suspend fun saveAll(life: String, group: CheckpointGroup, checkpoints: List<Checkpoint>): Boolean
}
