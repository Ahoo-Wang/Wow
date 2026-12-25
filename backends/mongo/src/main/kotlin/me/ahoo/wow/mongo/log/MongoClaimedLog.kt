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

package me.ahoo.wow.mongo.log

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition

/**
 * [ClaimedLog] backed by a MongoDB log's linearizable claim read ([MongoLogAccess.claimPoint]): carries the captured
 * [MongoReadPoint] explicitly into [read], [positionOf], and [aggregates] so every majority read inside an access
 * walk turn observes at least the cluster and operation time of the claim read.
 */
@OptIn(InternalWowApi::class)
internal class MongoClaimedLog(
    private val type: AggregateType,
    override val walk: AccessWalk?,
    private val point: MongoReadPoint?,
    private val reads: MongoAggregateReads,
    private val access: MongoLogAccess,
) : ClaimedLog {
    override fun read(ref: AggregateRef): Flow<EventStreamRecord> =
        reads.read(ref, 1, Int.MAX_VALUE, point)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        reads.positionOf(ref, version, point)

    override suspend fun aggregates(after: String?, limit: Int): AggregatePage =
        access.aggregates(type, after, limit, point)
}
