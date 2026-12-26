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

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QuerySchemaUnavailableException
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.VirtualThreads
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds

class PostgresQuerySchemaAdapterTest {
    @Test
    fun `the columns are read on a connection whose commits are not asked about`() {
        val connection = mockk<Connection>(relaxed = true) {
            answersSession(commit = "off", source = "user")
            every { autoCommit } returns true
            every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val context = QuerySchemaContext(QueryModelRef.Snapshot(QueryTestSchemas.TYPE))
        val declaration = querySchema { field("state.name") { types(QueryValueType.STRING) } }
        val adapter = PostgresQuerySchemaAdapter(
            dataSource,
            PostgresSnapshotTables("shop", "order"),
            Dispatchers.Unconfined,
        )

        runBlocking {
            DefaultQueryModelSchemaProvider(
                context,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration)))),
                adapter,
            ).schema()
        }.assert().isNotNull()
        verify(exactly = 1) { connection.prepareStatement(match { "pg_attribute" in it }) }
        verify(exactly = 0) { connection.createStatement() }
    }

    @Test
    fun `query index management, inspection and drop do not ask about synchronous_commit`() {
        val connection = mockk<Connection>(relaxed = true) {
            answersSession(commit = "off", source = "user")
            every { autoCommit } returns true
            every { transactionIsolation } returns Connection.TRANSACTION_READ_COMMITTED
        }
        val dataSource = mockk<DataSource> { every { this@mockk.connection } returns connection }
        val table = "wow_snapshot__shop__order"

        PostgresQueryIndexes.manage(dataSource, Ddl.AUTO, table, emptyList())
        PostgresQueryIndexes.inspect(dataSource, Ddl.VALIDATE, table, emptyList())
        PostgresQueryIndexes.dropUnplanned(dataSource, Ddl.AUTO, table, emptyList()).assert().isEmpty()

        verify(exactly = 0) { connection.createStatement() }
        verify(exactly = 0) { connection.abort(any()) }
    }

    @Test
    fun `a schema read that outlasts operationTimeout fails with StorageUnavailableException cause (#10642)`() {
        val blocked = CountDownLatch(1)
        val dataSource = mockk<DataSource> {
            every { connection } answers {
                blocked.await()
                error("unreachable")
            }
        }
        val adapter = PostgresQuerySchemaAdapter(
            dataSource,
            PostgresSnapshotTables("shop", "order"),
            VirtualThreads.dispatcher,
            operationTimeout = 20.milliseconds,
        )
        try {
            val thrown = assertThrows<QuerySchemaUnavailableException> {
                runBlocking { adapter.facts(LogicalQuerySchema(QueryValueSchema(QueryValueKind.OBJECT))) }
            }
            (thrown.cause is StorageUnavailableException).assert().isTrue()
        } finally {
            blocked.countDown()
        }
    }
}
