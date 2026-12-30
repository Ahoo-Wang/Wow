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

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.tck.containers.WowContainers
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** One PostgreSQL container for the test JVM, and a fresh context (so fresh tables) per log or snapshot store. */
object PostgresFixture {
    private val container get() = WowContainers.postgres

    val dataSource: HikariDataSource by lazy {
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = container.jdbcUrl
                username = container.username
                password = container.password
                maximumPoolSize = POOL_SIZE
            },
        )
    }

    private val contexts = AtomicInteger()

    fun newContext(prefix: String = "tck"): String = "$prefix-${contexts.incrementAndGet()}"

    fun log(
        partitions: Int,
        context: String = newContext(),
        aggregates: Collection<String> = emptyList(),
        options: PostgresEventLogOptions = PostgresEventLogOptions(),
    ): PostgresEventLog = PostgresEventLog(dataSource, context, partitions, options = options).also { log ->
        log.createSchema()
        aggregates.forEach { log.createTable(it) }
    }

    fun snapshotStore(
        context: String = newContext(),
        arraysAbove: Int = PostgresBatches.ARRAYS_ABOVE,
    ): PostgresSnapshotStore = PostgresSnapshotStore(dataSource, context, arraysAbove = arraysAbove).also {
        it.createSchema()
    }

    /**
     * A pool of a schema of its own, named [prefix] and a random suffix, whose tables and registries no other test
     * shares: one its test may drop or change. Its search path ends with the schema [behind], when one is given.
     */
    fun isolated(prefix: String, behind: String? = null): HikariDataSource {
        val schema = prefix + "_" + UUID.randomUUID().toString().replace("-", "").take(SCHEMA_SUFFIX)
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE SCHEMA $schema") }
        }
        val url = container.jdbcUrl
        val path = listOfNotNull(schema, behind).joinToString(",")
        return HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$path"
                username = container.username
                password = container.password
                maximumPoolSize = 2
                minimumIdle = 0
            },
        )
    }

    /** Creates [table] without its format record: the table alone, as Wow does not create it. */
    fun createUnrecorded(table: String, dataSource: DataSource = this.dataSource) {
        dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE \"$table\" (id integer)") }
        }
    }

    /** Moves the recorded format version of [structure] [by] ahead, as a newer Wow would have written it. */
    fun bumpFormat(structure: String, by: Int = 1, dataSource: DataSource = this.dataSource) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE ${PostgresFormat.TABLE} SET version = version + ? WHERE structure = ?",
            ).use { update ->
                update.setInt(1, by)
                update.setString(2, structure)
                check(update.executeUpdate() == 1) { "$structure has no recorded format." }
            }
        }
    }

    private const val POOL_SIZE = 64
    private const val SCHEMA_SUFFIX = 12
}
