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

package me.ahoo.wow.observability

import io.micrometer.core.instrument.MeterRegistry
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.observability.WowMetrics.tagValue
import me.ahoo.wow.runtime.subscription.ParkedNotice
import me.ahoo.wow.runtime.subscription.ParkedNotifier

/**
 * Counts what the node's subscriptions park: each [ParkedNotice] in the [WowMetrics.PARKED_NOTICES]
 * counter of [meters], by group, subscription and kind (`parked`, an entry parked; `exhausted`, one whose automatic retries
 * are spent). How many are parked now is [NodeMetrics]'s gauge.
 */
@InternalWowApi
class ParkedMetrics(private val meters: MeterRegistry) : ParkedNotifier {
    override suspend fun notify(notice: ParkedNotice) {
        WowMetrics.PARKED_NOTICES.counter(
            meters,
            *groupTags(notice.group),
            notice.subscription,
            notice.kind.tagValue
        ).increment()
    }
}
