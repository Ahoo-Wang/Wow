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

import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.ledger.PostgresFailureLedger
import me.ahoo.wow.postgres.ledger.PostgresFailureLedgerTables
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.subscription.PostgresCheckpointStore
import me.ahoo.wow.postgres.subscription.PostgresLeaseStore
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.timer.Timer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import javax.sql.DataSource

/**
 * A node under `ddl: none` uses a type whose table nobody made yet, which another node then makes in a format this
 * version does not read (#10880): the node, which goes on running, refuses it at its next use, a write or a read. It
 * asks for the format no more once it found it readable, or the table made without a record.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresNoneLaterFormatTest {
    private val dataSource: HikariDataSource = PostgresFixture.isolated("later")
    private val front: HikariDataSource =
        PostgresFixture.isolated("front", behind = dataSource.connection.use { it.schema })
    private val counted = CountedDataSource(dataSource)
    private val frontCounted = CountedDataSource(front)

    @AfterAll
    fun close() {
        front.close()
        dataSource.close()
    }

    /** A port's table of an aggregate type, how `ddl: auto` makes it with a first write, and the port's [uses] of it. */
    private class Port(
        val name: String,
        val table: String,
        val make: suspend () -> Unit,
        val uses: Map<String, suspend () -> Any?>,
    )

    /** The ports of a context of its own, whose registries a store under `auto` made; `none` runs on [noneSource]. */
    private fun ports(noneSource: DataSource = counted.dataSource): List<Port> {
        val type = AggregateType(PostgresFixture.newContext("later"), "order")
        return listOf(
            logPort(type, noneSource),
            timerPort(type, noneSource),
            reservationPort(type, noneSource),
            snapshotPort(type, noneSource),
        )
    }

    private fun stream(type: AggregateType, id: String) = EventStreamRecord(
        ref = type.ref("t", id),
        version = 1,
        commandId = "c-$id",
        requestId = "r-$id",
        commandType = "$type.Act",
        commitTime = 1,
        events = listOf(EventRecord("$type.Acted", 1, "{}")),
        scope = Scope.NONE,
        appendId = "append-$id",
    )

    private fun logPort(type: AggregateType, noneSource: DataSource): Port {
        val auto = PostgresEventLog(dataSource, type.context, 1).also { it.createSchema() }
        val none = PostgresEventLog(
            noneSource,
            type.context,
            1,
            options = PostgresEventLogOptions(ddl = Ddl.NONE),
        ).also { it.createSchema() }
        return Port(
            "the log",
            PostgresEventLogTables(type.context).aggregate(type.name).base,
            { auto.append(stream(type, "a")) },
            mapOf(
                "read" to { none.read(type.ref("t", "a")).toList() },
                "append" to {
                    val outcome = none.append(stream(type, "b"))
                    if (outcome is AppendOutcome.Unwritable) throw outcome.cause
                },
            ),
        )
    }

    private fun timerPort(type: AggregateType, noneSource: DataSource): Port {
        val auto = PostgresTimerStore(dataSource, type.context).also { it.createSchema() }
        val none = PostgresTimerStore(noneSource, type.context, ddl = Ddl.NONE).also { it.createSchema() }
        val owner = type.ref("t", "a")
        val timer = Timer(
            id = "$owner#k@1",
            owner = owner,
            key = "k",
            version = 1,
            partition = 0,
            rule = ScheduleRule.At(5),
            dueAt = 5,
            target = owner,
            commandType = "$type.Cancel",
            body = "{}",
            sourceRequestId = "req-1",
            sourceAppendId = "append-1",
        )
        return Port(
            "the timers",
            PostgresTimerTables(type.context).aggregate(type.name).base,
            { auto.put(timer) },
            mapOf(
                "find" to { none.find(owner, "k") },
                "due" to { none.due(setOf(0), 10, 10) },
                "put" to { none.put(timer) },
            ),
        )
    }

    private fun reservationPort(type: AggregateType, noneSource: DataSource): Port {
        val scope = ReservationScope.of(type, "t", "name")
        val digest = scope.digestOf("ahoo")
        suspend fun insert(on: PostgresReservationStore) = on.replace(scope, digest, null, "row")
        val none = PostgresReservationStore(noneSource, ddl = Ddl.NONE)
        return Port(
            "the reservations",
            PostgresReservationTables(type.context, type.name).name,
            { insert(PostgresReservationStore(dataSource)) },
            mapOf("read" to { none.read(scope, digest) }, "insert" to { insert(none) }),
        )
    }

    private fun snapshotPort(type: AggregateType, noneSource: DataSource): Port {
        val ref = type.ref("t", "a")
        val snapshot = SnapshotRecord.of(
            ref,
            1,
            "fingerprint",
            """{"id":"a"}""",
            Scope.NONE,
            firstEventTime = 1L,
            lastEventTime = 1L,
            appendId = "append-1",
        )
        val none = PostgresSnapshotStore(noneSource, type.context, ddl = Ddl.NONE)
        return Port(
            "the snapshots",
            PostgresSnapshotTables(type.context, type.name).base,
            { PostgresSnapshotStore(dataSource, type.context).save(snapshot) },
            mapOf("load" to { none.load(ref) }, "save" to { none.save(snapshot) }),
        )
    }

    private fun execute(sql: String, on: DataSource = dataSource): Int =
        on.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }

    private fun record(table: String, version: Int, on: DataSource = dataSource) {
        execute("UPDATE ${PostgresFormat.TABLE} SET version = $version WHERE structure = '$table'", on)
            .assert().describedAs("$table's record").isEqualTo(1)
    }

    /** The statements that ask for a format, or for the table, while [use] runs on [counter]. */
    private suspend fun formatReads(
        counter: CountedDataSource = counted,
        use: suspend () -> Any?,
    ): List<String> {
        val mark = counter.begin()
        use()
        return counter.since(mark).filter { PostgresFormat.TABLE in it || "pg_class" in it }
    }

    @TestFactory
    fun `a table made in a later format after a none store used the type is refused at its next use`():
        List<DynamicTest> = ports().map { port ->
        dynamicTest(port.name) {
            runBlocking {
                // Whatever a use of a table that does not exist answers: a write of it fails.
                port.uses.values.forEach { runCatching { it() } }
                port.make()
                record(port.table, LATER)
                port.uses.forEach { (use, call) ->
                    repeat(2) {
                        runCatching { call() }.exceptionOrNull().assert().describedAs(use)
                            .isInstanceOf(IllegalStateException::class.java)
                            .hasMessageContaining("${port.table} is stored in format $LATER")
                    }
                }
                record(port.table, 1)
                port.uses.forEach { (use, call) ->
                    call()
                    formatReads(use = call).assert().describedAs("$use, once the format was found readable").isEmpty()
                }
            }
        }
    }

    @TestFactory
    fun `a table in a later search_path schema in a later format is refused under none and cached once matching`():
        List<DynamicTest> = ports(frontCounted.dataSource).map { port ->
        dynamicTest("${port.name} (later schema)") {
            runBlocking {
                // #11070: with an empty schema before Wow's schema on search_path, validateRegistered must still find
                // wow_format and the table path-wide under ddl: none, refuse a later format, and cache once matching.
                port.uses.values.forEach { runCatching { it() } }
                port.make()
                record(port.table, LATER)
                port.uses.forEach { (use, call) ->
                    repeat(2) {
                        runCatching { call() }.exceptionOrNull().assert().describedAs(use)
                            .isInstanceOf(IllegalStateException::class.java)
                            .hasMessageContaining("${port.table} is stored in format $LATER")
                    }
                }
                record(port.table, 1)
                port.uses.forEach { (use, call) ->
                    call()
                    formatReads(frontCounted, call).assert()
                        .describedAs("$use, once the format was found readable in later schema")
                        .isEmpty()
                }
            }
        }
    }

    @Test
    fun `under none a foreign format on operational or registry tables in a later schema is refused`() {
        val back = PostgresFixture.isolated("opback")
        val ahead = PostgresFixture.isolated("opfront", behind = back.connection.use { it.schema })
        try {
            val ctx = PostgresFixture.newContext("opformat")
            val ledger = PostgresFailureLedgerTables("wow_failure_ledger")
            PostgresSnapshotStore(back, ctx).also {
                it.createSchema()
                it.createTable("order")
            }
            PostgresFailureLedger(back).createSchema()
            PostgresCheckpointStore(back).createSchema()
            PostgresLeaseStore(back).also {
                it.createSchema()
                it.close()
            }
            listOf(
                PostgresSnapshotTables.TABLES,
                ledger.name,
                PostgresCheckpointStore.TABLE,
                "wow_lease",
            ).forEach { record(it, LATER, on = back) }

            assertThrows<IllegalStateException> {
                PostgresSnapshotStore(ahead, ctx, ddl = Ddl.NONE).createTable("order")
            }.message.assert().contains("${PostgresSnapshotTables.TABLES} is stored in format $LATER")
            assertThrows<IllegalStateException> {
                runBlocking {
                    PostgresSnapshotStore(ahead, ctx, ddl = Ddl.NONE).load(AggregateType(ctx, "order").ref("t", "o-1"))
                }
            }.message.assert().contains("${PostgresSnapshotTables.TABLES} is stored in format $LATER")
            assertThrows<IllegalStateException> {
                PostgresFailureLedger(ahead, ddl = Ddl.NONE).createSchema()
            }.message.assert().contains("${ledger.name} is stored in format $LATER")
            assertThrows<IllegalStateException> {
                PostgresCheckpointStore(ahead, ddl = Ddl.NONE).createSchema()
            }.message.assert().contains("${PostgresCheckpointStore.TABLE} is stored in format $LATER")
            assertThrows<IllegalStateException> {
                PostgresLeaseStore(ahead, ddl = Ddl.NONE).createSchema()
            }.message.assert().contains("wow_lease is stored in format $LATER")

            // A non-table relation (view) in a later schema is also refused under ddl: none.
            execute("CREATE VIEW wow_view_check AS SELECT 1", on = back)
            assertThrows<IllegalStateException> {
                ahead.connection.use { c ->
                    PostgresFormat.validateRegistered(c, Ddl.NONE, listOf("wow_view_check" to 1))
                }
            }.message.assert().contains("wow_view_check exists as a view, not a table")
        } finally {
            ahead.close()
            back.close()
        }
    }

    @TestFactory
    fun `a table whose record is gone, as one made by hand has none, is asked for its format once`(): List<DynamicTest> =
        listOf("current schema" to counted, "later schema" to frontCounted).flatMap { (where, counter) ->
            ports(counter.dataSource).map { port ->
                dynamicTest("${port.name} ($where)") {
                    runBlocking {
                        port.uses.values.forEach { runCatching { it() } }
                        port.make()
                        execute("DELETE FROM ${PostgresFormat.TABLE} WHERE structure = '${port.table}'")
                        port.uses.forEach { (use, call) ->
                            call()
                            formatReads(counter, call).assert()
                                .describedAs("$use of a table without a record ($where)")
                                .isEmpty()
                        }
                    }
                }
            }
        }

    @Test
    fun `under none two wow_format tables on one search_path are refused rather than shadowing a later format`() {
        val back = PostgresFixture.isolated("mixback")
        val backSchema = back.connection.use { it.schema }
        val ahead = PostgresFixture.isolated("mixfront", behind = backSchema)
        val aheadSchema = ahead.connection.use { it.schema }
        try {
            val ctx = PostgresFixture.newContext("mixformat")
            val table = PostgresEventLogTables(ctx).aggregate("order").base
            PostgresEventLog(back, ctx, 1).also {
                it.createSchema()
                it.createTable("order")
            }
            record(table, LATER, on = back)
            // Create an independent wow_format in the earlier schema (no row for back's table).
            execute(
                """
                CREATE TABLE "$aheadSchema".${PostgresFormat.TABLE} (
                    structure text COLLATE "C" PRIMARY KEY,
                    version integer NOT NULL
                )
                """.trimIndent(),
                on = ahead,
            )

            assertThrows<IllegalStateException> {
                ahead.connection.use { c -> PostgresFormat.validateRegistered(c, Ddl.NONE, listOf(table to 1)) }
            }.message.assert().contains(table, backSchema, aheadSchema, "shadowed")

            // Even if the earlier schema's wow_format holds a stale matching record, the ambiguity is still refused.
            execute(
                """INSERT INTO "$aheadSchema".${PostgresFormat.TABLE} (structure, version) VALUES ('$table', 1)""",
                on = ahead,
            )
            assertThrows<IllegalStateException> {
                ahead.connection.use { c -> PostgresFormat.validateRegistered(c, Ddl.NONE, listOf(table to 1)) }
            }.message.assert().contains(table, backSchema, aheadSchema, "shadowed")
        } finally {
            ahead.close()
            back.close()
        }
    }

    @Test
    fun `a service with its own tables and wow_format in its first schema passes beside another schema's wow_format`() {
        val other = PostgresFixture.isolated("other_svc")
        val otherSchema = other.connection.use { it.schema }
        val service = PostgresFixture.isolated("sales_svc", behind = otherSchema)
        try {
            // Service A creates its tables and wow_format in its first schema; Service B later creates its own
            // wow_format in the trailing schema (e.g., public under "$user", public). Service A stays unshadowed.
            val ctx = PostgresFixture.newContext("sales")
            val type = AggregateType(ctx, "order")
            val auto = PostgresEventLog(service, ctx, 1).also {
                it.createSchema()
                it.createTable("order")
            }
            PostgresEventLog(other, PostgresFixture.newContext("other"), 1).createSchema()
            runBlocking {
                auto.append(stream(type, "a")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                listOf(Ddl.NONE, Ddl.VALIDATE, Ddl.AUTO).forEach { ddl ->
                    val opened = PostgresEventLog(service, ctx, 1, options = PostgresEventLogOptions(ddl = ddl))
                    opened.createSchema()
                    opened.read(type.ref("t", "a")).toList().assert().hasSize(1)
                    opened.append(stream(type, "b-$ddl")).assert().isInstanceOf(AppendOutcome.Committed::class.java)
                }
            }
        } finally {
            service.close()
            other.close()
        }
    }

    private companion object {
        /** A format this version of Wow does not read. */
        const val LATER = 2
    }
}
