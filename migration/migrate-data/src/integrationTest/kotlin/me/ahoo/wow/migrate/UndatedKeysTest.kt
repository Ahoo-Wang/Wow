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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.BsonRegularExpression
import org.bson.BsonTimestamp
import org.bson.BsonUndefined
import org.bson.Document
import org.bson.types.Decimal128
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.UUID

/**
 * #10396: a 9.x `PrepareKey`'s `ttlAt` is a date, or none for a key held forever. Anything else, as a change by hand
 * leaves it, is refused by the key's name and never read as a time: by `check` before a stream is imported, whatever
 * the target, and by each command that reads the keys.
 */
class UndatedKeysTest {
    @TempDir
    lateinit var directory: Path

    private val database = NineXMongoStore.example()
    private val keys = database.getCollection("prepare_order_no")
    private val source = MongoNineXReservationSource(database)
    private val output = ByteArrayOutputStream()

    private fun prepare(key: String, vararg ttlAt: Pair<String, Any?>) {
        val order = Document("orderId", NineXExample.stream("order-stream-v1.json").aggregateId.id)
        keys.insertOne(Document("_id", key).append("value", order).also { it.putAll(ttlAt) })
    }

    @Test
    fun `a date is the key's expiry, and null or none at all is forever`() {
        prepare("dated", "ttlAt" to Date(7))
        prepare("none")
        prepare("null", "ttlAt" to null)
        source.keys("order_no", null, 10).map { it.key to it.ttlAt }.assert()
            .containsExactly("dated" to 7L, "none" to null, "null" to null)
        source.key("order_no", "none")!!.confirmed.assert().isTrue()
        source.undated("order_no").assert().isEmpty()
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("undated")
    fun `anything else is refused by the key's name and the type it has`(ttlAt: Any, type: String) {
        prepare("NO\n1", "ttlAt" to ttlAt)
        source.undated("order_no").assert().isEqualTo(mapOf("NO\n1" to type))
        listOf({ source.keys("order_no", null, 10) }, { source.key("order_no", "NO\n1") }).forEach { read ->
            assertThrows<MigrationException> { read() }.message.assert()
                .isEqualTo("The 9.x PrepareKey order_no/NO\\u000a1 has a ttlAt of the type $type, no date: $MEND.")
        }
    }

    @ParameterizedTest
    @MethodSource("targets")
    fun `check names each before a stream is imported`(target: String) {
        prepare("NO-1", "ttlAt" to Date(NineXPreparedKey.TTL_FOREVER))
        prepare("NO-2", "ttlAt" to NineXPreparedKey.TTL_FOREVER)
        prepare("NO-3", "ttlAt" to "never")
        listOf("check", "import").forEach { command ->
            run(command, target).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
            output.toString().assert().doesNotContain("streams imported")
            output.toString().lines().filter { it.startsWith("PROBLEM") }.assert().containsExactly(
                "PROBLEM the 9.x PrepareKey order_no holds 2 keys whose ttlAt is no date, so the import would stop " +
                    "at them: $MEND: order_no/NO-2 (Long), order_no/NO-3 (String)",
            )
        }
    }

    @Test
    fun `compare names one changed since the import, and mended the import goes on`() {
        prepare("NO-1", "ttlAt" to Date(NineXPreparedKey.TTL_FOREVER))
        run("import", MONGO).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        keys.updateOne(Filters.eq("_id", "NO-1"), Updates.set("ttlAt", 7))
        run("compare", MONGO).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
        output.toString().assert().contains("FAILED The 9.x PrepareKey order_no/NO-1 has a ttlAt of the type Integer")
        keys.updateOne(Filters.eq("_id", "NO-1"), Updates.set("ttlAt", Date(NineXPreparedKey.TTL_FOREVER)))
        run("compare", MONGO).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
    }

    /** #10589: a PrepareKey value of a BSON type without JSON, or a non-text _id, fails naming the key and field. */
    @Test
    fun `a PrepareKey value with no JSON or a non-text _id is refused naming the key and field`() {
        keys.insertOne(
            Document("_id", "NO-TS").append("value", Document("orderId", BsonTimestamp(1, 1)))
                .append("ttlAt", Date(NineXPreparedKey.TTL_FOREVER)),
        )
        keys.insertOne(
            Document("_id", "NO-RE").append("value", BsonRegularExpression("^a"))
                .append("ttlAt", Date(NineXPreparedKey.TTL_FOREVER)),
        )
        assertThrows<MigrationException> { source.key("order_no", "NO-TS") }.message.assert()
            .startsWith("The 9.x PrepareKey order_no/NO-TS, value: Unsupported BSON value of type ")
        assertThrows<MigrationException> { source.key("order_no", "NO-RE") }.message.assert()
            .startsWith("The 9.x PrepareKey order_no/NO-RE, value: Unsupported BSON value of type ")
        run("check", MONGO).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
        output.toString().assert().contains("FAILED The 9.x PrepareKey order_no/NO-")
            .contains(", value: Unsupported BSON value of type ")

        keys.deleteMany(Document())
        keys.insertOne(
            Document("_id", ObjectId("65f0c0c0c0c0c0c0c0c0c0c0"))
                .append("value", Document("orderId", "o-1"))
                .append("ttlAt", Date(NineXPreparedKey.TTL_FOREVER)),
        )
        keys.insertOne(
            Document("_id", "NO-1")
                .append("value", Document("orderId", "o-1"))
                .append("ttlAt", Date(NineXPreparedKey.TTL_FOREVER)),
        )
        assertThrows<MigrationException> { source.keys("order_no", null, 1) }.message.assert()
            .contains("9.x PrepareKey order_no", "_id", "65f0c0c0c0c0c0c0c0c0c0c0", "ObjectId")
    }

    private fun run(command: String, target: String): Int {
        val map = NineXExample.MAP_TEXT.replace(
            "\"to\": \"example.order\",",
            "\"to\": \"example.order\", " +
                "\"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\", \"ownerId\": \"orderId\" }],",
        )
        Files.writeString(directory.resolve("migration-map.json"), map)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        val config = directory.resolve("migrate-data.json")
        Files.writeString(
            config,
            """
            {
              "map": "migration-map.json",
              "manifests": ["manifest.json"],
              "source": { "uri": "${WowContainers.mongoUrl}", "database": "${database.name}" },
              "target": $target,
              "partitions": { "${NineXExample.CONTEXT}": 4 }
            }
            """.trimIndent(),
        )
        output.reset()
        return MigrateData(
            PrintStream(output, true),
            models = { MigrationModels(listOf(NineXExample.orderModel, NineXExample.cartModel)) },
        ).run(listOf(command, "--config", config.toString()))
    }

    private companion object {
        const val MEND = "in the 9.x store set it to the date the key expires at, new Date(148204944000000) for one " +
            "held forever"

        val MONGO = """{ "type": "mongo", "uri": "${WowContainers.mongoUrl}",
            "database": "wow_v10_undated_${UUID.randomUUID()}" }"""

        @JvmStatic
        fun targets(): List<String> = WowContainers.postgres.let {
            listOf(
                MONGO,
                """{ "type": "postgres", "jdbcUrl": "${it.jdbcUrl}", "username": "${it.username}",
                    "password": "${it.password}" }""",
            )
        }

        @JvmStatic
        fun undated(): List<Arguments> = listOf(
            Arguments.of(7, "Integer"),
            Arguments.of(NineXPreparedKey.TTL_FOREVER, "Long"),
            Arguments.of(1.792004186981E12, "Double"),
            Arguments.of(Decimal128(BigDecimal("7")), "Decimal128"),
            Arguments.of("2026-12-22T00:00:00Z", "String"),
            Arguments.of(BsonTimestamp(7, 1), "BsonTimestamp"),
            Arguments.of(BsonUndefined(), "BsonUndefined"),
            Arguments.of(Document("date", Date(7)), "Document"),
            // Two that a query by type or for null matches by their members.
            Arguments.of(listOf(Date(7)), "ArrayList"),
            Arguments.of(listOf(null), "ArrayList"),
        )
    }
}
