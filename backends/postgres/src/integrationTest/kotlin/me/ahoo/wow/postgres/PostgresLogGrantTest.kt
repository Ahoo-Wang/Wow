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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * Verifies that a PostgreSQL event log checks `UPDATE` grants on `wow_log_aggregate` and on each existing log table of
 * the types its node walks at startup (#7801), and translates runtime `42501` refusals on `claim`, `advance`, `stamp`
 * and `stampAll` into clear refusals naming the table, grant and type (counterpart to `MongoLogRegistryGrantTest`).
 */
class PostgresLogGrantTest {
    @Test
    fun `an account without UPDATE on the registry is refused at start, while a tool log still appends`() {
        withAccount(registryGrant = "SELECT, INSERT", logGrant = "SELECT, INSERT, UPDATE") { schema, account ->
            val before = registryRows(schema)
            listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                assertThrownBy<IllegalStateException> { account.open(walking = true, ddl = ddl) }
                    .hasMessageContaining("This store's account may not update the registry wow_log_aggregate")
                    .hasMessageContaining(
                        "where the access walks of [$CONTEXT.$ORDER, $CONTEXT.$CART] record their claim"
                    )
                    .hasMessageContaining("Grant the store's account UPDATE on wow_log_aggregate.")
            }
            registryRows(schema).assert().isEqualTo(before)
            // A log no node told what it walks (such as migrate-data) verifies nothing and appends as before.
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    @Test
    fun `an account without UPDATE on an existing log table is refused at start and starts once granted`() {
        withAccount(registryGrant = "SELECT, INSERT, UPDATE", logGrant = "SELECT, INSERT") { schema, account ->
            val orderTable = PostgresEventLogTables(CONTEXT).aggregate(ORDER).base
            val cartTable = PostgresEventLogTables(CONTEXT).aggregate(CART).log
            listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                assertThrownBy<IllegalStateException> { account.open(walking = true, ddl = ddl) }
                    .hasMessageContaining("This store's account may not update the log table $orderTable")
                    .hasMessageContaining(
                        "where the access walk of $CONTEXT.$ORDER and the subscription wow.access stamp"
                    )
                    .hasMessageContaining("Grant the store's account UPDATE on $orderTable")
            }
            // No table created for cart, which has had no append.
            tableExists(schema, cartTable).assert().isFalse()
            // A tool log (no serve) still appends.
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)

            // Grant UPDATE on the log table: the same account now starts cleanly and stamps streams.
            executeAsAdmin("GRANT UPDATE ON TABLE $schema.\"$orderTable\" TO ${account.role}")
            val started = account.open(walking = true, ddl = Ddl.VALIDATE)
            runBlocking {
                started.accessWalks.stamp(
                    AccessStamp(AggregateType(CONTEXT, ORDER).ref("t", "o-1"), mapOf("owner" to "u1"), 2, 1, 1, 2)
                )
            }
                .assert().isEqualTo(1)
        }
    }

    @Test
    fun `an account granted table-level or column-level UPDATE starts cleanly and creates no unappended table`() {
        withAccount(
            registryGrant = "SELECT, INSERT, UPDATE (access_walk)",
            logGrant = "SELECT, INSERT, UPDATE (access, access_version, access_as_of_epoch)",
        ) { schema, account ->
            val cartTable = PostgresEventLogTables(CONTEXT).aggregate(CART).log
            val log = account.open(walking = true, ddl = Ddl.VALIDATE)
            tableExists(schema, cartTable).assert().isFalse()
            val order = AggregateType(CONTEXT, ORDER)
            runBlocking {
                val walk = AccessWalk.first("s1", mapOf(0 to 1L))
                log.accessWalks.replace(order, before = null, after = walk).assert().isTrue()
                log.accessWalks.replace(
                    order,
                    before = walk,
                    after = walk.copy(walked = 1, completed = true)
                ).assert().isTrue()
                log.accessWalks.stamp(
                    AccessStamp(order.ref("t", "o-1"), mapOf("owner" to "u1"), 2, 1, 1, 2)
                ).assert().isEqualTo(1)
            }
        }
    }

    @Test
    fun `a pre-created log table not yet in the registry without UPDATE still refuses start`() {
        withAccount(registryGrant = "SELECT, INSERT, UPDATE", logGrant = "SELECT, INSERT, UPDATE") { schema, account ->
            val cart = PostgresEventLogTables(CONTEXT).aggregate(CART)
            // Operator created cart's table without granting UPDATE (and before any append registered it).
            schemaPool(schema, WowContainers.postgres.username, WowContainers.postgres.password).use { adminPool ->
                adminPool.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        cart.ddl().forEach { statement.execute(it) }
                    }
                }
            }
            executeAsAdmin("GRANT SELECT, INSERT ON TABLE $schema.${cart.log} TO ${account.role}")
            assertThrownBy<IllegalStateException> { account.open(walking = true, ddl = Ddl.VALIDATE) }
                .hasMessageContaining("This store's account may not update the log table ${cart.base}")
                .hasMessageContaining("Grant the store's account UPDATE on ${cart.base}")
        }
    }

    @Test
    fun `revoking UPDATE under a running node fails replace, stamp and stampAll by name`() {
        withAccount(registryGrant = "SELECT, INSERT", logGrant = "SELECT, INSERT") { _, account ->
            val log = account.open(walking = false, ddl = Ddl.VALIDATE)
            val order = AggregateType(CONTEXT, ORDER)
            val orderTable = PostgresEventLogTables(CONTEXT).aggregate(ORDER).base
            val registryRefused = "This store's account may not update the registry wow_log_aggregate"
            val logRefused = "This store's account may not update the log table $orderTable"

            assertThrownBy<IllegalStateException> {
                runBlocking { log.accessWalks.replace(order, null, AccessWalk.first("s1", emptyMap())) }
            }.hasMessageContaining(registryRefused).hasMessageContaining("[$CONTEXT.$ORDER]")
                .hasRootCauseInstanceOf(SQLException::class.java)

            assertThrownBy<IllegalStateException> {
                runBlocking {
                    log.accessWalks.stamp(AccessStamp(order.ref("t", "o-1"), mapOf("owner" to "u1"), 2, 1, 1, 2))
                }
            }.hasMessageContaining(logRefused).hasMessageContaining("$CONTEXT.$ORDER")
                .hasRootCauseInstanceOf(SQLException::class.java)

            assertThrownBy<IllegalStateException> {
                runBlocking {
                    log.accessWalks.stampAll(
                        listOf(AccessStamp(order.ref("t", "o-1"), mapOf("owner" to "u1"), 2, 1, 1, 2))
                    )
                }
            }.hasMessageContaining(logRefused).hasMessageContaining("$CONTEXT.$ORDER")
                .hasRootCauseInstanceOf(SQLException::class.java)
        }
    }

    @Test
    fun `an account without UPDATE on the partition counters table is refused at start and starts once granted`() {
        withAccount(
            registryGrant = "SELECT, INSERT, UPDATE",
            logGrant = "SELECT, INSERT, UPDATE",
            countersGrant = "SELECT",
        ) { schema, account ->
            val tables = PostgresEventLogTables(CONTEXT)
            listOf(Ddl.VALIDATE, Ddl.NONE, Ddl.AUTO).forEach { ddl ->
                assertThrownBy<IllegalStateException> { account.open(walking = false, ddl = ddl) }
                    .hasMessageContaining(
                        "This store's account may not update the partition counters table ${tables.partitionsBase} " +
                            "of $CONTEXT"
                    )
                    .hasMessageContaining("Grant the store's account UPDATE on ${tables.partitionsBase}.")
            }

            // Column-level UPDATE (sequence) satisfies the startup check and allows appends.
            executeAsAdmin("GRANT UPDATE (sequence) ON TABLE $schema.${tables.partitions} TO ${account.role}")
            account.append(ORDER, "o-2").assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
    }

    private fun withAccount(
        registryGrant: String,
        logGrant: String,
        countersGrant: String = "SELECT, INSERT, UPDATE",
        block: (schema: String, account: Account) -> Unit,
    ) {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(SUFFIX_LENGTH)
        val schema = "grant_$suffix"
        val role = "wow_grant_$suffix"
        executeAsAdmin("CREATE SCHEMA $schema")
        executeAsAdmin("CREATE ROLE $role LOGIN PASSWORD '$PASSWORD'")
        val adminPool = schemaPool(schema, WowContainers.postgres.username, WowContainers.postgres.password)
        try {
            val adminLog = PostgresEventLog(adminPool, CONTEXT, PARTITIONS).also { it.createSchema() }
            runBlocking { adminLog.append(stream(ORDER, "o-1")) }
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)

            val tables = PostgresEventLogTables(CONTEXT)
            val orderTable = tables.aggregate(ORDER).log
            executeAsAdmin("GRANT USAGE ON SCHEMA $schema TO $role")
            executeAsAdmin("GRANT SELECT ON TABLE $schema.${PostgresFormat.TABLE} TO $role")
            executeAsAdmin("GRANT $countersGrant ON TABLE $schema.${tables.partitions} TO $role")
            executeAsAdmin("GRANT $registryGrant ON TABLE $schema.${PostgresEventLogTables.REGISTRY} TO $role")
            executeAsAdmin("GRANT $logGrant ON TABLE $schema.$orderTable TO $role")

            schemaPool(schema, role, PASSWORD).use { rolePool ->
                block(schema, Account(rolePool, role))
            }
        } finally {
            adminPool.close()
            executeAsAdmin("DROP SCHEMA IF EXISTS $schema CASCADE")
            executeAsAdmin("DROP ROLE IF EXISTS $role")
        }
    }

    private inner class Account(private val dataSource: DataSource, val role: String) {
        fun open(walking: Boolean, ddl: Ddl): PostgresEventLog =
            PostgresEventLog(dataSource, CONTEXT, PARTITIONS, options = PostgresEventLogOptions(ddl = ddl))
                .also { log ->
                    if (walking) {
                        log.accessWalks.serve(
                            listOf(ORDER, CART).associate { AggregateType(CONTEXT, it) to "" }
                        )
                    }
                    log.createSchema()
                }

        fun append(aggregate: String, id: String): AppendOutcome =
            runBlocking { open(walking = false, ddl = Ddl.VALIDATE).append(stream(aggregate, id)) }
    }

    private fun schemaPool(schema: String, user: String, password: String): HikariDataSource {
        val url = WowContainers.postgres.jdbcUrl
        return HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
                username = user
                this.password = password
                maximumPoolSize = 2
                minimumIdle = 0
            },
        )
    }

    private fun executeAsAdmin(sql: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun tableExists(schema: String, table: String): Boolean =
        PostgresFixture.dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT to_regclass(?) IS NOT NULL").use { query ->
                query.setString(1, "$schema.$table")
                query.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
            }
        }

    private fun registryRows(schema: String): List<String> =
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT context || ':' || aggregate || ':' || coalesce(access_walk::text, 'null') " +
                        "FROM $schema.${PostgresEventLogTables.REGISTRY} ORDER BY context, aggregate",
                ).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }

    private fun stream(aggregate: String, id: String): EventStreamRecord {
        val ref = AggregateType(CONTEXT, aggregate).ref("t", id)
        return EventStreamRecord(
            ref,
            1,
            "c-$id",
            "r-$id",
            "${ref.type}.Act",
            1,
            listOf(EventRecord("${ref.type}.Acted", 1, "{}")),
            Scope.NONE,
            appendId = "append-$id",
        )
    }

    private companion object {
        const val PASSWORD = "grant-test-only"
        const val CONTEXT = "grant"
        const val ORDER = "order"
        const val CART = "cart"
        const val PARTITIONS = 1
        const val SUFFIX_LENGTH = 10
    }
}
