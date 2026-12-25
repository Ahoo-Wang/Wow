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

package me.ahoo.wow.postgres.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresEventLog
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.tck.EventQueryBackendSpec
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome

/**
 * The events backend contract against a PostgreSQL database of ICU's `en-US` collation ([PostgresIcuDatabase]): an
 * order that followed the database's collation, not the code points every backend orders text by, would differ here
 * (#9024).
 */
class PostgresIcuLocaleEventQueryBackendTest : EventQueryBackendSpec() {
    override val matrixColumn: String = "postgres"

    override suspend fun store(streams: List<Append>) {
        val log = log()
        streams.forEach { entry ->
            val stream = entry.stream
            val transport = entry.transport
            (log.append(stream, transport) is AppendOutcome.Committed).assert().isTrue()
        }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(PostgresEventQueryStorage(PostgresIcuDatabase.dataSource, type.context).binding(type))

    override suspend fun stamp(
        ref: AggregateRef,
        access: Map<String, Any?>,
        asOf: Int,
        from: Int,
        until: Int,
    ): Boolean {
        log().accessWalks.stamp(AccessStamp(ref, access, asOf, epoch = 1, from = from, until = until))
        return true
    }

    override suspend fun void(ref: AggregateRef, requestId: String): Boolean {
        log().voidRequest(ref, requestId)
        return true
    }

    private fun log() = PostgresEventLog(PostgresIcuDatabase.dataSource, type.context, PARTITIONS).also { log ->
        log.createSchema()
        log.createTable(type.name)
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
