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

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.sql.ResultSet
import javax.sql.DataSource

/**
 * The append that wrote a commit ([EventStreamRecord.appendId]) as PostgreSQL keeps it: no stream is written and no
 * row is read without one, and no column of it has a default, which would give every such row one append in common.
 */
class PostgresAppendIdentityTest {
    private val order = AggregateType("shop", "order")

    private fun stream(id: String, appendId: String = "append-$id"): EventStreamRecord = EventStreamRecord(
        ref = order.ref("t", id),
        version = 1,
        commandId = "cmd-$id",
        requestId = "req-$id",
        commandType = "shop.order.Create",
        commitTime = 1_000L,
        events = listOf(EventRecord("shop.order.Created", 1, "{}")),
        scope = Scope.NONE,
        appendId = appendId,
    )

    @Test
    fun `a stream that names no append is refused before a connection is taken, alone or in a group`() {
        val dataSource = mockk<DataSource>(relaxed = true)
        val log = PostgresEventLog(dataSource, order.context, partitions = 1)
        listOf(listOf("a"), listOf("a", "b")).forEach { ids ->
            val streams = ids.map { stream(it, appendId = if (it == ids.last()) " " else "append-$it") }
            assertThrows<IllegalArgumentException> { runBlocking { log.appendAll(streams.map { Append.of(it) }) } }
                .message.assert().contains("${order.ref("t", ids.last())}@1", "appendId")
        }
        assertThrows<IllegalArgumentException> { runBlocking { log.append(stream("a", appendId = "")) } }
            .message.assert().contains("appendId")
        verify(exactly = 0) { dataSource.connection }
    }

    /** A row of [columns], whose other texts are those a stream and a snapshot need. */
    private fun rowOf(prefix: String, columns: Map<String, String?>): ResultSet = mockk(relaxed = true) {
        val texts = mapOf(
            "tenant_id" to "t",
            "aggregate_id" to "o-1",
            "command_id" to "cmd-1",
            "request_id" to "req-1",
            "command_type" to "shop.order.Create",
            "events" to """[{"name":"shop.order.Created","revision":1,"body":{}}]""",
            "headers" to "{}",
            "schema_fingerprint" to "fp",
            "state" to "{}",
        ) + columns
        every { getString(any<String>()) } answers { texts[firstArg<String>().removePrefix(prefix)] }
        every { getInt(any<String>()) } returns 1
        every { wasNull() } returns true
    }

    @Test
    fun `a stream's row without its append is refused, naming the column and the stream`() {
        val rows = PostgresLogRows(order.context)
        rows.streamOf(order.name, rowOf("", mapOf("append_id" to "append-1"))).appendId.assert().isEqualTo("append-1")
        listOf(null, "", " ").forEach { stored ->
            assertThrows<IllegalStateException> {
                rows.streamOf(order.name, rowOf("", mapOf("append_id" to stored)))
            }.message.assert().contains("append_id", "${order.ref("t", "o-1")}@1")
        }
    }

    @Test
    fun `a stream's and a void's row give back their source, none as null, and a blank one is refused by its column`() {
        val rows = PostgresLogRows(order.context)
        fun row(source: String?) = rowOf("", mapOf("append_id" to "append-1", "source_append_id" to source))
        listOf("append-0", null).forEach { source ->
            rows.streamOf(order.name, row(source)).sourceAppendId.assert().isEqualTo(source)
            rows.voidOf(order.name, row(source)).assert().isEqualTo(RequestLookup.Voided.of(source))
        }
        listOf("", " ").forEach { blank ->
            assertThrows<IllegalArgumentException> { rows.streamOf(order.name, row(blank)) }
                .message.assert().contains("source_append_id", "${order.ref("t", "o-1")}@1")
            assertThrows<IllegalArgumentException> { rows.voidOf(order.name, row(blank)) }
                .message.assert().contains("source_append_id", "req-1")
        }
    }

    /** A command without a source commits as well, and so does a void of one: the column says nothing of which a row is. */
    @Test
    fun `the source column takes a null and a text on a stream and on a void alike`() {
        val log = PostgresEventLogTables(order.context).aggregate(order.name).ddl().first()
        log.lines().map { it.trim() }.assert().contains("source_append_id text,")
        log.substringAfter("CHECK (").assert().doesNotContain("source_append_id")
        AggregateLogTable.STREAM_FACTS.assert().doesNotContain("source_append_id")
        AggregateLogTable.COLUMNS.split(", ").size.assert().isEqualTo(AggregateLogTable.STREAM_PARAMETERS)
    }

    @Test
    fun `a snapshot's row without its append is refused, read alone or with its tail`() {
        val store = PostgresSnapshotStore(mockk(relaxed = true), order.context, ddl = Ddl.NONE)
        listOf("", "s_").forEach { prefix ->
            store.snapshotOf(order, rowOf(prefix, mapOf("append_id" to "append-1")), prefix)!!
                .appendId.assert().isEqualTo("append-1")
            listOf(null, "", " ").forEach { stored ->
                assertThrows<IllegalStateException> {
                    store.snapshotOf(order, rowOf(prefix, mapOf("append_id" to stored)), prefix)
                }.message.assert().contains("append_id", order.ref("t", "o-1").toString())
            }
        }
    }

    @Test
    fun `a snapshot's row without its append is refused before its schedules are found unreadable`() {
        val store = PostgresSnapshotStore(mockk(relaxed = true), order.context, ddl = Ddl.NONE)
        val schedules = """{"remind":{"type":"pg_future_rule_102"}}"""
        listOf("", "s_").forEach { prefix ->
            val named = rowOf(prefix, mapOf("append_id" to "append-1", "schedules" to schedules))
            store.snapshotOf(order, named, prefix).assert().isNull()
            val unnamed = rowOf(prefix, mapOf("append_id" to null, "schedules" to schedules))
            assertThrows<IllegalStateException> { store.snapshotOf(order, unnamed, prefix) }
                .message.assert().contains("append_id", order.ref("t", "o-1").toString())
        }
    }

    @Test
    fun `the column has no default, and the log's check asks it of every stream and of no void`() {
        val log = PostgresEventLogTables(order.context).aggregate(order.name).ddl().first()
        log.assert().contains("append_id text,")
        val (void, stream) = log.substringAfter("CHECK (").split("OR (partition >= 0")
        void.assert().contains("append_id IS NULL")
        stream.assert().contains("append_id IS NOT NULL")
        PostgresSnapshotTables(order.context, order.name).ddl().first().assert().contains("append_id text NOT NULL,")
    }
}
