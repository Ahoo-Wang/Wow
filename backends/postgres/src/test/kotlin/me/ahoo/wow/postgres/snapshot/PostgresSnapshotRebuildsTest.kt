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

package me.ahoo.wow.postgres.snapshot

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.postgres.PostgresLogCatalog.Companion.UNDEFINED_TABLE
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.snapshot.PendingSnapshots
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotTag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

/**
 * The statements [PostgresSnapshotRebuilds] sends, apart from a database: a retract's guard and its parameters, the
 * steps of `committedAfter` along the key, and that no read makes a table.
 */
class PostgresSnapshotRebuildsTest {
    private val type = AggregateType("shop", "order")
    private val table = PostgresSnapshotTables("shop", "order").snapshot

    /** A prepared statement as sent: its text, the transaction's bound in front of a first one, and its parameters. */
    private class Sent(val sql: String) {
        val parameters = sortedMapOf<Int, Any?>()
    }

    /** A stored key and its snapshot's last commit. */
    private class Row(val tenant: String, val id: String, val time: Long)

    private val sent = mutableListOf<Sent>()

    /** The rows an update or a delete changes. */
    private var changed = 1

    /** The relations a statement finds, by their name as asked. */
    private val found = mutableSetOf(PostgresSnapshotTables.TABLES, table)
    private var recordedRemoved = false
    private var rows = emptyList<Row>()
    private var failure: SQLException? = null

    private val plain = mockk<Statement>(relaxed = true) { answersSession() }
    private val lent = mockk<Connection>(relaxed = true) {
        every { autoCommit } returns true
        every { createStatement() } returns plain
        every { prepareStatement(any<String>()) } answers { statementOf(Sent(firstArg<String>()).also { sent += it }) }
    }
    private val dataSource = mockk<DataSource> {
        every { getConnection() } returns lent
    }
    private val removed = PostgresRemovedTables(dataSource, "shop", Ddl.NONE, "main") { _, name ->
        PostgresSnapshotTables("shop", name)
    }
    private val rebuilds = PostgresSnapshotRebuilds(dataSource, "shop", Dispatchers.Unconfined, removed)

    private fun statementOf(sent: Sent): PreparedStatement = mockk(relaxed = true) {
        every { setString(any(), any()) } answers { sent.parameters[firstArg<Int>()] = secondArg<String?>() }
        every { setInt(any(), any()) } answers { sent.parameters[firstArg<Int>()] = secondArg<Int>() }
        every { setLong(any(), any()) } answers { sent.parameters[firstArg<Int>()] = secondArg<Long>() }
        every { setBoolean(any(), any()) } answers { sent.parameters[firstArg<Int>()] = secondArg<Boolean>() }
        every { setNull(any(), any()) } answers { sent.parameters[firstArg<Int>()] = null }
        every { executeUpdate() } answers { changed }
        every { executeQuery() } answers { answerOf(sent) }
        // A transaction's first statement answers its bound's results before its own.
        every { execute() } returns true
        every { moreResults } returns true
        every { resultSet } answers { answerOf(sent) }
    }

    private fun answerOf(sent: Sent): ResultSet = when {
        "to_regclass" in sent.sql -> resultOf(listOf(listOf(sent.parameters[1] in found)))
        "FROM ${PostgresSnapshotTables.TABLES}" in sent.sql -> recordOf(recordedRemoved)
        "split_part" in sent.sql -> resultOf(rows.take(1).map { listOf(1) })
        else -> failure?.let { throw it } ?: resultOf(keysOf(sent))
    }

    /** What PostgreSQL answers the step [sent]: the next keys of [rows], each with whether it is after the time asked. */
    private fun keysOf(sent: Sent): List<List<Any?>> {
        val time = sent.parameters[1] as Long
        val first = "WHERE" !in sent.sql
        val from = if (first) {
            0
        } else {
            rows.indexOfFirst { it.tenant == sent.parameters[2] && it.id == sent.parameters[3] } + 1
        }
        val limit = sent.parameters[if (first) 2 else 4] as Int
        return rows.drop(from).take(limit).map { listOf(it.tenant, it.id, it.time > time) }
    }

    private fun resultOf(answer: List<List<Any?>>): ResultSet {
        var at = -1
        return mockk(relaxed = true) {
            every { next() } answers { ++at < answer.size }
            every { getString(any<Int>()) } answers { answer[at][firstArg<Int>() - 1] as String? }
            every { getBoolean(any<Int>()) } answers { answer[at][firstArg<Int>() - 1] as Boolean }
        }
    }

