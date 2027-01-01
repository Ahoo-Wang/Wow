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

package me.ahoo.wow.spring.boot

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import me.ahoo.wow.spi.store.Store
import me.ahoo.wow.tck.containers.WowContainers

/** [ScheduledSourceCommitSpec] on PostgreSQL, where a request is unique within its aggregate type and tenant. */
class PostgresScheduledSourceCommitTest : ScheduledSourceCommitSpec() {
    private val dataSource: HikariDataSource by lazy {
        val postgres = WowContainers.postgres
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = postgres.jdbcUrl
                username = postgres.username
                password = postgres.password
                maximumPoolSize = POOL_SIZE
            },
        )
    }

    override fun openStore(): Store = storeOf("postgres", dataSource)

    override fun closeDatabase() = dataSource.close()

    private companion object {
        /** Both nodes' connections. */
        const val POOL_SIZE = 16
    }
}
