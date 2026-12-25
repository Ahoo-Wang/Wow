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
 * A subscription that reads [topic] from its beginning, or from an instant, with no checkpoint in [partition] yet,
 * started there at [offset], the first one retained: the records before it had been deleted, any written since the
 * instant among them. Told once a partition by the node that starts it, so the start may have moved on from [offset]
 * before the partition opened. No [ObservedEvent.OffsetGap], which is what was deleted after a checkpoint; but what the
 * subscription builds from the topic lacks what was deleted.
 *
 * Internal while only Wow's own observability counts it.
 */
@InternalWowApi
class TrimmedStart(val topic: String, val partition: Int, val offset: Long) : ObservedEvent() {
    override fun fields() = listOf("topic" to topic, "partition" to partition, "offset" to offset)
}
