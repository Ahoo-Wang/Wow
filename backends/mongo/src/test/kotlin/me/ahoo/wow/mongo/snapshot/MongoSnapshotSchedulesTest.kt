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

package me.ahoo.wow.mongo.snapshot

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.MongoNamespace
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.recordedFormats
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.store.UnknownStoredValues
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * [MongoSnapshotStore] isolates unreadable 10.1 schedule rules and misfire values per document: [load] returns null
 * so the aggregate falls back to event log replay, [loadAll] skips only the unreadable document without poisoning
 * readable 10.0 snapshots in the same batch, and WARN logs never leak raw rule text.
 */
class MongoSnapshotSchedulesTest {
    private val order = AggregateType("shop", "order")

    private fun snapshotDoc(id: String, version: Int, schedules: Document?): Document = Document()
        .append(MongoSnapshotStore.TENANT_ID, "t")
        .append(MongoSnapshotStore.AGGREGATE_ID, id)
        .append(MongoSnapshotStore.VERSION, version)
        .append(MongoSnapshotStore.SCHEMA_FINGERPRINT, "fp")
        .append(MongoSnapshotStore.STATE, Document("id", id))
        .append(MongoSnapshotStore.DELETED, false)
        .append(MongoSnapshotStore.FIRST_EVENT_TIME, 10L)
        .append(MongoSnapshotStore.LAST_EVENT_TIME, 20L)
        .append(MongoSnapshotStore.APPEND_ID, "append-1")
        .append(MongoSnapshotStore.ACCESS, Document())
        .append(MongoSnapshotStore.STATE_REVISION, 1)
        .apply { if (schedules != null) append(MongoSnapshotStore.SCHEDULES, schedules) }

    private fun iterableOf(docs: List<Document>): FindIterable<Document> {
        fun cursor(): MongoCursor<Document> {
            val iter = docs.iterator()
            return mockk(relaxed = true) {
                every { hasNext() } answers { iter.hasNext() }
                every { next() } answers { iter.next() }
            }
        }
        return mockk(relaxed = true) {
            every { first() } returns docs.firstOrNull()
            every { iterator() } answers { cursor() }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursor() }
        }
    }

    private fun storeWith(docs: List<Document>): MongoSnapshotStore {
        val formatCollection = recordedFormats("wow_snapshot__shop__order", MongoSnapshotStore.TABLES)
        val snapshotCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { namespace } returns MongoNamespace("wow", "wow_snapshot__shop__order")
            every { find(any<Bson>()) } returns iterableOf(docs)
        }
        val tablesCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { withReadConcern(any()) } returns this
            every { find(any<Bson>()) } returns iterableOf(emptyList())
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { runCommand(any<Bson>()) } returns Document("setName", "rs0")
            every { withCodecRegistry(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { getCollection(MongoFormat.COLLECTION) } returns formatCollection
            every { getCollection(MongoSnapshotStore.TABLES) } returns tablesCollection
            every { getCollection(MongoSnapshotStore.collectionName("shop", "order")) } returns snapshotCollection
        }
        val client = mockk<MongoClient>(relaxed = true) {
            every { getDatabase("wow") } returns database
        }
        return MongoSnapshotStore(
            client = client,
            databaseName = "wow",
            context = "shop",
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )
    }

    @Test
    fun `load returns null on unknown schedule rule subtype, unknown misfire, and malformed rule without leaking text`(): Unit =
        runBlocking {
            val secret = "mg-snap-secret-773"
            val unknownType = Document("remind", Document.parse("""{"type":"mg_future_rule_101","secret":"$secret"}"""))
            val unknownMisfireRule = Document.parse(
                """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"mg_future_misfire_101"}""",
            )
            val unknownMisfire = Document("remind", unknownMisfireRule)
            val malformed = Document("remind", Document.parse("""{"type":"at","epochMillis":"$secret"}"""))
            val nonDoc = Document("remind", "not-a-doc-$secret")

            val logger = LoggerFactory.getLogger(UnknownStoredValues::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                storeWith(listOf(snapshotDoc("o-1", 2, unknownType))).load(order.ref("t", "o-1")).assert().isNull()
                MongoSnapshotReads.unknown.seen.assert().contains("schedules.type=mg_future_rule_101")

                storeWith(listOf(snapshotDoc("o-2", 2, unknownMisfire))).load(order.ref("t", "o-2")).assert().isNull()
                MongoSnapshotReads.unknown.seen.assert().contains("schedules.misfire=mg_future_misfire_101")

                storeWith(listOf(snapshotDoc("o-3", 2, malformed))).load(order.ref("t", "o-3")).assert().isNull()
                storeWith(listOf(snapshotDoc("o-4", 2, nonDoc))).load(order.ref("t", "o-4")).assert().isNull()

                appender.list.forEach { event ->
                    event.formattedMessage.contains(secret).assert().isFalse()
                }
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `loadAll isolates a single unreadable 10_1 snapshot document and returns all readable 10_0 snapshots`(): Unit =
        runBlocking {
            val readableSchedule = Document("pay", Document.parse("""{"type":"at","epochMillis":5000}"""))
            val unreadableSchedule = Document("pay", Document.parse("""{"type":"at","epochMillis":5000}"""))
                .append("later", Document.parse("""{"type":"mg_batch_future_101"}"""))
            val store = storeWith(
                listOf(
                    snapshotDoc("o-1", 1, readableSchedule),
                    snapshotDoc("o-bad", 2, unreadableSchedule),
                    snapshotDoc("o-unasked", 1, readableSchedule),
                    snapshotDoc("o-2", 3, null),
                ),
            )
            val refs = listOf(order.ref("t", "o-1"), order.ref("t", "o-bad"), order.ref("t", "o-2"))

            val loaded = store.loadAll(refs)

            loaded.keys.assert().containsExactly(order.ref("t", "o-1"), order.ref("t", "o-2"))
            loaded.getValue(order.ref("t", "o-1")).schedules.assert().isEqualTo(mapOf("pay" to ScheduleRule.At(5000)))
            loaded.getValue(order.ref("t", "o-2")).schedules.assert().isEmpty()
            MongoSnapshotReads.unknown.seen.assert().contains("schedules.type=mg_batch_future_101")
        }
}
