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

package me.ahoo.wow.mongo.timer

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.mongodb.Function
import com.mongodb.MongoNamespace
import com.mongodb.client.FindIterable
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoCursor
import com.mongodb.client.MongoDatabase
import com.mongodb.client.MongoIterable
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.UnknownStoredValues
import me.ahoo.wow.spi.Ddl
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.core.JacksonException
import tools.jackson.databind.exc.InvalidFormatException

/** How the timer store names a stored rule it cannot read. */
class MongoTimerRulesTest {
    /** The failure of decoding [rule]: the store names the value from it. */
    private fun failureOf(rule: Document): JacksonException = try {
        MongoRules.of(rule)
        throw AssertionError("${rule.toJson()} decodes.")
    } catch (failure: JacksonException) {
        failure
    }

    @Test
    fun `a later version's rule type should be named by its type`() {
        val rule = Document.parse("""{"type":"later","at":5}""")
        MongoTimerStore.unreadable(failureOf(rule), rule).assert().isEqualTo("rule.type" to "later")
    }

    @Test
    fun `a misfire this version does not know should be named by its field`() {
        val rule = Document.parse("""{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"later"}""")
        MongoTimerStore.unreadable(failureOf(rule), rule).assert().isEqualTo("rule.misfire" to "later")
    }

    @Test
    fun `any other failure should name the rule itself`() {
        val rule = Document.parse("""{"type":"at"}""")
        MongoTimerStore.unreadable(failureOf(rule), rule).assert().isEqualTo("rule" to rule.toJson())
    }

    @Test
    fun `unreadableForWarning never leaks raw rule JSON or secret text on malformed rules`() {
        val secret = "mg-timer-secret-612"
        val badType = Document.parse("""{"type":"mg_timer_future_101","secret":"$secret"}""")
        MongoRules.unreadableForWarning(failureOf(badType), "rule").assert()
            .isEqualTo("rule.type" to "mg_timer_future_101")

        val badMisfire = Document.parse(
            """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"mg_timer_misfire_101"}""",
        )
        MongoRules.unreadableForWarning(failureOf(badMisfire), "rule").assert()
            .isEqualTo("rule.misfire" to "mg_timer_misfire_101")

        val badValue = Document.parse("""{"type":"at","epochMillis":"$secret"}""")
        val (field, value) = MongoRules.unreadableForWarning(failureOf(badValue), "rule")
        field.assert().startsWith("rule")
        value.assert().isNotBlank()
        value.contains(secret).assert().isFalse()

        val missing = Document.parse("""{"type":"at","secret":"$secret"}""")
        val (missingField, missingValue) = MongoRules.unreadableForWarning(failureOf(missing), "rule")
        missingField.assert().isEqualTo("rule")
        missingValue.contains(secret).assert().isFalse()
    }

    private fun timerDoc(id: String, rule: Any, status: String, dueAt: Long): Document = Document()
        .append(MongoTimerStore.TIMER_ID, id)
        .append(MongoTimerStore.OWNER, Document(MongoTimerStore.TENANT_ID, "t").append(MongoTimerStore.ID, id))
        .append(MongoTimerStore.KEY, "k")
        .append(MongoTimerStore.VERSION, 1)
        .append(MongoTimerStore.PARTITION, 0)
        .append(MongoTimerStore.RULE, rule)
        .append(MongoTimerStore.SLOT, 1L)
        .append(MongoTimerStore.DUE_AT, dueAt)
        .append(MongoTimerStore.TARGET_CONTEXT, "shop")
        .append(MongoTimerStore.TARGET_AGGREGATE, "order")
        .append(MongoTimerStore.TARGET_TENANT_ID, "t")
        .append(MongoTimerStore.TARGET_ID, id)
        .append(MongoTimerStore.COMMAND_TYPE, "shop.order.Cancel")
        .append(MongoTimerStore.BODY, "{}")
        .append(MongoTimerStore.HEADERS, Document())
        .append(MongoTimerStore.STATUS, status)
        .append(MongoTimerStore.ATTEMPTS, 0)
        .append(MongoTimerStore.SLOT_DUE_AT, dueAt)
        .append(MongoTimerStore.SKIPPED, 0L)

