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
import com.mongodb.client.model.Collation
import com.mongodb.client.model.CollationStrength
import com.mongodb.client.model.CreateCollectionOptions
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Updates
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.bson.types.Binary
import org.bson.types.ObjectId
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * #10477: a 9.x stream the import's walk does not see is never left out without a word. The walk reads a collection
 * through its `(aggregateId, version)` index, from the lowest text on, so an index that holds a part of the documents,
 * or an aggregate id that is no text, hides streams from it: `check` fails on both, and `import`, which checks first.
 */
class UnseenStreamsTest {
    @TempDir
    lateinit var directory: Path

    private val database = NineXMongoStore.example()
    private val orders: MongoCollection<Document> = database.getCollection("order_event_stream")
    private val output = ByteArrayOutputStream()
    private val walked = Indexes.ascending("aggregateId", "version")

    private fun run(vararg args: String): Int {
        output.reset()
        return MigrateData(PrintStream(output, true)).run(args.toList())
    }

    /** The lines of the problems `check` finds, and that an import begins none. */
    private fun problems(): List<String> {
        val config = config()
        run("import", "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
        output.toString().assert().doesNotContain("streams imported")
        run("check", "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
        return output.toString().lines().filter { it.startsWith("PROBLEM") }
    }

    private fun imports() {
        run("import", "--config", config()).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        output.toString().assert().contains("example-service.order done: 1 instances, 4 streams imported")
    }

    @Test
    fun `an index that holds a part of the streams is not the walk's`() {
        orders.dropIndex(walked)
        orders.createIndex(walked, IndexOptions().partialFilterExpression(Filters.eq("tenantId", "another")))
        problems().assert().containsExactly(
            "$NO_INDEX db.getCollection(\"order_event_stream\")" +
                ".createIndex({ aggregateId: 1, version: 1 }, { name: \"aggregateId_version_every\" })",
        )
        orders.createIndex(walked, IndexOptions().name("aggregateId_version_every"))
        imports()
    }

    @Test
    fun `a hidden index is not the walk's`() {
        orders.dropIndex(walked)
        orders.createIndex(walked, IndexOptions().hidden(true))
        val show = "unhideIndex(\"aggregateId_1_version_1\")"
        problems().assert().containsExactly("$NO_INDEX db.getCollection(\"order_event_stream\").$show")
        database.runCommand(
            Document("collMod", "order_event_stream")
                .append("index", Document("name", "aggregateId_1_version_1").append("hidden", false)),
        )
        imports()
    }

    @Test
    fun `an index over a part of the streams beside the full one leaves the walk the full one`() {
        orders.createIndex(
            walked,
            IndexOptions().name("part").partialFilterExpression(Filters.eq("tenantId", "another")),
        )
        imports()
    }

    @Test
    fun `streams of an aggregate id that is no text are named`() {
        orders.updateMany(Filters.eq("aggregateName", "order"), Updates.set("aggregateId", 7))
        orders.updateOne(Filters.eq("version", 2), Updates.set("aggregateId", ObjectId("65f0c0c0c0c0c0c0c0c0c0c0")))
        orders.updateOne(Filters.eq("version", 3), Updates.set("aggregateId", Binary(byteArrayOf(1, 2, 3))))
        NineXMongoStore.insert(database, NineXExample.resource("order-stream-v1.json")) {
            it.append("_id", "tenantless").append("aggregateId", listOf("a/b")).append("tenantId", null)
        }
        problems().assert().containsExactly(
            "PROBLEM example-service.order: these 9.x aggregate ids are no text, as 9.x writes every id, so the import " +
                "would pass over their streams or stop at them; correct them in the 9.x store: " +
                "7 (Integer): 2 streams, [\"a/b\"] (ArrayList): 1 streams, {\"\$binary\": {\"base64\": \"AQID\", " +
                "\"subType\": \"00\"}} (Binary): 1 streams, {\"\$oid\": \"65f0c0c0c0c0c0c0c0c0c0c0\"} (ObjectId): 1 streams",
        )
    }

    @Test
    fun `an index by commit time that holds a part of the streams is not the tail's`() {
        val source = MongoNineXEventSource(database)
        val order = listOf(NineXAggregate("example-service", "order"))
        val key = Indexes.ascending("createTime", "_id")
        orders.createIndex(key, IndexOptions().partialFilterExpression(Filters.eq("tenantId", "another")))
        source.missingCommitTimeIndexes(order).assert().isEqualTo(
            mapOf(
                "order_event_stream" to "db.getCollection(\"order_event_stream\")" +
                    ".createIndex({ createTime: 1, _id: 1 }, { name: \"createTime__id_every\" })",
            ),
        )
        // Under a name that is free, whatever a person called theirs.
        orders.dropIndex(key)
        orders.createIndex(
            key,
            IndexOptions().name("createTime__id_every").partialFilterExpression(Filters.eq("tenantId", "another")),
        )
        source.ensureCommitTimeIndex(order.single())
        source.missingCommitTimeIndexes(order).assert().isEmpty()
        MongoNineXIndexes.nameOf(orders, "createTime", "_id").assert().isEqualTo("createTime__id_every_")
    }

    @Test
    fun `the tail shows a hidden index by commit time again, when it may write to the store`() {
        val source = MongoNineXEventSource(database)
        val order = NineXAggregate("example-service", "order")
        orders.createIndex(Indexes.ascending("createTime", "_id"), IndexOptions().hidden(true))
        source.missingCommitTimeIndexes(listOf(order)).values.single().assert().endsWith(
            ".unhideIndex(\"createTime_1__id_1\")",
        )
        source.ensureCommitTimeIndex(order)
        source.missingCommitTimeIndexes(listOf(order)).assert().isEmpty()
    }

    /** A copy a person kept: 9.x reads an aggregate from its own collection alone, as the import does. */
    @Test
    fun `streams in another aggregate's collection are listed, and do not stand for the aggregate's own`() {
        listOf("a_order_event_stream", "z_order_event_stream").forEach { copy ->
            database.getCollection(copy).apply {
                createIndex(walked)
                insertOne(orders.find().first()!!)
            }
        }
        imports()
        listOf("a_order", "z_order").forEach {
            output.toString().assert().contains(
                "WARNING the 9.x collection ${it}_event_stream holds 1 streams of example-service.order, which 9.x and " +
                    "the import read from order_event_stream alone: they are not imported",
            )
        }
        output.toString().assert().contains("  example-service.order: 4 streams, 4 events of 4 types")
            .doesNotContain("no stream holds the 9.x event order_shipped")
        run("draft-map", "--config", config(), "--dry-run").assert().describedAs(output.toString())
            .isEqualTo(MigrateData.OK)
        output.toString().assert().contains("2 aggregates")
    }

    /** The import walks that collection, and reads the streams of its context whatever aggregate they name. */
    @Test
    fun `streams of another aggregate in a collection the import walks are a problem`() {
        NineXMongoStore.insert(
            database,
            NineXExample.resource("cart-stream-v1.json").replace("\"cart\"", "\"order\"")
        ) {
            it.append("_id", "stray").append("aggregateName", "cart").append("aggregateId", "c-9")
        }
        problems().assert().containsExactly(
            "PROBLEM the 9.x collection order_event_stream holds 1 streams of example-service.cart, which 9.x reads " +
                "from cart_event_stream alone and the import would read with the collection's own: move them there, " +
                "or remove them",
        )
    }

    /** Its order is not the one the walk asks for: MongoDB would sort the whole collection for each page. */
    @Test
    fun `an index with a collation of its own is not the walk's, wherever it is listed`() {
        val folded = Collation.builder().locale("en").collationStrength(CollationStrength.SECONDARY).build()
        orders.dropIndex(walked)
        orders.createIndex(walked, IndexOptions().collation(folded))
        problems().single().assert().endsWith("{ name: \"aggregateId_version_every\" })")
        orders.createIndex(walked, IndexOptions().name("aggregateId_version_every"))
        MongoNineXIndexes.nameOf(orders, "aggregateId", "version").assert().isEqualTo("aggregateId_version_every")
        imports()
        // One of a collection whose own collation it is.
        database.createCollection("folded_event_stream", CreateCollectionOptions().collation(folded))
        val own = database.getCollection("folded_event_stream").apply { createIndex(walked) }
        MongoNineXIndexes.nameOf(own, "aggregateId", "version").assert().isEqualTo("aggregateId_1_version_1")
    }

    /** A document read through an index is read out of the store's order: a scan of all of them costs far less. */
    @Test
    fun `the inventory of a sound store reads no document through an index`() {
        assumeFalse(NineXMongoStore.sharded, "a mongos keeps no profile")
        database.runCommand(Document("profile", 2))
        MongoNineXEventSource(database).inventory().assert().hasSize(2)
        database.runCommand(Document("profile", 0))
        val read = database.getCollection("system.profile").find(Filters.eq("command.aggregate", "order_event_stream"))
        read.toList().map { it.getString("planSummary") to it.getInteger("docsExamined") }.assert().isNotEmpty()
            .noneMatch { (plan, documents) -> plan.startsWith("IXSCAN") && documents > 0 }
    }

    private fun config(): String {
        Files.writeString(directory.resolve("migration-map.json"), NineXExample.MAP_TEXT)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        val config = directory.resolve("migrate-data.json")
        Files.writeString(
            config,
            """
            {
              "map": "migration-map.json",
              "manifests": ["manifest.json"],
              "source": { "uri": "${WowContainers.mongoUrl}", "database": "${database.name}" },
              "target": { "type": "mongo", "uri": "${WowContainers.mongoUrl}",
                          "database": "wow_v10_unseen_${databases.incrementAndGet()}" },
              "partitions": { "${NineXExample.CONTEXT}": 4 }
            }
            """.trimIndent(),
        )
        return config.toString()
    }

    private companion object {
        const val NO_INDEX = "PROBLEM the 9.x collection order_event_stream has no (aggregateId, version) index that " +
            "holds every stream in the collection's own collation and is not hidden, which 9.x creates and the import " +
            "walks it in: on the 9.x side, run"

        val databases = AtomicInteger()
    }
}
