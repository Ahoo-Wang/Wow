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

package me.ahoo.wow.spi.access

import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition

/**
 * The reads scoped to one linearizable claim read ([AccessWalks.afterClaim]): carries [walk], the walk read at claim
 * time, and guarantees that [read], [positionOf], and [aggregates] never observe state older than that claim read.
 */
@InternalWowApi
interface ClaimedLog {
    /** The linearizably read walk of the claimed type, or null before any first claim. */
    val walk: AccessWalk?

    /** Reads the streams of [ref] from version 1, ordered causally at or after the claim read. */
    fun read(ref: AggregateRef): Flow<EventStreamRecord>

    /** Reads the position of [ref]'s stream at [version], ordered causally at or after the claim read. */
    suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition?

    /** Pages aggregates of the claimed type after [after], ordered causally at or after the claim read. */
    suspend fun aggregates(after: String?, limit: Int): AggregatePage

    @InternalWowApi
    companion object {
        /**
         * A [ClaimedLog] backed directly by [log] and [walks] for backends whose normal reads already observe
         * everything visible to the claim read (single-primary autocommitted or in-memory logs).
         */
        fun of(log: EventLog, walks: AccessWalks, type: AggregateType, walk: AccessWalk?): ClaimedLog =
            DirectClaimedLog(log, walks, type, walk)
    }
}

@OptIn(InternalWowApi::class)
private class DirectClaimedLog(
    private val log: EventLog,
    private val walks: AccessWalks,
    private val type: AggregateType,
    override val walk: AccessWalk?,
) : ClaimedLog {
    override fun read(ref: AggregateRef): Flow<EventStreamRecord> = log.read(ref)

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = log.positionOf(ref, version)

    override suspend fun aggregates(after: String?, limit: Int): AggregatePage = walks.aggregates(type, after, limit)
}
