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
import me.ahoo.wow.postgres.PostgresFixture
import me.ahoo.wow.tck.containers.WowContainers

/**
 * A database of ICU's `en-US` collation beside the fixture's, created once for the test JVM and read by the snapshot
 * and the events contracts on it ([PostgresIcuLocaleQueryBackendTest], [PostgresIcuLocaleEventQueryBackendTest]).
 * Its pool keeps no connection open while idle (`minimumIdle` 0): Hikari's housekeeper retires an idle one within
 * about half a minute of its ten-second idle timeout, so the pool leaves the container's 100 connections to the other
 * test classes between its own, and closes with the test JVM.
 */
internal object PostgresIcuDatabase {
    private const val DATABASE = "wow_icu_locale"
    private const val POOL_SIZE = 4
    private const val IDLE_TIMEOUT_MS = 10_000L

    val dataSource: HikariDataSource by lazy {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                val exists = statement.executeQuery("SELECT 1 FROM pg_database WHERE datname = '$DATABASE'")
                    .use { it.next() }
                if (!exists) {
                    statement.execute(
                        "CREATE DATABASE $DATABASE TEMPLATE template0 ENCODING 'UTF8' LOCALE 'en_US.utf8' " +
                            "LOCALE_PROVIDER icu ICU_LOCALE 'en-US'",
                    )
                }
            }
        }
        val container = WowContainers.postgres
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = container.jdbcUrl.replace("/${container.databaseName}", "/$DATABASE")
                username = container.username
                password = container.password
                maximumPoolSize = POOL_SIZE
                minimumIdle = 0
                idleTimeout = IDLE_TIMEOUT_MS
            },
        )
    }
}
