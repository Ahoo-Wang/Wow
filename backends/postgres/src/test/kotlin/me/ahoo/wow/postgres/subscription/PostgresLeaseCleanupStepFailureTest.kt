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

package me.ahoo.wow.postgres.subscription

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.PostgresStore
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/** Verifies [PostgresLeaseStore] emits [NodeStepFailed.Step.LEASE_CLEANUP] when expired member cleanup fails. */
class PostgresLeaseCleanupStepFailureTest {
    private val seen = mutableListOf<NodeStepFailed>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            if (event is NodeStepFailed) seen += event
        }
    }

    @Test
    fun `failing deleteExpired during heartbeat emits LEASE_CLEANUP via StoreConfig observer`(): Unit = runBlocking {
        storeFailingCleanup(SQLException("secret-pg-lease-error", "08006")).use { store ->
            store.heartbeat(membership = "")
            store.heartbeat(membership = "analytics")
        }
        seen.assert().containsExactly(
            NodeStepFailed(NodeStepFailed.Step.LEASE_CLEANUP, "orders", StorageUnavailableException::class.java.name),
            NodeStepFailed(
                NodeStepFailed.Step.LEASE_CLEANUP,
                "orders/analytics",
                StorageUnavailableException::class.java.name,
            ),
        )
    }

    @Test
    fun `an error fatal to the JVM that an exception wraps escapes deleteExpired, untold`() {
        storeFailingCleanup(IllegalStateException("boom", OutOfMemoryError("oom"))).use { store ->
            assertThrows<OutOfMemoryError> {
                runBlocking { store.heartbeat(membership = "") }
            }.message.assert().isEqualTo("oom")
        }
        seen.assert().isEmpty()
    }

    /** A store whose heartbeats are written, and whose deletion of the expired members fails with [failure]. */
    private fun storeFailingCleanup(failure: Exception): PostgresStore {
        val heartbeatStmt = mockk<PreparedStatement>(relaxed = true) {
            every { executeUpdate() } returns 1
        }
        val deleteStmt = mockk<PreparedStatement>(relaxed = true) {
            every { executeUpdate() } throws failure
        }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { isWrapperFor(any()) } returns false
            every { prepareStatement(PostgresLeaseStatements.HEARTBEAT) } returns heartbeatStmt
            every { prepareStatement(PostgresLeaseStatements.DELETE_EXPIRED) } returns deleteStmt
        }
        val dataSource = mockk<DataSource> {
            every { this@mockk.connection } returns connection
        }
        return PostgresStore(
            StoreConfig.of("main", "postgres", ddl = Ddl.AUTO, development = true, observer = observer),
            dataSource,
        )
    }

    private suspend fun PostgresStore.heartbeat(membership: String) {
        leases.heartbeat(
            service = "orders",
            node = "node-1",
            address = "127.0.0.1:8080",
            ttl = 10.seconds,
            groups = setOf("shop"),
            membership = membership,
        )
    }
}
