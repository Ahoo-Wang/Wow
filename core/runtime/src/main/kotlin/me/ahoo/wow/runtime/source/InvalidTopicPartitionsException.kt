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

package me.ahoo.wow.runtime.source

import me.ahoo.wow.spi.log.Partitioner

/**
 * Refusal to join [topic] when its partition count ([partitions]) is not a valid Wow partition count
 * ([Partitioner.isValidPartitions]): most likely auto-created by the broker at `num.partitions`.
 */
internal class InvalidTopicPartitionsException(val topic: String, val partitions: Int) : IllegalStateException(
    "Topic $topic has $partitions partitions, which is not a valid Wow partition count " +
        "(a power of two dividing ${Partitioner.SLOTS}): probably created by the broker's topic auto-creation " +
        "(auto.create.topics.enable / num.partitions). Alter or recreate the topic with a valid Wow partition count.",
)
