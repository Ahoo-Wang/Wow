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
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.reservation.PostgresReservationTables
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.postgres.timer.PostgresTimerStore
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.timer.Timer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import kotlin.time.Duration.Companion.hours

/**
 * A node under `ddl: none` uses a type whose table nobody made yet, which another node then makes in a format this
 * version does not read (#10880): the node, which goes on running, refuses it at its next use, a write or a read. It
 * asks for the format no more once it found it readable, or the table made without a record.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresNoneLaterFormatTest {
    private val dataSource: HikariDataSource = PostgresFixture.isolated("later")
    private val counted = CountedDataSource(dataSource)

    @AfterAll
    fun close() = dataSource.close()

    /** A port's table of an aggregate type, how `ddl: auto` makes it with a first write, and the port's [uses] of it. */
    private class Port(
        val name: String,
        val table: String,
        val make: suspend () -> Unit,
        val uses: Map<String, suspend () -> Any?>,
    )

    /** The ports of a context of its own, whose registries a store under `auto` made. */
    private fun ports(): List<Port> {
        val type = AggregateType(PostgresFixture.newContext("later"), "order")
        return listOf(logPort(type), timerPort(type), reservationPort(type), snapshotPort(type))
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
    )

    private fun logPort(type: AggregateType): Port {
        val auto = PostgresEventLog(dataSource, type.context, 1).also { it.createSchema() }
        val none = PostgresEventLog(
            counted.dataSource,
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

    private fun timerPort(type: AggregateType): Port {
        val auto = PostgresTimerStore(dataSource, type.context).also { it.createSchema() }
        val none = PostgresTimerStore(counted.dataSource, type.context, ddl = Ddl.NONE).also { it.createSchema() }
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

    private fun reservationPort(type: AggregateType): Port {
        val scope = ReservationScope.of(type, "t", "name")
        val digest = scope.digestOf("ahoo")
        suspend fun reserve(on: PostgresReservationStore) =
            on.reserve(scope, digest, type.ref("t", "a"), ReservationAttempt.of("attempt", "request", 1), 1.hours)
        val none = PostgresReservationStore(counted.dataSource, ddl = Ddl.NONE)
        return Port(
            "the reservations",
            PostgresReservationTables(type.context, type.name).name,
            { reserve(PostgresReservationStore(dataSource)) },
            mapOf("find" to { none.find(scope, digest) }, "reserve" to { reserve(none) }),
        )
    }

    private fun snapshotPort(type: AggregateType): Port {
        val ref = type.ref("t", "a")
        val snapshot = SnapshotRecord.of(
            ref,
            1,
            "fingerprint",
            """{"id":"a"}""",
            Scope.NONE,
            firstEventTime = 1L,
            lastEventTime = 1L,
        )
        val none = PostgresSnapshotStore(counted.dataSource, type.context, ddl = Ddl.NONE)
        return Port(
            "the snapshots",
            PostgresSnapshotTables(type.context, type.name).base,
            { PostgresSnapshotStore(dataSource, type.context).save(snapshot) },
            mapOf("load" to { none.load(ref) }, "save" to { none.save(snapshot) }),
        )
    }

    private fun execute(sql: String): Int =
        dataSource.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }

    private fun record(table: String, version: Int) {
        execute("UPDATE ${PostgresFormat.TABLE} SET version = $version WHERE structure = '$table'")
            .assert().describedAs("$table's record").isEqualTo(1)
    }

    /** The statements that ask for a format, or for the table, while [use] runs. */
    private suspend fun formatReads(use: suspend () -> Any?): List<String> {
        val mark = counted.begin()
        use()
        return counted.since(mark).filter { PostgresFormat.TABLE in it || "pg_class" in it }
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
                    formatReads(call).assert().describedAs("$use, once the format was found readable").isEmpty()
                }
            }
        }
    }

    @TestFactory
    fun `a table whose record is gone, as one made by hand has none, is asked for its format once`(): List<DynamicTest> =
        ports().map { port ->
            dynamicTest(port.name) {
                runBlocking {
                    port.uses.values.forEach { runCatching { it() } }
                    port.make()
                    execute("DELETE FROM ${PostgresFormat.TABLE} WHERE structure = '${port.table}'")
                    port.uses.forEach { (use, call) ->
                        call()
                        formatReads(call).assert().describedAs("$use of a table without a record").isEmpty()
                    }
                }
            }
        }

    private companion object {
        /** A format this version of Wow does not read. */
        const val LATER = 2
    }
}
