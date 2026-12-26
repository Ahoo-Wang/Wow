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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ServerException
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.time.Duration
import java.util.concurrent.CompletableFuture

class CatalogInserterWatcherTest {
    private var grants = ""
    private var roles = ""
    private var catalogDatabases = """{"database":"db"}"""
    private var refused: Exception? = null
    private val seenSql = mutableListOf<String>()
    private val client = mockk<Client> {
        every { query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) } answers {
            val sql = firstArg<String>()
            seenSql += sql
            val refusal = refused
            if (refusal != null) {
                CompletableFuture.failedFuture(refusal)
            } else {
                responseOf(
                    when {
                        "system.grants" in sql -> grants
                        "system.role_grants" in sql -> roles
                        "EXISTS TABLE" in sql -> """{"result":0}"""
                        else -> catalogDatabases
                    },
                )
            }
        }
    }

    private fun responseOf(body: String): CompletableFuture<QueryResponse> {
        val response = mockk<QueryResponse>(relaxed = true)
        every { response.inputStream } returns ByteArrayInputStream(body.toByteArray())
        return CompletableFuture.completedFuture(response)
    }

    private fun grant(user: String, database: String = "db") =
        """{"user_name":"$user","role_name":null,"database":"$database","table":null,"column":null,"is_partial_revoke":0}"""

    @Test
    fun `it should warn of each set of accounts outside the trusted writers once`(): Unit = runBlocking {
        val watcher = CatalogInserterWatcher(client, listOf("db", "none"), setOf("sink"), testCatalogServerLaunch)
        grants = grant("sink")
        watcher.look().assert().isEmpty()
        grants = listOf(grant("sink"), grant("etl"), grant("wide", "d")).joinToString("\n")
        watcher.look().single().assert()
            .contains(
                "db.wow_catalog is open to accounts outside wow.analytics.catalog.trusted-writers: [etl] may " +
                    "insert into it, and [wide] perhaps"
            ).doesNotContain("[sink")
        watcher.healthSnapshot().assert().isEqualTo(
            CatalogInserterWatcher.HealthSnapshot(
                grantsReadable = true,
                grantsError = null,
                warnedDatabases = listOf("db"),
            ),
        )
        watcher.look().assert().isEmpty()
        // Health still reports the warned database even when the duplicate warning log is suppressed.
        watcher.healthSnapshot().warnedDatabases.assert().containsExactly("db")
        grants = listOf(grant("sink"), grant("wide", "d")).joinToString("\n")
        watcher.look().single().assert().contains("[wide] perhaps")
        // Nobody else now, and the same account again later: a warning of its own.
        grants = grant("sink")
        watcher.look().assert().isEmpty()
        watcher.healthSnapshot().warnedDatabases.assert().isEmpty()
        grants = listOf(grant("sink"), grant("etl")).joinToString("\n")
        watcher.look().single().assert().contains("[etl]")
        watcher.healthSnapshot().warnedDatabases.assert().containsExactly("db")
    }

    @Test
    fun `it should follow the roles and what is taken out of a grant`(): Unit = runBlocking {
        val all = """"database":null,"table":null,"column":null"""
        grants = listOf(
            """{"user_name":null,"role_name":"writers","database":"db","table":"wow_catalog","column":null,"is_partial_revoke":0}""",
            """{"user_name":"but","role_name":null,$all,"is_partial_revoke":0}""",
            """{"user_name":"but","role_name":null,"database":"db","table":null,"column":null,"is_partial_revoke":1}""",
        ).joinToString("\n")
        roles = """{"user_name":"member","role_name":null,"granted_role_name":"writers"}"""
        CatalogInserterWatcher(client, listOf("db"), setOf("sink"), testCatalogServerLaunch).look().single().assert()
            .contains("trusted-writers: [member] may insert into it.")
    }

    @Test
    fun `it should say once that it may not read the grants, and look again`(): Unit = runBlocking {
        val watcher = CatalogInserterWatcher(client, listOf("db"), setOf("sink"), testCatalogServerLaunch)
        refused = IllegalStateException("query", ServerException(497, "Not enough privileges", 403, "q"))
        watcher.look().single().assert().contains("checks nothing").contains("system.role_grants")
        watcher.healthSnapshot().assert().isEqualTo(
            CatalogInserterWatcher.HealthSnapshot(grantsReadable = false, grantsError = "ACCESS_DENIED"),
        )
        watcher.look().assert().isEmpty()
        watcher.healthSnapshot().grantsReadable.assert().isFalse()
        // The server gone is another reason, and a refusal after it one again.
        refused = IllegalStateException("Connection refused")
        watcher.look().single().assert().contains("did not answer").contains("Connection refused")
        watcher.healthSnapshot().assert().isEqualTo(
            CatalogInserterWatcher.HealthSnapshot(
                grantsReadable = false,
                grantsError = IllegalStateException::class.java.name,
            ),
        )
        refused = IllegalStateException("query", ServerException(497, "Not enough privileges", 403, "q"))
        watcher.look().single().assert().contains("system.role_grants")
        watcher.look().assert().isEmpty()
        refused = null
        grants = grant("etl")
        watcher.look().single().assert().contains("[etl]")
        watcher.healthSnapshot().assert().isEqualTo(
            CatalogInserterWatcher.HealthSnapshot(
                grantsReadable = true,
                grantsError = null,
                warnedDatabases = listOf("db"),
            ),
        )
        refused = IllegalStateException("query", ServerException(497, "Not enough privileges", 403, "q"))
        watcher.look().single().assert().contains("checks nothing")
        // A look cancelled says nothing of the grants.
        refused = CancellationException("stopped")
        assertThrows<CancellationException> { watcher.look() }
    }

    @Test
    fun `it should ask nothing while no writer is trusted, and look as long as it runs`() {
        runBlocking {
            CatalogInserterWatcher(client, listOf("db"), emptySet(), testCatalogServerLaunch).look()
        }.assert().isEmpty()
        verify(exactly = 0) { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) }
        val watcher =
            CatalogInserterWatcher(client, listOf("db"), setOf("sink"), testCatalogServerLaunch, Duration.ofMillis(1))
        watcher.stop()
        watcher.isRunning.assert().isFalse()
        watcher.start()
        watcher.isRunning.assert().isTrue()
        verify(
            timeout = 5_000,
            atLeast = 6
        ) { client.query(any<String>(), any<Map<String, Any>>(), any<QuerySettings>()) }
        watcher.stop()
        watcher.isRunning.assert().isFalse()
    }

    @Test
    fun `it should skip grant scans when no configured database has wow_catalog or databases is empty`(): Unit =
        runBlocking {
            val emptyDbs = CatalogInserterWatcher(client, emptyList(), setOf("sink"), testCatalogServerLaunch)
            emptyDbs.look().assert().isEmpty()
            emptyDbs.healthSnapshot().grantsReadable.assert().isNull()
            seenSql.assert().isEmpty()

            catalogDatabases = ""
            val noCatalog = CatalogInserterWatcher(client, listOf("db1", "db2"), setOf("sink"), testCatalogServerLaunch)
            noCatalog.look().assert().isEmpty()
            noCatalog.healthSnapshot().grantsReadable.assert().isNull()
            seenSql.count { "system.tables" in it }.assert().isEqualTo(1)
            seenSql.count { "EXISTS TABLE" in it }.assert().isEqualTo(2)
            seenSql.none { "system.grants" in it || "system.role_grants" in it }.assert().isTrue()
        }
}
