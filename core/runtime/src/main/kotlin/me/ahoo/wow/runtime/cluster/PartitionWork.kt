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

package me.ahoo.wow.runtime.cluster

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * What a node runs for each partition of a context it holds, from the partition's acquisition until its hand-off begins
 * or its loss: the context's timer runners, and the bringing-in-line of its jobs' instances. [PartitionOwnership] starts
 * it once the partition's subscriptions and intake started, and stops it first on a hand-off, so it sends no command
 * the node would not run.
 */
@InternalWowApi
interface PartitionWork {
    /** Starts the work of [partition], which the node has just acquired. */
    suspend fun startPartition(partition: Int)

    /** Stops the work of [partition]: the node hands it off, or lost it. */
    suspend fun stopPartition(partition: Int)

    /** Stops the work of every partition. */
    suspend fun stop()
}
