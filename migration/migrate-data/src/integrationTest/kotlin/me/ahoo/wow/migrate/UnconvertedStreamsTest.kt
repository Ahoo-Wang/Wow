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

import com.mongodb.client.MongoCollection
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.bson.types.Binary
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger

/**
 * #10410: a stream of a 9.x MongoDB store the import cannot take is named by `check` before anything is imported, into
 * MongoDB too, whatever a person's change by hand left in its fields: a missing one, or one of another type than the
 * text 9.x writes, on which the driver throws without a word of the stream.
 */
class UnconvertedStreamsTest {
    @TempDir
    lateinit var directory: Path

    private val database = NineXMongoStore.example()
    private val order = NineXAggregate("example-service", "order")
    private val orders: MongoCollection<Document> = database.getCollection("order_event_stream")
    private val source = MongoNineXEventSource(database)
    private val output = ByteArrayOutputStream()

    private fun run(vararg args: String): Int {
        output.reset()
        return MigrateData(PrintStream(output, true)).run(args.toList())
    }

    /** The example's order as the instance [id], as a person left it: with [change]. */
    private fun insert(id: String, change: (Document) -> Unit) =
        NineXMongoStore.insert(database, NineXExample.resource("order-stream-v1.json")) {
            it.append("_id", "s-$id").append("aggregateId", id)
            it.append("commandId", "c-$id").append("requestId", "r-$id")
            // Committed now, so that the tail's first page holds it.
            it.append("createTime", System.currentTimeMillis())
            change(it)
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    fun `a stream the import cannot take is named before any is imported, and excluded the rest imports`(
        @Suppress("UNUSED_PARAMETER") field: String,
        change: (Document) -> Unit,
        problem: String,
    ) {
        insert("broken", change)
        val config = config(NineXExample.MAP_TEXT)
        listOf("check", "import").forEach { command ->
            run(command, "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
            output.toString().lines().filter { it.startsWith("PROBLEM") }.assert().containsExactly("PROBLEM $problem")
            output.toString().assert().doesNotContain("streams imported")
        }
        val excluding = NineXExample.MAP_TEXT.replaceFirst(
            "{",
            """{ "excluded": [{ "aggregate": "example-service.order", "stream": "broken", "reason": "By hand" }],""",
        )
        run("import", "--config", config(excluding)).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        output.toString().assert().contains("example-service.order done: 1 instances, 4 streams imported")
        // What follows 9.x reads by commit time, and passes over the instance as the import did.
        listOf(arrayOf("tail", "--once"), arrayOf("import", "--final")).forEach { command ->
            run(*command, "--config", directory.resolve("migrate-data.json").toString()).assert()
                .describedAs(output.toString()).isEqualTo(MigrateData.OK)
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("strangers")
    fun `a stream that names no aggregate is named, as no walk reads it`(field: String, name: Any?) {
        insert("broken") { it.append(field, name) }
        val effect =
            if (field == "contextName") "so the import would never read it" else "and the import would stop at it"
        listOf("check", "import").forEach { command ->
            run(command, "--config", config(NineXExample.MAP_TEXT)).assert().isEqualTo(MigrateData.FAILED)
            output.toString().lines().filter { it.isNotEmpty() }.assert().containsExactly(
                "FAILED 9.x stream s-broken of order_event_stream has no $field that is a text, $effect; correct it " +
                    "in the 9.x store, or remove the stream.",
            )
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonScalarCommands")
    fun `a command header that is an object, array, date or binary is not counted when excluded`(
        @Suppress("UNUSED_PARAMETER") kind: String,
        value: Any,
    ) {
        insert("broken") { it.append("header", Document("upstream_name", value)) }
        source.inventory().first { it.aggregate == order }.run {
            commands.keys.assert().containsExactlyInAnyOrder(
                "create_order",
                "change_address",
                "pay_order",
                "ship_order",
            )
            streamsWithoutCommand.assert().isEqualTo(0)
        }
        val excluding = NineXExample.MAP_TEXT.replaceFirst(
            "{",
            """{ "excluded": [{ "aggregate": "example-service.order", "stream": "broken", "reason": "By hand" }],""",
        )
        val config = config(excluding)
        run("check", "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        run("import", "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
    }

    /** What reads the store beside the walk goes on past such a stream, as past one without the field. */
    @Test
    fun `a tenant and an owner that are no text read as none, page by page and in every count`() {
        NineXMongoStore.collidable(database, order.name)
        insert("a") { it.append("tenantId", 7).append("ownerId", 7) }
        insert("a-2") { it.append("aggregateId", "a").append("tenantId", ObjectId()).append("version", 2) }
        insert("a-3") { it.append("aggregateId", "a").append("tenantId", "t") }
        insert("b") { it.append("tenantId", listOf("t")).append("ownerId", "b") }
        insert(" ") { it.append("tenantId", 7) }
        val nobody = NineXAggregateId("a", "")
        val inTenant = NineXAggregateId("a", "t")

        source.aggregateIds(order, NineXAggregateId(" ", ""), 10).filter { it.tenantId != "(0)" }.assert()
            .containsExactly(nobody, inTenant, NineXAggregateId("b", ""))
        val pages = generateSequence(source.instances(order, null, 1, 1)) { page ->
            source.instances(order, page.last().id, 1, 1).takeIf { it.isNotEmpty() }
        }.map { it.single() }.filter { it.id.tenantId != "(0)" }.toList()
        pages.map { it.id }.assert().containsExactly(
            NineXAggregateId(" ", ""),
            nobody,
            inTenant,
            NineXAggregateId("b", "")
        )
        pages.map { it.complete }.assert().containsExactly(false, false, true, false)
        source.tenantsOf(order, "a").assert().containsExactly("", "t")
        source.tenantsOf(order, listOf("a", "b")).assert().isEqualTo(mapOf("a" to listOf("", "t"), "b" to listOf("")))

        source.ownersOtherThanIds(order).keys.filter { it.instance.id != "0VY3GwaK4OmV00E" }.assert()
            .containsExactlyInAnyOrder(
                NineXInstanceOwner(nobody, ""),
                NineXInstanceOwner(nobody, "customer-1"),
                NineXInstanceOwner(inTenant, "customer-1"),
                NineXInstanceOwner(NineXAggregateId(" ", ""), "customer-1"),
            )
        source.instancesOwnedById(order).assert().containsExactly(NineXAggregateId("b", ""))
        source.instancesOutsideTenant(order, "(0)").assert().isEqualTo(mapOf(inTenant to 1L))
        assertThrows<MigrationException> { source.changedSince(order, 0, emptySet()) }
            .message.assert().contains("has the tenantId ")
        source.inventory().first { it.aggregate == order }.run {
            refusedIds.assert().isEqualTo(mapOf(NineXAggregateId(" ", "") to 1L))
            instancesByTenant.assert().isEqualTo(mapOf("(0)" to 1L, "t" to 1L))
            broken.assert().isEmpty()
        }
    }

    @Test
    fun `an event's name or revision, and a command's name, that is no text ends no count`() {
        insert("command") { it.append("header", Document("upstream_name", 7)) }
        val tagged = Document("tags", Document("k", listOf("v")))
        insert("name") { it.event().append("name", 7).append("body", tagged) }
        insert("revision") { it.event().append("revision", 1).append("body", tagged) }
        source.inventory().first { it.aggregate == order }.run {
            events.keys.map { it.name }.assert().containsExactlyInAnyOrder(
                "order_created",
                "address_changed",
                "order_paid",
                "order_shipped",
            )
            streamEventTypes.values.sum().assert().isEqualTo(7)
            // As the stream's own header reads it.
            commands.assert().containsEntry("7", 1L)
            streamsWithoutCommand.assert().isEqualTo(0)
        }
        source.tags(order).events.keys.assert()
            .containsExactlyInAnyOrder(NineXEventType("", "0.0.1"), NineXEventType("order_created", "0.0.1"))
        // The rollback reads the store's own names too.
        orders.updateOne(Filters.eq("_id", "s-name"), Updates.set("body.0.bodyType", 7))
        MongoNineXEventTarget(database).revisionsOf(order, "order_created").assert().containsExactly("0.0.1")
    }

    private fun config(map: String): String {
        Files.writeString(directory.resolve("migration-map.json"), map)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        val run = databases.incrementAndGet()
        val config = directory.resolve("migrate-data.json")
        Files.writeString(
            config,
            """
            {
              "map": "migration-map.json",
              "manifests": ["manifest.json"],
              "checkpoint": "checkpoint-$run.json",
              "source": {
                "uri": "${WowContainers.mongoUrl}",
                "database": "${database.name}",
                "createCommitTimeIndex": true
              },
              "target": { "type": "mongo", "uri": "${WowContainers.mongoUrl}", "database": "wow_v10_unconverted_$run" },
              "partitions": { "${NineXExample.CONTEXT}": 4 }
            }
            """.trimIndent(),
        )
        return config.toString()
    }

    companion object {
        private val databases = AtomicInteger()

        private fun Document.event(): Document = getList("body", Map::class.java).single().let { event ->
            @Suppress("UNCHECKED_CAST")
            Document(event as Map<String, Any?>).also { append("body", listOf(it)) }
        }

        private fun row(field: String, problem: String, tenant: String = "(0)", change: (Document) -> Unit): Arguments {
            val instance = "the 9.x streams of example-service.order/$tenant/broken from v1 does not convert: "
            return Arguments.of(field, change, instance + problem)
        }

        private fun noText(field: String, shown: String, value: Any?, tenant: String = "(0)"): Arguments =
            row("$field $shown", "9.x stream s-broken has $field $shown, $NO_TEXT", tenant) { it.append(field, value) }

        /** A payload the MongoDB log does not store, of the [type] JSON gives it. */
        private fun noObject(type: String, payload: Any?): Arguments {
            val stream = "9.x stream s-broken (example-service.order/(0)/broken v1)"
            val change = { document: Document -> document.event()["body"] = payload }
            return Arguments.of(
                "payload $type",
                change,
                "$stream does not convert: $stream, event 0 (order_created): its payload is no JSON object ($type), and " +
                    "V10's log on MongoDB stores no other; drop the event in the map, correct it in the 9.x store, or " +
                    "exclude the instance.",
            )
        }

        @JvmStatic
        fun changes(): List<Arguments> = listOf(
            noText("tenantId", "7 (Integer)", 7, tenant = ""),
            noText("tenantId", "[(0)] (ArrayList)", listOf("(0)"), tenant = ""),
            noText("tenantId", "$OBJECT_ID (ObjectId)", ObjectId(OBJECT_ID), tenant = ""),
            noText("ownerId", "7", 7),
            noText("spaceId", "true", true),
            noText("requestId", "[\"r\"]", listOf("r")),
            row("revision", "An event of 9.x stream s-broken has revision 1, $NO_TEXT") { it.event()["revision"] = 1 },
            row("name", "An event of 9.x stream s-broken has no name.") { it.event()["name"] = 7 },
            row("header", "9.x stream s-broken has header app_id (OBJECT), $NO_TEXT") {
                it.append("header", Document("upstream_name", "create_order").append("app_id", Document("a", 1)))
            },
            row("no commandId", "9.x stream s-broken has no commandId.") { it.remove("commandId") },
            row("no body", "9.x stream s-broken has no events.") { it.remove("body") },
            noObject("NULL", null),
            noObject("STRING", "text"),
            noObject("NUMBER", 7),
            noObject("ARRAY", listOf(1)),
            row("an empty body", "9.x stream s-broken has no events.") { it.append("body", emptyList<Document>()) },
        )

        @JvmStatic
        fun strangers(): List<Arguments> = listOf(
            Arguments.of("contextName", 7),
            Arguments.of("contextName", null),
            Arguments.of("aggregateName", listOf("order")),
            Arguments.of("aggregateName", " "),
        )

        @JvmStatic
        fun nonScalarCommands(): List<Arguments> = listOf(
            Arguments.of("object", Document("a", 1)),
            Arguments.of("array", listOf("create_order")),
            Arguments.of("date", Date(1)),
            Arguments.of("binary", Binary(byteArrayOf(1, 2, 3))),
        )

        private const val OBJECT_ID = "65f0c0c0c0c0c0c0c0c0c0c0"
        private const val NO_TEXT = "which is no text, as 9.x writes it; correct it in the 9.x store, or exclude the instance."
    }
}
