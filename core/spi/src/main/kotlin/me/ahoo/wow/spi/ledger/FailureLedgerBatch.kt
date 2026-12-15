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

package me.ahoo.wow.spi.ledger

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * Optional batch probe implemented by Wow's own [FailureLedger] backends to check which subscriptions currently hold
 * at least one parked entry in a single round trip per context.
 *
 * Startup reads and periodic retry scans use this to skip per-subscription [FailureLedger.due] queries for
 * subscriptions with nothing parked, avoiding N-subscription empty-scan storms without changing the public
 * [FailureLedger] SPI.
 */
@InternalWowApi
interface FailureLedgerBatch {
    /**
     * Returns the subset of [subscriptions] that currently hold at least one parked entry in this ledger, regardless
     * of partition or schedule.
     */
    suspend fun parkedSubscriptions(subscriptions: Collection<SubscriptionId>): Set<SubscriptionId>
}
