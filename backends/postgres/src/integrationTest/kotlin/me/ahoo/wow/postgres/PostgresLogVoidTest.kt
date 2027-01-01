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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.postgresql.util.PSQLException

/**
 * A void of PostgreSQL's log is its row alone (#8491): its position is the one after the table's last void's, read
 * from the rows, so the table is all a void needs. Voids that read the same last position at once are taken in turn,
 * a copy of the rows carries the voids whole, and no `ddl` checks more for them than the table and its format. A void
 * refused at every attempt fails as a busy store.
 */
class PostgresLogVoidTest : PostgresLogFixtures() {
    private val dataSource = PostgresFixture.dataSource

    @Test
    fun `voids of different requests at once on one table each hold a position of their own`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("void")
        val order = AggregateType(ctx, "order")
        val log = PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
        val table = PostgresEventLogTables(ctx).aggregate("order")
        repeat(ROUNDS) { round ->
            // Each round's voids read the same last position: all but one are refused by the position key, and again.
            (1..AT_ONCE).map { n ->
                async(Dispatchers.IO) { log.voidRequest(order.ref("t", "o-$round-$n"), "void-$round-$n", null) }
            }.awaitAll().assert().containsOnly(RequestLookup.Voided.of(null))
        }
        positions(table).assert().isEqualTo((1L..ROUNDS * AT_ONCE).toList())
        log.append(stream("o-0-1", 1, tenant = "t", requestId = "void-0-1", aggregate = order))
            .assert().isEqualTo(AppendOutcome.Voided.of(null))
    }

    @Test
    fun `a copy of a table's rows carries its voids, and the next void takes the position after them`(): Unit =
        runBlocking {
            val source = PostgresFixture.newContext("void")
            val from = PostgresFixture.log(PARTITIONS, source, aggregates = listOf("order"))
            listOf("v-1", "v-2").forEach { id ->
                val voided = from.voidRequest(AggregateType(source, "order").ref("t", id), id, null)
                voided.assert().isEqualTo(RequestLookup.Voided.of(null))
            }
            val copy = PostgresFixture.newContext("void")
            val order = AggregateType(copy, "order")
            val to = PostgresFixture.log(PARTITIONS, copy, aggregates = listOf("order"))
            val table = PostgresEventLogTables(copy).aggregate("order")
            execute("INSERT INTO ${table.log} SELECT * FROM ${PostgresEventLogTables(source).aggregate("order").log}")

            to.append(stream("v-1", 1, tenant = "t", requestId = "v-1", aggregate = order))
                .assert().isEqualTo(AppendOutcome.Voided.of(null))
            to.voidRequest(order.ref("t", "v-3"), "v-3", null).assert().isEqualTo(RequestLookup.Voided.of(null))
            positions(table).assert().containsExactly(1L, 2L, 3L)
        }

    @Test
    fun `validate and none void into a log table that is its CREATE TABLE alone`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("void")
        val order = AggregateType(ctx, "order")
        PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
        val base = PostgresEventLogTables(ctx).aggregate("order").base
        val sequences = dataSource.connection.use { connection ->
            connection.prepareStatement(
                "SELECT count(*) FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace " +
                    "WHERE n.nspname = current_schema() AND c.relkind = 'S' AND c.relname LIKE ?",
            ).use { query ->
                query.setString(1, "%${base.removePrefix(PostgresEventLogTables.PREFIX)}%")
                query.executeQuery().use { rows -> rows.next().let { rows.getLong(1) } }
            }
        }
        sequences.assert().isZero()

        listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val log = PostgresEventLog(dataSource, ctx, PARTITIONS, options = PostgresEventLogOptions(ddl = ddl))
                .also { it.createSchema() }
            log.voidRequest(order.ref("t", "o-$ddl"), "void-$ddl", null).assert().describedAs("$ddl")
                .isEqualTo(RequestLookup.Voided.of(null))
        }
    }

    @Test
    fun `a void whose position is refused at every attempt fails as a busy store, writing nothing`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("void")
            val order = AggregateType(ctx, "order")
            val log = PostgresFixture.log(PARTITIONS, ctx, aggregates = listOf("order"))
            val table = PostgresEventLogTables(ctx).aggregate("order")
            log.voidRequest(order.ref("t", "o-1"), "void-1", null).assert().isEqualTo(RequestLookup.Voided.of(null))
            // An index of the table's own that admits one void alone: every later void's position is refused.
            val oneVoid = PostgresIdentifiers.limited("${table.base}_one_void")
            execute("CREATE UNIQUE INDEX \"$oneVoid\" ON ${table.log} (partition) WHERE partition = -1")

            val busy = assertThrows<StorageBusyException> {
                runBlocking { log.voidRequest(order.ref("t", "o-2"), "void-2", null) }
            }
            // The position key's refusal is in the chain (a coroutine's stack-trace recovery may copy the exception).
            generateSequence(busy as Throwable) { it.cause }.filterIsInstance<PSQLException>().first().sqlState
                .assert().isEqualTo("23505")
            positions(table).assert().containsExactly(1L)
        }

    /** The positions of [table]'s voids, in order. */
    private fun positions(table: AggregateLogTable): List<Long> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT sequence FROM ${table.log} WHERE partition = ${AggregateLogTable.VOID_PARTITION} ORDER BY 1",
            ).use { rows -> generateSequence { if (rows.next()) rows.getLong(1) else null }.toList() }
        }
    }

    /** The check of a row's shape says nothing of its source: a stream and a void each take one, and none. */
    @Test
    fun `streams and voids are written with a source and without one`(): Unit = runBlocking {
        val context = PostgresFixture.newContext("log-source")
        val order = AggregateType(context, "order")
        val log = PostgresFixture.log(1, context, listOf(order.name))
        val table = PostgresEventLogTables(context).aggregate(order.name).log
        listOf("append-0", null).forEachIndexed { n, source ->
            log.voidRequest(
                order.ref("t", "o-$n"),
                "void-$n",
                source
            ).assert().isEqualTo(RequestLookup.Voided.of(source))
            PostgresFixture.dataSource.connection.use { connection ->
                connection.prepareStatement("SELECT source_append_id FROM $table WHERE request_id = ?").use { query ->
                    query.setString(1, "void-$n")
                    query.executeQuery().use { rows ->
                        rows.next().assert().isTrue()
                        rows.getString(1).assert().isEqualTo(source)
                    }
                }
            }
        }
    }

    private companion object {
        const val ROUNDS = 3
        const val AT_ONCE = 6
    }
}
