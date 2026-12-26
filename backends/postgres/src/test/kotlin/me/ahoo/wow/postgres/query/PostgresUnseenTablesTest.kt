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
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.SQLException
import javax.sql.DataSource

/** How a query that missed its table is refused when the store holds it, apart from a database. */
class PostgresUnseenTablesTest {
    private val type = AggregateType("sales", "order")

    /** A DataSource that finds the table asked for, or does not. */
    private fun source(finds: Boolean): DataSource = mockk {
        every { connection } returns mockk(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement(any<String>()) } returns mockk(relaxed = true) {
                every { executeQuery() } returns mockk(relaxed = true) {
                    every { next() } returns true
                    every { getBoolean(1) } returns finds
                }
            }
        }
    }

    private fun refuse(own: DataSource, reads: DataSource) =
        PostgresUnseenTables(PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE), own, reads))
            .refuse(QueryModelRef.Snapshot(type), TABLE)

    @Test
    fun `a table the store holds and its query DataSource does not see should be refused, naming the option`() {
        val refused = assertThrows<QueryDatasetUnavailableException> { refuse(source(true), source(false)) }
        refused.message.assert().contains("[$type]").contains("query-data-source")
    }

    @Test
    fun `a table neither holds, or both do by now, should not be refused`() {
        refuse(source(false), source(false))
        refuse(source(true), source(true))
    }

    @Test
    fun `a store whose queries read its own DataSource should ask it nothing`() {
        val own = source(true)
        refuse(own, own)
        verify(exactly = 0) { own.connection }
    }

    @Test
    fun `a DataSource that cannot be asked should fail the query as unavailable, never leave it empty`() {
        val down = mockk<DataSource> { every { connection } throws SQLException("The database is down.", "08006") }
        assertThrownBy<StorageUnavailableException> { refuse(down, source(false)) }
        assertThrownBy<StorageUnavailableException> { refuse(source(true), down) }
    }

    private companion object {
        const val TABLE = "\"wow_snapshot__sales__order\""
    }
}
