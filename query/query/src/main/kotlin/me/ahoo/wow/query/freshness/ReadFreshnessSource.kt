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

package me.ahoo.wow.query.freshness

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.query.dataset.QueryDataset

/**
 * In-memory source of [FreshnessSignal] for every query model served by a [me.ahoo.wow.query.engine.QueryEngine]:
 * reads only sampled state in memory and never suspends or calls a store on the query path.
 */
@InternalWowApi
interface ReadFreshnessSource {
    /** Current freshness signal for snapshot queries of [type]. */
    fun snapshots(type: AggregateType): FreshnessSignal

    /** Current freshness signal for `events` queries of [type]. */
    fun events(type: AggregateType): FreshnessSignal

    /** Current freshness signal for queries of [dataset]. */
    fun dataset(dataset: QueryDataset): FreshnessSignal

    @InternalWowApi
    companion object {
        /**
         * Default source when no freshness sampler is wired: always answers [FreshnessSignal.UNKNOWN], never silently
         * [FreshnessSignal.CURRENT].
         */
        @JvmField
        val NONE: ReadFreshnessSource = object : ReadFreshnessSource {
            override fun snapshots(type: AggregateType): FreshnessSignal = FreshnessSignal.UNKNOWN

            override fun events(type: AggregateType): FreshnessSignal = FreshnessSignal.UNKNOWN

            override fun dataset(dataset: QueryDataset): FreshnessSignal = FreshnessSignal.UNKNOWN
        }
    }
}
