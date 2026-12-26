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

package me.ahoo.wow.spi.observation

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * A running node found its command topic [topic] with [partitions] partitions, 0 while the topic does not exist, where
 * its context's log has [expected]. Told at every check until the counts agree again, so a counter of it grows for as
 * long as the topic is wrong. The node keeps reading the partitions its log has; the commands senders place on the
 * others are read by no node until an operator recovers the topic.
 *
 * Internal while only Wow's own observability counts it.
 */
@InternalWowApi
class CommandTopicMismatch(val topic: String, val partitions: Int, val expected: Int) : ObservedEvent() {
    override fun fields() = listOf("topic" to topic, "partitions" to partitions, "expected" to expected)
}
