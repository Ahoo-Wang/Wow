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

package me.ahoo.wow.mongo

import com.mongodb.client.MongoCollection
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.DB
import me.ahoo.wow.mongo.MongoFrozenShapeSupport.mockClientWithCollections
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogDocuments
import me.ahoo.wow.mongo.snapshot.MongoSnapshotReads
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotWrites
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The append that wrote a commit ([EventStreamRecord.appendId]) as MongoDB keeps it: no stream is written and no
 * document is read without one. A document that names none would agree with every other such document.
 */
class MongoAppendIdentityTest {
    private val order = AggregateType("shop", "order")
    private val documents = MongoLogDocuments(order.context)

    /** What a document may hold where its append's id belongs: nothing, no text, or one that says nothing. */
    private val unnamed = listOf(null, 5, Document("id", "append-1"), "", " ")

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
    fun `a stream that names no append is refused before anything is sent, alone or in a group`() {
        val collection = mockk<MongoCollection<Document>>(relaxed = true)
        val (client, _) = mockClientWithCollections(
            mapOf(MongoNames.of(MongoEventLog.PREFIX, order.context, order.name) to collection),
        )
        val log = MongoEventLog(
            client = client,
            databaseName = DB,
            context = order.context,
            partitions = 1,
            dispatcher = Dispatchers.Unconfined,
            options = MongoEventLogOptions(ddl = Ddl.NONE, sharding = MongoSharding.NONE),
        )
        listOf(listOf("a"), listOf("a", "b")).forEach { ids ->
            val streams = ids.map { stream(it, appendId = if (it == ids.last()) " " else "append-$it") }
            assertThrows<IllegalArgumentException> { runBlocking { log.appendAll(streams.map { Append.of(it) }) } }
                .message.assert().contains("${order.ref("t", ids.last())}@1", "appendId")
        }
        assertThrows<IllegalArgumentException> { runBlocking { log.append(stream("a", appendId = "")) } }
            .message.assert().contains("appendId")
        verify(exactly = 0) { collection.insertOne(any<Document>()) }
        verify(exactly = 0) { collection.insertMany(any<List<Document>>(), any()) }
    }

    @Test
    fun `a stream's document without its append is refused, naming the field and the stream`() {
        val document = documents.documentOf(0, stream("o-1"), null)
        document.getString("append_id").assert().isEqualTo("append-o-1")
        documents.streamOf(order.name, document).appendId.assert().isEqualTo("append-o-1")
        unnamed.forEach { stored ->
            assertThrows<IllegalStateException> {
                documents.streamOf(order.name, Document(document).append("append_id", stored))
            }.message.assert().contains("append_id", "shop.order/t/o-1@1")
        }
        assertThrows<IllegalStateException> {
            documents.streamOf(order.name, Document(document).apply { remove("append_id") })
        }.message.assert().contains("append_id")
    }

    @Test
    fun `a stream's and a void's document keep their source, leave none out, and refuse one that is no id`() {
        val sourced = documents.documentOf(0, stream("o-1").copyWith(sourceAppendId = "append-0"), null)
        sourced.getString("source_append_id").assert().isEqualTo("append-0")
        documents.streamOf(order.name, sourced).sourceAppendId.assert().isEqualTo("append-0")
        val without = documents.documentOf(0, stream("o-1"), null)
        without.keys.assert().doesNotContain("source_append_id")
        documents.streamOf(order.name, without).sourceAppendId.assert().isNull()

        val void = Document("request_id", "req-1").append("void", true)
        documents.voidOf(order.name, void).assert().isEqualTo(RequestLookup.Voided.of(null))
        documents.voidOf(order.name, Document(void).append("source_append_id", "append-0")).assert()
            .isEqualTo(RequestLookup.Voided.of("append-0"))
        unnamed.filterNotNull().forEach { stored ->
            assertThrows<IllegalArgumentException> {
                documents.streamOf(order.name, Document(without).append("source_append_id", stored))
            }.message.assert().contains("source_append_id", "shop.order/t/o-1@1")
            assertThrows<IllegalArgumentException> {
                documents.voidOf(order.name, Document(void).append("source_append_id", stored))
            }.message.assert().contains("source_append_id", "req-1")
        }
    }

    @Test
    fun `a snapshot's document without its append is refused, naming the field and the snapshot`() {
        val snapshot = SnapshotRecord(
            ref = order.ref("t", "o-1"),
            version = 3,
            schemaFingerprint = "fp",
            state = """{"total":1}""",
            firstEventTime = 10L,
            lastEventTime = 20L,
            appendId = "append-3",
        )
        MongoSnapshotWrites.fieldsOf(snapshot).getString("append_id").value.assert().isEqualTo("append-3")
        val document = snapshotDocument()
        MongoSnapshotReads.snapshotOf(order, Document(document).append("append_id", "append-3"))
            .assert().isEqualTo(snapshot)
        unnamed.forEach { stored ->
            assertThrows<IllegalStateException> {
                MongoSnapshotReads.snapshotOf(order, Document(document).append("append_id", stored))
            }.message.assert().contains("append_id", "shop.order/t/o-1")
        }
        assertThrows<IllegalStateException> { MongoSnapshotReads.snapshotOf(order, document) }
            .message.assert().contains("append_id")
    }

    @Test
    fun `a snapshot's document without its append is refused before its schedules are found unreadable`() {
        listOf(
            Document("remind", Document("type", "mg_future_rule_102")),
            Document("remind", "not a rule"),
        ).forEach { schedules ->
            val document = snapshotDocument().append(MongoSnapshotStore.SCHEDULES, schedules)
            MongoSnapshotReads.snapshotOf(order, Document(document).append("append_id", "append-3")).assert().isNull()
            assertThrows<IllegalStateException> { MongoSnapshotReads.snapshotOf(order, document) }
                .message.assert().contains("append_id", "shop.order/t/o-1")
        }
    }

    /** A snapshot's document as stored, but for its append. */
    private fun snapshotDocument(): Document = Document(MongoSnapshotStore.TENANT_ID, "t")
        .append(MongoSnapshotStore.AGGREGATE_ID, "o-1")
        .append(MongoSnapshotStore.VERSION, 3)
        .append(MongoSnapshotStore.SCHEMA_FINGERPRINT, "fp")
        .append(MongoSnapshotStore.STATE, Document("total", 1))
        .append(MongoSnapshotStore.DELETED, false)
        .append(MongoSnapshotStore.FIRST_EVENT_TIME, 10L)
        .append(MongoSnapshotStore.LAST_EVENT_TIME, 20L)
        .append(MongoSnapshotStore.ACCESS, Document())
        .append(MongoSnapshotStore.STATE_REVISION, 1)
}
