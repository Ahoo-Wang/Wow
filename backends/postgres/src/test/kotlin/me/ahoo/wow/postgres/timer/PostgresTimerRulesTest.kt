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

package me.ahoo.wow.postgres.timer

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.postgres.UnknownStoredValues
import me.ahoo.wow.postgres.answersSession
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.timer.Timer
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource
import java.sql.Array as SqlArray

/** How the timer store names a stored rule it cannot read, and the order it merges a read past skipped rows in. */
class PostgresTimerRulesTest {
    /** The failure of decoding [text]: the store names the value from it. */
    private fun failureOf(text: String): JacksonException = try {
        PostgresTimerStore.json.readValue(text, ScheduleRule::class.java)
        throw AssertionError("$text decodes.")
    } catch (failure: JacksonException) {
        failure
    }

    @Test
    fun `a later version's rule type should be named by its type`() {
        val text = """{"type":"later","at":5}"""
        PostgresTimerStore.unreadable(failureOf(text), text).assert().isEqualTo("rule.type" to "later")
    }

    @Test
    fun `a misfire this version does not know should be named by its field`() {
        val text = """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"later"}"""
        PostgresTimerStore.unreadable(failureOf(text), text).assert().isEqualTo("rule.misfire" to "later")
    }

    @Test
    fun `any other failure should name the rule itself`() {
        val text = """{"type":"at","""
        PostgresTimerStore.unreadable(failureOf(text), text).assert().isEqualTo("rule" to text)
    }

    @Test
    fun `unreadableForWarning never leaks raw rule JSON or secret text on malformed rules`() {
        val secret = "pg-timer-secret-881"
        val badType = """{"type":"pg_timer_future_101","secret":"$secret"}"""
        PostgresTimerStore.unreadableForWarning(failureOf(badType)).assert()
            .isEqualTo("rule.type" to "pg_timer_future_101")

        val badMisfire = """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"pg_timer_misfire_101"}"""
        PostgresTimerStore.unreadableForWarning(failureOf(badMisfire)).assert()
            .isEqualTo("rule.misfire" to "pg_timer_misfire_101")

        val badValue = """{"type":"at","epochMillis":"$secret"}"""
        val (field, value) = PostgresTimerStore.unreadableForWarning(failureOf(badValue))
        field.assert().startsWith("rule")
        value.assert().isNotBlank()
        value.contains(secret).assert().isFalse()

        val truncated = """{"type":"at","$secret":"""
        val (malformedField, malformedValue) = PostgresTimerStore.unreadableForWarning(failureOf(truncated))
        malformedField.assert().isEqualTo("rule")
        malformedValue.contains(secret).assert().isFalse()

        val emptyPathEnum = InvalidFormatException.from(null, "bad enum", "FUTURE_POLICY", Misfire::class.java)
        PostgresTimerStore.unreadableForWarning(emptyPathEnum).assert().isEqualTo("rule" to "FUTURE_POLICY")

        val namedPathNonEnum = InvalidFormatException.from(null, "bad long", secret, Long::class.java).apply {
            prependPath(Any(), "epochMillis")
        }
        PostgresTimerStore.unreadableForWarning(namedPathNonEnum).assert()
            .isEqualTo("rule.epochMillis" to "InvalidFormatException")

        val indexedPathNullTarget = InvalidFormatException.from(null, "bad item", secret, null).apply {
            prependPath(listOf<Any>(), 0)
        }
        PostgresTimerStore.unreadableForWarning(indexedPathNullTarget).assert()
            .isEqualTo("rule.0" to "InvalidFormatException")
    }

    private data class DueRowFixture(val id: String, val rule: String, val status: String, val dueAt: Long)

    private fun dueResultSet(dataRows: List<DueRowFixture>): ResultSet {
        var dueIdx = -1
        return mockk(relaxed = true) {
            every { next() } answers {
                dueIdx++
                dueIdx < dataRows.size
            }
            every { getInt("unseen") } returns 0
            every { getInt("branch") } returns 0
            every { getString("timer_id") } answers { dataRows[dueIdx].id }
            every { getString("aggregate_tenant_id") } returns "t"
            every { getString("aggregate_id") } answers { dataRows[dueIdx].id }
            every { getString("key") } returns "k"
            every { getInt("version") } returns 1
            every { getInt("partition") } returns 0
            every { getString("rule") } answers { dataRows[dueIdx].rule }
            every { getLong("slot") } returns 1L
            every { getLong("due_at") } answers { dataRows[dueIdx].dueAt }
            every { getString("target_context") } returns "shop"
            every { getString("target_aggregate") } returns "order"
            every { getString("target_tenant_id") } returns "t"
            every { getString("target_id") } answers { dataRows[dueIdx].id }
            every { getString("command_type") } returns "shop.order.Cancel"
            every { getString("body") } returns "{}"
            every { getString("correlation_id") } returns null
            every { getString("causation_id") } returns null
            every { getString("headers") } returns "{}"
            every { getString("status") } answers { dataRows[dueIdx].status }
            every { getInt("attempts") } returns 0
            every { getString("outcome") } returns null
            every { getString("operator_id") } returns null
            every { getString("owner_id") } returns null
            every { getString("space_id") } returns null
            every { getLong("slot_due_at") } answers { dataRows[dueIdx].dueAt }
            every { getLong("skipped") } returns 0L
        }
    }

