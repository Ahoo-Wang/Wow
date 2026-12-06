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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * #8088 on PostgreSQL, for a store's account that lacks a grant: a privilege missing while the store makes sure of a
 * type's table (`42501` from the check), or a statement PostgreSQL refused for a privilege (`42501` at the write) on a
 * type whose table the account may not insert into, refuses that type alone: thrown by an append of it, answered
 * [AppendOutcome.Unwritable] for its streams in a group, whose other types commit. A `42501` no type's table grant
 * explains (row-level security, the partition counters) keeps its unknown answer.
 *
 * Each test has a schema and a role of its own, which the admin's connections act as (`SET ROLE`): the admin creates
 * the log and the tables a test names, and grants the role the format table, the counters and the registry in full.
 */
class PostgresTypeGrantRefusalTest : PostgresLogFixtures() {
    private val order = AggregateType(CONTEXT, ORDER)
    private val refund = AggregateType(CONTEXT, REFUND)
    private val cart = AggregateType(CONTEXT, CART)

    @Test
    fun `a table the account may not create under ddl auto refuses its type alone and the group commits the others`() =
        withAccount(mapOf(ORDER to ALL)) { account ->
            runBlocking {
                val log = account.open(Ddl.AUTO)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                alone.message.assert().startsWith(
                    "The store's account may not make sure of the log table ${baseOf(REFUND)} of the aggregate " +
                        "$REFUND in $CONTEXT ("
                )
                alone.message.assert().doesNotContain("r-x-1", "r-z-1")
                alone.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                outcomes[1].assertRefusedAs(alone)
                ((outcomes[1] as AppendOutcome.Unwritable).cause as IllegalStateException).deniedState()
                    .assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                account.exists(REFUND).assert().isFalse()
            }
        }

