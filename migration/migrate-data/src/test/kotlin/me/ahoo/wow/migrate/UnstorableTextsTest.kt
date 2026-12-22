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
import me.ahoo.wow.migrate.example.NineXCompensationExample
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.nio.file.Files
import java.nio.file.Path

/**
 * A 9.x text holding U+0000 on its way into a PostgreSQL target, whose `text` and `jsonb` do not take one (#10299):
 * `check` names each stream that holds one before anything is imported, whatever field holds it, and `import` starts on
 * none. MongoDB keeps it, and nothing is refused there. What PostgreSQL itself refuses is the integration test's.
 */
internal class UnstorableTextsTest : MigrateDataFixtures() {
    private fun held(id: String) = runBlocking { log.read(NineXExample.orderModel.type.ref("(0)", id)).toList() }

    private fun mongo(config: Path): String {
        val text = Files.readString(config).replace(
            """"type": "postgres", "jdbcUrl": "jdbc:postgresql://localhost:5432/wow"""",
            """"type": "mongo", "uri": "mongodb://localhost:27017", "database": "v10"""",
        )
        Files.writeString(config, text)
        return config.toString()
    }

    private fun converter(keepsNul: Boolean) =
        StreamConverter(MigrationPlan(NineXExample.map, NineXExample.manifest, keepsNul = keepsNul))

    @ParameterizedTest(name = "{0}")
    @MethodSource("texts")
    fun `a stream holding it is refused by the field that does, and taken as it is where the target keeps it`(
        field: String,
        change: NineXStream.() -> NineXStream,
        written: (EventStreamRecord) -> String?,
    ) {
        val stream = order("nul", change)
        assertThrows<MigrationException> { converter(keepsNul = false).convert(stream) }.message.assert().isEqualTo(
            "9.x stream s-nul (example-service.order/(0)/nul v1): PostgreSQL keeps no text holding \\u0000, and this " +
                "stream's holds it in $field; correct it in the 9.x store, in the stream and in the instance's " +
                "snapshot, or exclude it with {\"aggregate\": \"example-service.order\", \"stream\": \"nul\", " +
                "\"reason\": \"…\"}.",
        )
        written(converter(keepsNul = true).convert(stream)).assert().contains(NUL)
    }

    @Test
    fun `a stream whose tenant holds it is refused, and one whose kept header does is not`() {
        val tenant = order("nul") { copy(aggregateId = aggregateId.copy(tenantId = "a${NUL}b")) }
        assertThrows<MigrationException> { converter(keepsNul = false).convert(tenant) }.message.assert()
            .contains("its tenant holds \\u0000, which PostgreSQL keeps in no text; exclude it with {\"aggregate\"")
        // The log's headers are one JSON text in a text column, which holds the escape.
        val plan = MigrationPlan(
            NineXExample.map.copy(headers = mapOf("app_id" to "app_id")),
            NineXExample.manifest,
            keepsNul = false,
        )
        StreamConverter(plan).convert(order("nul") { copy(header = header + ("app_id" to "a${NUL}b")) })
            .headers["app_id"].assert().isEqualTo("a${NUL}b")
        // The text of the escape is no U+0000.
        val escape = order("escape") { detail("a\\u0000b") }
        converter(keepsNul = false).convert(escape).events.single().body.assert().contains("a\\\\u0000b")
    }

