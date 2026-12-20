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
package me.ahoo.wow.clickhouse.query

import com.clickhouse.client.api.Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The listed resource settings of a dataset's statements on a real server ([ClickHouseDatasetOptions.settings]). */
class ClickHouseDatasetSettingsServerTest {
    private val client = ClickHouseContainers.client

    @Test
    fun `every setting accepted is a setting of the server`(): Unit = runBlocking {
        ClickHouseExecutor(client).all(ClickHouseStatement("SELECT name FROM system.settings"))
            .map { it.get("name").stringValue() }
            .assert().containsAll(ClickHouseDatasetOptions.RESOURCE_SETTINGS)
    }

    /** The application's client asks for part of the groups of a query over a limit: the statement's own mode wins. */
    @Test
    fun `a query over a limit fails whatever overflow mode it would run under`(): Unit = runBlocking {
        val container = WowContainers.clickHouse
        val groups = "SELECT number AS bucket FROM numbers(1000000) GROUP BY bucket"
        Client.Builder().addEndpoint(container.httpUrl).setUsername(container.username).setPassword(container.password)
            .serverSetting("group_by_overflow_mode", "any")
            .build().use { partial ->
                partial.queryAll("SELECT count() AS groups FROM ($groups) SETTINGS max_rows_to_group_by = 10")
                    .single().getLong("groups").assert().isLessThan(1_000_000)
                val executor = ClickHouseExecutor(partial, mapOf("max_rows_to_group_by" to "10"))
                val error = assertThrows<Exception> { executor.all(ClickHouseStatement(groups)) }
                generateSequence<Throwable>(error) { it.cause }.any { "TOO_MANY_ROWS" in it.message.orEmpty() }
                    .assert().describedAs(error.toString()).isTrue()
            }
    }
}
