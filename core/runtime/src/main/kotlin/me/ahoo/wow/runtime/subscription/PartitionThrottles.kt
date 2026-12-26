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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.CheckpointGroup
import java.time.Clock

/**
 * The backpressure throttles of one subscription's partition: [live] for live entries and [retries] for parked
 * retries, apart so a hanging parked retry never holds up live entries when a throttle is narrowed to one (#10337),
 * matching [SubscriptionWorker.retryPermits].
 *
 * Only [live] is reported to [observer] and read by health and metrics; [retries] still logs entering and leaving its
 * own throttle without confounding partition live health.
 */
internal class PartitionThrottles(
    group: CheckpointGroup,
    subscription: String,
    partition: Int,
    max: Int,
    options: BackpressureOptions,
    clock: Clock,
    observer: Observer = Observer.NONE,
) {
    /** The throttle for live handlings and shared runs. */
    val live = PartitionThrottle(group, subscription, partition, max, options, clock, observer)

    /** The throttle for parked retries and their [Subscription.afterRetry] work. */
    val retries = PartitionThrottle(
        group,
        subscription,
        partition,
        max,
        options,
        clock,
        Observer.NONE,
        scope = "parked retries of ",
    )

    /** The throttle an attempt uses: [retries] when [parkedRetry] is true, [live] otherwise. */
    fun of(parkedRetry: Boolean): PartitionThrottle = if (parkedRetry) retries else live
}
