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

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.countBounded
import me.ahoo.wow.query.tck.QueryBackendSpec
import me.ahoo.wow.query.tck.SnapshotAggregationCases.Companion.OUT_OF_RANGE_REFUSED
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_HOUR
import me.ahoo.wow.query.tck.SnapshotDateBucketCases.Companion.GAP_MID_UNIT
import me.ahoo.wow.query.tck.SnapshotMatrixCases
import me.ahoo.wow.query.tck.SnapshotValueComparisonCases.Companion.OTHER_KIND_MISSING
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test

/** The query backend contract against PostgreSQL: each test's fresh context is a fresh snapshot table. */
class PostgresSnapshotQueryBackendTest : QueryBackendSpec() {
    override val matrixColumn: String = "postgres"

    override suspend fun store(snapshots: List<SnapshotRecord>) {
        val store = PostgresFixture.snapshotStore(type.context)
        snapshots.forEach { store.save(it) }
    }

    // PostgreSQL's date_trunc reads a local start inside a mid-unit gap (Pacific/Chatham's off-hour spring-forward
    // and Africa/Monrovia's 1972 minute 00:44) at the offset after it, so the bucket falls back to the pre-gap key
    // (always <= the record) rather than starting at the transition instant.
    override val semanticDivergences: Set<String> = setOf(
        GAP_MID_HOUR,
        GAP_MID_UNIT,
        // float8 fails the statement on an overflow or an underflow: the query is refused (wow.query.out-of-range).
        OUT_OF_RANGE_REFUSED,
        // A statement binds at most 65,535 values, and a containment of a collection binds one per value.
        SnapshotMatrixCases.MANY_LONG_LIST_REFUSED,
        // Its text holds no NUL, so a group keyed by one cannot be answered.
        SnapshotMatrixCases.NUL_TEXT_REFUSED,
        // A value of another kind than the field's type is missing to every typed read (comparisons, sorts, groups),
        // ANY, FIRST and LAST included; the presence filters read the stored value.
        OTHER_KIND_MISSING,
    )

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(PostgresSnapshotQueryStorage(PostgresFixture.dataSource, type.context).binding(type))

    @Test
    fun `a list consumed slowly holds no connection while it waits`(): Unit = runBlocking {
        // Finding A2-9: the rows were emitted inside the transaction, so a slow consumer held a pooled connection.
        val schema = given(orders()).schema
        val container = WowContainers.postgres
        val config = HikariConfig().apply {
            jdbcUrl = container.jdbcUrl
            username = container.username
            password = container.password
            maximumPoolSize = 1
            connectionTimeout = POOL_TIMEOUT_MS
        }
        HikariDataSource(config).use { pool ->
            val backend = checkNotNull(PostgresSnapshotQueryStorage(pool, type.context).binding(type)).backend
            val first = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            val reading = async(Dispatchers.Default) {
                backend.stream(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).map {
                    first.complete(Unit)
                    gate.await()
                }.toList()
            }
            withTimeout(TIMEOUT_MS) { first.await() }
            // The pool's one connection is free while the consumer waits.
            backend.countBounded(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema)).count
                .assert().isEqualTo(orders().size.toLong())
            gate.complete(Unit)
            withTimeout(TIMEOUT_MS) { reading.await() }.size.assert().isEqualTo(orders().size)
        }
    }

    private companion object {
        const val POOL_TIMEOUT_MS = 1_000L
        const val TIMEOUT_MS = 10_000L
    }
}
