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

package me.ahoo.wow.migrate

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonTimestamp
import org.bson.Document
import org.bson.types.Binary
import org.bson.types.ObjectId
import org.bson.types.Symbol
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.MethodSource

class MongoNineXSnapshotSourceTest {
    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val database = NineXMongoStore.example()
    private val source = MongoNineXSnapshotSource(database)

    @Test
    fun `the snapshots read as the 9x example wrote them, decimals exact`() {
        val snapshot = source.snapshots(order, null, 10).single()
        snapshot.assert().isEqualTo(NineXExample.snapshot("order-snapshot.json"))
        snapshot.state.get("paidAmount").decimalValue().assert().isEqualTo("25.00".toBigDecimal())
        source.snapshots(cart, null, 10).single().aggregateId.id.assert().isEqualTo("0VY3GwKq4OmV001")
        source.instances(order).assert().isEqualTo(1)
        source.deleted(order).assert().isEqualTo(0)
    }

    @Test
    fun `a snapshot reads by its instance id, and an id the store does not hold reads none`() {
        val expected = NineXExample.snapshot("order-snapshot.json")
        source.snapshot(order, expected.aggregateId.id).assert().isEqualTo(expected)
        source.snapshot(order, "none").assert().isNull()
        source.snapshot(cart, expected.aggregateId.id).assert().isNull()
    }

