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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * #7319: a 9.x instance with streams but none at version 1, where a V10 log starts every aggregate (a first stream
 * lost, a collection cut short), in a 9.x MongoDB store. `check` fails, naming it, and `import`, which checks first,
 * writes nothing; excluded, it warns and the rest imports. The walk passes over no stream it reads: one the check did
 * not see stops the import as a gap, by name.
 */
class HeadlessInstancesTest {
    @TempDir
    lateinit var directory: Path

    private val order = NineXAggregate("example-service", "order")
    private val database = NineXMongoStore.example()
    private val output = ByteArrayOutputStream()
    private val target = "wow_v10_headless_${databases.incrementAndGet()}"

    /** The 9.x example's order as the instance `headless` of the tenant `(0)`, from its version-2 stream on. */
    private fun insertHeadless() {
        NineXExample.ORDER_STREAMS.drop(1).forEach { name ->
            val stream = WowJson.mapper.readTree(NineXExample.resource(name)) as ObjectNode
            stream.put("id", "headless-v${stream.get("version").asInt()}").put("aggregateId", "headless")
            NineXMongoStore.insert(database, WowJson.mapper.writeValueAsString(stream))
        }
    }

    private fun run(vararg args: String): Int = MigrateData(PrintStream(output, true)).run(args.toList())

    private fun versionsOf(id: String): List<Int> = runBlocking {
        MongoEventLog(NineXMongoStore.client, target, NineXExample.CONTEXT, PARTITIONS)
            .read(NineXExample.orderModel.type.ref("(0)", id)).toList().map { it.version }
    }