    /** The table's record, saying [removed]. */
    private fun recordOf(removed: Boolean): ResultSet = mockk(relaxed = true) {
        every { next() } returns true
        every { getInt(any<String>()) } returns 1
        every { getString("access_schema") } returns ""
        every { getString("fill") } returns WireNames.of(SnapshotFill.SUBSCRIPTION)
        every { getBoolean(any<String>()) } returns false
        every { getBoolean("removed") } returns removed
    }

    private fun snapshot(id: String, version: Int, epoch: Int = 2) = SnapshotRecord(
        ref = type.ref("t1", id),
        version = version,
        schemaFingerprint = "fp-$version",
        state = """{"v":$version}""",
        firstEventTime = 1_000L,
        lastEventTime = 1_000L + version,
        stateRevision = 3,
        epoch = epoch,
        appendId = "append-$version",
    )

    private val ref = type.ref("t1", "a")
    private val stale = SnapshotTag(version = 10, epoch = 2, schemaFingerprint = "fp-10", staleVersion = 12)

    @Test
    fun `a retract that cannot change a row is refused before it takes a connection`(): Unit = runBlocking {
        val lower = snapshot("a", 5)
        val clean = SnapshotTag(10, 2, "fp-10", null)
        rebuilds.retract(ref, clean, lower).assert().isFalse()
        rebuilds.retract(ref, clean, null).assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 10)).assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 11)).assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 5, epoch = 1)).assert().isFalse()
        assertThrows<IllegalArgumentException> { rebuilds.retract(ref, stale, snapshot("b", 5)) }
        assertThrows<IllegalArgumentException> {
            rebuilds.retract(AggregateType("other", "order").ref("t1", "a"), stale, null)
        }
        verify(exactly = 0) { dataSource.connection }
    }

    @Test
    fun `a retract writes the older snapshot over the tagged row, its mark at the older version`(): Unit = runBlocking {
        rebuilds.retract(ref, stale, snapshot("a", 5)).assert().isTrue()
        val update = sent.single()
        update.sql.assert().startsWith("UPDATE $table SET version = ?")
        update.sql.count { it == '?' }.assert().isEqualTo(24)
        update.parameters.keys.toList().assert().isEqualTo((1..24).toList())
        update.parameters.values.take(3).assert().containsExactly(5, "fp-5", """{"v":5}""")
        // The state revision, the claim epoch, the append and the mark written; the key and the tag; the version and
        // epoch guards.
        update.parameters.values.drop(12).assert()
            .containsExactly(3, 2, "append-5", 5, "t1", "a", 10, 2, "fp-10", 12, 5, 2)

        changed = 0
        rebuilds.retract(ref, stale, snapshot("a", 5)).assert().isFalse()
    }

    /** Both take their parameters from one binding, by place: a column set out of its order would hold another's value. */
    @Test
    fun `a retract and a rewrite set each column to the field of its name`(): Unit = runBlocking {
        val lower = snapshot("a", 5)
        rebuilds.retract(ref, stale, lower).assert().isTrue()
        val rewrite = Sent(PostgresSnapshotTables(type.context, type.name).rewrite)
        PostgresSnapshotBindings.bindRewrite(statementOf(rewrite), lower, stale)
        listOf(sent.single(), rewrite).forEach { update ->
            val columns = SET_COLUMN.findAll(update.sql.substringBefore("WHERE")).map { it.groupValues[1] }.toList()
            val written = columns.withIndex().associate { (place, column) -> column to update.parameters[place + 1] }
            written.filterKeys { it != "stale_version" }.assert().describedAs(update.sql).isEqualTo(
                mapOf(
                    "version" to 5,
                    "schema_fingerprint" to "fp-5",
                    "state" to lower.state,
                    "owner_id" to null,
                    "space_id" to null,
                    "deleted" to false,
                    "first_event_time" to 1_000L,
                    "last_event_time" to 1_005L,
                    "access" to "{}",
                    "operator" to null,
                    "first_operator" to null,
                    "schedules" to null,
                    "state_revision" to 3,
                    "claim_epoch" to 2,
                    "append_id" to "append-5",
                ),
            )
        }
    }

    @Test
    fun `a retract to nothing deletes the tagged row alone`(): Unit = runBlocking {
        rebuilds.retract(ref, stale, null).assert().isTrue()
        val delete = sent.single()
        delete.sql.assert().isEqualTo(
            "DELETE FROM $table WHERE tenant_id = ? AND aggregate_id = ? AND version = ? AND claim_epoch = ? " +
                "AND schema_fingerprint = ? AND stale_version = ?",
        )
        delete.parameters.values.toList().assert().containsExactly("t1", "a", 10, 2, "fp-10", 12)

        changed = 0
        rebuilds.retract(ref, stale, null).assert().isFalse()
    }

    @Test
    fun `committedAfter steps along the key, first by the page, then by the scan's step, reading no state`(): Unit =
        runBlocking {
            rows = listOf(
                Row("t1", "a", CUTOFF),
                Row("t1", "b", CUTOFF + 1),
                Row("t1", "c", CUTOFF - 1),
                Row("t2", "a", CUTOFF + 9),
                Row("t2", "b", CUTOFF + 9),
            )
            rebuilds.committedAfter(type, CUTOFF, after = null, limit = 2).assert()
                .containsExactly(type.ref("t1", "b"), type.ref("t2", "a"))
            val steps = sent.filter { "last_event_time" in it.sql }
            steps.map { it.sql }.assert().containsExactly(
                "SELECT tenant_id, aggregate_id, (last_event_time > ?) FROM $table " +
                    "ORDER BY tenant_id, aggregate_id LIMIT ?",
                "SELECT tenant_id, aggregate_id, (last_event_time > ?) FROM $table " +
                    "WHERE (tenant_id, aggregate_id) > (?, ?) ORDER BY tenant_id, aggregate_id LIMIT ?",
            )
            steps.map { it.parameters.values.toList() }.assert()
                .containsExactly(listOf<Any>(CUTOFF, 2), listOf<Any>(CUTOFF, "t1", "b", PendingSnapshots.STEP))
            verify(exactly = 2) { plain.execute(PostgresSnapshotTables.KEY_ORDER_ONLY) }
            // The next page goes on after the last ref given.
            rebuilds.committedAfter(type, CUTOFF, after = type.ref("t2", "a"), limit = 2).assert()
                .containsExactly(type.ref("t2", "b"))
        }

    @Test
    fun `committedAfter of a missing table lists none and makes nothing`(): Unit = runBlocking {
        found -= table
        rebuilds.committedAfter(type, 0L, after = null, limit = 10).assert().isEmpty()
        found.clear()
        rebuilds.committedAfter(type, 0L, after = null, limit = 10).assert().isEmpty()
        sent.assert().noneMatch { "last_event_time" in it.sql || "CREATE" in it.sql }

        // Dropped between the look for it and the read.
        found += table
        failure = SQLException("relation does not exist", UNDEFINED_TABLE)
        rebuilds.committedAfter(type, 0L, after = null, limit = 10).assert().isEmpty()
        failure = SQLException("permission denied", "42501")
        assertThrows<SQLException> { rebuilds.committedAfter(type, 0L, after = null, limit = 10) }
            .sqlState.assert().isEqualTo("42501")
    }

    @Test
    fun `a table recorded removed is read no more, and nothing asks it again`(): Unit = runBlocking {
        rows = listOf(Row("t1", "a", 1L))
        recordedRemoved = true
        rebuilds.committedAfter(type, 0L, after = null, limit = 10).assert().isEmpty()
        (type.name in removed).assert().isTrue()
        sent.clear()
        rebuilds.committedAfter(type, 0L, after = null, limit = 10).assert().isEmpty()
        rebuilds.outdated(type, "fp").assert().isFalse()
        rebuilds.retract(ref, stale, snapshot("a", 5)).assert().isFalse()
        rebuilds.retract(ref, stale, null).assert().isFalse()
        sent.assert().isEmpty()
    }

    @Test
    fun `committedAfter refuses a page of none and another context's type`() {
        assertThrownBy<IllegalArgumentException> {
            runBlocking { rebuilds.committedAfter(type, 0L, after = null, limit = 0) }
        }
        assertThrownBy<IllegalArgumentException> {
            runBlocking { rebuilds.committedAfter(AggregateType("other", "order"), 0L, after = null, limit = 1) }
        }
        sent.assert().isEmpty()
    }

    @Test
    fun `outdated answers whether a row is found, and false for a missing table`(): Unit = runBlocking {
        rebuilds.outdated(type, "fp").assert().isFalse()
        rows = listOf(Row("t1", "a", 1L))
        rebuilds.outdated(type, "fp").assert().isTrue()
        sent.last().parameters.values.toList().assert().containsExactly("fp")
        found -= table
        rebuilds.outdated(type, "fp").assert().isFalse()
        assertThrows<IllegalArgumentException> { rebuilds.outdated(type, "fp without Placed.discount") }
    }

    private companion object {
        /** Above 2^53: a time read as a double would not tell it from the next. */
        const val CUTOFF = 9_007_199_254_740_992L

        /** A column an update sets to a parameter of its own. */
        val SET_COLUMN = Regex("(\\w+) = \\?")
    }
}
