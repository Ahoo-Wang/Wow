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

package me.ahoo.wow.consumer

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup

/**
 * Minimal third-party [EventLog] and delegating wrapper compiling against `@WowSpi` alone without opting in to
 * internal Wow APIs.
 */
class AcmeEventLog : EventLog {
    override val partitions: Int = 1

    override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
        error("unused")

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = emptyFlow()

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> = emptyFlow()

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? = null

    override suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup? =
        null

    override suspend fun voidRequest(ref: AggregateRef, requestId: String): RequestLookup = RequestLookup.Voided

    override suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim = claim

    override fun tail(partition: Int, after: Long?): Flow<LogEntry> = emptyFlow()

    override suspend fun head(partition: Int): Long? = null

    override suspend fun frontier(partition: Int): Long = 0L

    override suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int> = emptySet()

    override suspend fun handedOff(partition: Int) = Unit
}

/** Delegating wrapper outside Wow that forwards [EventLog] without opting in to internal APIs. */
class AcmeWrappedEventLog(private val inner: EventLog) : EventLog by inner
