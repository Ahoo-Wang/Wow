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

package me.ahoo.wow.kafka

import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import java.util.concurrent.CopyOnWriteArrayList

/** Records the offset gaps a source's reads meet, on whichever thread they do, as the node's observer hears of them. */
internal class OffsetGapObserver : Observer {
    /** The topic and partition of each gap, in the order they were met. */
    val met = CopyOnWriteArrayList<Pair<String, Int>>()

    override fun observed(event: ObservedEvent) {
        if (event is ObservedEvent.OffsetGap) {
            met += event.topic to event.partition
        }
    }
}
