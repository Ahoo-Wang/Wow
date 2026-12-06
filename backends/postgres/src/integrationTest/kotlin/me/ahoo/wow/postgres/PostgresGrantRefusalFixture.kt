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
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.tck.containers.WowContainers
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * What the tests of #8088 on PostgreSQL for a store's account that lacks a grant share ([PostgresTypeGrantRefusalTest],
 * [PostgresCrossPartitionGrantRefusalTest]): the account, the statements a test tells apart, and the refusal an append
 * of a type throws.
 *
 * Each test has a schema and a role of its own, which the admin's connections act as (`SET ROLE`): the admin creates
 * the log and the tables a test names, and grants the role the format table, the counters and the registry in full.
 */
abstract class PostgresGrantRefusalFixture : PostgresLogFixtures() {
    protected val order = AggregateType(CONTEXT, ORDER)
    protected val refund = AggregateType(CONTEXT, REFUND)

    /** [target], whose connections add to [kinds] the kind of each append or grant read prepared, then run [before]. */
    protected fun recording(
        target: DataSource,
        kinds: MutableList<String>,
        before: (String) -> Unit = {},
    ): DataSource = onPrepare(target) { sql ->
        kindOf(sql)?.let { kind ->
            kinds += kind
            before(kind)
        }
    }

    /** Which append statement [sql] is, a read of the table grants, or a lookup of a request; null for any other. */
    private fun kindOf(sql: String): String? = when {
        "unnest(?::integer[]" in sql -> ARRAYS
        "WITH input (ord, branch, part," in sql -> ACROSS
        "WITH input (ord, branch," in sql -> GROUP
        "WITH current AS" in sql -> ALONE
        "_privilege(r, " in sql -> GRANTS
        "AND request_id = ?" in sql -> LOOKUP
        else -> null
    }

    /**
     * Runs [block] with an account of a schema of its own: the admin made the log and the tables of [tables]' aggregates,
     * granting each its privileges, and every privilege on the format table, the counters and the registry; the log has
     * [partitions] partitions.
     */
    protected fun withAccount(tables: Map<String, String>, partitions: Int = PARTITIONS, block: (Account) -> Unit) {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(SUFFIX_LENGTH)
        val schema = "refusal_$suffix"
        val role = "wow_refusal_$suffix"
        val adminPool = schemaPool(schema, WowContainers.postgres.username, WowContainers.postgres.password)
        try {
            // Inside the try, so that a schema made before a refused role is dropped with it.
            executeAsAdmin("CREATE SCHEMA $schema")
            executeAsAdmin("CREATE ROLE $role")
            PostgresEventLog(adminPool, CONTEXT, partitions).also { log ->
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
            rolePool(schema, role).use { rolePool -> block(Account(schema, role, rolePool, partitions)) }
        } finally {
            adminPool.close()
            executeAsAdmin("DROP SCHEMA IF EXISTS $schema CASCADE")
            executeAsAdmin("DROP ROLE IF EXISTS $role")
        }
    }

    protected inner class Account(
        val schema: String,
        val role: String,
        val dataSource: DataSource,
        val partitions: Int,
    ) {
        /** The log as the account opens it under [ddl], through [through], binding as arrays above [arraysAbove]. */
        fun open(
            ddl: Ddl,
            through: DataSource = dataSource,
            arraysAbove: Int = PostgresBatches.ARRAYS_ABOVE,
        ): PostgresEventLog = PostgresEventLog(
            through,
            CONTEXT,
            partitions,
            options = PostgresEventLogOptions(ddl = ddl, arraysAbove = arraysAbove),
        ).also { it.createSchema() }

        fun admin(sql: String) = executeAsAdmin(sql)

        /** Whether [aggregate]'s log table exists. */
        fun exists(aggregate: String): Boolean =
            query("SELECT to_regclass('$schema.${logOf(aggregate)}') IS NOT NULL") { it.getBoolean(1) }

        /** The columns of [aggregate]'s log table, quoted and separated by commas, as the admin reads them. */
        fun columns(aggregate: String): String = query(
            "SELECT string_agg(quote_ident(column_name), ', ' ORDER BY ordinal_position) " +
                "FROM information_schema.columns WHERE (quote_ident(table_schema) || '.' || " +
                "quote_ident(table_name))::regclass = '$schema.${logOf(aggregate)}'::regclass"
        ) { it.getString(1) }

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

    /** [target], whose connections run [before] with each statement's text as it is prepared. */
    protected fun onPrepare(target: DataSource, before: (String) -> Unit): DataSource {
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

    protected fun logOf(aggregate: String) = PostgresEventLogTables(CONTEXT).aggregate(aggregate).log

    protected fun baseOf(aggregate: String) = PostgresEventLogTables(CONTEXT).aggregate(aggregate).base

    /** What an append of [aggregate], whose table the account may read and not insert into, throws. */
    protected fun lacking(aggregate: String, privileges: String = "INSERT") =
        "The store's account lacks $privileges on the log table ${baseOf(aggregate)} of the aggregate $aggregate in " +
            "$CONTEXT, which an append of it needs: PostgreSQL refused the append, which wrote nothing. Grant " +
            "$privileges on ${baseOf(aggregate)} to the store's account."

    /** The SQLSTATE of the [SQLException] this failure, or the outcome's, carries. */
    protected fun Throwable.deniedState(): String? =
        causesOf(this).filterIsInstance<SQLException>().firstOrNull()?.sqlState

    protected fun AppendOutcome.deniedState(): String? = (this as AppendOutcome.Unknown).cause.deniedState()

    protected fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    protected companion object {
        const val CONTEXT = "refusal"
        const val ORDER = "order"
        const val REFUND = "refund"
        const val ALL = "SELECT, INSERT, UPDATE"
        const val SUFFIX_LENGTH = 10

        /** The statements [kindOf] tells apart. */
        const val ACROSS = "across"
        const val ARRAYS = "arrays"
        const val GROUP = "group"
        const val ALONE = "alone"
        const val GRANTS = "grants"
        const val LOOKUP = "lookup"
    }
}