    @Test
    fun `check fails, naming the instance with no version-1 stream, and import writes nothing`() {
        insertHeadless()
        val config = config(NineXExample.MAP_TEXT).toString()
        run("check", "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
        output.toString().lines().single { it.startsWith("PROBLEM example-service.order: the streams of these 1 9.x") }
            .assert().endsWith(
                ": \"headless\" (3 streams of the tenant [(0)], \"headless-v2\" at version 2 where 1 was expected)",
            )
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        output.toString().assert().doesNotContain("streams imported")
        versionsOf(NineXExample.stream("order-stream-v1.json").aggregateId.id).assert().isEmpty()
    }

    /** The order [id] of [tenant], one stream `<id>-<n>` for each of [versions], as the document holds it. */
    private fun insertVersions(id: String, versions: List<Any?>, tenant: String = "(0)") {
        versions.forEachIndexed { index, version ->
            NineXMongoStore.insert(database, NineXExample.resource("order-stream-v4.json")) { document ->
                document["_id"] = if (tenant == "(0)") "$id-$index" else "$id-$tenant-$index"
                document.append("aggregateId", id).append("tenantId", tenant)
                    .append("commandId", "c-$id-$tenant-$index").append("requestId", "r-$id-$tenant-$index")
                if (version === ABSENT) document.remove("version") else document["version"] = version
            }
        }
    }

    private fun namedIn(problem: String, ids: Set<String>): Set<String> = ids.filter { "\"$it\" (" in problem }.toSet()

    /** The one problem `check` finds, which is of the orders, and that an import begins none. */
    private fun problemOfOrders(): String {
        val config = config(NineXExample.MAP_TEXT).toString()
        run("check", "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.FAILED)
        val problem = output.toString().lines().single { it.startsWith("PROBLEM") }
        run("import", "--config", config).assert().isEqualTo(MigrateData.FAILED)
        output.toString().assert().doesNotContain("streams imported")
        return problem
    }

    /**
     * #10378: a history that lacks a version anywhere, or holds one that is no whole number, by the versions of its
     * streams: `check` names the instance before anything is imported, as one with no version-1 stream.
     */
    @Test
    fun `check names every history that is not each version from 1 to its last, and no whole one`() {
        val broken = mapOf(
            "gap" to listOf(1, 2, 4),
            "zero" to listOf(0, 2, 3),
            "text" to listOf(1, 2, "3"),
            "text-hides-gap" to listOf(1, 5, "x"),
            "null" to listOf(1, 2, null),
            "null-hides-gap" to listOf(1, 5, null),
            "absent" to listOf(1, 2, ABSENT),
            "nan" to listOf(1, 2, Double.NaN),
            "infinite" to listOf(1, 2, Double.POSITIVE_INFINITY),
            "fraction-last" to listOf(1, 2, 2.5),
            "fraction-within" to listOf(1, Decimal128.parse("2.5"), 3),
            "fractions-balanced" to listOf(1, 1.5, 3.5, 4),
            "fractions-and-null" to listOf(1, 4.2, 4.8, 5, null),
        )
        val whole = mapOf(
            "one" to listOf(1),
            "longs" to listOf(1L, 2L, 3L),
            "doubles" to listOf(1.0, 2.0, 3.0),
            "decimals" to listOf("1", "2.0", "3").map(Decimal128::parse),
            "mixed" to listOf(1, 2L, 3.0, Decimal128.parse("4")),
        )
        (broken + whole).forEach { (id, versions) -> insertVersions(id, versions) }
        val problem = problemOfOrders()
        mapOf(
            "gap-2" to "4 where 3",
            "text-2" to "\"3\" where 3",
            "absent-2" to "null where 1",
            "fraction-within-1" to "2.5 where 2",
            "null-hides-gap-2" to "null where 1",
        ).forEach { (stream, at) ->
            val id = stream.substringBeforeLast('-')
            problem.assert().contains(
                "\"$id\" (3 streams of the tenant [(0)], \"$stream\" at version $at was expected)",
            )
        }
        namedIn(problem, (broken + whole).keys).assert().isEqualTo(broken.keys)
    }

    /** A store without 9.x's unique index may hold a version twice, and an id in two tenants, each history its own. */
    @Test
    fun `check names a history that holds a version twice, whatever else it lacks`() {
        NineXMongoStore.collidable(database, order.name)
        val broken = mapOf(
            "twice" to listOf(1, 1, 2),
            "twice-hides-gap" to listOf(1, 1, 4, 4),
            "twice-as-double" to listOf(1, 2, 2.0, 5, 5),
        )
        broken.forEach { (id, versions) -> insertVersions(id, versions) }
        listOf("t1", "t2").forEach { insertVersions("shared", listOf(1, 2), it) }
        val problem = problemOfOrders()
        problem.assert().contains("\"twice-1\" at version 1 where 2 was expected")
        namedIn(problem, broken.keys + "shared").assert().isEqualTo(broken.keys)
    }

    @Test
    fun `excluded, the instance warns, and the rest imports`() {
        insertHeadless()
        val map = NineXExample.MAP_TEXT.replaceFirst(
            "{",
            """{ "excluded": [{ "aggregate": "example-service.order", "stream": "headless", "reason": "Lost" }],""",
        )
        val config = config(map).toString()
        run("import", "--config", config).assert().describedAs(output.toString()).isEqualTo(MigrateData.OK)
        output.toString().assert()
            .contains(
                "WARNING the 9.x stream example-service.order \"headless\" of the tenants [(0)] is excluded: Lost",
            )
            .contains("example-service.order done: 1 instances, 4 streams imported")
        versionsOf(NineXExample.stream("order-stream-v1.json").aggregateId.id).assert().containsExactly(1, 2, 3, 4)
        versionsOf("headless").assert().isEmpty()
    }

    @Test
    fun `the walk reads the instance's streams, which stop an import past the check as a gap`(): Unit = runBlocking {
        insertHeadless()
        val source = MongoNineXEventSource(database)
        source.instances(order, null, 10, 100).single { it.id.id == "headless" }.also {
            it.id.tenantId.assert().isEqualTo("(0)")
            it.streams.map { stream -> stream.version }.assert().containsExactly(2, 3, 4)
        }
        val importer = EventStreamImporter(
            source,
            NineXExample.plan,
            { InMemoryEventLog(PARTITIONS) },
            InMemoryCheckpointRepository(),
        )
        assertThrows<MigrationException> { importer.importAll(order) }.message.assert().isEqualTo(
            "9.x stream headless-v2 of example-service.order/(0)/headless is version 2 where 1 was expected: the " +
                "9.x history has a gap.",
        )
    }

    private fun config(map: String): Path {
        Files.writeString(directory.resolve("migration-map.json"), map)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        return directory.resolve("migrate-data.json").also {
            Files.writeString(
                it,
                """
                {
                  "map": "migration-map.json",
                  "manifests": ["manifest.json"],
                  "source": { "uri": "${WowContainers.mongoUrl}", "database": "${database.name}" },
                  "target": { "type": "mongo", "uri": "${WowContainers.mongoUrl}", "database": "$target" },
                  "partitions": { "${NineXExample.CONTEXT}": $PARTITIONS }
                }
                """.trimIndent(),
            )
        }
    }

    private companion object {
        const val PARTITIONS = 4

        /** The version of a stream whose document has none. */
        val ABSENT = Any()
        val databases = AtomicInteger()
    }
}