    private fun <T : Any> mockIterable(items: List<T>): MongoIterable<T> = mockk(relaxed = true) {
        every { iterator() } answers { cursorOf(items) }
        every { (this@mockk as Iterable<T>).iterator() } answers { cursorOf(items) }
    }

    private fun <T : Any> cursorOf(items: List<T>): MongoCursor<T> {
        val iter = items.iterator()
        return mockk(relaxed = true) {
            every { hasNext() } answers { iter.hasNext() }
            every { next() } answers { iter.next() }
        }
    }

    private fun dueStore(found: List<Document>): MongoTimerStore {
        val regDoc = Document(MongoTimerStore.REGISTRY_ID, "wow_timer__shop__order")
            .append(MongoTimerStore.CONTEXT, "shop")
            .append(MongoTimerStore.AGGREGATE, "order")
        val regFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { sort(any()) } returns this
            every { projection(any()) } returns this
            every { map(any<Function<Document, Any>>()) } answers {
                val fn = firstArg<Function<Document, Any>>()
                val mapped = listOf(fn.apply(regDoc))
                mockIterable(mapped)
            }
            every { iterator() } answers { cursorOf(listOf(regDoc)) }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursorOf(listOf(regDoc)) }
        }
        val timerFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { sort(any()) } returns this
            every { limit(any()) } returns this
            every { map(any<Function<Document, Any>>()) } answers {
                val fn = firstArg<Function<Document, Any>>()
                val mapped = found.map { fn.apply(it) }
                mockIterable(mapped)
            }
            every { iterator() } answers { cursorOf(found) }
            every { (this@mockk as Iterable<Document>).iterator() } answers { cursorOf(found) }
        }
        val registry = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns regFind
        }
        val timerCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { namespace } returns MongoNamespace("wow", "wow_timer__shop__order")
            every { find(any<Bson>()) } returns timerFind
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { getCollection(MongoTimerStore.REGISTRY) } returns registry
            every { getCollection("wow_timer__shop__order") } returns timerCollection
        }
        val client = mockk<MongoClient>(relaxed = true) { every { getDatabase("wow") } returns database }
        return MongoTimerStore(
            client = client,
            databaseName = "wow",
            context = "shop",
            partitions = 4,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )
    }

    @Test
    fun `due isolates unreadable schedule rules, misfires and statuses per document without failing readable timers`(): Unit =
        runBlocking {
            val secret = "mg-due-secret-99"
            val futureRule = Document.parse("""{"type":"mg_due_future_101","secret":"$secret"}""")
            val futureMisfire = Document.parse(
                """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"mg_due_misfire_101"}""",
            )
            val at40 = Document.parse("""{"type":"at","epochMillis":40}""")
            val store = dueStore(
                listOf(
                    timerDoc("t-1", Document.parse("""{"type":"at","epochMillis":10}"""), "pending", 10L),
                    timerDoc("t-bad-rule", futureRule, "pending", 20L),
                    timerDoc("t-bad-misfire", futureMisfire, "pending", 30L),
                    timerDoc("t-bad-status", at40, "mg_future_status_101", 40L),
                    timerDoc("t-non-doc-rule", "not-a-document-$secret", "pending", 45L),
                    timerDoc("t-2", Document.parse("""{"type":"after","millis":50}"""), "pending", 50L),
                ),
            )
            val logger = LoggerFactory.getLogger(UnknownStoredValues::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                val due = store.due(setOf(0), until = 100L, perPartition = 10)
                due.map { it.id }.assert().containsExactly("t-1", "t-2")
                MongoTimerStore.unknown.seen.assert()
                    .contains("rule.type=mg_due_future_101")
                    .contains("rule.misfire=mg_due_misfire_101")
                    .contains("status=mg_future_status_101")
                    .contains("rule=unexpected")
                appender.list.forEach { event ->
                    event.formattedMessage.contains(secret).assert().isFalse()
                }
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `unreadableForWarning handles empty, named, and indexed paths with enum, non-enum, and null targets`() {
        val emptyPathEnum = InvalidFormatException.from(null, "bad enum", "FUTURE_POLICY", Misfire::class.java)
        MongoRules.unreadableForWarning(emptyPathEnum, "rule").assert().isEqualTo("rule" to "FUTURE_POLICY")

        val namedPathNonEnum = InvalidFormatException.from(null, "bad long", "secret-val", Long::class.java).apply {
            prependPath(Any(), "epochMillis")
        }
        MongoRules.unreadableForWarning(namedPathNonEnum, "rule").assert()
            .isEqualTo("rule.epochMillis" to "InvalidFormatException")

        val indexedPathNullTarget = InvalidFormatException.from(null, "bad item", "secret-item", null).apply {
            prependPath(listOf<Any>(), 0)
        }
        MongoRules.unreadableForWarning(indexedPathNullTarget, "rule").assert()
            .isEqualTo("rule.0" to "InvalidFormatException")
    }

    @Test
    fun `probeLimitOf caps multi-partition probes without overflowing and always admits at least perPartition`() {
        MongoTimerStore.probeLimitOf(remainingPartitions = 64, perPartition = 1_000).assert().isEqualTo(1_000)
        MongoTimerStore.probeLimitOf(remainingPartitions = 3, perPartition = 2).assert().isEqualTo(6)
        MongoTimerStore.probeLimitOf(remainingPartitions = 64, perPartition = 5_000).assert().isEqualTo(5_000)
        MongoTimerStore.probeLimitOf(remainingPartitions = 1_024, perPartition = Int.MAX_VALUE)
            .assert().isEqualTo(Int.MAX_VALUE)
    }

    @Test
    fun `find refuses a timer with an unknown status and reads one with a known status`(): Unit = runBlocking {
        val owner = AggregateType("shop", "order").ref("t", "o-1")
        val rule = Document.parse("""{"type":"at","epochMillis":40}""")
        val unknownStatusDoc = timerDoc("t-bad-status", rule, "mg_find_future_status_101", 40L)
        val knownStatusDoc = timerDoc("t-ok", rule, "pending", 40L)
        var currentDoc: Document = unknownStatusDoc

        val emptyFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { first() } returns null
        }
        val formatCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns emptyFind
        }
        val registryDoc = Document(MongoTimerStore.REGISTRY_ID, "wow_timer__shop__order")
            .append(MongoTimerStore.CONTEXT, "shop")
            .append(MongoTimerStore.AGGREGATE, "order")
        val registryFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { first() } returns registryDoc
        }
        val registryCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { find(any<Bson>()) } returns registryFind
        }
        val timerFind = mockk<FindIterable<Document>>(relaxed = true) {
            every { first() } answers { currentDoc }
        }
        val timerCollection = mockk<MongoCollection<Document>>(relaxed = true) {
            every { namespace } returns MongoNamespace("wow", "wow_timer__shop__order")
            every { find(any<Bson>()) } returns timerFind
        }
        val database = mockk<MongoDatabase>(relaxed = true) {
            every { withCodecRegistry(any()) } returns this
            every { withReadConcern(any()) } returns this
            every { withWriteConcern(any()) } returns this
            every { withReadPreference(any()) } returns this
            every { withTimeout(any(), any()) } returns this
            every { getCollection(MongoFormat.COLLECTION) } returns formatCollection
            every { getCollection(MongoTimerStore.REGISTRY) } returns registryCollection
            every { getCollection("wow_timer__shop__order") } returns timerCollection
        }
        val client = mockk<MongoClient>(relaxed = true) { every { getDatabase("wow") } returns database }
        val store = MongoTimerStore(
            client = client,
            databaseName = "wow",
            context = "shop",
            partitions = 4,
            ddl = Ddl.NONE,
            sharding = MongoSharding.NONE,
        )

        assertThrownBy<IllegalStateException> {
            runBlocking { store.find(owner, "k") }
        }.hasMessageContaining("mg_find_future_status_101").hasMessageContaining("is not one this version of Wow reads")

        currentDoc = knownStatusDoc
        store.find(owner, "k")?.id.assert().isEqualTo("t-ok")
    }
}
