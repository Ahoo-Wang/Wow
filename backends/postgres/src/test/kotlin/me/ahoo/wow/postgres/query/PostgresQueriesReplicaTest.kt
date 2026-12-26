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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.PostgresStoreProvider
import me.ahoo.wow.query.store.StoreQueries
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.facet
import org.junit.jupiter.api.Test
import java.sql.SQLException
import javax.sql.DataSource

/** Unit tests for [PostgresQueries.readsReplica] without a live database. */
class PostgresQueriesReplicaTest {
    private fun source(inRecovery: Boolean): DataSource = mockk {
        every { connection } returns mockk(relaxed = true) {
            every { autoCommit } returns true
            every { prepareStatement("SELECT pg_is_in_recovery()") } returns mockk(relaxed = true) {
                every { executeQuery() } returns mockk(relaxed = true) {
                    every { next() } returns true
                    every { getBoolean(1) } returns inRecovery
                }
            }
        }
    }

    private fun queries(own: DataSource, reads: DataSource): StoreQueries =
        checkNotNull(PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE), own, reads).facet())

    @Test
    fun `same DataSource returns false without querying PostgreSQL`(): Unit = runBlocking {
        val own = source(inRecovery = true)
        queries(own, own).readsReplica().assert().isFalse()
        verify(exactly = 0) { own.connection }
    }

    @Test
    fun `separate query DataSource returns pg_is_in_recovery result`(): Unit = runBlocking {
        queries(source(inRecovery = false), source(inRecovery = false)).readsReplica().assert().isFalse()
        queries(source(inRecovery = false), source(inRecovery = true)).readsReplica().assert().isTrue()
    }

    @Test
    fun `unreachable query DataSource translates SQLException to StorageUnavailableException`() {
        val down = mockk<DataSource> { every { connection } throws SQLException("down", "08006") }
        assertThrownBy<StorageUnavailableException> {
            runBlocking { queries(source(inRecovery = false), down).readsReplica() }
        }
    }
}
