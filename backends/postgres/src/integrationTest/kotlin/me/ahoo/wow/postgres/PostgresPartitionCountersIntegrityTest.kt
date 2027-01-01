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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import javax.sql.DataSource
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Partition counter integrity on PostgreSQL (#8746, #8739, #8760):
 * - #8746: starting under `ddl: auto` (and `validate`/`none`) over a dropped or emptied counter table refuses to
 *   initialize counters at sequence 0 when surviving log entries exist;
 * - #8739: `tail(partition)` refuses a partition whose counter row is gone with the same message as `head`;
 * - #8760: a counter table dropped under a running node is refused cleanly as D529 specifies (answered
 *   [AppendOutcome.Unwritable], alone and for every stream in a group) instead of [AppendOutcome.Unknown];
 * - an append to a partition whose counter row alone is gone commits nothing (#8888): the row gives the sequence. It is
 *   answered as a conflict, not refused by name as `head` and `tail` refuse the partition.
 */
class PostgresPartitionCountersIntegrityTest : PostgresLogFixtures() {
    @Test
    fun `ddl auto refuses a dropped counter table under surviving entries and does not recreate it`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("dropped-counters")
            val log = PostgresFixture.log(1, ctx, listOf(ORDER))
            val order = AggregateType(ctx, ORDER)
            for (version in 1..3) {
                log.append(stream("a", version, aggregate = order))
                    .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            }
            val tables = PostgresEventLogTables(ctx)
            execute("DROP TABLE ${tables.partitions}")

            val restarted = PostgresEventLog(PostgresFixture.dataSource, ctx, 1)
            val failure = assertThrows<IllegalStateException> { restarted.createSchema() }
            failure.message.assert()
                .contains(ctx)
                .contains(tables.partitionsBase)
                .contains(tables.aggregate(ORDER).base)
                .contains("partition 0")
                .contains("sequence 3")
                .contains("refusing to initialize counters at sequence 0")
            tableExists(tables.partitionsBase).assert().isFalse()
        }

    @Test
    fun `ddl auto, validate and none refuse an emptied counter table under surviving entries`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("emptied-counters")
        val log = PostgresFixture.log(1, ctx, listOf(ORDER))
        val order = AggregateType(ctx, ORDER)
        for (version in 1..2) {
            log.append(stream("a", version, aggregate = order))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        val tables = PostgresEventLogTables(ctx)
        execute("TRUNCATE TABLE ${tables.partitions}")

        listOf(Ddl.AUTO, Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
            val restarted = PostgresEventLog(
                PostgresFixture.dataSource,
                ctx,
                1,
                options = PostgresEventLogOptions(ddl = ddl),
            )
            assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
                .contains(ctx)
                .contains(tables.partitionsBase)
                .contains(tables.aggregate(ORDER).base)
                .contains("sequence 2")
                .contains("refusing to initialize counters at sequence 0")
            counterCount(tables.partitions).assert().isZero()
        }
    }

    @Test
    fun `ddl auto initializes an emptied counter table when log tables hold no entries or only voids, skipping dropped tables`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("empty-surviving")
            val log = PostgresFixture.log(2, ctx, listOf(ORDER, REFUND))
            val order = AggregateType(ctx, ORDER)
            log.voidRequest(order.ref("t", "a"), "req-void", null)
            val tables = PostgresEventLogTables(ctx)
            execute("DROP TABLE ${tables.aggregate(REFUND).log}")
            execute("DELETE FROM ${tables.partitions}")

            // Validate and none still report the schema-without-counters message when no surviving streams exist.
            listOf(Ddl.VALIDATE, Ddl.NONE).forEach { ddl ->
                assertThrows<IllegalStateException> {
                    PostgresEventLog(PostgresFixture.dataSource, ctx, 2, options = PostgresEventLogOptions(ddl = ddl))
                        .createSchema()
                }.message.assert().contains("its schema was applied without them")
            }

            // Auto initializes counters cleanly when no surviving streams exist.
            val restarted = PostgresEventLog(PostgresFixture.dataSource, ctx, 2)
            restarted.createSchema()
            counterCount(tables.partitions).assert().isEqualTo(2)
            restarted.head(0).assert().isNull()
            restarted.head(1).assert().isNull()
        }

    @Test
    fun `start with fewer partitions refuses a lost trailing counter while higher-partition entries survive`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("lost-trailing")
            val log = PostgresFixture.log(2, ctx, listOf(ORDER))
            val order = AggregateType(ctx, ORDER)
            log.append(stream(refIn(order, 0, "p0"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.append(stream(refIn(order, 1, "p1"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val tables = PostgresEventLogTables(ctx)
            execute("DELETE FROM ${tables.partitions} WHERE partition = 1")

            listOf(false, true).forEach { loseRegistry ->
                if (loseRegistry) {
                    execute("DELETE FROM ${PostgresEventLogTables.REGISTRY} WHERE context = '$ctx'")
                }
                Ddl.entries.forEach { ddl ->
                    val restarted = PostgresEventLog(
                        PostgresFixture.dataSource,
                        ctx,
                        1,
                        options = PostgresEventLogOptions(ddl = ddl),
                    )
                    assertThrows<IllegalStateException>("loseRegistry=$loseRegistry, ddl=$ddl") {
                        restarted.createSchema()
                    }.message.assert()
                        .contains(ctx, tables.partitionsBase, tables.aggregate(ORDER).base, "partition 1", "sequence 1")
                        .contains("refusing to start with 1 partitions")
                }
            }
            counterCount(tables.partitions).assert().isOne()
        }

    @Test
    fun `start with fewer partitions refuses non-contiguous higher counter ids`() {
        val ctx = PostgresFixture.newContext("non-contig")
        PostgresFixture.log(4, ctx, listOf(ORDER))
        val tables = PostgresEventLogTables(ctx)
        execute("DELETE FROM ${tables.partitions} WHERE partition IN (0, 1)")

        Ddl.entries.forEach { ddl ->
            val restarted = PostgresEventLog(
                PostgresFixture.dataSource,
                ctx,
                2,
                options = PostgresEventLogOptions(ddl = ddl),
            )
            assertThrows<IllegalStateException>("$ddl") { restarted.createSchema() }.message.assert()
                .contains(ctx, "4 partitions, not 2")
        }
        counterCount(tables.partitions).assert().isEqualTo(2)
    }

    @Test
    fun `start refuses a missing middle counter under surviving entries even when counter count matches`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("lost-middle")
            val log = PostgresFixture.log(4, ctx, listOf(ORDER))
            val order = AggregateType(ctx, ORDER)
            val p1 = generateSequence(0) { it + 1 }.map { order.ref("t", "p1-$it") }
                .first { Partitioner.partitionOf(it, 4) == 1 }
            val p2 = generateSequence(0) { it + 1 }.map { order.ref("t", "p2-$it") }
                .first { Partitioner.partitionOf(it, 4) == 2 }
            log.append(stream(p1, 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.append(stream(p2, 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val tables = PostgresEventLogTables(ctx)
            execute("DELETE FROM ${tables.partitions} WHERE partition IN (1, 3)")

            listOf(2, 4).forEach { configured ->
                val restarted = PostgresEventLog(PostgresFixture.dataSource, ctx, configured)
                assertThrows<IllegalStateException>("partitions=$configured") { restarted.createSchema() }.message
                    .assert()
                    .contains(ctx, tables.partitionsBase, tables.aggregate(ORDER).base, "partition 1", "sequence 1")
            }
            counterCount(tables.partitions).assert().isEqualTo(2)
        }

    @Test
    fun `start refuses out-of-range partition counter ids`() {
        listOf(-1, Partitioner.SLOTS).forEach { invalid ->
            val ctx = PostgresFixture.newContext("invalid-ctr")
            PostgresFixture.log(1, ctx, listOf(ORDER))
            val tables = PostgresEventLogTables(ctx)
            execute("UPDATE ${tables.partitions} SET partition = $invalid WHERE partition = 0")

            val restarted = PostgresEventLog(PostgresFixture.dataSource, ctx, 1)
            assertThrows<IllegalStateException>("partition=$invalid") { restarted.createSchema() }.message.assert()
                .contains(ctx, tables.partitionsBase, "invalid partition counters")
        }
    }

    @Test
    fun `start refuses a missing middle counter even when the log is empty`() {
        val ctx = PostgresFixture.newContext("empty-middle")
        PostgresFixture.log(4, ctx, listOf(ORDER))
        val tables = PostgresEventLogTables(ctx)
        execute("DELETE FROM ${tables.partitions} WHERE partition = 1")

        val restarted = PostgresEventLog(PostgresFixture.dataSource, ctx, 4)
        assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
            .contains(ctx, tables.partitionsBase, "[1]", "0..3")
    }

    @Test
    fun `start with intact counters refuses a lower partition count without scanning log tables`() {
        val ctx = PostgresFixture.newContext("intact-repart")
        PostgresFixture.log(4, ctx, listOf(ORDER))
        val counted = CountedDataSource(PostgresFixture.dataSource)
        val mark = counted.begin()

        val restarted = PostgresEventLog(counted.dataSource, ctx, 2, options = PostgresEventLogOptions(ddl = Ddl.NONE))
        assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
            .contains(ctx, "4 partitions, not 2")
        val orderTable = PostgresEventLogTables(ctx).aggregate(ORDER).base
        counted.since(mark).count { orderTable in it || "starts_with(c.relname" in it }.assert().isZero()
    }

    @Test
    fun `start under ddl none refuses surviving higher-partition entries in a later search_path schema`(): Unit =
        runBlocking {
            val back = PostgresFixture.isolated("trailing_back")
            val backSchema = back.connection.use { it.schema }
            val front = PostgresFixture.isolated("trailing_front", behind = backSchema)
            try {
                val ctx = PostgresFixture.newContext("trailing-path")
                val order = AggregateType(ctx, ORDER)
                val log = PostgresEventLog(back, ctx, 2).also { it.createSchema() }
                log.append(stream(refIn(order, 1, "p1"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                val tables = PostgresEventLogTables(ctx)
                back.connection.use { connection ->
                    connection.createStatement().use {
                        it.execute("DELETE FROM ${tables.partitions} WHERE partition = 1")
                    }
                }

                val restarted = PostgresEventLog(front, ctx, 1, options = PostgresEventLogOptions(ddl = Ddl.NONE))
                assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
                    .contains(ctx, tables.partitionsBase, tables.aggregate(ORDER).base, "partition 1", "sequence 1")
                    .contains("refusing to start with 1 partitions")

                // Emptying all counters in the later schema also refuses surviving entries under ddl none and auto (#11145).
                back.connection.use { connection ->
                    connection.createStatement().use { it.execute("DELETE FROM ${tables.partitions}") }
                }
                listOf(Ddl.NONE, Ddl.AUTO).forEach { ddl ->
                    val logOnFront = PostgresEventLog(front, ctx, 1, options = PostgresEventLogOptions(ddl = ddl))
                    assertThrows<IllegalStateException>("$ddl") { logOnFront.createSchema() }.message.assert()
                        .contains(ctx, tables.partitionsBase, tables.aggregate(ORDER).base, "partition 1", "sequence 1")
                        .contains("refusing to initialize counters at sequence 0")
                        .doesNotContain("ddl auto writes them")
                }
                back.connection.use { connection ->
                    connection.createStatement().use { stmt ->
                        stmt.executeQuery("SELECT count(*) FROM ${tables.partitions}").use { rows ->
                            rows.next()
                            rows.getInt(1).assert().isZero()
                        }
                    }
                }
            } finally {
                front.close()
                back.close()
            }
        }

    @Test
    fun `start refuses surviving entries in a user schema whose name starts with pg`(): Unit = runBlocking {
        val pgSchema = PostgresFixture.isolated("pgwow")
        try {
            val ctx = PostgresFixture.newContext("pg-prefix")
            val order = AggregateType(ctx, ORDER)
            val log = PostgresEventLog(pgSchema, ctx, 2).also { it.createSchema() }
            log.append(stream(refIn(order, 1, "p1"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val tables = PostgresEventLogTables(ctx)
            pgSchema.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("DELETE FROM ${tables.partitions} WHERE partition = 1")
                }
            }

            val restarted = PostgresEventLog(pgSchema, ctx, 1, options = PostgresEventLogOptions(ddl = Ddl.NONE))
            assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
                .contains(ctx, tables.partitionsBase, tables.aggregate(ORDER).base, "partition 1", "sequence 1")
                .contains("refusing to start with 1 partitions")

            pgSchema.connection.use { connection ->
                connection.createStatement().use { it.execute("DELETE FROM ${tables.partitions}") }
            }
            assertThrows<IllegalStateException> { restarted.createSchema() }.message.assert()
                .contains(ctx, tables.partitionsBase, tables.aggregate(ORDER).base, "partition 1", "sequence 1")
                .contains("refusing to initialize counters at sequence 0")
        } finally {
            pgSchema.close()
        }
    }

    @Test
    fun `tail refuses a partition whose counter row is gone, as head does`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("tail-missing")
        val options = PostgresEventLogOptions(stallWarning = STALL_WARNING)
        val log = PostgresFixture.log(1, ctx, options = options)
        for (version in 1..3) {
            log.append(stream("a", version, aggregate = AggregateType(ctx, ORDER)))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }
        val counters = PostgresEventLogTables(ctx).partitions
        execute("DELETE FROM $counters WHERE partition = 0")
        val missing = "The log of $ctx has no counter of partition 0."

        assertThrownBy<IllegalStateException> { runBlocking { log.head(0) } }.hasMessage(missing)

        val logger = LoggerFactory.getLogger(PostgresEventLog::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val failure = try {
            assertThrows<IllegalStateException> {
                runBlocking { withTimeout(TAIL_WAIT) { log.tail(0).first() } }
            }
        } finally {
            logger.detachAppender(appender)
        }
        failure.message.assert().isEqualTo(missing)
        synchronized(appender) { appender.list.toList() }
            .filter { it.level == Level.WARN && ctx in it.formattedMessage }
            .assert().isEmpty()
    }

    @Test
    fun `tail refuses a partition without its counter row even when no log tables are registered`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("tail-empty-missing")
            val log = PostgresFixture.log(1, ctx)
            val counters = PostgresEventLogTables(ctx).partitions
            execute("DELETE FROM $counters WHERE partition = 0")

            val failure = assertThrows<IllegalStateException> {
                runBlocking { withTimeout(TAIL_WAIT) { log.tail(0).first() } }
            }
            failure.message.assert().isEqualTo("The log of $ctx has no counter of partition 0.")
        }

    @Test
    fun `an append to a partition without its counter row is a conflict that commits nothing`(): Unit = runBlocking {
        // The sequence comes from the counter's row, so without it no statement writes: neither the append alone nor a
        // group's, bound as values or as arrays, of one partition or of several. A statement that wrote nothing reads
        // as a version refused, so the outcome is a conflict at the version the stream already follows: the caller is
        // not told that the counter is gone, which MongoDB's append answers as unwritable.
        listOf(PostgresBatches.ARRAYS_ABOVE, 0).forEach { arraysAbove ->
            val ctx = PostgresFixture.newContext("append-missing")
            val log = PostgresFixture.log(2, ctx, options = PostgresEventLogOptions(arraysAbove = arraysAbove))
            val order = AggregateType(ctx, ORDER)
            val held = refIn(order, 0, "held")
            log.append(stream(held, 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val tables = PostgresEventLogTables(ctx)
            execute("DELETE FROM ${tables.partitions} WHERE partition = 0")

            log.append(stream(held, 2)).assert().isEqualTo(AppendOutcome.Conflict(1))
            log.append(stream(refIn(order, 0, "alone"), 1)).assert().isEqualTo(AppendOutcome.Conflict(0))
            log.appendAll(listOf("a", "b").map { Append.of(stream(refIn(order, 0, it), 1)) })
                .assert().containsExactly(AppendOutcome.Conflict(0), AppendOutcome.Conflict(0))
            val across = log.appendAll(listOf(0, 1).map { Append.of(stream(refIn(order, it, "across"), 1)) })
            across[0].assert().isEqualTo(AppendOutcome.Conflict(0))
            across[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)

            count("SELECT count(*) FROM ${tables.aggregate(ORDER).log} WHERE partition = 0").assert().isOne()
            count("SELECT count(*) FROM ${tables.aggregate(ORDER).log} WHERE partition = 1").assert().isOne()
            count("SELECT count(*) FROM ${tables.partitions}").assert().isOne()
        }
    }

    @Test
    fun `a counter table dropped under a running node is refused cleanly under validate, auto and none`(): Unit =
        runBlocking {
            listOf(Ddl.VALIDATE, Ddl.AUTO, Ddl.NONE).forEach { ddl ->
                assertDroppedCountersRefused(ddl)
            }
        }

    @Test
    fun `a counter table dropped under a running node refuses cross-partition groups bound as values and as arrays`(): Unit =
        runBlocking {
            listOf(PostgresBatches.ARRAYS_ABOVE, 0).forEach { arraysAbove ->
                val ctx = PostgresFixture.newContext("dropped-across")
                PostgresFixture.log(2, ctx, listOf(ORDER, REFUND))
                val log = PostgresFixture.log(
                    2,
                    ctx,
                    options = PostgresEventLogOptions(ddl = Ddl.AUTO, arraysAbove = arraysAbove),
                )
                val order = AggregateType(ctx, ORDER)
                val refund = AggregateType(ctx, REFUND)
                val tables = PostgresEventLogTables(ctx)
                execute("DROP TABLE ${tables.partitions}")

                val alone = log.append(stream(refIn(order, 0, "z"), 1), null).unwritten<IllegalStateException>()
                alone.message.assert()
                    .contains(tables.partitionsBase)
                    .contains(ctx)
                    .contains("does not exist")

                val group = listOf(
                    Append.of(stream(refIn(order, 0, "a"), 1)),
                    Append.of(stream(refIn(refund, 1, "b"), 1)),
                    Append.of(stream(refIn(order, 1, "c"), 1)),
                )
                log.appendAll(group).forEach { it.assertRefusedAs(alone) }
                tableExists(tables.partitionsBase).assert().isFalse()
            }
        }

    @Test
    fun `a counter table dropped after an earlier partition committed leaves the group unknown rather than unwritable`(): Unit =
        runBlocking {
            // Mirror of #8202: a NUL aborts the cross-partition statement; partition 0 commits order's a; the counter
            // table is dropped right before partition 1 runs. Already-committed streams must stay Unknown, not Unwritable.
            val ctx = PostgresFixture.newContext("dropped-after-commit")
            PostgresFixture.log(2, ctx, listOf(ORDER, REFUND))
            val tables = PostgresEventLogTables(ctx)
            var singlePartGroups = 0
            val dropping = onPrepare(PostgresFixture.dataSource) { sql ->
                if ("WITH input (ord, branch," in sql && "part," !in sql && ++singlePartGroups == 2) {
                    execute("DROP TABLE ${tables.partitions}")
                }
            }
            val log = PostgresEventLog(dropping, ctx, 2, options = PostgresEventLogOptions(ddl = Ddl.VALIDATE))
                .also { it.createSchema() }
            val order = AggregateType(ctx, ORDER)
            val refund = AggregateType(ctx, REFUND)
            val nulStream = stream(refIn(order, 0, "n"), 1).let { it.copyWith(commandType = it.commandType + "\u0000") }
            val group = listOf(
                Append.of(stream(refIn(refund, 0, "r"), 1)),
                Append.of(nulStream),
                Append.of(stream(refIn(refund, 1, "s"), 1)),
                Append.of(stream(refIn(order, 1, "b"), 1)),
            )

            val outcomes = log.appendAll(group)
            outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unknown::class.java) }
        }

    private suspend fun assertDroppedCountersRefused(ddl: Ddl) {
        val ctx = PostgresFixture.newContext("dropped-${ddl.name.lowercase()}")
        PostgresFixture.log(PARTITIONS, ctx, listOf(ORDER, REFUND))
        val log = PostgresFixture.log(PARTITIONS, ctx, options = PostgresEventLogOptions(ddl = ddl))
        val order = AggregateType(ctx, ORDER)
        val refund = AggregateType(ctx, REFUND)
        // Warm up cached tables before dropping the counters table.
        log.append(stream(order.ref("t", "w1"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.append(stream(refund.ref("t", "w2"), 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)

        val tables = PostgresEventLogTables(ctx)
        execute("DROP TABLE ${tables.partitions}")

        // A single append is refused with an IllegalStateException naming the counters table.
        val alone = log.append(stream(order.ref("t", "z"), 1), null).unwritten<IllegalStateException>()
        alone.message.assert()
            .contains(tables.partitionsBase)
            .contains(ctx)
            .contains("does not exist")

        // Group of one stream answers Unwritable with the same refusal.
        log.appendAll(listOf(Append.of(stream(order.ref("t", "one"), 1)))).single().assertRefusedAs(alone)

        // Group of multiple types answers Unwritable for every stream with the same refusal.
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(order.ref("t", "a"), 1)),
                Append.of(stream(refund.ref("t", "x"), 1)),
            ),
        )
        outcomes.forEach { it.assertRefusedAs(alone) }
        tableExists(tables.partitionsBase).assert().isFalse()
    }

    private fun refIn(type: AggregateType, partition: Int, prefix: String): AggregateRef =
        generateSequence(0) { it + 1 }.map { type.ref("t", "$prefix$it") }
            .first { Partitioner.partitionOf(it, 2) == partition }

    private fun tableExists(tableName: String): Boolean = PostgresFixture.dataSource.connection.use { connection ->
        PostgresFormat.tableExists(connection, tableName)
    }

    private fun counterCount(quotedTable: String): Int = count("SELECT count(*) FROM $quotedTable")

    private fun count(sql: String): Int = PostgresFixture.dataSource.connection.use { connection ->
        connection.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
    }

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private fun onPrepare(target: DataSource, before: (String) -> Unit): DataSource {
        fun <T : Any> proxy(type: Class<T>, delegate: T): T = type.cast(
            Proxy.newProxyInstance(
                type.classLoader,
                arrayOf(type),
                InvocationHandler { _, method, args ->
                    if (method.name == "prepareStatement") {
                        (args?.firstOrNull() as? String)?.let(before)
                    }
                    val result = try {
                        method.invoke(delegate, *(args.orEmpty()))
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                    if (method.name == "getConnection") proxy(Connection::class.java, result as Connection) else result
                },
            ),
        )
        return proxy(DataSource::class.java, target)
    }

    private companion object {
        const val ORDER = "order"
        const val REFUND = "refund"
        val TAIL_WAIT = 5.seconds
        val STALL_WARNING = 100.milliseconds
    }
}
