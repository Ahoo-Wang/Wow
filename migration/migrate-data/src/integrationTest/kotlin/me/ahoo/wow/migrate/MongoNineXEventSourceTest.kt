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

import com.mongodb.client.MongoClients
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.BsonUndefined
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class MongoNineXEventSourceTest {
    private val order = NineXAggregate("example-service", "order")
    private val cart = NineXAggregate("example-service", "cart")
    private val database = NineXMongoStore.example()
    private val source = MongoNineXEventSource(database)

    @Test
    fun `the inventory holds what the 9x example wrote`() {
        val inventories = source.inventory().associateBy { it.aggregate }
        inventories.keys.assert().containsExactlyInAnyOrder(order, cart)
        inventories.getValue(order).also {
            it.streams.assert().isEqualTo(4)
            it.events.assert().containsEntry(NineXEventType("order_created", "0.0.1"), 1L)
            it.commands.assert().isEqualTo(
                mapOf("create_order" to 1L, "change_address" to 1L, "pay_order" to 1L, "ship_order" to 1L)
            )
            it.streamsWithoutCommand.assert().isEqualTo(0)
        }
        inventories.getValue(cart).commands.assert().containsEntry("add_cart_item", 2L)
        val inMemory = InMemoryNineXEventSource(NineXExample.streams()).inventory().associateBy { it.aggregate }
        inventories.getValue(order).streamEventTypes.assert().isEqualTo(inMemory.getValue(order).streamEventTypes)
        inventories.getValue(cart).streamEventTypes.assert().isEqualTo(inMemory.getValue(cart).streamEventTypes)
        MappingCheck(NineXExample.plan).check(inventories.values.toList()).passed.assert().isTrue()
    }

    @Test
    fun `the inventory counts streams by the set of event types they hold`() {
        val shipped = NineXExample.resource("order-stream-v4.json")
        val event = """{"id":"0VY3GwcK4OmV00R","name":"order_shipped","revision":"0.0.1","""
        val noted = """{"id":"noted","name":"order_noted","body":{}}"""
        val twice = shipped.replace("\"0VY3GwcK4OmV00Q\"", "\"twice-1\"").replace("0VY3GwaK4OmV00E", "twice-1")
            .replace(event, "$noted,$event")
        val reversed = shipped.replace("\"0VY3GwcK4OmV00Q\"", "\"twice-2\"").replace("0VY3GwaK4OmV00E", "twice-2")
            .replace("\"body\":{}}]", "\"body\":{}},$noted]")
        NineXMongoStore.insert(database, twice)
        NineXMongoStore.insert(database, reversed)
        val shape =
            setOf(NineXEventType("order_noted", NineXStream.DEFAULT_REVISION), NineXEventType("order_shipped", "0.0.1"))
        source.inventory().first { it.aggregate == order }.streamEventTypes.assert()
            .containsEntry(shape, 2L)
            .containsEntry(setOf(NineXEventType("order_shipped", "0.0.1")), 1L)
    }

    @Test
    fun `the inventory counts streams that record no command`() {
        val text = NineXExample.resource("order-stream-v1.json")
            .replace(",\"upstream_name\":\"create_order\"", "")
        val other = text.replace("0VY3GwaK4OmV00E", "other-order").replace("0VY3Gwb94OmV00H", "other-stream")
        NineXMongoStore.insert(database, other)
        source.inventory().first { it.aggregate == order }.streamsWithoutCommand.assert().isEqualTo(1)
    }

    @Test
    fun `the inventory counts a stream whose command header is blank as recording no command`() {
        val text = NineXExample.resource("order-stream-v1.json")
        fun blank(command: String, id: String) =
            text.replace("\"upstream_name\":\"create_order\"", "\"upstream_name\":\"$command\"")
                .replace("0VY3GwaK4OmV00E", "$id-order").replace("0VY3Gwb94OmV00H", "$id-stream")
        NineXMongoStore.insert(database, blank("", "empty"))
        NineXMongoStore.insert(database, blank(" ", "blank"))
        source.inventory().first { it.aggregate == order }.run {
            commands.keys.assert()
                .containsExactlyInAnyOrder("create_order", "change_address", "pay_order", "ship_order")
            commands.assert().containsEntry("create_order", 1L)
            streamsWithoutCommand.assert().isEqualTo(2)
        }
    }

    @Test
    fun `the inventory counts a stream that holds no body as one of no event types`() {
        // 9.x always writes a body; a store can still hold a document without one.
        @Suppress("UNCHECKED_CAST")
        val fields = WowJson.mapper.readValue(NineXExample.resource("order-stream-v1.json"), LinkedHashMap::class.java)
            as Map<String, Any?>
        val stream = Document(fields - "id" - "body")
        stream["_id"] = "bodiless"
        stream["aggregateId"] = "bodiless-order"
        database.getCollection("order${MongoNineXEventSource.SUFFIX}").insertOne(stream)
        source.inventory().first { it.aggregate == order }.run {
            streams.assert().isEqualTo(5)
            streamEventTypes.assert().containsEntry(emptySet(), 1L)
        }
    }

    @Test
    fun `the inventory should read the command of an older 9x's dotted header, or of command name alone`() {
        val text = NineXExample.resource("order-stream-v1.json")
        fun renamed(header: String, id: String) = text.replace("\"upstream_name\":", "\"$header\":")
            .replace("0VY3GwaK4OmV00E", "$id-order").replace("0VY3Gwb94OmV00H", "$id-stream")
        NineXMongoStore.insert(database, renamed(NineXHeaders.DOTTED_UPSTREAM_NAME, "dotted"))
        NineXMongoStore.insert(database, renamed(NineXHeaders.COMMAND_NAME, "named"))
        source.inventory().first { it.aggregate == order }.run {
            commands.assert().containsEntry("create_order", 3L)
            streamsWithoutCommand.assert().isEqualTo(0)
        }
        listOf("dotted", "named").forEach { id ->
            source.streams(order, NineXAggregateId("$id-order", "(0)"), 1, 1).single().commandName.assert()
                .isEqualTo("create_order")
        }
    }

    @Test
    fun `the check should warn of the headers the import drops, each with its streams, by the inventory's count`() {
        val text = NineXExample.resource("order-stream-v1.json")
        val streams = listOf(
            """"app_id":"web","app.id":"w","trace.id":"t","command.wait.stage":"s",""",
            """"remote_ip":"10.0.0.1","app_id":"web",""",
            """"app_id":"web","remote_ip":"10.0.0.1","local_first":"true",""",
        ).mapIndexed { index, headers ->
            text.replace("\"header\":{", "\"header\":{$headers").replace("0VY3GwaK4OmV00E", "order-$index")
                .replace("0VY3Gwb94OmV00H", "stream-$index")
        } + text.replace(Regex("\"header\":\\{[^}]*}"), "\"header\":null").replace("0VY3GwaK4OmV00E", "headless")
            .replace("0VY3Gwb94OmV00H", "headless-stream")
        streams.forEach { NineXMongoStore.insert(database, it) }
        val inventory = source.inventory().first { it.aggregate == order }
        val map = NineXExample.map.copy(headers = mapOf("remote_ip" to "ip"))
        MappingCheck(MigrationPlan(map, NineXExample.manifest)).check(listOf(inventory)).warnings
            .single { "drops these headers" in it }.assert()
            .contains("example-service.order: ", "keep: \"app.id\" (1 streams), \"app_id\" (3 streams); to keep one")
        // The streams of a command are one count, whatever headers they record.
        inventory.commands.assert().containsEntry("create_order", 4L)
        inventory.streamsWithoutCommand.assert().isEqualTo(1)
        inventory.streams.assert().isEqualTo(8)
    }

    @Test
    fun `the inventory should list the instances whose id V10 refuses, an absent or null id as the empty one`() {
        NineXMongoStore.collidable(database, order.name)
        val text = NineXExample.resource("order-stream-v1.json")
        fun insert(stream: String, aggregateId: String?, tenantId: String = "(0)") = NineXMongoStore.insert(
            database,
            text.replace("\"0VY3Gwb94OmV00H\"", "\"$stream\"")
                .replace("\"tenantId\":\"(0)\"", "\"tenantId\":\"$tenantId\"")
                .replace(
                    "\"aggregateId\":\"0VY3GwaK4OmV00E\",",
                    aggregateId?.let { "\"aggregateId\":${RefusedIds.quoted(it)}," }.orEmpty(),
                ),
        )
        insert("absent", null)
        NineXMongoStore.insert(
            database,
            text.replace("\"0VY3Gwb94OmV00H\"", "\"null\"").replace("\"0VY3GwaK4OmV00E\"", "null")
        )
        insert("empty", "")
        insert("empty-t2", "", tenantId = "t2")
        insert("blank", " ")
        insert("unassigned", AggregateRef.UNASSIGNED)
        source.inventory().first { it.aggregate == order }.refusedIds.assert().isEqualTo(
            mapOf(
                NineXAggregateId("", "(0)") to 3L,
                NineXAggregateId("", "t2") to 1L,
                NineXAggregateId(" ", "(0)") to 1L,
                NineXAggregateId(AggregateRef.UNASSIGNED, "(0)") to 1L,
            ),
        )
        // Each reads as the in-memory store reads it, the absent and null ids as the empty one.
        source.aggregateIds(order, null, 10).assert().contains(NineXAggregateId("", "(0)"), NineXAggregateId("", "t2"))
        source.streams(order, NineXAggregateId("", "t2"), 1, 10).single().id.assert().isEqualTo("empty-t2")
        source.committedSince(order, 0, null, 100).count { it.aggregateId.id.isEmpty() }.assert().isEqualTo(4)
    }

    @Test
    fun `the inventory should list a refused id that records no tenant under the empty tenant`() {
        val text = NineXExample.resource("order-stream-v1.json")
        NineXMongoStore.insert(
            database,
            text.replace("\"0VY3Gwb94OmV00H\"", "\"untenanted\"").replace("\"aggregateId\":\"0VY3GwaK4OmV00E\",", "")
                .replace("\"tenantId\":\"(0)\",", ""),
        )
        source.inventory().first { it.aggregate == order }.refusedIds.assert()
            .isEqualTo(mapOf(NineXAggregateId("", "") to 1L))
    }

    @Test
    fun `the inventory should count the streams that record no tenant, by their id`() {
        NineXMongoStore.collidable(database, order.name)
        val text = NineXExample.resource("order-stream-v1.json")
        fun insert(stream: String, id: String, tenant: String?) = NineXMongoStore.insert(
            database,
            text.replace("\"0VY3Gwb94OmV00H\"", "\"$stream\"").replace("\"0VY3GwaK4OmV00E\"", "\"$id\"")
                .replace("\"tenantId\":\"(0)\",", tenant?.let { "\"tenantId\":${RefusedIds.quoted(it)}," }.orEmpty()),
        )
        insert("absent", "o-1", null)
        insert("blank", "o-1", " ")
        insert("other", "o-2", "")
        source.inventory().first { it.aggregate == order }.tenantless
            .assert().isEqualTo(mapOf("o-1" to 2L, "o-2" to 1L))
        // Each reads as of the blank tenant, as the in-memory store reads it.
        source.aggregateIds(order, null, 10).filter { it.id == "o-2" }
            .assert().containsExactly(NineXAggregateId("o-2", ""))
        source.tenantsOf(order, "o-1").assert().containsExactly("", " ")
        // The walk reads them as streams does: the absent tenant's as the empty one's, the blank ones by their own
        // tenant (#7319: it passes over none).
        source.instances(order, null, 10, 100).filter { it.id.id.startsWith("o-") }
            .map { "${it.id}:${it.streams.map { stream -> stream.id }}" }.assert()
            .containsExactly("/o-1:[absent]", " /o-1:[blank]", "/o-2:[other]")
        source.streams(order, NineXAggregateId("o-1", ""), 1, 10).map { it.id }.assert().containsExactly("absent")
    }

    @Test
    fun `instances, streams and commits read in their orders, exactly`() {
        val first = NineXExample.stream("order-stream-v1.json")
        NineXMongoStore.insert(
            database,
            NineXExample.resource("order-stream-v1.json")
                .replace(first.aggregateId.id, "z-order")
                .replace(first.id, "z-stream"),
        )
        val ids = source.aggregateIds(order, null, 1)
        ids.assert().containsExactly(first.aggregateId)
        source.aggregateIds(order, ids.last(), 10).assert().containsExactly(NineXAggregateId("z-order", "(0)"))
        source.aggregateIds(order, NineXAggregateId("z-order", "(0)"), 10).assert().isEmpty()

        val streams = source.streams(order, first.aggregateId, 2, 2)
        streams.map { it.version }.assert().containsExactly(2, 3)
        source.streams(order, first.aggregateId, 1, 1).single().assert().isEqualTo(first)

        val committed = source.committedSince(order, first.createTime, null, 2)
        committed.map { it.version }.assert().containsExactly(1, 1)
        val after = committed.last().let { NineXPosition(it.createTime, it.id) }
        val next = source.committedSince(order, first.createTime, after, 10)
        next.map { it.version }.assert().containsExactly(2, 3, 4)
        source.committedSince(order, Long.MAX_VALUE, null, 10).assert().isEmpty()

        // A tail pass ends at the latest stream committed when it starts, that stream included.
        val latest = checkNotNull(source.lastCommitted(order))
        latest.assert().isEqualTo(next.last().let { NineXPosition(it.createTime, it.id) })
        source.committedSince(order, first.createTime, null, 10, until = latest).size.assert().isEqualTo(5)
        val third = next[1].let { NineXPosition(it.createTime, it.id) }
        source.committedSince(order, first.createTime, null, 10, until = third).map { it.version }.assert()
            .containsExactly(1, 1, 2, 3)
        source.lastCommitted(NineXAggregate("example-service", "nothing")).assert().isNull()
    }

    @Test
    fun `the tenants at streams' keys are found by the version's value, of the aggregate's own context`() {
        NineXMongoStore.collidable(database, order.name)
        val text = NineXExample.resource("order-stream-v1.json")
        fun insert(id: String, version: Any, tenant: Any? = "t1", change: (Document) -> Unit = {}) =
            NineXMongoStore.insert(database, text) { document ->
                document["_id"] = "s-$id-$version-$tenant"
                document.append("aggregateId", id).append("version", version).append("tenantId", tenant)
                change(document)
            }
        insert("o-1", 1)
        insert("o-1", 1, "t2")
        insert("o-1", 2)
        insert("o-2", 8.0)
        insert("o-3", 2L, null)
        insert("o-4", 1) { it["contextName"] = "another-service" }
        // A list holding the version, a text and a fraction are no version of it.
        insert("o-5", listOf(1, 2))
        insert("o-6", "1")
        insert("o-7", 1.5)
        // A list holding the id is no id of it.
        insert("o-list", 1, "t3") { it["aggregateId"] = listOf("o-1", "other") }

        val held = mapOf(
            NineXStreamKey("o-1", 1) to setOf("t1", "t2"),
            NineXStreamKey("o-1", 2) to setOf("t1"),
            NineXStreamKey("o-2", 8) to setOf("t1"),
            NineXStreamKey("o-3", 2) to setOf(""),
        )
        val lacking = listOf(NineXStreamKey("o-1", 3), NineXStreamKey("o-2", 7)) +
            listOf("o-4", "o-5", "o-6", "o-7", "other", "none").map { NineXStreamKey(it, 1) }
        source.tenantsAt(order, held.keys + lacking).assert().isEqualTo(held)
        source.tenantsAt(order, emptyList()).assert().isEmpty()
        source.tenantsAt(NineXAggregate("example-service", "nothing"), held.keys).assert().isEmpty()
        // However many keys one read names.
        val collection = database.getCollection("order${MongoNineXEventSource.SUFFIX}")
        listOf(1, 2, 100).forEach { idsPerRead ->
            MongoNineXHistories(collection, idsPerRead).tenantsAt(order.context, held.keys + lacking).assert()
                .isEqualTo(held)
        }
    }

    @Test
    fun `the latest commit time is read as a stream's, and one that is no whole number is named, not cut`() {
        val latest = checkNotNull(source.lastCommitted(order))
        val streams = database.getCollection("order_event_stream")
        fun stored(createTime: Any) = streams.updateOne(
            Document("_id", latest.streamId),
            Document("\$set", Document("createTime", createTime)),
        )
        stored(latest.createTime.toDouble())
        source.lastCommitted(order).assert().isEqualTo(latest)
        // Cut to a whole one, it would bound a tail's pass before the very stream it came from.
        stored(latest.createTime + 0.5)
        val refusal = "9.x stream ${latest.streamId} has createTime"
        assertThrows<MigrationException> { source.lastCommitted(order) }.message.assert()
            .isEqualTo("$refusal ${latest.createTime + 0.5}, not a whole number a Long holds.")
        // A text bounds nothing: it is no commit time, and is refused as a stream in no range.
        stored("now")
        checkNotNull(source.lastCommitted(order)).createTime.assert().isLessThan(latest.createTime)
        assertThrows<MigrationException> { source.unplaced(order, 10, emptySet()) }.message.assert()
            .isEqualTo("$refusal \"now\", not a whole number a Long holds.")
    }

    @Test
    fun `the tail's index is missing until created, once`() {
        source.missingCommitTimeIndexes(listOf(order, cart)).assert().isEqualTo(
            mapOf(
                "order_event_stream" to "db.getCollection(\"order_event_stream\").createIndex({ createTime: 1, _id: 1 })",
                "cart_event_stream" to "db.getCollection(\"cart_event_stream\").createIndex({ createTime: 1, _id: 1 })",
            ),
        )
        source.ensureCommitTimeIndex(order)
        source.ensureCommitTimeIndex(order)
        source.missingCommitTimeIndexes(listOf(order, cart)).keys.assert().containsExactly("cart_event_stream")
        database.getCollection("order_event_stream").listIndexes()
            .count { MongoNineXIndexes.isAscending(it.get("key", org.bson.Document::class.java), "createTime", "_id") }
            .assert().isEqualTo(1)
    }

    @Test
    fun `streams and reservations decode DBRef-shaped sub-documents intact from MongoDB (#9297)`() {
        val payloadJson = """{"ref":{"${'$'}ref":"x","${'$'}id":1,"extra":"kept"},"bad":{"${'$'}ref":123,"${'$'}id":null}}"""
        val bsonBody = NineXBson.bsonOf(WowJson.mapper.readTree(payloadJson)) as Document
        val stream = Document("_id", "dbref-stream")
            .append("contextName", order.context)
            .append("aggregateName", order.name)
            .append("aggregateId", "dbref-order")
            .append("tenantId", "(0)")
            .append("version", 1)
            .append("commandId", "dbref-cmd")
            .append("requestId", "dbref-req")
            .append("createTime", 1_000L)
            .append("header", Document())
            .append("size", 1)
            .append(
                "body",
                listOf(
                    Document("id", "dbref-evt")
                        .append("name", "order_noted")
                        .append("revision", "0.0.1")
                        .append("body", bsonBody),
                ),
            )
        database.getCollection("order${MongoNineXEventSource.SUFFIX}").insertOne(stream)

        val read = source.streams(order, NineXAggregateId("dbref-order", "(0)"), 1, 1).single()
        WowJson.mapper.writeValueAsString(read.events.single().body).assert().isEqualTo(payloadJson)

        val walked = source.instances(order, after = null, limit = 10, maxStreams = 20)
            .single { it.id.id == "dbref-order" }
        WowJson.mapper.writeValueAsString(walked.streams.single().events.single().body).assert().isEqualTo(payloadJson)

        NineXMongoStore.prepare(database, "order_ref", "k-1", bsonBody, NineXPreparedKey.TTL_FOREVER)
        val reservation = checkNotNull(MongoNineXReservationSource(database).key("order_ref", "k-1"))
        WowJson.mapper.writeValueAsString(reservation.value).assert().isEqualTo(payloadJson)
    }

    @Test
    fun `the identity is the store's under any address, and another for a copy that did not keep its UUIDs (#9850)`() {
        val identity = source.identity(listOf(order, cart))
        // Each mapped collection's UUID as 32 hex digits, by its name.
        identity.keys.assert().containsExactly(
            "cart${MongoNineXEventSource.SUFFIX}",
            "order${MongoNineXEventSource.SUFFIX}"
        )
        identity.values.forEach { it.assert().matches("[0-9a-f]{32}") }
        identity.assert().isEqualTo(source.identity(listOf(order, cart)))
        // The same server under another address.
        val address = WowContainers.mongoUrl.let {
            if ("localhost" in it) it.replace("localhost", "127.0.0.1") else it.replace("127.0.0.1", "localhost")
        }
        MongoClients.create(address).use { other ->
            MongoNineXEventSource(other.getDatabase(database.name)).identity(listOf(order, cart))
                .assert().isEqualTo(identity)
        }
        // A copy restored without --preserveUUID: the same documents in collections created anew.
        val copy = NineXMongoStore.client.getDatabase("${database.name}_copy")
        database.listCollectionNames().filter { it.endsWith(MongoNineXEventSource.SUFFIX) }.forEach { name ->
            copy.getCollection(name).insertMany(database.getCollection(name).find().toList())
        }
        MongoNineXEventSource(copy).identity(listOf(order, cart)).assert().isNotEqualTo(identity)
        // A collection the map does not name, an event stream's or another's, leaves it as it is.
        database.createCollection("unrelated")
        database.createCollection("unmapped${MongoNineXEventSource.SUFFIX}")
        source.identity(listOf(order, cart)).assert().isEqualTo(identity)
    }

    /**
     * #10589: a stream whose `header` is no document or whose `body` is a value but no array does not end the
     * inventory in a MongoCommandException; excluding its instance lets `check` pass even without a `defaultCommand`.
     */
    @ParameterizedTest(name = "{0} = {1}")
    @MethodSource("unexpectedStreamFields")
    fun `the inventory does not abort on a non-object header or non-array body, and excluding the instance passes`(
        field: String,
        value: Any,
    ) {
        val collection = database.getCollection("order${MongoNineXEventSource.SUFFIX}")
        val broken = checkNotNull(collection.find(Document("_id", "0VY3Gwb94OmV00H")).first())
            .let { Document(it) }
            .append("_id", "bad-$field")
            .append("aggregateId", "bad-order")
            .append(field, value)
        collection.insertOne(broken)

        val inventory = source.inventory().first { it.aggregate == order }
        inventory.streams.assert().isEqualTo(5)
        inventory.streamsWithoutCommand.assert().isEqualTo(0)
        MappingCheck(NineXExample.planExcluding("bad-order")).check(listOf(inventory)).passed.assert().isTrue()

        // Without exclusion, reading the stream refuses it by its name.
        assertThrows<MigrationException> {
            source.streams(order, NineXAggregateId("bad-order", "(0)"), 1, 10)
        }.message.assert().contains("9.x stream bad-$field")
    }

    @Test
    fun `a stream whose header is BSON undefined still counts as recording no command`() {
        val collection = database.getCollection("order${MongoNineXEventSource.SUFFIX}")
        val undefined = checkNotNull(collection.find(Document("_id", "0VY3Gwb94OmV00H")).first())
            .let { Document(it) }
            .append("_id", "undef-header")
            .append("aggregateId", "undef-order")
            .append("header", BsonUndefined())
        collection.insertOne(undefined)

        val inventory = source.inventory().first { it.aggregate == order }
        inventory.streamsWithoutCommand.assert().isEqualTo(1)
        source.streams(order, NineXAggregateId("undef-order", "(0)"), 1, 1).single().header.assert().isEmpty()
    }

    companion object {
        @JvmStatic
        fun unexpectedStreamFields(): List<Arguments> = listOf(
            Arguments.of("header", "create_order"),
            Arguments.of("header", 7),
            Arguments.of("header", listOf("a")),
            Arguments.of("body", 7),
            Arguments.of("body", "bad"),
            Arguments.of("body", Document("name", "unmapped_event")),
        )
    }
}
