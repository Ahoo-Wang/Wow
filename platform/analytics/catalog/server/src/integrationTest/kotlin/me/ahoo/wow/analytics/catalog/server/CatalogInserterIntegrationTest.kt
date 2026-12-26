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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/** Who may insert into `wow_catalog`, as a server that may create accounts lists its grants. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CatalogInserterIntegrationTest {
    private val container =
        WowContainers.newClickHouse().withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1").also { it.start() }
    private val client = clientOf(container.username, container.password)

    private fun clientOf(user: String, password: String): Client =
        Client.Builder().addEndpoint(container.httpUrl).setUsername(user).setPassword(password).build()

    private fun execute(vararg statements: String) =
        statements.forEach { client.execute(it).get(1, TimeUnit.MINUTES).close() }

    @AfterAll
    fun close() {
        client.close()
        container.stop()
    }

    @Test
    fun `the accounts that hold INSERT by any kind of grant should be warned of, with SELECT on the grants alone`(): Unit =
        runBlocking {
            execute(
                "CREATE DATABASE dw",
                "CREATE DATABASE other",
                "CREATE TABLE dw.wow_catalog (a Int32, b Int32) ENGINE = MergeTree ORDER BY a",
            )
            val grants = mapOf(
                "sink" to "INSERT ON dw.*",
                "table_grant" to "INSERT ON dw.wow_catalog",
                "column_grant" to "INSERT(a) ON dw.wow_catalog",
                "server_grant" to "INSERT ON *.*",
                "wildcard" to "INSERT ON dw.wow*",
                "option_revoked" to "INSERT ON dw.* TO option_revoked WITH GRANT OPTION",
                "revoked" to "INSERT ON *.*",
                "reader" to "SELECT ON dw.*",
                "elsewhere" to "INSERT ON other.*",
            )
            grants.forEach { (user, grant) ->
                execute(
                    "CREATE USER $user IDENTIFIED BY '$user'",
                    if (" TO " in grant) "GRANT $grant" else "GRANT $grant TO $user"
                )
            }
            execute(
                "GRANT SELECT ON other.wow_catalog TO reader",
                "REVOKE INSERT ON dw.wow_catalog FROM revoked",
                "REVOKE GRANT OPTION FOR INSERT ON dw.wow_catalog FROM option_revoked",
                "CREATE ROLE writers",
                "GRANT INSERT ON dw.* TO writers",
                "CREATE ROLE team",
                "GRANT writers TO team",
                "CREATE USER member IDENTIFIED BY 'member'",
                "GRANT team TO member",
            )
            clientOf("reader", "reader").use { reader ->
                val watcher = CatalogInserterWatcher(
                    reader,
                    listOf("dw", "other"),
                    setOf("sink", container.username),
                    testCatalogServerLaunch,
                )
                watcher.look().single().assert().contains("checks nothing")
                execute("GRANT SELECT ON system.grants TO reader", "GRANT SELECT ON system.role_grants TO reader")
                watcher.look().single().assert()
                    .contains(
                        "trusted-writers: [column_grant, member, option_revoked, server_grant, table_grant] may insert into it"
                    )
                    .contains("[wildcard] perhaps")
                watcher.look().assert().isEmpty()
            }
        }
}
