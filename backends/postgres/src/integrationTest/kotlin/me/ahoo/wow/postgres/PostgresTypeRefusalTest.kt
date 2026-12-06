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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentLinkedQueue
import javax.sql.DataSource

/**
 * #8088: a refusal of one aggregate type that is definite, found while the store makes sure of the type or at the write,
 * is thrown by an append alone and answered [AppendOutcome.Unwritable] for that type's streams in a group, which commits
 * the other types' streams.
 */
class PostgresTypeRefusalTest : PostgresLogFixtures() {
    @Test
    fun `a type whose table would be the counters' is refused by its name and the group goes on`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("refused")
            val log = PostgresFixture.log(PARTITIONS, context)
            val served = AggregateType(context, ORDER)
            val clashing = AggregateType(context, COUNTERS)
            val alone = assertThrows<IllegalStateException> {
                runBlocking { log.append(stream(clashing.ref("t", "z"), 1), null) }
            }
            val table = PostgresIdentifiers.of("wow_log", context, COUNTERS)
            alone.message.assert().isEqualTo(
                "The log table $table of the aggregate partition in $context would be the log's partition counters " +
                    "table, so the aggregate cannot have one. Rename the aggregate."
            )
            val group = listOf(stream(served.ref("t", "a"), 1), stream(clashing.ref("t", "x"), 1))

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
            outcomes[1].assertRefusedAs(alone)
        }

    @Test
    fun `a type whose table would be the counters' in a later chunk fails alone and later chunks commit`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("refused")
            val log = PostgresFixture.log(PARTITIONS, context)
            val served = AggregateType(context, ORDER)
            val clashing = AggregateType(context, COUNTERS)
            val first = (1..STATEMENT_STREAMS).map { stream(served.ref("t", "a$it"), 1) }
            val second = listOf(stream(clashing.ref("t", "x"), 1), stream(served.ref("t", "b"), 1))

            val outcomes = log.appendAll((first + second).map { Append.of(it) })

            outcomes.filterIndexed { at, _ -> at != STATEMENT_STREAMS }
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            (outcomes[STATEMENT_STREAMS] as AppendOutcome.Unwritable).cause.message.assert()
                .contains("would be the log's partition counters table")
            log.head(0).assert().isEqualTo(STATEMENT_STREAMS + 1L)
        }

    @Test
    fun `a failure of a type's check that is not a missing grant still throws the whole call`(): Unit = runBlocking {
        // A trigger on the registry fails refund's record as its table is made: an error of PostgreSQL's (P0001), not
        // a privilege, in the check, which nothing of the call follows.
        PostgresFixture.isolated("refusal").use { pool ->
            val context = PostgresFixture.newContext("refused")
            val log = PostgresEventLog(pool, context, PARTITIONS).also { log ->
                log.createSchema()
                log.createTable(ORDER)
            }
            pool.connection.use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute(
                        "CREATE FUNCTION refuse_refund() RETURNS trigger LANGUAGE plpgsql AS " +
                            "\$\$ BEGIN RAISE EXCEPTION 'refund is refused' USING ERRCODE = 'P0001'; END \$\$"
                    )
                    statement.execute(
                        "CREATE TRIGGER refuse_refund BEFORE INSERT ON ${PostgresEventLogTables.REGISTRY} " +
                            "FOR EACH ROW WHEN (NEW.aggregate = '$REFUND') EXECUTE FUNCTION refuse_refund()"
                    )
                }
            }
            val served = AggregateType(context, ORDER)
            val failing = AggregateType(context, REFUND)
            val group = listOf(stream(served.ref("t", "a"), 1), stream(failing.ref("t", "x"), 1))

            val thrown = assertThrows<SQLException> { runBlocking { log.appendAll(group.map { Append.of(it) }) } }

            thrown.sqlState.assert().isEqualTo("P0001")
            log.read(group[0].ref).toList().assert().isEmpty()
        }
    }

    @Test
    fun `a clean group and a clean append alone send their statement and nothing else`(): Unit = runBlocking {
        // What the refusals cost a success: nothing, no read of grants (has_any_column_privilege) or of tables
        // (to_regclass).
        val context = PostgresFixture.newContext("counted")
        PostgresFixture.log(PARTITIONS, context, listOf(ORDER, REFUND))
        val counted = Statements(PostgresFixture.dataSource)
        val log = PostgresEventLog(counted.dataSource, context, PARTITIONS).also { it.createSchema() }
        val order = AggregateType(context, ORDER)
        val refund = AggregateType(context, REFUND)
        listOf(order, refund).forEach { type ->
            log.append(stream(type.ref("t", "w"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

        counted.sent.clear()
        log.appendAll(listOf(stream(order.ref("t", "a"), 1), stream(refund.ref("t", "x"), 1)).map { Append.of(it) })
            .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
        val group = counted.sent.toList()
        counted.sent.clear()
        log.append(stream(order.ref("t", "b"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val alone = counted.sent.toList()

        group.size.assert().describedAs(group.toString()).isEqualTo(1)
        alone.size.assert().describedAs(alone.toString()).isEqualTo(1)
        (group + alone).filter { "has_any_column_privilege" in it || "to_regclass" in it }.assert().isEmpty()
    }

    @Test
    fun `under ddl none a table missing at the write refuses its type alone and the group commits the others`(): Unit =
        runBlocking {
            val context = PostgresFixture.newContext("refused")
            PostgresFixture.log(PARTITIONS, context, listOf(ORDER))
            val log = PostgresFixture.log(PARTITIONS, context, options = PostgresEventLogOptions(ddl = Ddl.NONE))
            val served = AggregateType(context, ORDER)
            val missing = AggregateType(context, REFUND)
            val group = listOf(
                stream(served.ref("t", "a"), 1),
                stream(missing.ref("t", "x"), 1),
                stream(missing.ref("t", "x"), 2),
                stream(served.ref("t", "b"), 1),
            )

            val outcomes = log.appendAll(group.map { Append.of(it) })

            listOf(0, 3).forEach { at ->
                outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
            }
            val alone = assertThrows<IllegalStateException> {
                runBlocking { log.append(stream(missing.ref("t", "z"), 1), null) }
            }
            val table = PostgresIdentifiers.of("wow_log", context, REFUND)
            alone.message.assert().isEqualTo(
                "The log table $table of the aggregate $REFUND in $context does not exist, and the store did not " +
                    "create it: PostgreSQL refused the append, which wrote nothing. Create the table first, or open " +
                    "the log under ddl auto."
            )
            listOf(1, 2).forEach { outcomes[it].assertRefusedAs(alone) }
        }

    /** [target] recording each statement its connections prepare, and each plain statement they create. */
    private class Statements(target: DataSource) {
        val sent = ConcurrentLinkedQueue<String>()
        val dataSource: DataSource = proxy(DataSource::class.java, target)

        private fun <T : Any> proxy(type: Class<T>, delegate: T): T = type.cast(
            Proxy.newProxyInstance(
                type.classLoader,
                arrayOf(type),
                InvocationHandler { _, method, args ->
                    when (method.name) {
                        "prepareStatement", "prepareCall" -> sent += args?.firstOrNull() as? String ?: ""
                        "createStatement" -> sent += "createStatement"
                    }
                    val result = try {
                        method.invoke(delegate, *(args ?: emptyArray()))
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                    if (method.name == "getConnection") proxy(Connection::class.java, result as Connection) else result
                },
            ),
        )
    }

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private companion object {
        const val ORDER = "order"
        const val REFUND = "refund"

        /** The aggregate whose table would take the counter table's name. */
        const val COUNTERS = "partition"

        /** The streams of one statement, as the log cuts a group ([PostgresLogAppender.appendAll]). */
        const val STATEMENT_STREAMS = 1000
    }
}