    @Test
    fun `a table the account may not insert into refuses its type alone at the write and the group commits the others`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                alone.message.assert().isEqualTo(lacking(REFUND))
                outcomes[1].assertRefusedAs(alone)
                account.rows(REFUND).assert().isEqualTo(0)
            }
        }

    @Test
    fun `a table the account may not read refuses its type alone, naming SELECT`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "INSERT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                alone.message.assert().isEqualTo(lacking(REFUND, "SELECT"))
                outcomes[1].assertRefusedAs(alone)
                account.rows(REFUND).assert().isEqualTo(0)
            }
        }

    @Test
    fun `under ddl none a re-read of a missing table that fails leaves the chunk and an append alone unknown`() =
        withAccount(mapOf(ORDER to ALL)) { account ->
            runBlocking {
                // Once a statement met no table, the third existence read on: past the two of the tables' check again,
                // the ones that would refuse the missing table. The call sends again once, then answers as main.
                var armed = false
                var reads = 0
                val failing = onPrepare(account.dataSource) { sql ->
                    if ("INSERT INTO" in sql) armed = true
                    if (armed && "to_regclass" in sql && ++reads >= 3) {
                        throw SQLException("The table is not read.", "XX000")
                    }
                }
                val log = account.open(Ddl.NONE, failing)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
                // Alone, one existence read of the table's check comes before the one that would refuse it.
                reads = 1
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `two of three types without INSERT are each refused, and the third commits`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE", CART to "SELECT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(
                    stream(refund.ref("t", "x"), 1),
                    stream(order.ref("t", "a"), 1),
                    stream(cart.ref("t", "c"), 1),
                    stream(refund.ref("t", "x"), 2),
                    stream(order.ref("t", "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                listOf(1, 4).forEach { at ->
                    outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
                }
                val refundAlone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                val cartAlone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(cart.ref("t", "z"), 1)) }
                }
                refundAlone.message.assert().isEqualTo(lacking(REFUND))
                cartAlone.message.assert().isEqualTo(lacking(CART))
                listOf(0, 3).forEach { outcomes[it].assertRefusedAs(refundAlone) }
                outcomes[2].assertRefusedAs(cartAlone)
            }
        }

    @Test
    fun `a type without INSERT in a later chunk is refused alone, after the first chunk committed`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                val first = (1..STATEMENT_STREAMS).map { stream(order.ref("t", "a$it"), 1) }
                val second = listOf(stream(refund.ref("t", "x"), 1), stream(order.ref("t", "b"), 1))

                val outcomes = log.appendAll((first + second).map { Append.of(it) })

                outcomes.filterIndexed { at, _ -> at != STATEMENT_STREAMS }
                    .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
                log.read(second[1].ref).toList().single().version.assert().isEqualTo(1)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                outcomes[STATEMENT_STREAMS].assertRefusedAs(alone)
                log.head(0).assert().isEqualTo(STATEMENT_STREAMS + 1L)
            }
        }

    @Test
    fun `a grant given back before the grants are read leaves the chunk unknown, not thrown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val read = AtomicInteger()
                val granting = onGrantRead(account.dataSource) {
                    read.incrementAndGet()
                    account.admin("GRANT INSERT ON TABLE ${account.schema}.${logOf(REFUND)} TO ${account.role}")
                }
                val log = account.open(Ddl.VALIDATE, granting)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
                read.get().assert().isGreaterThan(0)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `a read of the grants that fails leaves the chunk and an append alone unknown, not thrown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                val read = AtomicInteger()
                val failing = onGrantRead(account.dataSource) {
                    read.incrementAndGet()
                    throw SQLException("The grants are not read.", "XX000")
                }
                val log = account.open(Ddl.VALIDATE, failing)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                read.get().assert().isGreaterThan(1)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `a row-level security refusal with every grant present leaves the chunk and an append alone unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL)) { account ->
            runBlocking {
                val table = "${account.schema}.${logOf(REFUND)}"
                account.admin("ALTER TABLE $table ENABLE ROW LEVEL SECURITY")
                account.admin("ALTER TABLE $table FORCE ROW LEVEL SECURITY")
                val log = account.open(Ddl.VALIDATE)
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { outcome ->
                    outcome.assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                    outcome.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                }
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                account.rows(REFUND).assert().isEqualTo(0)
                log.read(group[0].ref).toList().assert().isEmpty()
            }
        }

    @Test
    fun `the partition counters denied leave the chunk and an append alone unknown`() =
        withAccount(mapOf(ORDER to ALL, REFUND to ALL)) { account ->
            runBlocking {
                val log = account.open(Ddl.VALIDATE)
                log.append(stream(order.ref("t", "w"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                val counters = PostgresEventLogTables(CONTEXT).partitions
                account.admin("REVOKE UPDATE ON TABLE ${account.schema}.$counters FROM ${account.role}")
                val group = listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1))

                val outcomes = log.appendAll(group.map { Append.of(it) })

                outcomes.forEach { outcome ->
                    outcome.assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                    outcome.deniedState().assert().isEqualTo(INSUFFICIENT_PRIVILEGE)
                }
                log.append(stream(refund.ref("t", "z"), 1)).assert().isInstanceOf(AppendOutcome.Unknown::class.java)
                log.head(0).assert().isEqualTo(1L)
            }
        }

    @Test
    fun `a type without INSERT met while a definitely aborted group is appended one by one is refused there`() =
        withAccount(mapOf(ORDER to ALL, REFUND to "SELECT, UPDATE")) { account ->
            runBlocking {
                // A NUL PostgreSQL refuses in a text column fails the group's statement before its privileges are
                // checked: a definite abort, after which each stream is appended alone.
                val log = account.open(Ddl.VALIDATE)
                val refused = stream(order.ref("t", "n"), 1)
                    .let { it.copyWith(commandType = it.commandType + "\u0000") }
                val group = listOf(
                    stream(order.ref("t", "a"), 1),
                    refused,
                    stream(refund.ref("t", "x"), 1),
                    stream(refund.ref("t", "x"), 2),
                    stream(order.ref("t", "b"), 1),
                )

                val outcomes = log.appendAll(group.map { Append.of(it) })

                listOf(0, 4).forEach { at ->
                    outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                    log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
                }
                outcomes[1].assert().isInstanceOf(AppendOutcome.Rejected::class.java)
                val alone = assertThrows<IllegalStateException> {
                    runBlocking { log.append(stream(refund.ref("t", "z"), 1)) }
                }
                listOf(2, 3).forEach { outcomes[it].assertRefusedAs(alone) }
            }
        }

    /**
     * Runs [block] with an account of a schema of its own: the admin made the log and the tables of [tables]' aggregates,
     * granting each its privileges, and every privilege on the format table, the counters and the registry.
     */
    private fun withAccount(tables: Map<String, String>, block: (Account) -> Unit) {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(SUFFIX_LENGTH)
        val schema = "refusal_$suffix"
        val role = "wow_refusal_$suffix"
        executeAsAdmin("CREATE SCHEMA $schema")
        executeAsAdmin("CREATE ROLE $role")
        val adminPool = schemaPool(schema, WowContainers.postgres.username, WowContainers.postgres.password)
        try {
            PostgresEventLog(adminPool, CONTEXT, PARTITIONS).also { log ->
                log.createSchema()
                tables.keys.forEach { log.createTable(it) }
            }
            val names = PostgresEventLogTables(CONTEXT)
            executeAsAdmin("GRANT USAGE ON SCHEMA $schema TO $role")
            executeAsAdmin("GRANT SELECT, INSERT, UPDATE ON TABLE $schema.${PostgresFormat.TABLE} TO $role")
            executeAsAdmin("GRANT SELECT, INSERT, UPDATE ON TABLE $schema.${names.partitions} TO $role")
            executeAsAdmin("GRANT SELECT, INSERT, UPDATE ON TABLE $schema.${PostgresEventLogTables.REGISTRY} TO $role")
            tables.forEach { (aggregate, grant) ->
                executeAsAdmin("GRANT $grant ON TABLE $schema.${logOf(aggregate)} TO $role")
            }
            // Connected as the admin, then acting as the role: the suite's other pools may hold every connection slot
            // but the superusers' reserved ones, and the role's privileges are what PostgreSQL checks either way.
            rolePool(schema, role).use { rolePool -> block(Account(schema, role, rolePool)) }
        } finally {
            adminPool.close()
            executeAsAdmin("DROP SCHEMA IF EXISTS $schema CASCADE")
            executeAsAdmin("DROP ROLE IF EXISTS $role")
        }
    }

    private inner class Account(val schema: String, val role: String, val dataSource: DataSource) {
        /** The log as the account opens it under [ddl], through [through]. */
        fun open(ddl: Ddl, through: DataSource = dataSource): PostgresEventLog =
            PostgresEventLog(through, CONTEXT, PARTITIONS, options = PostgresEventLogOptions(ddl = ddl))
                .also { it.createSchema() }

        fun admin(sql: String) = executeAsAdmin(sql)

        /** Whether [aggregate]'s log table exists. */
        fun exists(aggregate: String): Boolean =
            query("SELECT to_regclass('$schema.${logOf(aggregate)}') IS NOT NULL") { it.getBoolean(1) }

        /** The rows of [aggregate]'s log table, as the admin reads them. */
        fun rows(aggregate: String): Int = query("SELECT count(*) FROM $schema.${logOf(aggregate)}") { it.getInt(1) }

        private fun <T> query(sql: String, read: (java.sql.ResultSet) -> T): T =
            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery(sql).use { rows ->
                        rows.next()
                        read(rows)
                    }
                }
            }
    }

    /** [target], whose connections run [before] when a statement reading the table grants is prepared. */
    private fun onGrantRead(target: DataSource, before: () -> Unit): DataSource =
        onPrepare(target) { sql -> if ("has_table_privilege" in sql) before() }

    /** [target], whose connections run [before] with each statement's text as it is prepared. */
    private fun onPrepare(target: DataSource, before: (String) -> Unit): DataSource {
        fun <T : Any> proxy(type: Class<T>, delegate: T): T = type.cast(
            Proxy.newProxyInstance(
                type.classLoader,
                arrayOf(type),
                InvocationHandler { _, method, args ->
                    if (method.name == "prepareStatement") (args?.firstOrNull() as? String)?.let(before)
                    val result = try {
                        method.invoke(delegate, *(args ?: emptyArray()))
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                    if (method.name == "getConnection") proxy(Connection::class.java, result as Connection) else result
                },
            ),
        )
        return proxy(DataSource::class.java, target)
    }

    /** A pool of the admin's connections to [schema], each acting as [role] from its start (`SET ROLE`). */
    private fun rolePool(schema: String, role: String): HikariDataSource =
        schemaPool(schema, WowContainers.postgres.username, WowContainers.postgres.password, "SET ROLE $role")

    private fun schemaPool(schema: String, user: String, password: String, init: String? = null): HikariDataSource {
        val url = WowContainers.postgres.jdbcUrl
        return HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = url + (if ('?' in url) "&" else "?") + "currentSchema=$schema"
                username = user
                this.password = password
                maximumPoolSize = 2
                minimumIdle = 0
                connectionInitSql = init
            },
        )
    }

    private fun executeAsAdmin(sql: String) {
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use { it.execute(sql) }
        }
    }

    private fun logOf(aggregate: String) = PostgresEventLogTables(CONTEXT).aggregate(aggregate).log

    private fun baseOf(aggregate: String) = PostgresEventLogTables(CONTEXT).aggregate(aggregate).base

    /** What an append of [aggregate], whose table the account may read and not insert into, throws. */
    private fun lacking(aggregate: String, privileges: String = "INSERT") =
        "The store's account lacks $privileges on the log table ${baseOf(aggregate)} of the aggregate $aggregate in " +
            "$CONTEXT, which an append of it needs: PostgreSQL refused the append, which wrote nothing. Grant " +
            "$privileges on ${baseOf(aggregate)} to the store's account."

    /** The SQLSTATE of the [SQLException] this failure, or the outcome's, carries. */
    private fun Throwable.deniedState(): String? =
        causesOf(this).filterIsInstance<SQLException>().firstOrNull()?.sqlState

    private fun AppendOutcome.deniedState(): String? = (this as AppendOutcome.Unknown).cause.deniedState()

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private companion object {
        const val CONTEXT = "refusal"
        const val ORDER = "order"
        const val REFUND = "refund"
        const val CART = "cart"
        const val ALL = "SELECT, INSERT, UPDATE"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val SUFFIX_LENGTH = 10

        /** The streams of one statement, as the log cuts a group ([PostgresLogAppender.appendAll]). */
        const val STATEMENT_STREAMS = 1000
    }
}
