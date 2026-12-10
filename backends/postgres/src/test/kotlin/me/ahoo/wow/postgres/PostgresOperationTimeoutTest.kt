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

package me.ahoo.wow.postgres

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.spi.store.StoreResources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/**
 * The operation timeout of a PostgreSQL store (#7035): JDBC's network timeout is whole milliseconds in an `Int`, 0 none,
 * so a timeout of zero bounded nothing and a negative one, or one past `Int.MAX_VALUE` milliseconds, failed every
 * borrow in pgjdbc at run time. The store refuses them when it opens, naming the key.
 */
class PostgresOperationTimeoutTest {
    private fun open(
        timeout: String,
        key: String = PostgresStoreProvider.OPERATION_TIMEOUT.key,
    ) = PostgresStoreProvider().open(
        StoreConfig.of(
            name = "app",
            type = PostgresStoreProvider.TYPE,
            options = mapOf(key to timeout),
            resources = StoreResources.of(mapOf("dataSource" to mockk<DataSource>(relaxed = true))),
        ),
    )

    @Test
    fun `an operation timeout that bounds nothing, or past an Int of milliseconds, should refuse the store`() {
        listOf("0s", "-5s", "25d").forEach { refused ->
            val failure = assertThrows<WowConfigurationException> { open(refused).close() }
            failure.key.assert().isEqualTo("wow.stores.app.operation-timeout")
            failure.fix.assert().contains("wow.postgres.operation-timeout")
        }
    }

    @Test
    fun `an operation timeout from a millisecond to an Int of milliseconds should open the store`() {
        listOf("1ms", "24d").forEach { open(it).close() }
    }

    /** The append timeout (#8522) is the network timeout and statement_timeout of an append: the same range. */
    @Test
    fun `an append timeout that bounds nothing, or past an Int of milliseconds, should refuse the store`() {
        val key = PostgresStoreProvider.APPEND_TIMEOUT.key
        listOf("0s", "-5s", "25d").forEach { refused ->
            val failure = assertThrows<WowConfigurationException> { open(refused, key).close() }
            failure.key.assert().isEqualTo("wow.stores.app.append-timeout")
            failure.fix.assert().contains("wow.postgres.append-timeout")
        }
        listOf("1ms", "24d").forEach { open(it, key).close() }
    }

    @Test
    fun `timed data source closes borrowed connection when setting network timeout fails`() {
        val primary = SQLException("broken socket", "08006")
        val closeError = SQLException("close failed", "08003")
        val broken = mockk<Connection>(relaxed = true) {
            every { networkTimeout } returns 0
            every { setNetworkTimeout(any(), any()) } throws primary
            every { close() } throws closeError
        }
        val delegate = mockk<DataSource>(relaxed = true) {
            every { connection } returns broken
            every { getConnection("user", "pass") } returns broken
        }
        val timed = PostgresTimeouts.timed(delegate, 5.seconds)

        val failure = assertThrows<SQLException> { timed.connection }
        (failure as Throwable).assert().isSameAs(primary)
        failure.suppressed.toList().assert().containsExactly(closeError)
        verify(exactly = 1) { broken.close() }

        val credentialed = assertThrows<SQLException> { timed.getConnection("user", "pass") }
        (credentialed as Throwable).assert().isSameAs(primary)
        verify(exactly = 2) { broken.close() }
    }

    @Test
    fun `timed data source closes borrowed connection when reading network timeout fails`() {
        val primary = SQLException("connection closed", "08003")
        val broken = mockk<Connection>(relaxed = true) {
            every { networkTimeout } throws primary
        }
        val delegate = mockk<DataSource>(relaxed = true) { every { connection } returns broken }
        val timed = PostgresTimeouts.timed(delegate, 5.seconds)

        (assertThrows<SQLException> { timed.connection } as Throwable).assert().isSameAs(primary)
        verify(exactly = 1) { broken.close() }
    }

    @Test
    fun `timed data source bounds unbounded and looser connections while keeping tighter timeouts`() {
        val unbounded = mockk<Connection>(relaxed = true) { every { networkTimeout } returns 0 }
        val looser = mockk<Connection>(relaxed = true) { every { networkTimeout } returns 10_000 }
        val tighter = mockk<Connection>(relaxed = true) { every { networkTimeout } returns 2_000 }
        val delegate = mockk<DataSource>(relaxed = true) {
            every { connection } returnsMany listOf(unbounded, looser, tighter)
        }
        val timed = PostgresTimeouts.timed(delegate, 5.seconds)

        timed.connection.assert().isSameAs(unbounded)
        timed.connection.assert().isSameAs(looser)
        timed.connection.assert().isSameAs(tighter)
        verify(exactly = 1) { unbounded.setNetworkTimeout(any(), 5_000) }
        verify(exactly = 1) { looser.setNetworkTimeout(any(), 5_000) }
        verify(exactly = 0) { tighter.setNetworkTimeout(any(), any()) }
    }
}