    /** As the old mongo shell leaves a snapshot it saved: every number of it a double (#10300). */
    @Test
    fun `a snapshot whose numbers are doubles is compared as any other`() {
        database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}").updateMany(
            Document(),
            Document("\$set", Document("version", 4.0).append("snapshotTime", 1.792004186981E12)),
        )
        source.snapshots(order, null, 10).single().assert().isEqualTo(NineXExample.snapshot("order-snapshot.json"))

        val streams = MongoNineXEventSource(database)
        val log = InMemoryEventLog(4)
        val checkpoints = InMemoryCheckpointRepository()
        val printed = mutableListOf<String>()
        val report = runBlocking {
            EventStreamImporter(streams, NineXExample.plan, { log }, checkpoints).importAll(order)
            StateComparison(
                source,
                streams,
                NineXExample.plan,
                MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel)),
                { log },
                checkpoints,
                codec = EventCodec(),
                report = { printed += it },
            ).compare(order)
        }
        report.passed.assert().describedAs(printed.toString()).isTrue()
        report.compared.assert().isEqualTo(1)
    }

    /**
     * #10545: a snapshot that does not read makes `compare` compare every instance again, unless the map excludes its
     * instance, the empty id's snapshot having it as `""` or as null.
     */
    @ParameterizedTest(name = "{0} as {1}")
    @CsvSource(
        "order-broken,order-broken",
        "(empty),''",
        "(empty),",
        "(empty),5",
        "65f0c0c0c0c0c0c0c0c0c0c0,65f0c0c0c0c0c0c0c0c0c0c0",
    )
    fun `a snapshot that does not read, of an instance the map excludes, is not read as taken since`(
        stream: String,
        id: String?,
    ) {
        database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}").insertOne(
            Document("_id", id?.toIntOrNull() ?: id?.takeIf(ObjectId::isValid)?.let(::ObjectId) ?: id)
                .append("contextName", order.context).append("aggregateName", order.name)
                .append("version", "4"),
        )
        assertThrows<MigrationException> { source.takenSince(order, 0, null, 10, setOf("another")) }

        val streams = MongoNineXEventSource(database).also { it.ensureCommitTimeIndex(order) }
        val plan = NineXExample.planExcluding(stream)
        source.takenSince(order, 0, null, 10, plan.excludedIds(order)).assert()
            .containsExactly(NineXExample.snapshot("order-snapshot.json"))
        val log = InMemoryEventLog(4)
        val checkpoints = InMemoryCheckpointRepository()
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        val printed = mutableListOf<String>()
        val comparison = StateComparison(
            source,
            streams,
            plan,
            models,
            { log },
            checkpoints,
            codec = EventCodec(),
            report = { printed += it },
        )
        val reports = runBlocking {
            EventStreamImporter(streams, plan, { log }, checkpoints).importAll(order)
            List(2) { comparison.compare(order) }
        }
        reports.map { it.changed }.assert().describedAs(printed.toString()).containsExactly(null, 0L)
        reports.map { it.passed }.assert().containsExactly(true, true)
    }

    @Test
    fun `snapshots page in aggregate id order, within their context`() {
        val text = NineXExample.resource("order-snapshot.json")
        // Deleted, in this context and in another.
        val deleted = text.replace("\"deleted\":false", "\"deleted\":true")
        NineXMongoStore.saveSnapshot(database, deleted.replace("0VY3GwaK4OmV00E", "z-order"))
        NineXMongoStore.saveSnapshot(
            database,
            deleted.replace("0VY3GwaK4OmV00E", "other-context").replace("example-service", "other-service"),
        )
        val first = source.snapshots(order, null, 1)
        first.single().aggregateId.id.assert().isEqualTo("0VY3GwaK4OmV00E")
        source.snapshots(order, first.single().aggregateId, 10).map { it.aggregateId.id }.assert()
            .containsExactly("z-order")
        source.snapshots(order, NineXAggregateId("z-order", "(0)"), 10).assert().isEmpty()
        source.instances(NineXAggregate("other-service", "order")).assert().isEqualTo(0)
        source.deleted(order).assert().isEqualTo(1)
        source.deleted(NineXAggregate("other-service", "order")).assert().isEqualTo(1)
    }

    @Test
    fun `the ids of the snapshots page as the snapshots do, each with its tenant, though a snapshot does not read`() {
        val text = NineXExample.resource("order-snapshot.json")
        // Under another tenant and without its version, which does not read as a snapshot; and one in another context.
        NineXMongoStore.saveSnapshot(
            database,
            text.replace("0VY3GwaK4OmV00E", "z-order").replace("\"(0)\"", "\"acme\"").replace("\"version\":4,", ""),
        )
        NineXMongoStore.saveSnapshot(
            database,
            text.replace("0VY3GwaK4OmV00E", "other-context").replace("example-service", "other-service"),
        )
        assertThrows<MigrationException> { source.snapshots(order, null, 10) }
        val first = NineXAggregateId("0VY3GwaK4OmV00E", "(0)")
        val second = NineXAggregateId("z-order", "acme")
        source.ids(order, null, 10).assert().containsExactly(first, second)
        source.ids(order, null, 1).assert().containsExactly(first)
        // After an id, whatever its tenant: a snapshot is keyed by its id alone.
        source.ids(order, first.copy(tenantId = "acme"), 10).assert().containsExactly(second)
        source.ids(order, NineXAggregateId("z-order", "(0)"), 10).assert().isEmpty()
    }

    @Test
    fun `snapshots decode DBRef-shaped state sub-documents intact from MongoDB (#9297)`() {
        val stateJson = """{"ref":{"${'$'}ref":"x","${'$'}id":1,"extra":"kept"},"bad":{"${'$'}ref":123,"${'$'}id":null}}"""
        val bsonState = NineXBson.bsonOf(WowJson.mapper.readTree(stateJson)) as Document
        val doc = Document("_id", "dbref-order")
            .append("contextName", order.context)
            .append("aggregateName", order.name)
            .append("tenantId", "(0)")
            .append("version", 1)
            .append("eventId", "dbref-evt")
            .append("firstOperator", "")
            .append("operator", "")
            .append("firstEventTime", 1_000L)
            .append("eventTime", 1_000L)
            .append("snapshotTime", 1_000L)
            .append("deleted", false)
            .append("state", bsonState)
        database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}").insertOne(doc)

        val read = checkNotNull(source.snapshot(order, "dbref-order"))
        WowJson.mapper.writeValueAsString(read.state).assert().isEqualTo(stateJson)

        val paged = source.snapshots(order, after = null, limit = 10).single { it.aggregateId.id == "dbref-order" }
        WowJson.mapper.writeValueAsString(paged.state).assert().isEqualTo(stateJson)
    }

    /**
     * #10589: a 9.x snapshot whose `_id` is no text (null, a number, or an ObjectId) is never passed over by
     * `compare` — neither alone nor beside another unreadable snapshot, at pageSize 1 or 500, nor on a second round
     * with an old `snapshotTime` — while valid snapshots are still compared.
     */
    @ParameterizedTest(name = "{0} (valid={3}, pageSize={4})")
    @MethodSource("nonTextSnapshotIds")
    fun `compare refuses an unexcluded snapshot whose _id is no text, on both rounds and any page size`(
        label: String,
        id: Any?,
        expectedId: String,
        valid: Boolean,
        pageSize: Int,
    ) {
        val collection = database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}")
        val stray = Document("_id", id)
            .append("contextName", order.context)
            .append("aggregateName", order.name)
            .append("tenantId", "(0)")
            .append("version", if (valid) 4 else "4")
            .append("snapshotTime", 1_000L)
            .append("deleted", false)
            .append("state", Document())
        collection.insertOne(stray)
        // Also insert an unrelated unreadable text snapshot when testing a valid stray so pageAfter falls back to ids().
        if (valid) {
            collection.insertOne(
                Document("_id", "order-unreadable")
                    .append("contextName", order.context)
                    .append("aggregateName", order.name)
                    .append("version", "4")
                    .append("snapshotTime", 1_000L),
            )
        }
        val streams = MongoNineXEventSource(database).also { it.ensureCommitTimeIndex(order) }
        val log = InMemoryEventLog(4)
        val checkpoints = InMemoryCheckpointRepository()
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        val printed = mutableListOf<String>()
        val comparison = StateComparison(
            source,
            streams,
            NineXExample.plan,
            models,
            { log },
            checkpoints,
            CompareOptions(pageSize = pageSize),
            { printed += it },
            codec = EventCodec(),
        )
        val reports = runBlocking {
            EventStreamImporter(streams, NineXExample.plan, { log }, checkpoints).importAll(order)
            List(2) { comparison.compare(order) }
        }
        reports.forEach { report ->
            report.failed.assert().describedAs("$label: $printed").isEqualTo(if (valid) 2L else 1L)
            report.differing.assert().describedAs("$label: $printed").isEqualTo(0L)
        }
        reports[0].compared.assert().describedAs("$label: $printed").isEqualTo(1L)
        reports[1].changed.assert().describedAs("$label: $printed").isEqualTo(if (valid) 2L else 1L)
        printed.count {
            it.startsWith("FAILED the 9.x snapshot $expectedId of example-service.order:") && "which is no text" in it
        }.assert().describedAs("$label: $printed").isEqualTo(2)
    }

    @Test
    fun `an ObjectId snapshot sharing its hex with a text snapshot is still refused, and non-text tenant or BSON fails by name`() {
        val hex = "65f0c0c0c0c0c0c0c0c0c0c0"
        val collection = database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}")
        val valid = Document("_id", hex)
            .append("contextName", order.context)
            .append("aggregateName", order.name)
            .append("tenantId", "(0)")
            .append("version", 4)
            .append("state", Document())
        collection.insertOne(valid)
        collection.insertOne(Document(valid).append("_id", ObjectId(hex)))
        assertThrows<MigrationException> { source.snapshot(order, hex) }.message.assert()
            .contains("9.x snapshot $hex", "has _id", "ObjectId", "which is no text")

        // Raw ObjectId tenantId and unsupported BSON value in state are both refused naming the snapshot.
        collection.insertOne(Document(valid).append("_id", "oid-tenant").append("tenantId", ObjectId(hex)))
        assertThrows<MigrationException> { source.snapshot(order, "oid-tenant") }.message.assert()
            .contains("9.x snapshot oid-tenant", "tenantId", "ObjectId", "which is no text")

        collection.insertOne(
            Document(valid).append("_id", "ts-state").append("state", Document("at", BsonTimestamp(1, 1))),
        )
        assertThrows<MigrationException> { source.snapshot(order, "ts-state") }.message.assert()
            .startsWith("9.x snapshot ts-state: Unsupported BSON value of type ")

        // Under a 1% sample, a non-text snapshot still fails rather than being silently skipped.
        val streams = MongoNineXEventSource(database).also { it.ensureCommitTimeIndex(order) }
        val log = InMemoryEventLog(4)
        val checkpoints = InMemoryCheckpointRepository()
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        val sample = (1 until CompareOptions.ALL).first {
            !CompareOptions(sample = it).sampled(NineXAggregateId(hex, "(0)"))
        }
        val report = runBlocking {
            EventStreamImporter(streams, NineXExample.plan, { log }, checkpoints).importAll(order)
            StateComparison(
                source,
                streams,
                NineXExample.plan,
                models,
                { log },
                checkpoints,
                CompareOptions(sample = sample),
                codec = EventCodec(),
            ).compare(order)
        }
        report.failed.assert().isEqualTo(3L)

        // Binary _id renders readably (not Binary@...) and uppercase hex exclusion does not hide an ObjectId.
        collection.insertOne(Document(valid).append("_id", Binary(byteArrayOf(1, 2, 3))))
        assertThrows<MigrationException> { source.snapshot(order, "") }.message.assert()
            .doesNotContain("Binary@").contains("Binary", "which is no text")
        assertThrows<MigrationException> { source.takenSince(order, 0, null, 10, setOf(hex.uppercase())) }
            .message.assert().contains("which is no text")
    }

    @Test
    fun `compare terminates cleanly on a strays-only snapshot collection and skips excluded strays at pageSize 1`() {
        val collection = database.getCollection("order${MongoNineXSnapshotSource.SUFFIX}")
        val oid = ObjectId("65f0c0c0c0c0c0c0c0c0c0c0")
        collection.deleteMany(Document())
        collection.insertOne(
            Document("_id", 5).append("contextName", order.context).append("aggregateName", order.name)
                .append("version", 4).append("state", Document()),
        )
        collection.insertOne(
            Document("_id", oid).append("contextName", order.context).append("aggregateName", order.name)
                .append("version", 4).append("state", Document()),
        )
        val streams = MongoNineXEventSource(database).also { it.ensureCommitTimeIndex(order) }
        val log = InMemoryEventLog(4)
        val models = MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel))
        val checkpoints = InMemoryCheckpointRepository()
        runBlocking {
            EventStreamImporter(streams, NineXExample.plan, { log }, checkpoints).importAll(order)
            val failedReport = StateComparison(
                source,
                streams,
                NineXExample.plan,
                models,
                { log },
                checkpoints,
                CompareOptions(pageSize = 1),
                codec = EventCodec(),
            ).compare(order)
            failedReport.failed.assert().isEqualTo(2L)

            val excludedPlan = NineXExample.planExcluding(RefusedIds.EMPTY, oid.toHexString())
            val excludedReport = StateComparison(
                source,
                streams,
                excludedPlan,
                models,
                { log },
                checkpoints,
                CompareOptions(pageSize = 1, restart = true),
                codec = EventCodec(),
            ).compare(order)
            excludedReport.failed.assert().isEqualTo(0L)
            excludedReport.compared.assert().isEqualTo(0L)
        }
    }

    companion object {
        @JvmStatic
        fun nonTextSnapshotIds(): List<Arguments> {
            val oid = ObjectId("65f0c0c0c0c0c0c0c0c0c0c0")
            return listOf(
                Arguments.of("null", null, RefusedIds.EMPTY, true, 1),
                Arguments.of("null", null, RefusedIds.EMPTY, false, 500),
                Arguments.of("int", 5, RefusedIds.EMPTY, true, 1),
                Arguments.of("int", 5, RefusedIds.EMPTY, false, 500),
                Arguments.of("ObjectId", oid, oid.toHexString(), true, 1),
                Arguments.of("ObjectId", oid, oid.toHexString(), false, 500),
                Arguments.of("Symbol(0)", Symbol("0"), "0", true, 1),
                Arguments.of("Symbol(0)", Symbol("0"), "0", false, 500),
                Arguments.of("Symbol(zzz)", Symbol("zzz"), "zzz", true, 1),
                Arguments.of("Symbol(zzz)", Symbol("zzz"), "zzz", false, 500),
            )
        }
    }
}