    @Test
    fun `check names every stream that holds it, and import writes nothing`() {
        source.add(order("nul-1") { detail("a${NUL}b") })
        source.add(order("nul-2") { copy(ownerId = "a${NUL}b", commandId = "c$NUL") })
        source.add(order("plain"))
        val config = config().toString()

        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        printed.lines().filter { it.startsWith("PROBLEM") }.assert().hasSize(2)
            .anyMatch { "example-service.order/(0)/nul-1 v1" in it && "event 0 (order_created) address.detail" in it }
            .anyMatch { "example-service.order/(0)/nul-2 v1" in it && "it in commandId, ownerId;" in it }
        printed.assert().contains("Mapping check passed.")
            .contains("example-service.order converted: 7 streams, 2 do not convert")
            .contains("example-service.cart converted: 4 streams, every one converts")
            .contains("Conversion check failed: 2 9.x streams would stop the import, each named above.")

        listOf(listOf("import", "--dry-run"), listOf("import")).forEach { command ->
            run(*command.toTypedArray(), "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
        }
        printed.assert().doesNotContain("streams imported")
        held("plain").assert().isEmpty()
    }

    @Test
    fun `check --decode names the streams that hold it beside the events that do not read`() {
        source.add(order("nul") { detail("a${NUL}b") })
        NineXExample.cartRemoving("cart-null", "[null]").forEach(source::add)
        run("check", "--config", config().toString(), "--decode").assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains("PROBLEM 9.x stream s-nul ")
            .contains("PROBLEM decode: the 9.x event cart_item_removed")
    }

    @Test
    fun `a stream that does not read is a problem too, and the walk goes on`() {
        source.add(order("broken"))
        nineX = object : NineXEventSource by source {
            override fun instances(aggregate: NineXAggregate, after: NineXAggregateId?, limit: Int, maxStreams: Int) =
                super<NineXEventSource>.instances(aggregate, after, limit, maxStreams)

            override fun streams(aggregate: NineXAggregate, id: NineXAggregateId, fromVersion: Int, limit: Int) =
                if (id.id == "broken") {
                    throw MigrationException("9.x stream s-broken has no commandId.")
                } else {
                    source.streams(aggregate, id, fromVersion, limit)
                }
        }
        run("check", "--config", config().toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains(
            "PROBLEM the 9.x streams of example-service.order/(0)/broken from v1 do not read: 9.x stream s-broken has " +
                "no commandId.",
        ).contains("example-service.order converted: 4 streams, 1 do not convert")
            .contains("example-service.cart converted: 4 streams, every one converts")
    }

    @Test
    fun `an instance the map excludes is passed over, and the rest imports`() {
        source.add(order("nul") { detail("a${NUL}b") })
        val config = config(excluding("nul")).toString()
        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("Conversion check passed: the target keeps every 9.x stream.")
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        held("nul").assert().isEmpty()
        held(created.aggregateId.id).assert().hasSize(4)
    }

    @Test
    fun `into MongoDB no stream is read for it, and it is imported as it is`() {
        source.add(order("nul") { detail("a${NUL}b") })
        val config = mongo(config())
        run("check", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().doesNotContain("converted:").doesNotContain("Conversion check")
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        held("nul").single().events.single().body.assert().contains("a\\u0000b")
    }

    @Test
    fun `an import that has begun reads no stream for the check again`() {
        val config = config().toString()
        run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains("Conversion check passed")
        output.reset()
        listOf(emptyArray(), arrayOf("--restart")).forEach { options ->
            run("import", "--config", config, *options).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        }
        printed.assert().doesNotContain("Conversion check")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("late")
    fun `one 9x writes after the import stops the tail by its name`(
        why: String,
        change: NineXStream.() -> NineXStream,
    ) {
        val config = config().toString()
        run("import", "--config", config).assert().isEqualTo(MigrateData.OK)
        source.add(order("late") { copy(createTime = System.currentTimeMillis()) }.change())
        run("tail", "--config", config, "--once").assert().isEqualTo(MigrateData.FAILED)
        printed.lines().single { it.startsWith("FAILED") }.assert()
            .startsWith("FAILED 9.x stream s-late ").contains(why)
    }

    @Test
    fun `a PrepareKey key that holds it is unresolved, by its name`() {
        val value = WowJson.mapper.readTree("\"${created.aggregateId.id}\"")
        listOf("no-1", "no${NUL}2").forEach {
            prepared.add(NineXPreparedKey("order_no", it, value, NineXPreparedKey.TTL_FOREVER))
        }
        val config = config(
            NineXExample.MAP_TEXT.replace(
                "\"to\": \"example.order\",",
                "\"to\": \"example.order\", \"reservations\": [{ \"from\": \"order_no\", \"namespace\": \"order.no\" }],",
            ),
        )
        run("import", "--config", config.toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        printed.assert().contains(
            "UNRESOLVED PrepareKey order_no/no\\u00002: it holds \\u0000, which PostgreSQL keeps in no text; the key is " +
                "not imported",
        ).contains("PrepareKey order_no reservations done: 2 keys, 1 imported")
        run("compare", "--config", config.toString())
        printed.assert().contains("PrepareKey order_no compared: 1 confirmed keys, 0 differ, 1 without an owner")
    }

    @Test
    fun `a 9x execution that holds it is unresolved, by the text that does`(): Unit = runBlocking {
        val execution = NineXCompensationExample.execution(1)
        val plans = listOf(true, false).associateWith {
            MigrationPlan(NineXCompensationExample.map, NineXCompensationExample.manifest, keepsNul = it).compensation
        }
        listOf(
            execution.copy(errorCode = "a${NUL}b"),
            execution.copy(aggregateId = execution.aggregateId.copy(id = "a${NUL}b")),
            execution.copy(aggregateId = execution.aggregateId.copy(tenantId = "a${NUL}b")),
        ).forEach {
            plans.getValue(true).parkedOf(it) { 0 }.assert().isInstanceOf(ParkedTarget.Parked::class.java)
            plans.getValue(false).parkedOf(it) { 0 }.assert().isEqualTo(
                ParkedTarget.Unresolved("its text \"a\\u0000b\" holds \\u0000, which PostgreSQL keeps in no text"),
            )
        }
        plans.getValue(false).parkedOf(execution) { 0 }.assert().isInstanceOf(ParkedTarget.Parked::class.java)
    }

    @Test
    fun `an excluded id that holds it needs the checkpoints in a file`() {
        source.add(order("z${NUL}b"))
        val map = excluding("z\\u0000b")
        run("check", "--config", config(map).toString()).assert().describedAs(printed).isEqualTo(MigrateData.OK)
        output.reset()
        val kept = config(map, checkpoint = "target:orders")
        run("check", "--config", kept.toString()).assert().isEqualTo(MigrateData.FAILED)
        printed.assert().contains(
            "PROBLEM the map excludes \"z\\u0000b\", and the checkpoints a PostgreSQL target keeps (\"checkpoint\": " +
                "\"target:<name>\") cannot record a 9.x id holding \\u0000: give \"checkpoint\" a file.",
        )
        run("check", "--config", mongo(kept)).assert().isEqualTo(MigrateData.OK)
    }

    private fun excluding(id: String): String = NineXExample.MAP_TEXT.replaceFirst(
        "\"format\": 1,",
        "\"format\": 1, \"excluded\": [{ \"aggregate\": \"example-service.order\", \"stream\": \"$id\", " +
            "\"reason\": \"A 9.x defect\" }],",
    )

    companion object {
        private const val NUL = "\u0000"
        private val created = NineXExample.stream("order-stream-v1.json")

        /** The example's order as the instance [id], changed by [change]. */
        fun order(id: String, change: NineXStream.() -> NineXStream = { this }): NineXStream = created.copy(
            id = "s-$id",
            aggregateId = created.aggregateId.copy(id = id),
            commandId = "c-$id",
            requestId = "r-$id",
            header = created.header - NineXHeaders.TRACE_ID,
        ).change()

        /** The stream with [text] as its order's address detail. */
        fun NineXStream.detail(text: String): NineXStream {
            val event = events.single()
            val body = WowJson.mapper.readTree(
                WowJson.mapper.writeValueAsString(event.body)
                    .replace("\"detail\":\"001\"", "\"detail\":${WowJson.mapper.writeValueAsString(text)}"),
            )
            return copy(events = listOf(event.copy(body = body)))
        }

        private fun row(
            field: String,
            change: NineXStream.() -> NineXStream,
            written: (EventStreamRecord) -> String?,
        ): Arguments = Arguments.of(field, change, written)

        /** Each text of a stream the log keeps in a column: how a message names it, and where it is written. */
        @JvmStatic
        fun texts(): List<Arguments> = listOf(
            row("event 0 (order_created) address.detail", { detail("a${NUL}b") }) {
                WowJson.mapper.readTree(it.events.single().body).at("/address/detail").asString()
            },
            row("commandId", { copy(commandId = "a${NUL}b") }) { it.commandId },
            row("requestId", { copy(requestId = "a${NUL}b") }) { it.requestId },
            row("ownerId", { copy(ownerId = "a${NUL}b") }) { it.scope.ownerId },
            row("spaceId", { copy(spaceId = "a${NUL}b") }) { it.scope.spaceId },
            row("trace_id", { copy(header = header + ("trace_id" to "a${NUL}b")) }) { it.causation?.correlationId },
            row("command_operator", { copy(header = header + ("command_operator" to "a${NUL}b")) }) { it.operator?.id },
        )

        /** What the tail meets first: a text of the stream, and the id or the tenant its first read of the log names. */
        @JvmStatic
        fun late(): List<Arguments> = listOf(
            Arguments.of("event 0 (order_created) address.detail", { s: NineXStream -> s.detail("a${NUL}b") }),
            Arguments.of(
                "V10 refuses its aggregate id",
                { s: NineXStream -> s.copy(aggregateId = s.aggregateId.copy(id = "a${NUL}b")) }
            ),
            Arguments.of(
                "its tenant holds \\u0000",
                { s: NineXStream -> s.copy(aggregateId = s.aggregateId.copy(tenantId = "a${NUL}b")) }
            ),
        )
    }
}