    private fun dueStore(dataRows: List<DueRowFixture>): PostgresTimerStore {
        var regIdx = -1
        val registryRows = mockk<ResultSet>(relaxed = true) {
            every { next() } answers {
                regIdx++
                regIdx == 0
            }
            every { getString(1) } returns "order"
        }
        val emptyRows = mockk<ResultSet>(relaxed = true) { every { next() } returns false }
        val regStmt = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns registryRows }
        val emptyStmt = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns emptyRows }
        val dueRows = dueResultSet(dataRows)
        val dueStmt = mockk<PreparedStatement>(relaxed = true) { every { executeQuery() } returns dueRows }
        val connection = mockk<Connection>(relaxed = true) {
            answersSession()
            every { autoCommit } returns true
            every { createArrayOf(any(), any()) } returns mockk<SqlArray>(relaxed = true)
            every { prepareStatement(any()) } answers {
                val sql = firstArg<String>()
                when {
                    "pg_class" in sql || "wow_format" in sql -> emptyStmt
                    "SELECT aggregate FROM wow_timer_aggregate" in sql -> regStmt
                    else -> dueStmt
                }
            }
        }
        val dataSource = mockk<DataSource> { every { getConnection() } returns connection }
        return PostgresTimerStore(dataSource, context = "shop", ddl = Ddl.NONE)
    }

    @Test
    fun `due isolates unreadable schedule rules, misfires and statuses per row without failing readable timers`(): Unit =
        runBlocking {
            val secret = "pg-due-secret-42"
            val store = dueStore(
                listOf(
                    DueRowFixture("t-1", """{"type":"at","epochMillis":10}""", "pending", 10L),
                    DueRowFixture("t-bad-rule", """{"type":"pg_due_future_101","secret":"$secret"}""", "pending", 20L),
                    DueRowFixture(
                        "t-bad-misfire",
                        """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"pg_due_misfire_101"}""",
                        "pending",
                        30L,
                    ),
                    DueRowFixture("t-bad-status", """{"type":"at","epochMillis":40}""", "pg_future_status_101", 40L),
                    DueRowFixture("t-2", """{"type":"after","millis":50}""", "pending", 50L),
                ),
            )
            val logger = LoggerFactory.getLogger(UnknownStoredValues::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val due = store.due(setOf(0), until = 100L, perPartition = 10)
                due.map { it.id }.assert().containsExactly("t-1", "t-2")
                PostgresTimerStore.unknown.seen.assert()
                    .contains("rule.type=pg_due_future_101")
                    .contains("rule.misfire=pg_due_misfire_101")
                    .contains("status=pg_future_status_101")
                appender.list.forEach { event ->
                    event.formattedMessage.contains(secret).assert().isFalse()
                }
            } finally {
                logger.detachAppender(appender)
            }
        }

    /** "￿" sorts before "😀" (U+1F600) by code point but after it by UTF-16 unit, as Java orders strings. */
    @Test
    fun `timers due at once should be ordered by their ids' code points, as the statement orders them`() {
        val emoji = timer("😀", dueAt = 5)
        val last = timer("￿", dueAt = 5)
        val earlier = timer("z", dueAt = 4)
        listOf(emoji, last, earlier).sortedWith(PostgresTimerStore.DUE).map { it.id }.assert()
            .containsExactly("z", "￿", "😀")
        PostgresTimerStore.codePoints("a", "ab").assert().isNegative()
        PostgresTimerStore.codePoints("ab", "ab").assert().isZero()
    }

    @Test
    fun `find refuses a timer row with an unknown status and reads one with a known status`(): Unit = runBlocking {
        val owner = AggregateType("shop", "order").ref("t", "o-1")
        val badRow = DueRowFixture("t-bad", """{"type":"at","epochMillis":40}""", "pg_find_future_status_101", 40L)
        val badStore = dueStore(listOf(badRow))
        assertThrownBy<IllegalStateException> {
            runBlocking { badStore.find(owner, "k") }
        }.hasMessageContaining("pg_find_future_status_101").hasMessageContaining("is not one this version of Wow reads")

        val okRow = DueRowFixture("t-ok", """{"type":"at","epochMillis":40}""", "pending", 40L)
        val okStore = dueStore(listOf(okRow))
        okStore.find(owner, "k")?.id.assert().isEqualTo("t-ok")
    }

    private fun timer(id: String, dueAt: Long): Timer {
        val ref = AggregateType("shop", "order").ref("t", id)
        return Timer(
            id = id,
            owner = ref,
            key = "k",
            version = 1,
            partition = 0,
            rule = ScheduleRule.At(dueAt),
            dueAt = dueAt,
            target = ref,
            commandType = "shop.order.Cancel",
            body = "{}",
        )
    }
}
