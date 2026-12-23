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
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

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
                report = { printed += it },
            ).compare(order)
        }
        report.passed.assert().describedAs(printed.toString()).isTrue()
        report.compared.assert().isEqualTo(1)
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
}
